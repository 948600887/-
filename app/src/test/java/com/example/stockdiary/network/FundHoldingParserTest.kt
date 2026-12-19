package com.example.stockdiary.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * 持仓明细解析回归（样本取自 `fund_holding_probe.py` 实测字段，2026-12-17）。
 *
 * 重点钉住三件事：
 * 1. `JZBL` 是**百分数值**（9.96 = 9.96%），解析器原样保留，换算 /100 在计算层；
 * 2. 报告期来自顶层 `Expansion`，不是 Datas 里的任何字段；
 * 3. `Success=false` / `ErrCode!=0` / 占比非法一律抛明确异常，**绝不静默返回空持仓**
 *    ——那会把「抓失败」伪装成「这只基金没有前十大」，用户看到假的完整结果。
 *    唯一例外（2026-12-18）：`Success=true`/`ErrCode=0`、`Expansion` 空且三类持仓都没有 →
 *    合法的「尚未披露」响应，返回空快照（reportDate=""），由计算层归「未披露前十大」。
 */
class FundHoldingParserTest {

    /** 实测报文结构：顶层 Success/ErrCode/Expansion + Datas 三类持仓数组。 */
    private val successJson = """
        {
          "Datas": {
            "fundStocks": [
              {"GPDM":"600519","GPJC":"贵州茅台","JZBL":"9.96","NEWTEXCH":"1","INDEXCODE":"000807","INDEXNAME":"食品饮料"},
              {"GPDM":"000858","GPJC":"五粮液","JZBL":"7.21","NEWTEXCH":"0","INDEXCODE":"000807","INDEXNAME":"食品饮料"}
            ],
            "fundboods": [
              {"ZQDM":"240011","ZQJC":"24国债11","ZJZBL":"1.35"},
              {"ZQDM":"240012","ZQJC":"24国债12","ZQBL":"0.65"}
            ],
            "fundfofs": [
              {"JJDM":"110022","JJJC":"易方达消费行业股票","ZJZBL":"3.10"}
            ],
            "ETFCODE":"515080",
            "ETFSHORTNAME":"中证500ETF"
          },
          "Expansion": "2026-06-30",
          "ErrCode": 0,
          "ErrMsg": null,
          "Success": true,
          "TotalCount": 2
        }
    """.trimIndent()

    @Test
    fun `资产配置解析取最新一期的基金投资占净值比`() {
        // 实测 FundMNAssetAllocation 结构（000961，2026-12-19）：Datas 按报告期倒序，JJ 是百分数值
        val json = """
            {"Datas":[
              {"FSRQ":"2026-09-30","GP":"2.72","ZQ":"--","HB":"6.89","QT":"0.16","JJ":"90.23"},
              {"FSRQ":"2026-06-30","GP":"2.27","ZQ":"--","HB":"5.94","QT":"0","JJ":"91.79"}
            ],"ErrCode":0,"Success":true}
        """.trimIndent()

        assertEquals(90.23, FundHoldingParser.parseFundInvestmentRatio(json)!!, 1e-9)

        // 乱序时按 FSRQ 取最新，而不是按数组顺序
        val shuffled = json.replace("\"2026-09-30\"", "\"TMP\"")
            .replace("\"2026-06-30\"", "\"2026-09-30\"")
            .replace("\"TMP\"", "\"2026-06-30\"")
        assertEquals(91.79, FundHoldingParser.parseFundInvestmentRatio(shuffled)!!, 1e-9)
    }

    @Test
    fun `资产配置缺失或非法时返回null_不按100%冒充`() {
        assertEquals(null, FundHoldingParser.parseFundInvestmentRatio(""))
        assertEquals(null, FundHoldingParser.parseFundInvestmentRatio("not-json"))
        assertEquals(
            null,
            FundHoldingParser.parseFundInvestmentRatio(
                """{"Datas":[{"FSRQ":"2026-09-30","JJ":"--"}]}"""
            )
        )
        assertEquals(
            null,
            FundHoldingParser.parseFundInvestmentRatio(
                """{"Datas":[{"FSRQ":"2026-09-30","JJ":"120"}]}"""
            )
        )
    }

    @Test
    fun `成功解析 报告期 股票代码 名称 占比 行业 与债券FOF条数`() {
        val snapshot = FundHoldingParser.parse(successJson, "110022")

        assertEquals("110022", snapshot.fundCode)
        assertEquals("2026-06-30", snapshot.reportDate)
        assertEquals(2, snapshot.stocks.size)
        assertEquals(2, snapshot.bondCount)
        assertEquals(1, snapshot.fofCount)
        // 债券占比：ZJZBL 1.35 + 老字段 ZQBL 0.65；FOF 占比：ZJZBL 3.10
        assertEquals(2.0, snapshot.bondRatioPercent, 1e-9)
        assertEquals(3.10, snapshot.fofRatioPercent, 1e-9)
        // ETF 联接的目标 ETF 必须保留，二次穿透靠它
        assertEquals("515080", snapshot.etfCode)
        assertEquals("中证500ETF", snapshot.etfName)
        assertTrue(!snapshot.isFromCache)

        val first = snapshot.stocks[0]
        assertEquals("600519", first.code)
        assertEquals("贵州茅台", first.name)
        // JZBL 原样保留百分数值；敞口计算时才 /100
        assertEquals(9.96, first.ratioPercent, 1e-9)
        assertEquals("1", first.exchange)
        assertEquals("000807", first.indexCode)
        assertEquals("食品饮料", first.industry)

        assertEquals("000858", snapshot.stocks[1].code)
        assertEquals(7.21, snapshot.stocks[1].ratioPercent, 1e-9)
    }

    @Test
    fun `占比换算成敞口倍数时除以100`() {
        val snapshot = FundHoldingParser.parse(successJson, "110022")
        // 基金市值 200 元 × 前十大占比 9.96% = 19.92 元；ratio 里不再乘任何汇率。
        val exposure = 200.0 * (snapshot.stocks[0].ratioPercent / 100.0)
        assertEquals(19.92, exposure, 1e-9)
    }

    @Test
    fun `Success为false抛明确错误而不是静默丢`() {
        val json = """{"Success":false,"ErrCode":61136,"ErrMsg":"网络繁忙","Datas":null,"Expansion":"2026-06-30"}"""
        val error = assertParseFails(json, "110022")
        assertTrue(error.message!!.contains("61136"))
        assertTrue(error.message!!.contains("网络繁忙"))
    }

    @Test
    fun `ErrCode非0即使Success为true也判失败`() {
        val json = """{"Success":true,"ErrCode":999,"ErrMsg":"限流","Datas":{},"Expansion":"2026-06-30"}"""
        val error = assertParseFails(json, "110022")
        assertTrue(error.message!!.contains("ErrCode=999"))
    }

    @Test
    fun `空持仓且缺少报告期_合法未披露响应返回空快照不再抛`() {
        // 旧用例 `缺少报告期抛明确错误` 的数据是「空股票 + 缺报告期」；
        // 2026-12-18 起按「尚未披露」处理（不是抓取失败），返回空快照。
        val emptyStocks = FundHoldingParser.parse(
            """{"Success":true,"ErrCode":0,"Datas":{"fundStocks":[]}}""",
            "110022"
        )
        assertTrue(emptyStocks.stocks.isEmpty())
        assertEquals("", emptyStocks.reportDate)
        assertEquals(0, emptyStocks.bondCount)
        assertEquals(0, emptyStocks.fofCount)
        assertEquals(0.0, emptyStocks.bondRatioPercent, 1e-9)
        assertEquals("", emptyStocks.etfCode)

        // 真机实测形态（031567 创金合信全球芯片(QDII)T 份额）：Expansion=null、三类数组全 null
        val allNull = FundHoldingParser.parse(
            """{"Success":true,"ErrCode":0,"Expansion":null,"Datas":{"fundStocks":null,"fundboods":null,"fundfofs":null}}""",
            "031567"
        )
        assertTrue(allNull.stocks.isEmpty())
        assertEquals("", allNull.reportDate)
        assertEquals(0, allNull.bondCount)
        assertEquals(0, allNull.fofCount)
    }

    @Test
    fun `有股票持仓但缺少报告期仍抛明确错误`() {
        // 报告期空但有持仓 → 仍是结构异常，不能静默成空快照（否则丢敞口）
        val json = """
            {"Success":true,"ErrCode":0,
             "Datas":{"fundStocks":[{"GPDM":"600519","GPJC":"贵州茅台","JZBL":"9.96"}]}}
        """.trimIndent()
        val error = assertParseFails(json, "110022")
        assertTrue(error.message!!.contains("Expansion"))
    }

    @Test
    fun `占比非法抛明确错误不记0`() {
        val json = """
            {"Success":true,"ErrCode":0,"Expansion":"2026-06-30",
             "Datas":{"fundStocks":[{"GPDM":"600519","GPJC":"贵州茅台","JZBL":"--"}]}}
        """.trimIndent()
        val error = assertParseFails(json, "110022")
        assertTrue(error.message!!.contains("600519"))
        assertTrue(error.message!!.contains("JZBL"))
    }

    @Test
    fun `非JSON与Datas缺失都抛明确错误`() {
        assertTrue(assertParseFails("not a json", "110022").message!!.contains("合法 JSON"))
        assertTrue(
            assertParseFails(
                """{"Success":true,"ErrCode":0,"Expansion":"2026-06-30"}""",
                "110022"
            ).message!!.contains("Datas")
        )
    }

    @Test
    fun `没有股票持仓的债券基金返回空列表由计算层归入未穿透`() {
        val json = """
            {"Success":true,"ErrCode":0,"Expansion":"2026-06-30",
             "Datas":{"fundStocks":[],"fundboods":[{"ZQDM":"240011"}]}}
        """.trimIndent()
        val snapshot = FundHoldingParser.parse(json, "004972")
        assertTrue(snapshot.stocks.isEmpty())
        assertEquals(1, snapshot.bondCount)
        // 该行没有 ZJZBL/ZQBL：占比为 0，计算层退回按条数归因（不冒充未披露）
        assertEquals(0.0, snapshot.bondRatioPercent, 1e-9)
        assertEquals("2026-06-30", snapshot.reportDate)
    }

    @Test
    fun `ETFCODE 为 JSON null 或字符串 null 时视为非联接`() {
        // 2026-12-19 线上事故：Android optString 把 JSON null 读成字面量 "null"，
        // 82 只非联接基金被当成联接进了回落分支。
        val json = """
            {"Success":true,"ErrCode":0,"Expansion":"2026-06-30","Datas":{
              "fundStocks":[{"GPDM":"600519","GPJC":"贵州茅台","JZBL":"0.76"}],
              "ETFCODE":null,"ETFSHORTNAME":null}}
        """.trimIndent()
        val snapshot = FundHoldingParser.parse(json, "006840")
        assertEquals("", snapshot.etfCode)
        assertEquals("", snapshot.etfName)
        assertTrue(!snapshot.etfCode.equals("null", ignoreCase = true))

        val stringNull = """
            {"Success":true,"ErrCode":0,"Expansion":"2026-06-30","Datas":{
              "ETFCODE":"null","ETFSHORTNAME":"null"}}
        """.trimIndent()
        val second = FundHoldingParser.parse(stringNull, "006840")
        assertEquals("", second.etfCode)
        assertEquals("", second.etfName)
    }

    @Test
    fun `债券占比非法行跳过_合计封顶一百`() {
        val json = """
            {"Success":true,"ErrCode":0,"Expansion":"2026-06-30","Datas":{
              "fundboods":[
                {"ZQDM":"1","ZJZBL":"60"},
                {"ZQDM":"2","ZJZBL":"--"},
                {"ZQDM":"3","ZJZBL":"80"}
              ]}}
        """.trimIndent()
        val snapshot = FundHoldingParser.parse(json, "004972")
        assertEquals(3, snapshot.bondCount)
        // 60 + 80 → 封顶 100；'--' 跳过；展示字段不能把整只基金打挂
        assertEquals(100.0, snapshot.bondRatioPercent, 1e-9)
    }

    @Test
    fun `失败归属_网络繁忙计源级_代码不存在计符号级`() {
        // 审查 P0-2：只有源级失败才允许喂熔断，单只基金的数据缺口不能。
        assertEquals(
            FundHoldingParser.FailureKind.SOURCE,
            assertParseFails(
                """{"Success":false,"ErrCode":61136403,"ErrMsg":"网络繁忙","Datas":null}""",
                "110022"
            ).kind
        )
        assertEquals(
            FundHoldingParser.FailureKind.SYMBOL,
            assertParseFails(
                """{"Success":false,"ErrCode":1,"ErrMsg":"基金代码不存在","Datas":null}""",
                "999999"
            ).kind
        )
        // 结构级异常（Datas 缺失 / 非 JSON）是源级；单行占比非法是符号级。
        assertEquals(
            FundHoldingParser.FailureKind.SOURCE,
            assertParseFails(
                """{"Success":true,"ErrCode":0,"Expansion":"2026-06-30"}""",
                "110022"
            ).kind
        )
        assertEquals(
            FundHoldingParser.FailureKind.SYMBOL,
            assertParseFails(
                """{"Success":true,"ErrCode":0,"Expansion":"2026-06-30",
                   "Datas":{"fundStocks":[{"GPDM":"600519","JZBL":"--"}]}}""",
                "110022"
            ).kind
        )
    }

    private fun assertParseFails(
        json: String,
        fundCode: String
    ): FundHoldingParser.FundHoldingParseException {
        try {
            FundHoldingParser.parse(json, fundCode)
        } catch (e: FundHoldingParser.FundHoldingParseException) {
            return e
        }
        fail("应当抛 FundHoldingParseException，实际成功返回")
        throw AssertionError("unreachable")
    }
}
