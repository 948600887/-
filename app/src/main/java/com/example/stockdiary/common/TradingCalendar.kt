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
 * 内置表完整收录 **2024–2027** 四个年度，日期来自上交所「部分节假日休市安排」
 * 公告（含春节、国庆等长假区间）；另显式登记 **2028 元旦**作为跨年桥接休市日，
 * 但不把 2028 算作「完整覆盖」（[coversYear] 仍为 false，启动仍会 WARN 提醒补全年公告）。
 *
 * ## 表过期 / 表外年份的兜底（2027-01-02 起改为保守）
 *
 * 表外年份不再「只按周末判断」：工作日一律视为**未知**，[isTradingDay] 返回 false，
 * 快照侧（收盘点 / as-of 准入 / 保底点 / 刷新落点）据此保守跳过——宁可当天不出点，
 * 也不把未知日期当交易日、拿旧价造出错误数据点。行情刷新侧（PriceFreshnessPolicy）
 * 仍按周末保持活跃刷新，避免表过期后退化成 TTL=MAX 永久不刷新；两边都不伪造交易日。
 * [previousTradingDay] 对表外年份返回 null，不猜日期。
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
 * 2027 调休上班日（官方通知原文）：01-31（周日）、02-14（周日）、05-08（周六）、
 * 09-26（周日）、10-09（周六）。这些日期都是周末，A 股周末从不开市，仍由
 * [isWeekend] 挡掉，所以表里只写「休市区间」，不需要也不会因为调休而出现交易日。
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
        "2027-10-01" to "2027-10-07" // 国庆节（调休上班日 09-26、10-09 为周末，A 股仍休市）
    )

    /**
     * 跨年桥接休市区间：只补表尾紧接着已明确的休市日（目前 2028 元旦），格式与
     * [CLOSED_RANGES] 一致。**不参与** [COVERED_YEARS]：2028 不算完整覆盖，
     * `coversYear(2028)` 仍为 false、启动仍 WARN，表外其余日期走保守兜底。
     */
    private val BRIDGE_CLOSED_RANGES: List<Pair<String, String>> = listOf(
        // 2028 元旦（2028-01-01 周六，周末本就休市；显式登记避免跨年表尾切换时断档）
        "2028-01-01" to "2028-01-01"
    )

    private val CLOSED_DATES: Set<LocalDate> =
        (CLOSED_RANGES + BRIDGE_CLOSED_RANGES)
            .flatMap { (start, end) -> datesBetween(start, end) }
            .toSet()

    /** 内置表**完整覆盖全年**的年份（取 CLOSED_RANGES 区间起点年份）。 */
    private val COVERED_YEARS: Set<Int> =
        CLOSED_RANGES.map { (start, _) -> LocalDate.parse(start).year }.toSet()

    /** 内置表完整覆盖到的最晚年份；2028 起需要补全年公告（2028 元旦只是桥接日）。 */
    val latestCoveredYear: Int
        get() = COVERED_YEARS.maxOrNull() ?: 0

    /** 内置表完整覆盖的最后一天（最新覆盖年份的 12-31）：这一天之后不再有完整年度休市数据。 */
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

    /** 当前年份是否已被内置节假日表完整覆盖；false 时调用方应打 WARN 并按保守兜底处理。 */
    fun coversYear(year: Int): Boolean = year in COVERED_YEARS

    /**
     * 内置表是否已过期 / 未覆盖 [date] 所在年份。
     *
     * true 表示这一天没有可靠的休市表可用：快照落点侧应保守跳过（宁可不出点），
     * 行情刷新侧可按「只认周末」保持活跃，[previousTradingDay] 返回 null 不猜日期。
     */
    fun isCalendarExpired(date: LocalDate): Boolean = !coversYear(date.year)

    /** 是否周末（A 股周末从不开市，调休上班日也不开市） */
    fun isWeekend(date: LocalDate): Boolean =
        date.dayOfWeek == DayOfWeek.SATURDAY || date.dayOfWeek == DayOfWeek.SUNDAY

    /**
     * [date] 是否为 A 股交易日。
     *
     * **表外年份保守返回 false**（不猜交易日）：宁可当天快照不落点，也不要把未知日期
     * 当交易日拿旧价生成错误数据点。2028 元旦桥接日虽在 [CLOSED_DATES] 中，也因整年
     * 未覆盖而返回 false，与「表过期」语义一致。
     *
     * @param extraClosedDates 额外休市日（如行情源明确返回的临时休市），与内置表取并集；
     *   内置表与额外日期冲突时以「休市」为准，宁可少落一个点，也不要拿旧价造点。
     */
    fun isTradingDay(
        date: LocalDate,
        extraClosedDates: Set<LocalDate> = emptySet()
    ): Boolean {
        if (isWeekend(date)) return false
        if (date in CLOSED_DATES || date in extraClosedDates) return false
        return coversYear(date.year)
    }

    /** [dateTime] 所在的自然日是否为 A 股交易日 */
    fun isTradingDay(
        dateTime: LocalDateTime,
        extraClosedDates: Set<LocalDate> = emptySet()
    ): Boolean = isTradingDay(dateTime.toLocalDate(), extraClosedDates)

    /**
     * [date] 之前最近的一个交易日（**严格早于** [date]）：周一 → 上周五、周二~周五 → 昨天、
     * 长假期间 → 节前最后一个交易日。
     *
     * 从 `date - 1` 起往回找，最多检查 [maxLookbackDays] 天；找不到（日历异常）返回 null。
     * **[date] 所在年份未被内置表覆盖时直接返回 null**（表过期保守兜底不猜日期），调用方
     * 不得用宽松 fallback 补一个日期——宁可跳过落点 / 多下载一次，也不要伪造交易日。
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
        if (isCalendarExpired(date)) return null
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
