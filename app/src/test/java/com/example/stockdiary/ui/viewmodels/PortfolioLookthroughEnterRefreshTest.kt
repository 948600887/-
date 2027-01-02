package com.example.stockdiary.ui.viewmodels

import androidx.lifecycle.viewModelScope
import com.example.stockdiary.common.Result
import com.example.stockdiary.data.repository.AssetRepository
import com.example.stockdiary.database.Asset
import com.example.stockdiary.database.AssetType
import com.example.stockdiary.network.FundHoldingLoader
import com.example.stockdiary.network.FundHoldingParser
import com.example.stockdiary.data.price.ExchangeRateManager
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeoutOrNull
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
 * 「每次进入穿透页：首屏缓存立刻出屏、进入态只补缺失/过期、单次上限 5 只」的回归（2026-12-22）。
 *
 * 钉住六件事：
 * - 首屏缓存 publish 后 `isLoading` 立即为 false，后台补抓用 `backgroundFetching` + 进度提示；
 * - 缓存全新鲜时进入零回源；
 * - 只补缺失 / 过期，且单次入口最多补 5 只；
 * - 上一轮未收尾时再进入只记 `pendingEnter`，收尾后只补一小批（≤5），不并发、不重复、不起完整一轮；
 * - 手动刷新仍是 15 只/轮、900ms 间隔、限流回落优先 + fetchedAt 轮转；
 * - 跨进程游标续跑仍有效。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PortfolioLookthroughEnterRefreshTest {

    /** 本用例创建的 VM：tearDown 先取消并等旁路协程结束，再撤 Main，避免跨用例残留异常。 */
    private var vm: PortfolioLookthroughViewModel? = null

    @Before
    fun setUp() {
        // 汇率是进程级单例：本类全用 CNY（汇率 1.0），先复位避免被别的用例改成 live 值。
        ExchangeRateManager.resetForTesting()
    }

    @After
    fun tearDown() {
        vm?.viewModelScope?.cancel()
        runBlocking {
            withTimeoutOrNull(5_000) {
                vm?.viewModelScope?.coroutineContext?.job?.children?.forEach { child ->
                    child.join()
                }
            }
        }
        vm = null
        Dispatchers.resetMain()
        ExchangeRateManager.resetForTesting()
    }

    // ---------- 一：首屏缓存先出屏，loading 立即结束 ----------

    @Test
    fun `首屏缓存出屏后isLoading即为false_再静默补缺失的那只`() = runTest {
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
        assertFalse("首屏缓存出屏后 isLoading 即为 false（顶栏转圈解除）", mid.isLoading)
        assertTrue("后台静默补抓仍在进行", mid.backgroundFetching)
        assertNotNull("首屏的最新抓取时刻应来自缓存快照", mid.fetchedAt)
        assertEquals("缓存命中 1 只", 1, mid.cachedFundCount)
        assertEquals(1, vm.progress.value?.filled)
        assertEquals(2, vm.progress.value?.total)
        assertEquals("剩余 1 只待补", 1, vm.progress.value?.pending)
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
        assertFalse("补抓收尾后后台态解除", done.backgroundFetching)
        assertEquals(2, vm.progress.value?.filled)
        assertNull("静默补抓成功不应出现失败提示", done.error)
        assertEquals(2, done.result.penetratedFundCount)
    }

    // ---------- 二：缓存全新鲜时进入零回源 ----------

    @Test
    fun `缓存全新鲜时进入零回源_不发任何补抓请求`() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val assets = (1..20).map { index -> fund(index.toLong(), code(index)) }
        val cached = assets.associate { asset ->
            val key = asset.symbol!!
            key to snapshot(key, fetchedAt = asset.id * 1_000L)
        }
        val loader = FakeHoldingLoader(cached = cached)
        val vm = viewModel(assets = assets, loader = loader)

        vm.onEnter()
        advanceUntilIdle()

        assertTrue(
            "缓存全新鲜时进入不得回源（旧实现会用缓存补满 15 只）",
            loader.fetches().isEmpty()
        )
        assertEquals("仍应先走只读缓存把数据摆上屏", 20, loader.allCalls().count { it.cacheOnly })
        assertEquals(0, loader.manualRefreshCount)
        assertFalse(vm.uiState.value.isLoading)
        assertFalse(vm.uiState.value.backgroundFetching)
        assertEquals(20, vm.progress.value?.filled)
        assertEquals(20, vm.progress.value?.total)
        assertEquals(0, vm.progress.value?.pending)
    }

    // ---------- 三：只补缺失/过期，单次进入上限 5 只 ----------

    @Test
    fun `单次进入只补过期基金_且不超过上限5只`() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val assets = (1..20).map { index -> fund(index.toLong(), code(index)) }
        val cached = assets.associate { asset ->
            val key = asset.symbol!!
            key to snapshot(key, fetchedAt = asset.id * 1_000L)
        }
        val loader = FakeHoldingLoader(cached = cached)
        // 1~8 过期，9~20 仍新鲜：进入态只补过期的那批，且一次最多 5 只。
        val expired = (1..8).map { code(it) }.toSet()
        loader.expiredKeys = expired
        val vm = viewModel(assets = assets, loader = loader)

        vm.onEnter()
        advanceUntilIdle()

        val fetched = loader.fetchCodes()
        assertEquals("单次进入补抓上限 = 5 只", 5, fetched.size)
        assertTrue("只补过期的基金", fetched.all { it in expired })
        assertTrue("新鲜的基金一个都不碰", fetched.none { it in (9..20).map { i -> code(i) } })
        assertTrue("进入态不得强刷", loader.fetches().none { it.forceRefresh })
        assertEquals(0, loader.manualRefreshCount)
        assertFalse(vm.uiState.value.isLoading)
        assertFalse(vm.uiState.value.backgroundFetching)
        // 12 只本来新鲜 + 本轮补 5 只 = 17；剩余 3 只仍待下次/手动刷新。
        assertEquals(17, vm.progress.value?.filled)
        assertEquals(3, vm.progress.value?.pending)
    }

    // ---------- 四：pendingEnter 只补小批量 ----------

    @Test
    fun `补抓进行中再进入不并发_收尾只续补一小批且不超过上限`() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val assets = (1..12).map { index -> fund(index.toLong(), code(index)) }
        val loader = FakeHoldingLoader()
        loader.gate = CompletableDeferred()
        val vm = viewModel(assets = assets, loader = loader)

        vm.onEnter()
        runCurrent()
        assertEquals("第一只正卡在网络上", 1, loader.fetches().size)

        // 用户退回再进：这一轮还没收尾，守卫会挡住；只记 pendingEnter。
        vm.onEnter()
        runCurrent()
        assertEquals("不得并发起第二轮补抓", 1, loader.fetches().size)
        assertEquals(1, loader.maxInFlightFetches)

        loader.gate!!.complete(Unit)
        advanceUntilIdle()

        // 首批 5 只（12..8，同游标按市值降序）→ 收尾再补 5 只（7..3），不是完整 15 只一轮，
        // 也不重复抓已成功的基金。
        val expected = (12 downTo 3).map { code(it) }
        assertEquals(expected, loader.fetchCodes())
        assertEquals("两批合计最多 10 只（每批 ≤5），不再起完整一轮", 10, loader.fetches().size)
        assertEquals("两轮之间不得有重叠请求", 1, loader.maxInFlightFetches)
        assertTrue("续跑也不得强刷", loader.fetches().none { it.forceRefresh })
        assertFalse(vm.uiState.value.isLoading)
        assertFalse(vm.uiState.value.backgroundFetching)
        assertEquals(10, vm.progress.value?.filled)
        assertEquals(2, vm.progress.value?.pending)
    }

    @Test
    fun `补抓进行中再进入_若已无缺失则收尾不再重复回源`() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val loader = FakeHoldingLoader()
        loader.gate = CompletableDeferred()
        val vm = viewModel(
            assets = listOf(fund(1, "fund_110022"), fund(2, "fund_000961")),
            loader = loader
        )

        vm.onEnter()
        runCurrent()
        assertEquals(1, loader.fetches().size)

        vm.onEnter()
        runCurrent()
        assertEquals("不得并发", 1, loader.fetches().size)

        loader.gate!!.complete(Unit)
        advanceUntilIdle()

        // 首批 2 只已补完且都新鲜；续跑不得像旧实现那样再整批重抓一次（旧断言是 4 次）。
        assertEquals(2, loader.fetches().size)
        assertEquals(1, loader.maxInFlightFetches)
        assertFalse(vm.uiState.value.isLoading)
        assertFalse(vm.uiState.value.backgroundFetching)
    }

    @Test
    fun `手动刷新进行中再进入_续补小批量仍是进入态force为false`() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val assets = (1..20).map { index -> fund(index.toLong(), code(index)) }
        val loader = FakeHoldingLoader()
        loader.gate = CompletableDeferred()
        val vm = viewModel(assets = assets, loader = loader)

        vm.refresh(forceRefresh = true)
        runCurrent()
        assertEquals("手动刷新首批第一只正卡在网络上", 1, loader.fetches().size)
        assertTrue("首批是手动刷新强刷", loader.fetches().all { it.forceRefresh })

        // 用户退回再进：不并发，只记 pendingEnter；收尾补的那小批必须回到进入态 force=false，
        // 不能沿用本轮 force=true 去绕过熔断 / 限流保护。
        vm.onEnter()
        runCurrent()
        assertEquals(1, loader.fetches().size)

        loader.gate!!.complete(Unit)
        advanceUntilIdle()

        val fetches = loader.fetches()
        assertEquals("15 只手动批次 + 5 只续补小批量", 20, fetches.size)
        assertEquals("只有手动批次的 15 只是强刷", 15, fetches.count { it.forceRefresh })
        val supplement = fetches.drop(15)
        assertEquals("续补不超过进入态上限 5 只", 5, supplement.size)
        assertTrue("续补必须是进入态口径 force=false", supplement.none { it.forceRefresh })
        assertFalse(vm.uiState.value.isLoading)
        assertFalse(vm.uiState.value.backgroundFetching)
    }

    // ---------- 五：手动刷新的 15 只 / 900ms 轮转不变 ----------

    @Test
    fun `手动刷新仍是15只一轮_900ms间隔_限流回落优先加fetchedAt轮转`() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val assets = (1..20).map { index -> fund(index.toLong(), code(index)) }
        // 20 号是「限流回落」快照且 fetchedAt 最新：手动刷新必须把它排最前。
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
        assertEquals("手动刷新仍是 15 只/轮", 15, loader.fetches().size)
        assertEquals("15 只之间 14 次 900ms 间隔", 14 * 900L, testScheduler.currentTime)
        assertTrue("手动刷新必须逐只强刷", loader.fetches().all { it.forceRefresh })
        assertEquals("一轮手动刷新只在开头解除一次熔断", 1, loader.manualRefreshCount)
    }

    // ---------- 六：跨进程断点续跑 ----------

    @Test
    fun `重启后接着最久没尝试的补_不从市值头部重来`() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val assets = (1..30).map { index -> fund(index.toLong(), code(index)) }
        // 上一轮进程已经把市值大的 16~30 抓过（尝试表落盘了），1~15 从未尝试。
        val loader = FakeHoldingLoader()
        loader.attemptedAt = (16..30).associate { index -> code(index) to 5_000L + index }
        val vm = viewModel(assets = assets, loader = loader)

        vm.onEnter()
        advanceUntilIdle()

        // 从未尝试（游标 0）的 1~15 排最前，同刻按市值降序 → 15..11（单次上限 5）
        assertEquals((15 downTo 11).map { code(it) }, loader.fetchCodes())
    }

    @Test
    fun `进入态跳过刚回源失败仍未缓存的基金_不每次进入都重抓同一批`() = runTest {
        // 2027-01-02 真机：失败结果不写缓存，旧每次切回穿透页都把同一批未命中基金重抓一遍。
        // 最近 5 分钟内尝试过且仍无缓存的，进入态先跳过（仍留在 pending 里，稍后自动再补）。
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val assets = (1..10).map { index -> fund(index.toLong(), code(index)) }
        val loader = FakeHoldingLoader()
        val justNow = System.currentTimeMillis()
        loader.attemptedAt = (1..5).associate { index -> code(index) to justNow - 10_000L }
        val vm = viewModel(assets = assets, loader = loader)

        vm.onEnter()
        advanceUntilIdle()

        assertEquals(
            "跳过刚失败的 1~5，只补从未尝试的 6~10（同刻按市值降序）",
            (10 downTo 6).map { code(it) },
            loader.fetchCodes()
        )
        assertEquals("被跳过的 5 只仍留在待补清单", 5, vm.progress.value?.pending)
        assertEquals("补抓收尾后不保持后台补抓态", false, vm.uiState.value.backgroundFetching)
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
        assertEquals(5, fetched.size)
        assertEquals("同一只不得在同一轮内重复抓取", fetched.size, fetched.distinct().size)
    }

    @Test
    fun `档案无数据的快照不计入已补`() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val emptyKey = code(2)
        val assets = (1..3).map { index -> fund(index.toLong(), code(index)) }
        val loader = FakeHoldingLoader()
        loader.emptyArchiveKeys = setOf(emptyKey)
        val vm = viewModel(assets = assets, loader = loader)

        vm.onEnter()
        advanceUntilIdle()

        val progress = vm.progress.value!!
        assertEquals("3 只里 1 只档案无数据 → 已补 2", 2, progress.filled)
        assertEquals(3, progress.total)
        assertEquals(1, progress.noData)
        assertEquals("无数据的不算待补", 0, progress.pending)
    }

    @Test
    fun `手动刷新续补后目标ETF不重复强刷`() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val feederKey = "fund_110001"
        val assets = (1..19).map { index -> fund(index.toLong(), code(index)) } +
            fund(100, feederKey)
        val cached = mapOf(
            feederKey to snapshot(
                feederKey,
                fetchedAt = 1_000L,
                etfCode = "510300",
                etfRatioPercent = 90.0
            )
        )
        val loader = FakeHoldingLoader(cached = cached)
        loader.gate = CompletableDeferred()
        val vm = viewModel(assets = assets, loader = loader)

        vm.refresh(forceRefresh = true)
        runCurrent()
        assertEquals("手动刷新首批第一只正卡在网络上", 1, loader.fetches().size)
        // 刷新进行中退回再进：收尾会有续补小批，从而触发第二次 resolveDirect。
        vm.onEnter()
        runCurrent()
        assertEquals(1, loader.fetches().size)

        loader.gate!!.complete(Unit)
        advanceUntilIdle()

        val targetFetches = loader.fetches().filter { it.code == "510300" }
        assertEquals("目标 ETF 整轮只应请求一次，续补后不得再次强刷", 1, targetFetches.size)
        assertTrue("唯一一次目标 ETF 请求来自手动刷新首轮", targetFetches.all { it.forceRefresh })
        assertFalse(vm.uiState.value.isLoading)
        assertFalse(vm.uiState.value.backgroundFetching)
    }

    @Test
    fun `自持目标ETF时二次穿透沿用自持归一键_不另发6位请求码`() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val feederKey = "fund_110001"
        val targetSymbol = "sh510300"
        // 目标 ETF 自持但缓存缺失，且市值最小（进入态首批 5 只轮不到它）；
        // 二次穿透先于它的首抓发生，必须直接走自持归一键 sh510300。
        val assets = (3..7).map { index -> fund(index.toLong(), code(index)) } +
            fund(2, targetSymbol) +
            fund(1, feederKey)
        val cached = mapOf(
            feederKey to snapshot(
                feederKey,
                fetchedAt = 1_000L,
                etfCode = "510300",
                etfRatioPercent = 90.0
            )
        )
        val loader = FakeHoldingLoader(cached = cached)
        val vm = viewModel(assets = assets, loader = loader)

        vm.onEnter()
        advanceUntilIdle()

        val codes = loader.fetchCodes()
        assertTrue("应复用自持归一键 sh510300 取目标 ETF: $codes", "sh510300" in codes)
        assertFalse("不得另发裸 6 位请求码形成第二份缓存: $codes", "510300" in codes)
    }

    @Test
    fun `手动刷新进度单列本轮强刷k比15_不冻在已补NN`() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val assets = (1..20).map { index -> fund(index.toLong(), code(index)) }
        val cached = assets.associate { asset ->
            val key = asset.symbol!!
            key to snapshot(key, fetchedAt = asset.id * 1_000L)
        }
        val loader = FakeHoldingLoader(cached = cached)
        // 卡住第一只回源：停在首屏帧，才能观察到「已补 N/N 但本轮强刷 0/15」。
        loader.gate = CompletableDeferred()
        val vm = viewModel(assets = assets, loader = loader)

        vm.refresh(forceRefresh = true)
        runCurrent()

        val start = vm.progress.value!!
        assertEquals("强刷首屏：已补仍是 N/N", 20, start.filled)
        assertEquals(20, start.total)
        assertEquals("本轮强刷从 0 开始", 0, start.forceDone)
        assertEquals("本轮强刷批大小 15", 15, start.forceTotal)

        loader.gate!!.complete(Unit)
        advanceUntilIdle()

        val done = vm.progress.value!!
        assertEquals(20, done.filled)
        assertEquals(15, done.forceDone)
        assertEquals(15, done.forceTotal)
    }

    @Test
    fun `自持目标ETF已被二次穿透抓到时同步进快照_不再计入待补抓`() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val feederKey = "fund_110001"
        val targetSymbol = "sh510300"
        // 5 只市值更大的缺失基金占满进入态首批；自持目标 ETF 市值最小，首批轮不到。
        val assets = (1..5).map { index -> fund(100L + index, code(index + 10)) } +
            fund(3, targetSymbol) +
            fund(2, feederKey)
        val cached = mapOf(
            feederKey to snapshot(
                feederKey,
                fetchedAt = 1_000L,
                etfCode = "510300",
                etfRatioPercent = 90.0
            )
        )
        val loader = FakeHoldingLoader(cached = cached)
        val vm = viewModel(assets = assets, loader = loader)

        vm.onEnter()
        advanceUntilIdle()

        val state = vm.uiState.value
        val targetFetches = loader.fetchCodes().count { it == targetSymbol }
        assertEquals("自持目标 ETF 经二次穿透只抓一次", 1, targetFetches)
        assertTrue(
            "自持目标 ETF 已有快照，不应再进未穿透列表",
            state.result.unpenetrated.none { it.fundSymbol == targetSymbol }
        )
        // 6 只缺失里首批补 5 只，自持目标 ETF 由二次穿透补上 → 不应算待补抓。
        assertEquals("自持目标 ETF 不再计入待补抓", 0, state.result.pendingFundCount)
        assertEquals(7, vm.progress.value?.filled)
        assertEquals(0, vm.progress.value?.pending)
    }

    @Test
    fun `有缓存基金刷新失败沿用旧数据_提示不写已列入未穿透列表`() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val key1 = "fund_110022"
        val key2 = "fund_110023"
        val cached = mapOf(
            key1 to snapshot(key1, fetchedAt = 1_000L),
            key2 to snapshot(key2, fetchedAt = 1_000L)
        )
        val loader = FakeHoldingLoader(cached = cached)
        loader.failKeys = setOf(key1)
        val vm = viewModel(
            assets = listOf(fund(1, key1), fund(2, key2)),
            loader = loader
        )

        vm.refresh(forceRefresh = true)
        advanceUntilIdle()

        val state = vm.uiState.value
        val error = state.error.orEmpty()
        assertTrue("有旧快照时提示应写沿用缓存: $error", error.contains("沿用缓存数据"))
        assertFalse("不得写已列入未穿透列表: $error", error.contains("已列入未穿透列表"))
        assertTrue("旧快照仍产出敞口，不进未穿透列表", state.result.unpenetrated.isEmpty())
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

    @Test
    fun `补抓进度走独立流_逐只更新不触发整页uiState发射`() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val loader = FakeHoldingLoader()
        val vm = viewModel(
            assets = listOf(fund(1, "fund_110022"), fund(2, "fund_000961")),
            loader = loader
        )
        val emissions = mutableListOf<PortfolioLookthroughViewModel.UiState>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            vm.uiState.collect { emissions += it }
        }

        vm.onEnter()
        runCurrent()

        // 首屏 publish 后：第一只已补完、第二只还在 900ms 轮间间隔里排队。
        val afterFirstPublish = emissions.size
        assertEquals(1, vm.progress.value?.filled)
        assertEquals(2, vm.progress.value?.total)
        assertEquals(1, vm.progress.value?.pending)
        assertTrue("补抓中整页状态保持后台补抓", vm.uiState.value.backgroundFetching)
        assertEquals(
            "逐只推进度不得改写整页 UiState（否则整页 600+ 行列表随每只基金重组）",
            afterFirstPublish,
            emissions.size
        )

        advanceUntilIdle()
        assertEquals(2, vm.progress.value?.filled)
        assertEquals(0, vm.progress.value?.pending)
        assertTrue("收尾 publish 仍应更新整页结果", emissions.size > afterFirstPublish)
        assertEquals(2, vm.uiState.value.result.penetratedFundCount)
    }

    @Test
    fun `穿透计算在注入调度器执行_uiState写回仍在主线程`() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val calcScheduler = TestCoroutineScheduler()
        val calcDispatcher = StandardTestDispatcher(calcScheduler)
        val vm = viewModel(
            assets = listOf(fund(1, "fund_110022")),
            loader = FakeHoldingLoader(),
            calculationDispatcher = calcDispatcher
        )

        vm.onEnter()
        runCurrent()
        assertTrue("计算在独立调度器排队，主线程不应同步完成首屏 publish", vm.uiState.value.isLoading)

        calcScheduler.advanceUntilIdle()
        assertTrue(
            "计算结果回到主线程队列后，未推进主线程前不得写 uiState",
            vm.uiState.value.isLoading
        )

        runCurrent()
        assertFalse("主线程推进后才应用计算结果", vm.uiState.value.isLoading)

        calcScheduler.advanceUntilIdle()
        runCurrent()
        assertFalse(vm.uiState.value.backgroundFetching)
        assertEquals(1, vm.uiState.value.result.penetratedFundCount)
    }

    private fun snapshot(
        fundCode: String,
        fetchedAt: Long,
        archiveThrottled: Boolean = false,
        etfCode: String = "",
        etfRatioPercent: Double = 0.0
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
        etfCode = etfCode,
        etfName = if (etfCode.isEmpty()) "" else "测试ETF",
        etfRatioPercent = etfRatioPercent,
        fetchedAt = fetchedAt,
        // 移动端口径：不满足「全量快照」，指数权重对账不会因此发起网络请求。
        source = FundHoldingParser.SOURCE_MOBILE,
        archiveThrottled = archiveThrottled
    )

    private fun viewModel(
        assets: List<Asset>,
        loader: FundHoldingLoader,
        calculationDispatcher: CoroutineDispatcher = Dispatchers.Unconfined
    ): PortfolioLookthroughViewModel {
        // 显式 stub（不用 relaxed）：忘了 stub 应该报错，而不是静默返回默认值。
        val repository = mockk<AssetRepository>()
        every { repository.getAllAssets() } returns flowOf(assets)
        return PortfolioLookthroughViewModel(
            repository,
            loader,
            calculationDispatcher = calculationDispatcher
        ).also { vm = it }
    }

    /**
     * 可控的假 loader：记录每次调用的形态，回源可被 [gate] 卡住。
     *
     * 关键点：它与生产实现同口径——**仍新鲜且没要求强刷时直接命中缓存、不发请求**；
     * [expiredKeys] 用来模拟「缓存过期」，只读探测会失败、必须回源。
     */
    private class FakeHoldingLoader(
        cached: Map<String, FundHoldingParser.Snapshot> = emptyMap()
    ) : FundHoldingLoader {

        data class Call(
            val code: String,
            val forceRefresh: Boolean,
            val cacheOnly: Boolean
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

        /** 这些键的缓存视为已过期：cacheOnly 失败，非强刷也会回源。 */
        var expiredKeys: Set<String> = emptySet()

        /** 这些键回源时失败（用于验证「有缓存沿用」与「无缓存进未穿透」的文案分流）。 */
        var failKeys: Set<String> = emptySet()

        var onFetch: (String) -> FundHoldingParser.Snapshot = { code ->
            snapshotOf(code, fetchedAtSeed++)
        }

        override fun lastAttemptAt(fundCode: String): Long = attemptedAt[fundCode] ?: 0L

        override suspend fun getHoldings(
            fundCode: String,
            forceRefresh: Boolean,
            cacheOnly: Boolean
        ): Result<FundHoldingParser.Snapshot> {
            calls += Call(fundCode, forceRefresh, cacheOnly)
            if (cacheOnly) {
                if (fundCode in expiredKeys) {
                    return Result.failure(
                        IllegalStateException("持仓缓存已过期（只读模式）：$fundCode")
                    )
                }
                val cachedSnapshot = snapshots[fundCode]
                    ?: return Result.failure(IllegalStateException("持仓缓存未命中（只读模式）：$fundCode"))
                return Result.success(cachedSnapshot.copy(isFromCache = true))
            }
            if (!forceRefresh && fundCode !in expiredKeys) {
                snapshots[fundCode]?.let { return Result.success(it.copy(isFromCache = true)) }
            }
            inFlightFetches++
            maxInFlightFetches = maxOf(maxInFlightFetches, inFlightFetches)
            try {
                gate?.await()
                if (fundCode in failKeys) {
                    return Result.failure(IllegalStateException("模拟持仓抓取失败：$fundCode"))
                }
                val snapshot = if (fundCode in emptyArchiveKeys) {
                    emptyArchiveOf(fundCode)
                } else {
                    onFetch(fundCode)
                }
                snapshots[fundCode] = snapshot
                expiredKeys = expiredKeys - fundCode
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
