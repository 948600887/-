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

    @Test
    fun `非有限现价与利率被钳掉_不污染快照与备份`() {
        val dirty = Asset(
            name = "脏数据",
            type = AssetType.STOCK,
            symbol = "sh600519",
            account = "券商",
            balance = Double.POSITIVE_INFINITY,
            purchasePrice = Double.NaN,
            currentPrice = Double.POSITIVE_INFINITY,
            interestRate = Double.POSITIVE_INFINITY,
            millionCopiesIncome = Double.NaN
        )
        val clean = AssetWriteSanitizer.sanitize(dirty)
        assertEquals(0.0, clean.balance, 0.0)
        assertEquals(0.0, clean.purchasePrice, 0.0)
        assertEquals("Infinity 现价应回落为无行情", null, clean.currentPrice)
        assertEquals("Infinity 利率应清空", null, clean.interestRate)
        assertEquals("NaN 万份收益应清空", null, clean.millionCopiesIncome)
    }

    @Test
    fun `合法现价与利率保持不变`() {
        val ok = Asset(
            name = "正常",
            type = AssetType.BANK_DEPOSIT,
            account = "银行",
            balance = 10000.0,
            currentPrice = 1.0,
            interestRate = 2.5,
            millionCopiesIncome = 0.5
        )
        val clean = AssetWriteSanitizer.sanitize(ok)
        assertEquals(1.0, clean.currentPrice ?: 0.0, 0.0)
        assertEquals(2.5, clean.interestRate ?: 0.0, 0.0)
        assertEquals(0.5, clean.millionCopiesIncome ?: 0.0, 0.0)
    }
}
