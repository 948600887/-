package com.example.stockdiary.data.calculator

import com.example.stockdiary.database.Asset
import com.example.stockdiary.database.AssetType
import com.example.stockdiary.network.FundHoldingParser
import com.example.stockdiary.network.QdiiFundHoldings
import com.example.stockdiary.network.QdiiUnderlyingFund
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** QDII 基金中基金一层基金穿透（含境内 ETF 二次穿透）的计算口径。 */
class PortfolioLookthroughQdiiTest {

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

    private fun qdiiSnapshot(code: String, fundInvestmentPercent: Double = 94.67) =
        FundHoldingParser.Snapshot(
            fundCode = code,
            reportDate = "2026-09-30",
            stocks = emptyList(),
            bondCount = 0,
            fofCount = 0,
            fundType = "QDII-普通股票",
            indexCode = "",
            fundInvestmentPercent = fundInvestmentPercent,
            source = FundHoldingParser.SOURCE_ARCHIVE_FULL,
            fetchedAt = 0L
        )

    private fun etfSnapshot(
        code: String,
        vararg rows: Triple<String, String, Double>
    ): FundHoldingParser.Snapshot {
        val stocks = rows.map { (symbol, name, ratio) ->
            FundHoldingParser.StockHolding(
                code = symbol,
                name = name,
                ratioPercent = ratio,
                exchange = "1",
                indexCode = "",
                industry = "半导体"
            )
        }
        return FundHoldingParser.Snapshot(
            fundCode = code,
            reportDate = "2026-09-30",
            stocks = stocks,
            bondCount = 0,
            fofCount = 0,
            coveragePercent = stocks.sumOf { it.ratioPercent },
            source = FundHoldingParser.SOURCE_ARCHIVE_FULL,
            fetchedAt = 0L
        )
    }

    @Test
    fun `QDII拿到季报底层基金后列一层基金明细且不误算股票敞口`() {
        val qdii = fund(1, "sh501312", "华宝海外科技(QDII-LOF)A", 100.0, 2.0) // 市值 200
        val holdings = QdiiFundHoldings(
            fundCode = "501312",
            reportDate = "2026-09-30",
            funds = listOf(
                QdiiUnderlyingFund("ARK Innovation ETF", 18.72, "指数基金", "ARK"),
                QdiiUnderlyingFund("Invesco QQQ Trust Series 1", 5.33, "指数基金", "Invesco")
            )
        )

        val result = PortfolioLookthroughCalculator.calculate(
            assets = listOf(qdii),
            snapshots = mapOf("sh501312" to qdiiSnapshot("501312")),
            qdiiHoldings = mapOf("sh501312" to holdings)
        )

        val lookthrough = result.qdiiLookthroughs.single()
        assertEquals("sh501312", lookthrough.fundKey)
        assertEquals("2026-09-30", lookthrough.reportDate)
        assertEquals(2, lookthrough.funds.size)
        assertEquals(0, lookthrough.domesticPenetratedCount)
        assertEquals(2, lookthrough.fundOnlyCount)
        assertEquals(0.0, lookthrough.stockExposureCny, 1e-9)
        assertFalse(lookthrough.funds[0].penetratedToStocks)
        assertEquals(200.0 * 0.1872, lookthrough.funds[0].allocatedCny, 1e-6)
        assertEquals(200.0 * 0.0533, lookthrough.funds[1].allocatedCny, 1e-6)

        assertTrue(result.exposures.isEmpty())
        val row = result.unpenetrated.single()
        assertEquals(PortfolioLookthroughCalculator.LookthroughStatus.QDII_FOF_FUNDS, row.status)
        assertTrue(row.reason.contains("已披露底层基金 2 只"))
        assertTrue(row.reason.contains("仅到基金层"))
        assertEquals(200.0, result.unpenetratedValueCny, 1e-6)
        assertEquals(0.0, result.reconciliationGapCny, 1e-6)
    }

    @Test
    fun `QDII境内ETF继续穿透到股票_权重连乘且对账成立`() {
        val qdii = fund(2, "sh501225", "景顺长城全球半导体芯片(QDII-LOF)", 100.0, 10.0) // 市值 1000
        val holdings = QdiiFundHoldings(
            fundCode = "501225",
            reportDate = "2026-09-30",
            funds = listOf(
                QdiiUnderlyingFund("景顺长城中证芯片产业ETF", 6.64, "股票型", "景顺长城基金"),
                QdiiUnderlyingFund("VanEck Semiconductor ETF", 18.17, "股票型", "Van Eck")
            )
        )
        val domesticEtf = etfSnapshot(
            "159560",
            Triple("688981", "中芯国际", 10.0),
            Triple("002371", "北方华创", 8.0)
        )

        val result = PortfolioLookthroughCalculator.calculate(
            assets = listOf(qdii),
            snapshots = mapOf("sh501225" to qdiiSnapshot("501225", 93.73)),
            qdiiHoldings = mapOf("sh501225" to holdings),
            qdiiUnderlyingSnapshots = mapOf("159560" to domesticEtf)
        )

        val lookthrough = result.qdiiLookthroughs.single()
        assertEquals(1, lookthrough.domesticPenetratedCount)
        assertEquals(1, lookthrough.fundOnlyCount)
        assertTrue(lookthrough.funds[0].penetratedToStocks)
        assertEquals("159560", lookthrough.funds[0].resolvedDomesticCode)
        assertFalse(lookthrough.funds[1].penetratedToStocks)

        // 基金市值 1000 × 境内 ETF 占比 6.64% × 个股 10% = 6.64；另一只 8% = 5.312
        val smic = result.exposures.first { it.key == "sh688981" }
        assertEquals(6.64, smic.totalExposureCny, 1e-6)
        val naura = result.exposures.first { it.key == "sz002371" }
        assertEquals(5.312, naura.totalExposureCny, 1e-6)
        assertEquals(1000.0 * 0.0664 * (0.10 + 0.08), lookthrough.stockExposureCny, 1e-9)
        // 来源占比是按本 QDII 净值的有效占比 6.64% × 10% = 0.664%
        val source = smic.sources.single()
        assertEquals(0.664, source.ratioPercent, 1e-9)
        assertEquals("sh501225", source.fundSymbol)
        assertTrue(source.penetrationNote.orEmpty().contains("景顺长城中证芯片产业ETF"))

        // 有股票敞口 → 计入已穿透；未穿透的海外部分进「未披露明细」，对账缺口为 0
        assertEquals(1, result.penetratedFundCount)
        assertTrue(result.unpenetrated.isEmpty())
        assertEquals(1000.0, result.penetratedFundMarketValueCny, 1e-6)
        assertEquals(0.0, result.reconciliationGapCny, 1e-6)
        assertEquals(
            1000.0 - lookthrough.stockExposureCny,
            result.beyondTop10ValueCny,
            1e-6
        )
    }

    @Test
    fun `QDII境内ETF持仓取不到时仍列基金明细并进未穿透`() {
        val qdii = fund(3, "sh501225", "景顺长城全球半导体芯片(QDII-LOF)", 100.0, 10.0)
        val holdings = QdiiFundHoldings(
            fundCode = "501225",
            reportDate = "2026-09-30",
            funds = listOf(QdiiUnderlyingFund("华夏国证半导体芯片ETF", 6.63, "股票型", "华夏基金"))
        )
        val result = PortfolioLookthroughCalculator.calculate(
            assets = listOf(qdii),
            snapshots = mapOf("sh501225" to qdiiSnapshot("501225", 93.73)),
            qdiiHoldings = mapOf("sh501225" to holdings)
        )

        val lookthrough = result.qdiiLookthroughs.single()
        assertEquals(0, lookthrough.domesticPenetratedCount)
        assertEquals("159995", lookthrough.funds.single().resolvedDomesticCode)
        assertFalse(lookthrough.funds.single().penetratedToStocks)
        assertTrue(result.exposures.isEmpty())
        val row = result.unpenetrated.single()
        assertEquals(PortfolioLookthroughCalculator.LookthroughStatus.QDII_FOF_FUNDS, row.status)
        assertTrue(row.reason.contains("境内 ETF 持仓暂未取到"))
        assertEquals(1000.0, result.unpenetratedValueCny, 1e-6)
        assertEquals(0.0, result.reconciliationGapCny, 1e-6)
    }

    @Test
    fun `QDII底层基金占比合计超过100%时整只归未穿透`() {
        // P2-10 回归：QDII 分支此前缺合计守卫，60% + 50% 的异常披露会算出 >100% 的敞口
        val qdii = fund(4, "sh501312", "华宝海外科技(QDII-LOF)A", 100.0, 2.0) // 市值 200
        val holdings = QdiiFundHoldings(
            fundCode = "501312",
            reportDate = "2026-09-30",
            funds = listOf(
                QdiiUnderlyingFund("ARK Innovation ETF", 60.0, "指数基金", "ARK"),
                QdiiUnderlyingFund("Invesco QQQ Trust Series 1", 50.0, "指数基金", "Invesco")
            )
        )
        val result = PortfolioLookthroughCalculator.calculate(
            assets = listOf(qdii),
            snapshots = mapOf("sh501312" to qdiiSnapshot("501312")),
            qdiiHoldings = mapOf("sh501312" to holdings)
        )

        assertTrue("合计 110% 的异常披露不得产出任何敞口", result.exposures.isEmpty())
        assertTrue(result.qdiiLookthroughs.isEmpty())
        val row = result.unpenetrated.single()
        assertEquals(PortfolioLookthroughCalculator.LookthroughStatus.UNKNOWN, row.status)
        assertEquals("持仓占比合计异常（>100%）", row.reason)
        assertEquals(200.0, result.unpenetratedValueCny, 1e-6)
        assertEquals(0.0, result.reconciliationGapCny, 1e-6)
    }

    @Test
    fun `QDII嵌套境内ETF占比合计超过100%时不再穿透到股票`() {
        // P2-10 回归：嵌套目标 ETF 的 validStocks 混合异常行合计 >100% 时不得继续乘权重
        val qdii = fund(5, "sh501225", "景顺长城全球半导体芯片(QDII-LOF)", 100.0, 10.0)
        val holdings = QdiiFundHoldings(
            fundCode = "501225",
            reportDate = "2026-09-30",
            funds = listOf(QdiiUnderlyingFund("景顺长城中证芯片产业ETF", 6.64, "股票型", "景顺长城基金"))
        )
        val domesticEtf = etfSnapshot(
            "159560",
            Triple("688981", "中芯国际", 60.0),
            Triple("002371", "北方华创", 50.0)
        )
        val result = PortfolioLookthroughCalculator.calculate(
            assets = listOf(qdii),
            snapshots = mapOf("sh501225" to qdiiSnapshot("501225", 93.73)),
            qdiiHoldings = mapOf("sh501225" to holdings),
            qdiiUnderlyingSnapshots = mapOf("159560" to domesticEtf)
        )

        assertTrue("底层 ETF 合计 110% 属异常，不得再穿透出股票敞口", result.exposures.isEmpty())
        val lookthrough = result.qdiiLookthroughs.single()
        assertEquals(0, lookthrough.domesticPenetratedCount)
        assertFalse(lookthrough.funds.single().penetratedToStocks)
        assertEquals(0.0, lookthrough.stockExposureCny, 1e-9)
        val row = result.unpenetrated.single()
        assertEquals(PortfolioLookthroughCalculator.LookthroughStatus.QDII_FOF_FUNDS, row.status)
        assertEquals(0.0, result.reconciliationGapCny, 1e-6)
    }

    @Test
    fun `QDII指数联接目标ETF未取到时仍走季报穿透513180`() {
        // 013402 形态：指数型-海外股票 + HSTECH、无 etfCode（移动端限流拿不到），
        // 但资产配置给出基金投资 94.39%；季报底层基金「华夏恒生科技ETF（QDII）」映射 513180。
        val feeder = fund(4, "fund_013402", "华夏恒生科技ETF发起式联接(QDII)A", 100.0, 1.0)
        val snap = FundHoldingParser.Snapshot(
            fundCode = "013402",
            reportDate = "2026-09-30",
            stocks = emptyList(),
            bondCount = 0,
            fofCount = 0,
            fundType = "指数型-海外股票",
            indexCode = "HSTECH",
            fundInvestmentPercent = 94.39,
            source = FundHoldingParser.SOURCE_ARCHIVE_FULL,
            fetchedAt = 0L
        )
        val holdings = QdiiFundHoldings(
            fundCode = "013402",
            reportDate = "2026-09-30",
            funds = listOf(QdiiUnderlyingFund("华夏恒生科技ETF（QDII）", 94.39, "QDII", "华夏基金"))
        )
        val target = etfSnapshot(
            "513180",
            Triple("600519", "测试股", 10.0)
        )

        val result = PortfolioLookthroughCalculator.calculate(
            assets = listOf(feeder),
            snapshots = mapOf("fund_013402" to snap),
            qdiiHoldings = mapOf("fund_013402" to holdings),
            qdiiUnderlyingSnapshots = mapOf("513180" to target)
        )

        val lookthrough = result.qdiiLookthroughs.single()
        assertEquals(1, lookthrough.domesticPenetratedCount)
        assertEquals("513180", lookthrough.funds.single().resolvedDomesticCode)
        assertTrue(lookthrough.funds.single().penetratedToStocks)
        // 100 × 94.39% × 10% = 9.439
        assertEquals(9.439, result.exposures.single().totalExposureCny, 1e-6)
        assertEquals(1, result.penetratedFundCount)
        assertTrue(result.unpenetrated.isEmpty())
        assertEquals(0.0, result.reconciliationGapCny, 1e-6)
    }

    @Test
    fun `指数型QDII判定_无ETFCODE且高基金占比命中_有ETFCODE或境内指数不命中`() {
        val base = qdiiSnapshot("013402", 94.39).copy(
            fundType = "指数型-海外股票",
            indexCode = "HSTECH"
        )
        assertTrue("指数型海外联接 + 高基金占比 + 无 ETFCODE → 走季报底层基金", PortfolioLookthroughCalculator.isQdiiFundOfFunds(base))
        assertFalse("已有 ETFCODE 走既有联接路径", PortfolioLookthroughCalculator.isQdiiFundOfFunds(base.copy(etfCode = "513180")))
        assertFalse("境内指数联接不得被归成 QDII_FOF", PortfolioLookthroughCalculator.isQdiiFundOfFunds(
            base.copy(fundType = "指数型-股票", indexCode = "000300")
        ))
    }

    @Test
    fun `静默窗缺画像时三只基金仍按高基金投资占比识别QDII_FOF`() {
        // 2027-01-02 真机：161226 静默窗让 fetchFundProfile 拿不到 FTYPE/INDEXCODE，
        // 501312 / 501225 / 013402 的快照 fundType/indexCode 为空、reportDate 为空（档案空表）。
        // 只要资产配置接口的基金投资占比（94%+）拿到了，仍必须识别为 QDII-FOF。
        listOf("501312" to 94.67, "501225" to 93.72, "013402" to 94.39).forEach { (code, ratio) ->
            val snap = FundHoldingParser.Snapshot(
                fundCode = code,
                reportDate = "",
                stocks = emptyList(),
                bondCount = 0,
                fofCount = 0,
                fundType = "",
                indexCode = "",
                fundInvestmentPercent = ratio,
                source = FundHoldingParser.SOURCE_ARCHIVE_FULL,
                fetchedAt = 0L
            )
            assertTrue(
                "$code 缺画像也应识别为 QDII_FOF",
                PortfolioLookthroughCalculator.isQdiiFundOfFunds(snap)
            )
        }
    }

    @Test
    fun `缺画像的013402空快照拿到季报后仍走513180境内ETF穿透`() {
        val feeder = fund(5, "fund_013402", "华夏恒生科技ETF发起式联接(QDII)A", 100.0, 1.0)
        val degraded = FundHoldingParser.Snapshot(
            fundCode = "013402",
            reportDate = "",
            stocks = emptyList(),
            bondCount = 0,
            fofCount = 0,
            fundType = "",
            indexCode = "",
            fundInvestmentPercent = 94.39,
            source = FundHoldingParser.SOURCE_ARCHIVE_FULL,
            fetchedAt = 0L
        )
        val holdings = QdiiFundHoldings(
            fundCode = "013402",
            reportDate = "2026-09-30",
            funds = listOf(
                QdiiUnderlyingFund("华夏恒生科技ETF（QDII）", 94.39, "指数基金", "华夏基金")
            )
        )
        val domesticEtf = etfSnapshot(
            "513180",
            Triple("600519", "贵州茅台", 10.0)
        )

        val result = PortfolioLookthroughCalculator.calculate(
            assets = listOf(feeder),
            snapshots = mapOf("fund_013402" to degraded),
            qdiiHoldings = mapOf("fund_013402" to holdings),
            qdiiUnderlyingSnapshots = mapOf("513180" to domesticEtf)
        )

        val lookthrough = result.qdiiLookthroughs.single()
        assertEquals(1, lookthrough.domesticPenetratedCount)
        assertEquals("513180", lookthrough.funds.single().resolvedDomesticCode)
        assertTrue(lookthrough.funds.single().penetratedToStocks)
        assertTrue("缺画像快照也应产出股票敞口", result.exposures.isNotEmpty())
        assertEquals(100.0 * 0.9439 * 0.10, lookthrough.stockExposureCny, 1e-6)
    }
}
