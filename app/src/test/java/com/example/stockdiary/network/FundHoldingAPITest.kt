package com.example.stockdiary.network

import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * 持仓取数链路的缓存 / 熔断回归（2026-12-18 审查 P0-2）。
 *
 * 旧实现把「任何异常」都算连续失败、且一开闸就进程级粘死——库里 3 只异常代码就能让
 * 整页永久不可用、刷新按钮也救不回。这里钉住四条新契约：
 * 1. 缓存命中不重复回源，`forceRefresh` 跳过缓存；
 * 2. 符号级失败**不**计数、不熔断；
 * 3. 源级失败 3 次开闸，冷却期内快速失败、冷却到期自动放行；
 * 4. 任一成功清零，手动刷新可重开。
 */
class FundHoldingAPITest {

    @Before
    fun setUp() {
        FundHoldingAPI.resetForTesting()
    }

    @After
    fun tearDown() {
        // 进程级单例状态：不还原会污染同批其它用例。
        FundHoldingAPI.resetForTesting()
    }

    private fun snapshot(code: String) = FundHoldingParser.Snapshot(
        fundCode = code,
        reportDate = "2026-06-30",
        stocks = listOf(
            FundHoldingParser.StockHolding(
                code = "600519",
                name = "贵州茅台",
                ratioPercent = 9.96,
                exchange = "1",
                indexCode = "",
                industry = "食品饮料"
            )
        ),
        bondCount = 0,
        fofCount = 0,
        fetchedAt = 1L
    )

    @Test
    fun `缓存命中不重复回源且标记来自缓存`() = runBlocking {
        var calls = 0
        FundHoldingAPI.holdingSource = { code ->
            calls++
            snapshot(code)
        }

        val first = FundHoldingAPI.getHoldings("fund_110022")
        assertTrue(first.isSuccess)
        assertFalse(first.getOrNull()!!.isFromCache)

        val second = FundHoldingAPI.getHoldings("fund_110022")
        assertTrue(second.getOrNull()!!.isFromCache)
        assertEquals(1, calls)
    }

    @Test
    fun `forceRefresh跳过缓存并重新回源`() = runBlocking {
        var calls = 0
        FundHoldingAPI.holdingSource = { code ->
            calls++
            snapshot(code)
        }

        FundHoldingAPI.getHoldings("fund_110022")
        val refreshed = FundHoldingAPI.getHoldings("fund_110022", forceRefresh = true)

        assertFalse(refreshed.getOrNull()!!.isFromCache)
        assertEquals(2, calls)
    }

    @Test
    fun `符号级失败不喂熔断`() = runBlocking {
        FundHoldingAPI.holdingSource = {
            throw FundHoldingParser.FundHoldingParseException(
                "基金代码不存在",
                FundHoldingParser.FailureKind.SYMBOL
            )
        }

        repeat(3) { index ->
            assertTrue(FundHoldingAPI.getHoldings("fund_90000$index").isError)
        }
        assertEquals(0, FundHoldingAPI.failureCount())
        assertFalse(FundHoldingAPI.isDisabled())
    }

    @Test
    fun `源级失败三次开闸_冷却期内快速失败_冷却到期自动放行`() = runBlocking {
        var now = 1_000_000L
        FundHoldingAPI.nowProvider = { now }
        var calls = 0
        FundHoldingAPI.holdingSource = {
            calls++
            throw RuntimeException("HTTP 502")
        }

        repeat(3) { index ->
            assertTrue(FundHoldingAPI.getHoldings("fund_10000$index").isError)
        }
        assertEquals(3, FundHoldingAPI.failureCount())
        assertTrue(FundHoldingAPI.isDisabled())

        // 冷却期内（< 60s）不再发请求
        assertTrue(FundHoldingAPI.getHoldings("fund_200001").isError)
        assertEquals(3, calls)

        // 冷却到期后自动放行，成功即闭路
        now += 61_000L
        FundHoldingAPI.holdingSource = { code -> snapshot(code) }
        assertTrue(FundHoldingAPI.getHoldings("fund_200002").isSuccess)
        assertFalse(FundHoldingAPI.isDisabled())
        assertEquals(0, FundHoldingAPI.failureCount())

        // 冷却恢复必须**连计数一起清零**：否则单次新失败会立刻凑满阈值重新开闸。
        FundHoldingAPI.holdingSource = { throw RuntimeException("HTTP 502") }
        assertTrue(FundHoldingAPI.getHoldings("fund_200003").isError)
        assertEquals(1, FundHoldingAPI.failureCount())
        assertFalse(FundHoldingAPI.isDisabled())
    }

    @Test
    fun `手动刷新可重开熔断`() = runBlocking {
        FundHoldingAPI.holdingSource = { throw RuntimeException("HTTP 502") }
        repeat(3) { index ->
            FundHoldingAPI.getHoldings("fund_30000$index")
        }
        assertTrue(FundHoldingAPI.isDisabled())

        FundHoldingAPI.holdingSource = { code -> snapshot(code) }
        val recovered = FundHoldingAPI.getHoldings("fund_300009", forceRefresh = true)

        assertTrue(recovered.isSuccess)
        assertFalse(FundHoldingAPI.isDisabled())
        assertEquals(0, FundHoldingAPI.failureCount())
    }

    @Test
    fun `成功一次即清零连续失败计数`() = runBlocking {
        var shouldFail = true
        FundHoldingAPI.holdingSource = { code ->
            if (shouldFail) throw RuntimeException("HTTP 502") else snapshot(code)
        }

        FundHoldingAPI.getHoldings("fund_400001")
        assertEquals(1, FundHoldingAPI.failureCount())

        shouldFail = false
        FundHoldingAPI.getHoldings("fund_400002")
        assertEquals(0, FundHoldingAPI.failureCount())
        assertFalse(FundHoldingAPI.isDisabled())
    }

    @Test
    fun `空代码直接失败不回源`() = runBlocking {
        var calls = 0
        FundHoldingAPI.holdingSource = { code ->
            calls++
            snapshot(code)
        }

        assertTrue(FundHoldingAPI.getHoldings("   ").isError)
        assertEquals(0, calls)
    }
}
