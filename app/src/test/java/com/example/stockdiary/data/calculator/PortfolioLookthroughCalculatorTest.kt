package com.example.stockdiary.data.calculator

import com.example.stockdiary.database.Asset
import com.example.stockdiary.database.AssetType
import com.example.stockdiary.network.FundHoldingParser
import com.example.stockdiary.utils.ExchangeRateManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * 穿透计算回归：归并 / 去重 / 直接+间接相加 / 未穿透隔离 / 币种口径 / 覆盖计数。
 *
 * 金额断言默认用 CNY 资产（汇率 1.0）构造，避免被汇率默认值干扰；
 * 「ratio 里不再乘汇率」由 19.92 这个精确值钉死。非 CNY 基金单独用一条用例覆盖
 * （2026-12-18 审查 P0-1：基金侧曾用原币 totalValue，USD 基金少算一个汇率倍数）。
 */
class PortfolioLookthroughCalculatorTest {

    @Before
    fun setUp() {
        // 汇率是进程级单例，可能被其它用例改成 live 值；本类断言与它自洽即可，但先复位更稳。
        ExchangeRateManager.resetForTesting()
    }

    private fun fund(
        id: Long,
        symbol: String,
        name: String,
        balance: Double,
        price: Double,
        currency: String = "CNY",
        account: String = "测试账户"
    ) = Asset(
        id = id,
        name = name,
        type = AssetType.FUND,
        symbol = symbol,
        account = account,
        balance = balance,
        currentPrice = price,
        currency = currency
    )

    private fun stock(
        id: Long,
        symbol: String,
        name: String,
        balance: Double,
        price: Double,
        currency: String = "CNY"
    ) = Asset(
        id = id,
        name = name,
        type = AssetType.STOCK,
        symbol = symbol,
        account = "测试账户",
        balance = balance,
        currentPrice = price,
        currency = currency
    )

    private fun snapshot(
        code: String,
        reportDate: String,
        vararg rows: Triple<String, String, Double>,
        bondCount: Int = 0,
        fofCount: Int = 0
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
        bondCount = bondCount,
        fofCount = fofCount,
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
            failureReasons = mapOf("fund_004972" to "网络超时")
        )

        assertEquals(1, result.unpenetrated.size)
        val missing = result.unpenetrated.first()
        assertEquals("fund_004972", missing.fundSymbol)
        assertEquals(400.0, missing.marketValueCny, 1e-6)
        assertEquals("持仓抓取失败：网络超时", missing.reason)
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

    @Test
    fun `非人民币基金按汇率折算后再算敞口`() {
        // 审查 P0-1：基金侧曾用原币 totalValue，USD 基金敞口按 1:1 当人民币，少算约 7 倍。
        val usdFund = fund(
            id = 9,
            symbol = "fund_000001",
            name = "美元份额基金",
            balance = 100.0,
            price = 2.0,
            currency = "USD"
        )
        val rate = ExchangeRateManager.getRate("USD")
        val result = PortfolioLookthroughCalculator.calculate(
            assets = listOf(usdFund),
            snapshots = mapOf(
                "fund_000001" to snapshot(
                    "000001", "2026-06-30",
                    Triple("600519", "贵州茅台", 10.0)
                )
            )
        )

        assertEquals(200.0 * rate, result.fundMarketValueCny, 1e-6)
        assertEquals(200.0 * rate * 0.10, result.exposures.single().totalExposureCny, 1e-6)
        assertEquals(200.0 * rate, result.exposures.single().sources.single().fundMarketValue, 1e-6)
    }

    @Test
    fun `债券与FOF计数消费为归因文案而不是未披露`() {
        // 审查 P1-3：bondCount / fofCount 解析了却没人用，纯债基金被标成「未披露」。
        val bondFund = fund(10, "fund_004972", "纯债基金", 200.0, 2.0)
        val bondOnly = PortfolioLookthroughCalculator.calculate(
            assets = listOf(bondFund),
            snapshots = mapOf(
                "fund_004972" to snapshot("004972", "2026-06-30", bondCount = 8)
            )
        )
        assertEquals("仅披露债券 8 只（无股票前十大）", bondOnly.unpenetrated.single().reason)

        val fofFund = fund(11, "fund_006000", "FOF基金", 100.0, 1.0)
        val both = PortfolioLookthroughCalculator.calculate(
            assets = listOf(fofFund),
            snapshots = mapOf(
                "fund_006000" to snapshot("006000", "2026-06-30", bondCount = 3, fofCount = 2)
            )
        )
        assertEquals(
            "仅披露债券 3 只 / FOF 2 只（无股票前十大）",
            both.unpenetrated.single().reason
        )
    }

    @Test
    fun `同一只港股直接持有与基金持有合并成一行`() {
        // 审查 P1-4：基金侧曾产出 hk00700、自持侧产出 HK00700，同一只标的拆成两行。
        val hkFund = fund(12, "fund_012345", "港股基金", 100.0, 1.0)
        val direct = stock(13, "HK00700", "腾讯控股（自持）", 100.0, 300.0, currency = "HKD")
        val result = PortfolioLookthroughCalculator.calculate(
            assets = listOf(hkFund, direct),
            snapshots = mapOf(
                "fund_012345" to snapshot(
                    "012345", "2026-06-30",
                    Triple("700", "腾讯控股", 10.0)
                )
            )
        )

        assertEquals(1, result.exposures.size)
        val tencent = result.exposures.single()
        assertEquals("hk00700", tencent.key)
        assertEquals("港股", tencent.market)
        assertEquals(10.0, tencent.sources.single().exposureCny, 1e-6)
        assertTrue(tencent.directHoldingCny > 0.0)
    }

    @Test
    fun `转债号段不被落成场外基金键`() {
        // 审查 P1-5：110/111/113/118 与场外基金号段重叠，normalizeSymbol 会落成 fund_。
        val result = PortfolioLookthroughCalculator.calculate(
            assets = listOf(fundA),
            snapshots = mapOf(
                "fund_110022" to snapshot(
                    "110022", "2026-06-30",
                    Triple("110059", "浦发转债", 1.0)
                )
            )
        )
        assertEquals("sh110059", result.exposures.single().key)
        assertEquals("可转债·沪", result.exposures.single().market)
    }

    @Test
    fun `零占比不产生空行_超过一百的占比归为异常`() {
        val zero = PortfolioLookthroughCalculator.calculate(
            assets = listOf(fundA),
            snapshots = mapOf(
                "fund_110022" to snapshot("110022", "2026-06-30", Triple("600519", "贵州茅台", 0.0))
            )
        )
        assertTrue(zero.exposures.isEmpty())
        assertEquals("持仓占比无效（0%）", zero.unpenetrated.single().reason)

        val abnormal = PortfolioLookthroughCalculator.calculate(
            assets = listOf(fundA),
            snapshots = mapOf(
                "fund_110022" to snapshot("110022", "2026-06-30", Triple("600519", "贵州茅台", 120.0))
            )
        )
        assertTrue(abnormal.exposures.isEmpty())
        assertEquals("持仓占比异常（>100%）", abnormal.unpenetrated.single().reason)
    }

    @Test
    fun `覆盖计数按去重标的而不是资产行`() {
        val sameFundA = fund(20, "fund_110022", "易方达消费行业股票", 10.0, 2.0)
        val sameFundB = fund(21, "fund_110022", "易方达消费行业股票", 20.0, 2.0, account = "另一账户")
        val result = PortfolioLookthroughCalculator.calculate(
            assets = listOf(sameFundA, sameFundB),
            snapshots = mapOf("fund_110022" to snapshotA)
        )

        assertEquals(1, result.totalFundCount)
        assertEquals(1, result.penetratedFundCount)
        // 两账户市值相加后再按占比算敞口：30 × 2 = 60；60 × 9.96% = 5.976
        assertEquals(5.976, result.exposures.first { it.key == "sh600519" }.totalExposureCny, 1e-6)
    }

    @Test
    fun `对账字段只统计基金前十大敞口`() {
        val direct = stock(30, "sh600519", "贵州茅台（自持）", 1.0, 1000.0)
        val result = PortfolioLookthroughCalculator.calculate(
            assets = listOf(fundA, fundB, direct),
            snapshots = mapOf(
                "fund_110022" to snapshotA,
                "fund_000961" to snapshotB
            )
        )

        assertEquals(400.0, result.fundMarketValueCny, 1e-6)
        // 19.92 + 14.42 + 10.00；自持 1000 不计入「基金前十大敞口」分母
        assertEquals(44.34, result.indirectExposureCny, 1e-6)
        assertEquals(44.34 / 400.0, result.coverageRatio!!, 1e-9)
    }
}
