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
 * `GET /account` 余额解析的回归：**解析不出来就整行跳过，绝不落 0**。
 *
 * ## 为什么这组必须有
 *
 * `free` / `locked` 在币安响应里是字符串（"0.50000000"）。原实现是
 * `optString("free").toDoubleOrNull() ?: 0.0` —— 字段缺失或非数字时静默变 0，
 * 与「这个币真的一枚都没有」**完全同形**：该币按 0 计市值、界面显示「导入成功」，
 * 用户只是觉得总资产少了。对照同文件 `parsePrices` 对价格做的 `price > 0` 拦截，
 * 这里是同一口径（解析不出来 = 没有可用数据，不是 0）。
 *
 * 另一条同样重要：**只拦「解析不出来」，不拦「解析出来是 0」**。
 * 币全在现货账户时 `locked` 本来就是 "0.00000000"，把 0 当异常会把正常持仓整行丢掉。
 *
 * 走 [BinanceAccountAPI.getAccount] 的 internal 重载 + 假 Interceptor，不连网
 * （与 `BinanceAccountAPIGateTest` 同惯例）。
 */
class BinanceBalanceParseTest {

    /** 演示密钥，非真实机密：请求不出网，签名只是本地算一遍 */
    private val key = "testKey"
    private val secret = "testSecret"

    private fun clientReturning(body: String): OkHttpClient =
        OkHttpClient.Builder()
            .addInterceptor(
                Interceptor { chain ->
                    Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(body.toResponseBody("application/json".toMediaType()))
                        .build()
                }
            )
            .build()

    private fun balancesOf(body: String): List<BinanceBalance> = runBlocking {
        val result = BinanceAccountAPI.getAccount(key, secret, clientReturning(body))
        assertTrue("解析余额不应整体失败：${result.exceptionOrNull()?.message}", result.isSuccess)
        result.getOrThrow()
    }

    @Test
    fun `free或locked解析不出来_整行跳过而不是落0`() {
        // 第 1 行正常；第 2 行 locked 非数字；第 3 行 free 缺失；第 4 行 free 是 Infinity。
        // 三行都必须整行消失 —— 落 0 会让它们变成「有该币但市值 0」的静默错数。
        val body = """
            {"balances":[
              {"asset":"BTC","free":"0.5","locked":"0.1"},
              {"asset":"ETH","free":"2.0","locked":"不是数字"},
              {"asset":"DOGE","locked":"10.0"},
              {"asset":"XRP","free":"Infinity","locked":"0"}
            ]}
        """.trimIndent()
        val balances = balancesOf(body)
        assertEquals("只有 BTC 一行能解析，其余三行必须整行跳过", 1, balances.size)
        val btc = balances.single()
        assertEquals("BTC", btc.asset)
        assertEquals(0.5, btc.free, 0.0)
        assertEquals(0.1, btc.locked, 0.0)
    }

    @Test
    fun `解析出来是0的行必须保留_那是真的没有锁仓`() {
        // locked=0（全部在现货账户）是**正常**的：不能因为值是 0 就把整行丢掉，
        // 那会让这只币的持仓凭空消失（另一个方向的错数）。
        val body = """{"balances":[{"asset":"USDT","free":"1000.00000000","locked":"0.00000000"}]}"""
        val balances = balancesOf(body)
        assertEquals(1, balances.size)
        assertEquals("USDT", balances.single().asset)
        assertEquals(1000.0, balances.single().free, 0.0)
        assertEquals(0.0, balances.single().locked, 0.0)
    }

    @Test
    fun `asset缺失的行跳过_不记成空资产`() {
        val body = """{"balances":[{"free":"1","locked":"0"},{"asset":"BTC","free":"1","locked":"0"}]}"""
        val balances = balancesOf(body)
        assertEquals(1, balances.size)
        assertEquals("BTC", balances.single().asset)
    }

    @Test
    fun `全部行都解析失败_返回空列表而不是抛异常`() {
        // 全部跳过时返回空列表：导入侧本来就会提示「没有可导入的余额」，
        // 不能在这里抛异常把整次导入变成「网络失败」。
        val body = """{"balances":[{"asset":"BTC","free":"x","locked":"0"},{"asset":"ETH","free":"1","locked":"y"}]}"""
        val balances = balancesOf(body)
        assertTrue(balances.isEmpty())
    }
}
