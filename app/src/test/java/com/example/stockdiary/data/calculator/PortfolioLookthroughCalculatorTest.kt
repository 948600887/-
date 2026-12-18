package com.example.stockdiary.data.calculator

import com.example.stockdiary.database.Asset
import com.example.stockdiary.database.AssetType
import com.example.stockdiary.network.FundHoldingParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 穿透计算回归：归并 / 去重 / 直接+间接相加 / 未穿透隔离。
 *
 * 所有金额都用 CNY 资产（汇率 1.0）构造，这样断言只检验敞口公式本身，
 * 不会被汇率默认值干扰；「ratio 里不再乘汇率」由 19.92 这个精确值钉死。
 */
class PortfolioLookthroughCalculatorTest {

    private fun fund(
        id: Long,
        symbol: String,
        name: String,
        balance: Double,
        price: Double
    ) = Asset(
        id = id,
        name = name,
        type = AssetType.FUND,
        symbol = symbol,
        account = "测试账户",
        balance = balance,
        currentPrice = price,
        currency = "CNY"
    )

    private fun stock(
        id: Long,
        symbol: String,
        name: String,
        balance: Double,
        price: Double
    ) = Asset(
        id = id,
        name = name,
        type = AssetType.STOCK,
        symbol = symbol,
        account = "测试账户",
        balance = balance,
        currentPrice = price,
        currency = "CNY"
    )

    private fun snapshot(
        code: String,
        reportDate: String,
        vararg rows: Triple<String, String, Double>
    ) = FundHoldingParser.Snapshot(
        fundCode = code,
        reportDate = reportDate,
        stocks = rows.map { (symbol, name, ratio) ->
            FundHoldingParser.StockHolding(
                code = symbol,
                name = name,
                ratioPercent = ratio,
                exchange = "1",
                indexCode = "",
                industry = "食品饮料"
            )
        },
        bondCount = 0,
        fofCount = 0,
        fetchedAt = 0L
    )

    private val fundA = fund(1, "fund_110022", "易方达消费行业股票", 100.0, 2.0) // 市值 200
    private val fundB = fund(2, "fund_000961", "另一只消费基金", 50.0, 4.0)     // 市值 200
    private val snapshotA = snapshot(
        "110022", "2026-06-30",
        Triple("600519", "贵州茅台", 9.96),
        Triple("000858", "五粮液", 7.21)
    )
    private val snapshotB = snapshot(
        "000961", "2026-03-31",
        Triple("600519", "贵州茅台", 5.00)
    )

    @Test
    fun `占比除以100算敞口并按敞口降序`() {
        val result = PortfolioLookthroughCalculator.calculate(
            assets = listOf(fundA),
            snapshots = mapOf("fund_110022" to snapshotA)
        )

        assertEquals(2, result.exposures.size)
        assertEquals("sh600519", result.exposures[0].key)
        // 200 × 9.96% = 19.92 —— 若 ratio 里误乘汇率，这里会精确失败。
        assertEquals(19.92, result.exposures[0].totalExposureCny, 1e-6)
        assertEquals("sz000858", result.exposures[1].key)
        assertEquals(14.42, result.exposures[1].totalExposureCny, 1e-6)
        assertEquals("2026-06-30", result.exposures[0].reportDate)
        assertTrue(result.unpenetrated.isEmpty())
        assertEquals(1, result.penetratedFundCount)
        assertEquals(1, result.totalFundCount)
    }

    @Test
    fun `同一标的跨基金合并去重且来源逐条保留`() {
        val result = PortfolioLookthroughCalculator.calculate(
            assets = listOf(fundA, fundB),
            snapshots = mapOf(
                "fund_110022" to snapshotA,
                "fund_000961" to snapshotB
            )
        )

        val maotai = result.exposures.first { it.key == "sh600519" }
        // 600519 出现两次，必须只归为一行：19.92 + 10.00 = 29.92
        assertEquals(29.92, maotai.totalExposureCny, 1e-6)
        assertEquals(2, maotai.sources.size)
        assertEquals("fund_110022", maotai.sources[0].fundSymbol)
        assertEquals("fund_000961", maotai.sources[1].fundSymbol)
        assertEquals(9.96, maotai.sources[0].ratioPercent, 1e-9)
        assertEquals(5.00, maotai.sources[1].ratioPercent, 1e-9)
        // 报告期取来源里最新的一期
        assertEquals("2026-06-30", maotai.reportDate)
        assertEquals("2026-03-31 ~ 2026-06-30", result.reportDateRange)
    }

    @Test
    fun `用户直接持股按totalValueCny计入同一归一键`() {
        val direct = stock(3, "sh600519", "贵州茅台（自持）", 10.0, 1000.0) // 10,000 CNY
        val result = PortfolioLookthroughCalculator.calculate(
            assets = listOf(fundA, fundB, direct),
            snapshots = mapOf(
                "fund_110022" to snapshotA,
                "fund_000961" to snapshotB
            )
        )

        val maotai = result.exposures.first { it.key == "sh600519" }
        assertEquals(10029.92, maotai.totalExposureCny, 1e-6)
        assertEquals(10000.0, maotai.directHoldingCny, 1e-6)
        assertEquals(29.92, maotai.sources.sumOf { it.exposureCny }, 1e-6)
        assertEquals(2, result.exposures.size) // 五粮液仍在，确保没把别的标的吞掉
    }

    @Test
    fun `没有持仓的基金单列未穿透并显示市值不混入敞口`() {
        val fundC = fund(4, "fund_004972", "长城收益宝货币A", 200.0, 2.0) // 市值 400
        val result = PortfolioLookthroughCalculator.calculate(
            assets = listOf(fundA, fundC),
            snapshots = mapOf("fund_110022" to snapshotA),
            failedFunds = setOf("fund_004972")
        )

        assertEquals(1, result.unpenetrated.size)
        val missing = result.unpenetrated.first()
        assertEquals("fund_004972", missing.fundSymbol)
        assertEquals(400.0, missing.marketValueCny, 1e-6)
        assertEquals("持仓抓取失败", missing.reason)
        assertEquals(1, result.penetratedFundCount)
        assertEquals(2, result.totalFundCount)
        assertTrue(result.exposures.none { it.key == "fund_004972" })
        assertEquals(2, result.exposures.size)
    }

    @Test
    fun `未披露股票持仓的基金也进未穿透列表`() {
        val result = PortfolioLookthroughCalculator.calculate(
            assets = listOf(fundA),
            snapshots = mapOf("fund_110022" to snapshot("110022", "2026-06-30"))
        )
        assertEquals(1, result.unpenetrated.size)
        assertEquals("未披露前十大股票持仓", result.unpenetrated.first().reason)
        assertTrue(result.exposures.isEmpty())
    }

    @Test
    fun `合法未披露的空报告期快照也归未披露且报告期范围不显示空值`() {
        // 2026-12-18：解析器对「Success=true、Expansion 空、三类持仓都没有」返回
        // 空快照（reportDate=""）。计算层必须归「未披露前十大股票持仓」而不是抓取失败，
        // 且空报告期不得让范围显示空串（offerReportDate / reportDateRange 均过滤空值）。
        val result = PortfolioLookthroughCalculator.calculate(
            assets = listOf(fundA),
            snapshots = mapOf("fund_110022" to snapshot("110022", ""))
        )
        assertEquals(1, result.unpenetrated.size)
        assertEquals("未披露前十大股票持仓", result.unpenetrated.first().reason)
        assertTrue(result.exposures.isEmpty())
        assertEquals("—", result.reportDateRange)
    }

    @Test
    fun `A股归一带sh sz前缀`() {
        val result = PortfolioLookthroughCalculator.calculate(
            assets = listOf(fundA),
            snapshots = mapOf(
                "fund_110022" to snapshot(
                    "110022", "2026-06-30",
                    Triple("600519", "贵州茅台", 1.0),
                    Triple("000858", "五粮液", 1.0),
                    Triple("430047", "北交所标的", 1.0)
                )
            )
        )
        val keys = result.exposures.map { it.key }.toSet()
        assertTrue(keys.containsAll(setOf("sh600519", "sz000858", "bj430047")))
        assertTrue(result.exposures.all { it.market.startsWith("A股") })
    }
}
