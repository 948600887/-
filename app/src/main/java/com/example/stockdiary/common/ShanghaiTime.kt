package com.example.stockdiary.common

import java.time.LocalDate
import java.time.LocalDateTime

/**
 * 北京时间取值与判定的顶层纯函数，从 data.sync/CloseRefreshPolicy.kt 上移。
 *
 * 2027-01-01 起收进 common 包：repository 层（SnapshotRepository / PriceSyncPreferencesManager）
 * 也依赖这两个口径，留在 data.sync 会造成 repository → sync 的反向依赖。
 * 语义与实现一字未改，仍全部派生自 [MarketClock]（Asia/Shanghai），不跟随设备时区。
 */

/** 当前北京时间 */
fun nowShanghai(): LocalDateTime = MarketClock.now()

/** 时间戳是否落在北京时间的 [date] 这一天 */
internal fun isSameShanghaiDate(timestampMillis: Long, date: LocalDate): Boolean =
    MarketClock.isSameDate(timestampMillis, date)
