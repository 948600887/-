package com.example.stockdiary.network

import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「解析失败被跳过的行数」必须从网络层一路透到提示文案。
 *
 * 本轮修的是一个**误导性提示**：币安账户返回了内容、但每一行都解析不出来时，
 * 从前只拿到一个空列表，ViewModel 只能说「账户里没有可导入的持仓」——用户会去币安
 * 账户里找钱，而真因在解析。要区分它们，网络层就必须把跳过的行数带出来
 * （[BalancesPage.skippedRows]），这条链路不能被静默吞掉。
 *
 * 沿用 [BinanceAccountAPIGateTest] 的手法：假 [Interceptor] 返回固定响应体，
 * 真跑一遍 `getAccountDetailed`（签名、解析都是真实代码），请求不出网。
 */
class BinanceAccountAPIBalancesPageTest {

    private val key = "testKey"
    private val secret = "testSecret"

    private class FixedBodyInterceptor(private val body: String) : Interceptor {
        override fun intercept(chain: Interceptor.Chain): Response = Response.Builder()
            .request(chain.request())
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .body(body.toResponseBody("application/json".toMediaType()))
            .build()
    }

    private fun client(body: String): OkHttpClient =
        OkHttpClient.Builder().addInterceptor(FixedBodyInterceptor(body)).build()

    /** 三行里两行坏：第二行 free 是空串、第三行 locked 是 "abc" */
    private val mixedBody = """
        {"balances":[
          {"asset":"BTC","free":"0.50000000","locked":"0.10000000"},
          {"asset":"ETH","free":"","locked":"1.0"},
          {"asset":"BNB","free":"2.0","locked":"abc"},
          {"asset":"USDT","free":"1000.00000000","locked":"0.00000000"}
        ]}
    """.trimIndent()

    /** 有响应但**每一行**都解析失败 —— 就是「解析失败」与「账户为空」必须分开的那种情况 */
    private val allBadBody = """
        {"balances":[
          {"asset":"BTC","free":"-","locked":"0.1"},
          {"asset":"ETH","free":"1.0","locked":"-"}
        ]}
    """.trimIndent()

    @Test
    fun `getAccountDetailed 把解析失败的行数如实带出来`() = runBlocking {
        val page = BinanceAccountAPI.getAccountDetailed(key, secret, client(mixedBody)).getOrThrow()

        // 解析成功的两行照旧返回（顺序不变）
        assertEquals(listOf("BTC", "USDT"), page.items.map { it.asset })
        assertEquals(0.5, page.items[0].free, 0.0)
        assertEquals(1000.0, page.items[1].free, 0.0)
        // 坏的两行被跳过并计数 —— 这是调用方区分「账户空」与「解析失败」的唯一依据
        assertEquals(2, page.skippedRows)
    }

    @Test
    fun `getAccountDetailed 全行解析失败时 items 为空但 skippedRows 不为0`() = runBlocking {
        val page = BinanceAccountAPI.getAccountDetailed(key, secret, client(allBadBody)).getOrThrow()

        // 空列表 + skippedRows=2 = 「有响应但一行都没解析出来」，绝不能当成「账户为空」
        assertTrue(page.items.isEmpty())
        assertEquals(2, page.skippedRows)
    }

    @Test
    fun `getAccountDetailed 账户真的为空时 skippedRows 是 0`() = runBlocking {
        val page = BinanceAccountAPI.getAccountDetailed(key, secret, client("""{"balances":[]}"""))
            .getOrThrow()

        assertTrue(page.items.isEmpty())
        // 0 才是「账户里确实没有持仓」；与上一条的 2 形成对照，这正是提示文案的分叉点
        assertEquals(0, page.skippedRows)
    }

    @Test
    fun `getAccount 既有签名保持不变_仍返回纯列表`() = runBlocking {
        // 旧签名 Result<List<BinanceBalance>> 是既有调用方 / 既有单测的契约，
        // 本笔只是新增 getAccountDetailed，不能动它（否则一堆调用点要跟着改）。
        val result = BinanceAccountAPI.getAccount(key, secret, client(mixedBody))

        assertTrue(result.isSuccess)
        assertEquals(listOf("BTC", "USDT"), result.getOrThrow().map { it.asset })
    }

    @Test
    fun `getAccountDetailed 解析失败的原始响应仍返回失败结果而不是空列表`() = runBlocking {
        // 非 JSON 是「请求层失败」，与「解析不出行」不是一回事：必须是 Result.failure，
        // 由调用方走「拉取失败」分支，绝不能变成 skippedRows 计数
        val result = BinanceAccountAPI.getAccountDetailed(key, secret, client("这不是JSON"))

        assertTrue("非 JSON 必须是 failure，不能是空 page", result.isFailure)
    }
}
