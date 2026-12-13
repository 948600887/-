package com.example.stockdiary.data.dividend

import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 分红对账恒等式的回归：
 *
 * `LJJZ - DWJZ ≈ SUM(每 10 份分红) / 10`，容差 `max(0.02, 1% × LJJZ)`。
 *
 * 只判断、不改数据；跳过货基 / 缺 LJJZ / 净值过期 / 无记录。
 * 对账只负责发现「记录与净值不自洽」，处置交给人工（侧车指纹批量纠错）。
 */
class DividendReconcilerTest {

    private val today = LocalDate.of(2026, 12, 8)

    private fun record(amount: String) = DividendRecord(
        exDividendDate = "2026-01-01",
        dividendPerShare = amount,
        announceDate = "",
        fiscalYear = "2026",
        paymentDate = null
    )

    @Test
    fun `累计差与记录之和一致`() {
        val result = reconcileDividendRecords(
            symbol = "sz161226",
            dwjz = 1.5,
            ljjz = 2.5,
            navDate = "2026-12-05",
            isMoneyFund = false,
            records = listOf(record("5.0"), record("5.0")),
            today = today
        )

        assertEquals(1.0, result!!.expectedPerShare, 1e-9)
        assertEquals(1.0, result.actualPerShare, 1e-9)
        assertTrue(result.consistent)
    }

    @Test
    fun `累计差明显大于记录之和_判为不一致`() {
        val result = reconcileDividendRecords(
            symbol = "sz161226",
            dwjz = 1.5,
            ljjz = 2.5,
            navDate = "2026-12-05",
            isMoneyFund = false,
            records = listOf(record("5.0")), // 每份 0.5，累计差 1.0
            today = today
        )

        assertFalse(result!!.consistent)
        assertEquals(1.0, result.expectedPerShare, 1e-9)
        assertEquals(0.5, result.actualPerShare, 1e-9)
    }

    @Test
    fun `差异在容差内仍算一致`() {
        // LJJZ=2.5 → 容差 max(0.02, 0.025) = 0.025；差 0.02 在容差内
        val result = reconcileDividendRecords(
            symbol = "sz161226",
            dwjz = 1.5,
            ljjz = 2.5,
            navDate = "2026-12-05",
            isMoneyFund = false,
            records = listOf(record("9.8")), // 每份 0.98
            today = today
        )

        assertTrue(result!!.consistent)
    }

    @Test
    fun `方向字段区分漏抓与库多`() {
        // 累计差 1.0，记录只有 0.5 → 库少
        val missing = reconcileDividendRecords(
            "sz161226", 1.5, 2.5, "2026-12-05", false,
            listOf(record("5.0")), today
        )!!
        assertEquals(DividendReconcileDirection.RECORDS_MISSING, missing.direction)
        assertEquals(1, missing.recordCount)

        // 累计差 1.0，记录 1.5 → 库多
        val excess = reconcileDividendRecords(
            "sz161226", 1.5, 2.5, "2026-12-05", false,
            listOf(record("5.0"), record("5.0"), record("5.0")), today
        )!!
        assertEquals(DividendReconcileDirection.RECORDS_EXCESS, excess.direction)
        assertEquals(3, excess.recordCount)

        val consistent = reconcileDividendRecords(
            "sz161226", 1.5, 2.5, "2026-12-05", false,
            listOf(record("5.0"), record("5.0")), today
        )!!
        assertEquals(DividendReconcileDirection.CONSISTENT, consistent.direction)
    }

    @Test
    fun `有拆分折算的基金跳过对账_恒等式不适用`() {
        assertNull(
            reconcileDividendRecords(
                "sz260101", 4.2475, 6.9441, "2026-12-05", isMoneyFund = false,
                records = listOf(record("5.0")), today = today, hasSplit = true
            )
        )
    }

    @Test
    fun `货币基金与缺累计净值、缺记录一律跳过`() {
        assertNull(
            reconcileDividendRecords(
                "sz000001", 1.0, 1.2, "2026-12-05", isMoneyFund = true,
                records = listOf(record("1.0")), today = today
            )
        )
        assertNull(
            reconcileDividendRecords(
                "sz161226", 1.5, null, "2026-12-05", isMoneyFund = false,
                records = listOf(record("1.0")), today = today
            )
        )
        assertNull(
            reconcileDividendRecords(
                "sz161226", 1.5, 2.5, "2026-12-05", isMoneyFund = false,
                records = emptyList(), today = today
            )
        )
    }

    @Test
    fun `净值日期过期或不可解析时跳过`() {
        assertNull(
            reconcileDividendRecords(
                "sz161226", 1.5, 2.5, "2026-11-20", isMoneyFund = false,
                records = listOf(record("10.0")), today = today // 18 天前 > 10 天
            )
        )
        assertNull(
            reconcileDividendRecords(
                "sz161226", 1.5, 2.5, "", isMoneyFund = false,
                records = listOf(record("10.0")), today = today
            )
        )
        assertNull(
            reconcileDividendRecords(
                "sz161226", 1.5, 2.5, "not-a-date", isMoneyFund = false,
                records = listOf(record("10.0")), today = today
            )
        )
    }

    @Test
    fun `累计净值小于单位净值_判为不一致`() {
        val result = reconcileDividendRecords(
            symbol = "sz161226",
            dwjz = 2.0,
            ljjz = 1.9,
            navDate = "2026-12-05",
            isMoneyFund = false,
            records = listOf(record("0.0")),
            today = today
        )

        assertFalse(result!!.consistent)
        assertTrue(result.expectedPerShare < 0)
    }

    @Test
    fun `非法金额按 0 计入而不是让整只标的中断`() {
        val result = reconcileDividendRecords(
            symbol = "sz161226",
            dwjz = 1.5,
            ljjz = 2.5,
            navDate = "2026-12-05",
            isMoneyFund = false,
            records = listOf(record("10.0"), record("abc")),
            today = today
        )

        assertEquals(1.0, result!!.actualPerShare, 1e-9)
        assertTrue(result.consistent)
    }
}
