package com.example.stockdiary.data.sync

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 「下次计划」展示的溢出回归：WorkManager 未排期用 Long.MAX_VALUE 作哨兵。 */
class WorkDiagnosticsTest {

    @Test
    fun 未排期哨兵LongMax展示为未知未排期而不是溢出年份() {
        val text = WorkDiagnostics.formatNextSchedule(Long.MAX_VALUE, now = 1_700_000_000_000L)
        assertTrue("必须明确展示未知/未排期: $text", text.contains("未知（未排期）"))
        assertFalse("不能出现溢出年份: $text", text.contains("292278994"))
    }

    @Test
    fun 零与负数时间戳按未排期处理() {
        assertEqualsUnavailable(WorkDiagnostics.formatNextSchedule(0L, now = 1_700_000_000_000L))
        assertEqualsUnavailable(WorkDiagnostics.formatNextSchedule(-1L, now = 1_700_000_000_000L))
        assertEqualsUnavailable(WorkDiagnostics.formatNextSchedule(Long.MIN_VALUE, now = 1_700_000_000_000L))
    }

    @Test
    fun 超出合理上限的时间戳按未排期处理() {
        val text = WorkDiagnostics.formatNextSchedule(253_402_300_799_001L, now = 1_700_000_000_000L)
        assertEqualsUnavailable(text)
    }

    @Test
    fun 正常排期时间展示日期与距现在分钟数() {
        val now = 1_700_000_000_000L
        val next = now + 30 * 60_000L
        val text = WorkDiagnostics.formatNextSchedule(next, now = now)
        assertTrue("应包含距现在分钟数: $text", text.contains("距现在 30 分钟"))
        assertFalse("正常排期不应标未排期: $text", text.contains("未排期"))
    }

    @Test
    fun 已过期排期给出等待调度提示而不是负数分钟() {
        val now = 1_700_000_000_000L
        val next = now - 5 * 60_000L
        val text = WorkDiagnostics.formatNextSchedule(next, now = now)
        assertTrue("已过期应说明等待调度: $text", text.contains("已过 5 分钟，等待调度"))
        assertFalse("不应出现负分钟: $text", text.contains("-5"))
    }

    private fun assertEqualsUnavailable(text: String) {
        assertTrue("应展示未知/未排期: $text", text.contains("未知（未排期）"))
    }
}
