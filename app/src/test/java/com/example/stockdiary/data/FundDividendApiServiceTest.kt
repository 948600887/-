package com.example.stockdiary.data

import com.example.stockdiary.network.FundDividendApiService
import com.example.stockdiary.network.FundDividendPageVerdict
import com.example.stockdiary.network.HtmlFetcher
import com.example.stockdiary.network.JsoupHtmlFetcher
import com.example.stockdiary.network.classifyFundDividendPage
import com.example.stockdiary.network.countDividendDataRows
import com.example.stockdiary.network.fundDividendSuspiciousMessage
import com.example.stockdiary.network.isRealDividendPage
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import org.jsoup.HttpStatusException
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 场外基金分红 API 服务 [FundDividendApiService] 的回归（解析 + 单位换算 + 网络层降级）。
 *
 * `client` 与 `htmlFetcher` 都提为 `internal var` 注入：MockK 客户端负责 OkHttp 路径，
 * [HtmlFetcher] 负责「OkHttp 失败后那一次 HTML 兜底」。**两者在单测里都是假实现，
 * 本类不会发出任何真实网络请求** —— 从前 HTML 兜底是静态 `Jsoup.connect`，注入不了，
 * 只能靠「先让假 client 应答」把降级分支绕开，KDoc 自认「一旦走到 Jsoup 就打真实网络」。
 * [isRealDividendPage] 与 [FundDividendApiService.parseFundDividendAmount] 本就是 internal，
 * 可直接单测。
 */
class FundDividendApiServiceTest {

    private val service = FundDividendApiService()

    /** 原始 OkHttp 客户端：`@After` 复原，避免用例之间用着彼此注入的假客户端。 */
    private val defaultClient = service.client

    /**
     * 测试用：取页面**第一张**表的数据行数。
     *
     * 仅用于单表 fixture（`countDividendDataRows` 本身的单元契约测试）。
     * 生产侧分母口径自 35bf16c 起改为「所有产出记录的表累加」，多表页面请直接用
     * [FundDividendApiService.parseDividendHtmlDetailed] 返回的 `expectedRowCount`，
     * 不要再拿「第一张表」当整页分母（那是已作废的旧口径）。
     */
    private fun countFirstTableRows(html: String): Int =
        countDividendDataRows(org.jsoup.Jsoup.parse(html).select("table").first()!!)

    private val fundHtml = """
        <html><head><title>测试基金(110011)基金分红送配</title></head>
        <body>
        <table>
          <tr><th>年份</th><th>权益登记日</th><th>除息日</th><th>每10份分红</th><th>分红发放日</th></tr>
          <tr><td>2023</td><td>2023-06-05</td><td>2023-06-06</td><td>1.20</td><td>2023-06-09</td></tr>
        </table>
        </body></html>
    """.trimIndent()

    // ---------- 解析 ----------

    @Test
    fun `parseDividendHtml 解析基金分红表_含分红发放日`() {
        val records = service.parseDividendHtml(fundHtml, "110011")
        assertEquals(1, records.size)
        val r = records[0]
        assertEquals("2023-06-06", r.exDividendDate)
        assertEquals("1.2", r.dividendPerShare)
        assertEquals("2023-06-05", r.announceDate)
        assertEquals("2023", r.fiscalYear)
        assertEquals("2023-06-09", r.paymentDate)
    }

    @Test
    fun `parseDividendHtml 脏数据降级为空不崩`() {
        assertTrue(service.parseDividendHtml("<html><body>暂无分红信息!</body></html>", "110011").isEmpty())
        assertTrue(service.parseDividendHtml("", "110011").isEmpty())
    }

    @Test
    fun `parseDividendHtml 除息日脏月份行被丢弃_合法行保留`() {
        // 2026-13-01 形态合法但日历不存在：曾让消费端 month=13 炸 IndexOutOfBounds，
        // 现在必须在入口就丢；同一表里的合法行不受影响
        val html = """
            <table>
              <tr><th>年份</th><th>权益登记日</th><th>除息日</th><th>每10份分红</th><th>分红发放日</th></tr>
              <tr><td>2026</td><td>2026-12-30</td><td>2026-13-01</td><td>1.20</td><td>2026-12-31</td></tr>
              <tr><td>2023</td><td>2023-06-05</td><td>2023-06-06</td><td>1.20</td><td>2023-06-09</td></tr>
            </table>
        """.trimIndent()

        val records = service.parseDividendHtml(html, "110011")

        assertEquals(1, records.size)
        assertEquals("2023-06-06", records[0].exDividendDate)
    }

    @Test
    fun `解析到拆分详情时标记hasSplit`() {
        val html = """
            <html><head><title>测试基金(260101)基金分红送配</title></head>
            <body>
            <table>
              <tr><th>年份</th><th>权益登记日</th><th>除息日</th><th>每10份分红</th><th>分红发放日</th></tr>
              <tr><td>2026</td><td>2026-01-09</td><td>2026-01-12</td><td>0.1000</td><td>2026-01-13</td></tr>
            </table>
            <table>
              <tr><th>年份</th><th>拆分折算日</th><th>拆分类型</th><th>拆分折算比例</th></tr>
              <tr><td>2007</td><td>2007-03-19</td><td>份额折算</td><td>1:2.1307</td></tr>
            </table>
            </body></html>
        """.trimIndent()

        val parsed = service.parseDividendHtmlDetailed(html, "260101")

        assertTrue(parsed.hasSplit)
        assertEquals("2007-03-19", parsed.splitDate)
        assertEquals(1, parsed.records.size)
        assertTrue(com.example.stockdiary.network.hasFundShareSplit(html))
    }

    @Test
    fun `暂无拆分信息的页面不标记hasSplit`() {
        val html = """
            <html><head><title>测试基金(110011)基金分红送配</title></head>
            <body>
            <table>
              <tr><th>年份</th><th>权益登记日</th><th>除息日</th><th>每10份分红</th><th>分红发放日</th></tr>
              <tr><td>2023</td><td>2023-06-05</td><td>2023-06-06</td><td>1.20</td><td>2023-06-09</td></tr>
            </table>
            <table>
              <tr><th>年份</th><th>拆分折算日</th><th>拆分类型</th><th>拆分折算比例</th></tr>
              <tr><td colspan="4">暂无拆分信息!</td></tr>
            </table>
            </body></html>
        """.trimIndent()

        assertFalse(service.parseDividendHtmlDetailed(html, "110011").hasSplit)
        assertTrue(service.parseDividendHtmlDetailed(html, "110011").splitDate == null)
        assertFalse(com.example.stockdiary.network.hasFundShareSplit(html))
    }

    // ---------- 单位换算 ----------

    @Test
    fun `parseFundDividendAmount 每10份直接取值`() {
        assertEquals(0.2, service.parseFundDividendAmount("每10份派现金0.2000元"), 1e-9)
        assertEquals(1.5, service.parseFundDividendAmount("每10份派现金1.5元"), 1e-9)
    }

    @Test
    fun `parseFundDividendAmount 每份换算成每10份`() {
        assertEquals(0.2, service.parseFundDividendAmount("每份派现金0.0200元"), 1e-9)
    }

    @Test
    fun `parseFundDividendAmount 空或无法解析返回 0`() {
        assertEquals(0.0, service.parseFundDividendAmount(""), 1e-9)
        assertEquals(0.0, service.parseFundDividendAmount("abc"), 1e-9)
    }

    @Test
    fun `parseFundDividendAmount 非标准文案不把每10份的10当金额`() {
        // 旧兜底拼全文数字会得到 100.2 / 100.35 → 超 100 上限被丢弃
        assertEquals(0.2, service.parseFundDividendAmount("每10份分红0.2000元"), 1e-9)
        assertEquals(0.35, service.parseFundDividendAmount("每10份派 0.3500元"), 1e-9)
        assertEquals(0.2, service.parseFundDividendAmount("每10份派现金人民币0.2000元"), 1e-9)
        assertEquals(0.2, service.parseFundDividendAmount("每份派现金0.0200元"), 1e-9)
        assertEquals(0.2, service.parseFundDividendAmount("每10份分红 0.2000 元"), 1e-9)
    }

    @Test
    fun `parseFundDividendAmount 无单元格单位时用表头单位作权威依据`() {
        // 表头「每份分红」+ 单元格裸数字 0.0200 -> 0.2（每10份口径）
        assertEquals(
            0.2,
            service.parseFundDividendAmount(
                "0.0200",
                FundDividendApiService.DividendAmountUnit.PER_SHARE
            ),
            1e-9
        )
        // 表头「每10份分红」+ 单元格裸数字 1.20 -> 1.2
        assertEquals(
            1.2,
            service.parseFundDividendAmount(
                "1.20",
                FundDividendApiService.DividendAmountUnit.PER_TEN_SHARES
            ),
            1e-9
        )
    }

    @Test
    fun `parseFundDividendAmount 单元格单位优先于表头`() {
        assertEquals(
            0.2,
            service.parseFundDividendAmount(
                "每份派现金0.0200元",
                FundDividendApiService.DividendAmountUnit.PER_TEN_SHARES
            ),
            1e-9
        )
    }

    @Test
    fun `parseFundDividendAmount 表头和单元格都无单位时不默认按每10份猜测`() {
        assertEquals(0.0, service.parseFundDividendAmount("1.20"), 1e-9)
    }

    @Test
    fun `parseDividendHtml 表头每份分红_单元格裸金额按每份换算`() {
        val html = """
            <table>
              <tr><th>年份</th><th>权益登记日</th><th>除息日</th><th>每份分红</th><th>分红发放日</th></tr>
              <tr><td>2023</td><td>2023-06-05</td><td>2023-06-06</td><td>0.0200</td><td>2023-06-09</td></tr>
            </table>
        """.trimIndent()
        val records = service.parseDividendHtml(html, "110011")
        assertEquals(1, records.size)
        assertEquals("0.2", records[0].dividendPerShare)
    }

    @Test
    fun `parseDividendHtml 表头每10份分红_单元格裸金额保持每10份口径`() {
        val html = """
            <table>
              <tr><th>年份</th><th>权益登记日</th><th>除息日</th><th>每10份分红</th><th>分红发放日</th></tr>
              <tr><td>2023</td><td>2023-06-05</td><td>2023-06-06</td><td>1.20</td><td>2023-06-09</td></tr>
            </table>
        """.trimIndent()
        val records = service.parseDividendHtml(html, "110011")
        assertEquals(1, records.size)
        assertEquals("1.2", records[0].dividendPerShare)
    }

    @Test
    fun `parseDividendHtml 表头与单元格都无单位时跳过该行`() {
        val html = """
            <table>
              <tr><th>年份</th><th>权益登记日</th><th>除息日</th><th>分红</th><th>分红发放日</th></tr>
              <tr><td>2023</td><td>2023-06-05</td><td>2023-06-06</td><td>1.20</td><td>2023-06-09</td></tr>
            </table>
        """.trimIndent()
        val records = service.parseDividendHtml(html, "110011")
        assertTrue("无法判定每份/每10份单位时必须跳过该行", records.isEmpty())
    }

    // ---------- 是否真分红页 ----------

    @Test
    fun `isRealDividendPage 有权益登记日表头为真`() {
        assertTrue(isRealDividendPage("<table><tr><th>权益登记日</th></tr></table>"))
    }

    @Test
    fun `isRealDividendPage 暂无分红信息也为真`() {
        assertTrue(isRealDividendPage("本基金暂无分红信息!"))
    }

    @Test
    fun `isRealDividendPage 无表头无提示为假`() {
        assertFalse(isRealDividendPage("<html><body>反爬验证页面</body></html>"))
    }

    // ---------- 网络层（拿到真分红页即成功） ----------

    /**
     * 造一个「每次 execute 都是**全新**响应对象」的假客户端。
     *
     * 必须每次新建 [Response]：`Response.use {}` 会关掉 body，复用同一个 Response 时
     * 第二次读到的不是页面，OkHttp 路径会降级到 HTML 兜底那一支 —— 而那时若没有注入
     * 假 [HtmlFetcher]，生产默认实现（Jsoup）就会打真实网络，单测变成联网测试。
     * 本类现在对需要降级的用例一律注入假件；这条注释保留是因为它就是当初事故的成因。
     *
     * @param html 每次 execute 返回的响应体
     * @param requestedUrls 按调用顺序收集请求 URL（用于断言 cache-bust 重试真的发生）；
     *        并发用例要传线程安全的实现（如 `CopyOnWriteArrayList`）
     * @return Pair(注入用的 client, 已发起的新建 Call 计数读取器)
     */
    private fun mockClientReturning(
        html: String,
        requestedUrls: MutableList<String>
    ): Pair<OkHttpClient, () -> Int> {
        // 并发用例会从多个线程进 answers，计数必须是原子的
        val newCallCount = java.util.concurrent.atomic.AtomicInteger(0)
        fun freshResponse(): Response = Response.Builder()
            .request(Request.Builder().url("https://example.com/fhsp_110011.html").build())
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .body(ResponseBody.create("text/html; charset=utf-8".toMediaTypeOrNull(), html))
            .build()
        val call = mockk<Call>()
        every { call.execute() } answers { freshResponse() }
        val client = mockk<OkHttpClient>(relaxed = true)
        every { client.newCall(any()) } answers {
            newCallCount.incrementAndGet()
            requestedUrls.add(firstArg<Request>().url.toString())
            call
        }
        return client to { newCallCount.get() }
    }

    @Test
    fun `getFundDividendHistory 真分红页 200 响应解析成功`() = runBlocking {
        val urls = mutableListOf<String>()
        val (client, _) = mockClientReturning(fundHtml, urls)
        service.client = client

        val result = service.getFundDividendHistory("110011")

        assertTrue(result.isSuccess)
        assertEquals(1, result.getOrNull()!!.size)
        assertEquals("2023-06-06", result.getOrNull()!![0].exDividendDate)
        // 解析成功就不要再 cache-bust 重抓（重抓是残缺页的补救，不是日常路径）
        assertEquals(1, urls.size)
    }

    @Test
    fun `getFundDividendHistory 有表头但解析0条时按解析可疑失败_不产生success空列表`() = runBlocking {
        // R1 端到端回归：真机日志里 79 次「HTTP 200 / 41KB / 含分红表格 / 解析 0 条」。
        // 旧逻辑把它当「确实无分红」返回 success(emptyList())，Repository 随即删旧记录 +
        // 写 7 天负缓存，年化收入在点刷新后当场缩水。现在必须失败，让上层保留旧记录。
        //
        // 注意 mock 口径：**每次 execute 都返回全新的 headerOnly 响应**。从前写成
        // `every { call.execute() } returns resp`（同一个 Response 复用），第一次 `.use{}`
        // 关掉 body 后第二次读不到页面 → OkHttp 路径判 NOT_A_DIVIDEND_PAGE → 落到 Jsoup
        // 兜底打**真实网络**，真机环境下反而抓到 110011 的真分红页返回 success，
        // 用例于是「偶发」失败并与网络状况耦合。这不是源码回归，是 mock 缺陷。
        val headerOnly = """
            <table>
              <tr><th>年份</th><th>权益登记日</th><th>除息日</th><th>每10份分红</th><th>分红发放日</th></tr>
            </table>
        """.trimIndent()
        val urls = mutableListOf<String>()
        val (client, countCalls) = mockClientReturning(headerOnly, urls)
        service.client = client

        val result = service.getFundDividendHistory("110011")

        assertTrue("有表头但 0 条必须失败（保留旧分红记录），不能是 success(emptyList)", result.isFailure)
        assertTrue(
            "失败原因必须是解析可疑（上层据此保留旧记录），实际=${result.exceptionOrNull()}",
            result.exceptionOrNull() is com.example.stockdiary.network.SuspiciousFundDividendParseException
        )
        // cache-bust 重试确实发生了一次：第二个 URL 带时间戳，且只重试一次（不会无限放大请求量）
        assertEquals("解析可疑应重抓一次，实际 URL=$urls", 2, countCalls())
        assertTrue("第二次必须是带缓存破坏参数的 URL: $urls", urls[1].contains("?t="))
        assertFalse("第一次不应带 cache-bust 参数: $urls", urls[0].contains("?t="))
        // 解析可疑不计入整源熔断：一轮几十个空页面不该把整源静默屏蔽
        assertFalse(FundDividendApiService.fhspIsOpenForTesting())
        assertEquals(
            "解析可疑不是源故障，连续失败计数不该被推高",
            0,
            FundDividendApiService.fhspConsecutiveForTesting()
        )
    }

    /**
     * 死锁回归（2026-12 前一会话引入、本次修复）：解析可疑的重试从前写成
     * 「try 块里 `return@withContext getFundDividendHistory(cacheBust = true)`」，
     * Kotlin 先求值递归调用再跑 finally，于是递归时 permit 仍被持有：
     * 降级档 [FundDividendApiService.fhspDegradedMutex] 是不可重入 Mutex → 永久挂起，
     * 健康档 Semaphore(2) 也不够两只基金同时命中时用。
     *
     * 这里在**降级档**下跑一次解析可疑，断言它在超时前正常返回失败（重试已完成）。
     * 修复前本用例会挂死在第二次 `lock()` 上（最多等到 withTimeout 抛出）。
     */
    @Test
    fun `降级档解析可疑重试不死锁_释放permit后才重抓`() = runBlocking {
        FundDividendApiService.fhspResetForTesting()
        // 模拟「刚从熔断恢复」的降级档：并发闸门走不可重入的 Mutex
        FundDividendApiService.fhspDegraded = true
        FundDividendApiService.resetPoliteGateForTesting()
        val headerOnly = """
            <table>
              <tr><th>年份</th><th>权益登记日</th><th>除息日</th><th>每10份分红</th><th>分红发放日</th></tr>
            </table>
        """.trimIndent()
        val urls = mutableListOf<String>()
        val (client, countCalls) = mockClientReturning(headerOnly, urls)
        service.client = client

        try {
            // 超时只作测试侧护栏：修复前这个调用永不返回，超时能把「死锁」暴露成失败，
            // 而不是让整个测试任务挂住。生产代码里刻意不加 withTimeout（问题不是慢，是死锁）。
            val result = withTimeout(30_000L) { service.getFundDividendHistory("110011") }

            assertTrue("降级档下解析可疑仍应返回失败", result.isFailure)
            assertEquals("降级档也必须完成一次 cache-bust 重抓", 2, countCalls())
        } finally {
            FundDividendApiService.fhspResetForTesting()
        }
    }

    /**
     * 同上那条死锁回归的**健康档**变体（覆盖缺口：降级档一只就必死，健康档不然）。
     *
     * 为什么必须 3 只并发：健康档闸门是 `Semaphore(2)`。单只基金持有 1 个 permit 后递归
     * 再申请第 2 个，此时 2 个 permit 都还空着 → 侥幸拿到、正常返回，用例永远不会红；
     * 2 只并发在时序上也没有保证（若第 2 只还没拿到 permit，第 1 只就能独吞两个）。
     * 只有 3 只并发时，必然出现「2 只各持 1 个 permit、同时申请第 2 个 → 可用数 0」的
     * 互等死锁 —— 这就是健康档的独有形态，将来谁把重试写回持锁递归，这一例必须报警。
     *
     * 时序保证（避免偶发假绿）：
     * - 先把 [FundDividendApiService.lastOtcRequestAt] 预置成「刚刚」，让第一只也要等满一个
     *   匀速闸门间隔（1s）。这段时间足够三个协程全部进入闸门，不会出现「第 3 只还没到、
     *   第 1 只已递归完」的侥幸窗口；
     * - 匀速闸门是进程级共享状态，由 `@After resetBackoff` 统一复位（从前只在个别用例里
     *   手动复位，KDoc 却写着「用例前后都复位」—— 注释比实现强，已补上）；这里额外说明
     *   是为了把它的影响算进 30s 护栏预算：6 次真实请求 × 1s ≈ 6s。
     */
    @Test
    fun `健康档三只并发同时命中解析可疑不死锁_释放permit后才各自重抓`() = runBlocking {
        // 健康档 = fhspDegraded 为 false（fhspResetForTesting 会置 false）
        FundDividendApiService.fhspResetForTesting()
        assertFalse("本用例要求健康档，实际处于降级档", FundDividendApiService.fhspDegraded)
        // 预置成「刚刚请求过」：三只的第一发都要等满 1 个间隔，保证它们同时卡在闸门里
        FundDividendApiService.lastOtcRequestAt = System.currentTimeMillis()

        val headerOnly = """
            <table>
              <tr><th>年份</th><th>权益登记日</th><th>除息日</th><th>每10份分红</th><th>分红发放日</th></tr>
            </table>
        """.trimIndent()
        // 三只并发会从多线程写 url 列表：用线程安全实现
        val urls = java.util.concurrent.CopyOnWriteArrayList<String>()
        val (client, countCalls) = mockClientReturning(headerOnly, urls)
        service.client = client
        val codes = listOf("110011", "110012", "110013")

        try {
            // withTimeout 只作测试侧护栏：死锁时让它表现为可归因的超时异常，
            // 而不是把整个 Gradle 测试任务挂住（生产代码里刻意不加 withTimeout）。
            val results = withTimeout(30_000L) {
                coroutineScope {
                    val deferred = codes.map { code ->
                        async(Dispatchers.IO) { service.getFundDividendHistory(code) }
                    }
                    // 给三个协程足够时间都进入闸门（健康档 2 个 permit + 1 个排队）
                    delay(300)
                    deferred.awaitAll()
                }
            }

            assertEquals("三只并发应各有一个结果", 3, results.size)
            results.forEachIndexed { i, r ->
                assertTrue(
                    "第 ${i + 1} 只(${codes[i]}) 解析可疑应返回失败，实际=$r",
                    r.isFailure
                )
            }
            // 每只各抓 2 次（原始 + cache-bust）→ 6 次；permit 在重试前已释放，不会互相饿死
            assertEquals("三只并发共应发起 6 次真实请求", 6, countCalls())
            assertEquals("三只都要走到 cache-bust 那一发", 6, urls.size)
            assertFalse("解析可疑不触发整源熔断", FundDividendApiService.fhspIsOpenForTesting())
            assertEquals(
                "解析可疑不是源故障，连续失败计数不该被推高",
                0,
                FundDividendApiService.fhspConsecutiveForTesting()
            )
        } finally {
            FundDividendApiService.fhspResetForTesting()
            FundDividendApiService.resetPoliteGateForTesting()
        }
    }

    // ---------- 限流退避（514/429）电路熔断 ----------

    /**
     * 退避期间顶部短路：把退避窗口设为未来时间，注入一个「一旦被调用就抛错」的客户端，
     * 调用 [FundDividendApiService.getFundDividendHistory] 必须直接失败，**且绝不发起任何网络请求**
     * （否则抛出 AssertionError 使测试失败）。
     */
    @Test
    fun `getFundDividendHistory 退避期间顶部短路不发起网络请求`() = runBlocking {
        // 退避窗口设为未来 60s
        FundDividendApiService.rateLimitedUntil = System.currentTimeMillis() + 60_000L

        // 伪造客户端：任何网络调用都抛错，用于证明短路确实拦在请求之前
        val explodingClient = mockk<OkHttpClient>(relaxed = true)
        every { explodingClient.newCall(any()) } throws AssertionError("退避期间不应发起网络请求")
        service.client = explodingClient

        val result = service.getFundDividendHistory("110011")

        assertTrue("退避期间应直接失败", result.isFailure)
    }

    /**
     * 命中 514 触发退避，随后调用被短路：
     * 1) 注入返回 514 的假客户端，调用一次 → 断言失败（并设下退避窗口）；
     * 2) 换上「一旦被调用就抛错」的客户端再次调用 → 必须被顶部短路，否则抛 AssertionError。
     */
    @Test
    fun `getFundDividendHistory 命中514触发退避后后续调用被短路`() = runBlocking {
        val rateLimitResp = Response.Builder()
            .request(Request.Builder().url("https://fundf10.eastmoney.com/fhsp_110011.html").build())
            .protocol(Protocol.HTTP_1_1)
            .code(514)
            .message("Frequency Capped")
            .body(ResponseBody.create("text/html; charset=utf-8".toMediaTypeOrNull(), ""))
            .build()
        val call = mockk<Call>()
        every { call.execute() } returns rateLimitResp
        val client = mockk<OkHttpClient>(relaxed = true)
        every { client.newCall(any()) } returns call
        service.client = client

        // 第一次：真实命中 514
        val first = service.getFundDividendHistory("110011")
        assertTrue("命中 514 应失败", first.isFailure)

        // 退避窗口此时已被置为未来时间
        assertTrue(
            "命中 514 应进入退避窗口",
            FundDividendApiService.rateLimitedUntil > System.currentTimeMillis()
        )

        // 第二次：换上爆炸客户端，必须被短路（若触达网络则抛 AssertionError 使测试失败）
        val explodingClient = mockk<OkHttpClient>(relaxed = true)
        every { explodingClient.newCall(any()) } throws AssertionError("退避期间不应再次发起网络请求")
        service.client = explodingClient

        val second = service.getFundDividendHistory("110011")
        assertTrue("退避期间应被短路直接失败", second.isFailure)
    }

    // ---------- A16 残缺解析判定（countDividendDataRows + classifyFundDividendPage） ----------

    @Test
    fun `classifyFundDividendPage 记录数远少于实际数据行_判解析可疑`() {
        // 分红表实际有 10 个数据行，却只解析出 2 条（模拟残缺解析）：必须 SUSPICIOUS_EMPTY_PARSE
        // （保留旧记录），绝不能当 HAS_RECORDS 放行去洗库 —— 否则「首次 10 条 / 二次仅 2 条」
        // 会把另外 8 条分红记录删掉，年化收入当场缩水。
        val html = """
            <table>
              <tr><th>年份</th><th>权益登记日</th><th>除息日</th><th>每10份分红</th><th>分红发放日</th></tr>
              <tr><td>2015</td><td>2015-06-01</td><td>2015-06-02</td><td>1.00</td><td>2015-06-05</td></tr>
              <tr><td>2016</td><td>2016-06-01</td><td>2016-06-02</td><td>1.10</td><td>2016-06-05</td></tr>
              <tr><td>2017</td><td>2017-06-01</td><td>2017-06-02</td><td>1.20</td><td>2017-06-05</td></tr>
              <tr><td>2018</td><td>2018-06-01</td><td>2018-06-02</td><td>1.30</td><td>2018-06-05</td></tr>
              <tr><td>2019</td><td>2019-06-01</td><td>2019-06-02</td><td>1.40</td><td>2019-06-05</td></tr>
              <tr><td>2020</td><td>2020-06-01</td><td>2020-06-02</td><td>1.50</td><td>2020-06-05</td></tr>
              <tr><td>2021</td><td>2021-06-01</td><td>2021-06-02</td><td>1.60</td><td>2021-06-05</td></tr>
              <tr><td>2022</td><td>2022-06-01</td><td>2022-06-02</td><td>1.70</td><td>2022-06-05</td></tr>
              <tr><td>2023</td><td>2023-06-01</td><td>2023-06-02</td><td>1.80</td><td>2023-06-05</td></tr>
              <tr><td>2024</td><td>2024-06-01</td><td>2024-06-02</td><td>1.90</td><td>2024-06-05</td></tr>
            </table>
        """.trimIndent()
        // 解析只解出 2 条（残缺），但 countDividendDataRows 数出 10 行 → 2 远小于 10 → 触发可疑
        assertEquals(
            FundDividendPageVerdict.SUSPICIOUS_EMPTY_PARSE,
            classifyFundDividendPage(html, recordCount = 2, expectedRowCount = countFirstTableRows(html))
        )
    }

    @Test
    fun `classifyFundDividendPage 解析完整_记录数接近实际行数_判有记录`() {
        // 解析出的记录数与实际数据行数接近（完整页），必须 HAS_RECORDS，正常落库。
        val html = """
            <table>
              <tr><th>年份</th><th>权益登记日</th><th>除息日</th><th>每10份分红</th><th>分红发放日</th></tr>
              <tr><td>2023</td><td>2023-06-05</td><td>2023-06-06</td><td>1.20</td><td>2023-06-09</td></tr>
            </table>
        """.trimIndent()
        assertEquals(
            FundDividendPageVerdict.HAS_RECORDS,
            classifyFundDividendPage(html, recordCount = 1, expectedRowCount = countFirstTableRows(html))
        )
    }

    @Test
    fun `countDividendDataRows 只数数据行不含表头与汇总行`() {
        val html = """
            <table>
              <tr><th>年份</th><th>权益登记日</th><th>除息日</th><th>每10份分红</th><th>分红发放日</th></tr>
              <tr><td>2023</td><td>2023-06-05</td><td>2023-06-06</td><td>1.20</td><td>2023-06-09</td></tr>
              <tr><td>2024</td><td>2024-06-05</td><td>2024-06-06</td><td>1.30</td><td>2024-06-09</td></tr>
              <tr><td>共 1 页</td></tr>
            </table>
        """.trimIndent()
        assertEquals(2, countFirstTableRows(html))
    }

    @Test
    fun `多表拆分页面_分母累加全部读取的表_不误判残缺`() {
        // 【旧口径已作废】从前解析器「遇到第一张表产出记录就 break」，分母也只算第一张表
        // （1 行），于是下面这条 1+2 的拆分页断言的是 records=1 / expected=1。
        //
        // 那个口径本身就是 11-11 遗留风险的来源：天天基金把同一只基金的分红拆成多张表时，
        // 首抓只读第一张表、只拿一部分记录，却被 A16 判定为「完整」→ 成功落库 + 24h 固化，
        // 后面几张表的分红在一天内都不会被重抓。
        //
        // 35bf16c 起改为「读取所有产出记录的表、分母累加、按 (除息日, 每份分红, 发放日) 去重」：
        // 同一页里 1 + 2 行必须全部解析出来，分母也必须是 3（合并后的行数），
        // 3 条 / 3 行 → HAS_RECORDS，仍然不能误判残缺（否则会反复失败 + 指数退避）。
        val html = """
            <table>
              <tr><th>年份</th><th>权益登记日</th><th>除息日</th><th>每10份分红</th><th>分红发放日</th></tr>
              <tr><td>2024</td><td>2024-06-05</td><td>2024-06-06</td><td>1.30</td><td>2024-06-09</td></tr>
            </table>
            <table>
              <tr><th>年份</th><th>权益登记日</th><th>除息日</th><th>每10份分红</th><th>分红发放日</th></tr>
              <tr><td>2023</td><td>2023-06-05</td><td>2023-06-06</td><td>1.20</td><td>2023-06-09</td></tr>
              <tr><td>2022</td><td>2022-06-05</td><td>2022-06-06</td><td>1.10</td><td>2022-06-09</td></tr>
            </table>
        """.trimIndent()

        val parsed = service.parseDividendHtmlDetailed(html, "110011")
        assertEquals("多张表必须全部读取，不能读到第一张就停", 3, parsed.records.size)
        // 分母 = 所有产出记录的表的行数之和（1 + 2），不是「第一张表 1 行」
        assertEquals(3, parsed.expectedRowCount)
        assertEquals(
            FundDividendPageVerdict.HAS_RECORDS,
            classifyFundDividendPage(html, parsed.records.size, parsed.expectedRowCount)
        )
    }

    @Test
    fun `可疑解析文案_同时给出实际条数与预期条数_不再笼统写0条`() {
        val message = fundDividendSuspiciousMessage(
            "110011",
            actualRecordCount = 2,
            expectedRowCount = 10
        )
        assertTrue("文案必须写明实际解析条数: $message", message.contains("实际解析 2 条"))
        assertTrue("文案必须写明预期条数: $message", message.contains("预期 10 条"))
        assertFalse("残缺场景不能笼统写成「解析到 0 条」: $message", message.contains("解析到 0 条"))
    }

    @After
    fun resetBackoff() {
        // 防止退避窗口污染相邻用例
        FundDividendApiService.rateLimitedUntil = 0L
        FundDividendApiService.hostUnreachableUntil = 0L
        FundDividendApiService.backoffStore = null
        FundDividendApiService.fhspResetForTesting()
        // 匀速闸门（OTC_POLITE_INTERVAL_MS = 1s）也是进程级静态：不在这里复位，
        // 上一条用例留下的「刚刚请求过」会让下一条用例的首发白等 1 秒，
        // 并发用例更会把它算进 30s 护栏预算（KDoc 里「用例前后都复位」指的正是这里）。
        FundDividendApiService.resetPoliteGateForTesting()
        // HTML 兜底端口是逐实例注入的：用例改过就必须还原，避免后面的用例意外走假件
        service.htmlFetcher = JsoupHtmlFetcher
        // 同理复原 OkHttp 客户端（各用例都自己注入 client，漏还原会让下一条用例用错假件）
        service.client = defaultClient
    }

    // ---------- HTML 兜底端口（P2：Jsoup 不可注入、零覆盖） ----------

    /**
     * 记录型假 HTML 端口：按脚本应答并留下被请求的 URL。
     *
     * 它是「不联网」的证据：生产代码若绕过这个端口直接调 Jsoup，`urls` 就会是空的，
     * 下列断言立刻红（真实网络是否可达都不影响该判定）。
     */
    private class FakeHtmlFetcher(
        private val answer: (String) -> Document?
    ) : HtmlFetcher {
        val urls = CopyOnWriteArrayList<String>()

        override suspend fun fetch(url: String): Document? {
            urls.add(url)
            return answer(url)
        }
    }

    /** OkHttp 路径必失败的客户端：保证走到 HTML 兜底那一支。 */
    private fun failingClient(): OkHttpClient {
        val client = mockk<OkHttpClient>(relaxed = true)
        every { client.newCall(any()) } throws IOException("okhttp boom")
        return client
    }

    @Test
    fun `HTML兜底5xx_走注入端口不联网_按通用失败累计整源熔断`() = runBlocking {
        FundDividendApiService.fhspResetForTesting()
        val fetcher = FakeHtmlFetcher { url ->
            throw HttpStatusException("Service Unavailable", 503, url)
        }
        service.client = failingClient()
        service.htmlFetcher = fetcher

        val result = service.getFundDividendHistory("110011")

        assertTrue("5xx 是通用失败：保留旧分红记录", result.isFailure)
        assertEquals("必须由注入端口承接降级，证明没走真实 Jsoup", 1, fetcher.urls.size)
        assertTrue(
            "降级抓的是同一只基金的分红页: ${fetcher.urls}",
            fetcher.urls.single().contains("fhsp_110011.html")
        )
        assertEquals(
            "通用失败（非 514/429、非 DNS）累计整源熔断计数",
            1,
            FundDividendApiService.fhspConsecutiveForTesting()
        )
        assertEquals("5xx 不是限流，不能设限流退避", 0L, FundDividendApiService.rateLimitedUntil)
    }

    @Test
    fun `HTML兜底拿到空页_按解析可疑处理而不是当成无分红`() = runBlocking {
        FundDividendApiService.fhspResetForTesting()
        val fetcher = FakeHtmlFetcher { Jsoup.parse("<html><body>反爬验证页面</body></html>") }
        service.client = failingClient()
        service.htmlFetcher = fetcher

        val result = service.getFundDividendHistoryOutcome("110011")

        assertTrue("反爬页/空页不是「确认无分红」", result.isFailure)
        assertEquals(1, fetcher.urls.size)
        assertTrue(
            "空页必须归解析可疑（保留旧记录），不能固化成空列表",
            result.exceptionOrNull()?.message?.contains("无法获取") == true ||
                result.exceptionOrNull()?.message?.contains("可疑") == true
        )
    }

    @Test
    fun `HTML兜底返回null_按页面不存在处理_不清空旧分红`() = runBlocking {
        FundDividendApiService.fhspResetForTesting()
        val fetcher = FakeHtmlFetcher { null }
        service.client = failingClient()
        service.htmlFetcher = fetcher

        val result = service.getFundDividendHistoryOutcome("110011")

        assertTrue("404 等同「页面不存在」，是确定性无数据", result.isSuccess)
        val outcome = result.getOrThrow()
        assertTrue("确实没有分红记录", outcome.records.isEmpty())
        assertFalse(
            "身份无法确认（没有页面）不能当作可信空结论去清空旧记录",
            outcome.isTrustworthyEmpty
        )
        assertEquals(1, fetcher.urls.size)
    }

    /**
     * 持久化退避窗口生效：模拟「进程重启后从 SP 读回的未来退避时间戳」——
     * 内存 [FundDividendApiService.rateLimitedUntil] 为 0，但注入的 store 返回未来值，
     * [getFundDividendHistory] 仍应在顶部短路、绝不发起网络。这钉死方案 B 的「合并内存与
     * 持久化、取更晚者」逻辑，确保冷启动后仍能记得上一轮撞过的限流退避。
     */
    @Test
    fun `getFundDividendHistory 持久化退避窗口生效_顶部短路不发起网络请求`() = runBlocking {
        val store = object : com.example.stockdiary.network.OtcBackoffStore {
            override fun get(key: String): Long = System.currentTimeMillis() + 60_000L
            override fun set(key: String, value: Long) = Unit
        }
        FundDividendApiService.backoffStore = store
        try {
            val explodingClient = mockk<OkHttpClient>(relaxed = true)
            every { explodingClient.newCall(any()) } throws AssertionError("持久化退避期间不应发起网络请求")
            service.client = explodingClient

            val result = service.getFundDividendHistory("110011")

            assertTrue("持久化退避窗口应直接失败", result.isFailure)
        } finally {
            FundDividendApiService.backoffStore = null
        }
    }
}
