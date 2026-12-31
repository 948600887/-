package com.example.stockdiary.network

import com.example.stockdiary.database.AssetType
import com.example.stockdiary.network.model.AssetPrice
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

/**
 * 行情门面里「稳定币 / 稳定币理财壳」取价路径，以及**币安熔断闸门接线**的回归。
 *
 * 前两条用例只覆盖稳定币（直接返回 1.0、不发网络请求），纯 JVM 即可跑通。
 * 后几条用假 [Interceptor] 驱动 [UnifiedPriceService.getCryptoPrice] 的真实请求路径，
 * 钉死「HTTP 451 地区封锁绝不能被当成成功」这条关键契约——它正是 2026-10-23 真机日志里
 * 暴露的 bug：451 被旧代码在 isSuccessful 检查前当成功处理，导致熔断永远顶不上地区封锁，
 * 地区封锁用户每轮同步都被 451 刷屏。
 */
class UnifiedPriceServiceTest {

    @Before
    fun resetGate() {
        // getCryptoPrice 会真去喂 BinanceHostGate；必须复位，否则漏给同 JVM 的其它测试类
        BinanceHostGate.resetForTesting()
        // 不可交易黑名单与价格缓存都是进程级单例：用例之间必须互不污染
        UnifiedPriceService.clearNonTradableForTesting()
        UnifiedPriceService.clearPriceCacheForTesting()
    }

    @After
    fun resetGateAfter() {
        BinanceHostGate.resetForTesting()
    }

    // ---------- 稳定币：直接 1.0，不发网络 ----------

    @Test
    fun 现货稳定币_USDT_按1美元返回_不查网络() = runBlocking {
        val result = UnifiedPriceService.getPrice("USDT", AssetType.CRYPTO)
        assertTrue("USDT 取价应成功", result.isSuccess)
        val price = result.getOrNull()
        assertTrue(price is AssetPrice.Crypto)
        assertEquals(1.0, (price as AssetPrice.Crypto).data.price, 1e-9)
    }

    @Test
    fun 稳定币理财壳_LDUSDT_按1美元返回_存量数据自愈() = runBlocking {
        val result = UnifiedPriceService.getPrice("LDUSDT", AssetType.CRYPTO)
        assertTrue("LDUSDT 取价应成功（底层为稳定币）", result.isSuccess)
        val price = result.getOrNull()
        assertTrue(price is AssetPrice.Crypto)
        assertEquals(1.0, (price as AssetPrice.Crypto).data.price, 1e-9)
    }

    @Test
    fun 白名单外命名疑似稳定币_NEWUSD_同步路径也按1美元计_与导入口径一致() = runBlocking {
        // NEWUSD 不在 BINANCE_STABLECOINS 白名单，但命名以 USD 结尾，由 isLikelyStablecoin
        // 的命名兜底命中。此前同步路径只用白名单，会退化成裸码查价 → 查不到 → 市值恒 0；
        // 现在同步路径统一走 isLikelyStablecoin，与导入路径口径一致，按 1.0 美元计。
        val result = UnifiedPriceService.getPrice("NEWUSD", AssetType.CRYPTO)
        assertTrue("NEWUSD 应被识别为稳定币并成功取价", result.isSuccess)
        val price = result.getOrNull()
        assertTrue(price is AssetPrice.Crypto)
        assertEquals(1.0, (price as AssetPrice.Crypto).data.price, 1e-9)
    }

    @Test
    fun `借币USDT抵押与负债_剥掉后缀按1美元计且不发网络`() = runBlocking {
        var hits = 0
        val neverHit = fakeClient(object : Interceptor {
            override fun intercept(chain: Interceptor.Chain): Response {
                hits++
                throw AssertionError("USDT#collateral / USDT#loan 不应发网络请求")
            }
        })

        for (code in listOf("USDT#collateral", "USDT#loan")) {
            val result = UnifiedPriceService.getCryptoPrice(code, client = neverHit)
            assertTrue("$code 应成功取价", result.isSuccess)
            assertEquals(1.0, result.getOrThrow().price, 1e-9)
            // 结果里的 code 保留原始形态（后缀是负债/抵押行的库内唯一键）
            assertEquals(code.uppercase(), result.getOrThrow().code)
        }
        assertEquals("稳定币短路口径不应发任何网络请求", 0, hits)
    }

    @Test
    fun `借币抵押USDCUSDT_剥后缀后仍按USDCUSDT查询_既有口径不变`() = runBlocking {
        var requested: String? = null
        val client = fakeClient(object : Interceptor {
            override fun intercept(chain: Interceptor.Chain): Response {
                requested = chain.request().url.queryParameter("symbol")
                val body = """{"symbol":"USDCUSDT","lastPrice":"1.0001","priceChange":"0",""" +
                    """"priceChangePercent":"0","highPrice":"1.0002","lowPrice":"0.9999","volume":"1000"}"""
                return Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(body.toResponseBody("application/json".toMediaType()))
                    .build()
            }
        })

        val result = UnifiedPriceService.getCryptoPrice("USDCUSDT#collateral", client = client)
        assertTrue("既有的 USDC 抵押行必须继续成功", result.isSuccess)
        assertEquals("请求的交易对与剥后缀前完全一致", "USDCUSDT", requested)
        assertEquals(1.0001, result.getOrThrow().price, 1e-9)
        assertEquals("USDCUSDT#collateral", result.getOrThrow().code)
    }

    @Test
    fun `LD1MBBDOGE走别名映射_按1MBABYDOGEUSDT取价`() = runBlocking {
        var requested: String? = null
        val client = fakeClient(object : Interceptor {
            override fun intercept(chain: Interceptor.Chain): Response {
                requested = chain.request().url.queryParameter("symbol")
                val body = """{"symbol":"1MBABYDOGEUSDT","lastPrice":"0.0000001","priceChange":"0",""" +
                    """"priceChangePercent":"0","highPrice":"0.0000001","lowPrice":"0.0000001","volume":"1000"}"""
                return Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(body.toResponseBody("application/json".toMediaType()))
                    .build()
            }
        })

        val result = UnifiedPriceService.getCryptoPrice("LD1MBBDOGE", client = client)
        assertTrue("旧 ticker 的理财壳应能取到价", result.isSuccess)
        assertEquals("1MBABYDOGEUSDT", requested)
        assertEquals(0.0000001, result.getOrThrow().price, 1e-9)
        // 资产代码不能被改写
        assertEquals("LD1MBBDOGE", result.getOrThrow().code)
    }

    // ---------- 假 Interceptor：模拟币安 ticker/24hr 的各类「网络语义」 ----------

    /** 合法 200：含 lastPrice，能被 [UnifiedPriceService] 正常解析 */
    private class Ticker200Interceptor : Interceptor {
        override fun intercept(chain: Interceptor.Chain): Response {
            val body = """{"lastPrice":"67000.00","priceChange":"100.00",""" +
                """"priceChangePercent":"0.15","highPrice":"68000.00",""" +
                """"lowPrice":"66000.00","volume":"100.0"}"""
            return Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(body.toResponseBody("application/json".toMediaType()))
                .build()
        }
    }

    /** 地区封锁 451：主机可达但本用户被拒，body 带币安的地区限制提示 */
    private class Ticker451Interceptor : Interceptor {
        override fun intercept(chain: Interceptor.Chain): Response {
            val body = """{"code":0,"msg":"Service unavailable from a restricted location."}"""
            return Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(451)
                .message("Unavailable For Legal Reasons")
                .body(body.toResponseBody("application/json".toMediaType()))
                .build()
        }
    }

    /** 业务错误 400：主机可达、符号非法，不应被当成「主机不可用」 */
    private class Ticker400Interceptor : Interceptor {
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
    }

    private fun fakeClient(interceptor: Interceptor): OkHttpClient =
        OkHttpClient.Builder().addInterceptor(interceptor).build()

    // ---------- 他域取消：等待方不能被别人的取消带着一起中断 ----------

    /**
     * 单飞去重里等待方 await 的是**别人的** deferred；持有者被取消时 finally 会
     * `deferred.cancel()`，等待方的 await 随之抛 CancellationException。
     * 原样重抛会把等待方所在作用域（手动刷新 / 后台 Worker）的这一轮取价无故截断。
     *
     * 这里在去重表里放一条已取消的 deferred 模拟该时刻，断言等待方自己接手取价成功。
     * 用 USDT（稳定币短路、不发网络）让断言只聚焦「取消隔离」本身。
     */
    @Test
    fun `getPrice 等待中的同标的请求被他域取消_自己接手取价而不中断自身`() = runBlocking {
        @Suppress("UNCHECKED_CAST")
        val pending = UnifiedPriceService::class.java
            .getDeclaredField("pendingRequests")
            .apply { isAccessible = true }
            .get(UnifiedPriceService) as java.util.concurrent.ConcurrentHashMap<
                String,
                kotlinx.coroutines.CompletableDeferred<Result<AssetPrice>>
            >
        val key = "CRYPTO_USDT"
        val foreign = kotlinx.coroutines.CompletableDeferred<Result<AssetPrice>>()
        pending[key] = foreign
        foreign.cancel()

        val result = UnifiedPriceService.getPrice("USDT", AssetType.CRYPTO, forceRefresh = true)

        assertTrue("他域取消不应截断等待方，应自己接手取价；实际=$result", result.isSuccess)
        val price = result.getOrNull()
        assertTrue(price is AssetPrice.Crypto)
        assertEquals(1.0, (price as AssetPrice.Crypto).data.price, 1e-9)
    }


    // ---------- 契约：200 成功喂 onSuccess，451 喂 onNetworkFailure，400 喂 onSuccess ----------

    @Test
    fun `getCryptoPrice 200成功喂onSuccess并解析价格`() = runBlocking {
        val result = UnifiedPriceService.getCryptoPrice("BTC", client = fakeClient(Ticker200Interceptor()))
        assertTrue("200 应解析成功", result.isSuccess)
        assertEquals(67000.0, result.getOrNull()!!.price, 1e-9)
        // 200 是真正成功：连续失败计数清零（这里本来就是 0，断言 0 是哨兵，防止有人把 200 改成不记账）
        assertEquals(0, BinanceHostGate.consecutiveFailuresForTesting())
        assertEquals(Phase.CLOSED, BinanceHostGate.phaseForTesting())
    }

    @Test
    fun `getCryptoPrice 收到451地区封锁必须喂onNetworkFailure而非onSuccess`() = runBlocking {
        // 关键回归：旧代码在 isSuccessful 检查前就调 onSuccess，把 451 当成功清零计数。
        // 这里断言 451 喂的是 onNetworkFailure（计数 +1，而非清零到 0）。
        val result = UnifiedPriceService.getCryptoPrice("BTC", client = fakeClient(Ticker451Interceptor()))
        assertTrue("451 业务上仍是失败", result.isFailure)

        assertEquals(
            "451 是主机可达但本用户被地区封锁，等同「主机不可用」：必须喂 onNetworkFailure（计数 +1）",
            1,
            BinanceHostGate.consecutiveFailuresForTesting()
        )
        assertEquals(Phase.CLOSED, BinanceHostGate.phaseForTesting()) // 仅 1 次，未达 FAIL_THRESHOLD，不熔断
        assertFalse("单发 451 未达阈值，UI 不应显示暂不可达", BinanceHostGate.isUnavailable())
    }

    @Test
    fun `getCryptoPrice 400业务错误仍喂onSuccess不误熔断`() = runBlocking {
        // 400（符号非法）是主机可达的正常业务错误，不应被当成「主机不可用」，必须喂 onSuccess。
        val result = UnifiedPriceService.getCryptoPrice("BTC", client = fakeClient(Ticker400Interceptor()))
        assertTrue("400 取不到价，业务上失败", result.isFailure)

        assertEquals(
            "400 主机可达，必须复位计数（喂 onSuccess），绝不能记成网络失败",
            0,
            BinanceHostGate.consecutiveFailuresForTesting()
        )
        assertEquals(Phase.CLOSED, BinanceHostGate.phaseForTesting())
    }

    @Test
    fun `getCryptoPrice 连续451达阈值触发熔断短路`() = runBlocking {
        // 模拟地区封锁用户：连续 FAIL_THRESHOLD 次 451 必须触发熔断（OPEN），之后 tryAcquireProbe 短路、
        // UI 显示「币安暂不可达」，而不是每轮每个币都白打一次 451、还各计一次同步失败。
        repeat(BinanceHostGate.FAIL_THRESHOLD) {
            UnifiedPriceService.getCryptoPrice("BTC", client = fakeClient(Ticker451Interceptor()))
        }
        assertEquals(Phase.OPEN, BinanceHostGate.phaseForTesting())
        assertTrue("连续 451 达阈值后应显示「币安暂不可达」", BinanceHostGate.isUnavailable())
        assertEquals(1, BinanceHostGate.blockCountForTesting())
        // 451 喂的是 REGION_BLOCKED：据此熔断即粘死，之后不再每轮空探（灭掉无限 5min 循环）。
        assertTrue(
            "连续 451 据此熔断后必须打粘性地区封锁标记，永久拒探测",
            BinanceHostGate.regionBlockedForTesting()
        )
    }

    @Test
    fun `getCryptoPrice 地区封锁熔断后冷却过期仍不空探`() = runBlocking {
        // 连续 451 熔断并粘死；即便冷却早已过期，getCryptoPrice 也不应再对各币发 451 探测
        // （否则地区封锁用户每轮同步仍被 451 刷屏）。用一个「先 451 后 200」的拦截器验证：
        // 粘死后，即便探测器后续换成可用节点，本次进程内也不会被放行去探测。
        repeat(BinanceHostGate.FAIL_THRESHOLD) {
            UnifiedPriceService.getCryptoPrice("BTC", client = fakeClient(Ticker451Interceptor()))
        }
        assertTrue(BinanceHostGate.regionBlockedForTesting())

        // blockedUntil 早已过期（用远超冷却的 now 调 tryAcquireProbe，模拟下一轮同步），
        // 粘死状态下必须仍拒绝——这就是「不再无限空探」的钉死点。
        val longAfter = System.currentTimeMillis() + BinanceHostGate.COOLDOWN_MS * 100
        assertFalse(
            "地区封锁粘死后，冷却过期也不该再对币安发探测请求",
            BinanceHostGate.tryAcquireProbe(longAfter)
        )
    }

    // ---------- 候选交易对重试（WBETH 修复的核心契约） ----------

    /**
     * 主候选 400（非法符号）、兜底候选 200 命中：模拟 WBETH 的真实场景——
     * WBETH 被误判成已是交易对，主候选 `WBETH` 在币安回 400，必须自动落到
     * 兜底 `WBETHUSDT` 取到价。
     *
     * 钉死这条：2026-10-24 真机日志里 WBETH 连续多轮同步都失败（币安 -1121 Invalid symbol），
     * 根因就是没有这道兜底。修复后它应成功且只多花一个请求（不会让正常币也重试）。
     */
    private class TickerWbethRetryInterceptor : Interceptor {
        override fun intercept(chain: Interceptor.Chain): Response {
            val symbol = chain.request().url.queryParameter("symbol") ?: ""
            return if (symbol == "WBETHUSDT") {
                // 兜底候选命中：返回合法 200
                val body = """{"lastPrice":"2700.00","priceChange":"10.00",""" +
                    """"priceChangePercent":"0.37","highPrice":"2800.00",""" +
                    """"lowPrice":"2600.00","volume":"50.0"}"""
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(body.toResponseBody("application/json".toMediaType()))
                    .build()
            } else {
                // 主候选（WBETH 等）非法符号：400，触发重试
                val body = """{"code":-1121,"msg":"Invalid symbol"}"""
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(400)
                    .message("Bad Request")
                    .body(body.toResponseBody("application/json".toMediaType()))
                    .build()
            }
        }
    }

    @Test
    fun `getCryptoPrice WBETH主候选400兜底WBETHUSDT200命中`() = runBlocking {
        val result = UnifiedPriceService.getCryptoPrice("WBETH", client = fakeClient(TickerWbethRetryInterceptor()))
        assertTrue("主候选 400 后必须落到 WBETHUSDT 取到价", result.isSuccess)
        assertEquals(2700.0, result.getOrNull()!!.price, 1e-9)
        // 兜底命中是真正的 2xx 成功：连续失败计数清零（不被 400 误判成网络失败）
        assertEquals(0, BinanceHostGate.consecutiveFailuresForTesting())
        assertEquals(Phase.CLOSED, BinanceHostGate.phaseForTesting())
    }

    /**
     * 锁仓路径的 WBETH 兜底：LDWBETH 剥出底层 WBETH，底层同样以报价币 ETH 结尾被误判成交易对，
     * 必须也走 cryptoSymbolCandidates 落到 WBETHUSDT 兜底取到价。钉死 5594703 只修了非锁仓分支、
     * 漏了锁仓分支的回归（2026-10-26 真机日志 LDWBETH 连续多轮同步 400、刷新「失败 3」之一）。
     */
    @Test
    fun `getCryptoPrice LDWBETH锁仓底层WBETH主候选400兜底WBETHUSDT200命中`() = runBlocking {
        val result = UnifiedPriceService.getCryptoPrice("LDWBETH", client = fakeClient(TickerWbethRetryInterceptor()))
        assertTrue("锁仓底层 WBETH 主候选 400 后必须落到 WBETHUSDT 取到价", result.isSuccess)
        assertEquals(2700.0, result.getOrNull()!!.price, 1e-9)
        // 兜底命中是真正的 2xx 成功：连续失败计数清零（不被 400 误判成网络失败）
        assertEquals(0, BinanceHostGate.consecutiveFailuresForTesting())
        assertEquals(Phase.CLOSED, BinanceHostGate.phaseForTesting())
    }

    // ---------- 取消 / 切后台中断：不算「主机不可达」，绝不能喂熔断 ----------

    @Test
    fun isCancellationArtifact_OkHttp取消抛Canceled算我们自己放弃() {
        // 切后台(onStop)取消同步 → OkHttp 以 IOException("Canceled") 收尾：
        // 这是我们主动放弃，不是主机不可达的证据，不能计入熔断。
        assertTrue(isCancellationArtifact(java.io.IOException("Canceled")))
    }

    @Test
    fun isCancellationArtifact_协程取消异常算我们自己放弃() {
        assertTrue(isCancellationArtifact(kotlinx.coroutines.CancellationException("canceled by onStop")))
    }

    @Test
    fun isCancellationArtifact_真实超时不算我们自己放弃() {
        // 带 timeout 语义的是真的等到超时，是网络状况的证据（是否该计入由调用方
        // 另用 currentCoroutineContext().isActive 判定），这里不能排除。
        assertFalse(isCancellationArtifact(java.io.InterruptedIOException("timeout")))
        assertFalse(isCancellationArtifact(java.net.SocketTimeoutException("timeout")))
        assertFalse(isCancellationArtifact(java.net.ConnectException("failed to connect")))
        assertFalse(isCancellationArtifact(java.net.UnknownHostException("data-api.binance.vision")))
    }

    @Test
    fun `getCryptoPrice 普通无盘符号 SHIB2 归为不可交易而非每轮失败`() = runBlocking {
        // SHIB2USDT 在币安现货不存在（真实是 SHIBUSDT）。SHIB2 绝不能映射成 SHIB：
        // 两者在持仓里是独立记录，映射会给本无行情的记录安上 SHIB 的价格、把总资产算重。
        // 正确口径是「不可交易」——不计同步失败，登记黑名单后后续轮次不再每轮 400。
        val result = UnifiedPriceService.getCryptoPrice("SHIB2", client = fakeClient(Ticker400Interceptor()))
        assertTrue("无盘符号应是失败结果（不是成功）", result.isFailure)
        assertTrue(
            "SHIB2 的 -1121 必须归为不可交易（不计同步失败）",
            NonTradableAssetException.isNonTradable(result.exceptionOrNull())
        )
        // 400 是主机可达的正常业务错误：不喂 onNetworkFailure，计数保持 0
        assertEquals(0, BinanceHostGate.consecutiveFailuresForTesting())
        assertEquals(Phase.CLOSED, BinanceHostGate.phaseForTesting())

        // 黑名单生效：第二次直接短路，一个网络请求都不发
        var hits = 0
        val neverHit = fakeClient(object : Interceptor {
            override fun intercept(chain: Interceptor.Chain): Response {
                hits++
                throw AssertionError("已登记不可交易的 SHIB2 不应再发请求")
            }
        })
        val again = UnifiedPriceService.getCryptoPrice("SHIB2", client = neverHit)
        assertEquals("黑名单命中应短路，不再发网络请求", 0, hits)
        assertTrue(NonTradableAssetException.isNonTradable(again.exceptionOrNull()))
    }

    /**
     * LD 理财/锁仓产品的底层交易对在币安现货根本没有可交易对（如 LDSHIB2 这类币安
     * 理财持仓但无 USDT 现货盘）时，底层返回 -1121 Invalid symbol：这是「底层无行情」而非同步
     * 故障，必须归为 [NonTradableAssetException]，让同步侧不计入失败数。否则每轮同步都会把
     * 这条真实持有的理财持仓当成"失败"骚扰用户。
     */
    @Test
    fun `getCryptoPrice LD底层无交易对返回不可交易而非失败`() = runBlocking {
        BinanceHostGate.resetForTesting()
        val result = UnifiedPriceService.getCryptoPrice("LDSHIB2", client = fakeClient(Ticker400Interceptor()))
        // 业务上仍是失败结果（不是成功），但必须是「不可交易」语义
        assertTrue("LD 底层无行情应是失败结果", result.isFailure)
        assertTrue(
            "LD 底层 -1121 必须归为不可交易（不计同步失败）",
            NonTradableAssetException.isNonTradable(result.exceptionOrNull())
        )
        // 底层无行情不是网络故障：不喂 onNetworkFailure，计数保持 0、相位仍 CLOSED
        assertEquals(0, BinanceHostGate.consecutiveFailuresForTesting())
        assertEquals(Phase.CLOSED, BinanceHostGate.phaseForTesting())
    }

    @Test
    fun `币安单只行情lastPrice为0或非法时按失败处理_不写0价`() = runBlocking {
        val zeroClient = fakeClient(object : Interceptor {
            override fun intercept(chain: Interceptor.Chain): Response {
                val body = """{"lastPrice":"0.00000000","priceChange":"0"}"""
                return Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(body.toResponseBody("application/json".toMediaType()))
                    .build()
            }
        })
        val zero = UnifiedPriceService.getCryptoPrice("BTC", client = zeroClient)
        assertTrue("lastPrice=0 必须拒绝而不是当成功结果", zero.isFailure)

        val badClient = fakeClient(object : Interceptor {
            override fun intercept(chain: Interceptor.Chain): Response {
                val body = """{"lastPrice":"NaN","priceChange":"0"}"""
                return Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(body.toResponseBody("application/json".toMediaType()))
                    .build()
            }
        })
        assertTrue(
            "非数字/非有限价格必须拒绝",
            UnifiedPriceService.getCryptoPrice("ETH", client = badClient).isFailure
        )
    }
}
