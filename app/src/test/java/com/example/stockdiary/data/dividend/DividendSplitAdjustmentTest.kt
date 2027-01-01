package com.example.stockdiary.data.dividend

import com.example.stockdiary.data.price.ExchangeRateManager
import com.example.stockdiary.database.Asset
import com.example.stockdiary.database.AssetType
import com.example.stockdiary.database.perTenSharesToAmount
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

/**
 * 拆股/份额折算口径回归：
 * 折算日之前的记录是旧份额口径，TTM 与年度预计只使用折算日（含当天）之后的记录。
 */
class DividendSplitAdjustmentTest {

    private val today: LocalDate = LocalDate.of(2026, 12, 31)
    private val splitDate = "2026-04-01"

    private fun stock(symbol: String = "sz260101", balance: Double = 100.0) = Asset(
        name = symbol, type = AssetType.STOCK, symbol = symbol, account = "默认",
        balance = balance, currency = "CNY"
    )

    private fun record(date: String, perTenShares: String) = DividendRecord(
        exDividendDate = date,
        dividendPerShare = perTenShares,
        announceDate = date,
        fiscalYear = date.take(4)
    )

    @Test
    fun `TTM混排_只取折算日之后的记录`() {
        val asset = stock()
        // 折算日之前（旧口径）与新口径混在同一 TTM 窗口里
        val records = listOf(
            record("2026-01-15", "99.0"), // 折算日前，不参与
            record("2026-05-01", "10.0"), // 折算日后
            record("2026-07-01", "20.0")  // 折算日后
        )

        val expectedPerTen = 10.0 + 20.0
        assertEquals(expectedPerTen, DividendYieldCalculator.getTTMDividend(records, today, splitDate), 1e-9)
        // 不传折算日时保持旧行为：全部相加（锁定差异确实来自折算日过滤）
        assertEquals(99.0 + 10.0 + 20.0, DividendYieldCalculator.getTTMDividend(records, today), 1e-9)

        // 年度预计（今年已宣告）同样只用折算日后的记录
        val assets = listOf(asset)
        val recordsBySymbol = mapOf(asset.symbol!! to records)
        val expectedCny = ExchangeRateManager.toCny(
            perTenSharesToAmount(expectedPerTen, asset.balance),
            asset.currency
        )
        val total = DividendProgressCalculator.naturalYearAnnualIncome(
            assets, recordsBySymbol, today, mapOf(asset.symbol!! to splitDate)
        )
        assertEquals(expectedCny, total, 1e-9)
    }

    @Test
    fun `今年未宣告_退回TTM时也剔除折算日之前的记录`() {
        val asset = stock()
        val records = listOf(
            record("2026-02-10", "88.0"), // 折算日前（在 TTM 窗口内）
            record("2026-05-01", "12.0")  // 折算日后
        )
        val nextYearToday = LocalDate.of(2027, 2, 1) // 2027 年尚未宣告 → 走 TTM 退回
        val expectedCny = ExchangeRateManager.toCny(
            perTenSharesToAmount(12.0, asset.balance),
            asset.currency
        )
        val total = DividendProgressCalculator.naturalYearAnnualIncome(
            listOf(asset),
            mapOf(asset.symbol!! to records),
            nextYearToday,
            mapOf(asset.symbol!! to splitDate)
        )
        assertEquals(expectedCny, total, 1e-9)
    }

    @Test
    fun `收息进度_今年已收与今年预计都不含折算日之前的记录`() {
        val asset = stock()
        val records = listOf(
            record("2026-02-10", "99.0"), // 折算日前，已除息也不参与
            record("2026-05-01", "20.0")  // 折算日后，已除息
        )
        val progress = DividendProgressCalculator.calculate(
            assets = listOf(asset),
            recordsBySymbol = mapOf(asset.symbol!! to records),
            today = today,
            splitDates = mapOf(asset.symbol!! to splitDate)
        )
        val expectedCny = ExchangeRateManager.toCny(
            perTenSharesToAmount(20.0, asset.balance),
            asset.currency
        )
        assertEquals(expectedCny, progress.yearReceived, 1e-9)
        assertEquals(expectedCny, progress.yearProjected, 1e-9)
        assertEquals(1, progress.receivedCount)
    }

    @Test
    fun `资产详情每十份分红_折算日之前的记录不参与`() {
        val records = listOf(
            record("2025-11-01", "70.0"), // 去年，在 TTM 窗口内但早于折算日
            record("2026-05-01", "10.0")
        )
        val ttmToday = LocalDate.of(2026, 6, 1)
        assertEquals(
            10.0,
            DividendYieldCalculator.getDeclaredOrTTMPerTenShares(records, ttmToday, splitDate),
            1e-9
        )
    }

    @Test
    fun `没有折算日时行为不变`() {
        val records = listOf(record("2026-02-10", "10.0"), record("2026-05-01", "20.0"))
        assertEquals(30.0, DividendYieldCalculator.getTTMDividend(records, today, null), 1e-9)
        assertTrue(DividendYieldCalculator.filterRecordsAfterSplit(records, null).size == 2)
    }
}
