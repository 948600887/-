package com.example.stockdiary.data

import com.example.stockdiary.data.repository.AssetRepository
import com.example.stockdiary.data.repository.DividendRepository
import com.example.stockdiary.data.price.StockDataManager
import com.example.stockdiary.data.sync.AssetSyncManager
import com.example.stockdiary.data.repository.AssetSyncFailureStore
import com.example.stockdiary.data.sync.SyncBudget
import com.example.stockdiary.data.price.SKIP_REASON_FUND_NAV_STALE
import android.content.Context
import com.example.stockdiary.database.Asset
import com.example.stockdiary.database.AssetType
import com.example.stockdiary.common.ApiManager
import com.example.stockdiary.data.price.SourceStats
import com.example.stockdiary.network.UnifiedPriceService
import com.example.stockdiary.network.EastmoneyDelistedQuoteApi
import com.example.stockdiary.network.BinanceHostUnavailableException
import com.example.stockdiary.network.NonTradableAssetException
import com.example.stockdiary.network.model.AssetPrice
import com.example.stockdiary.network.model.CryptoData
import com.example.stockdiary.network.model.FundData
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.slot
import io.mockk.unmockkAll
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Test
import java.util.Collections

/**
 * [AssetSyncManager] 手动/后台两条路径的行为契约回归。
 *
 * ## 为什么值得单测
 *
 * 这次「点刷新黑屏闪退」修复给 `syncAllAssets` 加了两个机制：**手动刷新互斥锁**
 * 与**时间预算**。判据是 `startTime <= 0` 视为手动刷新：
 *
 * - 手动路径套互斥锁 + 70 秒默认预算（[SyncBudget.MANUAL_SYNC_TIME_LIMIT_MS]，压在实测 ~83 秒 LMK 阈值之下）；
 * - 后台 [PriceSyncWorker] 传自己的 startTime 与 9 分钟上限，**两项都不套**——
 *   让用户点下的刷新排在 Worker 后面（最多 9 分钟）比叠加更糟。
 *
 * 这个「分流」目前没有任何测试兜底：一旦有人把 Worker 也套上互斥锁，或者把
 * 90 秒默认预算错按到 Worker 头上，编译照过、日常使用也未必立刻可见，
 * 但线上就是「刷新排队 9 分钟」或「后台同步被手动预算掐断」。这里用行为
 * （锁的串行/ bypass）加接线（预算入参）两个方向钉死。
 *
 * 测试里全部走**场外基金**（`fund_` 前缀 + OTC 代码）：分红批量预取对 OTC
 * 直接返回空（不走东财），逐标的路由到 [UnifiedPriceService]，桩掉它之后
 * 整条链路不碰 Room / OkHttp，JVM 单测可跑。
 *
 * Main 调度器装 [Dispatchers.Unconfined]：进度回调要 `withContext(Dispatchers.Main)`
 * 回主线程更新 StateFlow，而本测试有多个 IO 协程并发回调，用 Unconfined
 * 就地执行，避免测试调度器的线程约束。
 */
class AssetSyncManagerTest {

    companion object {
        @BeforeClass
        @JvmStatic
        fun setupMain() {
            Dispatchers.setMain(Dispatchers.Unconfined)
        }

        @AfterClass
        @JvmStatic
        fun resetMainDispatcher() {
            Dispatchers.resetMain()
        }
    }

    private val context = mockk<Context>(relaxed = true)
    private val repository = mockk<com.example.stockdiary.data.repository.AssetRepository>(relaxed = true)
    private val stockDataManager = mockk<StockDataManager>(relaxed = true)
    private val dividendRepository = mockk<DividendRepository>(relaxed = true)

    /** 事件流水：记录每个标的的进入/离开时机，用来断言串行与并发 */
    private val events = Collections.synchronizedList(mutableListOf<String>())

    @Before
    fun setUp() {
        events.clear()
        mockkObject(StockDataManager.Companion)
        every { StockDataManager.getInstance(any()) } returns stockDataManager
        mockkObject(DividendRepository.Companion)
        every { DividendRepository.getInstance(any()) } returns dividendRepository
        mockkObject(UnifiedPriceService)
        // 源统计的轮次接口在编排器里被调用；object 被 mockk 后必须显式给出默认行为
        every { UnifiedPriceService.resetSourceStats() } returns Unit
        every { UnifiedPriceService.cryptoSourceStatsSnapshot() } returns emptyList()
    }

    @After
    fun tearDown() {
        unmockkAll()
    }

    private fun fundAsset(symbol: String) = Asset(
        name = "基金-$symbol",
        type = AssetType.FUND,
        symbol = symbol,
        account = "默认",
        balance = 100.0
    )

    private fun fundPrice(code: String) = AssetPrice.Fund(
        FundData(code = code, name = "测试基金", price = 1.5, change = 0.01, changePercent = 0.67)
    )

    /**
     * 阻塞式桩：进入时记事件、挂起在 gate 上、离开时再记一条。
     *
     * 注意 [UnifiedPriceService.getPrice] 的返回类型是 **kotlin.Result**
     * （那个文件没有 import common.Result），所以这里用 kotlin 的 Result.success，
     * 不要 import com.example.stockdiary.common.Result 把它遮掉。
     */
    private fun stubBlocking(code: String, gate: CompletableDeferred<Unit>) {
        coEvery { UnifiedPriceService.getPrice(code, AssetType.FUND, any()) } coAnswers {
            events += "enter-$code"
            gate.await()
            events += "exit-$code"
            Result.success(fundPrice(code))
        }
    }

    /**
     * 挂起式轮询（不能用 Thread.sleep：那会堵住 runBlocking 的事件循环，
     * sync1/sync2 这两个 async 子协程永远得不到调度，测试会退化成恒真）
     */
    private suspend fun awaitUntil(timeoutMs: Long = 3000, cond: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (cond()) return true
            delay(10)
        }
        return cond()
    }

    @Test
    fun `同步结果携带源统计与总耗时`() = runBlocking {
        coEvery { UnifiedPriceService.getPrice(any(), AssetType.FUND, any()) } returns
            Result.success(fundPrice("010001"))
        // 源统计按 roundId 隔离：编排器取的是「本轮快照」，任意轮号都返回这份桩数据
        // 源级失败要出现在提示里：本轮该源**没有任何成功**（有成功就算逐只回补成功，
        // 按口径不算异常，见 SyncResultHealthTest 的同名用例）
        every { stockDataManager.sourceStatsSnapshot(any()) } returns listOf(
            SourceStats(
                source = ApiManager.API_SINA,
                success = 0,
                sourceLevelFailure = 2,
                symbolLevelFailure = 3,
                durationMs = 120,
                lastFailureReason = "连接超时"
            )
        )

        val result = AssetSyncManager.syncAllAssets(
            context, repository, listOf(fundAsset("fund_010001")), {}, forceRefresh = true
        )

        assertEquals(1, result.sourceStats.size)
        assertEquals(ApiManager.API_SINA, result.sourceStats[0].source)
        assertEquals(2, result.sourceStats[0].sourceLevelFailure)
        assertEquals(3, result.sourceStats[0].symbolLevelFailure)
        assertEquals(120L, result.sourceStats[0].durationMs)
        assertEquals("连接超时", result.sourceStats[0].lastFailureReason)
        assertTrue("总耗时不能为负", result.elapsedMs >= 0)
        assertTrue("源级失败要出现在给用户的提示里", result.sourceHealthHint.contains("新浪财经"))
    }

    @Test
    fun `两个手动刷新串行_第二次在互斥锁上排队`() = runBlocking {
        val gate1 = CompletableDeferred<Unit>()
        val gate2 = CompletableDeferred<Unit>()
        stubBlocking("010001", gate1)
        stubBlocking("010002", gate2)

        val sync1 = async {
            AssetSyncManager.syncAllAssets(
                context, repository, listOf(fundAsset("fund_010001")), {}, forceRefresh = true
            )
        }
        // 等第一次刷新真正进入抓取，再发起第二次
        awaitUntil { events.contains("enter-010001") }

        val sync2 = async {
            AssetSyncManager.syncAllAssets(
                context, repository, listOf(fundAsset("fund_010002")), {}, forceRefresh = true
            )
        }
        // 给 sync2 充分机会去抢锁（挂起让出事件循环，它真的会开始跑）：
        // 它必须还等在锁外，一个标的都没开始
        delay(300)
        assertTrue(
            "第二个手动刷新应仍在互斥锁上排队，实际事件=$events",
            events.none { it.startsWith("enter-010002") || it.startsWith("exit-010002") }
        )

        gate1.complete(Unit)
        val result1 = withTimeout(5000) { sync1.await() }
        // 第一个跑完释放锁，第二个这才获准进入
        assertTrue("锁释放后第二个刷新应开始抓取", awaitUntil { events.contains("enter-010002") })
        gate2.complete(Unit)
        val result2 = withTimeout(5000) { sync2.await() }

        assertEquals(1, result1.successCount)
        assertEquals(1, result2.successCount)
        // 严格串行：第一个完全结束之后第二个才开始
        assertEquals(listOf("enter-010001", "exit-010001", "enter-010002", "exit-010002"), events)
    }

    @Test
    fun `后台 Worker 不拿互斥锁_手动刷新卡住时 Worker 照样跑完`() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        stubBlocking("010001", gate)
        // Worker 的桩不阻塞，但同样记事件，供下面的时序断言使用
        coEvery { UnifiedPriceService.getPrice("010002", AssetType.FUND, any()) } coAnswers {
            events += "enter-010002"
            events += "exit-010002"
            Result.success(fundPrice("010002"))
        }

        // 手动刷新：进去就卡在 gate 上，持锁不放
        val sync1 = async {
            AssetSyncManager.syncAllAssets(
                context, repository, listOf(fundAsset("fund_010001")), {}, forceRefresh = true
            )
        }
        awaitUntil { events.contains("enter-010001") }

        // 后台 Worker：传 startTime + 自己的 9 分钟上限
        val workerStart = System.currentTimeMillis()
        val sync2 = async {
            AssetSyncManager.syncAllAssets(
                context = context,
                repository = repository,
                assets = listOf(fundAsset("fund_010002")),
                onProgress = {},
                forceRefresh = true,
                startTime = workerStart,
                timeLimitMs = 9 * 60 * 1000L
            )
        }
        // 手动刷新还卡着：Worker 必须已经跑完，没有被互斥锁挡住
        val workerResult = withTimeout(5000) { sync2.await() }
        assertEquals(1, workerResult.successCount)
        assertTrue("Worker 应在手动刷新持锁期间完成", events.contains("exit-010002"))
        assertTrue("手动刷新此刻仍应卡在抓取里", events.contains("enter-010001") && !events.contains("exit-010001"))

        gate.complete(Unit)
        val manualResult = withTimeout(5000) { sync1.await() }
        // 手动刷新恢复后也应正常收尾（互斥锁已释放，结果完整）
        assertEquals(1, manualResult.successCount)
        assertTrue(manualResult.truncatedByTimeLimit.not())
    }

    @Test
    fun `手动刷新套 90 秒默认预算_Worker 用调用方传入的上限`() = runBlocking {
        // 预算规则本身由 SyncBudgetTest 钉死；这里验证的是 syncAllAssets 的**接线**：
        // 两条路径分别把哪个 timeLimitMs 交给了预算判定与预取子预算
        mockkObject(SyncBudget)
        every { SyncBudget.isExceeded(any(), any(), any()) } returns false
        every { SyncBudget.prefetchPhaseBudget(any()) } returns 0L
        val quickPrice = Result.success(fundPrice("010001"))
        coEvery { UnifiedPriceService.getPrice(any(), AssetType.FUND, any()) } returns quickPrice

        // 手动（不传 startTime）
        AssetSyncManager.syncAllAssets(
            context, repository, listOf(fundAsset("fund_010001")), {}, forceRefresh = true
        )
        verify { SyncBudget.prefetchPhaseBudget(SyncBudget.MANUAL_SYNC_TIME_LIMIT_MS) }
        verify { SyncBudget.isExceeded(any(), eq(SyncBudget.MANUAL_SYNC_TIME_LIMIT_MS), any()) }

        // 后台 Worker（传 startTime + 自己的上限）
        // startTime 必须用当前时刻：若传远古时间戳（如 12345L），看门狗算出的 remaining
        // 立即 <=0 并短路（不调 isExceeded）且会取消刚创建的 job，job 里的预算检查
        // 可能来不及执行就返回，导致下面的 verify 偶发失败（与真实 Worker 传当前时刻一致）。
        AssetSyncManager.syncAllAssets(
            context, repository, listOf(fundAsset("fund_010002")), {}, forceRefresh = true,
            startTime = System.currentTimeMillis(), timeLimitMs = 540_000L
        )
        verify { SyncBudget.prefetchPhaseBudget(540_000L) }
        verify { SyncBudget.isExceeded(any(), eq(540_000L), any()) }
    }

    @Test
    fun `达到时间预算时未开始的标的被跳过_结果带截断标记`() = runBlocking {
        mockkObject(SyncBudget)
        every { SyncBudget.isExceeded(any(), any(), any()) } returns true
        // mockkObject 之后对象上所有方法都是桩：不打桩的调用会直接抛，
        // 预取子预算这一路也要给答案（返回 0 = 预取阶段不设限）
        every { SyncBudget.prefetchPhaseBudget(any()) } returns 0L

        val result = AssetSyncManager.syncAllAssets(
            context,
            repository,
            listOf(fundAsset("fund_010001"), fundAsset("fund_010002")),
            {},
            forceRefresh = true
        )

        assertTrue("截断标记必须透传到 SyncResult，调用方靠它提示用户", result.truncatedByTimeLimit)
        assertEquals(0, result.successCount)
        // 预算已尽：一个网络请求都不该再发
        coVerify(exactly = 0) { UnifiedPriceService.getPrice(any(), any(), any()) }
    }

    // ---------- 退后台取消在途手动同步（B3） ----------

    @Test
    fun `无在途手动同步时取消是 no-op`() = runBlocking {
        AssetSyncManager.resetForTesting()
        assertNull("复位后不该有在途句柄", AssetSyncManager.activeManualSyncJobForTesting())
        // 没有在途同步：取消直接返回，不抛、不改状态
        AssetSyncManager.cancelActiveManualSync("无在途时取消")
        assertNull("no-op 取消不该凭空造出句柄", AssetSyncManager.activeManualSyncJobForTesting())
    }

    @Test
    fun `有在途手动同步时取消_真的取消且 finally 清空句柄`() = runBlocking {
        AssetSyncManager.resetForTesting()
        val gate = CompletableDeferred<Unit>()
        stubBlocking("010001", gate)

        val syncJob = async(Dispatchers.Default) {
            AssetSyncManager.syncAllAssets(
                context, repository, listOf(fundAsset("fund_010001")), {}, forceRefresh = true
            )
        }
        // 等它真正进入抓取并登记在途句柄（manualSyncMutex 块内置上）
        assertTrue(
            "手动同步应登记在途句柄",
            awaitUntil { AssetSyncManager.activeManualSyncJobForTesting() != null }
        )
        assertNotNull(AssetSyncManager.activeManualSyncJobForTesting())

        // 退后台取消：取消 activeManualSyncJob（= 这个 syncJob）
        AssetSyncManager.cancelActiveManualSync("测试取消在途手动同步")

        // 取消后协程应变为已取消（await 立即返回、同步立即收尾）
        assertTrue("取消后手动同步协程应已取消", awaitUntil { !syncJob.isActive })
        assertTrue(syncJob.isCancelled)
        // syncAllAssets 的 finally 会清空句柄，避免泄漏/误伤下次
        assertTrue(
            "finally 应清空在途句柄",
            awaitUntil { AssetSyncManager.activeManualSyncJobForTesting() == null }
        )

        // 收尾：放行 gate，让被取消的链路彻底结束（避免悬挂协程）。
        // 末尾 .let{} 令 runBlocking 块返回 Unit，满足 JUnit「测试方法返回 void」约定。
        gate.complete(Unit)
        runCatching { withTimeout(5000) { syncJob.await() } }.let { }
    }

    // ---------- 熔断期跳过不计失败（BinanceHostGate 的原始目的） ----------

    @Test
    fun `熔断期加密货币跳过不计失败_不触发同步失败通知`() = runBlocking {
        // 币安主机级熔断期间，UnifiedPriceService 对加密货币返回 BinanceHostUnavailableException；
        // syncSingleAsset 必须走 isUnavailable(lastError) 分支：不计 failedCount、不计 errorType、
        // 不推高「同步多次失败」通知——这是熔断器存在的原始目的，任何改动都不该破。
        val crypto = Asset(
            name = "BTC", type = AssetType.CRYPTO, symbol = "BTCUSDT",
            account = "币安", balance = 1.0
        )
        coEvery {
            UnifiedPriceService.getPrice("BTCUSDT", AssetType.CRYPTO, any(), any(), any())
        } returns Result.failure(BinanceHostUnavailableException("币安接口连续失败，已暂停访问 300 秒"))

        val result = AssetSyncManager.syncAllAssets(
            context, repository, listOf(crypto), {}, forceRefresh = true
        )

        // 跳过而非失败：不计成功也不计失败，无可重试错误，无主导错误类型
        assertEquals(0, result.successCount)
        assertEquals(0, result.failedCount)
        assertTrue("熔断跳过不该产生可重试错误", !result.hasRetryableErrors)
        assertNull("熔断跳过不该计入任何错误类型（否则触发误导性通知）", result.dominantErrorType)
    }

    // ---------- 稳定币 1.0 短路必须被视为有效更新 ----------

    /**
     * 稳定币按 1.0 计价时，批量预取会直接把 `AssetPrice.Crypto(price=1.0)` 回填进 map。
     * 编排器必须把它当**成功**落库——`AssetRepository.updatePricesInTransaction` 写库时
     * 用 `System.currentTimeMillis()` 刷新 `lastSyncTime`，卡片才不会把 1.0 的稳定币
     * 误判成「超过 24 小时未更新」。
     *
     * 落库 key 仍必须是带 `#collateral` 后缀的原始 symbol：查价口径剥后缀，库内唯一键不剥。
     */
    @Test
    fun `稳定币按 1_0 计价的批量结果算成功并落库`() = runBlocking {
        every { stockDataManager.isNetworkAvailableNow() } returns true
        val usdt = Asset(
            name = "USDT", type = AssetType.CRYPTO, symbol = "USDT#collateral",
            account = "币安", balance = 367.18
        )
        val stable = AssetPrice.Crypto(
            CryptoData(
                code = "USDT#COLLATERAL", name = "USDT#COLLATERAL",
                price = 1.0, change = null, changePercent = null
            )
        )
        coEvery { UnifiedPriceService.prewarmCryptoPrices(any(), any(), any(), any()) } returns
            Result.success(mapOf("USDT#collateral" to stable))

        val result = AssetSyncManager.syncAllAssets(
            context, repository, listOf(usdt), {}, forceRefresh = true
        )

        assertEquals("稳定币 1.0 是有效更新，必须计成功", 1, result.successCount)
        assertEquals(0, result.failedCount)

        val slot = slot<List<com.example.stockdiary.data.contract.PendingPriceWrite>>()
        coVerify { repository.updatePricesInTransaction(capture(slot)) }
        val write = slot.captured.single()
        assertEquals("USDT#collateral", write.symbol)
        assertEquals(1.0, write.price, 1e-9)
    }

    /**
     * 反向护栏：真正的不可交易标的（`NonTradableAssetException`）仍按「跳过」处理——
     * 既不落库（不刷新 lastSyncTime、不把旧价伪装成新价），也不计失败推高失败通知。
     * 稳定币的 1.0 短路不得把这类标的顺带放过。
     */
    @Test
    fun `不可交易标的仍跳过_不落库也不计失败`() = runBlocking {
        every { stockDataManager.isNetworkAvailableNow() } returns true
        val shib = Asset(
            name = "SHIB2", type = AssetType.CRYPTO, symbol = "SHIB2",
            account = "币安", balance = 1.0
        )
        coEvery { UnifiedPriceService.prewarmCryptoPrices(any(), any(), any(), any()) } returns
            Result.success(emptyMap())
        coEvery { UnifiedPriceService.getPrice("SHIB2", AssetType.CRYPTO, any(), any(), any()) } returns
            Result.failure(NonTradableAssetException("SHIB2 在币安现货无交易对"))

        val result = AssetSyncManager.syncAllAssets(
            context, repository, listOf(shib), {}, forceRefresh = true
        )

        assertEquals(0, result.successCount)
        assertEquals(0, result.failedCount)
        coVerify(exactly = 0) { repository.updatePricesInTransaction(any()) }
    }

    // ---------- 退市兜底只能服务股票，不得吞掉 400/420 号段的场外基金 ----------

    /**
     * 回归：手动以 FUND 类型录入 400030 / 420102，`normalizeSymbol` 会落成
     * `bj400030` / `bj420102`（400/420 既是老三板号段，也是天天基金场外代码）。
     *
     * 这类标的**不是**退市股，东财股票 K 线里没有它的行情：若走进退市兜底，
     * 轻则白等一次请求，重则把 K 线里的数字当基金净值写进库、污染净资产。
     * 因此退市兜底必须加类型闸（只服务 STOCK），FUND 一律走基金分支：
     * 剥掉 `bj` 前缀、用纯数字代码 `400030` 走天天基金净值。
     */
    @Test
    fun `FUND 类型 400 号段场外基金不走退市兜底_按基金净值落价`() = runBlocking {
        every { stockDataManager.isNetworkAvailableNow() } returns true
        mockkObject(EastmoneyDelistedQuoteApi)
        coEvery { UnifiedPriceService.getPrice("400030", AssetType.FUND, any()) } returns
            Result.success(fundPrice("400030"))

        val otcFund = Asset(
            name = "东方添益债券", type = AssetType.FUND, symbol = "bj400030",
            account = "默认", balance = 1000.0
        )
        val result = AssetSyncManager.syncAllAssets(
            context, repository, listOf(otcFund), {}, forceRefresh = true
        )

        coVerify(exactly = 0) { EastmoneyDelistedQuoteApi.fetchLastClose(any(), any()) }

        val slot = slot<List<com.example.stockdiary.data.contract.PendingPriceWrite>>()
        coVerify { repository.updatePricesInTransaction(capture(slot)) }
        val write = slot.captured.single()
        assertEquals("落库 key 必须保留原始 symbol", "bj400030", write.symbol)
        assertEquals("必须落基金净值，不能落东财股票 K 线价", 1.5, write.price, 1e-9)
        assertEquals(1, result.successCount)
        assertEquals(0, result.failedCount)
    }

    /**
     * 收尾必须 flush：不足一批的落价意图也要写库。
     *
     * 背景：SyncPriceWriter 只在攒满 PRICE_WRITE_BATCH_SIZE(8) 条时才批量写一次。
     * 若收尾不调用 flushAll，每轮同步尾部最多 7 个**已经抓到**的价格会被静默丢弃——
     * 而标的处理顺序基本固定，被丢的往往总是同一批持仓，它们的现价会长期停在旧值，
     * 用户看到「刷了但某个持仓价格不动」，日志里却毫无痕迹。
     *
     * 这里用 3 个标的（< 批大小 8）钉死：若少了收尾 flush，
     * updatePricesInTransaction 一次都不会被调用，本测试直接失败。
     */
    @Test
    fun `收尾flush_不足一批的价格也要落库`() = runBlocking {
        val codes = listOf("010001", "010002", "010003")
        codes.forEach { code ->
            coEvery { UnifiedPriceService.getPrice(code, AssetType.FUND, any()) } coAnswers {
                Result.success(fundPrice(code))
            }
        }

        val result = AssetSyncManager.syncAllAssets(
            context, repository, codes.map { fundAsset("fund_$it") }, {}, forceRefresh = true
        )

        assertEquals(3, result.successCount)

        // 捕获批量落库的入参：必须被调用，且 3 条一条不少。
        // 用集合而非有序列表断言：三个标的是并发抓取的，完成顺序不固定。
        val slot = slot<List<com.example.stockdiary.data.contract.PendingPriceWrite>>()
        coVerify { repository.updatePricesInTransaction(capture(slot)) }
        val writes = slot.captured
        assertEquals("不足一批的落价意图被丢弃了", 3, writes.size)
        assertEquals(
            setOf("fund_010001", "fund_010002", "fund_010003"),
            writes.map { it.symbol }.toSet()
        )
        assertTrue("价格应原样写入", writes.all { it.price == 1.5 })
    }

    /**
     * 取消（退后台 / VM 销毁）时也必须 flush：已抓到但不足一批的价格不能白抓。
     *
     * SyncPriceWriter 的 KDoc 承诺「同步被取消时也要调用，否则会丢价」。收尾 flush
     * 因此必须放在 finally 里并用 NonCancellable 包住——取消会让 withHeartbeat
     * 整个块抛 CancellationException，放在块之后的正常收尾那句根本执行不到。
     *
     * 构造：第一个标的秒回（价格进缓冲区，2 < 批大小 8 不会触发中途 flush），
     * 第二个挂在 gate 上把同步拖住，然后取消整个同步 job。
     */
    @Test
    fun `取消时也flush_已抓到的价格不白抓`() = runBlocking {
        coEvery { UnifiedPriceService.getPrice("010001", AssetType.FUND, any()) } coAnswers {
            events += "got-010001"
            Result.success(fundPrice("010001"))
        }
        val gate = CompletableDeferred<Unit>()
        coEvery { UnifiedPriceService.getPrice("010002", AssetType.FUND, any()) } coAnswers {
            gate.await()
            Result.success(fundPrice("010002"))
        }

        val job = launch {
            AssetSyncManager.syncAllAssets(
                context, repository,
                listOf(fundAsset("fund_010001"), fundAsset("fund_010002")), {},
                forceRefresh = true
            )
        }

        // 等第一个标的抓到，再留足时间让它的价格真正进到缓冲区
        assertTrue("第一个标的应被抓取", awaitUntil { events.contains("got-010001") })
        delay(300)

        // 模拟退后台 / VM 销毁：取消整个同步
        job.cancelAndJoin()

        // 取消路径也必须把缓冲区里已抓到的那条写掉，否则它白抓了
        val slot = slot<List<com.example.stockdiary.data.contract.PendingPriceWrite>>()
        coVerify(atLeast = 1) { repository.updatePricesInTransaction(capture(slot)) }
        assertTrue(
            "取消后应把已抓到的 fund_010001 落库，实际=${slot.captured.map { it.symbol }}",
            slot.captured.any { it.symbol == "fund_010001" }
        )
        // 注意：不要在本方法末尾调用 gate.complete(Unit) —— 它返回 Boolean，
        // 会让整个测试方法的推断返回类型变成 Boolean，JUnit4 直接判为非法测试类。
        // 挂在 gate 上的协程已随 job 取消而结束，无需补完。
    }

    // ---------- 卡片提示口径：只有「这次刷新确实失败」才置位，成功清除，跳过不动 ----------

    /**
     * 真失败（取价异常）必须出现在卡片提示集合里。
     * 用独立的资产 id，避免与其它用例默认的 id=0 互相污染（store 是进程级单例）。
     */
    @Test
    fun `行情真失败时置位上次更新未成功`() = runBlocking {
        every { stockDataManager.isNetworkAvailableNow() } returns true
        val asset = fundAsset("010001").copy(id = 900001L)
        coEvery { UnifiedPriceService.getPrice("010001", AssetType.FUND, any()) } returns
            Result.failure(RuntimeException("模拟服务端失败"))

        val result = AssetSyncManager.syncAllAssets(
            context, repository, listOf(asset), {}, forceRefresh = true
        )

        assertEquals(1, result.failedCount)
        assertTrue(
            "真失败应置位卡片提示",
            AssetSyncFailureStore.getInstance(context).failedAssetIds.value.contains(900001L)
        )
    }

    /**
     * 断网但仍有可用旧价（`isStale`）属于「跳过」：
     * 既不置位新提示，也不清除已有的失败标记——上一次真失败仍然如实保留。
     *
     * 记账 key 自 35bf16c 起按资产类型分档：场外基金（本用例）的陈旧归
     * [SKIP_REASON_FUND_NAV_STALE]（「基金净值未更新」），股票/加密的旧价仍归「缓存过期」。
     * 分档的理由是收盘补偿要靠这个数判断「还有几只基金没拿到当日净值」，
     * 混进股票的旧价会永远挡住「今晚已完成」标记；反过来把基金的陈旧记进「缓存过期」
     * 会让补偿误以为基金都拿到新净值了 —— 见 `SyncResult.staleFundNavCount`。
     * 本用例的核心意图是「跳过不清除既有失败标记」，key 名只是随口径变化。
     */
    @Test
    fun `缓存过期跳过不置位也不清除既有失败标记`() = runBlocking {
        every { stockDataManager.isNetworkAvailableNow() } returns true
        val asset = fundAsset("010002").copy(id = 900002L)
        val store = AssetSyncFailureStore.getInstance(context)
        store.applyOutcomes(emptySet(), listOf(900002L))

        val staleFund = AssetPrice.Fund(
            FundData(
                code = "010002", name = "测试基金", price = 1.4,
                change = 0.0, changePercent = 0.0, isStale = true
            )
        )
        coEvery { UnifiedPriceService.getPrice("010002", AssetType.FUND, any()) } returns
            Result.success(staleFund)

        val result = AssetSyncManager.syncAllAssets(
            context, repository, listOf(asset), {}, forceRefresh = true
        )

        assertEquals(0, result.failedCount)
        assertEquals(
            "场外基金的陈旧必须记进「基金净值未更新」（收盘补偿靠它判断今晚能否收工）",
            1,
            result.skippedByReason[SKIP_REASON_FUND_NAV_STALE]
        )
        assertNull(
            "基金的陈旧不能再记成普通「缓存过期」，否则 staleFundNavCount 会漏算",
            result.skippedByReason["缓存过期"]
        )
        assertEquals(1, result.skippedCount)
        assertTrue(
            "跳过不能洗白上一次真失败",
            store.failedAssetIds.value.contains(900002L)
        )
    }

    /** 成功落价必须清除提示（成功后卡片上的「上次更新未成功」消失）。 */
    @Test
    fun `成功落价后清除上次更新未成功`() = runBlocking {
        every { stockDataManager.isNetworkAvailableNow() } returns true
        val asset = fundAsset("010003").copy(id = 900003L)
        val store = AssetSyncFailureStore.getInstance(context)
        store.applyOutcomes(emptySet(), listOf(900003L))

        coEvery { UnifiedPriceService.getPrice("010003", AssetType.FUND, any()) } returns
            Result.success(fundPrice("010003"))

        val result = AssetSyncManager.syncAllAssets(
            context, repository, listOf(asset), {}, forceRefresh = true
        )

        assertEquals(1, result.successCount)
        assertFalse(
            "成功落价后提示必须消失",
            store.failedAssetIds.value.contains(900003L)
        )
    }

    /**
     * 退市跳过（东财也拿不到历史收盘）不算失败，也不清除既有失败标记：
     * 「上次更新未成功」只对真实刷新失败负责，不能因为标的退市就被顺手洗白。
     */
    @Test
    fun `退市跳过不置位也不清除既有失败标记`() = runBlocking {
        every { stockDataManager.isNetworkAvailableNow() } returns true
        mockkObject(EastmoneyDelistedQuoteApi)
        coEvery { EastmoneyDelistedQuoteApi.fetchLastClose(any(), any()) } returns null

        val delisted = Asset(
            id = 900004L, name = "退市股", type = AssetType.STOCK,
            symbol = "bj400264", account = "默认", balance = 100.0
        )
        val store = AssetSyncFailureStore.getInstance(context)
        store.applyOutcomes(emptySet(), listOf(900004L))

        val result = AssetSyncManager.syncAllAssets(
            context, repository, listOf(delisted), {}, forceRefresh = true
        )

        assertEquals(0, result.failedCount)
        assertEquals(1, result.skippedByReason["退市"])
        assertTrue(
            "退市跳过不能洗白上一次真失败",
            store.failedAssetIds.value.contains(900004L)
        )
    }

    // ========== FUND 资产的取价源（纯函数，无网络） ==========

    @Test
    fun `FUND类型的存量可转债走股票行情源`() {
        // 纯数字 123/127/128 与带前缀形态同口径；请求前会归一成 sz 前缀
        listOf("sz127110", "sh110059", "sz123456", "sh113537", "127110", "123456", "128456").forEach {
            assertEquals(
                "$it 应走股票行情源",
                AssetSyncManager.FundPriceSource.STOCK_QUOTE,
                AssetSyncManager.priceSourceForFundSymbol(it)
            )
        }
    }

    @Test
    fun `真场外基金与沪市转债纯数字仍走净值源`() {
        // 110/111/113/118 纯数字按老规则留给真基金；fund_ 前缀永远最高优先级
        listOf("fund_110022", "fund_100038", "fund_121003", "fund_127110",
            "110022", "100038", "121003", "110059", null, "").forEach {
            assertEquals(
                "$it 应走天天基金净值源",
                AssetSyncManager.FundPriceSource.FUND_NAV,
                AssetSyncManager.priceSourceForFundSymbol(it)
            )
        }
    }

    @Test
    fun `场内基金取价源不受可转债改动影响`() {
        listOf("sh510050", "sz159919", "sz163415", "sh508085").forEach {
            assertEquals(
                AssetSyncManager.FundPriceSource.STOCK_QUOTE,
                AssetSyncManager.priceSourceForFundSymbol(it)
            )
        }
    }

    // ---------- 2026-12-30 刷新重叠/看门狗前置回归 ----------

    @Test
    fun `同一资产的手动刷新并发时合并到在途轮次_只抓一次`() = runBlocking {
        AssetSyncManager.resetForTesting()
        val gate = CompletableDeferred<Unit>()
        stubBlocking("010001", gate)

        val first = async {
            AssetSyncManager.syncAllAssets(
                context, repository, listOf(fundAsset("fund_010001")), {}, forceRefresh = true
            )
        }
        awaitUntil { events.contains("enter-010001") }

        val second = async {
            AssetSyncManager.syncAllAssets(
                context, repository, listOf(fundAsset("fund_010001")), {}, forceRefresh = true
            )
        }
        delay(200)
        assertEquals("重复刷新应合并等待，不能再抓一次", listOf("enter-010001"), events)

        gate.complete(Unit)
        val result1 = withTimeout(5000) { first.await() }
        val result2 = withTimeout(5000) { second.await() }
        assertEquals(1, result1.successCount)
        assertEquals(1, result2.successCount)
        assertEquals(listOf("enter-010001", "exit-010001"), events)
    }

    @Test
    fun `合并等待的刷新在在途轮次被取消后不会另起一轮`() = runBlocking {
        AssetSyncManager.resetForTesting()
        val gate = CompletableDeferred<Unit>()
        stubBlocking("010001", gate)

        val first = async {
            AssetSyncManager.syncAllAssets(
                context, repository, listOf(fundAsset("fund_010001")), {}, forceRefresh = true
            )
        }
        awaitUntil { events.contains("enter-010001") }
        val second = async {
            AssetSyncManager.syncAllAssets(
                context, repository, listOf(fundAsset("fund_010001")), {}, forceRefresh = true
            )
        }
        delay(150)

        // 模拟退后台：取消全部在途手动刷新（含合并等待方）
        AssetSyncManager.cancelActiveManualSync("测试取消")
        val r1 = runCatching { withTimeout(3000) { first.await() } }
        val r2 = runCatching { withTimeout(3000) { second.await() } }

        assertTrue("在途轮次应以取消收尾", r1.exceptionOrNull() is kotlinx.coroutines.CancellationException)
        assertTrue("合并等待方也应收到取消，而不是自己再起一轮", r2.exceptionOrNull() is kotlinx.coroutines.CancellationException)
        assertEquals("取消后不应再出现第二次抓取", 1, events.count { it == "enter-010001" })
        gate.complete(Unit)
        Unit
    }

    @Test
    fun `看门狗在批量预取阻塞时也能到点取消并收尾`() = runBlocking {
        AssetSyncManager.resetForTesting()
        every { stockDataManager.isNetworkAvailableNow() } returns true
        every { UnifiedPriceService.resetSourceStats(any()) } returns Unit
        every { UnifiedPriceService.cryptoSourceStatsSnapshot(any()) } returns emptyList()
        val prewarmGate = CompletableDeferred<Unit>()
        coEvery { UnifiedPriceService.prewarmStockPrices(any(), any(), any(), any()) } coAnswers {
            prewarmGate.await()
            Result.success(emptyMap<String, AssetPrice>())
        }
        val startedAt = System.currentTimeMillis()
        val result = withTimeout(5000) {
            AssetSyncManager.syncAllAssets(
                context = context,
                repository = repository,
                assets = listOf(
                    Asset(
                        name = "贵州茅台",
                        type = AssetType.STOCK,
                        symbol = "600519",
                        account = "默认",
                        balance = 100.0
                    )
                ),
                onProgress = {},
                forceRefresh = true,
                startTime = startedAt,
                timeLimitMs = 150L
            )
        }
        val elapsed = System.currentTimeMillis() - startedAt
        assertTrue("批量预取卡住时也必须由看门狗截断", result.truncatedByTimeLimit)
        assertTrue("看门狗应在预算附近收尾，实际 ${elapsed}ms", elapsed < 3000)
        prewarmGate.complete(Unit)
        Unit
    }
}
