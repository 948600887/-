package com.example.stockdiary.data.sync

import java.time.LocalDateTime
import org.junit.Assert.assertEquals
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
}
