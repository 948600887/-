package com.example.stockdiary.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 用真实天天基金 fhsp 页面快照钉死身份契约。
 *
 * 关键回归：160719 请求拿到 007161 的页面、161226 请求拿到 009451 的页面时，
 * 解析结果必须是 MISMATCH 且 0 条，绝不能再把别的基金分红写进当前 symbol。
 */
class FundDividendIdentityContractTest {

    private val service = FundDividendApiService()

    private fun fixture(name: String): String {
        val stream = javaClass.classLoader!!.getResourceAsStream("fixtures/dividend/$name")
        assertNotNull("缺少测试 fixture: $name", stream)
        return stream!!.bufferedReader(Charsets.UTF_8).use { it.readText() }
    }

    @Test
    fun `161226 本身无分红_身份匹配且0条`() {
        val parsed = service.parseDividendHtmlDetailed(fixture("fhsp_161226.html"), "161226")
        assertEquals(SourceIdentity.MATCH, parsed.identity)
        assertTrue(parsed.records.isEmpty())
        assertNotNull(parsed.pageFingerprint)
    }

    @Test
    fun `160719 本身无分红_身份匹配且0条`() {
        val parsed = service.parseDividendHtmlDetailed(fixture("fhsp_160719.html"), "160719")
        assertEquals(SourceIdentity.MATCH, parsed.identity)
        assertTrue(parsed.records.isEmpty())
    }

    @Test
    fun `007161 页面被 160719 请求时必须判为身份不符且不产出记录`() {
        val parsed = service.parseDividendHtmlDetailed(fixture("fhsp_007161.html"), "160719")
        assertEquals(SourceIdentity.MISMATCH, parsed.identity)
        assertEquals("007161", parsed.observedCode)
        assertTrue(parsed.records.isEmpty())
    }

    @Test
    fun `009451 页面被 161226 请求时必须判为身份不符且不产出记录`() {
        val parsed = service.parseDividendHtmlDetailed(fixture("fhsp_009451.html"), "161226")
        assertEquals(SourceIdentity.MISMATCH, parsed.identity)
        assertEquals("009451", parsed.observedCode)
        assertTrue(parsed.records.isEmpty())
    }

    @Test
    fun `真实有分红页面仍能正常解析`() {
        val parsed = service.parseDividendHtmlDetailed(fixture("fhsp_110011.html"), "110011")
        assertEquals(SourceIdentity.MATCH, parsed.identity)
        assertTrue("110011 应有分红记录", parsed.records.isNotEmpty())
    }

    @Test
    fun `007161 自身请求仍能正常解析5条`() {
        val parsed = service.parseDividendHtmlDetailed(fixture("fhsp_007161.html"), "007161")
        assertEquals(SourceIdentity.MATCH, parsed.identity)
        assertEquals(5, parsed.records.size)
    }

    @Test
    fun `无title页面判为无法验证但不影响兼容解析入口`() {
        val html = """
            <html><body>
            <table>
              <tr><th>年份</th><th>权益登记日</th><th>除息日</th><th>每10份分红</th><th>分红发放日</th></tr>
              <tr><td>2023</td><td>2023-06-05</td><td>2023-06-06</td><td>1.20</td><td>2023-06-09</td></tr>
            </table>
            </body></html>
        """.trimIndent()
        val parsed = service.parseDividendHtmlDetailed(html, "110011")
        assertEquals(SourceIdentity.UNVERIFIABLE, parsed.identity)
        assertEquals(1, parsed.records.size)
    }

    @Test
    fun `代码规范化兼容 fund_ 与 sz 前缀`() {
        assertEquals(SourceIdentity.MATCH, SourceIdentityGuard.checkCode("sz160719", "160719"))
        assertEquals(SourceIdentity.MATCH, SourceIdentityGuard.checkCode("fund_160719", "160719"))
        assertEquals(SourceIdentity.MISMATCH, SourceIdentityGuard.checkCode("sz160719", "007161"))
    }

    @Test
    fun `161226 真实空页面属于明确无分红且身份匹配_可判为可信空结论`() {
        val html = fixture("fhsp_161226.html")
        val parsed = service.parseDividendHtmlDetailed(html, "161226")
        val verdict = classifyFundDividendPage(html, parsed.records.size, parsed.expectedRowCount)

        assertEquals(FundDividendPageVerdict.NO_DIVIDEND_DECLARED, verdict)
        assertTrue(parsed.toFetchOutcome(verdict).isTrustworthyEmpty)
    }

    @Test
    fun `可信空结论判定_仅明确无分红且身份匹配`() {
        fun outcome(verdict: FundDividendPageVerdict, identity: SourceIdentity) =
            FundDividendFetchOutcome(emptyList(), verdict, identity)

        assertTrue(outcome(FundDividendPageVerdict.NO_DIVIDEND_DECLARED, SourceIdentity.MATCH).isTrustworthyEmpty)
        // 身份无法确认（404 无页面 / title 缺失）时，空结果不能用来清空旧记录
        assertFalse(outcome(FundDividendPageVerdict.NO_DIVIDEND_DECLARED, SourceIdentity.UNVERIFIABLE).isTrustworthyEmpty)
        assertFalse(outcome(FundDividendPageVerdict.NO_DIVIDEND_DECLARED, SourceIdentity.MISMATCH).isTrustworthyEmpty)
        // 解析可疑 / 反爬页 / 有记录，都不是可信空结论
        assertFalse(outcome(FundDividendPageVerdict.SUSPICIOUS_EMPTY_PARSE, SourceIdentity.MATCH).isTrustworthyEmpty)
        assertFalse(outcome(FundDividendPageVerdict.NOT_A_DIVIDEND_PAGE, SourceIdentity.MATCH).isTrustworthyEmpty)
        assertFalse(outcome(FundDividendPageVerdict.HAS_RECORDS, SourceIdentity.MATCH).isTrustworthyEmpty)
        // 404 兜底结论
        assertFalse(pageMissingOutcome().isTrustworthyEmpty)
    }
}
