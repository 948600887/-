package com.example.stockdiary.network

import com.example.stockdiary.common.Result as CommonResult
import com.example.stockdiary.database.AssetType
import com.example.stockdiary.data.price.StockDataManager
import com.example.stockdiary.network.model.StockData
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.slot
import io.mockk.unmockkAll
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

/**
 * 币安代币化美股（用户持仓里的 SPY）取价回退的契约。
 *
 * 背景：SPY 在币安现货早已没有 SPYUSDT 盘，取价必败；但资产本就属于币安账户、类型 CRYPTO，
 * 账户/分组/落库形态都不能动。于是在门面层做「币安失败才回退美股源」：
 * - 成功路径与白名单外资产**零额外请求**（下面 2、3 两条钉死）；
 * - 回退拿到的是美元价，汇率交给后续市值计算，不在这里乘；
 * - 回退也失败时原样返回失败，同步侧只在 onSuccess 写价，旧价自然不动；
 *   **但返回的是普通失败（IOException），不是币安那个 NonTradableAssetException**——
 *   否则同步侧按「本就无可交易行情」记成跳过，卡片不会显示「上次更新未成功」（P1-1）。
 *
 * 全部用假 OkHttp Interceptor + mock 的 [StockDataManager]，不真出网、不碰 Room/Context。
 */
class TokenizedUsStockFallbackTest {

    private lateinit var stockManager: StockDataManager

    @Before
    fun setUp() {
        BinanceHostGate.resetForTesting()
        UnifiedPriceService.clearNonTradableForTesting()
        UnifiedPriceService.clearPriceCacheForTesting()
        stockManager = mockk(relaxed = true)
        UnifiedPriceService.setStockDataManagerForTesting(stockManager)
    }

    @After
    fun tearDown() {
        UnifiedPriceService.setStockDataManagerForTesting(null)
        UnifiedPriceService.clearPriceCacheForTesting()
        UnifiedPriceService.clearNonTradableForTesting()
        BinanceHostGate.resetForTesting()
        unmockkAll()
    }

    private fun fakeClient(interceptor: Interceptor): OkHttpClient =
        OkHttpClient.Builder().addInterceptor(interceptor).build()

    /** 币安 400 -1121（SPYUSDT 已下架）：同步侧会归为不可交易，但这里作为「币安确实失败」驱动回退 */
    private fun invalidSymbolClient(): OkHttpClient = fakeClient(object : Interceptor {
        override fun intercept(chain: Interceptor.Chain): Response {
            val body = """{"code":-1121,"msg":"Invalid symbol"}"""
            return Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(400)
                .message("Bad Request")
                .body(body.toResponseBody("application/json".toMediaType()))
                .build()
        }
    })

    /** 币安 200：正常的币安资产（含 SPY 若将来真有盘），必须就此返回、不回退 */
    private fun ticker200Client(price: String): OkHttpClient = fakeClient(object : Interceptor {
        override fun intercept(chain: Interceptor.Chain): Response {
            val body = """{"lastPrice":"$price","priceChange":"0","priceChangePercent":"0"}"""
            return Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(body.toResponseBody("application/json".toMediaType()))
                .build()
        }
    })

    /** 币安 451/403 地区封锁：不是「没有这个交易对」，绝不能回退美股源 */
    private fun httpErrorClient(code: Int): OkHttpClient = fakeClient(object : Interceptor {
        override fun intercept(chain: Interceptor.Chain): Response {
            val body = """{"code":0,"msg":"Service unavailable from a restricted location"}"""
            return Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message("Error")
                .body(body.toResponseBody("application/json".toMediaType()))
                .build()
        }
    })

    /** 网络级失败（超时/连不上）：不是「没有这个交易对」，绝不能回退美股源 */
    private fun networkFailureClient(): OkHttpClient = fakeClient(object : Interceptor {
        override fun intercept(chain: Interceptor.Chain): Response {
            throw IOException("timeout")
        }
    })

    /** 币安 200 但响应格式异常：同样不是「没有这个交易对」，不能回退 */
    private fun malformed200Client(): OkHttpClient = fakeClient(object : Interceptor {
        override fun intercept(chain: Interceptor.Chain): Response = Response.Builder()
            .request(chain.request())
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .body("""{"unexpected":true}""".toResponseBody("application/json".toMediaType()))
            .build()
    })

    private fun spyStockData(price: Double = 718.78) = StockData(
        code = "usSPY",
        name = "标普500ETF",
        price = price,
        change = -3.51,
        changePercent = -0.49,
        high = 722.29,
        low = 715.148
    )

    @Test
    fun `SPY币安失败_回退美股源成功_价格与代码口径正确`() = runBlocking {
        coEvery { stockManager.getStockData(any(), any(), any()) } returns CommonResult.Success(spyStockData())

        val result = UnifiedPriceService.getCryptoPrice("SPY", client = invalidSymbolClient())

        assertTrue("币安失败后应从美股源拿到价", result.isSuccess)
        val data = result.getOrThrow()
        assertEquals("回退价就是美股美元价，不在这里乘汇率", 718.78, data.price, 1e-9)
        assertEquals("落库 key 仍是原 symbol，不能改成 usSPY", "SPY", data.code)
        assertEquals("标普500ETF", data.name)
        assertEquals(722.29, data.high ?: 0.0, 1e-9)
        coVerify(exactly = 1) { stockManager.getStockData(any(), any(), any()) }
    }

    @Test
    fun `SPYBUSDT形态同样回退到usSPY_币安请求只打一次`() = runBlocking {
        coEvery { stockManager.getStockData(any(), any(), any()) } returns CommonResult.Success(spyStockData(720.0))

        val result = UnifiedPriceService.getCryptoPrice("SPYBUSDT", client = invalidSymbolClient())

        assertTrue(result.isSuccess)
        assertEquals("SPYBUSDT", result.getOrThrow().code)
        assertEquals(720.0, result.getOrThrow().price, 1e-9)
        val codeSlot = slot<String>()
        coVerify(exactly = 1) { stockManager.getStockData(capture(codeSlot), any(), any()) }
        assertEquals("归一目标必须是 usSPY，不能是 usSPYB 或原码", "usSPY", codeSlot.captured)
    }

    @Test
    fun `永续合约COINUSDT不回退美股_避免静默换成正股价`() = runBlocking {
        // COINUSDT 是币安 U 本位永续合约，现货无盘；不能剥成 COIN 命中白名单，
        // 否则永续持仓的价格被 Coinbase 正股价静默替换、用户无从分辨
        coEvery { stockManager.getStockData(any(), any(), any()) } returns CommonResult.Success(spyStockData(250.0))

        val result = UnifiedPriceService.getCryptoPrice("COINUSDT", client = invalidSymbolClient())

        assertTrue("永续合约无现货盘时应保持失败语义", result.isFailure)
        coVerify(exactly = 0) { stockManager.getStockData(any(), any(), any()) }
    }

    @Test
    fun `白名单代码裸USDT形态一律拒绝_只认B壳层代币化股票`() = runBlocking {
        // SPYUSDT / AAPLUSDT 这类「裸 ticker + USDT」是永续合约命名，不是代币化股票；
        // 只有带 B 壳层的 SPYBUSDT 才允许回退
        coEvery { stockManager.getStockData(any(), any(), any()) } returns CommonResult.Success(spyStockData())

        listOf("SPYUSDT", "AAPLUSDT", "TSLAUSDT", "COINUSDT").forEach { code ->
            val result = UnifiedPriceService.getCryptoPrice(code, client = invalidSymbolClient())
            assertTrue("$code 是永续合约形态，不该回退美股源", result.isFailure)
        }
        coVerify(exactly = 0) { stockManager.getStockData(any(), any(), any()) }
    }

    @Test
    fun `归一函数只认三种规范形态_裸ticker与B壳层与B加USDT`() {
        assertEquals("usSPY", UnifiedPriceService.tokenizedUsStockCode("SPY"))
        assertEquals("usSPY", UnifiedPriceService.tokenizedUsStockCode("SPYB"))
        assertEquals("usSPY", UnifiedPriceService.tokenizedUsStockCode("SPYBUSDT"))
        assertEquals("usQQQ", UnifiedPriceService.tokenizedUsStockCode("QQQBUSDT"))
        // 永续 / 未知 / 真加密资产一律不认
        assertEquals(null, UnifiedPriceService.tokenizedUsStockCode("SPYUSDT"))
        assertEquals(null, UnifiedPriceService.tokenizedUsStockCode("COINUSDT"))
        assertEquals(null, UnifiedPriceService.tokenizedUsStockCode("BTC"))
        assertEquals(null, UnifiedPriceService.tokenizedUsStockCode("BTCUSDT"))
        assertEquals(null, UnifiedPriceService.tokenizedUsStockCode("UNKNOWN"))
    }

    @Test
    fun `批量预取跳过代币化美股_SPY不触发币安批量请求`() = runBlocking {
        val calls = AtomicInteger(0)
        val client = fakeClient(object : Interceptor {
            override fun intercept(chain: Interceptor.Chain): Response {
                calls.incrementAndGet()
                throw IOException("代币化美股不应进入批量行情")
            }
        })

        val result = UnifiedPriceService.prewarmCryptoPrices(
            codes = listOf("SPY"),
            forceRefresh = true,
            client = client
        )

        assertTrue(result.isSuccess)
        assertTrue("SPY 已在批量层剔除，结果为空", result.getOrThrow().isEmpty())
        assertEquals("批量请求次数必须为 0", 0, calls.get())
    }

    @Test
    fun `币安成功时绝不回退美股源_美股源零调用`() = runBlocking {
        // 即使美股策略能返回价，也不能被用到：币安成功就是终态
        coEvery { stockManager.getStockData(any(), any(), any()) } returns CommonResult.Success(spyStockData())

        val result = UnifiedPriceService.getCryptoPrice("SPY", client = ticker200Client("4768.99"))

        assertTrue("币安 200 应直接成功", result.isSuccess)
        assertEquals(4768.99, result.getOrThrow().price, 1e-9)
        coVerify(exactly = 0) { stockManager.getStockData(any(), any(), any()) }
    }

    @Test
    fun `普通加密货币BTC币安失败_不回退美股源`() = runBlocking {
        // BTC 是 3 个字母的白名单外 ticker：纯粹的「1~5 字母」判定会误伤它，必须钉死不回退
        coEvery { stockManager.getStockData(any(), any(), any()) } returns CommonResult.Success(spyStockData())

        val result = UnifiedPriceService.getCryptoPrice("BTC", client = invalidSymbolClient())

        assertTrue("BTC 无币安盘时应保持原有失败语义", result.isFailure)
        coVerify(exactly = 0) { stockManager.getStockData(any(), any(), any()) }
    }

    @Test
    fun `回退美股源也失败_仍返回失败且没有价格可用`() = runBlocking {
        coEvery { stockManager.getStockData(any(), any(), any()) } returns
            CommonResult.Error(IllegalStateException("美股源也取不到价"))

        val result = UnifiedPriceService.getCryptoPrice("SPY", client = invalidSymbolClient())

        assertTrue("两条源都失败必须继续记失败，不能编一个价", result.isFailure)
        assertEquals("失败结果里没有任何可用价格", null, result.getOrNull())
        coVerify(exactly = 1) { stockManager.getStockData(any(), any(), any()) }
    }

    @Test
    fun `双源都失败_返回普通失败而不是不可交易_否则会被记成跳过`() = runBlocking {
        // P1-1 的成因：原实现双源失败时原样返回币安那个
        // NonTradableAssetException(invalidSymbol=true)，同步侧 isNonTradable 命中后记
        // 「不可交易跳过」——不计失败、卡片不显示「上次更新未成功」，用户完全看不到问题。
        coEvery { stockManager.getStockData(any(), any(), any()) } returns
            CommonResult.Error(IllegalStateException("美股源也取不到价"))

        val result = UnifiedPriceService.getCryptoPrice("SPY", client = invalidSymbolClient())
        val error = result.exceptionOrNull()

        assertFalse(
            "双源失败不能被当成「本就无可交易行情」",
            NonTradableAssetException.isNonTradable(error)
        )
        assertFalse(
            "也不能再从回退前的币安失败推断出 invalidSymbol",
            NonTradableAssetException.isInvalidSymbol(error)
        )
        assertTrue("应是普通网络/取价失败，走正常失败记账", error is IOException)
        assertTrue("文案要让排障者看出是两个源都没取到", error?.message?.contains("币安与美股源均未取到") == true)
    }

    @Test
    fun `美股源返回零价时也按普通失败上报_不能误记成不可交易跳过`() = runBlocking {
        coEvery { stockManager.getStockData(any(), any(), any()) } returns
            CommonResult.Success(spyStockData(0.0))

        val result = UnifiedPriceService.getCryptoPrice("SPY", client = invalidSymbolClient())

        assertTrue(result.isFailure)
        assertFalse(
            "0 价是「这次没取到」，不是「本来就不可交易」",
            NonTradableAssetException.isNonTradable(result.exceptionOrNull())
        )
    }

    @Test
    fun `单源invalid且另一源成功_仍正常返回成功（原设计目的不能被破坏）`() = runBlocking {
        // 币安明确「无 SPYUSDT」，美股源有价：这是回退存在的全部理由，必须保持成功
        coEvery { stockManager.getStockData(any(), any(), any()) } returns CommonResult.Success(spyStockData())

        val result = UnifiedPriceService.getCryptoPrice("SPY", client = invalidSymbolClient())

        assertTrue("回退成功路径不能被双源失败的新口径牵连", result.isSuccess)
        assertEquals(718.78, result.getOrThrow().price, 1e-9)
    }

    @Test
    fun `forceRefresh一路透传到回退`() = runBlocking {
        // P1-2：原实现把回退写死 getStockData(usCode, forceRefresh = false)，
        // 15:00 后 PriceCacheManager 的收盘锚（STOCK_AFTER_CLOSE_TTL_MS=MAX）把价锁到次日，
        // 美股 21:30 开盘后手动刷新也只有它不动。
        coEvery { stockManager.getStockData(any(), any(), any()) } returns CommonResult.Success(spyStockData())
        val forced = slot<Boolean>()

        UnifiedPriceService.getCryptoPrice("SPY", client = invalidSymbolClient(), forceRefresh = true)

        coVerify(exactly = 1) { stockManager.getStockData(any(), capture(forced), any()) }
        assertTrue("forceRefresh=true 必须传到美股回退，不能写死 false", forced.captured)
    }

    @Test
    fun `代币化美股回退默认不强制刷新_保持既有调用方行为`() = runBlocking {
        coEvery { stockManager.getStockData(any(), any(), any()) } returns CommonResult.Success(spyStockData())
        val forced = slot<Boolean>()

        UnifiedPriceService.getCryptoPrice("SPY", client = invalidSymbolClient())

        coVerify(exactly = 1) { stockManager.getStockData(any(), capture(forced), any()) }
        assertFalse("默认值 false，不改既有调用方行为", forced.captured)
    }

    @Test
    fun `getPrice的CRYPTO分支也透传forceRefresh`() = runBlocking {
        // 门面入口那一层从前是 getCryptoPrice(code)，forceRefresh 在这里就被丢了
        coEvery { stockManager.getStockData(any(), any(), any()) } returns CommonResult.Success(spyStockData())

        val result = UnifiedPriceService.getPrice(
            code = "SPY",
            type = AssetType.CRYPTO,
            forceRefresh = true
        )

        assertTrue(result.isSuccess)
        coVerify(exactly = 1) { stockManager.getStockData(any(), eq(true), any()) }
    }

    @Test
    fun `美股源返回零价时视为失败_不把零价当行情落库`() = runBlocking {
        coEvery { stockManager.getStockData(any(), any(), any()) } returns
            CommonResult.Success(spyStockData(0.0))

        val result = UnifiedPriceService.getCryptoPrice("SPY", client = invalidSymbolClient())

        assertTrue("0 价不是有效行情", result.isFailure)
        coVerify(exactly = 1) { stockManager.getStockData(any(), any(), any()) }
    }

    @Test
    fun `币安451地区封锁不回退美股源_保留失败语义`() = runBlocking {
        // 地区封锁是网络/访问层面的失败，不代表 SPY 在币安没有交易对。
        // 回退会把 451 静默伪装成成功，同步侧就清掉旧价的「上次更新未成功」标记。
        coEvery { stockManager.getStockData(any(), any(), any()) } returns CommonResult.Success(spyStockData())

        val result = UnifiedPriceService.getCryptoPrice("SPY", client = httpErrorClient(451))

        assertTrue("451 必须保持失败", result.isFailure)
        coVerify(exactly = 0) { stockManager.getStockData(any(), any(), any()) }
    }

    @Test
    fun `币安403访问被拒不回退美股源`() = runBlocking {
        coEvery { stockManager.getStockData(any(), any(), any()) } returns CommonResult.Success(spyStockData())

        val result = UnifiedPriceService.getCryptoPrice("SPY", client = httpErrorClient(403))

        assertTrue("403 必须保持失败", result.isFailure)
        coVerify(exactly = 0) { stockManager.getStockData(any(), any(), any()) }
    }

    @Test
    fun `币安网络失败或响应异常不回退美股源`() = runBlocking {
        coEvery { stockManager.getStockData(any(), any(), any()) } returns CommonResult.Success(spyStockData())

        assertTrue(
            "网络超时不是「没有这个交易对」的证据",
            UnifiedPriceService.getCryptoPrice("SPY", client = networkFailureClient()).isFailure
        )
        assertTrue(
            "响应格式异常也不是「没有这个交易对」的证据",
            UnifiedPriceService.getCryptoPrice("SPY", client = malformed200Client()).isFailure
        )
        coVerify(exactly = 0) { stockManager.getStockData(any(), any(), any()) }
    }

    @Test
    fun `已登记无效符号仍按无此交易对回退_并保持回退成功不计加密源失败`() = runBlocking {
        // 第一次 400 -1121 会把 SPY 登记进 nonTradableCodes；后续轮次不再发请求，
        // 但异常仍带 invalidSymbol=true，回退口径必须一致。
        coEvery { stockManager.getStockData(any(), any(), any()) } returns CommonResult.Success(spyStockData())
        UnifiedPriceService.resetSourceStats(0)

        val first = UnifiedPriceService.getCryptoPrice("SPY", client = invalidSymbolClient())
        val second = UnifiedPriceService.getCryptoPrice("SPY", client = ticker200Client("1"))

        assertTrue(first.isSuccess)
        assertTrue("缓存命中「已知无此交易对」也应继续回退", second.isSuccess)
        assertEquals(718.78, second.getOrThrow().price, 1e-9)
        coVerify(exactly = 2) { stockManager.getStockData(any(), any(), any()) }
        assertTrue(
            "回退成功不应产生加密源失败统计",
            UnifiedPriceService.cryptoSourceStatsSnapshot(0).isEmpty()
        )
    }
}
