package com.example.stockdiary.data.calculator

import com.example.stockdiary.database.Asset
import com.example.stockdiary.database.AssetType
import com.example.stockdiary.network.FundHoldingParser
import com.example.stockdiary.network.FundHoldingTtlPolicy
import com.example.stockdiary.network.Sp500HoldingsCsvParser
import com.example.stockdiary.network.Sp500ProxyApi
import com.example.stockdiary.data.price.ExchangeRateManager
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
        fofCount: Int = 0,
        bondRatio: Double = 0.0,
        fofRatio: Double = 0.0,
        etfCode: String = "",
        etfName: String = "",
        fundType: String = "",
        fundTypeCode: String = "",
        indexCode: String = "",
        fundInvestmentPercent: Double = 0.0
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
        bondRatioPercent = bondRatio,
        fofRatioPercent = fofRatio,
        etfCode = etfCode,
        etfName = etfName,
        fundType = fundType,
        fundTypeCode = fundTypeCode,
        indexCode = indexCode,
        fundInvestmentPercent = fundInvestmentPercent,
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
        assertEquals("网络超时", missing.reason)
        assertEquals(
            PortfolioLookthroughCalculator.LookthroughStatus.FETCH_FAILED,
            missing.status
        )
        assertEquals(1, result.penetratedFundCount)
        assertEquals(2, result.totalFundCount)
        assertTrue(result.exposures.none { it.key == "fund_004972" })
        assertEquals(2, result.exposures.size)
    }

    @Test
    fun `有报告期但没有股票行归尚未披露`() {
        val result = PortfolioLookthroughCalculator.calculate(
            assets = listOf(fundA),
            snapshots = mapOf("fund_110022" to snapshot("110022", "2026-06-30"))
        )
        assertEquals(1, result.unpenetrated.size)
        assertEquals("报告期 2026-06-30", result.unpenetrated.first().reason)
        assertEquals(
            PortfolioLookthroughCalculator.LookthroughStatus.NOT_DISCLOSED,
            result.unpenetrated.first().status
        )
        assertTrue(result.exposures.isEmpty())
    }

    @Test
    fun `无报告期的空响应归无法判断而不是抓取失败或未披露`() {
        // 2026-12-18：解析器对「Success=true、Expansion 空、三类持仓都没有」返回
        // 空快照（reportDate=""）。它与「代码不存在」同形，只能归「无法判断」，
        // 不能硬说「未披露」，也不能算抓取失败（抓取本身是成功的）。
        val result = PortfolioLookthroughCalculator.calculate(
            assets = listOf(fundA),
            snapshots = mapOf("fund_110022" to snapshot("110022", ""))
        )
        assertEquals(1, result.unpenetrated.size)
        assertEquals("接口返回空，可能尚未披露或代码已失效", result.unpenetrated.first().reason)
        assertEquals(
            PortfolioLookthroughCalculator.LookthroughStatus.UNKNOWN,
            result.unpenetrated.first().status
        )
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
    fun `债券与FOF按占比归因而不是未披露`() {
        // 2026-12-18：占比（ZJZBL）消费后，纯债 / 二级债 / 可转债 / FOF 各自有画像。
        val pureBond = fund(10, "fund_004972", "纯债基金", 200.0, 2.0)
        val pure = PortfolioLookthroughCalculator.calculate(
            assets = listOf(pureBond),
            snapshots = mapOf(
                "fund_004972" to snapshot(
                    "004972", "2026-06-30", bondCount = 8, bondRatio = 92.0
                )
            )
        )
        assertEquals("债券 92.0%（无股票前十大）", pure.unpenetrated.single().reason)
        assertEquals(
            PortfolioLookthroughCalculator.LookthroughStatus.PURE_BOND,
            pure.unpenetrated.single().status
        )
        val composition = pure.compositions.single()
        assertEquals(PortfolioLookthroughCalculator.FundProfile.PURE_BOND, composition.profile)
        assertEquals(92.0, composition.bondRatioPercent, 1e-9)

        val fof = fund(11, "fund_006000", "FOF基金", 100.0, 1.0)
        val fofResult = PortfolioLookthroughCalculator.calculate(
            assets = listOf(fof),
            snapshots = mapOf(
                "fund_006000" to snapshot(
                    "006000", "2026-06-30", fofCount = 2, fofRatio = 95.0
                )
            )
        )
        assertEquals("基金 95.0%，底层基金未穿透", fofResult.unpenetrated.single().reason)
        assertEquals(
            PortfolioLookthroughCalculator.LookthroughStatus.FOF,
            fofResult.unpenetrated.single().status
        )
        assertEquals(
            PortfolioLookthroughCalculator.FundProfile.FOF,
            fofResult.compositions.single().profile
        )
    }

    @Test
    fun `二级债与可转债按股票占比和名称区分`() {
        val secondary = fund(12, "fund_002000", "稳健增利债券", 100.0, 1.0)
        val secondaryResult = PortfolioLookthroughCalculator.calculate(
            assets = listOf(secondary),
            snapshots = mapOf(
                "fund_002000" to snapshot(
                    "002000", "2026-06-30",
                    Triple("600519", "贵州茅台", 6.0),
                    bondCount = 5, bondRatio = 80.0
                )
            )
        )
        // 有股票行（6%）就算已穿透，但构成画像应归二级债。
        assertEquals(
            PortfolioLookthroughCalculator.FundProfile.SECONDARY_BOND,
            secondaryResult.compositions.single().profile
        )

        val convertible = fund(13, "fund_003000", "可转债增强债券", 100.0, 1.0)
        val convertibleResult = PortfolioLookthroughCalculator.calculate(
            assets = listOf(convertible),
            snapshots = mapOf(
                "fund_003000" to snapshot(
                    "003000", "2026-06-30", bondCount = 6, bondRatio = 88.0
                )
            )
        )
        assertEquals(
            PortfolioLookthroughCalculator.LookthroughStatus.CONVERTIBLE_BOND,
            convertibleResult.unpenetrated.single().status
        )
    }

    @Test
    fun `报文没给占比时退回按条数归因`() {
        val bondFund = fund(14, "fund_004972", "纯债基金", 200.0, 2.0)
        val result = PortfolioLookthroughCalculator.calculate(
            assets = listOf(bondFund),
            snapshots = mapOf(
                "fund_004972" to snapshot("004972", "2026-06-30", bondCount = 8)
            )
        )
        assertEquals("披露债券 8 只（未给出占比）", result.unpenetrated.single().reason)
        assertEquals(
            PortfolioLookthroughCalculator.LookthroughStatus.PURE_BOND,
            result.unpenetrated.single().status
        )
    }

    @Test
    fun `有占比但未达纯债门槛时显示真实占比而不是未给出占比`() {
        // 015299 形态：jjcc 全是 0% 打新行，zqcc 只有 1 条国债 3.03%。
        // 旧实现按条数兜底成「纯债基金」且文案写「未给出占比」；现在有占比就按占比写。
        val feederLike = fund(22, "fund_015299", "华夏纳斯达克100ETF发起式联接(QDII)A", 200.0, 2.0)
        val result = PortfolioLookthroughCalculator.calculate(
            assets = listOf(feederLike),
            snapshots = mapOf(
                "fund_015299" to snapshot(
                    "015299", "2026-06-30", bondCount = 1, bondRatio = 3.03
                )
            )
        )

        val row = result.unpenetrated.single()
        assertEquals("债券 3.0%（无股票前十大）", row.reason)
        assertEquals(PortfolioLookthroughCalculator.LookthroughStatus.UNKNOWN, row.status)
        // 与「纯债基金」区分开：3% 债券不足以定性
        assertTrue(row.status != PortfolioLookthroughCalculator.LookthroughStatus.PURE_BOND)
    }

    @Test
    fun `QDII基金中基金按基金投资占比归因且市值仍进未穿透`() {
        val qdiiFof = fund(23, "fund_501312", "华宝海外科技股票(QDII-LOF)A", 100.0, 2.1473)
        val result = PortfolioLookthroughCalculator.calculate(
            assets = listOf(qdiiFof),
            snapshots = mapOf(
                "fund_501312" to snapshot(
                    "501312", "2026-09-30",
                    fundType = "QDII-普通股票",
                    fundInvestmentPercent = 94.67
                ).copy(source = FundHoldingParser.SOURCE_ARCHIVE_FULL)
            )
        )

        val row = result.unpenetrated.single()
        assertEquals(
            PortfolioLookthroughCalculator.LookthroughStatus.QDII_FOF,
            row.status
        )
        assertEquals("持有海外基金/ETF 约 94.7%，底层未公开", row.reason)
        assertEquals(214.73, result.unpenetratedValueCny, 1e-6)
        // 对账恒等式不变：未穿透市值把这只基金完整解释掉
        assertEquals(0.0, result.reconciliationGapCny, 1e-6)
        assertTrue(result.exposures.isEmpty())
    }

    @Test
    fun `指数型海外股票命中NDX100时归指数联接而不是债券`() {
        val indexFeeder = fund(24, "fund_015299", "华夏纳斯达克100ETF发起式联接(QDII)A", 200.0, 2.0)
        val result = PortfolioLookthroughCalculator.calculate(
            assets = listOf(indexFeeder),
            snapshots = mapOf(
                "fund_015299" to snapshot(
                    "015299", "2026-06-30",
                    bondCount = 1, bondRatio = 3.03,
                    etfCode = "513300",
                    fundType = "指数型-海外股票",
                    indexCode = "NDX100"
                ).copy(source = FundHoldingParser.SOURCE_ARCHIVE_BOND)
            ),
            penetrationPaths = mapOf(
                "fund_015299" to LookthroughEtfResolver.Path(
                    etfCode = "513300",
                    etfName = "纳斯达克ETF华夏",
                    fallbackReason = "目标 ETF 未披露股票持仓",
                    fallbackKind = LookthroughEtfResolver.FallbackKind.TARGET_NO_HOLDINGS
                )
            )
        )

        val row = result.unpenetrated.single()
        assertEquals(
            PortfolioLookthroughCalculator.LookthroughStatus.INDEX_FEEDER,
            row.status
        )
        assertTrue(row.reason.contains("NDX100"))
        assertTrue(row.reason.contains("联接目标未取到"))
    }

    @Test
    fun `零股票行加目标ETF无股票行回落时仍按商品QDII债券归因`() {
        // 目标 ETF 拿到了但没有股票行：不是取数失败，不能把基金本身归成抓取失败。
        val commodity = fund(30, "fund_000217", "黄金QDII", 100.0, 2.0)
        val commodityResult = PortfolioLookthroughCalculator.calculate(
            assets = listOf(commodity),
            snapshots = mapOf("fund_000217" to snapshot("000217", "2026-06-30")),
            penetrationPaths = mapOf(
                "fund_000217" to LookthroughEtfResolver.Path(
                    etfCode = "518880",
                    etfName = "黄金ETF",
                    fallbackReason = "目标 ETF 未披露股票持仓",
                    fallbackKind = LookthroughEtfResolver.FallbackKind.TARGET_NO_HOLDINGS
                )
            )
        )
        assertEquals(
            PortfolioLookthroughCalculator.LookthroughStatus.COMMODITY_QDII,
            commodityResult.unpenetrated.single().status
        )

        val bond = fund(31, "fund_004972", "纯债基金", 100.0, 2.0)
        val bondResult = PortfolioLookthroughCalculator.calculate(
            assets = listOf(bond),
            snapshots = mapOf(
                "fund_004972" to snapshot("004972", "2026-06-30", bondCount = 8, bondRatio = 92.0)
            ),
            penetrationPaths = mapOf(
                "fund_004972" to LookthroughEtfResolver.Path(
                    etfCode = "511010",
                    etfName = "国债ETF",
                    fallbackReason = "目标 ETF 未披露股票持仓",
                    fallbackKind = LookthroughEtfResolver.FallbackKind.TARGET_NO_HOLDINGS
                )
            )
        )
        assertEquals(
            PortfolioLookthroughCalculator.LookthroughStatus.PURE_BOND,
            bondResult.unpenetrated.single().status
        )
    }

    @Test
    fun `真正的目标ETF取数失败仍判抓取失败`() {
        val feeder = fund(32, "fund_012345", "某某ETF联接A", 100.0, 2.0)
        val result = PortfolioLookthroughCalculator.calculate(
            assets = listOf(feeder),
            snapshots = mapOf("fund_012345" to snapshot("012345", "2026-06-30")),
            penetrationPaths = mapOf(
                "fund_012345" to LookthroughEtfResolver.Path(
                    etfCode = "515080",
                    etfName = "中证500ETF",
                    fallbackReason = "HTTP 502",
                    fallbackKind = LookthroughEtfResolver.FallbackKind.FETCH_FAILED
                )
            )
        )
        val row = result.unpenetrated.single()
        assertEquals(PortfolioLookthroughCalculator.LookthroughStatus.FETCH_FAILED, row.status)
        assertTrue(row.reason.contains("抓取失败"))
    }

    @Test
    fun `零市值自持不产生空来源行`() {
        val result = PortfolioLookthroughCalculator.calculate(
            assets = listOf(stock(1, "sh600000", "零市值股票", 0.0, 0.0)),
            snapshots = emptyMap()
        )
        assertTrue(
            "零市值自持不应产生 origins / sources 全空的 ¥0.00 行",
            result.exposures.isEmpty()
        )
    }

    @Test
    fun `持仓占比超过100的档案异常报文提示占比异常而不是无股票持仓`() {
        val result = PortfolioLookthroughCalculator.calculate(
            assets = listOf(fund(37, "fund_110022", "异常持仓基金", 100.0, 1.0)),
            snapshots = mapOf(
                "fund_110022" to snapshot(
                    "110022", "2026-06-30",
                    Triple("600519", "贵州茅台", 150.0)
                ).copy(source = FundHoldingParser.SOURCE_ARCHIVE_FULL)
            )
        )
        val row = result.unpenetrated.single()
        assertEquals(PortfolioLookthroughCalculator.LookthroughStatus.UNKNOWN, row.status)
        assertTrue("应提示占比异常: ${row.reason}", row.reason.contains("占比异常"))
        assertTrue("不得说成无股票持仓: ${row.reason}", !row.reason.contains("无股票持仓"))
    }

    @Test
    fun `货币基金按FTYPE或FUNDTYPE或万份收益识别_纯债不误归`() {
        val byTypeText = fund(33, "fund_004972", "长城收益宝货币A", 100.0, 1.0)
        val typeTextResult = PortfolioLookthroughCalculator.calculate(
            assets = listOf(byTypeText),
            snapshots = mapOf(
                "fund_004972" to snapshot(
                    "004972", "2026-06-30",
                    bondCount = 10, bondRatio = 100.0,
                    fundType = "货币型-普通货币"
                )
            )
        )
        val typeTextRow = typeTextResult.unpenetrated.single()
        assertEquals(PortfolioLookthroughCalculator.LookthroughStatus.MONEY_FUND, typeTextRow.status)
        assertTrue(typeTextRow.reason.contains("每万份收益"))
        assertTrue(typeTextResult.compositions.isEmpty())

        val byTypeCode = fund(34, "fund_004973", "某货币基金", 100.0, 1.0)
        val typeCodeResult = PortfolioLookthroughCalculator.calculate(
            assets = listOf(byTypeCode),
            snapshots = mapOf(
                "fund_004973" to snapshot(
                    "004973", "2026-06-30",
                    bondCount = 10, bondRatio = 100.0,
                    fundTypeCode = "005"
                )
            )
        )
        assertEquals(
            PortfolioLookthroughCalculator.LookthroughStatus.MONEY_FUND,
            typeCodeResult.unpenetrated.single().status
        )

        val byIncome = fund(35, "fund_004974", "某货币基金", 100.0, 1.0)
            .copy(millionCopiesIncome = 0.2812)
        val incomeResult = PortfolioLookthroughCalculator.calculate(
            assets = listOf(byIncome),
            snapshots = mapOf(
                "fund_004974" to snapshot("004974", "2026-06-30")
            )
        )
        assertEquals(
            PortfolioLookthroughCalculator.LookthroughStatus.MONEY_FUND,
            incomeResult.unpenetrated.single().status
        )

        // 真·纯债基金（债券型、FUNDTYPE=003、无万份收益）不得被误归成货币基金
        val pureBond = fund(36, "fund_004975", "纯债基金", 100.0, 1.0)
        val bondResult = PortfolioLookthroughCalculator.calculate(
            assets = listOf(pureBond),
            snapshots = mapOf(
                "fund_004975" to snapshot(
                    "004975", "2026-06-30",
                    bondCount = 8, bondRatio = 92.0,
                    fundType = "债券型-长债",
                    fundTypeCode = "003"
                )
            )
        )
        assertEquals(
            PortfolioLookthroughCalculator.LookthroughStatus.PURE_BOND,
            bondResult.unpenetrated.single().status
        )
    }

    @Test
    fun `LOF场内外同码在穿透层合并成一条未穿透行`() {
        // 同一只 501312 既以场外份额 fund_501312、又以场内 sh501312 出现在资产表里：
        // 穿透层必须按 6 位代码合并，只产出一条未穿透行，市值相加。
        val otc = fund(25, "fund_501312", "华宝海外科技(QDII-LOF)A", 100.0, 1.0)
        val exchange = fund(26, "sh501312", "华宝海外科技(QDII-LOF)A", 50.0, 2.0)
        val lofSnapshot = snapshot(
            "501312", "2026-09-30",
            fundType = "QDII-普通股票",
            fundInvestmentPercent = 94.67
        ).copy(source = FundHoldingParser.SOURCE_ARCHIVE_FULL)

        val result = PortfolioLookthroughCalculator.calculate(
            assets = listOf(otc, exchange),
            snapshots = mapOf("sh501312" to lofSnapshot)
        )

        assertEquals(1, result.unpenetrated.size)
        val row = result.unpenetrated.single()
        assertEquals("sh501312", row.fundSymbol)
        assertEquals(200.0, row.marketValueCny, 1e-6)
        assertEquals(1, result.totalFundCount)
        assertEquals(0.0, result.reconciliationGapCny, 1e-6)
    }

    @Test
    fun `REIT与商品QDII各有独立状态`() {
        val reit = fund(15, "fund_508000", "华夏中国交建REIT", 100.0, 3.0)
        val reitResult = PortfolioLookthroughCalculator.calculate(
            assets = listOf(reit),
            snapshots = mapOf("fund_508000" to snapshot("508000", "2026-06-30"))
        )
        assertEquals(
            PortfolioLookthroughCalculator.LookthroughStatus.REIT,
            reitResult.unpenetrated.single().status
        )

        val commodity = fund(16, "fund_000217", "黄金QDII", 100.0, 2.0)
        val commodityResult = PortfolioLookthroughCalculator.calculate(
            assets = listOf(commodity),
            snapshots = mapOf("fund_000217" to snapshot("000217", "2026-06-30"))
        )
        assertEquals(
            PortfolioLookthroughCalculator.LookthroughStatus.COMMODITY_QDII,
            commodityResult.unpenetrated.single().status
        )
    }

    @Test
    fun `代码形态不对归代码无效且不发请求也能区分`() {
        val badCode = fund(17, "ABC123", "代码录错的基金", 100.0, 1.0)
        val result = PortfolioLookthroughCalculator.calculate(
            assets = listOf(badCode),
            snapshots = emptyMap()
        )
        val item = result.unpenetrated.single()
        assertEquals("不是 6 位数字基金代码，未发起请求", item.reason)
        assertEquals(
            PortfolioLookthroughCalculator.LookthroughStatus.INVALID_CODE,
            item.status
        )
    }

    @Test
    fun `经目标ETF穿透时报告期与来源标注都用目标ETF`() {
        val feeder = fund(18, "fund_012345", "某某ETF联接A", 100.0, 2.0)
        val etfSnapshot = FundHoldingParser.Snapshot(
            fundCode = "515080",
            reportDate = "2026-06-30",
            stocks = listOf(
                FundHoldingParser.StockHolding(
                    code = "600519", name = "贵州茅台", ratioPercent = 10.0,
                    exchange = "1", indexCode = "", industry = "食品饮料"
                )
            ),
            bondCount = 0,
            fofCount = 0,
            etfCode = "", // 只穿一层：目标 ETF 自己再带 ETFCODE 也不往下
            fetchedAt = 0L
        )
        val result = PortfolioLookthroughCalculator.calculate(
            assets = listOf(feeder),
            snapshots = mapOf("fund_012345" to etfSnapshot),
            penetrationPaths = mapOf(
                "fund_012345" to LookthroughEtfResolver.Path(
                    etfCode = "515080",
                    etfName = "中证500ETF",
                    etfRatioPercent = 90.0,
                    fallbackReason = null
                )
            )
        )

        assertEquals(1, result.etfPenetratedFundCount)
        assertEquals(0, result.etfFallbackFundCount)
        val source = result.exposures.single().sources.single()
        assertEquals(
            "经目标 ETF 中证500ETF 穿透（按持有目标 ETF 90.0% 缩放）",
            source.penetrationNote
        )
        assertEquals("2026-06-30", result.reportDateRange)
    }

    @Test
    fun `目标ETF失败时回落直接持股并标注原因`() {
        val feeder = fund(19, "fund_012345", "某某ETF联接A", 100.0, 2.0)
        val ownSnapshot = snapshot(
            "012345", "2026-03-31",
            Triple("600519", "贵州茅台", 3.0),
            etfCode = "515080",
            etfName = "中证500ETF"
        )
        val result = PortfolioLookthroughCalculator.calculate(
            assets = listOf(feeder),
            snapshots = mapOf("fund_012345" to ownSnapshot),
            penetrationPaths = mapOf(
                "fund_012345" to LookthroughEtfResolver.Path(
                    etfCode = "515080",
                    etfName = "中证500ETF",
                    fallbackReason = "HTTP 502"
                )
            )
        )

        assertEquals(0, result.etfPenetratedFundCount)
        assertEquals(1, result.etfFallbackFundCount)
        val source = result.exposures.single().sources.single()
        assertEquals("目标 ETF 中证500ETF 未取到，回落本基金前十大", source.penetrationNote)
        // 回落用的是本基金自己的报告期，不能假装成目标 ETF 的
        assertEquals("2026-03-31", result.reportDateRange)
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

    @Test
    fun `敞口加前十大之外加未穿透等于基金市值`() {
        // 2026-12-19 线上缺口：前十大敞口 + 未穿透 比基金市值少了一大截，
        // 少掉的是「已穿透基金里前十大之外的仓位」。必须显式列第三项且对账为 0。
        val bond = fund(40, "fund_004972", "纯债基金", 200.0, 2.0) // 市值 400，无股票行
        val result = PortfolioLookthroughCalculator.calculate(
            assets = listOf(fundA, bond),
            snapshots = mapOf(
                "fund_110022" to snapshotA,
                "fund_004972" to snapshot("004972", "2026-06-30", bondRatio = 92.0)
            )
        )

        assertEquals(600.0, result.fundMarketValueCny, 1e-6)
        assertEquals(34.34, result.indirectExposureCny, 1e-6)
        assertEquals(200.0, result.penetratedFundMarketValueCny, 1e-6)
        assertEquals(200.0 - 34.34, result.beyondTop10ValueCny, 1e-6)
        assertEquals(400.0, result.unpenetratedValueCny, 1e-6)
        assertEquals(0.0, result.reconciliationGapCny, 1e-6)
        // 三项相加 = 基金市值
        assertEquals(
            result.fundMarketValueCny,
            result.indirectExposureCny + result.beyondTop10ValueCny + result.unpenetratedValueCny,
            1e-6
        )
    }

    @Test
    fun `覆盖卡只统计真正的目标ETF回落`() {
        // Path 只在「有可用目标 ETF 代码」时才会生成；这里用真实回落路径计数，
        // 没有 Path 的非联接基金不会被算进「N 只回落」。
        val result = PortfolioLookthroughCalculator.calculate(
            assets = listOf(fundA, fundB),
            snapshots = mapOf(
                "fund_110022" to snapshotA,
                "fund_000961" to snapshotB
            ),
            penetrationPaths = mapOf(
                "fund_110022" to LookthroughEtfResolver.Path(
                    etfCode = "515080",
                    etfName = "中证500ETF",
                    fallbackReason = "HTTP 502"
                )
            )
        )

        assertEquals(0, result.etfPenetratedFundCount)
        assertEquals(1, result.etfFallbackFundCount)
        val maotaiSources = result.exposures.first { it.key == "sh600519" }.sources
        val fromFallback = maotaiSources.first { it.fundSymbol == "fund_110022" }
        val fromNormal = maotaiSources.first { it.fundSymbol == "fund_000961" }
        assertEquals("目标 ETF 中证500ETF 未取到，回落本基金前十大", fromFallback.penetrationNote)
        // 另一只基金没有 Path，来源行不得出现任何「目标 ETF」文案
        assertEquals(null, fromNormal.penetrationNote)
    }

    @Test
    fun `档案空表按无股票持仓归因且不计入全量`() {
        val emptyArchive = snapshot("110022", "")
            .copy(source = FundHoldingParser.SOURCE_ARCHIVE_FULL)

        val result = PortfolioLookthroughCalculator.calculate(
            assets = listOf(fundA),
            snapshots = mapOf("fund_110022" to emptyArchive)
        )

        val row = result.unpenetrated.single()
        assertEquals(
            PortfolioLookthroughCalculator.LookthroughStatus.NO_STOCK_HOLDINGS,
            row.status
        )
        assertEquals("源端本身无披露（档案与移动端均无明细）", row.reason)
        // 覆盖率卡：空表单列「无股票持仓」，不能再被算进「全量」
        assertEquals("无股票持仓 1 只", result.sourceSummary)
        assertEquals(0, result.fullHoldingsFundCount)
        assertTrue(result.exposures.isEmpty())
    }

    @Test
    fun `档案有报告期但无明细时不再谎称档案返回空表`() {
        // 有报告期 = 档案**确实回了**这一期，只是没有可用行：不能说成「档案返回空表」，
        // 也不能说成「档案与移动端均无明细」（移动端这一步在这里并没有被走到）。
        val emptyPeriod = snapshot("110022", "2026-06-30")
            .copy(source = FundHoldingParser.SOURCE_ARCHIVE_FULL)

        val result = PortfolioLookthroughCalculator.calculate(
            assets = listOf(fundA),
            snapshots = mapOf("fund_110022" to emptyPeriod)
        )

        val row = result.unpenetrated.single()
        assertEquals(
            PortfolioLookthroughCalculator.LookthroughStatus.NO_STOCK_HOLDINGS,
            row.status
        )
        assertEquals("档案无股票 / 债券明细（报告期 2026-06-30）", row.reason)
    }

    @Test
    fun `二次穿透说明带持有比例_未取得时明确标注按100%估算`() {
        val scaled = snapshot("110022", "2026-06-30", Triple("600519", "贵州茅台", 8.96))
        val withRatio = PortfolioLookthroughCalculator.calculate(
            assets = listOf(fundA),
            snapshots = mapOf("fund_110022" to scaled),
            penetrationPaths = mapOf(
                "fund_110022" to LookthroughEtfResolver.Path(
                    etfCode = "510300",
                    etfName = "沪深300ETF",
                    etfRatioPercent = 90.0
                )
            )
        )
        assertEquals(
            "经目标 ETF 沪深300ETF 穿透（按持有目标 ETF 90.0% 缩放）",
            withRatio.exposures.single().sources.single().penetrationNote
        )

        val noRatio = PortfolioLookthroughCalculator.calculate(
            assets = listOf(fundA),
            snapshots = mapOf("fund_110022" to scaled),
            penetrationPaths = mapOf(
                "fund_110022" to LookthroughEtfResolver.Path(
                    etfCode = "510300",
                    etfName = "沪深300ETF"
                )
            )
        )
        // 拿不到比例时「不缩放」必须在来源行里说出来，不能静默按 100%
        assertEquals(
            "经目标 ETF 沪深300ETF 穿透（未取得持有比例，按目标 ETF 100% 持仓估算）",
            noRatio.exposures.single().sources.single().penetrationNote
        )
    }

    @Test
    fun `数据来源把限流回落与真正前十大分开`() {
        val throttled = snapshot("110022", "2026-06-30", Triple("600519", "贵州茅台", 9.96))
            .copy(source = FundHoldingParser.SOURCE_MOBILE, archiveThrottled = true)
        val normal = snapshot("000961", "2026-06-30", Triple("600519", "贵州茅台", 5.0))
            .copy(source = FundHoldingParser.SOURCE_MOBILE)

        val result = PortfolioLookthroughCalculator.calculate(
            assets = listOf(fundA, fundB),
            snapshots = mapOf("fund_110022" to throttled, "fund_000961" to normal)
        )

        assertEquals(1, result.throttledFallbackCount)
        assertEquals("前十大 2 只（其中 1 只因档案限流回落）", result.sourceSummary)
    }

    @Test
    fun `没有限流回落时数据来源不带限流文案`() {
        val result = PortfolioLookthroughCalculator.calculate(
            assets = listOf(fundA, fundB),
            snapshots = mapOf(
                "fund_110022" to snapshotA,
                "fund_000961" to snapshotB.copy(source = FundHoldingParser.SOURCE_MOBILE)
            )
        )

        assertEquals(0, result.throttledFallbackCount)
        // 两份快照都回落移动端（默认来源），但都不是「被限流」→ 不带限流文案
        assertEquals("前十大 2 只", result.sourceSummary)
    }

    @Test
    fun `限流回落给出具体重试时刻`() {
        val fetchedAt = 1_700_000_000_000L
        val throttled = snapshotA.copy(
            source = FundHoldingParser.SOURCE_MOBILE,
            archiveThrottled = true,
            fetchedAt = fetchedAt
        )

        val result = PortfolioLookthroughCalculator.calculate(
            assets = listOf(fundA),
            snapshots = mapOf("fund_110022" to throttled)
        )

        assertEquals(
            fetchedAt + FundHoldingTtlPolicy.THROTTLED_TTL_MS,
            result.throttledRetryAtMillis
        )
    }

    @Test
    fun `待补抓单独计数_不冒充失败且不破坏对账`() {
        val result = PortfolioLookthroughCalculator.calculate(
            assets = listOf(fundA, fundB),
            snapshots = mapOf("fund_110022" to snapshotA),
            pendingKeys = setOf("fund_000961")
        )

        assertEquals(1, result.pendingFundCount)
        assertEquals(200.0, result.pendingValueCny, 1e-6)
        // 没轮到的基金不进未穿透列表（它不是失败，下一轮会补）
        assertTrue(result.unpenetrated.none { it.fundSymbol == "fund_000961" })
        assertEquals(0.0, result.reconciliationGapCny, 1e-6)
        assertEquals(1, result.penetratedFundCount)
        assertEquals(2, result.totalFundCount)
    }

    @Test
    fun `二次穿透说明标注目标ETF是仅前十大`() {
        val scaled = snapshot("110022", "2026-06-30", Triple("600519", "贵州茅台", 8.96))

        val result = PortfolioLookthroughCalculator.calculate(
            assets = listOf(fundA),
            snapshots = mapOf("fund_110022" to scaled),
            penetrationPaths = mapOf(
                "fund_110022" to LookthroughEtfResolver.Path(
                    etfCode = "510300",
                    etfName = "沪深300ETF",
                    etfRatioPercent = 90.0,
                    targetSource = FundHoldingParser.SOURCE_MOBILE
                )
            )
        )

        // 目标 ETF 自己也只有前十大时必须标出来，否则会被误读成「已穿全量」
        assertEquals(
            "经目标 ETF 沪深300ETF 穿透（按持有目标 ETF 90.0% 缩放）（目标 ETF 仅前十大）",
            result.exposures.single().sources.single().penetrationNote
        )
    }

    // ---------------------------------------------------------------- 标普500 代理

    private fun crypto(id: Long, symbol: String, balance: Double, price: Double) = Asset(
        id = id,
        name = symbol,
        type = AssetType.CRYPTO,
        symbol = symbol,
        account = "币安",
        balance = balance,
        currentPrice = price,
        currency = "CNY"
    )

    private fun proxySnapshot(vararg rows: Pair<String, Double>) = Sp500ProxyApi.Snapshot(
        holdings = rows.map { (ticker, weight) ->
            Sp500HoldingsCsvParser.Holding(ticker = ticker, name = ticker, weightPercent = weight)
        }.sortedByDescending { it.weightPercent },
        asOfDate = "2026-12-18",
        fetchedAt = 0L
    )

    @Test
    fun `代理表类别股 BRK B 与自持 usBRK_B 合并为同一行`() {
        val spy = crypto(50, "SPY", balance = 0.01, price = 7000.0) // 市值 70
        val brk = stock(51, "usBRK.B", "伯克希尔B", balance = 1.0, price = 500.0)
        val result = PortfolioLookthroughCalculator.calculate(
            assets = listOf(brk, spy),
            snapshots = emptyMap(),
            proxySnapshot = proxySnapshot("BRK B" to 1.69, "AAPL" to 7.79)
        )

        // 代理表里的 "BRK B" 归一成 usBRK.B，与自持 usBRK.B 合并（不是两行）
        val row = result.exposures.first { it.key == "usBRK.B" }
        assertEquals(500.0, row.directHoldingCny, 1e-6)
        assertEquals(70.0 * 0.0169, row.proxyExposureCny, 1e-6)
        assertEquals(500.0 + 70.0 * 0.0169, row.totalExposureCny, 1e-6)
        assertEquals(1.69, row.proxyWeightPercent, 1e-9)
        assertEquals(2, row.origins.size)
        assertEquals("美股", row.market)
    }

    @Test
    fun `代理成分并入主列表_分母含代理市值且恒等式成立`() {
        val spy = crypto(50, "SPY", balance = 0.0145, price = 7000.0) // 市值 101.5
        val result = PortfolioLookthroughCalculator.calculate(
            assets = listOf(fundA, spy),
            snapshots = mapOf("fund_110022" to snapshotA),
            proxySnapshot = proxySnapshot("AAPL" to 60.0, "NVDA" to 39.87)
        )

        assertEquals(101.5, result.proxyMarketValueCny, 1e-6)
        assertEquals(101.5 * 0.9987, result.proxyExposureCny, 1e-6)
        assertEquals(99.87, result.proxyCoveragePercent, 1e-9)
        assertEquals("2026-12-18", result.proxyAsOf)
        assertEquals("IVV", result.proxySource)

        // 代理成分不再单列卡片：它就是主列表里的一行（按归一键 usAAPL），
        // 敞口 = 代理市值 × 权重，并在 origins 里标出代理来源。
        val aapl = result.exposures.first { it.key == "usAAPL" }
        assertEquals(101.5 * 0.60, aapl.totalExposureCny, 1e-6)
        assertEquals(101.5 * 0.60, aapl.proxyExposureCny, 1e-6)
        assertEquals(60.0, aapl.proxyWeightPercent, 1e-9)
        assertEquals("标普500 代理权重（IVV，2026-12-18）", aapl.origins.single().label)
        assertEquals(101.5 * 0.60, aapl.origins.single().amountCny, 1e-6)
        // 主列表整体按金额降序（代理行与基金行同一个排序键）
        assertEquals(
            result.exposures.sortedByDescending { it.totalExposureCny },
            result.exposures
        )
        assertEquals("usNVDA", result.exposures[1].key)

        // 基金口径不受代理影响：代理不并入 indirectExposure，也不进基金市值
        assertEquals(200.0, result.fundMarketValueCny, 1e-6)
        assertEquals(34.34, result.indirectExposureCny, 1e-6)

        // 分子含代理敞口，分母就必须含代理市值，否则比例虚高
        assertEquals(301.5, result.exposureDenominatorCny, 1e-6)
        assertEquals((34.34 + 101.5 * 0.9987) / 301.5, result.coverageRatio!!, 1e-9)
        assertTrue(result.coverageRatio!! <= 1.0)

        // 恒等式：基金市值 + 代理市值 = 已归因敞口 + 未归因四项
        assertEquals(
            result.exposureDenominatorCny,
            result.attributedExposureCny + result.unattributedValueCny,
            1e-6
        )
        assertEquals(0.0, result.reconciliationGapCny, 1e-6)
        // 代理权重不足 100% 的残差单列，**不**混进基金口径的未披露明细
        assertEquals(101.5 * 0.0013, result.proxyResidualCny, 1e-6)
        assertEquals(200.0 - 34.34, result.beyondTop10ValueCny, 1e-6)
    }

    @Test
    fun `同一只美股的自持_基金实盘_代理权重合并成一行且三部分来源分别标出`() {
        val aaplHeld = stock(56, "AAPL", "苹果（自持）", 0.2, 1000.0) // 市值 200
        val aaplInFund = snapshot("110022", "2026-06-30", Triple("AAPL", "苹果", 10.0))
        val spy = crypto(57, "SPY", balance = 1.0, price = 100.0) // 代理市值 100

        val result = PortfolioLookthroughCalculator.calculate(
            assets = listOf(fundA, aaplHeld, spy),
            snapshots = mapOf("fund_110022" to aaplInFund),
            proxySnapshot = proxySnapshot("AAPL" to 6.0)
        )

        val row = result.exposures.single { it.key == "usAAPL" }
        // 基金实盘 200 × 10% = 20；自持 200；代理 100 × 6% = 6
        assertEquals(20.0, row.sources.single().exposureCny, 1e-6)
        assertEquals(200.0, row.directHoldingCny, 1e-6)
        assertEquals(6.0, row.proxyExposureCny, 1e-6)
        assertEquals(226.0, row.totalExposureCny, 1e-6)
        // 三部分来源分别标出，不是相加后只写一个来源
        assertEquals(3, row.origins.size)
        assertEquals("自持", row.origins[0].label)
        assertEquals(200.0, row.origins[0].amountCny, 1e-6)
        assertEquals("基金实盘穿透", row.origins[1].label)
        assertEquals(20.0, row.origins[1].amountCny, 1e-6)
        assertEquals("标普500 代理权重（IVV，2026-12-18）", row.origins[2].label)
        assertEquals(6.0, row.origins[2].amountCny, 1e-6)
        assertEquals(0.0, result.reconciliationGapCny, 1e-6)
    }

    @Test
    fun `SPY与SPYB归同一代理_其它加密资产不纳入口径`() {
        val spy = crypto(51, "SPY", balance = 1.0, price = 100.0)
        val spyb = crypto(52, "SPYBUSDT", balance = 1.0, price = 50.0)
        val btc = crypto(53, "BTC", balance = 1.0, price = 10_000.0)

        val result = PortfolioLookthroughCalculator.calculate(
            assets = listOf(spy, spyb, btc),
            snapshots = emptyMap(),
            proxySnapshot = proxySnapshot("AAPL" to 7.79)
        )

        assertEquals(150.0, result.proxyMarketValueCny, 1e-6)
        assertEquals(150.0 * 0.0779, result.proxyExposureCny, 1e-6)
        // 加密资产不是基金；BTC 更不算标普500 代理，不会混进敞口列表
        assertEquals(0, result.totalFundCount)
        assertEquals(listOf("usAAPL"), result.exposures.map { it.key })
        assertEquals(0.0, result.reconciliationGapCny, 1e-6)
    }

    @Test
    fun `代理权重取不到时整笔代理市值进代理残差不进基金未披露明细`() {
        val spy = crypto(54, "SPY", balance = 1.0, price = 100.0)
        val result = PortfolioLookthroughCalculator.calculate(
            assets = listOf(spy),
            snapshots = emptyMap(),
            proxySnapshot = null
        )

        assertEquals(100.0, result.proxyMarketValueCny, 1e-6)
        assertEquals(0.0, result.proxyExposureCny, 1e-6)
        // 没有可用权重 → 没有代理行混进主列表
        assertTrue(result.exposures.isEmpty())
        // 代理残差单列（基金侧本来就没有未披露明细，不能被代理残差污染）
        assertEquals(0.0, result.beyondTop10ValueCny, 1e-6)
        assertEquals(100.0, result.proxyResidualCny, 1e-6)
        assertEquals(100.0, result.unattributedValueCny, 1e-6)
        assertEquals(0.0, result.reconciliationGapCny, 1e-6)
    }

    @Test
    fun `基金占比合计超过100时整只归未穿透_覆盖率不会超过100`() {
        val result = PortfolioLookthroughCalculator.calculate(
            assets = listOf(fundA),
            snapshots = mapOf(
                "fund_110022" to snapshot(
                    "110022", "2026-06-30",
                    Triple("600519", "贵州茅台", 60.0),
                    Triple("000858", "五粮液", 60.0)
                )
            )
        )

        assertTrue(result.exposures.isEmpty())
        assertEquals("持仓占比合计异常（>100%）", result.unpenetrated.single().reason)
        assertEquals(0.0, result.indirectExposureCny, 1e-6)
        assertTrue((result.coverageRatio ?: 0.0) <= 1.0)
        assertEquals(200.0, result.unpenetratedValueCny, 1e-6)
        assertEquals(0.0, result.reconciliationGapCny, 1e-6)
    }

    @Test
    fun `代理成分全部铺开成独立行_不聚合成其余N只`() {
        val rows = (1..21).map { index ->
            "TICK$index" to if (index <= 20) 2.0 else 1.0
        }.toTypedArray()
        val spy = crypto(55, "SPY", balance = 1.0, price = 100.0)
        val result = PortfolioLookthroughCalculator.calculate(
            assets = listOf(spy),
            snapshots = emptyMap(),
            proxySnapshot = proxySnapshot(*rows)
        )

        assertEquals(41.0, result.proxyCoveragePercent, 1e-9)
        // 21 只成分 → 21 行，没有「其余 N 只（合计 ¥X）」的聚合行，也不设金额门槛
        assertEquals(21, result.exposures.size)
        result.exposures.forEach { row ->
            assertEquals("标普500 代理权重（IVV，2026-12-18）", row.origins.single().label)
            assertEquals(row.proxyExposureCny, row.origins.single().amountCny, 1e-6)
        }
        assertEquals(
            result.exposures.map { it.totalExposureCny }.sortedDescending(),
            result.exposures.map { it.totalExposureCny }
        )
        assertEquals(0.0, result.reconciliationGapCny, 1e-6)
    }

    @Test
    fun `有待补抓时四项未归因合计仍与分母对齐`() {
        // 旧文案「敞口 + 未披露明细 + 未穿透 = 基金市值」在有待补抓时不成立：
        // 待补抓那部分钱既不在敞口，也不在未穿透。这里把它算进未归因四项。
        val result = PortfolioLookthroughCalculator.calculate(
            assets = listOf(fundA, fundB),
            snapshots = mapOf("fund_110022" to snapshotA),
            pendingKeys = setOf("fund_000961")
        )

        assertEquals(400.0, result.exposureDenominatorCny, 1e-6)
        assertEquals(34.34, result.attributedExposureCny, 1e-6)
        assertEquals(200.0, result.pendingValueCny, 1e-6)
        assertEquals(
            result.exposureDenominatorCny,
            result.attributedExposureCny + result.unattributedValueCny,
            1e-6
        )
        assertEquals(0.0, result.reconciliationGapCny, 1e-6)
    }

    @Test
    fun `不在当前持有基金集合里的旧穿透路径不计入二次穿透数`() {
        val feeder = fund(50, "fund_012345", "某某ETF联接A", 100.0, 2.0)
        val own = snapshot(
            "012345", "2026-03-31",
            Triple("600519", "贵州茅台", 3.0),
            etfCode = "515080",
            etfName = "中证500ETF"
        )
        val result = PortfolioLookthroughCalculator.calculate(
            assets = listOf(feeder),
            snapshots = mapOf("fund_012345" to own),
            penetrationPaths = mapOf(
                "fund_012345" to LookthroughEtfResolver.Path(
                    etfCode = "515080",
                    etfName = "中证500ETF",
                    etfRatioPercent = 90.0,
                    fallbackReason = null
                ),
                // 已清仓 / 不在本轮资产里的残留路径
                "fund_999999" to LookthroughEtfResolver.Path(
                    etfCode = "510300",
                    etfName = "沪深300ETF",
                    fallbackReason = "HTTP 502"
                )
            )
        )

        assertEquals("只计当前持有的基金", 1, result.etfPenetratedFundCount)
        assertEquals("残留路径不得计入回落数", 0, result.etfFallbackFundCount)
    }

    @Test
    fun `合法行与超100行混合时整只归异常_不静默按合法行穿透`() {
        val bad = FundHoldingParser.Snapshot(
            fundCode = "012345",
            reportDate = "2026-06-30",
            stocks = listOf(
                FundHoldingParser.StockHolding(
                    code = "600519", name = "贵州茅台", ratioPercent = 120.0,
                    exchange = "1", indexCode = "", industry = "食品饮料"
                ),
                FundHoldingParser.StockHolding(
                    code = "000001", name = "平安银行", ratioPercent = 3.0,
                    exchange = "0", indexCode = "", industry = "银行"
                )
            ),
            bondCount = 0,
            fofCount = 0,
            etfCode = "",
            fetchedAt = 0L
        )
        val f = fund(51, "fund_012345", "混合异常基金", 100.0, 10.0) // 市值 1000

        val result = PortfolioLookthroughCalculator.calculate(
            assets = listOf(f),
            snapshots = mapOf("fund_012345" to bad)
        )

        assertTrue("异常快照不得产出任何敞口", result.exposures.isEmpty())
        val item = result.unpenetrated.single()
        assertEquals(PortfolioLookthroughCalculator.LookthroughStatus.UNKNOWN, item.status)
        assertEquals("持仓占比异常（>100%）", item.reason)
        assertEquals(1000.0, result.unpenetratedValueCny, 1e-6)
        assertEquals(0.0, result.reconciliationGapCny, 1e-6)
    }
}
