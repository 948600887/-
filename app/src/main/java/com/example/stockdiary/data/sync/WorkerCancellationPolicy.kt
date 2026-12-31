package com.example.stockdiary.data.sync

import com.example.stockdiary.common.DataMaintenanceGate

/**
 * Worker 被取消（`CancellationException`）时，该按成功收尾还是照旧重抛。
 *
 * ## 为什么（存疑 1，2026-12-31）
 *
 * 两个后台 Worker（[PriceSyncWorker] / [SnapshotWorker]）捕获 `CancellationException` 后此前
 * 一律 `throw e`。项目铁律是「取消不吞」，但**维护期**（恢复备份 / 清空所有数据，
 * 见 [DataMaintenanceGate]）里的取消不是失败：它是上游主动中止本轮写入。
 * 重抛的代价是 WorkManager 把这轮记成异常终态并按指数退避再排一次——
 * 用户刚恢复完备份，Worker 又醒过来跑一轮（同步 + 落点 / 兜底 + 补保底点），白白压源。
 *
 * 所以规则只有一条：**闸开着（维护期）→ 记日志 + `Result.success()`；闸没开 → 照旧重抛。**
 * 抽成函数而不是在两处各写一遍 `if (DataMaintenanceGate.isActive())`，是为了让
 * `WorkerCancellationPolicyTest` 能直接钉住这条规则（Worker 本体要 Context / WorkManager，
 * JVM 单测跑不起来）。
 *
 * @param maintenanceActive 只由测试注入；生产调用方不传，直接读 [DataMaintenanceGate.isActive]
 */
internal fun shouldSwallowCancellationDuringMaintenance(
    maintenanceActive: Boolean = DataMaintenanceGate.isActive()
): Boolean = maintenanceActive
