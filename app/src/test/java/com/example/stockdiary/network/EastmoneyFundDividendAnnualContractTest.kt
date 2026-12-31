package com.example.stockdiary.network

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking

/**
 * 东财基金分红年度库契约测试。
 *
 * 真实页面 fixture 证明 `var pageinfo` / `var jjfh_data` 的解析没漂；
 * 二分查找用内存页验证「定位到代码 / 确认不存在 / 相邻页补全」三个分支，不联网。
 */
class EastmoneyFundDividendAnnualContractTest {

    @Before
    fun resetGate() {
        HostTrafficGate.resetForTesting()
    }

    @After
    fun clearGate() {
        HostTrafficGate.resetForTesting()
    }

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
    fun `按代码二分定位_命中页与相邻页合并_金额元每份转元每10份`() = runBlocking {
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
    fun `按代码二分定位_代码在区间内不存在_返回codeFound=false`() = runBlocking {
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
    fun `缺jjfh_data的异常页按解析失败处理`() {
        // 只有 pageinfo 没有数据数组：不能当成「这一页确实为空」正常页
        assertNull(parseAnnualDividendPage("var pageinfo = [4, 100, 1];"))
    }

    @Test
    fun `命中页的相邻页抓取失败_整体返回null`() = runBlocking {
        val pages = mapOf(
            1 to page(4, "000001", "2024-01-02", "0.01", "000050", "2024-02-02", "0.02"),
            2 to page(4, "000051", "2024-03-02", "0.03", "000100", "2024-04-02", "0.04"),
            3 to page(4, "000101", "2024-05-02", "0.05", "000150", "2024-06-02", "0.06"),
            4 to page(4, "000151", "2024-07-02", "0.07", "000200", "2024-08-02", "0.08")
        )
        // 000100 在第 2 页末行；相邻第 3 页请求失败不能静默跳过
        val lookup = lookupAnnualDividendByCode("000100") { n ->
            if (n == 3) null else pages[n]
        }
        assertNull(lookup)
    }

    @Test
    fun `中途某页请求失败_整体返回null而不是空结论`() = runBlocking {
        val lookup = lookupAnnualDividendByCode("000150") { pageNumber ->
            if (pageNumber == 2) null else page(4, "000001", "2024-01-02", "0.01", "000050", "2024-02-02", "0.02")
        }
        assertNull(lookup)
    }

    // ---------- 分页快照的跨标的复用（2026-12-15） ----------

    /**
     * 2026-12-15 真机：28s 一轮预取只抓到 8 只场外基金，却发了 104 个请求，其中 80 个是
     * 东财年度库（每只各跑一遍二分）。根因是二分里的页缓存是方法内局部表，跨标的复用不到。
     *
     * 这里钉死：**同一份快照下，第二个标的的二分不再重复拉已经拿过的页**。
     * 4 页 fixture，两个不同代码；无快照时共要 8 个请求，有快照只要 4 个。
     */
    @Test
    fun `跨标的复用分页_第二个标的的二分不再重拉相同页`() = runBlocking {
        val service = EastmoneyFundDividendAnnualApiService()
        val asked = mutableListOf<Int>()
        service.clock = { 1000L }
        service.client = pageClient(asked) { number -> annualPages()[number] }

        val first = service.findDividendHistory("000110").getOrNull() ?: error("应能定位 000110")
        assertFalse("000110 年度库无记录（fixture 里确实没有）", first.codeFound)
        val afterFirst = asked.size
        assertEquals("第一个标的：首页 + 二分三页 = 4 个请求", 4, afterFirst)

        val second = service.findDividendHistory("000160").getOrNull() ?: error("应能定位 000160")
        assertFalse(second.codeFound)
        assertEquals(
            "第二个标的的二分全部命中快照，一个请求都不该再发（快照 4 页已齐）",
            afterFirst,
            asked.size
        )
    }

    /** 快照过期（> TTL）必须整份丢弃重建：否则页边界漂了会错页。 */
    @Test
    fun `快照过期后重新拉页`() = runBlocking {
        val service = EastmoneyFundDividendAnnualApiService()
        val asked = mutableListOf<Int>()
        var now = 1000L
        service.clock = { now }
        service.client = pageClient(asked) { number -> annualPages()[number] }

        service.findDividendHistory("000110").getOrNull() ?: error("应能定位 000110")
        val afterFirst = asked.size

        // 刚过 TTL 边界：仍然算过期
        now += AnnualDividendPageCache.TTL_MS + 1
        service.findDividendHistory("000110").getOrNull() ?: error("应能定位 000110")

        assertEquals("过期后必须重新拉同一批页", afterFirst * 2, asked.size)
    }

    /** TTL 边界：刚好等于 TTL 还算新鲜（不到期不重拉）。 */
    @Test
    fun `快照在TTL内不重拉`() = runBlocking {
        val service = EastmoneyFundDividendAnnualApiService()
        val asked = mutableListOf<Int>()
        var now = 1000L
        service.clock = { now }
        service.client = pageClient(asked) { number -> annualPages()[number] }

        service.findDividendHistory("000110").getOrNull() ?: error("应能定位 000110")
        val afterFirst = asked.size

        now += AnnualDividendPageCache.TTL_MS
        service.findDividendHistory("000110").getOrNull() ?: error("应能定位 000110")

        assertEquals("TTL 内同一页不得重拉", afterFirst, asked.size)
    }

    /**
     * 未应答（某页 500）**不得写进快照**：否则一次抖动会被固化成「该基金在年度库里没记录」，
     * 上层就可能判成可信空结论。下一次查找必须照常重试那一页。
     */
    @Test
    fun `未应答的页不进快照_下次查找仍会重试`() = runBlocking {
        val cache = AnnualDividendPageCache(createdAt = 0L)
        var failingCalls = 0
        val failing: suspend (Int) -> AnnualDividendPage? = { _ ->
            failingCalls++
            null
        }
        assertNull(cache.page(2, failing))
        assertEquals("失败的那次 fetch 确实被调了", 1, failingCalls)
        assertEquals("未应答不得留下任何页", 0, cache.cachedPageCountForTesting())

        // 同一个 key 再问：必须真的再调一次 fetch（不是命中一张空页）
        var retryCalls = 0
        val ok = cache.page(2) {
            retryCalls++
            page(4, "000051", "2024-03-02", "0.03", "000100", "2024-04-02", "0.04")
        }
        assertEquals(
            "未应答不得缓存成空页，第二次必须重新请求",
            "000051",
            ok?.rows?.first()?.code
        )
        assertEquals("第二次必须真的发了一次 fetch", 1, retryCalls)
        assertEquals(1, cache.cachedPageCountForTesting())
    }

    /**
     * 并发安全：预取并发 2 会同时查两个标的，可能同时 miss 同一页。
     *
     * 页面容器用 ConcurrentHashMap + putIfAbsent（不加 Mutex）：两个协程各自都发了请求是允许的
     * 最坏情况，但**不能**丢页、串页、抛 CME，两边拿到的结果必须各自正确。
     */
    @Test
    fun `两个标的并发查同一批页_不丢页不串数据`() = runBlocking {
        val service = EastmoneyFundDividendAnnualApiService()
        val asked = java.util.Collections.synchronizedList(mutableListOf<Int>())
        service.clock = { 1000L }
        service.client = pageClient(asked) { number ->
            // 让两个协程真的撞在同一个窗口里
            Thread.sleep(2)
            annualPages()[number]
        }

        val results: List<Result<AnnualDividendLookup>> = coroutineScope {
            val a = async { service.findDividendHistory("000110") }
            val b = async { service.findDividendHistory("000160") }
            listOf(a.await(), b.await())
        }

        results.forEach { result ->
            val lookup = result.getOrNull() ?: error("并发下也必须拿到结论而不是 null")
            assertFalse(lookup.codeFound)
            assertTrue("越界防御产生的空页不该被当成某只基金的记录", lookup.records.isEmpty())
        }
        assertTrue("并发下同一页最坏抓两次，不得指数级放大: $asked", asked.size <= 8)
    }

    /** 取页的桩客户端：按 URL 里的 `page=N` 返回对应的年度库 JS 页。 */
    private fun pageClient(
        asked: MutableList<Int>,
        pageFor: (Int) -> AnnualDividendPage?
    ): okhttp3.OkHttpClient = okhttp3.OkHttpClient.Builder().addInterceptor { chain ->
        val request = chain.request()
        val number = Regex("page=(\\d+)").find(request.url.toString())
            ?.groupValues?.get(1)?.toIntOrNull() ?: 0
        synchronized(asked) { asked.add(number) }
        val page = pageFor(number)
        val body = if (page == null) {
            "server error"
        } else {
            "var pageinfo = [${page.totalPages}, 100, $number]; var jjfh_data=" +
                page.rows.joinToString(",", prefix = "[", postfix = "]") { row ->
                    """["${row.code}","${row.name}","${row.registerDate}","${row.exDate}",""" +
                        """"${row.cashPerShare}","${row.payDate}","${row.type}"]"""
                } + ";"
        }
        okhttp3.Response.Builder()
            .request(request)
            .protocol(okhttp3.Protocol.HTTP_1_1)
            .code(if (page == null) 500 else 200)
            .message(if (page == null) "err" else "OK")
            .body(body.toResponseBody("application/javascript".toMediaType()))
            .build()
    }.build()

    /** 4 页 × 2 行的年度库 fixture（与二分用例同形，页按代码升序）。 */
    private fun annualPages(): Map<Int, AnnualDividendPage> = mapOf(
        1 to page(4, "000001", "2024-01-02", "0.01", "000050", "2024-02-02", "0.02"),
        2 to page(4, "000051", "2024-03-02", "0.03", "000100", "2024-04-02", "0.04"),
        3 to page(4, "000101", "2024-05-02", "0.05", "000150", "2024-06-02", "0.06"),
        4 to page(4, "000151", "2024-07-02", "0.07", "000200", "2024-08-02", "0.08")
    )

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
