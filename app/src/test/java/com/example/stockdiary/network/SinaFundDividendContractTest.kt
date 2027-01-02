package com.example.stockdiary.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 真实响应契约测试：fixture 全部来自对线上接口的一次实际抓取，测试本身不联网。
 *
 * 覆盖用户点名的四类应答：有分红、无分红、拆分、空 symbol。
 * 一旦上游改字段名/改空态结构，这里会先红，而不是等真机分红静默归零。
 */
class SinaFundDividendContractTest {

    private fun fixture(name: String): String =
        javaClass.classLoader.getResourceAsStream("dividend/$name")
            ?.bufferedReader()
            ?.use { it.readText() }
            ?: error("fixture 不存在: $name")

    @Test
    fun `有分红_110011_字段映射与金额尾零`() {
        val parsed = parseSinaFundDividendResponse(
            fixture("sina_fund_110011_with_dividend.json"),
            onExchange = false
        ) ?: error("真实应答应能解析")

        assertEquals(4, parsed.records.size)
        assertFalse(parsed.hasSplit)
        val latest = parsed.records.first()
        assertEquals("2021-02-25", latest.exDividendDate)
        assertEquals("9", latest.dividendPerShare)
        assertEquals("2021-02-25", latest.announceDate)
        assertEquals("2021", latest.fiscalYear)
        assertEquals("2021-02-26", latest.paymentDate)
        assertEquals(listOf("9", "5", "3.5", "0.4"), parsed.records.map { it.dividendPerShare })
    }

    @Test
    fun `无分红_161226_返回空列表且不算拆分`() {
        // 161226 正是被污染的那只：新浪明确没有分红记录，年度库也没有（由仓库层再核对）。
        val parsed = parseSinaFundDividendResponse(
            fixture("sina_fund_161226_empty.json"),
            onExchange = false
        ) ?: error("真实应答应能解析")

        assertTrue(parsed.records.isEmpty())
        assertFalse(parsed.hasSplit)
    }

    @Test
    fun `拆分_510050_cf非空即判定拆分`() {
        val parsed = parseSinaFundDividendResponse(
            fixture("sina_fund_510050_split.json"),
            onExchange = true
        ) ?: error("真实应答应能解析")

        assertTrue(parsed.hasSplit)
        // cf[] 里带折算除权日：只算折算日之后的记录需要它
        assertEquals("2005-02-04", parsed.splitDate)
        assertTrue(parsed.records.isNotEmpty())
        val latest = parsed.records.first()
        assertEquals("2026-12-02", latest.exDividendDate)
        assertEquals("0.52", latest.dividendPerShare)
        assertEquals("2026-12-07", latest.paymentDate)
    }

    @Test
    fun `空symbol_999999_与真的没分红同形_只能返回空`() {
        // 上游对不存在的代码同样返回 fh:[]，所以「空」绝不能在本层被当成可信结论。
        val parsed = parseSinaFundDividendResponse(
            fixture("sina_fund_999999_empty.json"),
            onExchange = false
        ) ?: error("真实应答应能解析")

        assertTrue(parsed.records.isEmpty())
        assertFalse(parsed.hasSplit)
    }

    @Test
    fun `场内外派息日按资产类型选择且不混用`() {
        val json = """
            {"result":{"status":{"code":0},"data":{"fh":[
              {"qydjr":"2025-06-01","sqhlmsf":"1.2000",
               "hlffr_cw":"2025-06-10","hlffr_cn":"2025-06-12",
               "cqcxr_cw":"2025-06-05","cqcxr_cn":"2025-06-06"}
            ],"cf":[]}}}
        """.trimIndent()

        val otc = parseSinaFundDividendResponse(json, onExchange = false)!!
        assertEquals("2025-06-05", otc.records.single().exDividendDate)
        assertEquals("2025-06-10", otc.records.single().paymentDate)

        val exchange = parseSinaFundDividendResponse(json, onExchange = true)!!
        assertEquals("2025-06-06", exchange.records.single().exDividendDate)
        assertEquals("2025-06-12", exchange.records.single().paymentDate)
    }

    @Test
    fun `基金档案接口_有Datas才算存在_空Datas是不存在_失败是未知`() {
        val exists = """{"Datas":{"FCODE":"110011","SHORTNAME":"x"},"Success":true}"""
        val missing = """{"Datas":null,"Success":true}"""
        val broken = """not-json"""

        assertEquals(true, parseFundProfileExists(exists, "110011"))
        assertEquals(false, parseFundProfileExists(missing, "999999"))
        assertNull(parseFundProfileExists(broken, "110011"))
        // 响应属于另一只基金 = 未知（2027-01-01 限流串号），绝不能判成「本基金不存在」
        assertNull(parseFundProfileExists(exists, "161226"))
        // 缺 FCODE 同样无法确认身份 → 未知
        assertNull(parseFundProfileExists("""{"Datas":{"SHORTNAME":"x"},"Success":true}""", "110011"))
        FundMobileGuard.resetForTesting()
    }

    @Test
    fun `静默窗内fundExists直接返回null且一个请求都不发`() = kotlinx.coroutines.runBlocking {
        var requests = 0
        val service = SinaFundDividendApiService().apply {
            client = okhttp3.OkHttpClient.Builder()
                .addInterceptor {
                    requests++
                    throw java.io.IOException("静默窗内不应发出请求")
                }
                .build()
        }
        FundMobileGuard.markIdentityMismatch("fund_profile", "007014", "161226")
        try {
            val result = kotlinx.coroutines.withTimeout(1_000L) {
                service.fundExists("007014")
            }
            assertNull("静默窗内档案确认应按未知返回 null", result)
            assertEquals("静默窗内不得再向 fundmobapi 发无效请求", 0, requests)
        } finally {
            FundMobileGuard.resetForTesting()
        }
    }

    @Test
    fun `基金档案接口_限流串号计入身份不符并打开移动端静默窗`() {
        val other = """{"Datas":{"FCODE":"161226","SHORTNAME":"x"},"Success":true}"""
        assertNull(parseFundProfileExists(other, "015299"))
        assertTrue((SourceIdentityGuard.mismatchSnapshot()["fund_profile:015299"] ?: 0L) >= 1L)
        assertTrue(FundMobileGuard.isQuarantined())
        FundMobileGuard.resetForTesting()
        SourceIdentityGuard.resetForTesting()
    }

    @Test
    fun `基金档案接口_业务繁忙是未知_明确不存在才是false`() {
        val busy = """{"Datas":null,"ErrCode":61136,"ErrMsg":"网络繁忙","Success":false}"""
        val notFound = """{"Datas":null,"ErrCode":1,"ErrMsg":"基金代码不存在","Success":false}"""
        val okWithErrCode = """{"Datas":{"FCODE":"110011"},"ErrCode":0,"Success":true}"""

        assertNull("限流/繁忙不能当不存在", parseFundProfileExists(busy, "110011"))
        assertEquals("明确不存在才是 false", false, parseFundProfileExists(notFound, "110011"))
        assertEquals(true, parseFundProfileExists(okWithErrCode, "110011"))
    }

    @Test
    fun `金额去尾零与非法值`() {
        assertEquals("9", normalizeAmountPerTen("9.0000"))
        assertEquals("0.4", normalizeAmountPerTen("0.4000"))
        assertEquals("0.085", normalizeAmountPerTen("0.0850"))
        assertNull(normalizeAmountPerTen("0.0000"))
        assertNull(normalizeAmountPerTen(""))
        assertNull(normalizeAmountPerTen("abc"))
    }
}
