package com.example.stockdiary.network

import java.net.URLDecoder
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * 币安批量行情「先剔除无效交易对再批量」回归。
 *
 * - 确认过的无效交易对（持久化跨进程保留）在批量前按交易对剔除，同底层不同 code 也能拦住；
 * - 单只取价命中无效交易对黑名单时不再发网络请求；
 * - 小片（≤10）整片 400 不再原样重发一次同样的请求；
 * - 持久化 JSON 解析按 7 天 TTL 过滤、编码可回读。
 */
class UnifiedPriceServiceInvalidPairTest {

    private val requestCount = AtomicInteger(0)
    private val requestedUrls = mutableListOf<String>()

    @Before
    fun setUp() {
        BinanceHostGate.resetForTesting()
        UnifiedPriceService.clearPriceCacheForTesting()
        UnifiedPriceService.clearNonTradableForTesting()
        UnifiedPriceService.resetSourceStats()
        requestCount.set(0)
        requestedUrls.clear()
    }

    @After
    fun tearDown() {
        BinanceHostGate.resetForTesting()
        UnifiedPriceService.clearPriceCacheForTesting()
        UnifiedPriceService.clearNonTradableForTesting()
        UnifiedPriceService.resetSourceStats()
    }

    private fun recordingClient(handler: (okhttp3.Request) -> Response): OkHttpClient =
        OkHttpClient.Builder().addInterceptor { chain ->
            requestCount.incrementAndGet()
            val req = chain.request()
            requestedUrls.add(req.url.toString())
            handler(req)
        }.build()

    private fun respond(code: Int, body: String, req: okhttp3.Request): Response = Response.Builder()
        .request(req)
        .protocol(Protocol.HTTP_1_1)
        .code(code)
        .message("msg")
        .body(body.toResponseBody("application/json".toMediaType()))
        .build()

    private fun symbolsOf(url: String): List<String> {
        val decoded = URLDecoder.decode(url, "UTF-8")
        val array = decoded.substringAfter("symbols=", "").substringBefore("&")
        return Regex("\"([^\"]+)\"").findAll(array).map { it.groupValues[1] }.toList()
    }

    @Test
    fun `确认无效交易对后同底层不同code也先被剔除_不再进批量也不再发单只请求`() = runBlocking {
        // 先通过 LDSHIB2 确认底层 SHIB2USDT 无效（400 -1121）
        val confirmClient = recordingClient { req ->
            val url = req.url.toString()
            if (url.contains("symbols=")) {
                respond(400, """{"code":-1121,"msg":"Invalid symbol."}""", req)
            } else {
                respond(400, """{"code":-1121,"msg":"Invalid symbol."}""", req)
            }
        }
        val confirm = UnifiedPriceService.getCryptoPrice("LDSHIB2", client = confirmClient)
        assertTrue("LDSHIB2 应判不可交易", confirm.isFailure)

        // 换一个 code（SHIB2，不同 code 同交易对 SHIB2USDT）走批量：应被交易对黑名单剔除
        requestCount.set(0)
        requestedUrls.clear()
        val batchClient = recordingClient { req ->
            val asked = symbolsOf(req.url.toString())
            assertFalse("批量请求绝不能包含已知无效交易对 SHIB2USDT: $asked", "SHIB2USDT" in asked)
            respond(200, """[{"symbol":"BTCUSDT","lastPrice":"67000"}]""", req)
        }
        val map = UnifiedPriceService.prewarmCryptoPrices(
            listOf("SHIB2", "BTC"),
            forceRefresh = true,
            client = batchClient
        ).getOrThrow()
        assertTrue("SHIB2 不应进批量结果", "SHIB2" !in map)
        assertTrue("BTC 仍应正常取到价", "BTC" in map)
        val asked = symbolsOf(requestedUrls.firstOrNull().orEmpty())
        assertEquals("批量请求只应保留 BTCUSDT", listOf("BTCUSDT"), asked)

        // 单只取价命中「候选交易对均已知无效」：直接短路，零网络请求
        requestCount.set(0)
        val single = UnifiedPriceService.getCryptoPrice("SHIB2", client = batchClient)
        assertTrue(single.isFailure)
        assertEquals("已知无效交易对不能再发单只请求", 0, requestCount.get())
    }

    @Test
    fun `小片400不再原样重发一次相同请求`() = runBlocking {
        val codes = listOf("BAD1", "BAD2", "BAD3")
        val client = recordingClient { req ->
            respond(400, """{"code":-1121,"msg":"Invalid symbol."}""", req)
        }

        val map = UnifiedPriceService.prewarmCryptoPrices(codes, forceRefresh = true, client = client)
            .getOrThrow()

        assertTrue("全部无效时不应有任何标的进 map", map.isEmpty())
        assertEquals("3 个交易对的小片 400 只应发 1 次，不再原样重发子片", 1, requestCount.get())
        val stat = UnifiedPriceService.cryptoSourceStatsSnapshot().single()
        assertEquals("小片 400 按符号级失败记账", 3, stat.symbolLevelFailure)
        assertEquals("无效交易对不是源故障", 0, stat.sourceLevelFailure)
    }

    @Test
    fun `持久化黑名单解析按7天TTL过滤并统一大写_编码可回读`() {
        val now = 1_700_000_000_000L
        val day = 24 * 60 * 60 * 1000L
        val json = """{"SHIB2USDT":${now - day},"spyusdt":${now - 8 * day},"bad":${now + day}}"""

        val fresh = parseFreshInvalidKeys(json, now)
        assertTrue("7 天内条目保留并大写", "SHIB2USDT" in fresh)
        assertFalse("超过 7 天条目丢弃", "SPYUSDT" in fresh)
        assertTrue("时间戳在未来的条目按新鲜保留", "BAD" in fresh)

        val encoded = encodeInvalidKeys(setOf("SHIB2USDT", "spyusdt"), now)
        val decoded = parseFreshInvalidKeys(encoded, now)
        assertEquals(setOf("SHIB2USDT", "SPYUSDT"), decoded)
        assertTrue("损坏 JSON 退化为空集合", parseFreshInvalidKeys("not-json", now).isEmpty())
        assertTrue("空值退化为空集合", parseFreshInvalidKeys(null, now).isEmpty())
    }
}
