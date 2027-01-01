package com.example.stockdiary.data.sync

import com.example.stockdiary.common.DataMaintenanceGate
import com.example.stockdiary.data.contract.SyncErrorType
import com.example.stockdiary.data.contract.SyncStrategy
import com.example.stockdiary.database.Asset

/**
 * 后台 Worker 的分支判定（纯逻辑，零 Android / WorkManager 依赖）。
 *
 * 两个 Worker 的 `doWork` 需要 Context / WorkerParameters，但「维护期让行 / 空库守卫 /
 * 夜间重试上限 / 失败退避与终态」都是纯布尔/枚举判定，抽到这里让 JVM 单测可以直接钉死。
 */

/** 维护期（恢复备份 / 清空数据）内 Worker 首行直接按成功收尾、不碰偏好与数据库。 */
internal fun shouldSkipWorkerDuringMaintenance(
    maintenanceActive: Boolean = DataMaintenanceGate.isActive()
): Boolean = maintenanceActive

/** 是否存在任何非债务持仓（空库 / 纯负债 / 负余额借币都算「无持仓」）。 */
internal fun hasNonDebtHolding(assets: List<Asset>): Boolean = assets.any { !it.isDebt }

internal enum class NightSnapshotRetryDecision {
    RETRY,
    GIVE_UP
}

/** 夜间快照补刷最多重试 2 次（WorkManager 退避），之后放行到下一天。 */
internal const val MAX_NIGHT_SNAPSHOT_RETRIES = 2

/** 夜间补刷失败/不完整时：未到上限重试，达到上限放弃并补保底点。 */
internal fun decideNightSnapshotRetry(
    runAttemptCount: Int,
    maxRetries: Int = MAX_NIGHT_SNAPSHOT_RETRIES
): NightSnapshotRetryDecision =
    if (runAttemptCount < maxRetries) NightSnapshotRetryDecision.RETRY
    else NightSnapshotRetryDecision.GIVE_UP

/** 连续失败上限：达到后计数落盘归 0 并通知用户，防止无限指数退避。 */
internal const val MAX_CONSECUTIVE_FAILURES = 3

/** 推「同步失败」通知的最低连续失败次数：1 次不发（一次是意外，两次才说明源取不到）。 */
internal const val MIN_FAILURES_TO_NOTIFY = 2

internal enum class SyncFailureOutcome {
    RETRY,
    FAILURE
}

internal data class SyncFailurePlan(
    val effectiveErrorType: SyncErrorType,
    val newCount: Int,
    val persistedCount: Int,
    val retryable: Boolean,
    val notify: Boolean,
    val outcome: SyncFailureOutcome
)

/**
 * 价格同步失败收尾计划：与 [PriceSyncWorker.handleFailure] 原判定逐条等价。
 *
 * - 非重试类错误（DATA）：落盘计数归 0、Result.failure、攒到第 2 次才通知；
 * - 可重试错误：未到上限时落盘递增 + Result.retry；到上限时落盘归 0 + 通知 + Retry。
 */
internal fun planSyncFailure(
    errorType: SyncErrorType?,
    previousConsecutiveFailures: Int,
    maxConsecutiveFailures: Int = MAX_CONSECUTIVE_FAILURES,
    minFailuresToNotify: Int = MIN_FAILURES_TO_NOTIFY
): SyncFailurePlan {
    val effective = errorType ?: SyncErrorType.UNKNOWN
    val newCount = previousConsecutiveFailures + 1
    val retryable = SyncStrategy.isRetryable(effective)
    val persistedCount = when {
        !retryable -> 0
        newCount >= maxConsecutiveFailures -> 0
        else -> newCount
    }
    val notify = if (!retryable) {
        newCount >= minFailuresToNotify
    } else {
        newCount >= maxConsecutiveFailures
    }
    return SyncFailurePlan(
        effectiveErrorType = effective,
        newCount = newCount,
        persistedCount = persistedCount,
        retryable = retryable,
        notify = notify,
        outcome = if (retryable) SyncFailureOutcome.RETRY else SyncFailureOutcome.FAILURE
    )
}
