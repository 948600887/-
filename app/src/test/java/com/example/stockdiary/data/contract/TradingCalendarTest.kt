package com.example.stockdiary.data.contract

import com.example.stockdiary.common.TradingCalendar
import java.time.LocalDate
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A 股交易日历单测：周末、调休上班日、长假日历边界、表外年份兜底。
 *
 * 日期全部取自官方休市公告（2024–2026 上交所公告，2027 为国务院办公厅
 * 国办发明电〔2026〕10 号，2026-11-05 发布），纯函数不碰时钟。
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
    fun `内置表覆盖年份可查询_2028起应触发启动WARN`() {
        assertTrue(TradingCalendar.coversYear(2024))
        assertTrue(TradingCalendar.coversYear(2025))
        assertTrue(TradingCalendar.coversYear(2026))
        assertTrue(TradingCalendar.coversYear(2027))
        assertFalse(TradingCalendar.coversYear(2028))
        assertTrue(TradingCalendar.latestCoveredYear == 2027)
    }

    @Test
    fun `2027元旦是周五但休市_春节区间内的工作日也休市`() {
        // 2027-01-01 是周五：不补表就会被当成普通交易日（P0 成因）
        assertFalse(TradingCalendar.isTradingDay(day("2027-01-01")))
        assertFalse(TradingCalendar.isTradingDay(day("2027-01-02")))
        // 2027 春节：除夕 02-05（周五）、初一 02-06（周六）；官方假期 02-05~02-13
        assertFalse(TradingCalendar.isTradingDay(day("2027-02-08"))) // 周一
        assertFalse(TradingCalendar.isTradingDay(day("2027-02-12"))) // 周五
        assertFalse(TradingCalendar.isTradingDay(day("2027-02-13"))) // 周六（官方假期最后一天）
        assertTrue(TradingCalendar.isTradingDay(day("2027-02-15"))) // 节后周一恢复
    }

    @Test
    fun `2027端午与中秋各只放1天_相邻工作日必须是交易日`() {
        // QA 抓 gov.cn 原文纠正：国办发明电〔2026〕10 号里端午、中秋各只放 1 天。
        // 按「往年均 3 天」的惯例写会多闭 4 个**真实交易日**，代价是
        // stockPriceTtl 走 MAX 不刷新 + 快照闸门跳过 → 净值曲线静默缺 4 个点。
        assertFalse(TradingCalendar.isTradingDay(day("2027-06-09"))) // 端午当天（周三）
        assertFalse(TradingCalendar.isTradingDay(day("2027-09-15"))) // 中秋当天（周三）
        assertTrue("06-10 是真实交易日，不能被多闭进去", TradingCalendar.isTradingDay(day("2027-06-10")))
        assertTrue("06-11 是真实交易日，不能被多闭进去", TradingCalendar.isTradingDay(day("2027-06-11")))
        assertTrue("09-16 是真实交易日，不能被多闭进去", TradingCalendar.isTradingDay(day("2027-09-16")))
        assertTrue("09-17 是真实交易日，不能被多闭进去", TradingCalendar.isTradingDay(day("2027-09-17")))
    }

    @Test
    fun `距表尾不足45天才提示补表_过了表尾也算`() {
        // 2027-11-01 距 2027-12-31 还有 60 天：不提示
        assertFalse(TradingCalendar.needsRenewalNotice(day("2027-11-01")))
        // 2027-11-17 距表尾 44 天：进入提示窗口
        assertTrue(TradingCalendar.needsRenewalNotice(day("2027-11-17")))
        assertTrue(TradingCalendar.needsRenewalNotice(day("2027-12-31")))
        // 表外年份（2028）无论哪天都必须提示
        assertTrue(TradingCalendar.needsRenewalNotice(day("2028-03-01")))
        // 表内早年份不提示：今天 2026-12-10 距 2027-12-31 还有 386 天
        assertFalse(TradingCalendar.needsRenewalNotice(day("2026-12-10")))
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
