package com.example.stockdiary.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class QdiiFundHoldingsParserTest {

    @Test
    fun `季报列表取最新一期季度报告并换算报告期末`() {
        val json = """
            {"iTotalRecords":5,"aaData":[
              {"reportDesp":"基金净值日报","reportYear":"2026","uploadDate":"2026-12-30","uploadInfoId":24842618},
              {"reportDesp":"第三季度报告","reportYear":"2026","uploadDate":"2026-10-26","uploadInfoId":24125015,"reportName":"华宝海外科技2026年第3季度报告"},
              {"reportDesp":"第二季度报告","reportYear":"2026","uploadDate":"2026-07-20","uploadInfoId":23168680},
              {"reportDesp":"第一季度报告","reportYear":"2026","uploadDate":"2026-04-21","uploadInfoId":22304511},
              {"reportDesp":"第四季度报告","reportYear":"2025","uploadDate":"2026-01-21","uploadInfoId":21498349}
            ]}
        """.trimIndent()

        val ref = QdiiFundHoldingsParser.parseLatestQuarterlyReport(json)!!
        assertEquals(24125015L, ref.uploadInfoId)
        assertEquals("2026-09-30", ref.reportDate)
        assertEquals("2026-10-26", ref.uploadDate)
        assertEquals("华宝海外科技2026年第3季度报告", ref.title)
    }

    @Test
    fun `无季度报告时返回null`() {
        assertNull(QdiiFundHoldingsParser.parseLatestQuarterlyReport("""{"aaData":[{"reportDesp":"基金净值日报"}]}"""))
        assertNull(QdiiFundHoldingsParser.parseLatestQuarterlyReport("not-json"))
    }

    @Test
    fun `季报HTML按表头定位前十名基金投资明细`() {
        val html = """
            <html><body>
            <table class="bb"><tr><td>序号</td><td>股票代码</td><td>股票名称</td><td>占净值比例</td></tr>
              <tr><td>1</td><td>600519</td><td>贵州茅台</td><td>9.96%</td></tr></table>
            <table class="bb">
              <tbody>
                <tr class="cc"><td><p>序号</p></td><td><p>基金名称</p></td><td><p>基金类型</p></td>
                  <td><p>运作方式</p></td><td><p>管理人</p></td><td><p>公允价值（元）</p></td>
                  <td><p>占基金资产净值比例（%）</p></td></tr>
                <tr class="dd"><td><p>1</p></td><td><p>ARK Genomic Revolution ETF</p></td><td><p>指数基金</p></td>
                  <td><p>交易型开放式</p></td><td><p>ARK Investment Management LLC</p></td>
                  <td><p>362,735,912.94</p></td><td><p>19.71</p></td></tr>
                <tr class="dd"><td><p>2</p></td><td><p>Invesco QQQ Trust Series 1</p></td><td><p>指数基金</p></td>
                  <td><p>交易型开放式</p></td><td><p>Invesco Capital Management LLC</p></td>
                  <td><p>98,153,771.06</p></td><td><p>5.33</p></td></tr>
              </tbody>
            </table>
            </body></html>
        """.trimIndent()

        val funds = QdiiFundHoldingsParser.parseFundHoldings(html)
        assertEquals(2, funds.size)
        assertEquals("ARK Genomic Revolution ETF", funds[0].name)
        assertEquals(19.71, funds[0].ratioPercent, 1e-9)
        assertEquals("指数基金", funds[0].fundType)
        assertEquals("ARK Investment Management LLC", funds[0].manager)
        assertEquals(362735912.94, funds[0].amountCny!!, 1e-6)
        assertEquals("Invesco QQQ Trust Series 1", funds[1].name)
        assertEquals(5.33, funds[1].ratioPercent, 1e-9)
    }

    @Test
    fun `非法占比行被跳过且无基金表返回空`() {
        val html = """
            <table>
              <tr><td>序号</td><td>基金名称</td><td>基金类型</td><td>运作方式</td><td>管理人</td>
                  <td>公允价值（元）</td><td>占基金资产净值比例（%）</td></tr>
              <tr><td>1</td><td>正常基金</td><td>指数基金</td><td>ETF</td><td>M</td><td>1,000.00</td><td>10.00%</td></tr>
              <tr><td>2</td><td>坏行</td><td>指数基金</td><td>ETF</td><td>M</td><td>--</td><td>120.00</td></tr>
              <tr><td>3</td><td>空占比</td><td>指数基金</td><td>ETF</td><td>M</td><td>--</td><td>0</td></tr>
            </table>
        """.trimIndent()
        val funds = QdiiFundHoldingsParser.parseFundHoldings(html)
        assertEquals(1, funds.size)
        assertEquals("正常基金", funds[0].name)
        assertEquals(10.0, funds[0].ratioPercent, 1e-9)
        assertTrue(QdiiFundHoldingsParser.parseFundHoldings("<table><tr><td>无表头</td></tr></table>").isEmpty())
        assertTrue(QdiiFundHoldingsParser.parseFundHoldings("").isEmpty())
    }
}
