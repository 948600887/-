package com.example.stockdiary.network

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 扶摇分红契约测试（不联网）。
 *
 * 覆盖用户点名的坑：`dividend_count=0` 仍可能带一条全 null 的 item；`code=4001` 是限流；
 * `per_ten_cash_before_tax` 与 `dividend_total` 不能混用；thscode 必须带市场后缀。
 */
class FuyaoDividendContractTest {

    private fun fixture(name: String): String =
        javaClass.classLoader.getResourceAsStream("dividend/$name")
            ?.bufferedReader()
            ?.use { it.readText() }
            ?: error("fixture 不存在: $name")

    @Test
    fun `有分红_510300_金额与上海时区日期`() {
        val parsed = parseFuyaoDividendResponse(fixture("fuyao_dividends_510300.json"))
        assertTrue(parsed is FuyaoParseResult.Success)
        val records = (parsed as FuyaoParseResult.Success).records

        assertEquals(1, records.size)
        val record = records.single()
        assertEquals("0.8", record.dividendPerShare)
        assertEquals("2025-12-09", record.exDividendDate)
        assertEquals("2025-12-10", record.paymentDate)
        // 公告日优先取 publish_date_ms（12-01），不是权益登记日
        assertEquals("2025-12-01", record.announceDate)
        assertEquals("2025", record.fiscalYear)
    }

    @Test
    fun `无数据_dividend_count为0且item全null_必须解析成空`() {
        val parsed = parseFuyaoDividendResponse(fixture("fuyao_dividends_empty.json"))
        assertTrue(parsed is FuyaoParseResult.Success)
        assertTrue((parsed as FuyaoParseResult.Success).records.isEmpty())
    }

    @Test
    fun `限流_code4001_返回RateLimited`() {
        val parsed = parseFuyaoDividendResponse(fixture("fuyao_rate_limited.json"))
        assertEquals(FuyaoParseResult.RateLimited, parsed)
    }

    @Test
    fun `抽查_只取每10份税前现金_不混用dividend_total`() {
        val json = """
            {"code":0,"message":"success","data":{
              "dividend_count":1,"dividend_total":99.0,
              "item":[{"per_ten_cash_before_tax":1.2,"ex_dividend_date_ms":1765238400000}]
            }}
        """.trimIndent()

        val parsed = parseFuyaoDividendResponse(json) as FuyaoParseResult.Success
        assertEquals("1.2", parsed.records.single().dividendPerShare)
    }

    @Test
    fun `thscode_场外OF_场内按交易所后缀`() {
        assertEquals("110011.OF", fuyaoThsCode("110011", onExchange = false))
        assertEquals("510300.SH", fuyaoThsCode("510300", onExchange = true))
        assertEquals("161725.SZ", fuyaoThsCode("161725", onExchange = true))
        assertEquals("510300.SH", fuyaoThsCode("sh510300", onExchange = true))
        assertEquals(null, fuyaoThsCode("abc", onExchange = true))
    }

    @Test
    fun `未配置Key_直接返回Unconfigured且不触网`() = runBlocking {
        val service = FuyaoDividendApiService { null }
        assertEquals(
            FuyaoFetchOutcome.Unconfigured,
            service.fetchDividendHistory("110011", onExchange = false)
        )
    }
}
