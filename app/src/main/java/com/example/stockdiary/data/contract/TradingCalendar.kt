package com.example.stockdiary.data.contract

import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalDateTime

/**
 * A 股交易日历（北京时间）：周末 + 内置法定节假日休市表。
 *
 * ## 为什么需要它
 *
 * 快照闸门只按「15:00 之后」判断时，周末/节假日的后台轮次会把缓存里周五的收盘价
 * 当成今天的净值再落一个点，历史曲线出现一串与周五等值的假点。交易日历把
 * 「今天本来就没有行情」这件事先挡掉。
 *
 * ## 数据来源
 *
 * 内置表只收录 **2024–2026** 三个完整年度，日期来自上交所「部分节假日休市安排」
 * 公告（含春节、国庆等长假区间）；表外的年份只按周末判断。跨年后需要补下一年的
 * 公告——这比「猜一个未来日期」安全：宁可把未知年份按普通工作日处理，也不要在
 * 真实交易日误挡快照。
 *
 * 周末即使因调休变成上班日（如 2025-01-26 周日、2025-02-08 周六），A 股也不开市，
 * 所以 [isTradingDay] 一律先判周末。
 *
 * 纯函数、无时钟：调用方注入日期，JVM 单测可直接钉死节假日与调休边界。
 */
object TradingCalendar {

    /**
     * 休市区间（含首尾）。区间内的周末由 [isWeekend] 负责，这里不重复剔除，
     * 保持与公告原文一一对应，便于逐年核对。
     */
    private val CLOSED_RANGES: List<Pair<String, String>> = listOf(
        // 2024
        "2024-01-01" to "2024-01-01", // 元旦
        "2024-02-09" to "2024-02-17", // 春节
        "2024-04-04" to "2024-04-06", // 清明节
        "2024-05-01" to "2024-05-05", // 劳动节
        "2024-06-10" to "2024-06-10", // 端午节
        "2024-09-15" to "2024-09-17", // 中秋节
        "2024-10-01" to "2024-10-07", // 国庆节
        // 2025
        "2025-01-01" to "2025-01-01", // 元旦
        "2025-01-28" to "2025-02-04", // 春节
        "2025-04-04" to "2025-04-06", // 清明节
        "2025-05-01" to "2025-05-05", // 劳动节
        "2025-05-31" to "2025-06-02", // 端午节
        "2025-10-01" to "2025-10-08", // 国庆节、中秋节
        // 2026
        "2026-01-01" to "2026-01-03", // 元旦
        "2026-02-15" to "2026-02-23", // 春节
        "2026-04-04" to "2026-04-06", // 清明节
        "2026-05-01" to "2026-05-05", // 劳动节
        "2026-06-19" to "2026-06-21", // 端午节
        "2026-09-25" to "2026-09-27", // 中秋节
        "2026-10-01" to "2026-10-07" // 国庆节
    )

    private val CLOSED_DATES: Set<LocalDate> =
        CLOSED_RANGES.flatMap { (start, end) -> datesBetween(start, end) }.toSet()

    /** 内置表实际覆盖的年份（取休市区间起点年份）。 */
    private val COVERED_YEARS: Set<Int> =
        CLOSED_RANGES.map { (start, _) -> LocalDate.parse(start).year }.toSet()

    /** 内置表覆盖到的最晚年份；2027 起需要补公告。 */
    val latestCoveredYear: Int
        get() = COVERED_YEARS.maxOrNull() ?: 0

    /** 当前年份是否已被内置节假日表覆盖；false 时调用方应打 WARN。 */
    fun coversYear(year: Int): Boolean = year in COVERED_YEARS

    /** 是否周末（A 股周末从不开市，调休上班日也不开市） */
    fun isWeekend(date: LocalDate): Boolean =
        date.dayOfWeek == DayOfWeek.SATURDAY || date.dayOfWeek == DayOfWeek.SUNDAY

    /**
     * [date] 是否为 A 股交易日。
     *
     * @param extraClosedDates 额外休市日（如行情源明确返回的临时休市），与内置表取并集；
     *   内置表与额外日期冲突时以「休市」为准，宁可少落一个点，也不要拿旧价造点。
     */
    fun isTradingDay(
        date: LocalDate,
        extraClosedDates: Set<LocalDate> = emptySet()
    ): Boolean = !isWeekend(date) && date !in CLOSED_DATES && date !in extraClosedDates

    /** [dateTime] 所在的自然日是否为 A 股交易日 */
    fun isTradingDay(
        dateTime: LocalDateTime,
        extraClosedDates: Set<LocalDate> = emptySet()
    ): Boolean = isTradingDay(dateTime.toLocalDate(), extraClosedDates)

    private fun datesBetween(start: String, end: String): List<LocalDate> {
        val from = LocalDate.parse(start)
        val to = LocalDate.parse(end)
        return generateSequence(from) { it.plusDays(1) }
            .takeWhile { !it.isAfter(to) }
            .toList()
    }
}
