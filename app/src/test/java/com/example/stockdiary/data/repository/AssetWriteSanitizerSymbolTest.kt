package com.example.stockdiary.data.repository

import com.example.stockdiary.database.Asset
import com.example.stockdiary.database.AssetType
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 落库符号归一的单一口径：加密行 `#loan` / `#collateral` 后缀必须豁免字母数字过滤。
 *
 * 回归背景：`AssetRepository.upsertCryptoAsset` 曾自己调 `normalizeSymbolForType(CRYPTO, …)`，
 * 把 `USDT#loan` 剥成 `USDT` —— 同账户的现货行会被撞键覆盖，重复导入还会越插越多。
 * 现在所有写入/去重都走 [AssetWriteSanitizer.normalizeStoredSymbol]。
 */
class AssetWriteSanitizerSymbolTest {

    @Test
    fun `加密借币与抵押后缀原样保留`() {
        assertEquals("USDT#loan", AssetWriteSanitizer.normalizeStoredSymbol(AssetType.CRYPTO, " USDT#loan "))
        assertEquals(
            "BTC#collateral",
            AssetWriteSanitizer.normalizeStoredSymbol(AssetType.CRYPTO, "BTC#collateral")
        )
    }

    @Test
    fun `sanitize 同样不剥加密后缀`() {
        val asset = Asset(
            name = "USDT 借币",
            type = AssetType.CRYPTO,
            symbol = "USDT#loan",
            account = "币安",
            balance = -10.0,
            currency = "USDT"
        )
        assertEquals("USDT#loan", AssetWriteSanitizer.sanitize(asset).symbol)
    }

    @Test
    fun `普通加密符号仍去掉分隔符并转大写`() {
        assertEquals("BTCUSDT", AssetWriteSanitizer.normalizeStoredSymbol(AssetType.CRYPTO, "btc-usdt"))
        assertEquals("SPY", AssetWriteSanitizer.normalizeStoredSymbol(AssetType.CRYPTO, "sPy"))
    }

    @Test
    fun `股票与基金仍走原归一_不受后缀豁免影响`() {
        assertEquals("sh600519", AssetWriteSanitizer.normalizeStoredSymbol(AssetType.STOCK, "SH600519"))
        assertEquals(
            "fund_110022",
            AssetWriteSanitizer.normalizeStoredSymbol(AssetType.FUND, "FUND_110022")
        )
    }
}
