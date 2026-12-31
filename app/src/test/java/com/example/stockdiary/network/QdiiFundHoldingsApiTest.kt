package com.example.stockdiary.network

import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

class QdiiFundHoldingsApiTest {

    private fun sample(code: String, fetchedAt: Long = System.currentTimeMillis()) = QdiiFundHoldings(
        fundCode = code,
        reportDate = "2026-09-30",
        funds = listOf(
            QdiiUnderlyingFund("ARK Innovation ETF", 18.72, "指数基金", "ARK", 344527925.03)
        ),
        fetchedAt = fetchedAt
    )

    @After
    fun tearDown() {
        QdiiFundHoldingsApi.resetForTesting()
    }

    @Test
    fun `内存缓存命中_TTL过期重抓_forceRefresh绕过缓存`() = runBlocking {
        QdiiFundHoldingsApi.resetForTesting()
        var now = 10_000L
        QdiiFundHoldingsApi.nowProvider = { now }
        var calls = 0
        QdiiFundHoldingsApi.fetcher = { code ->
            calls++
            sample(code, now)
        }

        val first = QdiiFundHoldingsApi.getHoldings("sh501312")
        assertTrue(first.isSuccess)
        assertFalse(first.getOrNull()!!.isFromCache)
        assertEquals(1, calls)

        val second = QdiiFundHoldingsApi.getHoldings("501312")
        assertTrue(second.isSuccess)
        assertTrue("30 天内应命中缓存", second.getOrNull()!!.isFromCache)
        assertEquals(1, calls)

        now += QdiiFundHoldingsApi.CACHE_TTL_MS + 1
        QdiiFundHoldingsApi.getHoldings("fund_501312")
        assertEquals("过期应回源", 2, calls)

        QdiiFundHoldingsApi.getHoldings("501312", forceRefresh = true)
        assertEquals("手动刷新应跳过缓存", 3, calls)
    }

    @Test
    fun `cacheOnly不命中直接失败且不触发网络`() = runBlocking {
        QdiiFundHoldingsApi.resetForTesting()
        var calls = 0
        QdiiFundHoldingsApi.fetcher = { code ->
            calls++
            sample(code)
        }
        val miss = QdiiFundHoldingsApi.getHoldings("501225", cacheOnly = true)
        assertFalse(miss.isSuccess)
        assertEquals(0, calls)
    }

    @Test
    fun `磁盘缓存跨重启命中_清缓存删除文件`() = runBlocking {
        val dir = Files.createTempDirectory("qdii-funds").toFile()
        try {
            QdiiFundHoldingsApi.resetForTesting()
            QdiiFundHoldingsApi.nowProvider = { 20_000L }
            QdiiFundHoldingsApi.init(dir)
            var calls = 0
            QdiiFundHoldingsApi.fetcher = { code ->
                calls++
                sample(code, 20_000L)
            }
            assertTrue(QdiiFundHoldingsApi.getHoldings("501312").isSuccess)
            assertEquals(1, calls)

            // 模拟进程重启：内存清空、磁盘保留
            QdiiFundHoldingsApi.resetForTesting()
            QdiiFundHoldingsApi.nowProvider = { 21_000L }
            QdiiFundHoldingsApi.init(dir)
            QdiiFundHoldingsApi.fetcher = { error("磁盘命中不应回源") }
            val restored = QdiiFundHoldingsApi.getHoldings("501312")
            assertTrue(restored.isSuccess)
            assertTrue(restored.getOrNull()!!.isFromCache)
            assertEquals("2026-09-30", restored.getOrNull()!!.reportDate)
            assertEquals(1, restored.getOrNull()!!.funds.size)
            assertEquals(1, calls)

            val file = dir.walkTopDown().firstOrNull { it.isFile && it.name == "qdii_funds.json" }
            assertNotNull("应写入磁盘缓存文件", file)
            QdiiFundHoldingsApi.clearCache()
            assertTrue("清缓存应删除磁盘文件", file?.exists() == false)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `TTL过期后回源失败沿用旧季报_不整块丢卡`() = runBlocking {
        QdiiFundHoldingsApi.resetForTesting()
        var now = 10_000L
        QdiiFundHoldingsApi.nowProvider = { now }
        var fail = false
        var calls = 0
        QdiiFundHoldingsApi.fetcher = { code ->
            calls++
            if (fail) throw java.io.IOException("offline") else sample(code, now)
        }

        val first = QdiiFundHoldingsApi.getHoldings("501312")
        assertTrue(first.isSuccess)

        now += QdiiFundHoldingsApi.CACHE_TTL_MS + 1
        fail = true
        val stale = QdiiFundHoldingsApi.getHoldings("501312")

        assertTrue("过期缓存应作为刷新失败的兜底返回；实际=$stale", stale.isSuccess)
        assertTrue(stale.getOrNull()!!.isFromCache)
        assertEquals("2026-09-30", stale.getOrNull()!!.reportDate)
        assertEquals(1, stale.getOrNull()!!.funds.size)
        assertEquals(2, calls)
    }

    @Test
    fun `非法基金代码直接返回失败`() = runBlocking {
        QdiiFundHoldingsApi.resetForTesting()
        QdiiFundHoldingsApi.fetcher = { code -> sample(code) }
        val res = QdiiFundHoldingsApi.getHoldings("not-a-fund")
        assertFalse(res.isSuccess)
        val ok = QdiiFundHoldingsApi.getHoldings("sh501312")
        assertTrue(ok.isSuccess)
    }
}
