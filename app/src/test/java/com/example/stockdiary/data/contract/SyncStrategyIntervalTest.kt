package com.example.stockdiary.data.contract

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * [SyncStrategy.getCurrentSyncIntervalMillis] 的调度间隔契约。
 *
 * 口径：15 分钟档只在「交易时段 + 确实有盘中自动刷新」时启用；
 * 默认两个开关都关（股票盘中不刷、加密不自动刷），盘中仍按 4 小时空转没有意义，
 * 因此盘中同样落到 4 小时档。用户一旦打开盘中同步，必须恢复 15 分钟（系统周期下限）。
 */
class SyncStrategyIntervalTest {

    private val tradingInterval = 15 * 60 * 1000L
    private val nonTradingInterval = 4 * 60 * 60 * 1000L

    @Test
    fun `盘中且未开启任何盘中同步_走4小时档`() {
        assertEquals(
            nonTradingInterval,
            SyncStrategy.getCurrentSyncIntervalMillis(
                isInTradingHours = true,
                intradaySyncActive = false
            )
        )
    }

    @Test
    fun `盘中且开启了盘中同步_走15分钟档`() {
        assertEquals(
            tradingInterval,
            SyncStrategy.getCurrentSyncIntervalMillis(
                isInTradingHours = true,
                intradaySyncActive = true
            )
        )
    }

    @Test
    fun `非交易时段即使开了盘中同步_也走4小时档`() {
        assertEquals(
            nonTradingInterval,
            SyncStrategy.getCurrentSyncIntervalMillis(
                isInTradingHours = false,
                intradaySyncActive = true
            )
        )
    }

    @Test
    fun `不传盘中同步参数时默认按4小时档`() {
        assertEquals(
            nonTradingInterval,
            SyncStrategy.getCurrentSyncIntervalMillis(isInTradingHours = true)
        )
    }
}
