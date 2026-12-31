package com.example.stockdiary.data.sync

import com.example.stockdiary.common.DataMaintenanceGate
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Worker 被取消时的收尾口径（存疑 1，2026-12-31）。
 *
 * [PriceSyncWorker] / [SnapshotWorker] 捕获 `CancellationException` 后此前一律重抛。
 * 维护期（恢复备份 / 清空数据）里的取消是上游主动中止，重抛会让 WorkManager 把这轮记成
 * 异常终态并按指数退避再排一次。这里钉住两条：
 * - 闸开着（维护期）→ 按成功收尾、不重抛；
 * - 闸没开 → 照旧重抛（取消不吞，手动取消必须能真的停下）。
 */
class WorkerCancellationPolicyTest {

    @Before
    fun setUp() {
        DataMaintenanceGate.resetForTesting()
    }

    @After
    fun tearDown() {
        DataMaintenanceGate.resetForTesting()
    }

    @Test
    fun `维护期取消_按成功收尾不重抛`() {
        DataMaintenanceGate.begin()
        try {
            assertTrue(
                "维护期里被取消按成功收尾（不重抛，避免 WorkManager 记为异常并退避重试）",
                shouldSwallowCancellationDuringMaintenance()
            )
        } finally {
            DataMaintenanceGate.end()
        }
    }

    @Test
    fun `非维护期取消_照旧重抛`() {
        assertFalse(
            "闸没开时必须照旧重抛（项目铁律：取消不吞）",
            shouldSwallowCancellationDuringMaintenance()
        )
    }
}
