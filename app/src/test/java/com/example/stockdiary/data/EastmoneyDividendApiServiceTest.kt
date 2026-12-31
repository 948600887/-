package com.example.stockdiary.data

import android.content.Context
import com.example.stockdiary.network.EastmoneyDividendApiService
import com.example.stockdiary.network.ResponseBodyLimits
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import java.io.IOException
import kotlinx.coroutines.runBlocking
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.Source
import okio.Timeout
import okio.buffer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 东方财富股票分红 API 服务 [EastmoneyDividendApiService] 的回归（分页组装 + 单条映射 + 网络层降级）。
 *
 * `client` 提为 `internal var` 注入 MockK 客户端；[EastmoneyDividendApiService.mapDividendItem]
 * 提为 `internal` 直接单测。依赖 testImplementation 的真 `org.json`（android.jar 的 stub
 * 会让 optString/optJSONObject 返回 null，分页恒空、映射必 NPE），否则本文件的 JSON 语义跑不起来。
 *
 * ⚠️ ticker 口径：`getDividendHistory(...)` 走 `fetchBySecurityCode(code, code)`，
 * 结果是**请求时**的代码；`getDividendHistoryBySecurityCodes(...)` 的结果 ticker 是
 * **接口返回的** SECURITY_CODE（可能带 `.SH` 之类的后缀）——两个方法不能按同一种口径断言。
 */
class EastmoneyDividendApiServiceTest {

    private val service = EastmoneyDividendApiService(mockk<Context>())

    /**
     * 体检第 9 条：主机不可达退避窗口必须在用例之间复位。
     *
     * `hostUnreachableUntil` 是实例字段，JUnit 每个用例都新建本类实例，正常情况下不会串味；
     * 但一旦以后有人把 service 提成共享单例 / `object`，缺复位就会让后续用例在窗口内
     * 静默短路。统一走生产侧钩子，别在用例里直接赋值字段。
     */
    @After
    fun resetHostBackoff() {
        service.resetForTesting()
    }

    private fun responseOf(json: String): Response =
        Response.Builder()
            .request(
                Request.Builder()
                    .url("https://datacenter-web.eastmoney.com/api/data/v1/get")
                    .build()
            )
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .body(ResponseBody.create("application/json".toMediaTypeOrNull(), json))
            .build()

    // ---------- 分页组装 ----------

    @Test
    fun `getDividendHistory 翻页合并两页数据并按日期降序`() = runBlocking {
        val page1 = responseOf(
            """
            {"code":0,"message":"ok","result":{"pages":2,"data":[
                {"SECURITY_CODE":"600519","EX_DIVIDEND_DATE":"2023-06-06 00:00:00","PLAN_NOTICE_DATE":"2023-05-20 00:00:00","ASSIGN_PROGRESS":"实施","PRETAX_BONUS_RMB":25.1},
                {"SECURITY_CODE":"600519","EX_DIVIDEND_DATE":"2022-06-07 00:00:00","PLAN_NOTICE_DATE":"2022-05-18 00:00:00","ASSIGN_PROGRESS":"实施","PRETAX_BONUS_RMB":21.7}
            ]}}
            """.trimIndent()
        )
        val page2 = responseOf(
            """
            {"code":0,"message":"ok","result":{"pages":2,"data":[
                {"SECURITY_CODE":"600519","EX_DIVIDEND_DATE":"2021-06-08 00:00:00","PLAN_NOTICE_DATE":"2021-05-21 00:00:00","ASSIGN_PROGRESS":"完毕","PRETAX_BONUS_RMB":17.0}
            ]}}
            """.trimIndent()
        )
        val call = mockk<Call>()
        every { call.execute() } returnsMany listOf(page1, page2)
        val client = mockk<OkHttpClient>(relaxed = true)
        every { client.newCall(any()) } returns call
        service.client = client

        val result = service.getDividendHistory("600519")

        assertTrue(result.isSuccess)
        val list = result.getOrNull()!!
        assertEquals(3, list.size)
        // 按 EX_DIVIDEND_DATE 降序：2023 → 2022 → 2021
        assertEquals("2023-06-06", list[0].date)
        assertEquals("2022-06-07", list[1].date)
        assertEquals("2021-06-08", list[2].date)
        // 逐条查询：ticker 是请求时的代码，不是接口返回的 SECURITY_CODE 字段
        assertTrue(list.all { it.ticker == "600519" })
        assertEquals(25.1, list[0].dividendPerShare, 1e-9)
        assertEquals(21.7, list[1].dividendPerShare, 1e-9)
        assertEquals(17.0, list[2].dividendPerShare, 1e-9)
        assertEquals("2023-05-20", list[0].reportDate)
        // pages=2 必须真的发第二次请求；returnsMany 只有两条，多翻一页 MockK 会直接抛错
        verify(exactly = 2) { client.newCall(any()) }
    }

    @Test
    fun `getDividendHistoryBySecurityCodes ticker 取接口返回的 SECURITY_CODE 而非请求代码`() = runBlocking {
        val resp = responseOf(
            """
            {"code":0,"result":{"pages":1,"data":[
                {"SECURITY_CODE":"SH.600519","EX_DIVIDEND_DATE":"2023-06-06 00:00:00","PLAN_NOTICE_DATE":"2023-05-20 00:00:00","ASSIGN_PROGRESS":"实施","PRETAX_BONUS_RMB":25.1}
            ]}}
            """.trimIndent()
        )
        val call = mockk<Call>()
        every { call.execute() } returns resp
        val client = mockk<OkHttpClient>(relaxed = true)
        every { client.newCall(any()) } returns call
        service.client = client

        val result = service.getDividendHistoryBySecurityCodes(listOf("600519"))

        assertTrue(result.isSuccess)
        val list = result.getOrNull()!!
        assertEquals(1, list.size)
        // 批量查询：ticker 是接口返回的 SECURITY_CODE（可能带市场后缀），调用方靠它把结果发回给对应标的
        assertEquals("SH.600519", list[0].ticker)
        assertEquals("2023-06-06", list[0].date)
        verify(exactly = 1) { client.newCall(any()) }
    }

    // ---------- 单条映射 ----------

    @Test
    fun `mapDividendItem 实施状态返回完整字段`() {
        val item = JSONObject(
            """{"EX_DIVIDEND_DATE":"2024-07-10 00:00:00","PLAN_NOTICE_DATE":"2024-06-01 00:00:00","ASSIGN_PROGRESS":"实施","PRETAX_BONUS_RMB":30.66}"""
        )

        val data = service.mapDividendItem(item, "600519")

        assertNotNull(data)
        assertEquals("600519", data!!.ticker)
        assertEquals("2024-07-10", data.date)
        assertEquals(0.0, data.dividend, 1e-9)
        assertEquals(30.66, data.dividendPerShare, 1e-9)
        assertEquals("2024-06-01", data.reportDate)
    }

    @Test
    fun `mapDividendItem 完毕状态也返回且公告期缺失时报告期为空串`() {
        val item = JSONObject(
            """{"EX_DIVIDEND_DATE":"2024-07-10","ASSIGN_PROGRESS":"完毕","PRETAX_BONUS_RMB":8.5}"""
        )

        val data = service.mapDividendItem(item, "600519")

        assertNotNull(data)
        assertEquals("2024-07-10", data!!.date)
        assertEquals(8.5, data.dividendPerShare, 1e-9)
        assertEquals("", data.reportDate)
    }

    @Test
    fun `mapDividendItem 预案返回 null`() {
        val item = JSONObject(
            """{"EX_DIVIDEND_DATE":"2024-07-10 00:00:00","PLAN_NOTICE_DATE":"2024-06-01 00:00:00","ASSIGN_PROGRESS":"预案","PRETAX_BONUS_RMB":30.66}"""
        )

        assertNull(service.mapDividendItem(item, "600519"))
    }

    @Test
    fun `mapDividendItem 每十股分红非正返回 null`() {
        val zero = JSONObject(
            """{"EX_DIVIDEND_DATE":"2024-07-10 00:00:00","ASSIGN_PROGRESS":"实施","PRETAX_BONUS_RMB":0}"""
        )
        val negative = JSONObject(
            """{"EX_DIVIDEND_DATE":"2024-07-10 00:00:00","ASSIGN_PROGRESS":"实施","PRETAX_BONUS_RMB":-5}"""
        )
        // 字段缺失时 optDouble 默认 -1.0，同样按非正过滤
        val missing = JSONObject(
            """{"EX_DIVIDEND_DATE":"2024-07-10 00:00:00","ASSIGN_PROGRESS":"实施"}"""
        )

        assertNull(service.mapDividendItem(zero, "600519"))
        assertNull(service.mapDividendItem(negative, "600519"))
        assertNull(service.mapDividendItem(missing, "600519"))
    }

    @Test
    fun `mapDividendItem 除权除息日为空返回 null`() {
        val empty = JSONObject(
            """{"EX_DIVIDEND_DATE":"","PLAN_NOTICE_DATE":"2024-06-01 00:00:00","ASSIGN_PROGRESS":"实施","PRETAX_BONUS_RMB":30.66}"""
        )
        val blank = JSONObject(
            """{"EX_DIVIDEND_DATE":"   ","PLAN_NOTICE_DATE":"2024-06-01 00:00:00","ASSIGN_PROGRESS":"实施","PRETAX_BONUS_RMB":30.66}"""
        )

        assertNull(service.mapDividendItem(empty, "600519"))
        assertNull(service.mapDividendItem(blank, "600519"))
    }

    @Test
    fun `mapDividendItem 除权除息日形态合法但日历不存在_判脏丢弃`() {
        // 2026-13-01 / 2026-00-10 月越界，2026-02-30 / 2023-02-29 日历不存在，
        // 2026-1-5 非补零——曾让消费端 month=13 炸 IndexOutOfBounds，必须在入口拦掉
        val month13 = JSONObject(
            """{"EX_DIVIDEND_DATE":"2026-13-01 00:00:00","ASSIGN_PROGRESS":"实施","PRETAX_BONUS_RMB":30.66}"""
        )
        val month00 = JSONObject(
            """{"EX_DIVIDEND_DATE":"2026-00-10","ASSIGN_PROGRESS":"实施","PRETAX_BONUS_RMB":30.66}"""
        )
        val feb30 = JSONObject(
            """{"EX_DIVIDEND_DATE":"2026-02-30","ASSIGN_PROGRESS":"实施","PRETAX_BONUS_RMB":30.66}"""
        )
        val feb29NonLeap = JSONObject(
            """{"EX_DIVIDEND_DATE":"2023-02-29","ASSIGN_PROGRESS":"实施","PRETAX_BONUS_RMB":30.66}"""
        )
        val notPadded = JSONObject(
            """{"EX_DIVIDEND_DATE":"2026-1-5","ASSIGN_PROGRESS":"实施","PRETAX_BONUS_RMB":30.66}"""
        )

        assertNull(service.mapDividendItem(month13, "600519"))
        assertNull(service.mapDividendItem(month00, "600519"))
        assertNull(service.mapDividendItem(feb30, "600519"))
        assertNull(service.mapDividendItem(feb29NonLeap, "600519"))
        assertNull(service.mapDividendItem(notPadded, "600519"))
    }

    // ---------- 降级 ----------

    @Test
    fun `getDividendHistory 接口错误码必须报失败而不是空列表`() = runBlocking {
        val resp = responseOf("""{"code":1,"message":"param error"}""")
        val call = mockk<Call>()
        every { call.execute() } returns resp
        val client = mockk<OkHttpClient>(relaxed = true)
        every { client.newCall(any()) } returns call
        service.client = client

        val result = service.getDividendHistory("600519")

        // 错误码 ≠「确实没有分红」。从前这里降级成 success(空列表)，上层据此写
        // markFetched + 7 天负缓存 —— 一次接口抽风就让这只票的分红停更一周。
        assertTrue("接口错误码必须报失败，不能被当成「没有分红」", result.isFailure)
        verify(exactly = 1) { client.newCall(any()) }
    }

    @Test
    fun `getDividendHistory data 为空降级为空列表`() = runBlocking {
        val resp = responseOf("""{"code":0,"result":{"pages":1,"data":[]}}""")
        val call = mockk<Call>()
        every { call.execute() } returns resp
        val client = mockk<OkHttpClient>(relaxed = true)
        every { client.newCall(any()) } returns call
        service.client = client

        val result = service.getDividendHistory("600519")

        assertTrue(result.isSuccess)
        assertTrue(result.getOrNull()!!.isEmpty())
    }

    @Test
    fun `getDividendHistory 网络异常降级为 Result failure`() = runBlocking {
        val call = mockk<Call>()
        every { call.execute() } throws IOException("network down")
        val client = mockk<OkHttpClient>(relaxed = true)
        every { client.newCall(any()) } returns call
        service.client = client

        val result = service.getDividendHistory("600519")

        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull() is IOException)
        assertEquals("network down", result.exceptionOrNull()!!.message)
    }

    // ---------- 主机不可达退避：置位短路 + 复位钩子（体检第 9 条） ----------

    @Test
    fun `主机不可达退避窗口内短路_复位后请求重新发出`() = runBlocking {
        // 1) 置位：窗口推到未来，注入「一旦被调用就抛错」的客户端
        service.hostUnreachableUntil = System.currentTimeMillis() + 60_000L
        val exploding = mockk<OkHttpClient>(relaxed = true)
        every { exploding.newCall(any()) } throws AssertionError("退避期间不应发起网络请求")
        service.client = exploding

        val blocked = service.getDividendHistory("600519")
        assertTrue("退避窗口内应短路失败", blocked.isFailure)
        assertTrue(
            "短路文案应说明是主机不可达退避",
            blocked.exceptionOrNull()?.message?.contains("退避中") == true
        )

        // 2) 复位：窗口归零
        service.resetForTesting()
        assertEquals("复位必须把窗口时间戳归零", 0L, service.hostUnreachableUntil)

        // 3) 复位后：换成正常假客户端，请求必须真的发出去（计数证明不是短路）
        var networkCalls = 0
        val resp = responseOf("""{"code":0,"result":{"pages":1,"data":[]}}""")
        val call = mockk<Call>()
        every { call.execute() } answers {
            networkCalls += 1
            resp
        }
        val client = mockk<OkHttpClient>(relaxed = true)
        every { client.newCall(any()) } returns call
        service.client = client

        val recovered = service.getDividendHistory("600519")
        assertTrue("复位后应恢复成功", recovered.isSuccess)
        assertEquals("复位后请求必须重新发出，否则复位是空实现", 1, networkCalls)
    }

    // ---------- 响应体读取：异常也必须关连接、读取必须有上限 ----------

    /** 读取即抛错、可观测是否被 close 的响应体（模拟连接中断 / 解压失败） */
    private class ThrowingBody : ResponseBody() {
        var closed = false

        override fun contentType() = "application/json".toMediaTypeOrNull()

        override fun contentLength(): Long = 128L

        override fun source(): BufferedSource = object : Source {
            override fun read(sink: Buffer, byteCount: Long): Long = throw IOException("read boom")
            override fun timeout(): Timeout = Timeout.NONE
            override fun close() {}
        }.buffer()

        override fun close() {
            closed = true
        }
    }

    @Test
    fun `getDividendHistory body 读取抛异常时仍关闭响应`() = runBlocking {
        val body = ThrowingBody()
        val resp = Response.Builder()
            .request(Request.Builder().url("https://datacenter-web.eastmoney.com/api/data/v1/get").build())
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .body(body)
            .build()
        val call = mockk<Call>()
        every { call.execute() } returns resp
        val client = mockk<OkHttpClient>(relaxed = true)
        every { client.newCall(any()) } returns call
        service.client = client

        val result = service.getDividendHistory("600519")

        assertTrue("读取异常应按失败处理", result.isFailure)
        // 原实现是 string() 之后再 close()：读取抛异常时 close 被跳过、连接泄漏
        assertTrue("读取抛异常时也必须关闭响应体", body.closed)
    }

    /**
     * 声明长度超上限的响应体。`source()` 抛错是哨兵：上限判定必须在**读之前**完成，
     * 真去读就说明限流被绕过了。`close()` 必须显式空实现——`ResponseBody` 默认 close
     * 会去取 `source()`，否则收尾时也会撞到哨兵。
     */
    private class OversizedBody : ResponseBody() {
        override fun contentType() = "application/json".toMediaTypeOrNull()

        override fun contentLength(): Long = ResponseBodyLimits.MAX_BYTES + 1

        override fun source(): BufferedSource = throw AssertionError("超限应在读之前快拒")

        override fun close() {}
    }

    @Test
    fun `getDividendHistory 响应体超过读取上限按源未应答处理`() = runBlocking {
        val resp = Response.Builder()
            .request(Request.Builder().url("https://datacenter-web.eastmoney.com/api/data/v1/get").build())
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .body(OversizedBody())
            .build()
        val call = mockk<Call>()
        every { call.execute() } returns resp
        val client = mockk<OkHttpClient>(relaxed = true)
        every { client.newCall(any()) } returns call
        service.client = client

        val result = service.getDividendHistory("600519")

        // 超限不能落成「成功且无分红」：上层会写 markFetched + 7 天负缓存
        assertTrue("响应体超限必须报失败", result.isFailure)
    }

    @Test
    fun `批量 响应体超过读取上限按源未应答处理`() = runBlocking {
        val resp = Response.Builder()
            .request(Request.Builder().url("https://datacenter-web.eastmoney.com/api/data/v1/get").build())
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .body(OversizedBody())
            .build()
        val call = mockk<Call>()
        every { call.execute() } returns resp
        val client = mockk<OkHttpClient>(relaxed = true)
        every { client.newCall(any()) } returns call
        service.client = client

        val result = service.getDividendHistoryBySecurityCodes(listOf("600519"))

        // 异常响应不能落成「成功且无分红」：上层会跳过逐条回落并可能写 7 天负缓存
        assertTrue("批量响应体超限必须报失败；实际=$result", result.isFailure)
    }

    @Test
    fun `批量业务错误码或缺少result返回失败而不是空列表`() = runBlocking {
        for (body in listOf(
            """{"code":500,"message":"busy"}""",
            """{"code":0,"message":"ok"}"""
        )) {
            service.resetForTesting()
            val call = mockk<Call>()
            every { call.execute() } returns responseOf(body)
            val client = mockk<OkHttpClient>(relaxed = true)
            every { client.newCall(any()) } returns call
            service.client = client

            val result = service.getDividendHistoryBySecurityCodes(listOf("600519"))
            assertTrue("异常报文必须报失败: $body 实际=$result", result.isFailure)
        }
    }

    @Test
    fun `批量翻页中途异常整体返回失败不返回残缺历史`() = runBlocking {
        val page1 = responseOf(
            """
            {"code":0,"result":{"pages":2,"data":[
                {"SECURITY_CODE":"600519","EX_DIVIDEND_DATE":"2023-06-06 00:00:00","PLAN_NOTICE_DATE":"2023-05-20 00:00:00","ASSIGN_PROGRESS":"实施","PRETAX_BONUS_RMB":25.1}
            ]}}
            """.trimIndent()
        )
        val page2Bad = responseOf("""{"code":500,"message":"busy"}""")
        val call = mockk<Call>()
        every { call.execute() } returnsMany listOf(page1, page2Bad)
        val client = mockk<OkHttpClient>(relaxed = true)
        every { client.newCall(any()) } returns call
        service.client = client

        val result = service.getDividendHistoryBySecurityCodes(listOf("600519"))

        assertTrue("第二页异常不能把第一页当完整历史返回；实际=$result", result.isFailure)
        assertFalse(result.isSuccess)
    }
}
