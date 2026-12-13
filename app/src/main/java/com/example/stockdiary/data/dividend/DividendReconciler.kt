package com.example.stockdiary.data.dividend

import java.time.LocalDate
import java.time.temporal.ChronoUnit
import kotlin.math.abs

/**
 * 分红对账结果：用「累计净值 - 单位净值 ≈ 历史每份分红之和」这条恒等式，
 * 检查库里记录的分红是否与净值口径自洽。
 *
 * @param expectedPerShare `LJJZ - DWJZ`（累计净值与单位净值之差）
 * @param actualPerShare 库里分红记录之和 / 10（记录口径是「每 10 份」）
 * @param tolerance 允许误差：`max(0.02, 1% × LJJZ)`，覆盖净值四舍五入与记录条数差异
 */
internal data class DividendReconciliation(
    val symbol: String,
    val navDate: String,
    val dwjz: Double,
    val ljjz: Double,
    val expectedPerShare: Double,
    val actualPerShare: Double,
    val tolerance: Double,
    val consistent: Boolean,
    val recordCount: Int = 0
) {
    /**
     * 不一致的方向，用来直接区分两类完全不同的成因：
     * - [RECORDS_MISSING]：库里之和 < 净值差 → 分红漏抓 / 抓取滞后，该去查抓取；
     * - [RECORDS_EXCESS]：库里之和 > 净值差 → 库多，常见于串页污染或拆分/折算口径。
     *
     * 日志里明确写方向，排障时不用再自己拿两个数字比大小。
     */
    val direction: DividendReconcileDirection
        get() = when {
            consistent -> DividendReconcileDirection.CONSISTENT
            actualPerShare < expectedPerShare -> DividendReconcileDirection.RECORDS_MISSING
            else -> DividendReconcileDirection.RECORDS_EXCESS
        }
}

internal enum class DividendReconcileDirection {
    CONSISTENT,

    /** 库里记录之和偏少：疑似漏抓/刷新滞后。 */
    RECORDS_MISSING,

    /** 库里记录之和偏多：疑似串页污染，或拆分/份额折算后口径不可直接相加。 */
    RECORDS_EXCESS
}

/** 净值日期超过这么多天视为过期，跳过对账（避免拿长假前的旧净值做判断）。 */
internal const val DIVIDEND_RECONCILE_MAX_NAV_AGE_DAYS = 10L

/** 对账容差：至少 2 分钱，且随净值放大到 1%。 */
internal fun dividendReconcileTolerance(ljjz: Double): Double =
    maxOf(0.02, 0.01 * ljjz)

/**
 * 对一只基金的分红记录做对账。**只返回判断结果，不修改任何数据**（对账只告警）。
 *
 * 跳过（返回 null）的情况：
 * - 货币基金（单位净值恒 1.0，`LJJZ - DWJZ` 无分红含义）；
 * - **有拆分/份额折算**：折算前的名义每 10 份分红不能与折算后的净值差直接相加
 *   （如 260101 的 2007 年 1:2.1307 折算），恒等式不成立；
 * - 缺单位净值 / 累计净值，或数值非有限、非正；
 * - 净值日期缺失、不可解析或已过期（超过 [DIVIDEND_RECONCILE_MAX_NAV_AGE_DAYS] 天）；
 * - 没有任何分红记录（没有可对账对象）。
 */
internal fun reconcileDividendRecords(
    symbol: String,
    dwjz: Double?,
    ljjz: Double?,
    navDate: String?,
    isMoneyFund: Boolean,
    records: List<DividendRecord>,
    today: LocalDate,
    hasSplit: Boolean = false
): DividendReconciliation? {
    if (isMoneyFund) return null
    if (hasSplit) return null
    if (dwjz == null || ljjz == null) return null
    if (!dwjz.isFinite() || !ljjz.isFinite() || dwjz <= 0.0 || ljjz <= 0.0) return null
    if (records.isEmpty()) return null

    val date = navDate?.takeIf { it.isNotBlank() }
        ?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
        ?: return null
    if (ChronoUnit.DAYS.between(date, today) > DIVIDEND_RECONCILE_MAX_NAV_AGE_DAYS) return null

    val actualPerShare = records.sumOf { record ->
        record.dividendPerShare.toDoubleOrNull()?.takeIf { it.isFinite() } ?: 0.0
    } / 10.0
    val expectedPerShare = ljjz - dwjz
    val tolerance = dividendReconcileTolerance(ljjz)

    return DividendReconciliation(
        symbol = symbol,
        navDate = date.toString(),
        dwjz = dwjz,
        ljjz = ljjz,
        expectedPerShare = expectedPerShare,
        actualPerShare = actualPerShare,
        tolerance = tolerance,
        consistent = abs(expectedPerShare - actualPerShare) <= tolerance,
        recordCount = records.size
    )
}
