package com.example.stockdiary.data.price

import com.example.stockdiary.common.shouldInvalidateForCloseAnchor
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 价格缓存「收盘后锚点」单测。
 *
 * 修的是：14:59 抓的午间价被当成「今天已经抓过」，16:00 后 TTL=MAX 锁死一整天，
 * 21:30 补偿轮也拿不到收盘价。新口径是「只有今天 15:00 后抓到的价才锁定」。
 */
class PriceCacheCloseAnchorTest {

    private val zone = ZoneId.of("Asia/Shanghai")

    private fun at(date: String, hour: Int, minute: Int): LocalDateTime =
        LocalDate.parse(date).atTime(hour, minute)

    private fun millisAt(date: String, hour: Int, minute: Int): Long =
        at(date, hour, minute).atZone(zone).toInstant().toEpochMilli()

    @Test
    fun `15点前不做收盘锚判定_交给交易时段TTL`() {
        val lunchCache = millisAt("2026-11-30", 11, 40)
        assertFalse(shouldInvalidateForCloseAnchor(lunchCache, at("2026-11-30", 14, 0)))
    }

    @Test
    fun `16点后_午间价必须作废重抓`() {
        val lunchCache = millisAt("2026-11-30", 14, 59)
        assertTrue(shouldInvalidateForCloseAnchor(lunchCache, at("2026-11-30", 16, 0)))
    }

    @Test
    fun `16点后_今天15点后抓到的收盘价锁定`() {
        val closeCache = millisAt("2026-11-30", 15, 0)
        assertFalse(shouldInvalidateForCloseAnchor(closeCache, at("2026-11-30", 16, 0)))
        assertFalse(shouldInvalidateForCloseAnchor(closeCache, at("2026-11-30", 23, 59)))
    }

    @Test
    fun `昨天的收盘价在次日16点后也要重抓`() {
        val yesterdayClose = millisAt("2026-11-29", 15, 30)
        assertTrue(shouldInvalidateForCloseAnchor(yesterdayClose, at("2026-11-30", 16, 0)))
    }

    @Test
    fun `周末不按收盘锚作废`() {
        val fridayClose = millisAt("2026-11-27", 15, 30)
        assertFalse(shouldInvalidateForCloseAnchor(fridayClose, at("2026-11-28", 16, 0)))
        assertFalse(shouldInvalidateForCloseAnchor(fridayClose, at("2026-11-29", 20, 0)))
    }

    @Test
    fun `恰好15点整抓到的价算收盘价`() {
        val exactlyClose = millisAt("2026-11-30", 15, 0)
        assertFalse(shouldInvalidateForCloseAnchor(exactlyClose, at("2026-11-30", 15, 0)))
    }

    // ==================== 体检第 6b 条：非交易日（法定节假日）不按收盘锚作废 ====================

    @Test
    fun `国庆长假里的周四晚_不作废`() {
        // 2026-10-01 是周四（不是周末）且落在国庆休市区间内。缓存是节前最后一个交易日
        // 09-30 15:30 的收盘价 —— 长假里不会有更新行情，按收盘锚作废只会每轮回源一次。
        // 修复前这里裸判周末 → 返回 true，与同文件 stockPriceTtl（非交易日 TTL=MAX）自相矛盾。
        val preHolidayClose = millisAt("2026-09-30", 15, 30)
        assertFalse(shouldInvalidateForCloseAnchor(preHolidayClose, at("2026-10-01", 21, 0)))
        // 长假中段（10-05 周一）同理：同样是「工作日形态的休市日」
        assertFalse(shouldInvalidateForCloseAnchor(preHolidayClose, at("2026-10-05", 21, 0)))
    }

    @Test
    fun `交易日已过收盘_昨天或更早的缓存仍必须作废`() {
        // 2026-12-04 是周五交易日：日历守卫不能把真实交易日的作废口径一起放掉
        val preHolidayClose = millisAt("2026-09-30", 15, 30)
        assertTrue(shouldInvalidateForCloseAnchor(preHolidayClose, at("2026-12-04", 21, 0)))
    }

    @Test
    fun `周六晚仍不作废`() {
        val fridayClose = millisAt("2026-12-04", 15, 30)
        assertFalse(shouldInvalidateForCloseAnchor(fridayClose, at("2026-12-05", 21, 0)))
    }

    @Test
    fun `交易日未到收盘_不作废（边界与修复前一致）`() {
        val preHolidayClose = millisAt("2026-09-30", 15, 30)
        assertFalse(shouldInvalidateForCloseAnchor(preHolidayClose, at("2026-12-04", 14, 0)))
    }
}
