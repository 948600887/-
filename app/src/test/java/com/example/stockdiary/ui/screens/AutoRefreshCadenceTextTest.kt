package com.example.stockdiary.ui.screens

import org.junit.Assert.assertEquals
import org.junit.Test

/** 设置页「自动刷新价格与分红」副标题：三种类型各开关组合的文案口径。 */
class AutoRefreshCadenceTextTest {

    @Test
    fun `两个盘中开关都关_写明盘中不自动刷新`() {
        assertEquals(
            "盘中不自动刷新、其余时段每 4 小时",
            autoRefreshCadenceText(stockIntraday = false, cryptoIntraday = false)
        )
    }

    @Test
    fun `只开盘中同步股票_明确只刷股票基金_不暗示虚拟货币`() {
        assertEquals(
            "盘中每 15 分钟刷新股票/基金、其余时段每 4 小时",
            autoRefreshCadenceText(stockIntraday = true, cryptoIntraday = false)
        )
    }

    @Test
    fun `只开盘中同步虚拟货币_明确只刷虚拟货币`() {
        assertEquals(
            "盘中每 15 分钟刷新虚拟货币、其余时段每 4 小时",
            autoRefreshCadenceText(stockIntraday = false, cryptoIntraday = true)
        )
    }

    @Test
    fun `两个盘中开关都开_写明全类型`() {
        assertEquals(
            "盘中每 15 分钟刷新股票/基金/虚拟货币、其余时段每 4 小时",
            autoRefreshCadenceText(stockIntraday = true, cryptoIntraday = true)
        )
    }
}
