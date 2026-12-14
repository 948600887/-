package com.example.stockdiary.common

import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.temporal.ChronoUnit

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
 * 内置表收录 **2024–2027** 四个完整年度，日期来自上交所「部分节假日休市安排」
 * 公告（含春节、国庆等长假区间）；表外的年份只按周末判断。跨年后需要补下一年的
 * 公告——这比「猜一个未来日期」安全：宁可把未知年份按普通工作日处理，也不要在
 * 真实交易日误挡快照。
 *
 * 周末即使因调休变成上班日（如 2025-01-26 周日、2025-02-08 周六），A 股也不开市，
 * 所以 [isTradingDay] 一律先判周末。
 *
 * ## 2027 年是**官方公告**数据，不是推定值
 *
 * 2027 年各假期的放假日程来自**国务院办公厅《关于 2027 年部分节假日安排的通知》
 * （国办发明电〔2026〕10 号，2026-11-05 发布）**，逐条核对后填入。特别提醒两条
 * 容易按「往年均 3 天」惯例写错、一写错就多闭 4 个真实交易日（2027-06-10、06-11、
 * 09-16、09-17）的：
 *
 * - **端午只放 1 天**（2027-06-09 周三），不是 3 天；
 * - **中秋只放 1 天**（2027-09-15 周三），不是 3 天。
 *
 * 2026-12-10 曾按 3 天惯例填过、被 QA 抓 gov.cn 原文纠正（见 TradingCalendarTest 的
 * 端午/中秋相邻工作日断言）。**以后补年份请务必对公告原文逐条抄，不要沿用惯例长度。**
 *
 * 调休上班日（周末被调成工作日）在 A 股同样不开市，仍由 [isWeekend] 挡掉，
 * 所以表里只写「休市区间」，不需要也不会因为调休而出现交易日。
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
        "2026-10-01" to "2026-10-07", // 国庆节
        // 2027（国办发明电〔2026〕10 号，2026-11-05 发布；逐条对公告抄，不套惯例）
        "2027-01-01" to "2027-01-03", // 元旦
        "2027-02-05" to "2027-02-13", // 春节（除夕 02-05 周五，初一 02-06 周六；02-13 为周六本已闭市）
        "2027-04-03" to "2027-04-05", // 清明节（清明当日 04-05 周一）
        "2027-05-01" to "2027-05-05", // 劳动节
        "2027-06-09" to "2027-06-09", // 端午节（官方只放 1 天；06-10/06-11 是交易日）
        "2027-09-15" to "2027-09-15", // 中秋节（官方只放 1 天；09-16/09-17 是交易日）
        "2027-10-01" to "2027-10-07" // 国庆节
    )

    private val CLOSED_DATES: Set<LocalDate> =
        CLOSED_RANGES.flatMap { (start, end) -> datesBetween(start, end) }.toSet()

    /** 内置表实际覆盖的年份（取休市区间起点年份）。 */
    private val COVERED_YEARS: Set<Int> =
        CLOSED_RANGES.map { (start, _) -> LocalDate.parse(start).year }.toSet()

    /** 内置表覆盖到的最晚年份；2028 起需要补公告。 */
    val latestCoveredYear: Int
        get() = COVERED_YEARS.maxOrNull() ?: 0

    /** 内置表覆盖的最后一天（最新覆盖年份的 12-31）：这一天之后就不再有该年的休市数据。 */
    val coverageEndDate: LocalDate
        get() = LocalDate.of(latestCoveredYear, 12, 31)

    /**
     * 距表尾还剩几天（[today] 已过表尾时为负）。
     *
     * 单独抽出来是因为「还差几天」是纯日期算术：放在 Application 里就没法在 JVM 单测里钉死
     * 「12-31 装旧包、次年 1-2 才更新」这条边界。
     */
    fun daysUntilCoverageEnd(today: LocalDate): Long =
        ChronoUnit.DAYS.between(today, coverageEndDate)

    /**
     * 距表尾不足 [RENEWAL_LEAD_DAYS] 天就该提示补表（当年未被覆盖更不用说）。
     *
     * 提前量是刻意的：等到 1 月 1 日才告警，用户必须先过完一个「节假日被当交易日」的元旦
     * 才会看到提示；提前 45 天，元旦前任意一次冷启动都会在诊断日志里留痕。
     */
    fun needsRenewalNotice(today: LocalDate): Boolean =
        !coversYear(today.year) || daysUntilCoverageEnd(today) < RENEWAL_LEAD_DAYS

    /** 提提示提前量（天）：距表尾不足这个数就提示补下一年休市公告。 */
    const val RENEWAL_LEAD_DAYS: Long = 45L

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

    /**
     * [date] 之前最近的一个交易日（**严格早于** [date]）：周一 → 上周五、周二~周五 → 昨天、
     * 长假期间 → 节前最后一个交易日。
     *
     * 从 `date - 1` 起往回找，最多检查 [maxLookbackDays] 天；找不到（日历异常）返回 null，
     * 由调用方决定放宽还是收紧——**不要在这里猜一个日期**。
     *
     * 为什么放在 common 而不是各层自己写一份：「上一交易日」有两处消费方——快照口径
     * [com.example.stockdiary.data.sync.hasPriceAfterMarketClose]（`data.sync`）与基金净值复用
     * `FundAPI.shouldReusePersistentNav`（`network`）。而 `data.sync` 依赖 `network`
     * （AssetSyncManager / FundPriceWritePolicy 等），network 反向 import data.sync 会成环，
     * 所以唯一实现只能落在两层都能依赖的 common。
     *
     * @param maxLookbackDays 最多回退多少天；默认 [DEFAULT_PREVIOUS_LOOKBACK_DAYS]。
     *   内置休市表里最长的连续休市是 10 天（2024 春节 02-09~02-18），默认值留了 3 倍余量。
     */
    fun previousTradingDay(
        date: LocalDate,
        maxLookbackDays: Int = DEFAULT_PREVIOUS_LOOKBACK_DAYS
    ): LocalDate? {
        var candidate = date.minusDays(1)
        repeat(maxLookbackDays) {
            if (isTradingDay(candidate)) return candidate
            candidate = candidate.minusDays(1)
        }
        return null
    }

    /** [previousTradingDay] 的默认回退上限：内置表最长连续休市 10 天，30 天有 3 倍余量。 */
    const val DEFAULT_PREVIOUS_LOOKBACK_DAYS: Int = 30

    private fun datesBetween(start: String, end: String): List<LocalDate> {
        val from = LocalDate.parse(start)
        val to = LocalDate.parse(end)
        return generateSequence(from) { it.plusDays(1) }
            .takeWhile { !it.isAfter(to) }
            .toList()
    }
}
