package com.example.stockdiary.data.calculator

import com.example.stockdiary.database.Asset
import com.example.stockdiary.database.AssetType
import com.example.stockdiary.network.FundHoldingParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 未穿透归因的健壮性回归（2027-01-02 真机未穿透列表逐条核查）：
 * 1. 繁体资产名（白銀 / 黃金）不得让商品基金掉进债券画像；
 * 2. `FTYPE` 的商品 / REIT 是权威信号，不依赖名称关键词；
 * 3. REIT 按代码段（508xxx / 180xxx）兜底，不要求名字里带 REIT；
 * 4. 债券占比 <15% 的纯债基金按类型 / 名称归纯债，不再一律「无法判断」；
 * 5. 指数型海外股票不再限定 NDX100 / HSTECH 白名单。
 */
class PortfolioLookthroughClassificationTest {

    private fun calc(
        symbol: String,
        name: String,
        snapshot: FundHoldingParser.Snapshot
    ): PortfolioLookthroughCalculator.UnpenetratedFund {
        val key = LookthroughSymbolNormalizer.normalizeFund(symbol)
        val asset = Asset(
            id = 1,
            name = name,
            type = AssetType.FUND,
            symbol = symbol,
            account = "默认",
            balance = 100.0,
            purchasePrice = 1.0,
            currentPrice = 1.0
        )
        return PortfolioLookthroughCalculator.calculate(
            assets = listOf(asset),
            snapshots = mapOf(key to snapshot)
        ).unpenetrated.single()
    }

    private fun snapshot(
        code: String,
        bondCount: Int = 0,
        bondRatio: Double = 0.0,
        fundType: String = "",
        indexCode: String = "",
        reportDate: String = "2026-09-30"
    ) = FundHoldingParser.Snapshot(
        fundCode = code,
        reportDate = reportDate,
        stocks = emptyList(),
        bondCount = bondCount,
        fofCount = 0,
        bondRatioPercent = bondRatio,
        fundType = fundType,
        indexCode = indexCode,
        source = FundHoldingParser.SOURCE_ARCHIVE_FULL
    )

    @Test
    fun `繁体资产名白银被归商品QDII而不是纯债`() {
        val row = calc(
            "sz161226",
            "国投白銀LOF",
            snapshot("161226", bondCount = 5, bondRatio = 35.9)
        )
        assertEquals(PortfolioLookthroughCalculator.LookthroughStatus.COMMODITY_QDII, row.status)
        assertEquals("无股票前十大", row.reason)
    }

    @Test
    fun `繁体资产名黄金被归商品QDII而不是无法判断`() {
        val row = calc(
            "sz160719",
            "嘉实黃金LOF",
            snapshot("160719", bondCount = 1, bondRatio = 0.1)
        )
        assertEquals(PortfolioLookthroughCalculator.LookthroughStatus.COMMODITY_QDII, row.status)
    }

    @Test
    fun `FTYPE为商品时即使名称无关键词也归商品QDII`() {
        val row = calc(
            "fund_161226",
            "某期货基金",
            snapshot("161226", bondCount = 5, bondRatio = 35.9, fundType = "商品")
        )
        assertEquals(PortfolioLookthroughCalculator.LookthroughStatus.COMMODITY_QDII, row.status)

        val qdiiCommodity = calc(
            "fund_160719",
            "某基金A",
            snapshot("160719", bondCount = 1, bondRatio = 0.1, fundType = "QDII-商品")
        )
        assertEquals(
            PortfolioLookthroughCalculator.LookthroughStatus.COMMODITY_QDII,
            qdiiCommodity.status
        )
    }

    @Test
    fun `上海金ETF联接名称命中商品关键词`() {
        val row = calc(
            "fund_018392",
            "南方上海金ETF发起联接C",
            snapshot("018392", bondCount = 2, bondRatio = 4.62, fundType = "指数型-其他")
        )
        assertEquals(PortfolioLookthroughCalculator.LookthroughStatus.COMMODITY_QDII, row.status)
    }

    @Test
    fun `REIT按代码段识别_不要求名称含REIT`() {
        // 508080 北京亦庄 / 508085 恒泰租住：用户自起的名字不含 REIT，档案空表且移动端无明细
        val sh = calc("sh508080", "北京亦庄", snapshot("508080", reportDate = ""))
        assertEquals(PortfolioLookthroughCalculator.LookthroughStatus.REIT, sh.status)

        val sz = calc("sh508085", "恒泰租住", snapshot("508085", reportDate = ""))
        assertEquals(PortfolioLookthroughCalculator.LookthroughStatus.REIT, sz.status)

        // 深市 REITs 号段 180xxx
        val szReit = calc("sz180101", "产业园REIT", snapshot("180101", reportDate = ""))
        assertEquals(PortfolioLookthroughCalculator.LookthroughStatus.REIT, szReit.status)
    }

    @Test
    fun `FTYPE含REIT时即使代码非508或180也归REIT`() {
        val row = calc("fund_590001", "某产业园", snapshot("590001", fundType = "Reits"))
        assertEquals(PortfolioLookthroughCalculator.LookthroughStatus.REIT, row.status)
    }

    @Test
    fun `REIT代码带交易所后缀仍按代码段识别_非REIT段不受影响`() {
        // 券商导入常见 `508080.SH` 后缀形态：剥掉 .SH 后仍须按 508 段判成 REIT。
        val shSuffix = calc("508080.SH", "北京亦庄", snapshot("508080", reportDate = ""))
        assertEquals(PortfolioLookthroughCalculator.LookthroughStatus.REIT, shSuffix.status)

        // 513180（沪市恒生科技 ETF）不是 REIT 号段：即使带 .SH 后缀也不得误判成 REIT。
        val nonReitSuffix = calc("513180.SH", "恒生科技ETF", snapshot("513180", reportDate = ""))
        assertEquals(
            PortfolioLookthroughCalculator.LookthroughStatus.NO_STOCK_HOLDINGS,
            nonReitSuffix.status
        )
    }

    @Test
    fun `债券占比低于15的债券型基金按类型归纯债`() {
        val typed = calc(
            "fund_400030",
            "东方添益债券",
            snapshot("400030", bondCount = 3, bondRatio = 12.2, fundType = "债券型-长债")
        )
        assertEquals(PortfolioLookthroughCalculator.LookthroughStatus.PURE_BOND, typed.status)
        assertTrue(typed.reason.contains("债券 12.2%"))
    }

    @Test
    fun `静默窗无FTYPE时低占比债券基金按名称归纯债`() {
        val named = calc(
            "fund_001299",
            "兴业添利债券型证券投资基金",
            snapshot("001299", bondCount = 3, bondRatio = 14.2)
        )
        assertEquals(PortfolioLookthroughCalculator.LookthroughStatus.PURE_BOND, named.status)
    }

    @Test
    fun `名称含混合或股票时不按名称归纯债_仍无法判断`() {
        val mixed = calc(
            "fund_002000",
            "稳健增利偏债混合",
            snapshot("002000", bondCount = 2, bondRatio = 12.0)
        )
        assertEquals(PortfolioLookthroughCalculator.LookthroughStatus.UNKNOWN, mixed.status)
    }

    @Test
    fun `繁体转债名称与FTYPE可转债均归可转债基金`() {
        val byName = calc(
            "fund_003000",
            "某某轉債增強",
            snapshot("003000", bondCount = 5, bondRatio = 30.0)
        )
        assertEquals(
            PortfolioLookthroughCalculator.LookthroughStatus.CONVERTIBLE_BOND,
            byName.status
        )

        val byType = calc(
            "fund_003001",
            "某某增强债券",
            snapshot("003001", bondCount = 5, bondRatio = 8.5, fundType = "债券型-可转债")
        )
        assertEquals(
            PortfolioLookthroughCalculator.LookthroughStatus.CONVERTIBLE_BOND,
            byType.status
        )
    }

    @Test
    fun `指数型海外股票不再限定指数白名单_未知指数与无指数均归指数联接`() {
        val otherIndex = calc(
            "fund_012349",
            "天弘恒生科技ETF联接C",
            snapshot(
                "012349", bondCount = 1, bondRatio = 2.66,
                fundType = "指数型-海外股票", indexCode = "SPX"
            )
        )
        assertEquals(
            PortfolioLookthroughCalculator.LookthroughStatus.INDEX_FEEDER,
            otherIndex.status
        )
        assertTrue(otherIndex.reason.contains("指数型-海外股票"))
        assertTrue(otherIndex.reason.contains("SPX"))

        val noIndex = calc(
            "fund_012350",
            "某海外指数基金",
            snapshot("012350", bondCount = 1, bondRatio = 2.66, fundType = "指数型-海外股票")
        )
        assertEquals(
            PortfolioLookthroughCalculator.LookthroughStatus.INDEX_FEEDER,
            noIndex.status
        )
    }
}
