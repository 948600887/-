package com.example.stockdiary.ui.viewmodels

import android.content.Context
import com.example.stockdiary.data.repository.DividendIncomeUseCase
import com.example.stockdiary.data.prefs.DashboardPreferencesManager
import com.example.stockdiary.data.repository.AssetRepository
import com.example.stockdiary.data.repository.DividendRepository
import com.example.stockdiary.data.sync.PriceSyncCoordinator
import com.example.stockdiary.data.price.SyncResult
import com.example.stockdiary.data.sync.SyncScenario
import com.example.stockdiary.database.Asset
import com.example.stockdiary.database.AssetType
import io.mockk.coEvery
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkAll
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

/**
 * F-06：刷新单飞必须是**进程级**的。
 *
 * 首页（DashboardViewModel）与持仓页（PortfolioViewModel）各自 new 一个 Runner；
 * 原先锁与在途 job 是实例字段，两页同时刷新会并发跑两道 phase-2（互相顶掉当日快照、
 * 并发重算并回写收入缓存）。这里用两个 Runner 实例钉住「第二个必须合并等待」。
 */
class TwoPhaseRefreshRunnerSingleFlightTest {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private val context = mockk<Context>(relaxed = true)
    private val repository = mockk<AssetRepository>(relaxed = true)
    private val incomeUseCase = mockk<DividendIncomeUseCase>(relaxed = true)
    private val preferencesManager = mockk<DashboardPreferencesManager>(relaxed = true)
    private val dividendRepository = mockk<DividendRepository>(relaxed = true)
    private val exceptionHandler = CoroutineExceptionHandler { _, _ -> }

    private val asset = Asset(
        id = 1L,
        name = "贵州茅台",
        type = AssetType.STOCK,
        symbol = "sh600519",
        account = "测试账户",
        balance = 1.0,
        currentPrice = 100.0
    )

    private fun runner() = TwoPhaseRefreshRunner(
        scope = scope,
        context = context,
        repository = repository,
        incomeUseCase = incomeUseCase,
        preferencesManager = preferencesManager,
        dividendRepository = dividendRepository,
        exceptionHandler = exceptionHandler
    )

    @Before
    fun setUp() {
        TwoPhaseRefreshRunner.resetSingleFlightForTesting()
        mockkObject(PriceSyncCoordinator)
    }

    @After
    fun tearDown() {
        TwoPhaseRefreshRunner.resetSingleFlightForTesting()
        scope.cancel()
        unmockkAll()
    }

    @Test
    fun `首页刷新在途时持仓页刷新被合并_不重复发起第二轮同步`() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        var syncCalls = 0
        coEvery { PriceSyncCoordinator.sync(any(), any(), any()) } coAnswers {
            syncCalls += 1
            gate.await()
            SyncResult(0, 0)
        }
        val dashboardUi = mockk<IncomeRefreshUi>(relaxed = true)
        val portfolioUi = mockk<IncomeRefreshUi>(relaxed = true)

        runner().refresh(
            tag = "DashboardVM",
            scenario = SyncScenario.DASHBOARD_FULL_REFRESH,
            currentAssets = listOf(asset),
            assetsFrameReady = true,
            ui = dashboardUi
        )
        // Unconfined：第一轮已进入 PriceSyncCoordinator.sync 并挂起在 gate 上
        assertEquals(1, syncCalls)

        // 另一个页面（另一个 Runner 实例）在同一时刻点刷新
        runner().refresh(
            tag = "PortfolioVM",
            scenario = SyncScenario.PORTFOLIO_FULL_REFRESH,
            currentAssets = listOf(asset),
            assetsFrameReady = true,
            ui = portfolioUi
        )

        assertEquals("在途轮次未结束时不得再起一轮同步", 1, syncCalls)
        // R-03：被合并的页面也要立刻进入刷新态（否则用户点了刷新没有任何反馈）
        verify(exactly = 1) { portfolioUi.setRefreshing(true) }
        verify(exactly = 0) { portfolioUi.setRefreshing(false) }

        // 结束在途轮次（取消路径），释放进程级单飞
        gate.completeExceptionally(CancellationException("结束在途轮次"))
        verify(timeout = 1_000, atLeast = 1) { portfolioUi.setRefreshing(false) }
        verify(exactly = 1) { dashboardUi.setRefreshing(true) }

        // 释放后另一页面可以正常发起新一轮
        coEvery { PriceSyncCoordinator.sync(any(), any(), any()) } coAnswers {
            syncCalls += 1
            SyncResult(0, 0)
        }
        runner().refresh(
            tag = "PortfolioVM",
            scenario = SyncScenario.PORTFOLIO_FULL_REFRESH,
            currentAssets = listOf(asset),
            assetsFrameReady = true,
            ui = portfolioUi
        )
        assertEquals("单飞释放后应能正常开跑", 2, syncCalls)
        verify(exactly = 2) { portfolioUi.setRefreshing(true) }
    }

    @Test
    fun `R03 被合并的页面在在途轮次结束后收到本轮结果并收起刷新态`() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val expected = SyncResult(successCount = 2, failedCount = 1)
        coEvery { PriceSyncCoordinator.sync(any(), any(), any()) } coAnswers {
            gate.await()
            expected
        }
        val dashboardUi = mockk<IncomeRefreshUi>(relaxed = true)
        val portfolioUi = mockk<IncomeRefreshUi>(relaxed = true)

        runner().refresh(
            tag = "DashboardVM",
            scenario = SyncScenario.DASHBOARD_FULL_REFRESH,
            currentAssets = listOf(asset),
            assetsFrameReady = true,
            ui = dashboardUi
        )
        runner().refresh(
            tag = "PortfolioVM",
            scenario = SyncScenario.PORTFOLIO_FULL_REFRESH,
            currentAssets = listOf(asset),
            assetsFrameReady = true,
            ui = portfolioUi
        )

        verify(exactly = 1) { portfolioUi.setRefreshing(true) }
        verify(exactly = 0) { portfolioUi.setRefreshing(false) }

        gate.complete(Unit)

        verify(timeout = 2_000) { portfolioUi.setPendingSyncResult(expected) }
        verify(timeout = 2_000) { portfolioUi.setRefreshing(false) }
    }

    @Test
    fun `P3-04 同步失败轮向合并页回放失败文案并收起刷新态`() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        coEvery { PriceSyncCoordinator.sync(any(), any(), any()) } coAnswers {
            gate.await()
            throw IllegalStateException("network down")
        }
        val dashboardUi = mockk<IncomeRefreshUi>(relaxed = true)
        val portfolioUi = mockk<IncomeRefreshUi>(relaxed = true)

        runner().refresh(
            tag = "DashboardVM",
            scenario = SyncScenario.DASHBOARD_FULL_REFRESH,
            currentAssets = listOf(asset),
            assetsFrameReady = true,
            ui = dashboardUi
        )
        runner().refresh(
            tag = "PortfolioVM",
            scenario = SyncScenario.PORTFOLIO_FULL_REFRESH,
            currentAssets = listOf(asset),
            assetsFrameReady = true,
            ui = portfolioUi
        )

        gate.complete(Unit)

        // 原先合并页读的是「最近完成字段」，本轮（phase-1 抛错）走到 finally 也会写；现在由本轮
        // 自己的 RefreshOutcome 回放：同步失败文案必须原样到达合并页，且是同一表述
        verify(timeout = 2_000) { portfolioUi.setErrorIfAbsent("刷新失败：network down") }
        verify(timeout = 2_000) { portfolioUi.setRefreshing(false) }
    }

    @Test
    fun `P3-04 同一页重复合并只登记一次等待_不重复回放`() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val expected = SyncResult(successCount = 1, failedCount = 0)
        coEvery { PriceSyncCoordinator.sync(any(), any(), any()) } coAnswers {
            gate.await()
            expected
        }
        val dashboardUi = mockk<IncomeRefreshUi>(relaxed = true)
        val portfolioUi = mockk<IncomeRefreshUi>(relaxed = true)

        val round = runner()
        round.refresh(
            tag = "DashboardVM",
            scenario = SyncScenario.DASHBOARD_FULL_REFRESH,
            currentAssets = listOf(asset),
            assetsFrameReady = true,
            ui = dashboardUi
        )
        // 持仓页连点两次刷新：只应登记一个等待者，否则回放两遍、转圈也会被提前收掉
        round.refresh(
            tag = "PortfolioVM",
            scenario = SyncScenario.PORTFOLIO_FULL_REFRESH,
            currentAssets = listOf(asset),
            assetsFrameReady = true,
            ui = portfolioUi
        )
        round.refresh(
            tag = "PortfolioVM",
            scenario = SyncScenario.PORTFOLIO_FULL_REFRESH,
            currentAssets = listOf(asset),
            assetsFrameReady = true,
            ui = portfolioUi
        )
        verify(exactly = 1) { portfolioUi.setRefreshing(true) }

        gate.complete(Unit)

        verify(timeout = 2_000, exactly = 1) { portfolioUi.setPendingSyncResult(expected) }
        verify(timeout = 2_000, exactly = 1) { portfolioUi.setRefreshing(false) }
    }
}
