package com.example.stockdiary.data.sync

import com.example.stockdiary.common.MarketClock
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * MarketClock 是写入型/键型日期的唯一时区来源。
 * 这里钉住：区域固定北京时间、收盘判定边界、收盘时刻换算、同日判定不跟随设备时区。
 */
class MarketClockTest {

    @Test
    fun 时区固定北京时间() {
        assertEquals(ZoneId.of("Asia/Shanghai"), MarketClock.zone)
        assertEquals(15, MarketClock.marketCloseTime.hour)
        assertEquals(21, MarketClock.compensationTime.hour)
        assertEquals(30, MarketClock.compensationTime.minute)
    }

    @Test
    fun 十四点五十九分五十九秒不算收盘后() {
        assertFalse(MarketClock.isAfterClose(LocalDateTime.of(2026, 11, 30, 14, 59, 59)))
    }

    @Test
    fun 十五点整算收盘后() {
        assertTrue(MarketClock.isAfterClose(LocalDateTime.of(2026, 11, 30, 15, 0)))
        assertTrue(MarketClock.isAfterClose(LocalDateTime.of(2026, 11, 30, 21, 30)))
    }

    @Test
    fun 收盘时刻按北京时间折算成时间戳() {
        val date = LocalDate.of(2026, 11, 30)
        val expected = LocalDateTime.of(2026, 11, 30, 15, 0)
            .atZone(ZoneId.of("Asia/Shanghai"))
            .toInstant()
            .toEpochMilli()
        assertEquals(expected, MarketClock.closeTimeMillis(date))
    }

    @Test
    fun 同日判定使用北京时间而不是设备时区() {
        val date = LocalDate.of(2026, 11, 30)
        // 北京时间 2026-11-30 23:30 = UTC 15:30，仍是北京的同一天
        val lateNight = LocalDateTime.of(2026, 11, 30, 23, 30)
            .atZone(ZoneId.of("Asia/Shanghai"))
            .toInstant()
            .toEpochMilli()
        assertTrue(MarketClock.isSameDate(lateNight, date))

        // 北京时间 2026-12-01 00:30 = UTC 2026-11-30 16:30，按北京时间已是次日
        val afterMidnight = LocalDateTime.of(2026, 12, 1, 0, 30)
            .atZone(ZoneId.of("Asia/Shanghai"))
            .toInstant()
            .toEpochMilli()
        assertFalse(MarketClock.isSameDate(afterMidnight, date))
        assertTrue(MarketClock.isSameDate(afterMidnight, LocalDate.of(2026, 12, 1)))
    }

    @Test
    fun 非正时间戳不算任何一天() {
        assertFalse(MarketClock.isSameDate(0L, LocalDate.of(1970, 1, 1)))
        assertFalse(MarketClock.isSameDate(-1L, LocalDate.of(1969, 12, 31)))
    }

    @Test
    fun todayKey与today一致() {
        assertEquals(MarketClock.today().toString(), MarketClock.todayKey())
    }
}
