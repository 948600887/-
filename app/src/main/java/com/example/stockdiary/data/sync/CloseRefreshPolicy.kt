package com.example.stockdiary.data.sync

import com.example.stockdiary.common.MarketClock
import com.example.stockdiary.common.TradingCalendar
import com.example.stockdiary.common.isSameShanghaiDate
import com.example.stockdiary.common.nowShanghai
import com.example.stockdiary.data.contract.SyncStrategy
import com.example.stockdiary.database.Asset
import com.example.stockdiary.database.AssetSnapshot
import com.example.stockdiary.utils.StockCodeManager
import java.time.Duration
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId

/**
 * 收盘后刷新与当日快照的共用口径。
 *
 * 所有判定都是纯函数（[now] / 时间戳由调用方注入），JVM 单测可直接钉死边界；
 * 时区统一走 [MarketClock]（Asia/Shanghai），不跟随设备时区——出国后 15:00 / 21:30
 * 仍是北京时间。
 */

/** A 股交易时区：所有「收盘 / 净值公布 / 补偿」时刻都按它算 */
internal val SHANGHAI_ZONE: ZoneId = MarketClock.zone

/** A 股收盘时刻：15:00 之后抓到的股票价才算当日收盘价 */
internal val MARKET_CLOSE_TIME: LocalTime = MarketClock.marketCloseTime

/** 收盘后补偿轮的最早时刻：21:30（此时股票已收盘、场外基金当日净值也已公布） */
internal val CLOSE_COMPENSATION_TIME: LocalTime = MarketClock.compensationTime

/**
 * 同一晚补偿轮允许的重试次数（不含首次尝试）。
 *
 * 首次 + 2 次重试 = 最多 3 轮；仍失败就放弃并 WARN，避免基金源限流时整晚反复压天天基金。
 */
internal const val MAX_CLOSE_REFRESH_RETRIES = 2

/**
 * 把一个**北京时间语义**的 [LocalDateTime] 转成毫秒时间戳（按 [SHANGHAI_ZONE]，不看设备时区）。
 *
 * 为什么单独抽出来：12-31 修 P2-05 时，Worker 里两处「补偿完成时刻」必须写**轮次开头那个
 * `now`** 的毫秒值，而不是 `System.currentTimeMillis()`（收尾那一刻）。裸写
 * `now.atZone(MarketClock.zone).toInstant().toEpochMilli()` 在多个文件里各写一遍既容易
 * 写成 `ZoneId.systemDefault()`，也没法在纯函数单测里断言——在这里收一份。
 */
internal fun LocalDateTime.toEpochMillis(): Long =
    atZone(SHANGHAI_ZONE).toInstant().toEpochMilli()

/** [now] 是否已过（或恰在）当日 15:00 */
fun isAfterMarketClose(now: LocalDateTime = nowShanghai()): Boolean =
    MarketClock.isAfterClose(now)

/** 指定日期 15:00 的时间戳（北京时间），用于比较快照/价格是否落在收盘后 */
internal fun closeTimeMillis(date: LocalDate): Long = MarketClock.closeTimeMillis(date)

/**
 * 非交易日的「最近一个交易日」：从 [date] 前一天往回找，最多 [maxLookbackDays] 天。
 *
 * 用于把非交易日的「刷过价」收紧成「至少是最近交易日的价」：长假/长期不打开 App 时，
 * 只要求 `lastSyncTime > 0` 会让几个月前的旧价每天造一个等值快照点。
 * 找不到（日历异常）返回 null，调用方回落到旧的宽松口径。
 *
 * 实现已上移到 [TradingCalendar.previousTradingDay]：network 层（`FundAPI` 的持久化净值复用）
 * 也要同一份「上一交易日」口径，而 `data.sync` 依赖 `network`，反向 import 会成环。
 * 这里只做转发，签名与语义保持不变，既有调用方零改动。
 * 表外年份（表过期）上游直接返回 null，调用方必须按保守口径处理（不猜日期）。
 */
internal fun previousTradingDay(
    date: LocalDate,
    maxLookbackDays: Int = TradingCalendar.DEFAULT_PREVIOUS_LOOKBACK_DAYS
): LocalDate? = TradingCalendar.previousTradingDay(date, maxLookbackDays)

/**
 * 这一轮该不该做收盘后补偿。
 *
 * - 21:30 之前一律不补偿（股票未收盘、基金净值未公布）；
 * - 今晚已经尝试过 [MAX_CLOSE_REFRESH_RETRIES] 次以上 → 放弃，不再压源；
 * - 今天已经成功补偿过（[lastSuccessMillis] 是北京时间今天）→ 不重复。
 *
 * @param attemptsToday 今晚已完成的补偿尝试次数（日期不同由调用方归零）
 */
internal fun shouldAttemptCloseRefresh(
    now: LocalDateTime,
    lastSuccessMillis: Long,
    attemptsToday: Int,
    isTradingDay: Boolean = TradingCalendar.isTradingDay(now)
): Boolean {
    // 周末/节假日 21:30 不该 force 刷 110 只基金：快照闸门本来也会挡住，
    // 白刷只会增加 514 风险。交易日判断放在最前，先于时间窗。
    if (!isTradingDay) return false
    if (now.toLocalTime().isBefore(CLOSE_COMPENSATION_TIME)) return false
    if (attemptsToday > MAX_CLOSE_REFRESH_RETRIES) return false
    return !isSameShanghaiDate(lastSuccessMillis, now.toLocalDate())
}

/**
 * 普通轮续期时，是否要把下一次唤醒从 4 小时档提前到 21:30（收盘补偿时刻）。
 *
 * 为什么需要：非交易时段周期是 4 小时，若最后一轮恰好落在 20:00 左右，下一次唤醒就是
 * 次日 00:00 —— 21:30 补偿窗口被整个跳过，当天永远不会有收盘快照。这个判定只影响
 * 「下一轮何时醒」，不改变任何取价/落库口径；21:30 之后仍由 [shouldAttemptCloseRefresh] 决定是否补偿。
 *
 * 窗口取 [MARKET_CLOSE_TIME]（15:00）到 [CLOSE_COMPENSATION_TIME]（21:30）：
 * - 15:00 前不介入，白天仍按原周期跑（分红提醒等依赖这些轮次）；
 * - 21:30 后不介入，本轮已经在补偿判断范围内，按原周期续期即可；
 * - 今天已成功补偿过 → 不介入，避免多醒一轮。
 */
internal fun shouldPreScheduleCloseCompensation(
    now: LocalDateTime,
    lastSuccessMillis: Long,
    isTradingDay: Boolean = TradingCalendar.isTradingDay(now)
): Boolean {
    // 非交易日不预排：否则周末 21:30 会白醒一轮 force 刷新。
    if (!isTradingDay) return false
    val time = now.toLocalTime()
    if (time.isBefore(MARKET_CLOSE_TIME)) return false
    if (!time.isBefore(CLOSE_COMPENSATION_TIME)) return false
    return !isSameShanghaiDate(lastSuccessMillis, now.toLocalDate())
}

/**
 * 普通轮续期时，**调度器**要不要把下一轮提前到 21:30。
 *
 * 只比 [shouldPreScheduleCloseCompensation] 多一件事：这一刻是不是「立即先跑一次」的
 * 那类调度。两者分开是因为语义不同——那个函数回答「今晚还该不该补」，这个回答
 * 「这次调度要不要改初始延迟」。
 *
 * ## [intradaySyncActive] 为什么**不参与**判定（这是本函数的全部理由）
 *
 * 它曾经是前置条件（`!intradaySyncActive && …`），**是错的**：
 * `SyncStrategy.getCurrentSyncIntervalMillis` 只在「交易时段 **且** 盘中同步开着」时给
 * 15 分钟档，非交易时段**永远**是 4 小时档，与这个开关无关。所以那个条件排除掉的
 * 恰恰是「开着盘中同步」的用户——他们 19:07 那轮之后直接跳到 23:07，21:30 的补偿窗口
 * 被整个跳过，当晚基金净值（20:00 后公布）永远进不来。用户实测：21:33 看到的净资产，
 * 手动刷新后少了 ¥382.66。
 *
 * 15:00 前的白天轮次由 [shouldPreScheduleCloseCompensation] 自己挡住
 * （`time.isBefore(15:00)` 直接 return false），所以去掉开关条件不会让白天误介入。
 *
 * 参数**刻意保留但不使用**：它是本 bug 的回归点，删掉就再也测不到「开不开盘中同步，
 * 结论都一样」这条不变式（见 `CloseRefreshPolicyTest` 里那组用例）。
 *
 * @param lastCloseRefreshMillis 上一次**成功**收盘补偿的时间戳（0 = 从未成功过）
 */
@Suppress("UNUSED_PARAMETER")
internal fun shouldPreScheduleForCompensation(
    now: LocalDateTime,
    lastCloseRefreshMillis: Long,
    intradaySyncActive: Boolean,
    runImmediately: Boolean,
    isTradingDay: Boolean = TradingCalendar.isTradingDay(now)
): Boolean {
    // 「立即先跑一次」的调度不需要改初始延迟（它本来就用 0 延迟），也不该被预排覆盖
    if (runImmediately) return false
    return shouldPreScheduleCloseCompensation(now, lastCloseRefreshMillis, isTradingDay)
}

/**
 * **调度器视角**的「今晚还有没有一笔没收尾的收盘补偿」判定（P2-03）。
 *
 * 与 [shouldAttemptCloseRefresh] 同一口径（交易日 && 已过 21:30 && 尝试次数未耗尽 &&
 * 今天还没成功补偿过），差别只在**问的人不同**：
 * - [shouldAttemptCloseRefresh]：Worker 这一轮要不要按补偿轮跑；
 * - 本函数：[PriceSyncScheduler.scheduleSmartSync] 在 `runImmediately=false` 续期时，
 *   要不要保住 15 分钟档，而不是按 4 小时周期把 21:30 补偿/重试顶掉。
 *
 * ## 为什么必须与 Worker 同一口径（现场）
 *
 * 21:30 补偿失败 → `scheduleCloseRefreshRetry` 以**同一个 unique name** 排 15 分钟周期；
 * 21:33 用户冷启动 App → `scheduleSmartSync(runImmediately=false)`，此时已过 21:30，
 * [shouldPreScheduleForCompensation] 只认 15:00~21:30 窗口 → 不预排 → 初始延迟 4 小时，
 * `ExistingPeriodicWorkPolicy.UPDATE` 把 15 分钟重试直接顶掉。当晚后续补偿全部取消，
 * 用户拿了一晚上 T-1 净值。
 *
 * 判定直接委托 [shouldAttemptCloseRefresh]（不在两边各写一遍条件）：**只要 Worker 还会
 * 尝试补偿，调度器就必须给 15 分钟档**；两边一旦漂移，要么整晚白醒，要么把重试顶掉。
 *
 * @param attemptsToday 今晚已完成的补偿尝试次数（日期不同由调用方归零）
 */
internal fun shouldScheduleCloseRefreshRetry(
    now: LocalDateTime,
    lastSuccessMillis: Long,
    attemptsToday: Int,
    isTradingDay: Boolean = TradingCalendar.isTradingDay(now)
): Boolean = shouldAttemptCloseRefresh(now, lastSuccessMillis, attemptsToday, isTradingDay)

/**
 * [PriceSyncScheduler.scheduleSmartSync] 的**纯**调度决策（抽出来是为了能钉死边界，
 * 真实调度要 Context / WorkManager，JVM 单测碰不到）。
 *
 * @param intervalMinutes 周期任务的间隔（分钟），下限 [SyncStrategy.MIN_SYNC_INTERVAL_MINUTES]
 * @param initialDelayMillis 首次触发前的延迟（毫秒）
 * @param preScheduled 是否「提前到 21:30 收盘补偿」的预排档（15:00~21:30 未补偿）
 * @param retryWindow 是否「收盘补偿重试窗口」档（P2-03：已过 21:30、今晚补偿未完成、
 *   尝试次数未耗尽 → 必须保 15 分钟档，不能被 4 小时周期顶掉）
 */
internal data class SyncScheduleDecision(
    val intervalMinutes: Long,
    val initialDelayMillis: Long,
    val preScheduled: Boolean,
    val retryWindow: Boolean
)

/**
 * 算出「下一轮何时醒、按多长周期跑」。
 *
 * 三档优先级：
 * 1. `runImmediately=true`（冷启动 / 用户刚打开开关）：延迟 0，按当前交易时段选间隔；
 * 2. [preScheduled]：首轮提前到 21:30，间隔仍按当前档；
 * 3. [shouldScheduleCloseRefreshRetry]：**收盘补偿重试窗口**——间隔与首轮延迟都取
 *    [SyncStrategy.MIN_SYNC_INTERVAL_MINUTES]（与 `scheduleCloseRefreshRetry` 同款），
 *    否则 4 小时周期会把 15 分钟重试顶掉（P2-03 现场）。
 */
internal fun planPeriodicSyncSchedule(
    now: LocalDateTime,
    runImmediately: Boolean,
    inTrading: Boolean,
    intradaySyncActive: Boolean,
    lastCloseRefreshMillis: Long,
    closeRefreshAttemptsToday: Int,
    isTradingDay: Boolean = TradingCalendar.isTradingDay(now)
): SyncScheduleDecision {
    val baseIntervalMillis = SyncStrategy.getCurrentSyncIntervalMillis(inTrading, intradaySyncActive)
    val preScheduled = shouldPreScheduleForCompensation(
        now = now,
        lastCloseRefreshMillis = lastCloseRefreshMillis,
        intradaySyncActive = intradaySyncActive,
        runImmediately = runImmediately,
        isTradingDay = isTradingDay
    )
    // 只有「续期」（runImmediately=false）才会撞上 21:33 冷启动那个场景；
    // 「立即先跑一次」本来延迟就是 0，不需要改档，也不该被重试窗口覆盖。
    val retryWindow = !runImmediately && !preScheduled && shouldScheduleCloseRefreshRetry(
        now = now,
        lastSuccessMillis = lastCloseRefreshMillis,
        attemptsToday = closeRefreshAttemptsToday,
        isTradingDay = isTradingDay
    )
    val retryIntervalMillis = SyncStrategy.MIN_SYNC_INTERVAL_MINUTES * 60_000L
    val intervalMillis = if (retryWindow) retryIntervalMillis else baseIntervalMillis
    val initialDelayMillis = when {
        preScheduled -> millisUntilCompensation(now).coerceIn(1_000L, baseIntervalMillis)
        retryWindow -> retryIntervalMillis
        else -> baseIntervalMillis
    }
    // 下限复用 SyncStrategy 的单一真相源，避免在此处再硬编码「15」分钟
    val intervalMinutes = (intervalMillis / 60_000)
        .coerceAtLeast(SyncStrategy.MIN_SYNC_INTERVAL_MINUTES.toLong())
    return SyncScheduleDecision(
        intervalMinutes = intervalMinutes,
        initialDelayMillis = initialDelayMillis,
        preScheduled = preScheduled,
        retryWindow = retryWindow
    )
}

/** 距当晚 21:30 补偿时刻还有多少毫秒；已过该时刻返回 0 */
internal fun millisUntilCompensation(now: LocalDateTime): Long =
    Duration.between(now, now.toLocalDate().atTime(CLOSE_COMPENSATION_TIME))
        .toMillis()
        .coerceAtLeast(0L)

/**
 * 组合里是否有「可用于今日快照的价」。
 *
 * **交易日**沿用原有收盘新鲜度口径，判据优先用行情 as-of 日期（股票报价日 /
 * 基金 navDate），没有才回落 `lastSyncTime`：
 * - as-of 是今天 → 今天确实有收盘价；
 * - as-of 是更早的日期 → 源延迟公布或隔夜旧价，不能给今天造点；
 * - as-of 缺失（旧数据、加密、退市兜底）→ 沿用 `lastSyncTime >= 今天 15:00`。
 *
 * **非交易日**（周末/节假日）放宽：A 股与场外基金本来就没有当日行情，as-of 永远
 * 停在上一个交易日，照搬交易日的 `asOf == today` 会让周末永远落不了点。用户已拍板
 * 周末按同一规则留快照，但要求 as-of **不早于最近一个交易日**（[previousTradingDay]），
 * 避免长假/长期不打开 App 时把几个月前的旧价当成当日行情每天造等值点。
 * as-of 缺失或美股（报价日按美东交易日）回落 `lastSyncTime >= 最近交易日 15:00`。
 * 从未同步过的资产仍不能造点。
 *
 * 美股例外：报价日按美东交易日，与「北京时间的今天」不是同一口径，等值比较会把
 * 正常的隔夜报价判成陈旧，因此交易日里美股一律回落 `lastSyncTime`。
 *
 * 只看有行情的类型（股票 / 基金 / 加密）；存款等静态资产没有价格时间，
 * 不能拿它们的 lastSyncTime（恒 0）把「没刷过价」误判成「已收盘」。
 *
 * **表过期（表外年份）保守兜底**：直接返回 false（不落点）。`previousTradingDay` 表外返回
 * null 时也按 false 处理，不再回落到宽松的 `lastSyncTime > 0`——宁可不出点，也不拿几个月前
 * 的旧价造等值假点。
 *
 * @param quoteAsOfDates symbol → yyyy-MM-dd，来自 [com.example.stockdiary.data.prefs.QuoteAsOfStore]
 * @param isTradingDay 可注入的交易日判定（纯函数测试可钉死周末/交易日两条分支）
 */
internal fun hasPriceAfterMarketClose(
    assets: List<Asset>,
    now: LocalDateTime,
    quoteAsOfDates: Map<String, String> = emptyMap(),
    isTradingDay: Boolean = TradingCalendar.isTradingDay(now)
): Boolean {
    if (TradingCalendar.isCalendarExpired(now.toLocalDate())) return false
    val todayKey = now.toLocalDate().toString()
    val closeMillis = closeTimeMillis(now.toLocalDate())
    return assets
        .filter { it.type.isPriceSynced }
        .any { asset ->
            if (!isTradingDay) {
                // 周末/节假日没有当日 as-of，但至少要拿到「最近一个交易日」的价：
                // 长假/长期不同步时，几个月前的旧价不能继续造点。15:00 门槛由
                // isSnapshotGateOpen 另行把守。
                val lastTradingDay = previousTradingDay(now.toLocalDate())
                if (lastTradingDay == null) {
                    // 日历异常/表过期找不到上一交易日：保守判定没有可用收盘价，
                    // 不再用 lastSyncTime > 0 的宽松 fallback 造点。
                    false
                } else {
                    val asOf = asset.symbol?.let { quoteAsOfDates[it] }
                    if (!asOf.isNullOrBlank() && !StockCodeManager.isUsSymbol(asset.symbol)) {
                        // yyyy-MM-dd 可直接按字典序比较
                        asOf >= lastTradingDay.toString()
                    } else {
                        asset.lastSyncTime >= closeTimeMillis(lastTradingDay)
                    }
                }
            } else {
                val asOf = asset.symbol?.let { quoteAsOfDates[it] }
                if (asOf.isNullOrBlank() || StockCodeManager.isUsSymbol(asset.symbol)) {
                    asset.lastSyncTime >= closeMillis
                } else {
                    asOf == todayKey
                }
            }
        }
}

/**
 * 15:10 每日兜底快照的准入（关闭自动同步用户的唯一每日落点）。
 *
 * - 今天已有 15:00 后的「收盘点」→ 不重复建；
 * - 没有任何非债务持仓 → 不建（与 createSnapshot 同口径）；
 * - 组合里有行情资产但从未同步过价 → 不建（没有可固化的价格）；
 *   交易日还要求 as-of 是今天（避免午间价 / 隔夜旧价）；非交易日按用户拍板放宽为
 *   「刷过价即可」，周末落的是上一个交易日的价，等值点属已接受的取舍；
 * - 纯存款等静态资产没有「收盘价」概念，按原有行为允许建点。
 */
internal fun shouldCreateCloseFallbackSnapshot(
    assets: List<Asset>,
    closeSnapshotExistsToday: Boolean,
    now: LocalDateTime,
    quoteAsOfDates: Map<String, String> = emptyMap()
): Boolean {
    // 表过期保守兜底：宁可当天不出点，也不拿未知日期的旧价造点（含纯存款组合）。
    if (TradingCalendar.isCalendarExpired(now.toLocalDate())) return false
    if (closeSnapshotExistsToday) return false
    val holdings = assets.filter { !it.isDebt }
    if (holdings.isEmpty()) return false
    val hasPriceAssets = holdings.any { it.type.isPriceSynced }
    if (!hasPriceAssets) return true
    return hasPriceAfterMarketClose(holdings, now, quoteAsOfDates)
}

/**
 * 冷启动补今日快照的准入，与 15:10 [com.example.stockdiary.data.sync.SnapshotWorker] 完全同一口径。
 *
 * [isSnapshotGateOpen] 只挡 15:00 前的午间/隔夜价（周末与交易日同一规则），再由
 * [shouldCreateCloseFallbackSnapshot] 要求「有可用价」：交易日要求 as-of 为今天，
 * 非交易日只要求确实刷过价。抽成纯函数是为了让 JVM 单测能直接钉死这条口径：
 * 过去冷启动只问 [shouldCreateAutoSnapshot]（24h 内同步过即放行），关了自动同步的用户
 * 14:00 手动刷价、15:00 后冷启动就会把午间价固化成当日净值，且没有 21:30 补偿链路纠正。
 */
internal fun shouldCreateColdStartSnapshot(
    assets: List<Asset>,
    closeSnapshotExistsToday: Boolean,
    now: LocalDateTime,
    quoteAsOfDates: Map<String, String> = emptyMap()
): Boolean =
    coldStartSnapshotSkipReason(assets, closeSnapshotExistsToday, now, quoteAsOfDates) ==
        ColdStartSnapshotSkipReason.NONE

/**
 * 冷启动/21:40 兜底快照被跳过的**互斥**具体原因。
 *
 * 从前 [shouldCreateColdStartSnapshot] 只返回布尔，Worker 只能把「未到 15:00 / 没有已同步
 * 行情价 / 今天已有收盘点」三件事合并成一句日志，排障时分不清到底是闸门没开还是价格没到。
 * 这里把判据拆成有优先级的单一原因（第一个不满足的条件），返回值与布尔判据严格同源：
 * `shouldCreateColdStartSnapshot == (reason == NONE)`。
 *
 * 优先级：15:00 闸门 → 今日收盘点 → 无持仓 → 有行情资产但没有达到收盘口径的价格。
 */
internal fun coldStartSnapshotSkipReason(
    assets: List<Asset>,
    closeSnapshotExistsToday: Boolean,
    now: LocalDateTime,
    quoteAsOfDates: Map<String, String> = emptyMap()
): ColdStartSnapshotSkipReason {
    // 表过期优先归因为 CALENDAR_EXPIRED：不论时刻/持仓都不落点（保守兜底）。
    if (TradingCalendar.isCalendarExpired(now.toLocalDate())) {
        return ColdStartSnapshotSkipReason.CALENDAR_EXPIRED
    }
    if (!isSnapshotGateOpen(now)) return ColdStartSnapshotSkipReason.BEFORE_CLOSE_GATE
    if (closeSnapshotExistsToday) return ColdStartSnapshotSkipReason.CLOSE_SNAPSHOT_EXISTS
    val holdings = assets.filter { !it.isDebt }
    if (holdings.isEmpty()) return ColdStartSnapshotSkipReason.NO_HOLDINGS
    val hasPriceAssets = holdings.any { it.type.isPriceSynced }
    if (!hasPriceAssets) return ColdStartSnapshotSkipReason.NONE
    return if (hasPriceAfterMarketClose(holdings, now, quoteAsOfDates)) {
        ColdStartSnapshotSkipReason.NONE
    } else {
        ColdStartSnapshotSkipReason.NO_QUOTE_AT_CLOSE
    }
}

/** [coldStartSnapshotSkipReason] 的互斥结果；[NONE] 表示允许落点。 */
internal enum class ColdStartSnapshotSkipReason {
    /** 允许落点。 */
    NONE,

    /** 交易日历内置表未覆盖当前年份（表过期）：保守不落点，宁可不出点也不造错误点。 */
    CALENDAR_EXPIRED,

    /** 北京时间还没到 15:00，午间价/隔夜价不能当收盘点。 */
    BEFORE_CLOSE_GATE,

    /** 今天已经有 15:00 后的收盘点，不重复覆盖。 */
    CLOSE_SNAPSHOT_EXISTS,

    /** 组合里没有非债务持仓。 */
    NO_HOLDINGS,

    /** 有行情资产，但没有达到收盘口径的已同步价（从未同步 / as-of 不是今天）。 */
    NO_QUOTE_AT_CLOSE
}

/** 跳过原因的排障文案（与枚举一一对应，保证日志只说一个原因）。 */
internal fun describeColdStartSnapshotSkip(reason: ColdStartSnapshotSkipReason): String = when (reason) {
    ColdStartSnapshotSkipReason.NONE -> "允许落点"
    ColdStartSnapshotSkipReason.CALENDAR_EXPIRED -> "交易日历内置表未覆盖当前年份（表过期，保守不落点）"
    ColdStartSnapshotSkipReason.BEFORE_CLOSE_GATE -> "未到 15:00（北京时间）"
    ColdStartSnapshotSkipReason.CLOSE_SNAPSHOT_EXISTS -> "今天已有 15:00 后的收盘点"
    ColdStartSnapshotSkipReason.NO_HOLDINGS -> "组合里没有非债务持仓"
    ColdStartSnapshotSkipReason.NO_QUOTE_AT_CLOSE -> "组合里有行情资产，但没有达到收盘口径的已同步行情价"
}

/**
 * 「今天是否已有真正的收盘点」的**唯一**判据（H2 收口）。
 *
 * 三个条件缺一不可：日期是今天、timestamp 已过当日 15:00、**且这一行不是保底点**。
 *
 * 为什么必须排除保底点：保底点是 21:40 之后「当天零点」时用当时可用数据强补的，
 * 它的 timestamp 同样 ≥ 15:00，若按时间戳判就会被当成收盘点，于是真正的收盘数据
 * （21:30 补偿、次日冷启动补刷）再也覆盖不进来——当天永久停在保底点那次快照上。
 * 保底点身份由 [com.example.stockdiary.data.prefs.SnapshotFloorPointStore] 记录，
 * 任何后续写入都会清掉标记，所以这里读到的集合就是「当前哪几行是保底点」。
 *
 * 调用方：`SnapshotWorker` 的 21:40 兜底、`StartupOrchestrator` 的冷启动补点。
 * 两处都把这个结果传给 [coldStartSnapshotSkipReason] / [todaySnapshotReplaceReason]，
 * 不要再各自重写一遍时间戳判断（此前就有两份，H2 就是两份漂移出来的）。
 */
internal fun isClosePointSnapshot(
    snapshot: AssetSnapshot?,
    today: LocalDate,
    floorPointDates: Set<String>
): Boolean {
    if (snapshot == null) return false
    val todayKey = today.toString()
    return snapshot.date == todayKey &&
        snapshot.timestamp >= closeTimeMillis(today) &&
        todayKey !in floorPointDates
}

/** 冷启动落点层要不要覆盖今日快照的原因（供日志归因与单测，与准入层共用一套口径） */internal enum class TodaySnapshotReplaceReason {
    /** 覆盖/补建今日一条（昨日点只补今天，绝不逐日回填） */
    REPLACE,
    /** 今日已有 15:00 后的收盘点：不重复覆盖 */
    KEEP_CLOSE_SNAPSHOT,
    /** 最新快照日期在未来：不猜、不覆盖 */
    KEEP_FUTURE_DATE
}

/**
 * 今日快照覆盖决策的原因（纯判定）。
 *
 * 准入层 [shouldCreateColdStartSnapshot] 已判定「今天 15:00 后确实刷到过价」，且把
 * 今日午间价点当作「尚未有收盘点」放行；落点层必须同样允许同日覆盖，否则午间价点
 * 会全天留在历史页——关闭自动同步的用户没有 21:30 补偿链路纠正。
 *
 * 2026-12-19 用户裁决取消了「手动修正优先」：手改只记当时的金额，刷新按用户当前份额 ×
 * 刷新价重算并覆盖，所以这里不再有 [KEEP_MANUAL_ADJUSTMENT] 分支。
 */
internal fun todaySnapshotReplaceReason(
    latestDate: LocalDate,
    today: LocalDate,
    closeSnapshotExistsToday: Boolean
): TodaySnapshotReplaceReason = when {
    latestDate.isAfter(today) -> TodaySnapshotReplaceReason.KEEP_FUTURE_DATE
    latestDate == today && closeSnapshotExistsToday -> TodaySnapshotReplaceReason.KEEP_CLOSE_SNAPSHOT
    else -> TodaySnapshotReplaceReason.REPLACE
}

/** 是否覆盖/补建今日一条（原因见 [todaySnapshotReplaceReason]） */
internal fun shouldReplaceStaleTodaySnapshot(
    latestDate: LocalDate,
    today: LocalDate,
    closeSnapshotExistsToday: Boolean
): Boolean = todaySnapshotReplaceReason(
    latestDate,
    today,
    closeSnapshotExistsToday
) == TodaySnapshotReplaceReason.REPLACE
