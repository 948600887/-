package com.example.stockdiary.data.repository

import com.example.stockdiary.data.dividend.DividendData
import com.example.stockdiary.data.dividend.DividendRecord
import com.example.stockdiary.network.EastmoneyDividendApiService
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.unmockkAll
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/**
 * DividendBatchPrefetcher：缓存命中跳过、forceRefresh、场外基金跳过、ETF 多格式归组去重、
 * 分块部分失败不写伪答案、全块失败退回空表、取消不吞。
 */
class DividendBatchPrefetcherTest {

    private val api = mockk<EastmoneyDividendApiService>()
    private val cacheReader = mockk<DividendCacheReader>()
    private val prefetcher = DividendBatchPrefetcher(api, cacheReader)

    @After
    fun tearDown() {
        unmockkAll()
    }

    private fun dividendData(
        ticker: String,
        date: String,
        perShare: Double = 1.5,
        reportDate: String? = "2024-12-31",
        paymentDate: String? = null
    ) = DividendData(
        ticker = ticker,
        date = date,
        dividend = 100.0,
        dividendPerShare = perShare,
        reportDate = reportDate,
        paymentDate = paymentDate
    )

    @Test
    fun `空符号列表直接返回空且不查询缓存与接口`() = runBlocking {
        val result = prefetcher.prefetch(emptyList())

        assertTrue(result.isEmpty())
        coVerify(exactly = 0) { cacheReader.tryGetFromCache(any()) }
        coVerify(exactly = 0) { api.getDividendHistoryBySecurityCodes(any()) }
    }

    @Test
    fun `全部缓存命中直接返回空且不请求接口`() = runBlocking {
        val cached = listOf(DividendRecord("2024-06-01", "1.0", "", "2024"))
        coEvery { cacheReader.tryGetFromCache(any()) } returns cached

        val result = prefetcher.prefetch(listOf("sh600519", "sz000001"))

        assertTrue(result.isEmpty())
        coVerify(exactly = 0) { api.getDividendHistoryBySecurityCodes(any()) }
    }

    @Test
    fun `forceRefresh 时即使有缓存也请求接口`() = runBlocking {
        val cached = listOf(DividendRecord("2024-06-01", "1.0", "", "2024"))
        coEvery { cacheReader.tryGetFromCache(any()) } returns cached
        coEvery { api.getDividendHistoryBySecurityCodes(any()) } returns Result.success(emptyList<DividendData>())

        val result = prefetcher.prefetch(listOf("sh600519"), forceRefresh = true)

        assertTrue(result.containsKey("sh600519"))
        assertTrue(result.getValue("sh600519").isEmpty())
        coVerify(exactly = 1) { api.getDividendHistoryBySecurityCodes(any()) }
    }

    @Test
    fun `场外基金不进入东财批量请求`() = runBlocking {
        coEvery { cacheReader.tryGetFromCache(any()) } returns null

        val result = prefetcher.prefetch(listOf("fund_400030", "fund-420102", "FUND_410001"))

        assertTrue(result.isEmpty())
        coVerify(exactly = 0) { api.getDividendHistoryBySecurityCodes(any()) }
    }

    @Test
    fun `ETF 多格式候选归组到同一标的并按除息日去重排序`() = runBlocking {
        coEvery { cacheReader.tryGetFromCache(any()) } returns null
        val requestSlot = mutableListOf<List<String>>()
        coEvery { api.getDividendHistoryBySecurityCodes(any()) } answers {
            requestSlot += firstArg<List<String>>()
            Result.success(
                listOf(
                    dividendData("510300", "2024-06-01", perShare = 1.5),
                    dividendData("SH.510300", "2024-06-01", perShare = 1.5),
                    dividendData("510300.SH", "2023-06-01", perShare = 0.8, reportDate = null)
                )
            )
        }

        val result = prefetcher.prefetch(listOf("510300", "SH510300", "sh510300"))

        // 输入归一化去重成一个 sh510300
        assertEquals(1, requestSlot.size)
        val sent = requestSlot.single()
        assertTrue(sent.containsAll(listOf("510300", "SH.510300", "SH510300", "510300.SH")))
        assertEquals(1, result.size)
        val records = result.getValue("sh510300")
        assertEquals(2, records.size)
        assertEquals(listOf("2024-06-01", "2023-06-01"), records.map { it.exDividendDate })
        assertEquals("1.5", records[0].dividendPerShare)
        assertEquals("2024", records[0].fiscalYear)
        assertEquals("2024-12-31", records[0].announceDate)
        assertEquals("", records[1].announceDate)
    }

    @Test
    fun `分块部分失败只保留成功块答案_失败块不写条目`() = runBlocking {
        coEvery { cacheReader.tryGetFromCache(any()) } returns null
        val symbols = (1..60).map { "sh6%05d".format(it) }
        val chunksSeen = mutableListOf<List<String>>()
        coEvery { api.getDividendHistoryBySecurityCodes(any()) } answers {
            val chunk = firstArg<List<String>>()
            chunksSeen += chunk
            if (chunk.contains("600001")) {
                throw IOException("chunk boom")
            }
            Result.success(listOf(dividendData(chunk.first(), "2024-06-01")))
        }

        val result = prefetcher.prefetch(symbols)

        assertEquals(2, chunksSeen.size)
        assertEquals("失败块内标的不应出现条目（否则级联会误以为问过了）", 10, result.size)
        assertFalse(result.containsKey("sh600001"))
        assertFalse(result.containsKey("sh600050"))
        assertTrue(result.containsKey("sh600051"))
        assertTrue(result.containsKey("sh600060"))
        assertTrue(result.getValue("sh600060").isEmpty())
    }

    @Test
    fun `所有分块失败返回空表`() = runBlocking {
        coEvery { cacheReader.tryGetFromCache(any()) } returns null
        coEvery { api.getDividendHistoryBySecurityCodes(any()) } returns Result.failure<List<DividendData>>(IOException("down"))

        val result = prefetcher.prefetch((1..60).map { "sh6%05d".format(it) })

        assertTrue(result.isEmpty())
        coVerify(exactly = 2) { api.getDividendHistoryBySecurityCodes(any()) }
    }

    @Test
    fun `接口取消异常原样重抛不吞`() {
        coEvery { cacheReader.tryGetFromCache(any()) } returns null
        coEvery { api.getDividendHistoryBySecurityCodes(any()) } throws CancellationException("cancel")

        assertThrows(CancellationException::class.java) {
            runBlocking { prefetcher.prefetch(listOf("sh600519")) }
        }
    }

    @Test
    fun `缓存按归一化代码查询`() = runBlocking {
        coEvery { cacheReader.tryGetFromCache(any()) } returns listOf(
            DividendRecord("2024-06-01", "1.0", "", "2024")
        )

        prefetcher.prefetch(listOf("600519", "SH600519"))

        coVerify(exactly = 1) { cacheReader.tryGetFromCache("sh600519") }
    }
}
