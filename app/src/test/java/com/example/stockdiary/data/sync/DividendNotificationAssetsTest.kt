package com.example.stockdiary.data.sync

import com.example.stockdiary.database.Asset
import com.example.stockdiary.database.AssetType
import org.junit.Assert.assertEquals
import org.junit.Test

class DividendNotificationAssetsTest {

    private fun stock(symbol: String, balance: Double, account: String, currency: String = "CNY") = Asset(
        name = symbol,
        type = AssetType.STOCK,
        symbol = symbol,
        account = account,
        balance = balance,
        currency = currency
    )

    @Test
    fun `同代码同币种多账户按合计持仓合并_键带币种`() {
        val groups = mergeNotificationAssets(
            listOf(
                stock("AAPL", 10.0, "A"),
                stock("AAPL", 5.0, "B")
            )
        )
        assertEquals(1, groups.size)
        val merged = groups.getValue("AAPL|CNY")
        assertEquals(15.0, merged.balance, 1e-9)
        assertEquals(1, matchingNotificationAssets(groups, "AAPL").size)
    }

    @Test
    fun `同代码不同币种不合并_各自保留自己的币种`() {
        val groups = mergeNotificationAssets(
            listOf(
                stock("AAPL", 10.0, "美股", currency = "USD"),
                stock("AAPL", 100.0, "沪市", currency = "CNY")
            )
        )
        assertEquals(2, groups.size)
        val usd = groups.getValue("AAPL|USD")
        val cny = groups.getValue("AAPL|CNY")
        assertEquals("USD", usd.currency)
        assertEquals(10.0, usd.balance, 1e-9)
        assertEquals("CNY", cny.currency)
        assertEquals(100.0, cny.balance, 1e-9)
        // 分红按各自币种/持仓计算，不沿用第一条的币种
        assertEquals(2, matchingNotificationAssets(groups, "AAPL").size)
        assertEquals(2.0, dividendCnyForAsset(0.2, cny), 1e-9)
    }
}
