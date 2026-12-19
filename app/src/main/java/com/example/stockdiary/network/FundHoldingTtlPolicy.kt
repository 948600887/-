package com.example.stockdiary.network

import com.example.stockdiary.common.CacheConfig
import java.time.LocalDate
import java.time.ZoneId

/**
 * 持仓快照的**有效期口径：按披露周期算，不按天算**（2026-12-19）。
 *
 * ## 为什么不能按天
 *
 * 持仓来自定期报告，报告期内数据是**冻结**的：半年报 / 年报披露一次管半年，
 * 季报管一个季度。从前「全量 7 天 / 季报 1 天」只是为了避免同一页面反复进出时
 * 重复抓取，一旦进程被杀就全部作废——用户看到的是「每次打开 App 都重新穿透」，
 * 而 7 天这个数在真机上几乎从未真正兑现过。
 *
 * 现在的判据是**下一份同级别报告的法定披露截止日**（含当日，次日 0 点失效）：
 * - 全量（半年报 6/30 / 年报 12/31）：留到下一份全量报告的披露截止日
 *   （下一份是年报 → 次年 3/31；下一份是半年报 → 当年 8/31）；
 * - 季报明细（3/31、6/30、9/30、12/31）：留到**下一份定期报告**的披露截止日
 *   （下一份依次是半年报 8/31、三季报 10/31、年报次年 3/31、一季报次年 4/30）——
 *   也就是说 2026 三季报的快照一直用到 2027-03-31 年报披露，而不是 10 月底就作废；
 * - 债券 / 空表快照走的是档案接口的**全量期**请求，按全量口径；
 * - 移动端前十大（覆盖率 9%~22%，只是低覆盖兜底）仍按 [CacheConfig.FUND_HOLDING_TTL_MS]
 *   6 小时——它随时可能被下一份更全的数据取代，不该按季度锁死。
 *
 * ## 边界
 *
 * 报告期缺失 / 解析失败（老快照、脏数据）退回旧的 7 天 / 1 天；已经过了失效点的
 * 快照一律视为过期（返回 false），由调用方回源。有效期的截止时刻取
 * 「截止日次日 0 点（Asia/Shanghai）」，即截止日当天仍可复用。
 */
internal object FundHoldingTtlPolicy {

    private val ZONE: ZoneId = ZoneId.of("Asia/Shanghai")

    /** 报告期缺失时的兜底：全量 7 天。 */
    private const val FALLBACK_FULL_MS = CacheConfig.FUND_ARCHIVE_FULL_TTL_MS

    /** 报告期缺失时的兜底：季报 1 天。 */
    private const val FALLBACK_QUARTER_MS = CacheConfig.FUND_ARCHIVE_QUARTER_TTL_MS

    /** 是否还能直接用这份快照（不看 forceRefresh）。 */
    fun isFresh(snapshot: FundHoldingParser.Snapshot, fetchedAt: Long, now: Long): Boolean {
        val validUntil = validUntil(snapshot, fetchedAt)
        return now < validUntil
    }

    /**
     * 这份快照的有效截止时刻（epoch ms，**不含**该时刻本身）。
     *
     * 永远返回一个有限值：移动端是 `fetchedAt + 6h`，档案类是「下一份报告披露截止日次日 0 点」，
     * 报告期不可解析时回落到旧的 7 天 / 1 天。
     */
    fun validUntil(snapshot: FundHoldingParser.Snapshot, fetchedAt: Long): Long {
        if (snapshot.source == FundHoldingParser.SOURCE_MOBILE) {
            return fetchedAt + CacheConfig.FUND_HOLDING_TTL_MS
        }
        val reportDate = parseReportDate(snapshot.reportDate)
            ?: return fetchedAt + fallbackMs(snapshot.source)

        val deadline = if (snapshot.source == FundHoldingParser.SOURCE_ARCHIVE_QUARTER) {
            // 季报：下一份季报（三个月后的季末）
            disclosureDeadline(reportDate.plusMonths(3))
        } else {
            // 全量 / 债券 / 空表：下一份**全量**报告（半年报 ↔ 年报）
            disclosureDeadline(nextFullReportPeriod(reportDate))
        }
        // 截止日当天仍有效，次日 0 点失效。
        return deadline.plusDays(1).atStartOfDay(ZONE).toInstant().toEpochMilli()
    }

    /** 报告期（`yyyy-MM-dd` 或 `yyyy/MM/dd`）→ LocalDate；空 / 脏数据返回 null。 */
    fun parseReportDate(reportDate: String): LocalDate? {
        val normalized = reportDate.trim().replace('/', '-')
        if (normalized.length < 10) return null
        return try {
            LocalDate.parse(normalized.take(10))
        } catch (e: Exception) {
            null
        }
    }

    /**
     * 下一份**全量**报告的报告期：6 月报告 → 同年 12 月；12 月报告 → 次年 6 月。
     *
     * 其他月份（老数据 / 季报混入）按「下一个 6 月或 12 月」推，宁可早判过期也不多锁。
     */
    private fun nextFullReportPeriod(reportDate: LocalDate): LocalDate {
        val year = reportDate.year
        val month = reportDate.monthValue
        return when {
            month <= 6 -> LocalDate.of(year, 12, 31)
            else -> LocalDate.of(year + 1, 6, 30)
        }
    }

    /**
     * 某个报告期的法定披露截止日。
     *
     * 一季报 4/30、半年报 8/31、三季报 10/31、年报次年 3/31；非季末的月份按所在季度的
     * 截止日兜底，不让脏数据获得超长有效期。
     */
    private fun disclosureDeadline(periodEnd: LocalDate): LocalDate {
        val year = periodEnd.year
        return when {
            periodEnd.monthValue <= 3 -> LocalDate.of(year, 4, 30)
            periodEnd.monthValue <= 6 -> LocalDate.of(year, 8, 31)
            periodEnd.monthValue <= 9 -> LocalDate.of(year, 10, 31)
            else -> LocalDate.of(year + 1, 3, 31)
        }
    }

    private fun fallbackMs(source: String): Long =
        if (source == FundHoldingParser.SOURCE_ARCHIVE_QUARTER) {
            FALLBACK_QUARTER_MS
        } else {
            FALLBACK_FULL_MS
        }
}
