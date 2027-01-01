package com.example.stockdiary.data.sync

import android.content.Context
import androidx.work.ListenableWorker
import androidx.work.WorkerParameters
import androidx.work.impl.utils.taskexecutor.SerialExecutor
import androidx.work.impl.utils.taskexecutor.TaskExecutor
import com.example.stockdiary.common.DataMaintenanceGate
import com.example.stockdiary.data.contract.SyncErrorType
import com.example.stockdiary.data.repository.AssetRepository
import com.example.stockdiary.data.repository.PriceSyncPreferencesManager
import com.example.stockdiary.data.repository.SnapshotRepository
import com.example.stockdiary.database.Asset
import com.example.stockdiary.database.AssetType
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkAll
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.IOException

/**
 * PriceSyncWorker / SnapshotWorker 的 doWork 分支回归。
 *
 * 覆盖维护闸让行、总开关关闭跳过、空库（含纯负债/负余额）守卫、维护期取消按成功收尾、
 * 非维护期取消重抛、以及异常路径的 Retry/Failure 判定。全部离线 JVM 执行。
 */
class WorkerDoWorkBranchTest {

    private val context = mockk<Context>()
    private val params = mockk<WorkerParameters>()
    private val prefs = mockk<PriceSyncPreferencesManager>()

    @org.junit.Before
    fun setUp() {
        // CoroutineWorker 构造器会取 taskExecutor.getSerialTaskExecutor() 挂 listener；
        // SnapshotWorker 重试判定读 runAttemptCount。
        val serialExecutor = mockk<SerialExecutor>()
        val taskExecutor = mockk<TaskExecutor>()
        every { taskExecutor.serialTaskExecutor } returns serialExecutor
        every { params.taskExecutor } returns taskExecutor
        every { params.runAttemptCount } returns 0
    }

    @After
    fun tearDown() {
        DataMaintenanceGate.resetForTesting()
        unmockkAll()
    }

    private fun priceWorker() = PriceSyncWorker(context, params)
    private fun snapshotWorker() = SnapshotWorker(context, params)

    private fun cryptoAsset() = Asset(
        name = "比特币",
        type = AssetType.CRYPTO,
        symbol = "BTCUSDT",
        account = "币安",
        balance = 0.5
    )

    private fun stubPriceSyncPrefs(
        autoSyncEnabled: Boolean = true,
        cryptoAutoSync: Boolean = true
    ) {
        every { PriceSyncPreferencesManager.getInstance(context) } returns prefs
        every { prefs.isAutoSyncEnabled() } returns autoSyncEnabled
        every { prefs.isStockIntradaySyncEnabled() } returns false
        every { prefs.isCryptoAutoSyncEnabled() } returns cryptoAutoSync
        every { prefs.getCloseRefreshAttemptDate() } returns null
        every { prefs.getCloseRefreshAttemptCount() } returns 0
        every { prefs.getLastCloseRefreshTimeMillis() } returns 0L
        every { prefs.getConsecutiveFailureCount() } returns 0
        every { prefs.recordSyncFailure(any(), any(), any()) } just Runs
    }

    private fun resultName(result: ListenableWorker.Result): String = result.javaClass.simpleName

    // ---------------- 维护闸让行 ----------------

    @Test
    fun `PriceSyncWorker 维护期直接 Success 且不触碰偏好与仓库`() = runBlocking {
        DataMaintenanceGate.begin()
        mockkObject(PriceSyncPreferencesManager)
        every { PriceSyncPreferencesManager.getInstance(any()) } throws AssertionError("维护期不应访问偏好")

        val result = priceWorker().doWork()

        assertEquals("Success", resultName(result))
        verify(exactly = 0) { PriceSyncPreferencesManager.getInstance(any()) }
    }

    @Test
    fun `SnapshotWorker 维护期直接 Success 且不触碰仓库`() = runBlocking {
        DataMaintenanceGate.begin()
        mockkObject(AssetRepository)
        every { AssetRepository.getInstance(any()) } throws AssertionError("维护期不应访问仓库")

        val result = snapshotWorker().doWork()

        assertEquals("Success", resultName(result))
        verify(exactly = 0) { AssetRepository.getInstance(any()) }
    }

    // ---------------- 总开关 / 空库守卫 ----------------

    @Test
    fun `PriceSyncWorker 自动同步总开关关闭直接 Success`() = runBlocking {
        mockkObject(PriceSyncPreferencesManager)
        stubPriceSyncPrefs(autoSyncEnabled = false)

        val result = priceWorker().doWork()

        assertEquals("Success", resultName(result))
        verify(exactly = 0) { prefs.getLastCloseRefreshTimeMillis() }
    }

    @Test
    fun `PriceSyncWorker 空资产列表跳过同步并重排后 Success`() = runBlocking {
        mockkObject(PriceSyncPreferencesManager, AssetRepository, PriceSyncScheduler)
        stubPriceSyncPrefs()
        val repo = mockk<AssetRepository>()
        every { AssetRepository.getInstance(context) } returns repo
        every { repo.getAllAssets() } returns flowOf(emptyList())
        every { PriceSyncScheduler.scheduleSmartSync(any(), any()) } just Runs

        val result = priceWorker().doWork()

        assertEquals("Success", resultName(result))
        verify(exactly = 1) { PriceSyncScheduler.scheduleSmartSync(context, false) }
    }

    @Test
    fun `SnapshotWorker 空库或纯负债不建 0 值快照直接 Success`() = runBlocking {
        mockkObject(AssetRepository, SnapshotRepository, PriceSyncPreferencesManager)
        val repo = mockk<AssetRepository>()
        val snapshotRepo = mockk<SnapshotRepository>()
        every { AssetRepository.getInstance(context) } returns repo
        every { SnapshotRepository.getInstance(context) } returns snapshotRepo
        every { PriceSyncPreferencesManager.getInstance(context) } returns prefs
        val liabilityOnly = listOf(
            Asset(
                name = "信用卡欠款",
                type = AssetType.CREDIT_CARD,
                account = "默认",
                balance = 1000.0
            ),
            Asset(
                name = "借币",
                type = AssetType.CRYPTO,
                symbol = "BTCUSDT#loan",
                account = "币安",
                balance = -0.1
            )
        )
        every { repo.getAllAssets() } returns flowOf(liabilityOnly)

        val result = snapshotWorker().doWork()

        assertEquals("Success", resultName(result))
        coVerify(exactly = 0) { snapshotRepo.createSnapshot(any()) }
        verify(exactly = 0) { prefs.getConsecutiveFailureCount() }
    }

    // ---------------- 取消语义 ----------------

    @Test
    fun `PriceSyncWorker 维护期取消按 Success 收尾不重抛`() = runBlocking {
        mockkObject(PriceSyncPreferencesManager, AssetRepository)
        stubPriceSyncPrefs()
        val repo = mockk<AssetRepository>()
        every { AssetRepository.getInstance(context) } returns repo
        every { repo.getAllAssets() } returns flow { throw CancellationException("维护期中止") }
        DataMaintenanceGate.begin()

        val result = priceWorker().doWork()

        assertEquals("Success", resultName(result))
    }

    @Test
    fun `PriceSyncWorker 非维护期取消必须原样重抛`() {
        mockkObject(PriceSyncPreferencesManager, AssetRepository)
        stubPriceSyncPrefs()
        val repo = mockk<AssetRepository>()
        every { AssetRepository.getInstance(context) } returns repo
        every { repo.getAllAssets() } returns flow { throw CancellationException("用户取消") }

        assertThrows(CancellationException::class.java) {
            runBlocking { priceWorker().doWork() }
        }
    }

    @Test
    fun `SnapshotWorker 维护期取消按 Success 收尾不重抛`() = runBlocking {
        mockkObject(AssetRepository, SnapshotRepository, PriceSyncPreferencesManager)
        val repo = mockk<AssetRepository>()
        every { AssetRepository.getInstance(context) } returns repo
        every { SnapshotRepository.getInstance(context) } returns mockk<SnapshotRepository>()
        every { PriceSyncPreferencesManager.getInstance(context) } returns prefs
        every { repo.getAllAssets() } returns flow { throw CancellationException("维护期中止") }
        DataMaintenanceGate.begin()

        val result = snapshotWorker().doWork()

        assertEquals("Success", resultName(result))
    }

    @Test
    fun `SnapshotWorker 非维护期取消必须原样重抛`() {
        mockkObject(AssetRepository, SnapshotRepository, PriceSyncPreferencesManager)
        val repo = mockk<AssetRepository>()
        every { AssetRepository.getInstance(context) } returns repo
        every { SnapshotRepository.getInstance(context) } returns mockk<SnapshotRepository>()
        every { PriceSyncPreferencesManager.getInstance(context) } returns prefs
        every { repo.getAllAssets() } returns flow { throw CancellationException("用户取消") }

        assertThrows(CancellationException::class.java) {
            runBlocking { snapshotWorker().doWork() }
        }
    }

    // ---------------- 异常路径 Retry / Failure ----------------

    @Test
    fun `PriceSyncWorker 可重试异常返回 Retry 并持久化递增失败计数`() = runBlocking {
        mockkObject(PriceSyncPreferencesManager, AssetRepository, PriceSyncCoordinator)
        stubPriceSyncPrefs()
        val repo = mockk<AssetRepository>()
        every { AssetRepository.getInstance(context) } returns repo
        every { repo.getAllAssets() } returns flowOf(listOf(cryptoAsset()))
        coEvery { PriceSyncCoordinator.sync(any(), any(), any()) } throws IOException("boom")

        val result = priceWorker().doWork()

        assertEquals("Retry", resultName(result))
        verify(exactly = 1) { prefs.recordSyncFailure(SyncErrorType.UNKNOWN.name, any(), 1) }
    }

    @Test
    fun `PriceSyncWorker DATA 异常返回 Failure 计数归零并续期`() = runBlocking {
        mockkObject(PriceSyncPreferencesManager, AssetRepository, PriceSyncCoordinator, PriceSyncScheduler)
        stubPriceSyncPrefs()
        val repo = mockk<AssetRepository>()
        every { AssetRepository.getInstance(context) } returns repo
        every { repo.getAllAssets() } returns flowOf(listOf(cryptoAsset()))
        coEvery { PriceSyncCoordinator.sync(any(), any(), any()) } throws IllegalArgumentException("bad data")
        every { PriceSyncScheduler.scheduleSmartSync(any(), any()) } just Runs

        val result = priceWorker().doWork()

        assertEquals("Failure", resultName(result))
        verify(exactly = 1) { prefs.recordSyncFailure(SyncErrorType.DATA.name, any(), 0) }
        verify(exactly = 1) { PriceSyncScheduler.scheduleSmartSync(context, false) }
    }

    @Test
    fun `PriceSyncWorker 连续失败达到上限通知并归零计数`() = runBlocking {
        mockkObject(PriceSyncPreferencesManager, AssetRepository, PriceSyncCoordinator)
        stubPriceSyncPrefs()
        every { prefs.getConsecutiveFailureCount() } returns 2
        val repo = mockk<AssetRepository>()
        every { AssetRepository.getInstance(context) } returns repo
        every { repo.getAllAssets() } returns flowOf(listOf(cryptoAsset()))
        coEvery { PriceSyncCoordinator.sync(any(), any(), any()) } throws IOException("timeout")

        val result = priceWorker().doWork()

        assertEquals("Retry", resultName(result))
        verify(exactly = 1) { prefs.recordSyncFailure(SyncErrorType.NETWORK.name, any(), 0) }
    }
}
