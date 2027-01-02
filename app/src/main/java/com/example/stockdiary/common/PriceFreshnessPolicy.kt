package com.example.stockdiary.common

import com.example.stockdiary.common.TradingCalendar
import com.example.stockdiary.common.MarketClock
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId

/** 开盘时点：之前按盘前 TTL，之后按交易时段口径。 */
private val MARKET_OPEN_TIME: LocalTime = LocalTime.of(9, 0)

/**
 * 收盘时点：15:00 起即收盘后，不再按 5 分钟过期。
 *
 * 值来自 [MarketClock.marketCloseTime]（收盘时刻的唯一真相源，体检第 5 条）：
 * 本文件保留常量名只是为了不把散落各处的 `MARKET_CLOSE_TIME` 引用全改一遍。
 */
private val MARKET_CLOSE_TIME: LocalTime = MarketClock.marketCloseTime

/** 行情时间口径统一北京时间，不跟随设备时区。 */
private val MARKET_ZONE: ZoneId = MarketClock.zone

/**
 * 价格新鲜度的**唯一口径**：所有取价缓存层都从这里取 TTL / 收盘锚点判定。
 *
 * 只统一「多久算新鲜」，**不合并缓存层**——四层各自的角色与淘汰方式保持原样：
 * - [PriceCacheManager]：磁盘/内存持久价，动态交易时段 TTL + 收盘锚点；
 * - [com.example.stockdiary.network.SinaStockAPI]：最近成功报价的内存镜像，扁平 5 分钟
 *   （仅供缓存统计 / 清理登记，**不作取价命中**，避免 5 分钟旧价被当成功新价写库）；
 * - [com.example.stockdiary.network.UnifiedPriceService]：行情门面 60 秒；
 * - [com.example.stockdiary.network.FundAPI]：基金净值 5 分钟（另含「已是今日净值」复用）。
 *
 * 各层仍自己判断「命中/过期后的动作」，这里只提供时间边界，避免同一个「5 分钟」
 * 在四个文件里各写一份、改一处漏三处。
 *
 * 2026-12-10：动态 TTL 的「今天是不是交易日」收口到 [TradingCalendar]，
 * 本文件不再自带一套「数星期几」的判据。
 * 2027-01-02 起：表外年份（表过期）在**行情刷新侧**仍按「只认周末」保持活跃，
 * 避免 TTL=MAX 永久不刷新；快照落点侧另有保守闸门（表过期不落点，见 TradingCalendar 头注释）。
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

    /**
     * 股票持久价的动态 TTL。
     *
     * 顺序即优先级：非交易日（周末/法定节假日）→ 收盘后 → 开盘后（交易时段）→ 开盘前。
     *
     * 日期只从入参 [now] 取，**不**在内部读 `LocalDate.now()`：调用方（如
     * [PriceCacheManager]）注入时钟，单测才能把节假日/周末/表外年份逐一钉死。
     */
    fun stockPriceTtl(now: LocalDateTime): Long {
        if (!isTradingDay(now.toLocalDate())) return STOCK_WEEKEND_TTL_MS
        val time = now.toLocalTime()
        return when {
            !time.isBefore(MARKET_CLOSE_TIME) -> STOCK_AFTER_CLOSE_TTL_MS
            !time.isBefore(MARKET_OPEN_TIME) -> STOCK_TRADING_TTL_MS
            else -> STOCK_PRE_MARKET_TTL_MS
        }
    }
}

/**
 * 该自然日是否 A 股交易日（**唯一口径**来自 [TradingCalendar]，本文件不再自己数星期几）。
 *
 * 早先 [PriceFreshnessPolicy.stockPriceTtl] 里写的是 `dayOfWeek != 周六 && != 周日`：
 * 法定节假日的白天会被当成交易时段，于是 10-01 这样的日子每 5 分钟白请求一次
 * （违反 AGENTS.md「同一意图只此一处判定」）。2026-12-10 收口到 [TradingCalendar]。
 *
 * **表过期（表外年份）兜底是刻意的**：`TradingCalendar.isTradingDay` 表外一律 false
 * 用于快照侧保守不出点；但 TTL 侧若跟着判休市就会走 MAX TTL 永久不刷新，比多刷几次严重。
 * 所以这里对表外年份（[TradingCalendar.isCalendarExpired] 为 true）显式回落「只认周末」，
 * 让行情保持刷新；快照落点侧会挡住错误点，不会因为多刷几次产出错误数据。
 *
 * 2026-12-14（体检第 6b 条）：[shouldInvalidateForCloseAnchor] 原先自己裸判周末，与
 * [PriceFreshnessPolicy.stockPriceTtl] 的口径在同一个文件里打架（节假日 TTL=MAX 却仍按收盘锚
 * 作废，每轮回源一次）。现在两处都走这一个函数 —— 文件内**只有一个**「今天算不算交易日」。
 */
private fun isTradingDay(date: LocalDate): Boolean =
    if (TradingCalendar.isCalendarExpired(date)) {
        !TradingCalendar.isWeekend(date)
    } else {
        TradingCalendar.isTradingDay(date)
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
 * **非交易日不判定**（周末 / 法定节假日都没有新行情，缓存本就该复用）。
 *
 * 2026-12-14（体检第 6b 条）：这里从前只判周六日，节假日白天会与同文件的
 * [PriceFreshnessPolicy.stockPriceTtl] 互相矛盾 —— 10-01（周四）15:00 后，
 * TTL 走 TradingCalendar 得 `STOCK_WEEKEND_TTL_MS`（永久有效），本函数却因为「不是周末」返回
 * true 把缓存作废，[PriceCacheManager.isCacheValid]（锚点先判）于是每轮回源一次。
 * 现在两处共用文件级的 [isTradingDay]（口径 = [TradingCalendar]），不可能再分叉。
 */
internal fun shouldInvalidateForCloseAnchor(
    cachedTimestampMillis: Long,
    now: LocalDateTime
): Boolean {
    if (!isTradingDay(now.toLocalDate())) return false
    if (now.toLocalTime().isBefore(MARKET_CLOSE_TIME)) return false
    val cached = Instant.ofEpochMilli(cachedTimestampMillis)
        .atZone(MARKET_ZONE)
        .toLocalDateTime()
    val cachedAfterCloseToday = cached.toLocalDate() == now.toLocalDate() &&
        !cached.toLocalTime().isBefore(MARKET_CLOSE_TIME)
    return !cachedAfterCloseToday
}
