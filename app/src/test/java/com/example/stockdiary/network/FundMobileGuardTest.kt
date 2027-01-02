package com.example.stockdiary.network

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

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
    fun `窗口内再次身份不符不刷新窗口_不后滑且只打一次开启日志`() {
        assertTrue(FundMobileGuard.markIdentityMismatch("fund_nav", "016718", "161226", now = base))
        assertFalse(FundMobileGuard.markIdentityMismatch("fund_nav", "016481", "161226", now = base + 1000))
        // 不后滑：静默窗仍以首次开窗时刻（base）起算，窗内重复上报不延长/不重置窗口
        assertTrue(FundMobileGuard.isQuarantined(base + FundMobileGuard.QUARANTINE_MS - 1))
        assertFalse(FundMobileGuard.isQuarantined(base + FundMobileGuard.QUARANTINE_MS))
        assertEquals(0L, FundMobileGuard.quarantineRemainingMs(base + FundMobileGuard.QUARANTINE_MS))
    }

    @Test
    fun `并发首撞只开一个静默窗_恰好一个线程返回true`() {
        // 回归钉死：isQuarantined 判断与窗口写入必须在同一临界区，否则并发的多个
        // 首撞线程都读到「未在窗内」、各自刷新 mismatchAt，窗口起点被反复向后滑。
        val opened = AtomicInteger(0)
        val threads = (0 until 8).map { i ->
            Thread {
                // 并发首撞用同一时刻：真实调用都取 System.currentTimeMillis()，
                // 若各线程传入递增但乱序到达的 now，后到线程会算出 now < mismatchAt
                // （时钟回拨语义）而被误判为窗外，测的就不是临界区原子性了。
                if (FundMobileGuard.markIdentityMismatch(
                        "fund_nav", "01671$i", "161226", now = base
                    )
                ) {
                    opened.incrementAndGet()
                }
            }
        }
        threads.forEach { it.start() }
        threads.forEach { it.join() }
        assertEquals("并发首撞只能有一个线程开新窗（返回 true）", 1, opened.get())
        // 窗口起点是并发竞争的胜者（落在 [base, base+7] 内），窗尾起点 + QUARANTINE_MS：
        // 在 base+7 处无论谁是胜者都必须仍在窗内，且窗口长度不小于 QUARANTINE_MS - 7
        assertTrue(FundMobileGuard.isQuarantined(base + 7))
        assertTrue(
            "窗口至少要开满 QUARANTINE_MS - 7",
            FundMobileGuard.quarantineRemainingMs(base) >= FundMobileGuard.QUARANTINE_MS - 7
        )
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
