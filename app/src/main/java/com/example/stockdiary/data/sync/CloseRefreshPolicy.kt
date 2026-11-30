package com.example.stockdiary.data.sync

import com.example.stockdiary.database.Asset
import com.example.stockdiary.database.AssetType
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId

/**
 * 收盘后刷新与当日快照的共用口径。
 *
 * 所有判定都是纯函数（[now] / 时间戳由调用方注入），JVM 单测可直接钉死边界；
 * 时区统一 [SHANGHAI_ZONE]，不跟随设备时区——出国后 15:00 / 21:30 仍是北京时间。
 */

/** A 股交易时区：所有「收盘 / 净值公布 / 补偿」时刻都按它算 */
internal val SHANGHAI_ZONE: ZoneId = ZoneId.of("Asia/Shanghai")

/** A 股收盘时刻：15:00 之后抓到的股票价才算当日收盘价 */
internal val MARKET_CLOSE_TIME: LocalTime = LocalTime.of(15, 0)

/** 收盘后补偿轮的最早时刻：21:30（此时股票已收盘、场外基金当日净值也已公布） */
internal val CLOSE_COMPENSATION_TIME: LocalTime = LocalTime.of(21, 30)

/**
 * 同一晚补偿轮允许的重试次数（不含首次尝试）。
 *
 * 首次 + 2 次重试 = 最多 3 轮；仍失败就放弃并 WARN，避免基金源限流时整晚反复压天天基金。
 */
internal const val MAX_CLOSE_REFRESH_RETRIES = 2

/** 当前北京时间 */
fun nowShanghai(): LocalDateTime = LocalDateTime.now(SHANGHAI_ZONE)

/** [now] 是否已过（或恰在）当日 15:00 */
fun isAfterMarketClose(now: LocalDateTime = nowShanghai()): Boolean =
    !now.toLocalTime().isBefore(MARKET_CLOSE_TIME)

/** 时间戳是否落在北京时间的 [date] 这一天 */
internal fun isSameShanghaiDate(timestampMillis: Long, date: LocalDate): Boolean =
    timestampMillis > 0L &&
        Instant.ofEpochMilli(timestampMillis).atZone(SHANGHAI_ZONE).toLocalDate() == date

/** 指定日期 15:00 的时间戳（北京时间），用于比较快照/价格是否落在收盘后 */
internal fun closeTimeMillis(date: LocalDate): Long =
    date.atTime(MARKET_CLOSE_TIME).atZone(SHANGHAI_ZONE).toInstant().toEpochMilli()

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
    attemptsToday: Int
): Boolean {
    if (now.toLocalTime().isBefore(CLOSE_COMPENSATION_TIME)) return false
    if (attemptsToday > MAX_CLOSE_REFRESH_RETRIES) return false
    return !isSameShanghaiDate(lastSuccessMillis, now.toLocalDate())
}

/**
 * 组合里是否有「今天 15:00 之后同步到的价格」。
 *
 * 只看有行情的类型（股票 / 基金 / 加密）；存款等静态资产没有价格时间，
 * 不能拿它们的 lastSyncTime（恒 0）把「没刷过价」误判成「已收盘」。
 */
internal fun hasPriceAfterMarketClose(assets: List<Asset>, now: LocalDateTime): Boolean {
    val latest = assets
        .filter { it.type in AssetType.getPriceSyncedTypes() }
        .maxOfOrNull { it.lastSyncTime }
        ?: return false
    return latest >= closeTimeMillis(now.toLocalDate())
}

/**
 * 15:10 每日兜底快照的准入（关闭自动同步用户的唯一每日落点）。
 *
 * - 今天已有 15:00 后的「收盘点」→ 不重复建；
 * - 没有任何非债务持仓 → 不建（与 createSnapshot 同口径）；
 * - 组合里有行情资产，但最新价格时间不在今天 15:00 后 → 不建
 *   （避免把午间价 / 隔夜旧价固化成当日净值）；
 * - 纯存款等静态资产没有「收盘价」概念，按原有行为允许建点。
 */
internal fun shouldCreateCloseFallbackSnapshot(
    assets: List<Asset>,
    closeSnapshotExistsToday: Boolean,
    now: LocalDateTime
): Boolean {
    if (closeSnapshotExistsToday) return false
    val holdings = assets.filter { !it.isDebt }
    if (holdings.isEmpty()) return false
    val hasPriceAssets = holdings.any { it.type in AssetType.getPriceSyncedTypes() }
    if (!hasPriceAssets) return true
    return hasPriceAfterMarketClose(holdings, now)
}

/**
 * 冷启动补今日快照的准入，与 15:10 [com.example.stockdiary.data.sync.SnapshotWorker] 完全同一口径。
 *
 * [isSnapshotGateOpen] 先挡 15:00 前的午间/隔夜价，再由 [shouldCreateCloseFallbackSnapshot]
 * 要求「今天 15:00 之后确实刷到过价」。抽成纯函数是为了让 JVM 单测能直接钉死这条口径：
 * 过去冷启动只问 [shouldCreateAutoSnapshot]（24h 内同步过即放行），关了自动同步的用户
 * 14:00 手动刷价、15:00 后冷启动就会把午间价固化成当日净值，且没有 21:30 补偿链路纠正。
 */
internal fun shouldCreateColdStartSnapshot(
    assets: List<Asset>,
    closeSnapshotExistsToday: Boolean,
    now: LocalDateTime
): Boolean =
    isSnapshotGateOpen(now) && shouldCreateCloseFallbackSnapshot(assets, closeSnapshotExistsToday, now)

/** 冷启动落点层要不要覆盖今日快照的原因（供日志归因与单测，与准入层共用一套口径） */
internal enum class TodaySnapshotReplaceReason {
    /** 覆盖/补建今日一条（昨日点只补今天，绝不逐日回填） */
    REPLACE,
    /** 今日快照是手动修正点：覆盖会清掉修正，必须保留 */
    KEEP_MANUAL_ADJUSTMENT,
    /** 今日已有 15:00 后的收盘点：不重复覆盖 */
    KEEP_CLOSE_SNAPSHOT,
    /** 最新快照日期在未来：不猜、不覆盖 */
    KEEP_FUTURE_DATE
}

/**
 * 今日快照覆盖决策的原因（纯判定，[isManualAdjusted] 由调用方从轻量存储取值）。
 *
 * 准入层 [shouldCreateColdStartSnapshot] 已判定「今天 15:00 后确实刷到过价」，且把
 * 今日午间价点当作「尚未有收盘点」放行；落点层必须同样允许同日覆盖，否则午间价点
 * 会全天留在历史页——关闭自动同步的用户没有 21:30 补偿链路纠正。
 *
 * 手动修正优先级最高：`AssetRepository.createSnapshot` 会清掉该日手动修正标记，
 * 一旦覆盖，用户刚改过的金额会被机器重算值顶掉且无法恢复。
 */
internal fun todaySnapshotReplaceReason(
    latestDate: LocalDate,
    today: LocalDate,
    closeSnapshotExistsToday: Boolean,
    isManualAdjusted: Boolean
): TodaySnapshotReplaceReason = when {
    isManualAdjusted -> TodaySnapshotReplaceReason.KEEP_MANUAL_ADJUSTMENT
    latestDate.isAfter(today) -> TodaySnapshotReplaceReason.KEEP_FUTURE_DATE
    latestDate == today && closeSnapshotExistsToday -> TodaySnapshotReplaceReason.KEEP_CLOSE_SNAPSHOT
    else -> TodaySnapshotReplaceReason.REPLACE
}

/** 是否覆盖/补建今日一条（原因见 [todaySnapshotReplaceReason]） */
internal fun shouldReplaceStaleTodaySnapshot(
    latestDate: LocalDate,
    today: LocalDate,
    closeSnapshotExistsToday: Boolean,
    isManualAdjusted: Boolean
): Boolean = todaySnapshotReplaceReason(
    latestDate,
    today,
    closeSnapshotExistsToday,
    isManualAdjusted
) == TodaySnapshotReplaceReason.REPLACE
