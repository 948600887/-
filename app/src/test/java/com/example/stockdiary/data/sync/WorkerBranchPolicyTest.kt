package com.example.stockdiary.data.sync

import com.example.stockdiary.data.contract.SyncErrorType
import com.example.stockdiary.database.Asset
import com.example.stockdiary.database.AssetType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Worker 纯分支判定：维护闸让行、空库守卫、夜间重试上限、失败退避/终态。 */
class WorkerBranchPolicyTest {

    private fun asset(
        type: AssetType,
        balance: Double = 1.0,
        symbol: String? = null
    ) = Asset(
        name = "测试",
        type = type,
        symbol = symbol,
        account = "默认",
        balance = balance
    )

    @Test
    fun `维护闸_显式传值决定是否让行`() {
        assertTrue(shouldSkipWorkerDuringMaintenance(maintenanceActive = true))
        assertFalse(shouldSkipWorkerDuringMaintenance(maintenanceActive = false))
    }

    @Test
    fun `空库守卫_空列表与纯负债或负余额都不算持仓`() {
        assertFalse(hasNonDebtHolding(emptyList()))
        assertFalse(hasNonDebtHolding(listOf(asset(AssetType.CREDIT_CARD, 1000.0))))
        assertFalse(hasNonDebtHolding(listOf(asset(AssetType.CRYPTO, -0.5, "BTCUSDT#loan"))))
        assertFalse(
            hasNonDebtHolding(
                listOf(
                    asset(AssetType.CREDIT_CARD, 1000.0),
                    asset(AssetType.CRYPTO, -0.5, "BTCUSDT#loan")
                )
            )
        )
    }

    @Test
    fun `空库守卫_任意非债务持仓即放行`() {
        assertTrue(hasNonDebtHolding(listOf(asset(AssetType.STOCK, 1.0, "sh600519"))))
        assertTrue(
            hasNonDebtHolding(
                listOf(
                    asset(AssetType.CREDIT_CARD, 1000.0),
                    asset(AssetType.FUND, 10.0, "fund_000001")
                )
            )
        )
        assertTrue(hasNonDebtHolding(listOf(asset(AssetType.BANK_DEPOSIT, 100.0))))
    }

    @Test
    fun `夜间快照重试_未到上限重试_到上限放弃`() {
        assertEquals(2, MAX_NIGHT_SNAPSHOT_RETRIES)
        assertEquals(NightSnapshotRetryDecision.RETRY, decideNightSnapshotRetry(0))
        assertEquals(NightSnapshotRetryDecision.RETRY, decideNightSnapshotRetry(1))
        assertEquals(NightSnapshotRetryDecision.GIVE_UP, decideNightSnapshotRetry(2))
        assertEquals(NightSnapshotRetryDecision.GIVE_UP, decideNightSnapshotRetry(5))
    }

    @Test
    fun `夜间快照重试_支持自定义上限边界`() {
        assertEquals(NightSnapshotRetryDecision.RETRY, decideNightSnapshotRetry(2, maxRetries = 3))
        assertEquals(NightSnapshotRetryDecision.GIVE_UP, decideNightSnapshotRetry(3, maxRetries = 3))
        assertEquals(NightSnapshotRetryDecision.GIVE_UP, decideNightSnapshotRetry(0, maxRetries = 0))
    }

    @Test
    fun `失败计划_null 错误类型归 UNKNOWN 且可重试`() {
        val plan = planSyncFailure(errorType = null, previousConsecutiveFailures = 0)
        assertEquals(SyncErrorType.UNKNOWN, plan.effectiveErrorType)
        assertEquals(1, plan.newCount)
        assertEquals(1, plan.persistedCount)
        assertTrue(plan.retryable)
        assertFalse(plan.notify)
        assertEquals(SyncFailureOutcome.RETRY, plan.outcome)
    }

    @Test
    fun `失败计划_可重试错误未到上限持久化递增且不通知`() {
        val plan = planSyncFailure(SyncErrorType.NETWORK, previousConsecutiveFailures = 1)
        assertEquals(2, plan.newCount)
        assertEquals(2, plan.persistedCount)
        assertTrue(plan.retryable)
        assertFalse(plan.notify)
        assertEquals(SyncFailureOutcome.RETRY, plan.outcome)
    }

    @Test
    fun `失败计划_可重试错误达到上限计数归零并通知`() {
        val plan = planSyncFailure(SyncErrorType.SERVER, previousConsecutiveFailures = 2)
        assertEquals(3, plan.newCount)
        assertEquals(0, plan.persistedCount)
        assertTrue(plan.retryable)
        assertTrue(plan.notify)
        assertEquals(SyncFailureOutcome.RETRY, plan.outcome)
    }

    @Test
    fun `失败计划_DATA 错误首次终态失败且不通知`() {
        val plan = planSyncFailure(SyncErrorType.DATA, previousConsecutiveFailures = 0)
        assertEquals(1, plan.newCount)
        assertEquals(0, plan.persistedCount)
        assertFalse(plan.retryable)
        assertFalse(plan.notify)
        assertEquals(SyncFailureOutcome.FAILURE, plan.outcome)
    }

    @Test
    fun `失败计划_DATA 错误第二次才通知且计数仍归零`() {
        val plan = planSyncFailure(SyncErrorType.DATA, previousConsecutiveFailures = 1)
        assertEquals(2, plan.newCount)
        assertEquals(0, plan.persistedCount)
        assertFalse(plan.retryable)
        assertTrue(plan.notify)
        assertEquals(SyncFailureOutcome.FAILURE, plan.outcome)
    }
}
