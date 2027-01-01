package com.example.stockdiary

import android.content.Context
import com.example.stockdiary.data.repository.AssetRepository
import com.example.stockdiary.data.repository.PriceSyncPreferencesManager
import com.example.stockdiary.data.sync.DividendPrefetchScheduler
import com.example.stockdiary.data.sync.PriceSyncScheduler
import com.example.stockdiary.data.sync.SnapshotScheduler
import com.example.stockdiary.di.AppContainer
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkAll
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * StartupOrchestrator 的失败隔离与冷启动守卫复位。
 *
 * 启动编排的「顺序」由 StartupPlanTest 覆盖、冷启动链纯逻辑由 ColdStartCatchUpChainTest
 * 覆盖；这里直接钉实现体：每个带 try/catch 的步骤把普通异常吞掉且只记日志、
 * 取消原样重抛；onFirstForeground 的一次性守卫在 job 被取消后必须回滚重开。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class StartupOrchestratorTest {

    private val container = mockk<AppContainer>()
    private val context = mockk<Context>()
    private val assetRepository = mockk<AssetRepository>()
    private val prefs = mockk<PriceSyncPreferencesManager>()

    @After
    fun tearDown() {
        unmockkAll()
    }

    @Test
    fun `scheduleDailySnapshot 空库跳过且不抛`() = runBlocking {
        every { container.assetRepository } returns assetRepository
        coEvery { assetRepository.hasAnyAsset() } returns false
        mockkObject(SnapshotScheduler)

        val orchestrator = StartupOrchestrator(container, context, CoroutineScope(SupervisorJob()))
        orchestrator.scheduleDailySnapshot()

        verify(exactly = 0) { SnapshotScheduler.scheduleDailySnapshot(any()) }
    }

    @Test
    fun `scheduleDailySnapshot 调度异常被隔离不穿透`() = runBlocking {
        every { container.assetRepository } returns assetRepository
        coEvery { assetRepository.hasAnyAsset() } returns true
        mockkObject(SnapshotScheduler)
        every { SnapshotScheduler.scheduleDailySnapshot(any()) } throws IllegalStateException("scheduler boom")

        val orchestrator = StartupOrchestrator(container, context, CoroutineScope(SupervisorJob()))
        orchestrator.scheduleDailySnapshot()
    }

    @Test
    fun `scheduleAutoPriceSync 调度异常被隔离不穿透`() = runBlocking {
        every { container.priceSyncPreferencesManager } returns prefs
        every { prefs.isAutoSyncEnabled() } returns true
        mockkObject(PriceSyncScheduler)
        every { PriceSyncScheduler.scheduleSmartSync(any(), any()) } throws IllegalStateException("sync boom")

        val orchestrator = StartupOrchestrator(container, context, CoroutineScope(SupervisorJob()))
        orchestrator.scheduleAutoPriceSync()
    }

    @Test
    fun `scheduleAutoPriceSync 总开关关闭不调度也不抛`() = runBlocking {
        every { container.priceSyncPreferencesManager } returns prefs
        every { prefs.isAutoSyncEnabled() } returns false
        mockkObject(PriceSyncScheduler)

        val orchestrator = StartupOrchestrator(container, context, CoroutineScope(SupervisorJob()))
        orchestrator.scheduleAutoPriceSync()

        verify(exactly = 0) { PriceSyncScheduler.scheduleSmartSync(any(), any()) }
    }

    @Test
    fun `scheduleDividendPrefetch 调度异常被隔离不穿透`() = runBlocking {
        every { container.assetRepository } returns assetRepository
        coEvery { assetRepository.hasAnyAsset() } returns true
        mockkObject(DividendPrefetchScheduler)
        coEvery { DividendPrefetchScheduler.schedule(any()) } throws IllegalStateException("dividend boom")

        val orchestrator = StartupOrchestrator(container, context, CoroutineScope(SupervisorJob()))
        orchestrator.scheduleDividendPrefetch()
    }

    @Test
    fun `所有资产修复与探测步骤普通异常都被隔离`() = runBlocking {
        every { container.assetRepository } returns assetRepository
        coEvery { assetRepository.repairLdDirtySymbols() } throws IllegalStateException("ld")
        coEvery { assetRepository.repairConvertibleBondTypeForms() } throws IllegalStateException("cb-type")
        coEvery { assetRepository.repairFundPrefixTypeForms() } throws IllegalStateException("fund-prefix")
        coEvery { assetRepository.repairSzPrefixedFundForms() } throws IllegalStateException("sz-fund")
        coEvery { assetRepository.repairOtcSymbolForms() } throws IllegalStateException("otc")
        coEvery { assetRepository.repairConvertibleBondSymbolForms() } throws IllegalStateException("cb-symbol")
        coEvery { assetRepository.repairDelistedSymbolForms() } throws IllegalStateException("delisted")
        coEvery { assetRepository.probeAmbiguousSymbols() } throws IllegalStateException("probe")
        coEvery { assetRepository.repairDuplicateSnapshots() } throws IllegalStateException("dup")

        val orchestrator = StartupOrchestrator(container, context, CoroutineScope(SupervisorJob()))
        // 任一步抛出都会让测试失败；全部吞掉并记日志才通过
        orchestrator.repairLdDirtySymbols()
        orchestrator.repairConvertibleBondTypeForms()
        orchestrator.repairFundPrefixTypeForms()
        orchestrator.repairSzPrefixedFundForms()
        orchestrator.repairOtcSymbolForms()
        orchestrator.repairConvertibleBondSymbolForms()
        orchestrator.repairDelistedSymbolForms()
        orchestrator.probeAmbiguousSymbols()
        orchestrator.repairDuplicateSnapshots()
    }

    @Test
    fun `资产修复步骤取消异常原样重抛`() {
        every { container.assetRepository } returns assetRepository
        coEvery { assetRepository.repairLdDirtySymbols() } throws CancellationException("cancel")

        val orchestrator = StartupOrchestrator(container, context, CoroutineScope(SupervisorJob()))
        assertThrows(CancellationException::class.java) {
            runBlocking { orchestrator.repairLdDirtySymbols() }
        }
    }

    @Test
    fun `onFirstForeground 一次性守卫_连续调用只放行一次`() = runTest {
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val orchestrator = StartupOrchestrator(container, context, scope)

        assertTrue(orchestrator.onFirstForeground())
        assertFalse("守卫已置位，第二次进入前台应忽略", orchestrator.onFirstForeground())

        scope.cancel()
    }

    @Test
    fun `onFirstForeground 冷启动被取消后守卫回滚_下一次前台可重试`() = runTest {
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val orchestrator = StartupOrchestrator(container, context, scope)

        assertTrue(orchestrator.onFirstForeground())
        // 不推进调度器直接取消：等价于用户打开就切走（onStop 取消 applicationScope）
        scope.cancel()
        advanceUntilIdle()

        assertTrue(
            "被取消的冷启动必须回滚一次性守卫，否则本进程此后再也不补刷",
            orchestrator.onFirstForeground()
        )
    }
}
