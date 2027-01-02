package com.example.stockdiary.data.contract

import java.time.LocalDateTime
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [SyncStrategy.isInTradingHours] 的交易日守卫（体检第 6a 条）。
 *
 * 从前它只判周六日：法定节假日白天（如国庆 10-01 周四 10:00）也算「交易时段」，
 * [com.example.stockdiary.data.sync.PriceSyncWorker] 于是按 15 分钟档空转一整天
 * （那一天 A 股根本没有行情），[com.example.stockdiary.data.sync.PriceSyncScheduler]
 * 也按盘中频率排下一轮。守卫交给 [com.example.stockdiary.common.TradingCalendar]。
 *
 * 日期全部取自内置休市表，纯函数不碰时钟。
 */
class SyncStrategyTradingHoursTest {

    private fun at(text: String): LocalDateTime = LocalDateTime.parse(text)

    @Test
    fun `国庆长假白天_不是交易时段`() {
        // 2026-10-01 是周四（不是周末），落在国庆休市区间 10-01~10-07 内
        assertFalse(SyncStrategy.isInTradingHours(at("2026-10-01T10:00")))
        // 长假中间的周一 10-05 同样是工作日形态的休市日
        assertFalse(SyncStrategy.isInTradingHours(at("2026-10-05T14:00")))
    }

    @Test
    fun `节后首个交易日白天_仍是交易时段`() {
        // 2026-10-08 周四，国庆后开市首日：守卫不能把真实交易日一起挡掉
        assertTrue(SyncStrategy.isInTradingHours(at("2026-10-08T10:00")))
        assertTrue(SyncStrategy.isInTradingHours(at("2026-10-08T14:00")))
    }

    @Test
    fun `周末_即使落在盘中时段也不是交易时段`() {
        assertFalse(SyncStrategy.isInTradingHours(at("2026-10-17T10:00"))) // 周六
        assertFalse(SyncStrategy.isInTradingHours(at("2026-10-18T14:00"))) // 周日
    }

    @Test
    fun `交易日午间休市_仍不是交易时段`() {
        // 交易时段的时间窗口径不受本次改动影响：11:30 后、13:00 前为空档
        assertFalse(SyncStrategy.isInTradingHours(at("2026-10-14T12:00")))
        assertTrue(SyncStrategy.isInTradingHours(at("2026-10-14T11:30")))
        assertTrue(SyncStrategy.isInTradingHours(at("2026-10-14T13:00")))
    }

    @Test
    fun `表外年份_保守视为非交易时段_不按盘中档空转`() {
        // 2030 不在内置表内：表过期保守返回 false（不猜交易日），退回非交易时段 4 小时档
        assertFalse(SyncStrategy.isInTradingHours(at("2030-01-02T10:00")))
        assertFalse(SyncStrategy.isInTradingHours(at("2030-01-02T12:00")))
        assertFalse(SyncStrategy.isInTradingHours(at("2028-03-06T10:00"))) // 2028 表外周一
    }
}
