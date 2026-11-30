package com.example.stockdiary.utils

import com.example.stockdiary.database.Asset
import com.example.stockdiary.database.AssetType
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * PortfolioTotals 是首页 / 持仓页 / 导出 / 快照弹窗 / 快照落库共用的合计口径。
 * 这里钉住「借币挪进负债、负债取绝对值、净资产 = 资产 − 负债」三条。
 */
class PortfolioTotalsTest {

    private fun asset(
        type: AssetType,
        balance: Double,
        price: Double = 1.0,
        name: String = "测试",
        symbol: String? = null
    ) = Asset(
        name = name,
        type = type,
        symbol = symbol,
        account = "测试账户",
        balance = balance,
        purchasePrice = price,
        currentPrice = price,
        currency = "CNY"
    )

    @Test
    fun 空组合三项都是零() {
        val totals = PortfolioTotals.of(emptyList())
        assertEquals(0.0, totals.totalAssets, 0.0)
        assertEquals(0.0, totals.totalLiabilities, 0.0)
        assertEquals(0.0, totals.netAssets, 0.0)
    }

    @Test
    fun 资产与负债类型分开求和() {
        val totals = PortfolioTotals.of(
            listOf(
                asset(AssetType.BANK_DEPOSIT, 100_000.0),
                asset(AssetType.STOCK, 100.0, price = 2_000.0),
                asset(AssetType.MORTGAGE, 500_000.0)
            )
        )
        assertEquals(300_000.0, totals.totalAssets, 0.01)
        assertEquals(500_000.0, totals.totalLiabilities, 0.01)
        assertEquals(-200_000.0, totals.netAssets, 0.01)
    }

    @Test
    fun 负余额借币算负债而不是负资产() {
        // 币安借币以负余额存储：直接求和会把总负债算成负数，也会把总资产拉低
        val totals = PortfolioTotals.of(
            listOf(
                asset(AssetType.STOCK, 100.0, price = 10.0),
                asset(AssetType.CRYPTO, -50.0, price = 2.0, symbol = "USDT#loan")
            )
        )
        assertEquals("借币不计入资产端", 1_000.0, totals.totalAssets, 0.01)
        assertEquals("负债取绝对值", 100.0, totals.totalLiabilities, 0.01)
        assertEquals(900.0, totals.netAssets, 0.01)
    }

    @Test
    fun 净资产始终等于资产减负债() {
        val totals = PortfolioTotals.of(
            listOf(
                asset(AssetType.FUND, 1_000.0, price = 1.5),
                asset(AssetType.CREDIT_CARD, 3_000.0)
            )
        )
        assertEquals(totals.totalAssets - totals.totalLiabilities, totals.netAssets, 0.0)
        assertEquals(1_500.0, totals.totalAssets, 0.01)
        assertEquals(3_000.0, totals.totalLiabilities, 0.01)
    }
}
