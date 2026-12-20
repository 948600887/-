package com.example.stockdiary.data.calculator

import com.example.stockdiary.database.Asset
import com.example.stockdiary.database.AssetType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 代币化美股 → 标普500 代理的识别口径。
 *
 * 沿用取价链路 `UnifiedPriceService.tokenizedUsStockCode` 的三种规范形态；
 * 永续合约形态（裸 ticker + USDT）与其它加密资产一律不认。
 */
class Sp500ProxyTargetTest {

    @Test
    fun `SPY与SPYB及其USDT写法归一到usSPY`() {
        assertEquals("usSPY", Sp500ProxyTarget.proxyKey("SPY"))
        assertEquals("usSPY", Sp500ProxyTarget.proxyKey("SPYB"))
        assertEquals("usSPY", Sp500ProxyTarget.proxyKey("SPYBUSDT"))
        // 小写 / 后缀空白也按同一口径归一
        assertEquals("usSPY", Sp500ProxyTarget.proxyKey(" spyb "))
    }

    @Test
    fun `永续合约写法与其它加密资产不纳入代理口径`() {
        // 裸 ticker + USDT 是永续合约命名，仓库既有口径明确拒绝
        assertNull(Sp500ProxyTarget.proxyKey("SPYUSDT"))
        assertNull(Sp500ProxyTarget.proxyKey("BTC"))
        assertNull(Sp500ProxyTarget.proxyKey("BTCUSDT"))
        assertNull(Sp500ProxyTarget.proxyKey("ETH"))
        // 代币化美股但不是标普500 代理
        assertNull(Sp500ProxyTarget.proxyKey("QQQBUSDT"))
        assertNull(Sp500ProxyTarget.proxyKey("AAPLBUSDT"))
        assertNull(Sp500ProxyTarget.proxyKey(""))
        assertNull(Sp500ProxyTarget.proxyKey(null))
    }

    @Test
    fun `只有CRYPTO类型的代币化SPY算代理`() {
        val cryptoSpy = Asset(
            id = 1, name = "标普500", type = AssetType.CRYPTO, symbol = "SPYB",
            account = "币安", balance = 1.0, currentPrice = 1.0
        )
        val stockSpy = cryptoSpy.copy(id = 2, type = AssetType.STOCK)
        val cryptoBtc = cryptoSpy.copy(id = 3, symbol = "BTC")

        assertTrue(Sp500ProxyTarget.isProxyAsset(cryptoSpy))
        assertFalse(Sp500ProxyTarget.isProxyAsset(stockSpy))
        assertFalse(Sp500ProxyTarget.isProxyAsset(cryptoBtc))
    }
}
