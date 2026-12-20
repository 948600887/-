package com.example.stockdiary.network

import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.nio.file.Files

/**
 * 标普500 代理权重取数的缓存 / 失效 / 失败可见契约。
 *
 * 重点钉住四件事（都是 2026-12-20 口径）：
 * 1. 成功结果内存缓存 24 小时，过期回源；
 * 2. 解析失败负缓存 1 小时，且 failureReason 必须可见；
 * 3. 落盘后进程重启可复用，asOf 跟着文件走；
 * 4. 磁盘超过 7 天强制回源；回源失败仍返回旧快照但带降级原因。
 */
class Sp500ProxyApiTest {

    private val tempDirs = ArrayList<java.io.File>()

    private fun csv(asOf: String, weight: String = "7.79"): String = """
        iShares Core S&P 500 ETF
        Fund Holdings as of,"$asOf"
        Stock,"-"
        Ticker,Name,Type,Market Weight
        "AAPL","APPLE","EQUITY","$weight"
        "GOOGL","ALPHABET CLASS A","EQUITY","2.64"
    """.trimIndent()

    private fun tempDir(): java.io.File {
        val dir = Files.createTempDirectory("sp500-proxy").toFile()
        tempDirs.add(dir)
        return dir
    }

    @Before
    fun setUp() {
        Sp500ProxyApi.resetForTesting()
    }

    @After
    fun tearDown() {
        Sp500ProxyApi.resetForTesting()
        tempDirs.forEach { it.deleteRecursively() }
        tempDirs.clear()
    }

    @Test
    fun `成功结果内存缓存24小时_过期后才回源`() = runBlocking {
        var now = 1_700_000_000_000L
        var calls = 0
        Sp500ProxyApi.nowProvider = { now }
        Sp500ProxyApi.textFetcher = { calls += 1; csv("Dec 18, 2026") }

        val first = Sp500ProxyApi.load()
        assertEquals(1, calls)
        assertEquals("2026-12-18", first.snapshot!!.asOfDate)
        assertNull(first.failureReason)

        now += 23 * 60 * 60 * 1000L
        val cached = Sp500ProxyApi.load()
        assertEquals(1, calls)
        assertTrue(cached.snapshot!!.fromCache)

        now += 2 * 60 * 60 * 1000L
        Sp500ProxyApi.load()
        assertEquals(2, calls)
    }

    @Test
    fun `解析失败负缓存1小时并返回可见原因`() = runBlocking {
        var now = 1_700_000_000_000L
        var calls = 0
        Sp500ProxyApi.nowProvider = { now }
        Sp500ProxyApi.textFetcher = { calls += 1; "不是 csv" }

        val first = Sp500ProxyApi.load()
        assertNull(first.snapshot)
        assertNotNull(first.failureReason)
        assertTrue(first.failureReason!!.contains("解析失败"))
        assertEquals(1, calls)

        now += 30 * 60 * 1000L
        val cachedFailure = Sp500ProxyApi.load()
        assertNull(cachedFailure.snapshot)
        assertNotNull(cachedFailure.failureReason)
        assertEquals(1, calls)

        now += 31 * 60 * 1000L
        Sp500ProxyApi.load()
        assertEquals(2, calls)
    }

    @Test
    fun `下载失败也返回可见原因而不是空表`() = runBlocking {
        Sp500ProxyApi.nowProvider = { 1_700_000_000_000L }
        Sp500ProxyApi.textFetcher = { null }

        val outcome = Sp500ProxyApi.load()
        assertNull(outcome.snapshot)
        assertTrue(outcome.failureReason!!.contains("下载失败"))
    }

    @Test
    fun `落盘后重启可复用且asOf跟着文件走`() = runBlocking {
        val dir = tempDir()
        var now = 1_700_000_000_000L
        Sp500ProxyApi.nowProvider = { now }
        Sp500ProxyApi.init(Sp500ProxyDiskStore(dir))
        Sp500ProxyApi.textFetcher = { csv("Dec 18, 2026") }
        assertEquals("2026-12-18", Sp500ProxyApi.load().snapshot!!.asOfDate)

        // 模拟进程重启：内存清空、磁盘保留
        Sp500ProxyApi.resetForTesting()
        Sp500ProxyApi.nowProvider = { now }
        Sp500ProxyApi.init(Sp500ProxyDiskStore(dir))
        var calls = 0
        Sp500ProxyApi.textFetcher = { calls += 1; csv("Dec 19, 2026") }

        val restored = Sp500ProxyApi.load()
        assertEquals(0, calls)
        assertEquals("2026-12-18", restored.snapshot!!.asOfDate)
        assertNull(restored.failureReason)
    }

    @Test
    fun `磁盘超过7天强制回源`() = runBlocking {
        val dir = tempDir()
        val now = 1_700_000_000_000L
        val stale = Sp500ProxyApi.Snapshot(
            holdings = listOf(Sp500HoldingsCsvParser.Holding("AAPL", "APPLE", 7.79)),
            asOfDate = "2026-12-01",
            fetchedAt = now - 8L * 24 * 60 * 60 * 1000
        )
        Sp500ProxyDiskStore(dir).save(stale)

        Sp500ProxyApi.nowProvider = { now }
        Sp500ProxyApi.init(Sp500ProxyDiskStore(dir))
        var calls = 0
        Sp500ProxyApi.textFetcher = { calls += 1; csv("Dec 19, 2026") }

        val outcome = Sp500ProxyApi.load()
        assertEquals(1, calls)
        assertEquals("2026-12-19", outcome.snapshot!!.asOfDate)
    }

    @Test
    fun `回源失败时仍返回旧快照但带降级原因`() = runBlocking {
        val dir = tempDir()
        val now = 1_700_000_000_000L
        val stale = Sp500ProxyApi.Snapshot(
            holdings = listOf(Sp500HoldingsCsvParser.Holding("AAPL", "APPLE", 7.79)),
            asOfDate = "2026-12-01",
            fetchedAt = now - 8L * 24 * 60 * 60 * 1000
        )
        Sp500ProxyDiskStore(dir).save(stale)

        Sp500ProxyApi.nowProvider = { now }
        Sp500ProxyApi.init(Sp500ProxyDiskStore(dir))
        Sp500ProxyApi.textFetcher = { throw IOException("boom") }

        val outcome = Sp500ProxyApi.load()
        assertEquals("2026-12-01", outcome.snapshot!!.asOfDate)
        assertNotNull(outcome.failureReason)
        assertTrue(outcome.failureReason!!.contains("更新失败"))
    }

    @Test
    fun `手动刷新绕过内存缓存直接回源`() = runBlocking {
        Sp500ProxyApi.nowProvider = { 1_700_000_000_000L }
        var calls = 0
        Sp500ProxyApi.textFetcher = { calls += 1; csv("Dec 18, 2026") }
        Sp500ProxyApi.load()
        Sp500ProxyApi.load(forceRefresh = true)
        assertEquals(2, calls)
    }
}
