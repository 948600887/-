package com.example.stockdiary.network

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * 东财移动端限流串号防护的契约（2027-01-01 真机事故）：
 * 1. 同域身份不符 → 进入串号静默窗，窗口内移动端持仓一律不可信，到期自动解除；
 * 2. 同一份持仓指纹在窗口内出现在两只不同基金上 → 判为疑似限流固定包（返回先出现的基金码）；
 *    同一基金重复抓取、空明细响应、超过时间窗都不算重复。
 */
class FundMobileGuardTest {

    private val base = 1_790_000_000_000L

    @Before
    fun setUp() {
        FundMobileGuard.resetForTesting()
    }

    @After
    fun tearDown() {
        FundMobileGuard.resetForTesting()
    }

    private fun snapshot(
        code: String = "sh508080",
        stocks: List<FundHoldingParser.StockHolding> = listOf(
            FundHoldingParser.StockHolding("600482", "中国动力", 9.88, "1", "", ""),
            FundHoldingParser.StockHolding("000338", "潍柴动力", 9.75, "0", "", ""),
            FundHoldingParser.StockHolding("600875", "东方电气", 9.51, "1", "", "")
        ),
        reportDate: String = "2026-09-30"
    ) = FundHoldingParser.Snapshot(
        fundCode = code,
        reportDate = reportDate,
        stocks = stocks,
        bondCount = 0,
        fofCount = 0,
        coveragePercent = stocks.sumOf { it.ratioPercent },
        source = FundHoldingParser.SOURCE_MOBILE
    )

    @Test
    fun `身份不符打开静默窗_窗口内不可信_到期自动解除`() {
        assertFalse(FundMobileGuard.isQuarantined(base))
        assertTrue(FundMobileGuard.markIdentityMismatch("fund_nav", "016718", "161226", now = base))
        assertTrue(FundMobileGuard.isQuarantined(base + 1))
        assertEquals(
            FundMobileGuard.QUARANTINE_MS - 1,
            FundMobileGuard.quarantineRemainingMs(base + 1)
        )
        assertFalse(FundMobileGuard.isQuarantined(base + FundMobileGuard.QUARANTINE_MS))
        assertEquals(0L, FundMobileGuard.quarantineRemainingMs(base + FundMobileGuard.QUARANTINE_MS))
    }

    @Test
    fun `窗口内再次身份不符会顺延静默窗但只打一次开启日志`() {
        assertTrue(FundMobileGuard.markIdentityMismatch("fund_nav", "016718", "161226", now = base))
        assertFalse(FundMobileGuard.markIdentityMismatch("fund_nav", "016481", "161226", now = base + 1000))
        assertTrue(FundMobileGuard.isQuarantined(base + 1000 + FundMobileGuard.QUARANTINE_MS - 1))
    }

    @Test
    fun `不同基金返回同一份持仓指纹_判定为疑似限流固定包`() {
        assertNull(FundMobileGuard.recordAndFindDuplicate("508080", snapshot("sh508080"), now = base))
        val dup = FundMobileGuard.recordAndFindDuplicate("501312", snapshot("sh501312"), now = base + 1000)
        assertEquals("508080", dup)
    }

    @Test
    fun `同一基金重复抓取不算重复`() {
        assertNull(FundMobileGuard.recordAndFindDuplicate("508080", snapshot("sh508080"), now = base))
        assertNull(FundMobileGuard.recordAndFindDuplicate("508080", snapshot("sh508080"), now = base + 1000))
    }

    @Test
    fun `超出时间窗的同一指纹不再判重`() {
        assertNull(FundMobileGuard.recordAndFindDuplicate("508080", snapshot("sh508080"), now = base))
        val later = base + FundMobileGuard.DUPLICATE_WINDOW_MS + 1
        assertNull(FundMobileGuard.recordAndFindDuplicate("501312", snapshot("sh501312"), now = later))
    }

    @Test
    fun `空明细响应不参与判重`() {
        val empty = snapshot("sh508080", stocks = emptyList(), reportDate = "")
        assertNull(FundMobileGuard.recordAndFindDuplicate("508080", empty, now = base))
        assertNull(FundMobileGuard.recordAndFindDuplicate("501312", empty, now = base + 1000))
    }

    @Test
    fun `指纹不含请求基金码_只由组合内容决定`() {
        val a = FundMobileGuard.fingerprint(snapshot("sh508080"))
        val b = FundMobileGuard.fingerprint(snapshot("sh501312"))
        assertEquals(a, b)
        val differentRatio = snapshot(
            stocks = snapshot().stocks.mapIndexed { i, s ->
                if (i == 0) s.copy(ratioPercent = 9.99) else s
            }
        )
        assertNotNull(a)
        assertFalse(a == FundMobileGuard.fingerprint(differentRatio))
    }
}
