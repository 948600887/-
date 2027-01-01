package com.example.stockdiary.ui.viewmodels

import androidx.lifecycle.viewModelScope
import com.example.stockdiary.common.Result
import com.example.stockdiary.data.calculator.PortfolioLookthroughCalculator
import com.example.stockdiary.data.repository.AssetRepository
import com.example.stockdiary.database.Asset
import com.example.stockdiary.database.AssetType
import com.example.stockdiary.network.FundHoldingLoader
import com.example.stockdiary.network.FundHoldingParser
import com.example.stockdiary.data.price.ExchangeRateManager
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * 「刷新时首屏不能把二次穿透路径丢掉」的回归（2026-12-22）。
 *
 * ## 为什么要专钉这三条
 *
 * 首屏那一帧 `publish(...)` 用的是**本轮**参数，而 [com.example.stockdiary.data.calculator
 * .LookthroughEtfResolver] 要等本轮 15 只抓完（15 × 900ms ≈ 20~45 秒）才跑。旧实现首屏把
 * `penetrationPaths` 传成空 map，于是这段时间联接基金全部退回「自己前十大」：
 * `fund_007467` 的中国银行从 1.88%（经目标 ETF 缩放）/¥130.35 掉到 0.01%/¥0.69，
 * 整行差 ¥129.66，而且这一帧会一直挂到本轮抓完才消失。上一版只给代理权重加了
 * `lastProxySnapshot`，穿透路径没有对应的「上一份」，属同类缺陷只修一半。
 *
 * 所以钉三件事：
 * - 轮次衔接上时，首屏**复用**上一轮的穿透产物（路径 + 缩放后的快照），联接仍按缩放显示，
 *   且收尾金额与首屏一致——也就是「刷新时联接金额不再跳动」；
 * - 没有上一份（首次进入）时行为**一个字节不变**：首屏仍是自己前十大，收尾才穿透；
 * - 轮次对不上（中途取消过一轮）时**不得**复用：宁可首屏先不穿透，也不能把旧路径错标到本轮。
 *
 * ## 调度
 *
 * `runTest` + [UnconfinedTestDispatcher]（共享 `testScheduler`，`delay(900)` 仍走虚拟时钟）：
 * 用 [FakeLoader.gate] 把网络卡住，`onEnter()` 一返回就停在「缓存已上屏、本轮还没抓完」
 * 的那一帧，不必额外推进调度。
 *
 * **收尾必须等本页自己的协程跑完**：每轮收尾会起一个 `IndexWeightCheckRunner` 协程
 * （`withContext(Dispatchers.IO)` 之后再切回 Main）。它若在 `Dispatchers.resetMain()` 之后
 * 才切回，`TestMainDispatcher` 会抛 `MissingMainCoroutineDispatcher`，并被算成**下一个用例**的
 * `UncaughtExceptionsBeforeTest`——本仓库其它 VM 单测都靠 `Thread.sleep(5)` 兜住，
 * 这里改成等 `viewModelScope` 的子协程真正结束，不再靠时间。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PortfolioLookthroughFirstFramePathsTest {

    /** 本用例创建的 VM：`tearDown` 要等它的子协程跑完再撤 Main。 */
    private var vm: PortfolioLookthroughViewModel? = null

    @Before
    fun setUp() {
        // 汇率是进程级单例：本类全用 CNY（汇率 1.0），先复位避免被别的用例改成 live 值。
        ExchangeRateManager.resetForTesting()
    }

    @After
    fun tearDown() {
        // 见类注释：等 IndexWeightCheckRunner 那类旁路协程跑完，再撤 Main。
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

    @Test
    fun `首屏复用上一轮的穿透产物_联接仍按缩放显示`() = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        val loader = FakeLoader(mutableMapOf(FEEDER_KEY to feederSnapshot()))
        val vm = viewModel(loader)

        // 第一轮完整跑完：路径与缩放后的快照落到 VM 上（1.88% × 持有 95% = 1.786%）。
        vm.onEnter()
        advanceUntilIdle()
        assertEquals(1.786, bankRatio(vm), 1e-6)

        // 第二轮把另一只缺失基金的回源卡住：这时停在首屏帧（缓存已出屏、后台补抓未收尾）。
        loader.evict(EXTRA_FUND_KEY)
        loader.gate = CompletableDeferred()
        vm.onEnter()
        runCurrent()

        assertFalse("首屏缓存出屏后 isLoading 即为 false", vm.uiState.value.isLoading)
        assertTrue("后台补抓仍在进行", vm.uiState.value.backgroundFetching)
        assertEquals("首屏不得退回自己前十大（0.01%）", 1.786, bankRatio(vm), 1e-6)
        assertEquals("首屏就应按「经目标 ETF 穿透」计数", 1, vm.uiState.value.result.etfPenetratedFundCount)
        assertTrue(
            "首屏的穿透说明必须是「经目标 ETF」，不能是回落文案",
            bankSource(vm).penetrationNote.orEmpty().contains("经目标 ETF")
        )

        // 收尾后金额与首屏一致：这正是「刷新时联接金额不再跳动」。
        loader.gate!!.complete(Unit)
        advanceUntilIdle()
        assertEquals(1.786, bankRatio(vm), 1e-6)
        assertEquals(1, vm.uiState.value.result.etfPenetratedFundCount)
    }

    @Test
    fun `没有上一轮路径时首屏行为不变_仍退回自己前十大`() = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        val loader = FakeLoader(mutableMapOf(FEEDER_KEY to feederSnapshot()))
        val vm = viewModel(loader)

        loader.gate = CompletableDeferred()
        vm.onEnter()
        runCurrent()

        assertFalse(vm.uiState.value.isLoading)
        assertTrue(vm.uiState.value.backgroundFetching)
        assertEquals("首次进入没有上一份，首屏仍是自己前十大", 0.01, bankRatio(vm), 1e-6)
        assertEquals(0, vm.uiState.value.result.etfPenetratedFundCount)
        assertNull("没有路径就不该有穿透说明", bankSource(vm).penetrationNote)

        loader.gate!!.complete(Unit)
        advanceUntilIdle()
        assertEquals("收尾照旧穿透", 1.786, bankRatio(vm), 1e-6)
    }

    @Test
    fun `轮次变化不串用上一轮的路径`() = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        val loader = FakeLoader(mutableMapOf(FEEDER_KEY to feederSnapshot()))
        val vm = viewModel(loader)

        // 第一轮跑完：VM 上记下第 1 轮的路径。
        vm.onEnter()
        advanceUntilIdle()
        assertEquals(1.786, bankRatio(vm), 1e-6)

        // 第二轮中途被取消（用户刚好在这一轮离开 / 进程内取消）：它没有收尾，
        // 路径仍停在「第 1 轮」。
        loader.cancelFetch = true
        vm.refresh(forceRefresh = true)
        advanceUntilIdle()

        // 第三轮首屏：上一份属于两轮之前，轮次对不上 → 不得复用，否则会把上一轮的
        // 目标 ETF 错标到这一轮。
        loader.cancelFetch = false
        loader.evict(EXTRA_FUND_KEY)
        loader.gate = CompletableDeferred()
        vm.onEnter()
        runCurrent()

        assertFalse("首屏缓存出屏后 isLoading 即为 false", vm.uiState.value.isLoading)
        assertTrue("后台补抓仍在进行", vm.uiState.value.backgroundFetching)
        assertEquals("轮次对不上时不得复用旧路径", 0.01, bankRatio(vm), 1e-6)
        assertEquals(0, vm.uiState.value.result.etfPenetratedFundCount)

        // 只是首屏不复用：本轮收尾仍会正常穿透。
        loader.gate!!.complete(Unit)
        advanceUntilIdle()
        assertEquals(1.786, bankRatio(vm), 1e-6)
    }

    @Test
    fun `持有比例变化时首屏不复用上一轮缩放快照`() = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        val loader = FakeLoader(mutableMapOf(FEEDER_KEY to feederSnapshot()))
        val vm = viewModel(loader)

        vm.onEnter()
        advanceUntilIdle()
        assertEquals(1.786, bankRatio(vm), 1e-6)

        // 缓存里持有比例从 95% 变成 50%：上一轮按 95% 缩放的快照不能继续复用。
        loader.put(FEEDER_KEY, feederSnapshot().copy(etfRatioPercent = 50.0))
        loader.evict(EXTRA_FUND_KEY)
        loader.gate = CompletableDeferred()
        vm.onEnter()
        runCurrent()

        assertEquals("比例不一致时首屏退回自己前十大", 0.01, bankRatio(vm), 1e-6)
        assertEquals(0, vm.uiState.value.result.etfPenetratedFundCount)

        loader.gate!!.complete(Unit)
        advanceUntilIdle()
        assertEquals("收尾按新比例 50% 缩放", 0.94, bankRatio(vm), 1e-6)
    }

    @Test
    fun `缓存快照不再满足联接判据时首屏不复用上一轮路径`() = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        val loader = FakeLoader(mutableMapOf(FEEDER_KEY to feederSnapshot()))
        val vm = viewModel(loader)

        vm.onEnter()
        advanceUntilIdle()
        assertEquals(1.786, bankRatio(vm), 1e-6)

        // 股票占比升到 50%，不再满足联接判据（前十大 ≤20%）；旧路径必须作废。
        loader.put(
            FEEDER_KEY,
            feederSnapshot().copy(
                stocks = listOf(bank(50.0)),
                coveragePercent = 50.0
            )
        )
        loader.evict(EXTRA_FUND_KEY)
        loader.gate = CompletableDeferred()
        vm.onEnter()
        runCurrent()

        assertEquals("isFeeder 不成立时首屏按自己前十大显示", 50.0, bankRatio(vm), 1e-6)
        assertNull(bankSource(vm).penetrationNote)

        loader.gate!!.complete(Unit)
        advanceUntilIdle()
        assertEquals("收尾也不得再按联接穿透", 50.0, bankRatio(vm), 1e-6)
    }

    // ---------- 夹具 ----------

    /** 中国银行这一行的来源明细（整页只有这一只基金、一只标的）。 */
    private fun bankSource(vm: PortfolioLookthroughViewModel): PortfolioLookthroughCalculator.ExposureSource =
        vm.uiState.value.result.exposures
            .single { exposure -> exposure.name == "中国银行" }
            .sources
            .single()

    private fun bankRatio(vm: PortfolioLookthroughViewModel): Double = bankSource(vm).ratioPercent

    private fun viewModel(loader: FundHoldingLoader): PortfolioLookthroughViewModel {
        val asset = Asset(
            id = 1,
            name = "测试联接基金",
            type = AssetType.FUND,
            symbol = FEEDER_KEY,
            account = "测试账户",
            balance = 100.0,
            // 市值 100 × 100 = ¥10,000（CNY），缩放后中国银行 ≈ ¥178.60。
            currentPrice = 100.0,
            currency = "CNY"
        )
        val extra = Asset(
            id = 2,
            name = "测试缺失基金",
            type = AssetType.FUND,
            symbol = EXTRA_FUND_KEY,
            account = "测试账户",
            balance = 100.0,
            currentPrice = 1.0,
            currency = "CNY"
        )
        // 显式 stub（不用 relaxed）：忘了 stub 应该报错，而不是静默返回默认值。
        val repository = mockk<AssetRepository>()
        every { repository.getAllAssets() } returns flowOf(listOf(asset, extra))
        return PortfolioLookthroughViewModel(
            repository,
            loader,
            calculationDispatcher = Dispatchers.Unconfined
        ).also { vm = it }
    }

    /**
     * 可控的假 loader：与生产实现同口径——仍新鲜且没要求越 TTL 时直接命中缓存、不发请求。
     *
     * [gate] 用来卡住回源（停在首屏帧），[cancelFetch] 用来模拟「这一轮被取消」。
     */
    private class FakeLoader(
        private val cached: MutableMap<String, FundHoldingParser.Snapshot>
    ) : FundHoldingLoader {

        var gate: CompletableDeferred<Unit>? = null
        var cancelFetch = false

        /** 模拟这一只缓存过期 / 缺失（让新一轮有真实要补的基金，从而可被 gate 卡住）。 */
        fun evict(fundCode: String) {
            cached.remove(fundCode)
        }

        fun put(fundCode: String, snapshot: FundHoldingParser.Snapshot) {
            cached[fundCode] = snapshot
        }

        override suspend fun getHoldings(
            fundCode: String,
            forceRefresh: Boolean,
            cacheOnly: Boolean
        ): Result<FundHoldingParser.Snapshot> {
            if (cacheOnly) {
                val snapshot = cached[fundCode]
                    ?: return Result.failure(
                        IllegalStateException("持仓缓存未命中（只读模式）：$fundCode")
                    )
                return Result.success(snapshot.copy(isFromCache = true))
            }
            if (!forceRefresh) {
                cached[fundCode]?.let { return Result.success(it.copy(isFromCache = true)) }
            }
            gate?.await()
            if (cancelFetch) throw CancellationException("本轮被取消")
            val snapshot = when (fundCode) {
                TARGET_ETF_CODE -> targetSnapshot()
                FEEDER_KEY -> feederSnapshot()
                else -> plainSnapshot(fundCode)
            }
            cached[fundCode] = snapshot
            return Result.success(snapshot)
        }
    }

    private companion object {
        const val FEEDER_KEY = "fund_007467"
        const val EXTRA_FUND_KEY = "fund_110022"
        const val TARGET_ETF_CODE = "510050"

        /** 普通基金快照（非联接）：季报来源，不触发指数权重对账；标的用另一只银行避免与联接混行。 */
        fun plainSnapshot(fundCode: String) = FundHoldingParser.Snapshot(
            fundCode = fundCode,
            reportDate = "2026-06-30",
            stocks = listOf(
                FundHoldingParser.StockHolding(
                    code = "600036",
                    name = "招商银行",
                    ratioPercent = 9.9,
                    exchange = "1",
                    indexCode = "",
                    industry = "银行"
                )
            ),
            bondCount = 0,
            fofCount = 0,
            fetchedAt = 3_000L,
            coveragePercent = 92.0,
            source = FundHoldingParser.SOURCE_ARCHIVE_QUARTER
        )

        /** 联接基金自己那份：档案前十大只有 0.01% 的中国银行，但带着目标 ETF 与持有比例。 */
        fun feederSnapshot() = FundHoldingParser.Snapshot(
            fundCode = FEEDER_KEY,
            reportDate = "2026-06-30",
            stocks = listOf(bank(0.01)),
            bondCount = 0,
            fofCount = 0,
            etfCode = TARGET_ETF_CODE,
            etfName = "上证50ETF",
            etfRatioPercent = 95.0,
            fetchedAt = 1_000L,
            coveragePercent = 1.88,
            // 刻意用**季报**来源而不是全量：`IndexWeightCheckRunner` 只对「全量 + 有持仓」
            // 的快照发起真实网络对账（3 只 × 阻塞请求），那会在用例结束后还挂在 IO 线程上，
            // 撞上 `Dispatchers.resetMain()` 变成 CoroutinesInternalError（既有用例同口径）。
            source = FundHoldingParser.SOURCE_ARCHIVE_QUARTER
        )

        /** 目标 ETF 的持仓：中国银行 1.88%，经 95% 缩放后应为 1.786%。 */
        fun targetSnapshot() = FundHoldingParser.Snapshot(
            fundCode = TARGET_ETF_CODE,
            reportDate = "2026-06-30",
            stocks = listOf(bank(1.88)),
            bondCount = 0,
            fofCount = 0,
            fetchedAt = 2_000L,
            coveragePercent = 1.88,
            source = FundHoldingParser.SOURCE_MOBILE
        )

        fun bank(ratioPercent: Double) = FundHoldingParser.StockHolding(
            code = "601988",
            name = "中国银行",
            ratioPercent = ratioPercent,
            exchange = "1",
            indexCode = "",
            industry = "银行"
        )
    }
}
