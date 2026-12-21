package com.example.stockdiary.ui.viewmodels

import com.example.stockdiary.common.Result
import com.example.stockdiary.data.repository.AssetRepository
import com.example.stockdiary.database.Asset
import com.example.stockdiary.database.AssetType
import com.example.stockdiary.network.FundHoldingLoader
import com.example.stockdiary.network.FundHoldingParser
import com.example.stockdiary.utils.ExchangeRateManager
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Collections

/**
 * 「每次进入穿透页先出缓存、再静默补一次」的回归（2026-12-21）。
 *
 * ## 为什么要专钉这四条
 *
 * `onEnter()` 上一版只是 `refresh(forceRefresh = false)`，看起来接上了，实际两条都不成立：
 * 1. `refresh()` 开头的 `refreshJob.isActive` 守卫会把「补抓跑到一半时退回再进」那次进入
 *    **静默吞掉**——用户回来看到的还是旧数据，也没在补；
 * 2. 非强刷分支的批次只取 `missing`（缓存缺失 / 过期），缓存全新鲜时一个请求都不发，
 *    「进入即静默补一次」等于没做。
 *
 * 所以这里钉四件事：
 * - 首次进入**先出缓存**（`cacheOnly` 只读）再回源，且回源只发生在缓存读完以后；
 * - 被守卫挡住的那次进入**不并发**，在本轮收尾后自动续跑一次；
 * - 缓存全新鲜时仍按 `fetchedAt` 从旧到新补满一个批次（且带 `bypassTtl` 才会真的回源）；
 * - 手动刷新原有的「限流回落优先 + fetchedAt 轮转」顺序与 `onManualRefresh` 调用都不受影响。
 *
 * ## 调度
 *
 * 用 `runTest` + `StandardTestDispatcher(testScheduler)` 接管 `Dispatchers.Main`：
 * `viewModelScope` 与 `delay(fetchIntervalMs)` 都落在虚拟时钟上，`advanceUntilIdle()` 一次推进，
 * 不必真的等 15 只 × 900ms。**不用** `runBlocking` + 实时轮询——那样每条用例要等十几秒。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PortfolioLookthroughEnterRefreshTest {

    @Before
    fun setUp() {
        // 汇率是进程级单例：本类全用 CNY（汇率 1.0），先复位避免被别的用例改成 live 值。
        ExchangeRateManager.resetForTesting()
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
        ExchangeRateManager.resetForTesting()
    }

    // ---------- 一：首次进入先出缓存、再补 ----------

    @Test
    fun `首次进入先出缓存再只补缓存缺的那只`() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val cachedKey = "fund_110022"
        val loader = FakeHoldingLoader(
            cached = mapOf(cachedKey to snapshot(cachedKey, fetchedAt = 1_000L))
        )
        // 把回源卡住：只有这样才能观察到「缓存已上屏、网还没回」的中间态。
        loader.gate = CompletableDeferred()
        val vm = viewModel(
            assets = listOf(fund(1, cachedKey), fund(2, "fund_000961")),
            loader = loader
        )

        vm.onEnter()
        runCurrent()

        val mid = vm.uiState.value
        assertTrue("缓存应先上屏（仍在 loading，网络那半还没回）", mid.isLoading)
        assertNotNull("首屏的最新抓取时刻应来自缓存快照", mid.fetchedAt)
        assertEquals("缓存命中 1 只", 1, mid.cachedFundCount)
        assertEquals(1, mid.progress?.filled)
        assertEquals(2, mid.progress?.total)
        assertTrue("缓存快照应已产出敞口，而不是白屏", mid.result.exposures.isNotEmpty())

        val calls = loader.allCalls()
        val firstFetchIndex = calls.indexOfFirst { !it.cacheOnly }
        assertEquals("两只基金都应先走只读缓存", 2, firstFetchIndex)
        assertTrue(
            "回源必须发生在两次 cacheOnly 之后（先出缓存再补）",
            calls.take(firstFetchIndex).all { it.cacheOnly }
        )
        // 只补缓存缺的那只：新鲜的那只有效快照，不进首批。
        assertEquals(listOf("fund_000961"), loader.fetchCodes())
        assertTrue("进入态不得强刷", loader.fetches().none { it.forceRefresh })

        loader.gate!!.complete(Unit)
        advanceUntilIdle()

        val done = vm.uiState.value
        assertFalse(done.isLoading)
        assertEquals(2, done.progress?.filled)
        assertNull("静默补抓成功不应出现失败提示", done.error)
        assertEquals(2, done.result.penetratedFundCount)
    }

    // ---------- 二：被刷新守卫挡住时 pending 会在收尾后续跑 ----------

    @Test
    fun `补抓进行中再进入不并发_本轮收尾后自动续跑一次`() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val loader = FakeHoldingLoader()
        loader.gate = CompletableDeferred()
        val vm = viewModel(
            assets = listOf(fund(1, "fund_110022"), fund(2, "fund_000961")),
            loader = loader
        )

        vm.onEnter()
        runCurrent()
        assertEquals("第一只正卡在网络上", 1, loader.fetches().size)

        // 用户退回再进：这一轮还没收尾，守卫会挡住。以前这一次进入就此丢失。
        vm.onEnter()
        runCurrent()
        assertEquals("不得并发起第二轮补抓", 1, loader.fetches().size)
        assertEquals(1, loader.maxInFlightFetches)

        loader.gate!!.complete(Unit)
        advanceUntilIdle()

        // 第一轮补 2 只（缓存缺失）→ 收尾续跑一轮再补 2 只（缓存已新鲜，走 bypassTtl）。
        assertEquals("续跑且只续一次", 4, loader.fetches().size)
        assertEquals("两轮之间不得有重叠请求", 1, loader.maxInFlightFetches)
        assertEquals("续跑那一轮必须是越过 TTL 的静默补抓", 2, loader.fetches().count { it.bypassTtl })
        assertFalse(vm.uiState.value.isLoading)
        assertEquals(2, vm.uiState.value.progress?.filled)
    }

    // ---------- 三：缓存全新鲜时仍按最旧补满一个批次 ----------

    @Test
    fun `缓存全新鲜时进入仍按 fetchedAt 从旧到新补满一个批次`() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val assets = (1..20).map { index -> fund(index.toLong(), code(index)) }
        // fetchedAt 与 id 同向：1 最旧，20 最新。
        val cached = assets.associate { asset ->
            val key = asset.symbol!!
            key to snapshot(key, fetchedAt = asset.id * 1_000L)
        }
        val loader = FakeHoldingLoader(cached = cached)
        val vm = viewModel(assets = assets, loader = loader)

        vm.onEnter()
        advanceUntilIdle()

        val expected = (1..15).map { code(it) }
        assertEquals("缓存全新鲜时也必须真的补一批", expected, loader.fetchCodes())
        assertTrue(
            "补满的那批必须带 bypassTtl，否则新鲜快照会直接命中缓存、等于没发请求",
            loader.fetches().all { it.bypassTtl }
        )
        assertTrue("进入态不得强刷", loader.fetches().none { it.forceRefresh })
        assertEquals("进入态不得解除熔断 / 负缓存", 0, loader.manualRefreshCount)
        assertEquals(20, vm.uiState.value.progress?.filled)
    }

    // ---------- 四：手动刷新的轮转顺序不受影响 ----------

    @Test
    fun `手动刷新仍是限流回落优先加 fetchedAt 轮转`() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val assets = (1..20).map { index -> fund(index.toLong(), code(index)) }
        // 20 号是「限流回落」快照且 fetchedAt 最新：手动刷新必须把它排最前，
        // 进入态的「按 fetchedAt 补满」则应该把它排到最后（两者的差异就靠它钉住）。
        val cached = assets.associate { asset ->
            val key = asset.symbol!!
            val throttled = asset.id == 20L
            key to snapshot(
                key,
                fetchedAt = asset.id * 1_000L + if (throttled) 100_000L else 0L,
                archiveThrottled = throttled
            )
        }
        val loader = FakeHoldingLoader(cached = cached)
        val vm = viewModel(assets = assets, loader = loader)

        vm.refresh(forceRefresh = true)
        advanceUntilIdle()

        val expected = listOf(code(20)) + (1..14).map { code(it) }
        assertEquals("限流回落优先 + 其余按 fetchedAt 从旧到新", expected, loader.fetchCodes())
        assertTrue("手动刷新必须逐只强刷", loader.fetches().all { it.forceRefresh })
        assertTrue(
            "强刷不需要 bypassTtl（forceRefresh 本就跳过新鲜度）",
            loader.fetches().none { it.bypassTtl }
        )
        assertEquals("一轮手动刷新只在开头解除一次熔断", 1, loader.manualRefreshCount)
    }

    // ---------- 五：跨进程断点续跑 ----------

    @Test
    fun `重启后接着最久没尝试的补_不从市值头部重来`() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val assets = (1..30).map { index -> fund(index.toLong(), code(index)) }
        // 上一轮进程已经把市值大的 16~30 抓过（尝试表落盘了），1~15 从未尝试；
        // 缓存为空 = 重启后没有可用快照（限流回落按设计不落盘）。旧排序只能按市值降序，
        // 于是每轮都从 30 往回挑 15 只，19:28 与 11:01 两轮完全重合。
        val loader = FakeHoldingLoader()
        loader.attemptedAt = (16..30).associate { index -> code(index) to 5_000L + index }
        val vm = viewModel(assets = assets, loader = loader)

        vm.onEnter()
        advanceUntilIdle()

        // 从未尝试（游标 0）的 1~15 排最前，同刻按市值降序 → 15..1
        assertEquals((15 downTo 1).map { code(it) }, loader.fetchCodes())
    }

    @Test
    fun `一轮内同一只不会被抓两次`() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val assets = (1..20).map { index -> fund(index.toLong(), code(index)) }
        val loader = FakeHoldingLoader()
        val vm = viewModel(assets = assets, loader = loader)

        vm.onEnter()
        advanceUntilIdle()

        val fetched = loader.fetchCodes()
        assertEquals(15, fetched.size)
        assertEquals("同一只不得在同一轮内重复抓取", fetched.size, fetched.distinct().size)
    }

    @Test
    fun `档案无数据的快照不计入已补`() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val emptyKey = code(2)
        val assets = (1..3).map { index -> fund(index.toLong(), code(index)) }
        val cached = assets.associate { asset ->
            asset.symbol!! to snapshot(asset.symbol!!, fetchedAt = 1_000L)
        }
        val loader = FakeHoldingLoader(cached = cached)
        loader.emptyArchiveKeys = setOf(emptyKey)
        val vm = viewModel(assets = assets, loader = loader)

        vm.onEnter()
        advanceUntilIdle()

        val progress = vm.uiState.value.progress!!
        assertEquals("3 只里 1 只档案无数据 → 已补 2", 2, progress.filled)
        assertEquals(3, progress.total)
        assertEquals(1, progress.noData)
        assertEquals("无数据的不算待补", 0, progress.pending)
    }

    // ---------- 夹具 ----------

    /** 6 位基金码：`fund_11xxxx` 形态（与线上场外基金同形）。 */
    private fun code(index: Int): String = "fund_11" + "%04d".format(index)

    private fun fund(id: Long, symbol: String) = Asset(
        id = id,
        name = "测试基金$id",
        type = AssetType.FUND,
        symbol = symbol,
        account = "测试账户",
        balance = 100.0,
        // 市值 = 100 × id：id 越大市值越大（用来验证「同刻按市值降序」不被带偏）。
        currentPrice = id.toDouble(),
        currency = "CNY"
    )

    private fun snapshot(
        fundCode: String,
        fetchedAt: Long,
        archiveThrottled: Boolean = false
    ) = FundHoldingParser.Snapshot(
        fundCode = fundCode,
        reportDate = "2026-06-30",
        stocks = listOf(
            FundHoldingParser.StockHolding(
                code = "600519",
                name = "贵州茅台",
                ratioPercent = 9.96,
                exchange = "1",
                indexCode = "",
                industry = "食品饮料"
            )
        ),
        bondCount = 0,
        fofCount = 0,
        fetchedAt = fetchedAt,
        // 移动端口径：不满足「全量快照」，指数权重对账不会因此发起网络请求。
        source = FundHoldingParser.SOURCE_MOBILE,
        archiveThrottled = archiveThrottled
    )

    private fun viewModel(
        assets: List<Asset>,
        loader: FundHoldingLoader
    ): PortfolioLookthroughViewModel {
        // 显式 stub（不用 relaxed）：忘了 stub 应该报错，而不是静默返回默认值。
        val repository = mockk<AssetRepository>()
        every { repository.getAllAssets() } returns flowOf(assets)
        return PortfolioLookthroughViewModel(repository, loader)
    }

    /**
     * 可控的假 loader：记录每次调用的形态，回源可被 [gate] 卡住。
     *
     * 关键点：它与生产实现同口径——**仍新鲜且没要求越 TTL 时直接命中缓存、不发请求**。
     * 没有这一条，本类第三条用例会「假绿」：VM 明明把 15 只塞进了批次，却因为假源
     * 无脑返回新快照，看不出生产上其实一个请求都没发。
     */
    private class FakeHoldingLoader(
        cached: Map<String, FundHoldingParser.Snapshot> = emptyMap()
    ) : FundHoldingLoader {

        data class Call(
            val code: String,
            val forceRefresh: Boolean,
            val cacheOnly: Boolean,
            val bypassTtl: Boolean
        )

        private val snapshots = HashMap<String, FundHoldingParser.Snapshot>(cached)
        private val calls = Collections.synchronizedList(ArrayList<Call>())

        var manualRefreshCount = 0
        var gate: CompletableDeferred<Unit>? = null
        var inFlightFetches = 0
        var maxInFlightFetches = 0
        private var fetchedAtSeed = 10_000L

        /** 模拟落盘的「上次尝试时刻」表：进程重启后仍在（2026-12-21 跨进程游标）。 */
        var attemptedAt: Map<String, Long> = emptyMap()

        /** 这些键回「档案无数据」（无报告期、三类持仓全空），用于验证「已补」不虚高。 */
        var emptyArchiveKeys: Set<String> = emptySet()

        var onFetch: (String) -> FundHoldingParser.Snapshot = { code ->
            snapshotOf(code, fetchedAtSeed++)
        }

        override fun lastAttemptAt(fundCode: String): Long = attemptedAt[fundCode] ?: 0L

        override suspend fun getHoldings(
            fundCode: String,
            forceRefresh: Boolean,
            cacheOnly: Boolean,
            bypassTtl: Boolean
        ): Result<FundHoldingParser.Snapshot> {
            calls += Call(fundCode, forceRefresh, cacheOnly, bypassTtl)
            if (cacheOnly) {
                val cachedSnapshot = snapshots[fundCode]
                    ?: return Result.failure(IllegalStateException("持仓缓存未命中（只读模式）：$fundCode"))
                return Result.success(cachedSnapshot.copy(isFromCache = true))
            }
            if (!forceRefresh && !bypassTtl) {
                snapshots[fundCode]?.let { return Result.success(it.copy(isFromCache = true)) }
            }
            inFlightFetches++
            maxInFlightFetches = maxOf(maxInFlightFetches, inFlightFetches)
            try {
                gate?.await()
                val snapshot = if (fundCode in emptyArchiveKeys) {
                    emptyArchiveOf(fundCode)
                } else {
                    onFetch(fundCode)
                }
                snapshots[fundCode] = snapshot
                return Result.success(snapshot)
            } finally {
                inFlightFetches--
            }
        }

        override fun onManualRefresh() {
            manualRefreshCount++
        }

        fun allCalls(): List<Call> = synchronized(calls) { calls.toList() }

        /** 真正回源的调用（排除 `cacheOnly` 的只读探测）。 */
        fun fetches(): List<Call> = allCalls().filter { !it.cacheOnly }

        fun fetchCodes(): List<String> = fetches().map { it.code }

        /** 「档案无数据」快照：来源仍是档案、无报告期、三类持仓全空。 */
        private fun emptyArchiveOf(code: String) = FundHoldingParser.Snapshot(
            fundCode = code,
            reportDate = "",
            stocks = emptyList(),
            bondCount = 0,
            fofCount = 0,
            fetchedAt = fetchedAtSeed++,
            coveragePercent = 0.0,
            source = FundHoldingParser.SOURCE_ARCHIVE_FULL
        )

        private fun snapshotOf(code: String, fetchedAt: Long) =
            FundHoldingParser.Snapshot(
                fundCode = code,
                reportDate = "2026-06-30",
                stocks = listOf(
                    FundHoldingParser.StockHolding(
                        code = "600519",
                        name = "贵州茅台",
                        ratioPercent = 9.96,
                        exchange = "1",
                        indexCode = "",
                        industry = "食品饮料"
                    )
                ),
                bondCount = 0,
                fofCount = 0,
                fetchedAt = fetchedAt,
                source = FundHoldingParser.SOURCE_MOBILE
            )
    }
}
