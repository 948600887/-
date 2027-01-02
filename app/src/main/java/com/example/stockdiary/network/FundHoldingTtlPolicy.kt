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
 * 现在的判据（2026-12-22 用户口径：穿透刷新频次太长，没必要按周重抓）：
 * - 全量（半年报 6/30 / 年报 12/31）与季报明细（3/31、6/30、9/30、12/31）：
 *   **从抓取时刻起最长 [MAX_ARCHIVE_TTL_MS] 30 天**；下一份定期报告的法定披露截止日
 *   只用于判「这份报告期是否已被更新的报告取代」——截止日**晚于抓取时刻**时，到了
 *   截止日次日 0 点旧报告期失效（新报告应已披露）；若截止日**在抓取时已经过去**
 *   （数据源仍只返回这份旧报告），它不能把从抓取时刻起算的 30 天截成负数，否则缓存
 *   一写入就判过期、同一份数据每次进页面都重抓（2026-12-22 真机 005178 等 2h~9h 内
 *   反复回源），此时仍按抓取时刻起算 30 天，30 天后再回源检查新报告；
 * - 全量的下一份全量截止日：下一份是年报 → 次年 4/30；下一份是半年报 → 当年 8/31；
 *   季报明细取**下一份定期报告**的截止日（下一份依次是半年报 8/31、三季报 10/31、
 *   年报次年 4/30、一季报次年 4/30）；
 * - 债券表（zqcc）只给前十大，按 6 小时短 TTL（见下）；空表（货币 / 纯债）若两表都没回
 *   报告期且没补到 ETFCODE 只留 24 小时（见下）；其余有报告期的按全量 30 天 / 披露截止日
 *   口径，报告期缺失的老 / 脏快照才退回 7 天 / 1 天兜底；
 * - 移动端前十大（覆盖率 9%~22%，只是低覆盖兜底）最长 [MOBILE_TOP10_TTL_MS] 7 天——
 *   它随时可能被下一份更全的数据取代，不该按季度锁死；
 * - **因 514 限流回落的前十大**（`archiveThrottled=true`）只留 [THROTTLED_TTL_MS] 3 小时：
 *   它是「这一轮打不开档案」的临时产物，不是数据源本来只有前十大。按长周期锁死会让
 *   一次限流把 107 只基金固化成前十大（2026-12-19 真机事故，2026-12-20 修正）；
 *   3 小时落在建议区间 2~4 小时中段：同一天内仍能自愈，又不会每次进页面都重试。
 * - **空档案且拿不到目标 ETF 代码**的快照只留 [INCOMPLETE_TTL_MS] 24 小时：
 *   它既无明细、又无法二次穿透，按全量口径锁 30 天等于把「这次没取到」固化很久
 *   （2026-12-21，真机 7 只一直刷不到的成因之一）；24 小时保证次日仍能自愈。
 * - **有股票行、但补不到 `ETFCODE` 的低覆盖快照**（覆盖率 ≤ 20%，联接基金的形态）也只留
 *   [INCOMPLETE_TTL_MS] 24 小时（2026-12-22）：`fund_007467` 自己前十大只有 1.88%、
 *   档案接口不回 `ETFCODE`，移动端那次补问又没给到——这份快照若按披露周期锁死，
 *   这只联接在**整个报告期内**都只能显示成「几乎空仓」，二次穿透再也接不回来。
 *   补到 `ETFCODE` 后立刻恢复按披露周期，不为「已能穿透」的快照白付重抓成本。
 * - **`archive_bond`（zqcc 债券表）仍按 6 小时短 TTL**：zqcc 只给前十大债券，
 *   不是完整持仓；旧口径按「下一份全量报告」算，会把 2026-09-30 的债券快照留到
 *   2027-09-01，等于一年不刷新。
 *
 * ## 边界
 *
 * 报告期缺失 / 解析失败（老快照、脏数据）退回旧的 7 天 / 1 天；已经过了失效点的
 * 快照一律视为过期（返回 false），由调用方回源。有效期的截止时刻：下一披露截止日
 * 晚于抓取时刻时取「截止日次日 0 点（Asia/Shanghai）」与「抓取时刻 + 30 天」两者中
 * 更早的那个（截止日当天仍可复用）；截止日在抓取时已过去则只取「抓取时刻 + 30 天」。
 */
internal object FundHoldingTtlPolicy {

    private val ZONE: ZoneId = ZoneId.of("Asia/Shanghai")

    /**
     * 限流回落前十大的有效期：3 小时（2026-12-22 从 20 分钟拉长）。
     *
     * 用户要求「同一天内仍能自愈、又不再每次进页面就重试」，建议区间 2~4 小时，
     * 这里取中段 3 小时：既给东财 514 留出恢复窗口，也不会让反复进出在短时间内
     * 把同一批基金重打多遍。
     */
    const val THROTTLED_TTL_MS = 3 * 60 * 60 * 1000L

    /**
     * 「这次没取到」类快照的有效期：24 小时（空档案无 ETFCODE / 缺 ETFCODE 的低覆盖快照）。
     *
     * 它们需要重试来自愈，但不必每次进页面都试；按天重试一次足够，次日仍能自动补齐。
     */
    const val INCOMPLETE_TTL_MS = 24 * 60 * 60 * 1000L

    /**
     * 档案全量 / 季报明细的最长缓存：30 天（且不得超过下一披露截止日）。
     *
     * 持仓按报告期冻结，绝大多数时间几周重抓一次就够；30 天避免用户每次进页面
     * 被补抓，也避免一份旧报告缓存到下一个披露期之后。
     */
    const val MAX_ARCHIVE_TTL_MS = 30L * 24 * 60 * 60 * 1000L

    /** 正常移动端前十大兜底：7 天（2026-12-22 从 6 小时拉长）。 */
    const val MOBILE_TOP10_TTL_MS = 7L * 24 * 60 * 60 * 1000L

    /**
     * 低覆盖快照会去补问一次 `ETFCODE` 的门槛（覆盖率不超过它，百分数值）。
     *
     * 20.0 与 `FundHoldingAPI.LOW_COVERAGE_FEEDER_PROBE`、
     * `LookthroughEtfResolver.FEEDER_TOP10_MAX_PERCENT` 同口径（此处不复用常量是为了不让
     * network 层反向依赖 calculator 层）；三处漂移由单测钉住。
     */
    private const val FEEDER_PROBE_COVERAGE_MAX_PERCENT = 20.0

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
     * 基金投资占比达到该值且档案无股票/债券表 → 识别为 QDII 基金中基金（与
     * `PortfolioLookthroughCalculator.QDII_FOF_MIN_FUND_INVESTMENT_PERCENT` 同口径，
     * 此处不复用常量避免 network 层反向依赖 calculator 层；漂移由单测钉住）。
     */
    private const val QDII_FOF_MIN_FUND_INVESTMENT_PERCENT = 60.0

    /**
     * 这份快照的有效截止时刻（epoch ms，**不含**该时刻本身）。
     *
     * 永远返回一个有限值：移动端是 `fetchedAt + 7 天`（限流回落 3 小时），档案类是
     * `fetchedAt + 30 天`；若下一份报告的披露截止日仍晚于抓取时刻且更早，则以截止日
     * 次日 0 点为失效点（新报告应已披露，旧报告期被取代）。截止日在抓取时已经过去则
     * 不再截断 30 天（见 KDoc 顶部）；报告期不可解析时回落到旧的 7 天 / 1 天。
     */
    fun validUntil(snapshot: FundHoldingParser.Snapshot, fetchedAt: Long): Long {
        // 限流回落（514 闸门短路 / 静默窗降级）只留短 TTL，且不跨进程落盘。
        // 必须在空档案判断之前：降级空快照同样带 archiveThrottled=true，不能按 24 小时锁住。
        if (snapshot.archiveThrottled) {
            return fetchedAt + THROTTLED_TTL_MS
        }
        // 旧口径的「空档案且无 ETFCODE」快照（enrichmentVersion=0）在旧实现里可能是
        // 静默窗把画像 / 基金投资占比全丢了：装新包后仍命中 24 小时缓存，501312 /
        // 501225 / 013402 就会一直显示无数据。这里直接判过期，让进入态静默补抓一次自愈；
        // 新快照由 FundHoldingAPI 盖上 ENRICHMENT_VERSION 后恢复正常 TTL。
        if (snapshot.isEmptyArchive && snapshot.etfCode.isBlank() &&
            snapshot.enrichmentVersion < FundHoldingParser.ENRICHMENT_VERSION
        ) {
            return fetchedAt
        }
        // 空档案（档案两表都没回报告期、移动端也没有明细）且**没补到 ETFCODE**：
        // 既没有明细、又无法二次穿透，只能按天重试。按全量口径锁 30 天会把
        // 「这次没取到」固化很久（2026-12-21：真机 7 只一直刷不到即此类）。
        if (snapshot.isEmptyArchive && snapshot.etfCode.isBlank()) {
            // 但若基金投资占比确认是 QDII-FOF（501312 / 501225 / 013402），档案本来就
            // 只有基金投资、没有股票/债券表，不是「没取到」：按 30 天缓存，避免每天
            // 进页面都重新回源一次；底层基金列表另有 QdiiFundHoldingsApi 的 30 天缓存。
            if (snapshot.fundInvestmentPercent >= QDII_FOF_MIN_FUND_INVESTMENT_PERCENT) {
                return fetchedAt + MAX_ARCHIVE_TTL_MS
            }
            return fetchedAt + INCOMPLETE_TTL_MS
        }
        // 有股票行、只是**补不到 ETFCODE** 的低覆盖快照：联接基金自己的前十大只有
        // 0.4%~1.9%，没有目标 ETF 代码就无法二次穿透（`fund_007467` 形态）。按披露周期锁死
        // 会让这只联接整个报告期都显示成「几乎空仓」，所以同样按 24 小时重试；
        // 补到 ETFCODE 的快照不在此列，仍按下面的披露周期。
        if (isFeederCodeMissing(snapshot)) {
            return fetchedAt + INCOMPLETE_TTL_MS
        }
        if (snapshot.source == FundHoldingParser.SOURCE_MOBILE) {
            // 限流回落是临时产物，只留 3 小时；真正的前十大兜底最长 7 天。
            val ttl = if (snapshot.archiveThrottled) {
                THROTTLED_TTL_MS
            } else {
                MOBILE_TOP10_TTL_MS
            }
            return fetchedAt + ttl
        }
        // zqcc 只给前十大债券，不是完整持仓：同样按短 TTL，不按下一份全量报告锁死。
        if (snapshot.source == FundHoldingParser.SOURCE_ARCHIVE_BOND) {
            return fetchedAt + CacheConfig.FUND_HOLDING_TTL_MS
        }
        val reportDate = parseReportDate(snapshot.reportDate)
            ?: return fetchedAt + fallbackMs(snapshot.source)

        val deadline = if (snapshot.source == FundHoldingParser.SOURCE_ARCHIVE_QUARTER) {
            // 季报：下一份季报（三个月后的季末）
            disclosureDeadline(reportDate.plusMonths(3))
        } else {
            // 全量 / 空表：下一份**全量**报告（半年报 ↔ 年报）
            disclosureDeadline(nextFullReportPeriod(reportDate))
        }
        // 截止日当天仍有效，次日 0 点失效；同时受最长 30 天缓存上限约束。
        val disclosureEnd = deadline.plusDays(1).atStartOfDay(ZONE).toInstant().toEpochMilli()
        val maxEnd = fetchedAt + MAX_ARCHIVE_TTL_MS
        // 截止日只用于判「报告期是否已被更新的报告取代」：它晚于抓取时刻时，到了
        // 截止日次日 0 点旧报告期失效；若抓取时它早已过去（数据源仍只给这份旧报告），
        // 直接取 min 会得到早于抓取时刻的失效点、缓存一写入就过期，所以此时仍按
        // 抓取时刻起算 30 天（2026-12-22 真机 005178 等反复回源的根因）。
        return if (disclosureEnd <= fetchedAt) maxEnd else minOf(disclosureEnd, maxEnd)
    }

    /**
     * 「疑似联接、却没补到 `ETFCODE`」：**有股票行**、覆盖率却低到联接基金的区间，
     * 且 `ETFCODE` 为空。这正是 `FundHoldingAPI.withFeederInfo` 补问失败的那批
     * （它只在 `coveragePercent <= LOW_COVERAGE_FEEDER_PROBE` 时才问）。
     *
     * 只认档案来源：移动端前十大（7 天 / 限流回落 3 小时）与 zqcc 债券表（6 小时）本来就不是披露周期，
     * 不在这条里重复降级。
     *
     * 代价：低覆盖的非联接基金也会按 24 小时重试一次。可接受——请求量被 1 次/秒的令牌桶
     * 与单次进入补抓上限封顶，而漏掉一只联接基金会让它在整个报告期里都显示成「几乎空仓」。
     */
    private fun isFeederCodeMissing(snapshot: FundHoldingParser.Snapshot): Boolean {
        if (snapshot.etfCode.isNotBlank()) return false
        if (snapshot.validStocks.isEmpty()) return false
        if (snapshot.coveragePercent > FEEDER_PROBE_COVERAGE_MAX_PERCENT) return false
        return snapshot.source != FundHoldingParser.SOURCE_MOBILE &&
            snapshot.source != FundHoldingParser.SOURCE_ARCHIVE_BOND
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
     * 一季报 4/30、半年报 8/31、三季报 10/31、年报次年 4/30；非季末的月份按所在季度的
     * 截止日兜底，不让脏数据获得超长有效期。
     */
    private fun disclosureDeadline(periodEnd: LocalDate): LocalDate {
        val year = periodEnd.year
        return when {
            periodEnd.monthValue <= 3 -> LocalDate.of(year, 4, 30)
            periodEnd.monthValue <= 6 -> LocalDate.of(year, 8, 31)
            periodEnd.monthValue <= 9 -> LocalDate.of(year, 10, 31)
            else -> LocalDate.of(year + 1, 4, 30)
        }
    }

    private fun fallbackMs(source: String): Long = when (source) {
        FundHoldingParser.SOURCE_ARCHIVE_QUARTER -> FALLBACK_QUARTER_MS
        // 债券（zqcc）也是前十大口径，报告期缺失时按 6 小时，不按全量 7 天。
        FundHoldingParser.SOURCE_ARCHIVE_BOND -> CacheConfig.FUND_HOLDING_TTL_MS
        else -> FALLBACK_FULL_MS
    }
}
