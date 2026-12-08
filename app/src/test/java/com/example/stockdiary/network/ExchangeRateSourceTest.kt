package com.example.stockdiary.network

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 汇率第二源与降级策略的离线回归。
 *
 * 重点钉三件事：
 * 1. [FallbackRateSource] 正常链路**不请求兜底源**（请求数不增）；
 * 2. 主源失败（null / 空 Map / 抛异常）才兜底，取消必须原样抛出；
 * 3. [ErApiExchangeRateSource] 解析只接受有限正数，缺失/0/NaN 的币种直接跳过，
 *    绝不把 0 汇率交给管理器（0 会让该币种资产折算成 0）。
 */
class ExchangeRateSourceTest {

    // ---------- FallbackRateSource ----------

    @Test
    fun `主源成功时不请求兜底源`() = runTest {
        val primary = CountingRateSource(mapOf("USD" to 7.2))
        val fallback = CountingRateSource(mapOf("USD" to 7.0))

        val result = FallbackRateSource(primary, fallback).fetch()

        assertEquals(7.2, result!!["USD"]!!, 1e-9)
        assertEquals(1, primary.callCount)
        assertEquals("正常链路必须保持一次请求，不能并联兜底源", 0, fallback.callCount)
    }

    @Test
    fun `主源返回null时才请求兜底源`() = runTest {
        val primary = CountingRateSource(null)
        val fallback = CountingRateSource(mapOf("USD" to 7.0))

        val result = FallbackRateSource(primary, fallback).fetch()

        assertEquals(7.0, result!!["USD"]!!, 1e-9)
        assertEquals(1, primary.callCount)
        assertEquals(1, fallback.callCount)
    }

    @Test
    fun `主源返回空Map时也兜底`() = runTest {
        val primary = CountingRateSource(emptyMap())
        val fallback = CountingRateSource(mapOf("HKD" to 0.92))

        val result = FallbackRateSource(primary, fallback).fetch()

        assertEquals(0.92, result!!["HKD"]!!, 1e-9)
        assertEquals(1, fallback.callCount)
    }

    @Test
    fun `主源抛异常时兜底且不向外抛`() = runTest {
        val primary = CountingRateSource(error = java.io.IOException("sina down"))
        val fallback = CountingRateSource(mapOf("EUR" to 7.8))

        val result = FallbackRateSource(primary, fallback).fetch()

        assertEquals(7.8, result!!["EUR"]!!, 1e-9)
        assertEquals(1, fallback.callCount)
    }

    @Test
    fun `主源取消必须原样抛出且不触发兜底`() = runBlocking {
        val primary = CountingRateSource(error = CancellationException("stop"))
        val fallback = CountingRateSource(mapOf("USD" to 7.0))

        var cancelled = false
        try {
            FallbackRateSource(primary, fallback).fetch()
        } catch (e: CancellationException) {
            cancelled = true
        }

        assertTrue("取消不能被当成『主源失败』吞掉", cancelled)
        assertEquals(0, fallback.callCount)
    }

    @Test
    fun `兜底源也失败时返回null`() = runTest {
        val primary = CountingRateSource(null)
        val fallback = CountingRateSource(error = java.io.IOException("er-api down"))

        val result = FallbackRateSource(primary, fallback).fetch()

        assertNull(result)
    }

    @Test
    fun `主源非空但全被护栏拒绝时转兜底`() = runTest {
        // 回归：主源「非空但全是脏值」原先被当成成功返回，管理器事后 sanitize 才发现全不可信，
        // 此时兜底源永远不会被请求。护栏必须前移到选源处。
        val primary = CountingRateSource(mapOf("USD" to 725.0, "HKD" to 93.0)) // 约 100 倍，全被拒
        val fallback = CountingRateSource(mapOf("USD" to 7.25))

        val result = FallbackRateSource(
            primary,
            fallback,
            isAcceptable = { _, value -> value in 5.0..10.0 }
        ).fetch()

        assertEquals(7.25, result!!["USD"]!!, 1e-9)
        assertEquals("主源无可用数据必须走兜底", 1, fallback.callCount)
    }

    @Test
    fun `主源部分可信时只保留可信条目且不请求兜底`() = runTest {
        val primary = CountingRateSource(mapOf("USD" to 7.2, "JPY" to 4.8))
        val fallback = CountingRateSource(mapOf("USD" to 7.0))

        val result = FallbackRateSource(
            primary,
            fallback,
            isAcceptable = { _, value -> value in 5.0..10.0 }
        ).fetch()

        assertEquals(7.2, result!!["USD"]!!, 1e-9)
        assertFalse("脏条目要过滤掉", result.containsKey("JPY"))
        assertEquals("还有可用数据时不应兜底", 0, fallback.callCount)
    }

    // ---------- ErApiExchangeRateSource.parse ----------

    @Test
    fun `从USD基准换算成外币兑人民币`() {
        val rates = ErApiExchangeRateSource().parse(
            """
            {"result":"success","rates":{"USD":1.0,"CNY":7.2,"EUR":0.9,"HKD":7.8,"JPY":0}}
            """.trimIndent()
        )

        assertEquals(7.2, rates!!["USD"]!!, 1e-9)
        assertEquals(8.0, rates["EUR"]!!, 1e-9)
        assertEquals(7.2 / 7.8, rates["HKD"]!!, 1e-9)
        // JPY 给了 0：必须跳过，不能写 0 汇率
        assertFalse(rates.containsKey("JPY"))
    }

    @Test
    fun `缺失币种与NaN负数一律跳过`() {
        val rates = ErApiExchangeRateSource().parse(
            """
            {"result":"success","rates":{"CNY":7.2,"USD":1.0,"GBP":-1,"AUD":0.0000000001}}
            """.trimIndent()
        )

        assertEquals(7.2, rates!!["USD"]!!, 1e-9)
        assertFalse(rates.containsKey("GBP"))
        // 很小的正数仍是正数（护栏由管理器统一做），这里只保证不是 0/负数
        assertTrue(rates["AUD"]!! > 0.0)
        assertFalse(rates.containsKey("EUR"))
        assertFalse(rates.containsKey("HKD"))
    }

    @Test
    fun `result非success或缺少CNY时返回null`() {
        assertNull(
            ErApiExchangeRateSource().parse(
                """{"result":"error","rates":{"CNY":7.2,"USD":1.0}}"""
            )
        )
        assertNull(
            ErApiExchangeRateSource().parse(
                """{"result":"success","rates":{"USD":1.0}}"""
            )
        )
        assertNull(ErApiExchangeRateSource().parse(""))
        assertNull(ErApiExchangeRateSource().parse("not-json"))
    }

    @Test
    fun `CNY为0或NaN时拒绝整份响应`() {
        assertNull(
            ErApiExchangeRateSource().parse(
                """{"result":"success","rates":{"CNY":0,"USD":1.0}}"""
            )
        )
        assertNull(
            ErApiExchangeRateSource().parse(
                """{"result":"success","rates":{"CNY":null,"USD":1.0}}"""
            )
        )
    }

    @Test
    fun `新浪汇率_只接受白名单币种且价格区间合法`() {
        val text = """
            var hq_str_fx_susdcny="2026-12-08 10:00:00,7.1234,7.2000";
            var hq_str_fx_sxxxcny="2026-12-08 10:00:00,1.0000,1.0000";
            var hq_str_fx_sjpycny="2026-12-08 10:00:00,0.0000,-1.0000";
        """.trimIndent()

        val rates = SinaExchangeRateSource().parse(text)

        assertEquals(7.1234, rates["USD"]!!, 1e-9)
        assertFalse("未知币种不应进入结果", rates.containsKey("XXX"))
        assertFalse("0/负值汇率不应进入结果", rates.containsKey("JPY"))
    }
}
private class CountingRateSource(
    private val result: Map<String, Double>? = null,
    private val error: Throwable? = null
) : RateSource {

    var callCount = 0
        private set

    override suspend fun fetch(): Map<String, Double>? {
        callCount++
        error?.let { throw it }
        return result
    }
}
