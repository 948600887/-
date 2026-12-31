package com.example.stockdiary.network

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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
 * 重点钉住四件事（内存 48 小时为 2026-12-22 口径，其余 2026-12-20）：
 * 1. 成功结果内存缓存 48 小时，过期回源；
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
    fun `成功结果内存缓存48小时_过期后才回源`() = runBlocking {
        var now = 1_700_000_000_000L
        var calls = 0
        Sp500ProxyApi.nowProvider = { now }
        Sp500ProxyApi.textFetcher = { calls += 1; csv("Dec 18, 2026") }

        val first = Sp500ProxyApi.load()
        assertEquals(1, calls)
        assertEquals("2026-12-18", first.snapshot!!.asOfDate)
        assertNull(first.failureReason)

        now += 47 * 60 * 60 * 1000L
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
    fun `磁盘超7天且首次回源失败_负缓存命中仍返回旧快照`() = runBlocking {
        // 回归（2026-12-21）：负缓存命中时从前直接返 null，把磁盘上本来可用的旧快照
        // 一起藏掉——与「回源失败仍返回旧快照」自相矛盾，页面于是从「降级展示」
        // 掉成「权重不可用 + 整笔代理市值未覆盖」。
        val dir = tempDir()
        var now = 1_700_000_000_000L
        val stale = Sp500ProxyApi.Snapshot(
            holdings = listOf(Sp500HoldingsCsvParser.Holding("AAPL", "APPLE", 7.79)),
            asOfDate = "2026-12-01",
            fetchedAt = now - 8L * 24 * 60 * 60 * 1000
        )
        Sp500ProxyDiskStore(dir).save(stale)

        Sp500ProxyApi.nowProvider = { now }
        Sp500ProxyApi.init(Sp500ProxyDiskStore(dir))
        var calls = 0
        Sp500ProxyApi.textFetcher = { calls += 1; throw IOException("boom") }

        val first = Sp500ProxyApi.load()
        assertEquals(1, calls)
        assertEquals("2026-12-01", first.snapshot!!.asOfDate)
        assertTrue(first.failureReason!!.contains("更新失败"))

        // 1 小时内（负缓存有效期）再进页面：不再回源，但**必须**仍给磁盘旧快照。
        now += 10 * 60 * 1000L
        val second = Sp500ProxyApi.load()
        assertEquals("负缓存有效期内不得再回源", 1, calls)
        assertNotNull("旧快照仍要可用，不能空手而归", second.snapshot)
        assertEquals("2026-12-01", second.snapshot!!.asOfDate)
        assertTrue("必须带降级原因", second.failureReason!!.contains("更新失败"))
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

    @Test
    fun `磁盘缓存权重合计超过100视为损坏并删除`() {
        val dir = tempDir()
        val store = Sp500ProxyDiskStore(dir)
        store.save(
            Sp500ProxyApi.Snapshot(
                holdings = listOf(
                    Sp500HoldingsCsvParser.Holding("AAPL", "APPLE", 60.0),
                    Sp500HoldingsCsvParser.Holding("MSFT", "MICROSOFT", 50.0)
                ),
                asOfDate = "2026-12-01",
                fetchedAt = 1_700_000_000_000L
            )
        )
        assertNull("合计 110% 的磁盘快照必须判坏", store.load())
        assertNull("坏文件删除后再次读取仍为空", store.load())
    }

    @Test
    fun `网络下载期间不持锁_并发调用不被互斥阻塞`() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        var calls = 0
        Sp500ProxyApi.nowProvider = { 1_700_000_000_000L }
        Sp500ProxyApi.textFetcher = {
            calls += 1
            if (calls == 1) {
                started.complete(Unit)
                gate.await()
            }
            csv("Dec 18, 2026")
        }

        val first = async(Dispatchers.Default) { Sp500ProxyApi.load() }
        withTimeout(5_000) { started.await() }
        // 第一个下载卡在网络里时，第二个调用必须能拿到锁并独立回源；
        // 若持锁跨网络，这里会一直等到超时。
        val second = withTimeout(2_000) {
            async(Dispatchers.Default) { Sp500ProxyApi.load(forceRefresh = true) }.await()
        }
        assertNotNull(second.snapshot)
        assertEquals(2, calls)

        gate.complete(Unit)
        assertNotNull(withTimeout(5_000) { first.await() }.snapshot)
    }

    @Test
    fun `下载期间清缓存_旧结果不写回内存与磁盘`() = runBlocking {
        val dir = tempDir()
        var calls = 0
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        Sp500ProxyApi.nowProvider = { 1_700_000_000_000L }
        Sp500ProxyApi.init(Sp500ProxyDiskStore(dir))
        Sp500ProxyApi.textFetcher = {
            calls += 1
            if (calls == 1) {
                started.complete(Unit)
                gate.await()
            }
            csv("Dec 18, 2026")
        }

        val loadJob = async(Dispatchers.Default) { Sp500ProxyApi.load() }
        withTimeout(5_000) { started.await() }
        // 下载在途时清空缓存（清库 / 清缓存联动）
        Sp500ProxyApi.clearCache()
        gate.complete(Unit)
        val outcome = withTimeout(5_000) { loadJob.await() }

        // 本次调用仍把结果交给调用方
        assertEquals("2026-12-18", outcome.snapshot!!.asOfDate)
        // 但不得写回任何一层缓存：磁盘为空，下一次 load 必须重新回源且不是缓存命中
        assertNull("清缓存后旧下载结果不得落盘", Sp500ProxyDiskStore(dir).load())
        val second = Sp500ProxyApi.load()
        assertEquals("内存缓存未写回，应再次回源", 2, calls)
        assertTrue("第二次应走新鲜下载而非缓存", !second.snapshot!!.fromCache)
    }
}
