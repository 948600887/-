package com.example.stockdiary.data.price

import com.example.stockdiary.data.sync.MarketClock
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId

/** 开盘时点：之前按盘前 TTL，之后按交易时段口径。 */
private val MARKET_OPEN_TIME: LocalTime = LocalTime.of(9, 0)

/** 收盘时点：15:00 起即收盘后，不再按 5 分钟过期。 */
private val MARKET_CLOSE_TIME: LocalTime = LocalTime.of(15, 0)

/** 行情时间口径统一北京时间，不跟随设备时区。 */
private val MARKET_ZONE: ZoneId = MarketClock.zone

/**
 * 价格新鲜度的**唯一口径**：所有取价缓存层都从这里取 TTL / 收盘锚点判定。
 *
 * 只统一「多久算新鲜」，**不合并缓存层**——四层各自的角色与淘汰方式保持原样：
 * - [PriceCacheManager]：磁盘/内存持久价，动态交易时段 TTL + 收盘锚点；
 * - [com.example.stockdiary.network.SinaStockAPI]：本轮批量/逐只结果短期复用，扁平 5 分钟；
 * - [com.example.stockdiary.network.UnifiedPriceService]：行情门面 60 秒；
 * - [com.example.stockdiary.network.FundAPI]：基金净值 5 分钟（另含「已是今日净值」复用）。
 *
 * 各层仍自己判断「命中/过期后的动作」，这里只提供时间边界，避免同一个「5 分钟」
 * 在四个文件里各写一份、改一处漏三处。
 */
object PriceFreshnessPolicy {

    /** 交易时段（9:00–14:59）股票持久价 TTL。 */
    const val STOCK_TRADING_TTL_MS = 5 * 60 * 1000L

    /** 开盘前（0–8:59）股票持久价 TTL。 */
    const val STOCK_PRE_MARKET_TTL_MS = 30 * 60 * 1000L

    /** 收盘后（15:00 起）：当天收盘价锁定到次日。 */
    const val STOCK_AFTER_CLOSE_TTL_MS = Long.MAX_VALUE

    /** 周末/节假日：无新行情，缓存永久有效。 */
    const val STOCK_WEEKEND_TTL_MS = Long.MAX_VALUE

    /** 新浪内存价缓存 TTL（扁平 5 分钟，不随交易时段变化）。 */
    const val SINA_MEMORY_TTL_MS = 5 * 60 * 1000L

    /** 行情门面进程内缓存 TTL。 */
    const val QUOTE_FACADE_TTL_MS = 60_000L

    /** 基金净值缓存 TTL。 */
    const val FUND_NAV_TTL_MS = 5 * 60 * 1000L

    private fun isTradingDay(dayOfWeek: DayOfWeek): Boolean =
        dayOfWeek != DayOfWeek.SATURDAY && dayOfWeek != DayOfWeek.SUNDAY

    /**
     * 股票持久价的动态 TTL。
     *
     * 顺序即优先级：周末 → 收盘后 → 开盘后（交易时段）→ 开盘前。
     */
    fun stockPriceTtl(now: LocalDateTime): Long {
        if (!isTradingDay(now.dayOfWeek)) return STOCK_WEEKEND_TTL_MS
        val time = now.toLocalTime()
        return when {
            !time.isBefore(MARKET_CLOSE_TIME) -> STOCK_AFTER_CLOSE_TTL_MS
            !time.isBefore(MARKET_OPEN_TIME) -> STOCK_TRADING_TTL_MS
            else -> STOCK_PRE_MARKET_TTL_MS
        }
    }
}

/**
 * 缓存是否因「收盘后锚点」必须作废。
 *
 * 旧逻辑只比自然日：14:59 抓的午间价也算「今天已经抓过」，16:00 之后 TTL=MAX
 * 把它锁死一整天，19 点/21:30 的轮次都复用午间价。新口径：
 * - 15:00 之前不做收盘锚判定（交给交易时段的 5 分钟 TTL）；
 * - 15:00 之后，只有**今天 15:00 及以后**抓到的价才算收盘价并锁定；
 *   更早（含昨天、今天午间）的一律作废，让 16:00 那轮重新抓。
 *
 * 周末不判定（没有新行情，缓存本就该复用）。
 */
internal fun shouldInvalidateForCloseAnchor(
    cachedTimestampMillis: Long,
    now: LocalDateTime
): Boolean {
    val day = now.dayOfWeek
    if (day == DayOfWeek.SATURDAY || day == DayOfWeek.SUNDAY) return false
    if (now.toLocalTime().isBefore(MARKET_CLOSE_TIME)) return false
    val cached = Instant.ofEpochMilli(cachedTimestampMillis)
        .atZone(MARKET_ZONE)
        .toLocalDateTime()
    val cachedAfterCloseToday = cached.toLocalDate() == now.toLocalDate() &&
        !cached.toLocalTime().isBefore(MARKET_CLOSE_TIME)
    return !cachedAfterCloseToday
}
