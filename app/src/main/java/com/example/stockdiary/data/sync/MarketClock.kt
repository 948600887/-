package com.example.stockdiary.data.sync

import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId

/**
 * 业务日期时钟：写入型 / 键型日期一律按北京时间（Asia/Shanghai）。
 *
 * ## 为什么不用 `LocalDate.now()`
 *
 * 设备时区可能是 UTC / 纽约等。快照日期、分红缓存键、统计窗口、退市检查日这些
 * **会进库、进缓存键、进统计窗口**的日期如果跟随设备时区，出国或系统时区被改后
 * 同一条数据会漂到前一天/后一天：北京时间 23:30（UTC 15:30）记的账，在 UTC 设备上
 * 会被归到前一天，快照与历史曲线、日历格子全部错位。
 *
 * 这是**刻意的行为变更**：出国或跨零点时按北京时间归属，不跟随设备。
 * 纯展示用的格式化（例如报告生成时间、`yyyy年MM月dd日` 文案）仍可用设备本地时区，
 * 不影响数据归属。
 *
 * 所有判定都是纯函数或只读当前时刻，便于单测注入时间。
 */
object MarketClock {

    /** A 股业务时区：所有「今天 / 收盘 / 补偿」都按它算 */
    val zone: ZoneId = ZoneId.of("Asia/Shanghai")

    /** A 股收盘时刻：15:00 之后抓到的股票价才算当日收盘价 */
    val marketCloseTime: LocalTime = LocalTime.of(15, 0)

    /** 收盘后补偿轮的最早时刻：21:30（股票已收盘、场外基金当日净值也已公布） */
    val compensationTime: LocalTime = LocalTime.of(21, 30)

    /** 当前北京时间 */
    fun now(): LocalDateTime = LocalDateTime.now(zone)

    /** 北京时间的「今天」 */
    fun today(): LocalDate = LocalDate.now(zone)

    /** 北京时间的「今天」字符串（yyyy-MM-dd），用于快照 date / 缓存键 */
    fun todayKey(): String = today().toString()

    /** 指定日期 15:00 的时间戳（北京时间），用于比较快照/价格是否落在收盘后 */
    fun closeTimeMillis(date: LocalDate): Long =
        date.atTime(marketCloseTime).atZone(zone).toInstant().toEpochMilli()

    /** [now] 是否已过（或恰在）当日 15:00 */
    fun isAfterClose(now: LocalDateTime = now()): Boolean =
        !now.toLocalTime().isBefore(marketCloseTime)

    /** 时间戳是否落在北京时间的 [date] 这一天 */
    fun isSameDate(timestampMillis: Long, date: LocalDate): Boolean =
        timestampMillis > 0L &&
            Instant.ofEpochMilli(timestampMillis).atZone(zone).toLocalDate() == date
}
