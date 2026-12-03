package com.example.stockdiary.data.contract

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

/**
 * A 股交易日历单测：周末、调休上班日、长假日历边界、表外年份兜底。
 *
 * 日期全部取自上交所 2024–2026 休市公告，纯函数不碰时钟。
 */
class TradingCalendarTest {

    private fun day(text: String): LocalDate = LocalDate.parse(text)

    @Test
    fun `普通工作日是交易日`() {
        assertTrue(TradingCalendar.isTradingDay(day("2026-12-03")))
    }

    @Test
    fun `周末不是交易日_调休上班的周末也不算`() {
        assertFalse(TradingCalendar.isTradingDay(day("2026-12-05"))) // 周六
        assertFalse(TradingCalendar.isTradingDay(day("2026-12-06"))) // 周日
        // 2025-01-26 周日、2025-02-08 周六是调休上班日，但 A 股仍休市
        assertFalse(TradingCalendar.isTradingDay(day("2025-01-26")))
        assertFalse(TradingCalendar.isTradingDay(day("2025-02-08")))
    }

    @Test
    fun `春节长假内的工作日休市_节后首日恢复`() {
        assertFalse(TradingCalendar.isTradingDay(day("2026-02-16")))
        assertFalse(TradingCalendar.isTradingDay(day("2026-02-23"))) // 假期最后一天（周一）
        assertTrue(TradingCalendar.isTradingDay(day("2026-02-24")))
        assertTrue(TradingCalendar.isTradingDay(day("2026-02-13"))) // 节前周五
    }

    @Test
    fun `国庆长假休市_节后首日恢复（跨年表都能命中）`() {
        assertFalse(TradingCalendar.isTradingDay(day("2026-10-01")))
        assertFalse(TradingCalendar.isTradingDay(day("2026-10-07")))
        assertTrue(TradingCalendar.isTradingDay(day("2026-10-08")))

        assertFalse(TradingCalendar.isTradingDay(day("2025-10-08")))
        assertTrue(TradingCalendar.isTradingDay(day("2025-10-09")))
    }

    @Test
    fun `表外年份只按周末判断`() {
        assertTrue(TradingCalendar.isTradingDay(day("2030-01-02"))) // 周三
        assertFalse(TradingCalendar.isTradingDay(day("2030-01-05"))) // 周六
    }

    @Test
    fun `内置表覆盖年份可查询_2027起应触发启动WARN`() {
        assertTrue(TradingCalendar.coversYear(2024))
        assertTrue(TradingCalendar.coversYear(2025))
        assertTrue(TradingCalendar.coversYear(2026))
        assertFalse(TradingCalendar.coversYear(2027))
        assertTrue(TradingCalendar.latestCoveredYear == 2026)
    }

    @Test
    fun `额外休市日只做补充_不能把内置休市日改回交易日`() {
        assertTrue(TradingCalendar.isTradingDay(day("2026-12-04")))
        assertFalse(
            TradingCalendar.isTradingDay(
                day("2026-12-04"),
                extraClosedDates = setOf(day("2026-12-04"))
            )
        )
        assertFalse(TradingCalendar.isTradingDay(day("2026-10-01")))
    }
}
