package com.example.stockdiary.data.dividend

import com.example.stockdiary.database.Asset
import com.example.stockdiary.database.AssetType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * DividendIncomeSignature 是分红/利息缓存失效判据的唯一实现。
 * 这里钉住：顺序无关、关键输入任一变化都要变、摘要稳定且不再用 32 位 hashCode。
 */
class DividendIncomeSignatureTest {

    private fun asset(
        symbol: String?,
        balance: Double,
        type: AssetType = AssetType.STOCK,
        rate: Double? = null,
        mci: Double? = null,
        currency: String = "CNY",
        id: Long = 0
    ) = Asset(
        id = id,
        name = "测试",
        type = type,
        symbol = symbol,
        account = "账户",
        balance = balance,
        purchasePrice = 1.0,
        currentPrice = 1.0,
        currency = currency,
        interestRate = rate,
        millionCopiesIncome = mci
    )

    private fun record(date: String, perShare: String = "1.0") = DividendRecord(
        exDividendDate = date,
        dividendPerShare = perShare,
        announceDate = date,
        fiscalYear = "2026"
    )

    @Test
    fun 资产签名与顺序无关() {
        val a = asset("sh600519", 100.0)
        val b = asset("fund_000001", 200.0, AssetType.FUND)
        assertEquals(
            DividendIncomeSignature.holdings(listOf(a, b)),
            DividendIncomeSignature.holdings(listOf(b, a))
        )
    }

    @Test
    fun 加仓_利率_万份收益_币种_类型变化都会改变资产签名() {
        val base = asset("sh600519", 100.0)
        val baseSig = DividendIncomeSignature.holdings(listOf(base))

        assertNotEquals("加仓", baseSig, DividendIncomeSignature.holdings(listOf(base.copy(balance = 200.0))))
        assertNotEquals("改利率", baseSig, DividendIncomeSignature.holdings(listOf(base.copy(interestRate = 2.0))))
        assertNotEquals("改万份收益", baseSig, DividendIncomeSignature.holdings(listOf(base.copy(millionCopiesIncome = 0.5))))
        assertNotEquals("改币种", baseSig, DividendIncomeSignature.holdings(listOf(base.copy(currency = "USD"))))
        assertNotEquals("改类型", baseSig, DividendIncomeSignature.holdings(listOf(base.copy(type = AssetType.FUND))))
    }

    @Test
    fun 无代码的存款按id区分不会互相撞签名() {
        val deposit1 = asset(null, 10_000.0, AssetType.BANK_DEPOSIT, rate = 2.0, id = 1)
        val deposit2 = asset(null, 10_000.0, AssetType.BANK_DEPOSIT, rate = 2.0, id = 2)
        assertNotEquals(
            DividendIncomeSignature.holdings(listOf(deposit1)),
            DividendIncomeSignature.holdings(listOf(deposit2))
        )
    }

    @Test
    fun 记录签名与抓取顺序无关且内容变化会变() {
        val a = record("2026-01-05", "1.0")
        val b = record("2026-06-05", "2.0")
        val base = mapOf("sh600519" to listOf(a, b))
        assertEquals(
            DividendIncomeSignature.records(base),
            DividendIncomeSignature.records(mapOf("sh600519" to listOf(b, a)))
        )
        assertNotEquals(
            DividendIncomeSignature.records(base),
            DividendIncomeSignature.records(mapOf("sh600519" to listOf(a, b.copy(dividendPerShare = "2.5"))))
        )
    }

    @Test
    fun 摘要稳定为64位十六进制_空串有标准向量() {
        val digest = DividendIncomeSignature.digest("")
        assertEquals(
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            digest
        )
        assertEquals(64, DividendIncomeSignature.digest("abc").length)
        assertTrue(dividendInputFingerprint(listOf(asset("sh600519", 1.0))).isNotEmpty())
    }

    @Test
    fun 记录摘要不再等于32位hashCode() {
        val records = mapOf("sh600519" to listOf(record("2026-01-05")))
        val digest = recordsDigest(records)
        assertEquals(64, digest.length)
        assertNotEquals(DividendIncomeSignature.records(records).hashCode().toString(), digest)
    }

    @Test
    fun 综合签名同时受资产与记录影响() {
        val assets = listOf(asset("sh600519", 100.0))
        val records = mapOf("sh600519" to listOf(record("2026-01-05")))
        val base = DividendIncomeSignature.combined(assets, records)

        assertNotEquals(base, DividendIncomeSignature.combined(listOf(asset("sh600519", 200.0)), records))
        assertNotEquals(
            base,
            DividendIncomeSignature.combined(
                assets,
                mapOf("sh600519" to listOf(record("2026-02-05")))
            )
        )
        assertEquals(base, DividendIncomeSignature.combined(assets, records))
    }
}
