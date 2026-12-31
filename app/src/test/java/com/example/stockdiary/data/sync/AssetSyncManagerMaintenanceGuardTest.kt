package com.example.stockdiary.data.sync

import android.content.Context
import com.example.stockdiary.common.DataMaintenanceGate
import com.example.stockdiary.data.repository.AssetRepository
import com.example.stockdiary.database.Asset
import com.example.stockdiary.database.AssetType
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * F-01：数据维护期（清空数据 / 恢复备份）同步入口直接让行。
 *
 * 入口检查必须在取价与落价之前生效：维护期抛 [CancellationException]，
 * 各调用方按「取消不弹错」的既定路径收尾，不写错误标记也不弹失败提示。
 */
class AssetSyncManagerMaintenanceGuardTest {

    private val ctx = mockk<Context>(relaxed = true)
    private val repository = mockk<AssetRepository>(relaxed = true)
    private val asset = Asset(
        id = 1L,
        name = "贵州茅台",
        type = AssetType.STOCK,
        symbol = "sh600519",
        account = "测试账户"
    )

    @Before
    fun setUp() {
        DataMaintenanceGate.resetForTesting()
        AssetSyncManager.resetForTesting()
    }

    @After
    fun tearDown() {
        DataMaintenanceGate.resetForTesting()
        AssetSyncManager.resetForTesting()
    }

    @Test
    fun `维护期手动同步入口直接取消让行`() = runBlocking {
        DataMaintenanceGate.begin()
        var thrown: Throwable? = null
        try {
            AssetSyncManager.syncAllAssets(
                context = ctx,
                repository = repository,
                assets = listOf(asset),
                onProgress = {}
            )
        } catch (e: CancellationException) {
            thrown = e
        } finally {
            DataMaintenanceGate.end()
        }
        assertTrue("维护期应抛 CancellationException 让行，实际：$thrown", thrown is CancellationException)
        // 没有登记在途手动同步（入口未进入登记即返回）
        assertTrue(AssetSyncManager.activeManualSyncJobForTesting() == null)
    }

    @Test
    fun `维护期后台同步入口同样让行`() = runBlocking {
        DataMaintenanceGate.begin()
        var thrown: Throwable? = null
        try {
            AssetSyncManager.syncAllAssets(
                context = ctx,
                repository = repository,
                assets = listOf(asset),
                onProgress = {},
                startTime = System.currentTimeMillis(),
                timeLimitMs = 60_000L,
                syncTrigger = "后台周期同步"
            )
        } catch (e: CancellationException) {
            thrown = e
        } finally {
            DataMaintenanceGate.end()
        }
        assertTrue(thrown is CancellationException)
    }

    @Test
    fun `无在途手动同步时等待立即返回`() = runBlocking {
        AssetSyncManager.awaitManualSyncIdle(timeoutMs = 100L)
    }
}
