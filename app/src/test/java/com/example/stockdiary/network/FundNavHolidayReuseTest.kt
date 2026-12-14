package com.example.stockdiary.network

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.DayOfWeek
import java.time.LocalDate

/**
 * 长假期间「持久化净值复用」必须认法定节假日（体检第 6c 条）。
 *
 * 修复前 [shouldReusePersistentNav] 里的「上一交易日」只按周末回退：国庆 10-01~10-07
 * 期间算出的上一交易日是 10-06 这类休市日，而库里最新净值实际停在 09-30，于是 T2/T3
 * 永不命中、退化成 T5「每轮都下载」——106 只基金 × 0.5~2MB 的历史净值文件，长假里
 * 每一轮同步都重下一遍。
 *
 * 现在「上一交易日」与「今天是不是交易日」都走 TradingCalendar，两条结论：
 * - 长假里任何时刻，库里是节前最后一个交易日的净值 → 零下载；
 * - 长假里库里净值更早（真的缺了一期）→ 仍然要下，日历守卫不能把缺口也放过去。
 */
class FundNavHolidayReuseTest {

    /** 用例日期与星期的对照先钉死，免得改日期忘改星期、测试悄悄测错分支。 */
    @Test
    fun `用例日期的星期与预期一致`() {
        // 2026 国庆休市 10-01~10-07；10-05 是周一（工作日形态的休市日）
        assertTrue(DayOfWeek.THURSDAY == LocalDate.parse("2026-10-01").dayOfWeek)
        assertTrue(DayOfWeek.MONDAY == LocalDate.parse("2026-10-05").dayOfWeek)
        assertTrue(DayOfWeek.WEDNESDAY == LocalDate.parse("2026-10-07").dayOfWeek)
        // 节后首个交易日 10-08 周四
        assertTrue(DayOfWeek.THURSDAY == LocalDate.parse("2026-10-08").dayOfWeek)
    }

    @Test
    fun `国庆长假中段_白天复用节前最后一个交易日的净值`() {
        // 10-05 周一 10:00，库里是 09-30（节前最后一个交易日）→ 客观最新，零下载
        assertTrue(shouldReusePersistentNav("2026-09-30", "2026-10-05", DayOfWeek.MONDAY, 10))
    }

    @Test
    fun `国庆长假中段_晚上也复用_节假日不会公布新净值`() {
        // 20:00 后也不再重下：今天不是交易日，本来就没有「今天的新净值」可等。
        // 这一条是修复前漏得最狠的：节假日的工作日晚上每轮都重下。
        assertTrue(shouldReusePersistentNav("2026-09-30", "2026-10-05", DayOfWeek.MONDAY, 21))
        assertTrue(shouldReusePersistentNav("2026-09-30", "2026-10-07", DayOfWeek.WEDNESDAY, 23))
    }

    @Test
    fun `国庆长假中段_假期第一天同样复用`() {
        // 10-01 周四（国庆首日）10:00，库里 09-30
        assertTrue(shouldReusePersistentNav("2026-09-30", "2026-10-01", DayOfWeek.THURSDAY, 10))
    }

    @Test
    fun `国庆长假中段_库里净值更早_仍然必须下载`() {
        // 库里停在 09-29（比最近交易日 09-30 还早一期）→ 中间缺了净值，日历守卫不能放过去
        assertFalse(shouldReusePersistentNav("2026-09-29", "2026-10-05", DayOfWeek.MONDAY, 10))
        assertFalse(shouldReusePersistentNav("2026-09-29", "2026-10-05", DayOfWeek.MONDAY, 21))
    }

    @Test
    fun `节后首个交易日_未到公布时点复用上一交易日净值`() {
        // 10-08 周四 10:00，上一交易日 = 节前 09-30 → 今天的新净值还没出，零下载
        assertTrue(shouldReusePersistentNav("2026-09-30", "2026-10-08", DayOfWeek.THURSDAY, 10))
    }

    @Test
    fun `节后首个交易日_过了公布时点必须下载`() {
        // 10-08 周四 21:00：今天是交易日，当日净值此时已公布，不能再把 09-30 当最新
        assertFalse(shouldReusePersistentNav("2026-09-30", "2026-10-08", DayOfWeek.THURSDAY, 21))
    }

    @Test
    fun `春节长假_同一套口径也成立`() {
        // 2026 春节休市 02-15~02-23，节前最后一个交易日 02-13（周五）；02-24 节后首日
        assertTrue(shouldReusePersistentNav("2026-02-13", "2026-02-23", DayOfWeek.MONDAY, 21))
        assertTrue(shouldReusePersistentNav("2026-02-13", "2026-02-24", DayOfWeek.TUESDAY, 10))
        assertFalse(shouldReusePersistentNav("2026-02-13", "2026-02-24", DayOfWeek.TUESDAY, 21))
    }
}
