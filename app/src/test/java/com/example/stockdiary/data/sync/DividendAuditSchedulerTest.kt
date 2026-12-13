package com.example.stockdiary.data.sync

import java.time.LocalDateTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 分红对账调度时刻的回归：每天 22:30（Asia/Shanghai），过期就顺延到次日。
 */
class DividendAuditSchedulerTest {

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
        // 12-12 是周六：对账本身没有交易日闸门，错过只可能是系统推迟
        assertTrue(
            DividendAuditScheduler.shouldCatchUpAudit(
                LocalDateTime.of(2026, 12, 12, 23, 5),
                lastSuccessDate = "2026-12-11"
            )
        )
    }

    @Test
    fun `错过的前一日窗口在次日凌晨或白天启动时补跑`() {
        // 12-12 的窗口没跑：次日凌晨/白天都应补 12-12 这一次
        assertTrue(
            DividendAuditScheduler.shouldCatchUpAudit(
                LocalDateTime.of(2026, 12, 13, 3, 0),
                lastSuccessDate = "2026-12-11"
            )
        )
        assertTrue(
            DividendAuditScheduler.shouldCatchUpAudit(
                LocalDateTime.of(2026, 12, 13, 20, 0),
                lastSuccessDate = "2026-12-11"
            )
        )
        // 12-12 已经成功过：次日白天不重复补，等到 12-13 22:30 之后再看
        assertFalse(
            DividendAuditScheduler.shouldCatchUpAudit(
                LocalDateTime.of(2026, 12, 13, 20, 0),
                lastSuccessDate = "2026-12-12"
            )
        )
        assertTrue(
            DividendAuditScheduler.shouldCatchUpAudit(
                LocalDateTime.of(2026, 12, 13, 22, 31),
                lastSuccessDate = "2026-12-12"
            )
        )
    }
}
