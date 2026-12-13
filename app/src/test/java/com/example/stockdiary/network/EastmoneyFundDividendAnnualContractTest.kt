package com.example.stockdiary.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 东财基金分红年度库契约测试。
 *
 * 真实页面 fixture 证明 `var pageinfo` / `var jjfh_data` 的解析没漂；
 * 二分查找用内存页验证「定位到代码 / 确认不存在 / 相邻页补全」三个分支，不联网。
 */
class EastmoneyFundDividendAnnualContractTest {

    private fun fixture(name: String): String =
        javaClass.classLoader.getResourceAsStream("dividend/$name")
            ?.bufferedReader()
            ?.use { it.readText() }
            ?: error("fixture 不存在: $name")

    @Test
    fun `真实年度库页面_能读出总页数与行字段`() {
        val page = parseAnnualDividendPage(fixture("eastmoney_annual_page_2024.js"))
            ?: error("真实应答应能解析")

        assertEquals(67, page.totalPages)
        assertEquals(100, page.rows.size)
        val first = page.rows.first()
        assertEquals("000005", first.code)
        assertEquals("2024-03-25", first.registerDate)
        assertEquals("2024-03-25", first.exDate)
        assertEquals("0.0085", first.cashPerShare)
        assertEquals("2024-03-26", first.payDate)
        assertEquals("6", first.type)
    }

    @Test
    fun `按代码二分定位_命中页与相邻页合并_金额元每份转元每10份`() = kotlinx.coroutines.runBlocking {
        val pages = mapOf(
            1 to page(4, "000001", "2024-01-02", "0.01", "000050", "2024-02-02", "0.02"),
            2 to page(4, "000051", "2024-03-02", "0.03", "000100", "2024-04-02", "0.04"),
            3 to page(4, "000101", "2024-05-02", "0.05", "000150", "2024-06-02", "0.06"),
            4 to page(4, "000151", "2024-07-02", "0.07", "000200", "2024-08-02", "0.08")
        )

        val lookup = lookupAnnualDividendByCode("000150") { pages[it] } ?: error("应能定位")
        assertTrue(lookup.codeFound)
        // 000150 在第 3 页最后一行；相邻页不应混入别的代码
        assertEquals(1, lookup.records.size)
        assertEquals("2024-06-02", lookup.records.single().exDividendDate)
        assertEquals("0.6", lookup.records.single().dividendPerShare)
    }

    @Test
    fun `按代码二分定位_代码在区间内不存在_返回codeFound=false`() = kotlinx.coroutines.runBlocking {
        val pages = mapOf(
            1 to page(4, "000001", "2024-01-02", "0.01", "000050", "2024-02-02", "0.02"),
            2 to page(4, "000051", "2024-03-02", "0.03", "000100", "2024-04-02", "0.04"),
            3 to page(4, "000101", "2024-05-02", "0.05", "000150", "2024-06-02", "0.06"),
            4 to page(4, "000151", "2024-07-02", "0.07", "000200", "2024-08-02", "0.08")
        )

        val lookup = lookupAnnualDividendByCode("000120") { pages[it] } ?: error("应能判定")
        assertFalse(lookup.codeFound)
        assertTrue(lookup.records.isEmpty())
    }

    @Test
    fun `中途某页请求失败_整体返回null而不是空结论`() = kotlinx.coroutines.runBlocking {
        val lookup = lookupAnnualDividendByCode("000150") { pageNumber ->
            if (pageNumber == 2) null else page(4, "000001", "2024-01-02", "0.01", "000050", "2024-02-02", "0.02")
        }
        assertNull(lookup)
    }

    private fun page(
        totalPages: Int,
        code1: String,
        ex1: String,
        cash1: String,
        code2: String,
        ex2: String,
        cash2: String
    ) = AnnualDividendPage(
        totalPages = totalPages,
        rows = listOf(
            AnnualDividendRow(code1, "基金$code1", ex1, ex1, cash1, ex1, "1"),
            AnnualDividendRow(code2, "基金$code2", ex2, ex2, cash2, ex2, "1")
        )
    )
}
