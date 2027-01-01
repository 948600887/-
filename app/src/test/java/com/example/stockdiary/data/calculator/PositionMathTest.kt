package com.example.stockdiary.data.calculator

import org.junit.Assert.assertEquals
import org.junit.Test

class PositionMathTest {

    @Test
    fun `加仓留空用参考价 currentPrice 并用于成交金额与摊薄成本`() {
        val plan = planPositionChange(
            currentBalance = 100.0,
            currentPurchasePrice = 10.0,
            currentPrice = 12.0,
            isAdd = true,
            quantity = 50.0,
            inputPrice = null
        )
        assertEquals(12.0, plan.tradePrice, 1e-9)
        assertEquals(600.0, plan.tradeAmount, 1e-9)
        assertEquals(150.0, plan.newBalance, 1e-9)
        // 加权成本 = (100*10 + 50*12) / 150
        assertEquals(10.666666666666666, plan.newPurchasePrice, 1e-9)
        // 流水金额与成本增量一致：新余额 × 新成本 = 旧余额 × 旧成本 + 成交金额
        assertEquals(
            150.0 * plan.newPurchasePrice,
            100.0 * 10.0 + plan.tradeAmount,
            1e-9
        )
    }

    @Test
    fun `加仓留空且无现价时回退到 purchasePrice`() {
        val plan = planPositionChange(
            currentBalance = 100.0,
            currentPurchasePrice = 10.0,
            currentPrice = null,
            isAdd = true,
            quantity = 50.0,
            inputPrice = null
        )
        assertEquals(10.0, plan.tradePrice, 1e-9)
        assertEquals(500.0, plan.tradeAmount, 1e-9)
        assertEquals(10.0, plan.newPurchasePrice, 1e-9)
    }

    @Test
    fun `加仓显式填价用输入价并与其流水金额成本一致`() {
        val plan = planPositionChange(
            currentBalance = 100.0,
            currentPurchasePrice = 10.0,
            currentPrice = 12.0,
            isAdd = true,
            quantity = 50.0,
            inputPrice = 15.0
        )
        assertEquals(15.0, plan.tradePrice, 1e-9)
        assertEquals(750.0, plan.tradeAmount, 1e-9)
        assertEquals((100.0 * 10.0 + 50.0 * 15.0) / 150.0, plan.newPurchasePrice, 1e-9)
        assertEquals(
            150.0 * plan.newPurchasePrice,
            100.0 * 10.0 + plan.tradeAmount,
            1e-9
        )
    }

    @Test
    fun `减仓留空用参考价 currentPrice`() {
        val plan = planPositionChange(
            currentBalance = 100.0,
            currentPurchasePrice = 10.0,
            currentPrice = 12.0,
            isAdd = false,
            quantity = 20.0,
            inputPrice = null
        )
        assertEquals(12.0, plan.tradePrice, 1e-9)
        assertEquals(240.0, plan.tradeAmount, 1e-9)
        assertEquals(80.0, plan.newBalance, 1e-9)
        // 部分减仓不改变每股成本
        assertEquals(10.0, plan.newPurchasePrice, 1e-9)
    }

    @Test
    fun `减仓显式填价用输入价而不是 currentPrice`() {
        val plan = planPositionChange(
            currentBalance = 100.0,
            currentPurchasePrice = 10.0,
            currentPrice = 12.0,
            isAdd = false,
            quantity = 20.0,
            inputPrice = 13.5
        )
        assertEquals(13.5, plan.tradePrice, 1e-9)
        assertEquals(270.0, plan.tradeAmount, 1e-9)
        assertEquals(80.0, plan.newBalance, 1e-9)
        assertEquals(10.0, plan.newPurchasePrice, 1e-9)
    }

    @Test
    fun `减仓留空且无现价时回退到 purchasePrice`() {
        val plan = planPositionChange(
            currentBalance = 100.0,
            currentPurchasePrice = 10.0,
            currentPrice = null,
            isAdd = false,
            quantity = 20.0,
            inputPrice = null
        )
        assertEquals(10.0, plan.tradePrice, 1e-9)
        assertEquals(200.0, plan.tradeAmount, 1e-9)
    }

    @Test
    fun `加权成本公式含手续费口径与新仓一致`() {
        assertEquals(
            11.0,
            computeWeightedPurchasePrice(100.0, 10.0, 50.0, 12.5, fee = 25.0),
            1e-9
        )
        assertEquals(
            12.0,
            computeWeightedPurchasePrice(0.0, 0.0, 100.0, 12.0, fee = 0.0),
            1e-9
        )
    }
}
