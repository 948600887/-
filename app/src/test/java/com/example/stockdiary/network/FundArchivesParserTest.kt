package com.example.stockdiary.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 网页端档案持仓解析（2026-12-19 数据源升级）。
 *
 * 样本按**真实响应**裁剪：`var apidata={ content:"<div class='boxitem'>…" }` 的 JS 包装、
 * `截止至：<font class='px12'>` 报告期标签、三种列布局（A 股 9 列 / 跨境 7 列 / 债券 5 列）
 * 都照抄线上（见 docs/HANDOFF 2026-12-19 的探针记录）。这里钉住五条契约：
 * 1. 股票持仓只取**与请求报告期一致**的那一块（[FundArchivesParser.pickForQuery]）；
 *    请求期缺失（例如年报还没披露）必须返回 null，不能退回别的期的前十大；
 * 2. 债券持仓 [FundArchivesParser.pickBest] 仍取覆盖率 / 行数最高、报告期最新的一份；
 * 3. 占比按「最后一个百分号单元格」取，不被「涨跌幅」列骗到；
 * 4. 代码旁边的东财 marketid（`0.` / `1.` / `105.`）落到 `exchange` 供归一键做市场提示；
 * 5. `content:""`（货币 ETF / 债券 ETF 的 jjcc）是**空表不是错误**。
 */
class FundArchivesParserTest {

    @Test
    fun `A股全量解析_行数与覆盖率按合法占比累加`() {
        val archive = FundArchivesParser.parseStockArchive(A_SHARE, "510300")
        val periods = archive.periods

        assertTrue(archive.sawReportPeriods)
        assertEquals(1, periods.size)
        val period = periods.first()
        assertEquals("2026-06-30", period.reportDate)
        assertEquals(2, period.stocks.size)
        // 3.56 + 3.09；涨跌幅列（空/带 %）不参与
        assertEquals(6.65, period.coveragePercent, 0.001)
        assertEquals("300308", period.stocks[0].code)
        assertEquals("中际旭创", period.stocks[0].name)
        assertEquals(3.56, period.stocks[0].ratioPercent, 0.001)
        // 东财 marketid：0 = 深市，1 = 沪市
        assertEquals("0", period.stocks[0].exchange)
        assertEquals("1", period.stocks[1].exchange)
    }

    @Test
    fun `跨境ETF解析_美股ticker与marketid105`() {
        val period = FundArchivesParser.parseStockArchive(QDII, "513100").periods.first()

        assertEquals(2, period.stocks.size)
        assertEquals("NVDA", period.stocks[0].code)
        assertEquals("105", period.stocks[0].exchange)
        assertEquals(8.33, period.stocks[0].ratioPercent, 0.001)
        assertEquals("AAPL", period.stocks[1].code)
    }

    @Test
    fun `多报告期取覆盖率更高的那份`() {
        val periods = FundArchivesParser.parseStockArchive(MULTI_PERIOD, "510500").periods
        assertEquals(2, periods.size)

        val best = FundArchivesParser.pickBest(periods)
        assertNotNull(best)
        // 06-30 期 2 行 6.65%，09-30 期 1 行 9.96% —— 取占比合计更高的一份
        assertEquals("2026-09-30", best!!.reportDate)
        assertEquals(9.96, best.coveragePercent, 0.001)
    }

    @Test
    fun `请求期缺失时不得把其它期的前十大当全量`() {
        val periods = FundArchivesParser.parseStockArchive(MULTI_PERIOD, "510500").periods

        // 2026-12 年报还没披露：接口只回其它期的前十大，必须判「这一期没有数据」
        assertNull(FundArchivesParser.pickForQuery(periods, 2026, 12))
        assertNull(FundArchivesParser.pickForQuery(periods, 2025, 6))

        // 请求期存在时只取该期，不因覆盖率高低跳到别的期
        assertEquals("2026-06-30", FundArchivesParser.pickForQuery(periods, 2026, 6)!!.reportDate)
        assertEquals("2026-09-30", FundArchivesParser.pickForQuery(periods, 2026, 9)!!.reportDate)
    }

    @Test
    fun `债券持仓只统计行数与占比合计`() {
        val period = FundArchivesParser.parseBondArchive(BOND, "511010")

        assertNotNull(period)
        assertEquals(2, period!!.bondCount)
        assertEquals(48.38, period.bondRatioPercent, 0.001)
        assertTrue(period.stocks.isEmpty())
    }

    @Test
    fun `空content是空表不是错误`() {
        val archive = FundArchivesParser.parseStockArchive(EMPTY, "511990")
        assertTrue(archive.periods.isEmpty())
        assertFalse(archive.sawReportPeriods)
        assertNull(FundArchivesParser.parseBondArchive(EMPTY, "511990"))
        assertNull(FundArchivesParser.pickBest(emptyList()))
    }

    @Test
    fun `报告期块存在但行全是0%时_仍算回过报告期`() {
        // 015299 形态：jjcc 有「截止至 2026-06-30」的报告期块，但两行都是 0.00% 打新行，
        // 逐行丢弃后 periods 为空。必须能和「content 为空」区分开，否则会被误判成
        // 「确认无股票敞口」而不回落移动端。
        val archive = FundArchivesParser.parseStockArchive(ZERO_RATIO_ROWS, "015299")

        assertTrue(archive.periods.isEmpty())
        assertTrue(archive.sawReportPeriods)
    }

    @Test(expected = FundHoldingParser.FundHoldingParseException::class)
    fun `缺少content字段判源级失败`() {
        FundArchivesParser.parseStockArchive("<html>502 Bad Gateway</html>", "510300")
    }

    @Test
    fun `表头声明占比列时_占比缺失的行不能拿涨跌幅列当权重`() {
        val html = "var apidata={ content:\"<div class='box'><div class='boxitem w790'>" +
            "<h4 class='t'><label class='right'>截止至：<font class='px12'>2026-06-30</font></label></h4>" +
            "<table><thead><tr><th>序号</th><th>股票代码</th><th>股票名称</th><th>最新价</th>" +
            "<th>涨跌幅</th><th>相关资讯</th><th>占净值比例</th><th>持股数</th><th>市值</th></tr></thead><tbody>" +
            // 占比缺失（--），涨跌幅是不带 + 的正百分数：旧「从后往前找 %」会误取 1.23% 当权重
            "<tr><td>1</td><td>300308</td><td>中际旭创</td><td>100.0</td><td>1.23%</td>" +
            "<td></td><td>--</td><td>10</td><td>1000</td></tr>" +
            "<tr><td>2</td><td>600519</td><td>贵州茅台</td><td>1500.0</td><td>1.23%</td>" +
            "<td></td><td>2.50%</td><td>10</td><td>150000</td></tr>" +
            "</tbody></table></div></div>\",arryear:[2026],curyear:2026};"

        val period = FundArchivesParser.parseStockArchive(html, "510300").periods.single()
        assertEquals("占比缺失的行必须跳过，不能误取涨跌幅", 1, period.stocks.size)
        assertEquals("600519", period.stocks[0].code)
        assertEquals(2.50, period.stocks[0].ratioPercent, 0.001)
    }

    private companion object {
        const val A_SHARE = "var apidata={ content:\"<div class='box'><div class='boxitem w790'>" +
            "<h4 class='t'><label class='left'><a title='沪深300ETF华泰柏瑞' href='http://fund.eastmoney.com/510300.html'>" +
            "沪深300ETF华泰柏瑞</a>&nbsp;&nbsp;2026年2季度股票投资明细</label>" +
            "<label class='right lab2 xq505'>&nbsp;&nbsp;来源：天天基金&nbsp;&nbsp;截止至：<font class='px12'>2026-06-30</font></label></h4>" +
            "<div class='space0'></div><table class='w782 comm tzxq'><thead><tr><th class='first'>序号</th><th>股票代码</th></tr></thead><tbody>" +
            "<tr><td>1</td><td><a href='//quote.eastmoney.com/unify/r/0.300308'>300308</a></td>" +
            "<td class='tol'><a href='//quote.eastmoney.com/unify/r/0.300308'>中际旭创</a></td>" +
            "<td class='tor'><span data-id='dq300308'></span></td><td class='tor'>+1.23%</td>" +
            "<td class='xglj'><a href='ccbdxq_510300_300308.html' class='red'>变动详情</a></td>" +
            "<td class='tor'>3.56%</td><td class='tor'>470.63</td><td class='tor'>380,479.67</td></tr>" +
            "<tr><td>2</td><td><a href='//quote.eastmoney.com/unify/r/1.600519'>600519</a></td>" +
            "<td class='tol'><a href='//quote.eastmoney.com/unify/r/1.600519'>贵州茅台</a></td>" +
            "<td class='tor'><span data-id='dq600519'></span></td><td class='tor'></td>" +
            "<td class='xglj'></td>" +
            "<td class='tor'>3.09%</td><td class='tor'>262.74</td><td class='tor'>330,685.92</td></tr>" +
            "</tbody></table></div></div>\",arryear:[2026,2025],curyear:2026};"

        const val QDII = "var apidata={ content:\"<div class='box'><div class='boxitem w790'>" +
            "<h4 class='t'><label class='left'><a>国泰纳斯达克100ETF</a>&nbsp;&nbsp;2025年4季度股票投资明细</label>" +
            "<label class='right lab2 xq505'>&nbsp;&nbsp;截止至：<font class='px12'>2025-12-31</font></label></h4>" +
            "<table class='w782 comm tzxq t2'><tbody>" +
            "<tr><td>1</td><td class='toc'><a href='//quote.eastmoney.com/unify/r/105.NVDA' >NVDA</a></td>" +
            "<td class='toc'><a href='//quote.eastmoney.com/unify/r/105.NVDA'>英伟达</a></td>" +
            "<td class='xglj'><a href='//guba.eastmoney.com/interface/GetList.aspx?code=105.NVDA' >股吧</a></td>" +
            "<td class='toc'>8.33%</td><td class='toc'>106.72</td><td class='toc'>139,899.98</td></tr>" +
            "<tr><td>2</td><td class='toc'><a href='//quote.eastmoney.com/unify/r/105.AAPL' >AAPL</a></td>" +
            "<td class='toc'><a href='//quote.eastmoney.com/unify/r/105.AAPL'>苹果</a></td>" +
            "<td class='xglj'></td>" +
            "<td class='toc'>7.30%</td><td class='toc'>64.15</td><td class='toc'>122,589.03</td></tr>" +
            "</tbody></table></div></div>\",arryear:[2025],curyear:2025};"

        const val MULTI_PERIOD = "var apidata={ content:\"<div class='box'>" +
            "<div class='boxitem w790'><h4 class='t'><label class='left'>中证500ETF</label>" +
            "<label class='right lab2 xq505'>截止至：<font class='px12'>2026-09-30</font></label></h4>" +
            "<table class='w782 comm tzxq'><tbody>" +
            "<tr><td>1</td><td><a href='//quote.eastmoney.com/unify/r/1.600519'>600519</a></td>" +
            "<td class='tol'><a>贵州茅台</a></td><td class='tor'></td><td class='tor'></td><td class='xglj'></td>" +
            "<td class='tor'>9.96%</td><td class='tor'>1.00</td><td class='tor'>100.00</td></tr>" +
            "</tbody></table></div>" +
            "<div class='boxitem w790'><h4 class='t'><label class='left'>中证500ETF</label>" +
            "<label class='right lab2 xq505'>截止至：<font class='px12'>2026-06-30</font></label></h4>" +
            "<table class='w782 comm tzxq'><tbody>" +
            "<tr><td>1</td><td><a href='//quote.eastmoney.com/unify/r/1.600519'>600519</a></td>" +
            "<td class='tol'><a>贵州茅台</a></td><td class='tor'></td><td class='tor'></td><td class='xglj'></td>" +
            "<td class='tor'>3.09%</td><td class='tor'>1.00</td><td class='tor'>100.00</td></tr>" +
            "<tr><td>2</td><td><a href='//quote.eastmoney.com/unify/r/0.300308'>300308</a></td>" +
            "<td class='tol'><a>中际旭创</a></td><td class='tor'></td><td class='tor'></td><td class='xglj'></td>" +
            "<td class='tor'>3.56%</td><td class='tor'>1.00</td><td class='tor'>100.00</td></tr>" +
            "</tbody></table></div></div>\",arryear:[2026],curyear:2026};"

        const val BOND = "var apidata={ content:\"<div class='box'><div class='boxitem w790'>" +
            "<h4 class='t'><label class='left'>国债ETF</label>" +
            "<label class='right lab2 xq505'>截止至：<font class='px12'>2025-12-31</font></label></h4>" +
            "<table class='w782 comm tzxq'><tbody>" +
            "<tr><td>1</td><td>250020</td><td class='tol'>25附息国债20</td>" +
            "<td class='tor'>24.59%</td><td class='tor'>74,291.32</td></tr>" +
            "<tr><td>2</td><td>019793</td><td class='tol'>25国债20</td>" +
            "<td class='tor'>23.79%</td><td class='tor'>71,877.15</td></tr>" +
            "</tbody></table></div></div>\",arryear:[2025],curyear:2025};"

        const val EMPTY = "var apidata={ content:\"\",arryear:[2025],curyear:2025};"

        /** 015299 形态：报告期块存在，但两行都是 0.00% 打新行。 */
        const val ZERO_RATIO_ROWS = "var apidata={ content:\"<div class='box'><div class='boxitem w790'>" +
            "<h4 class='t'><label class='left'>华夏纳斯达克100ETF发起式联接(QDII)A</label>" +
            "<label class='right lab2 xq505'>截止至：<font class='px12'>2026-06-30</font></label></h4>" +
            "<table class='w782 comm tzxq'><tbody>" +
            "<tr><td>1</td><td>920162</td><td class='tol'>莫森泰克</td>" +
            "<td class='tor'>0.00%</td><td class='tor'>0.01</td><td class='tor'>0.10</td></tr>" +
            "<tr><td>2</td><td>920157</td><td class='tol'>宇特光电</td>" +
            "<td class='tor'>0.00%</td><td class='tor'>0.01</td><td class='tor'>0.10</td></tr>" +
            "</tbody></table></div></div>\",arryear:[2026],curyear:2026};"
    }
}
