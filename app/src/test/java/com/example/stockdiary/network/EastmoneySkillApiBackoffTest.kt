package com.example.stockdiary.network

import com.example.stockdiary.common.Result
import com.example.stockdiary.data.price.SkillDataSource
import io.mockk.every
import io.mockk.mockk
import java.io.IOException
import kotlinx.coroutines.runBlocking
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 妙想Skill数据源进程级退避（P7）的回归测试。
 *
 * 背景：弱网/限流时每只股票各自走 StockDataManager → NetworkRetryHelper 的 3 次重试，
 * 请求短时间堆叠成雪崩；连续 3 次失败后整源还被禁用 30 分钟、把流量甩给 Sina/Tencent
 * 放大另一源。EastmoneySkillApi 因此增加进程级 60s 退避（skillHostBlockedUntil，
 * 与 FundDividendApiService.rateLimitedUntil 同思路），SkillDataSource 在退避窗口内
 * 顶部短路、零网络请求。
 *
 * 测试手法沿用 FundDividendApiServiceTest：把 client 换成 MockK 假客户端；
 * 「爆炸客户端」一旦被调用就抛 AssertionError，用来证明短路确实拦在请求之前。
 */
class EastmoneySkillApiBackoffTest {

    private val dataSource = SkillDataSource()
    private val originalClient = EastmoneySkillApi.client
    private val originalApiKey = EastmoneySkillApi.apiKey

    @After
    fun resetBackoff() {
        // 防止退避窗口与注入的 client/apiKey 污染相邻用例。
        // 退避窗口走生产侧统一钩子（体检第 9 条），不再在用例里直接赋值字段：
        // EastmoneySkillApi 是 object，skillHostBlockedUntil 是**进程级**状态，
        // 漏复位会让后续所有用例在窗口内静默短路，只能靠进程重启恢复。
        EastmoneySkillApi.resetForTesting()
        EastmoneySkillApi.client = originalClient
        EastmoneySkillApi.apiKey = originalApiKey
    }

    /**
     * 退避期间顶部短路：把退避窗口设为未来时间，注入「一旦被调用就抛错」的客户端，
     * 调用必须直接失败，**且绝不发起任何网络请求**（否则 AssertionError 使测试失败）。
     */
    @Test
    fun `getStockData 退避期间短路不发起网络请求`() = runBlocking {
        EastmoneySkillApi.apiKey = "test-key"
        EastmoneySkillApi.skillHostBlockedUntil = System.currentTimeMillis() + 60_000L

        val explodingClient = mockk<OkHttpClient>(relaxed = true)
        every { explodingClient.newCall(any()) } throws AssertionError("退避期间不应发起网络请求")
        EastmoneySkillApi.client = explodingClient

        val result = dataSource.getStockData("sh600519")

        assertTrue("退避期间应直接失败", result is Result.Error)
    }

    /**
     * 命中 403 触发退避，随后调用被短路：
     * 1) 注入返回 403 的假客户端，调用一次 → 断言失败（并设下退避窗口）；
     * 2) 换上「一旦被调用就抛错」的客户端再次调用 → 必须被顶部短路，否则抛 AssertionError。
     */
    @Test
    fun `getStockData 命中403触发退避后后续调用被短路`() = runBlocking {
        EastmoneySkillApi.apiKey = "test-key"
        EastmoneySkillApi.skillHostBlockedUntil = 0L

        val rateLimitResp = Response.Builder()
            .request(Request.Builder().url("https://mkapi2.dgcfs.com/finskillshub/api/claw/query").build())
            .protocol(Protocol.HTTP_1_1)
            .code(403)
            .message("Forbidden")
            .body(ResponseBody.create("application/json".toMediaTypeOrNull(), ""))
            .build()
        val call = mockk<Call>()
        every { call.execute() } returns rateLimitResp
        val client = mockk<OkHttpClient>(relaxed = true)
        every { client.newCall(any()) } returns call
        EastmoneySkillApi.client = client

        // 第一次：真实命中 403
        val first = dataSource.getStockData("sh600519")
        assertTrue("命中 403 应失败", first is Result.Error)
        assertTrue(
            "命中 403 应进入退避窗口",
            EastmoneySkillApi.skillHostBlockedUntil > System.currentTimeMillis()
        )

        // 第二次：换上爆炸客户端，必须被短路（若触达网络则抛 AssertionError 使测试失败）
        val explodingClient = mockk<OkHttpClient>(relaxed = true)
        every { explodingClient.newCall(any()) } throws AssertionError("退避期间不应再次发起网络请求")
        EastmoneySkillApi.client = explodingClient

        val second = dataSource.getStockData("sh600519")
        assertTrue("退避期间应被短路直接失败", second is Result.Error)
    }

    /** 批量路径同样在退避窗口内短路、零网络 */
    @Test
    fun `getStockDataBatch 退避期间短路不发起网络请求`() = runBlocking {
        EastmoneySkillApi.apiKey = "test-key"
        EastmoneySkillApi.skillHostBlockedUntil = System.currentTimeMillis() + 60_000L

        val explodingClient = mockk<OkHttpClient>(relaxed = true)
        every { explodingClient.newCall(any()) } throws AssertionError("退避期间不应发起网络请求")
        EastmoneySkillApi.client = explodingClient

        val result = dataSource.getStockDataBatch(listOf("sh600519", "sz000001"))

        assertTrue("退避期间应直接失败", result is Result.Error)
    }

    // ------------------------------------------------------------------
    // 体检第 9 条：复位钩子本身必须真的生效
    // ------------------------------------------------------------------
    //
    // 只有「@After 调了 resetForTesting」是不够的——那个函数体写成空实现也能全绿。
    // 下面用**计数客户端**证明：置位期间零请求、复位后请求重新发出。

    @Test
    fun `复位后解除退避_请求重新发出`() = runBlocking {
        EastmoneySkillApi.apiKey = "test-key"
        EastmoneySkillApi.skillHostBlockedUntil = System.currentTimeMillis() + 60_000L
        assertTrue("置位后应处于退避窗口", EastmoneySkillApi.isSkillHostBlocked())

        // 计数客户端：被真正调用就 +1，再抛 IOException 让上层安全降级成 Result.Error
        var networkCalls = 0
        val countingClient = mockk<OkHttpClient>(relaxed = true)
        every { countingClient.newCall(any()) } answers {
            networkCalls += 1
            throw IOException("计数客户端：请求确实发出去了")
        }
        EastmoneySkillApi.client = countingClient

        // 置位期间：顶部短路，零网络
        val blocked = dataSource.getStockData("sh600519")
        assertTrue("退避期间应直接失败", blocked is Result.Error)
        assertEquals("退避期间必须零网络请求", 0, networkCalls)

        // 复位：窗口清掉，判定翻转
        EastmoneySkillApi.resetForTesting()
        assertEquals("复位必须把窗口时间戳归零", 0L, EastmoneySkillApi.skillHostBlockedUntil)
        assertFalse("复位后不该再处于退避窗口", EastmoneySkillApi.isSkillHostBlocked())

        // 复位后：同一个客户端这次会被真的调用
        val afterReset = dataSource.getStockData("sh600519")
        assertTrue("复位后仍应失败（客户端抛 IOException）", afterReset is Result.Error)
        assertEquals("复位后请求必须重新发出，否则复位是空实现", 1, networkCalls)
    }
}
