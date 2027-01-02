package com.example.stockdiary.data.contract

import com.example.stockdiary.common.TradingCalendar
import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A 股交易日历单测：周末、调休上班日、长假日历边界、表外年份保守兜底。
 *
 * 日期全部取自官方休市公告（2024–2027 上交所公告，2027 为国务院办公厅
 * 国办发明电〔2026〕10 号，2026-11-05 发布；2028 仅元旦桥接日），纯函数不碰时钟。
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
    fun `表外年份保守视为非交易日_不猜交易日`() {
        // 表过期/表外年份：工作日也一律返回 false，宁可当天不出点，也不把未知日期当交易日
        assertFalse(TradingCalendar.isTradingDay(day("2030-01-02"))) // 周三
        assertFalse(TradingCalendar.isTradingDay(day("2030-01-05"))) // 周六
        assertFalse(TradingCalendar.isTradingDay(day("2028-03-01"))) // 表外年份工作日
        assertTrue(TradingCalendar.isCalendarExpired(day("2028-03-01")))
        assertTrue(TradingCalendar.isCalendarExpired(day("2030-01-02")))
        assertFalse(TradingCalendar.isCalendarExpired(day("2027-12-31")))
    }

    @Test
    fun `内置表覆盖年份可查询_2028起应触发启动WARN`() {
        assertTrue(TradingCalendar.coversYear(2024))
        assertTrue(TradingCalendar.coversYear(2025))
        assertTrue(TradingCalendar.coversYear(2026))
        assertTrue(TradingCalendar.coversYear(2027))
        assertFalse(TradingCalendar.coversYear(2028))
        assertTrue(TradingCalendar.latestCoveredYear == 2027)
        assertEquals(day("2027-12-31"), TradingCalendar.coverageEndDate)
    }

    @Test
    fun `2028元旦桥接日休市_但2028仍算未覆盖并持续提示补表`() {
        // 2028-01-01 是周六且显式登记为跨年桥接休市日，避免表尾切换时断档
        assertFalse(TradingCalendar.isTradingDay(day("2028-01-01")))
        assertFalse(TradingCalendar.coversYear(2028))
        assertTrue(TradingCalendar.needsRenewalNotice(day("2028-01-01")))
        assertTrue(TradingCalendar.needsRenewalNotice(day("2028-01-04")))
    }

    @Test
    fun `2027元旦是周五但休市_春节区间内的工作日也休市`() {
        // 2027-01-01 是周五：不补表就会被当成普通交易日（P0 成因）
        assertFalse(TradingCalendar.isTradingDay(day("2027-01-01")))
        assertFalse(TradingCalendar.isTradingDay(day("2027-01-02")))
        assertFalse(TradingCalendar.isTradingDay(day("2027-01-03"))) // 周日（假期最后一天）
        assertTrue(TradingCalendar.isTradingDay(day("2027-01-04"))) // 节后周一恢复
        // 2027 春节：除夕 02-05（周五）、初一 02-06（周六）；官方假期 02-05~02-13
        assertFalse(TradingCalendar.isTradingDay(day("2027-02-08"))) // 周一
        assertFalse(TradingCalendar.isTradingDay(day("2027-02-12"))) // 周五
        assertFalse(TradingCalendar.isTradingDay(day("2027-02-13"))) // 周六（官方假期最后一天）
        assertTrue(TradingCalendar.isTradingDay(day("2027-02-15"))) // 节后周一恢复
    }

    @Test
    fun `2027周末不是交易日`() {
        assertFalse(TradingCalendar.isTradingDay(day("2027-01-09"))) // 周六
        assertFalse(TradingCalendar.isTradingDay(day("2027-01-10"))) // 周日
        assertFalse(TradingCalendar.isTradingDay(day("2027-12-25"))) // 周六
        assertFalse(TradingCalendar.isTradingDay(day("2027-12-26"))) // 周日
    }

    @Test
    fun `2027调休上班日都是周末_按调休安排上班但A股仍休市`() {
        // 国办发明电〔2026〕10 号：春节 01-31、02-14 上班；劳动节 05-08 上班；
        // 国庆节 09-26、10-09 上班。五天全部落在周末，A 股周末从不开市。
        val makeupWorkdays = listOf(
            "2027-01-31", // 周日（春节调休）
            "2027-02-14", // 周日（春节调休）
            "2027-05-08", // 周六（劳动节调休）
            "2027-09-26", // 周日（国庆节调休）
            "2027-10-09"  // 周六（国庆节调休）
        )
        makeupWorkdays.forEach { text ->
            val date = day(text)
            assertTrue("$text 应为周末（调休上班日）", TradingCalendar.isWeekend(date))
            assertFalse("$text 虽调休上班，但 A 股周末休市", TradingCalendar.isTradingDay(date))
        }
        // 调休日相邻的真实交易日不能被误闭
        assertTrue(TradingCalendar.isTradingDay(day("2027-02-15"))) // 春节后首日
        assertTrue(TradingCalendar.isTradingDay(day("2027-05-07"))) // 劳动节后周五
        assertTrue(TradingCalendar.isTradingDay(day("2027-10-08"))) // 国庆节后首日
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

    // ==================== previousTradingDay（严格早于，认节假日） ====================

    @Test
    fun `上一交易日_周一回退到上周五`() {
        // 2026-10-19 周一 → 2026-10-16 周五
        assertEquals(day("2026-10-16"), TradingCalendar.previousTradingDay(day("2026-10-19")))
    }

    @Test
    fun `上一交易日_长假期间回退到节前最后一个交易日`() {
        // 国庆 2026-10-01~10-07 休市，节前最后一个交易日是 09-30（周三）
        assertEquals(day("2026-09-30"), TradingCalendar.previousTradingDay(day("2026-10-01")))
        assertEquals(day("2026-09-30"), TradingCalendar.previousTradingDay(day("2026-10-05")))
        assertEquals(day("2026-09-30"), TradingCalendar.previousTradingDay(day("2026-10-07")))
        // 节后首日问「上一交易日」也是节前那天
        assertEquals(day("2026-09-30"), TradingCalendar.previousTradingDay(day("2026-10-08")))
    }

    @Test
    fun `上一交易日_春节长假连周末一起跨过`() {
        // 2026 春节 02-15~02-23，节前最后一个交易日 02-13（周五）；02-24 是节后首日
        assertEquals(day("2026-02-13"), TradingCalendar.previousTradingDay(day("2026-02-15")))
        assertEquals(day("2026-02-13"), TradingCalendar.previousTradingDay(day("2026-02-23")))
        assertEquals(day("2026-02-13"), TradingCalendar.previousTradingDay(day("2026-02-24")))
    }

    @Test
    fun `上一交易日_严格早于传入日_交易日传入时不返回它自己`() {
        assertEquals(day("2026-10-13"), TradingCalendar.previousTradingDay(day("2026-10-14")))
    }

    @Test
    fun `上一交易日_表外年份返回null_不猜日期`() {
        // 表过期/表外年份：上一交易日不猜日期，返回 null 由调用方保守处理
        assertNull(TradingCalendar.previousTradingDay(day("2030-01-02")))
        assertNull(TradingCalendar.previousTradingDay(day("2030-01-07")))
        assertNull(TradingCalendar.previousTradingDay(day("2028-01-04")))
        // 表内最后一天仍能正常回退
        assertEquals(day("2027-12-30"), TradingCalendar.previousTradingDay(day("2027-12-31")))
    }

    @Test
    fun `上一交易日_回退上限用完返回 null_不猜日期`() {
        // 长假中段 + 上限给 0/太小 → 找不到就 null，调用方自己决定放宽还是收紧
        assertNull(TradingCalendar.previousTradingDay(day("2026-10-05"), maxLookbackDays = 0))
        assertNull(TradingCalendar.previousTradingDay(day("2026-10-05"), maxLookbackDays = 3))
        // 上限给到 4 刚好够到 09-30（10-04/10-03/10-02/10-01 都不是交易日）
        assertEquals(
            day("2026-09-30"),
            TradingCalendar.previousTradingDay(day("2026-10-05"), maxLookbackDays = 5)
        )
        // 默认上限 30 对内置表里最长连续休市 10 天有 3 倍余量
        assertEquals(
            day("2026-09-30"),
            TradingCalendar.previousTradingDay(day("2026-10-05"))
        )
    }
}
