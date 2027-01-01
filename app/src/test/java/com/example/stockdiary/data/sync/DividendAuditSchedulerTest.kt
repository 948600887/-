package com.example.stockdiary.data.sync

import java.time.LocalDateTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 分红对账调度时刻的回归：每周一次，22:30（Asia/Shanghai），首次过期就顺延到次日。
 * 2027-01-02 耗电审查：周期从每日降到每 7 天，启动追赶也同步改为按周到期判断。
 */
class DividendAuditSchedulerTest {

    @Test
    fun `周期常量_补齐4小时对账7天`() {
        assertEquals(4, DividendPrefetchScheduler.PREFETCH_INTERVAL_HOURS)
        assertEquals(6, 24 / DividendPrefetchScheduler.PREFETCH_INTERVAL_HOURS)
        assertEquals(7, DividendAuditScheduler.AUDIT_INTERVAL_DAYS)
    }

    @Test
    fun `白天启动时排到当天22点半`() {
        val delay = DividendAuditScheduler.initialDelayMillis(
            LocalDateTime.of(2026, 12, 8, 10, 0)
        )
        assertEquals(12L * 60 * 60 * 1000 + 30L * 60 * 1000, delay)
    }

    @Test
    fun `22点半之后启动顺延到次日`() {
        val delay = DividendAuditScheduler.initialDelayMillis(
            LocalDateTime.of(2026, 12, 8, 23, 0)
        )
        assertEquals(23L * 60 * 60 * 1000 + 30L * 60 * 1000, delay)
    }

    @Test
    fun `恰好22点半时排到次日同一时刻`() {
        val delay = DividendAuditScheduler.initialDelayMillis(
            LocalDateTime.of(2026, 12, 8, 22, 30)
        )
        assertEquals(24L * 60 * 60 * 1000, delay)
    }

    // ---------- 启动追赶：过了当天 22:30 且今天没成功才补 ----------

    @Test
    fun `22点半前不补跑`() {
        assertFalse(
            DividendAuditScheduler.shouldCatchUpAudit(
                LocalDateTime.of(2026, 12, 12, 22, 29),
                lastSuccessDate = "2026-12-11"
            )
        )
    }

    @Test
    fun `今天已成功过就不重复补跑`() {
        assertFalse(
            DividendAuditScheduler.shouldCatchUpAudit(
                LocalDateTime.of(2026, 12, 12, 23, 0),
                lastSuccessDate = "2026-12-12"
            )
        )
    }

    @Test
    fun `周六22点半后被系统推迟_启动时允许补跑`() {
        // 上次成功 12-05，下一个到期窗口是 12-12 22:30；12-12 是周六，对账本身没有
        // 交易日闸门，错过只可能是系统推迟。
        assertTrue(
            DividendAuditScheduler.shouldCatchUpAudit(
                LocalDateTime.of(2026, 12, 12, 23, 5),
                lastSuccessDate = "2026-12-05"
            )
        )
    }

    @Test
    fun `错过的周窗口在之后任意时间启动时补跑`() {
        // 12-11 22:30 的周窗口没跑：次日凌晨/白天都应补这一次
        assertTrue(
            DividendAuditScheduler.shouldCatchUpAudit(
                LocalDateTime.of(2026, 12, 12, 3, 0),
                lastSuccessDate = "2026-12-04"
            )
        )
        assertTrue(
            DividendAuditScheduler.shouldCatchUpAudit(
                LocalDateTime.of(2026, 12, 12, 20, 0),
                lastSuccessDate = "2026-12-04"
            )
        )
        // 12-11 已经成功过：12-12 白天不重复补，等到 12-18 22:30 之后再看
        assertFalse(
            DividendAuditScheduler.shouldCatchUpAudit(
                LocalDateTime.of(2026, 12, 12, 20, 0),
                lastSuccessDate = "2026-12-11"
            )
        )
        assertTrue(
            DividendAuditScheduler.shouldCatchUpAudit(
                LocalDateTime.of(2026, 12, 18, 22, 31),
                lastSuccessDate = "2026-12-11"
            )
        )
    }

    @Test
    fun `每周一次_成功后6天内不补跑_第7天22点半才到期`() {
        assertFalse(
            "每日 23:00 启动不得把每周对账补成每天一次",
            DividendAuditScheduler.shouldCatchUpAudit(
                LocalDateTime.of(2026, 12, 14, 23, 0),
                lastSuccessDate = "2026-12-08"
            )
        )
        assertFalse(
            DividendAuditScheduler.shouldCatchUpAudit(
                LocalDateTime.of(2026, 12, 15, 22, 29),
                lastSuccessDate = "2026-12-08"
            )
        )
        assertTrue(
            DividendAuditScheduler.shouldCatchUpAudit(
                LocalDateTime.of(2026, 12, 15, 22, 30),
                lastSuccessDate = "2026-12-08"
            )
        )
    }
}
