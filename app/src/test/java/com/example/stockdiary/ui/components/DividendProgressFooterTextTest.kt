package com.example.stockdiary.ui.components

import com.example.stockdiary.data.dividend.DividendProgressCalculator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * 收息进度卡片底部文案回归（截图问题：已全部到账却显示「超额 ¥-0.00（请检查分红数据）」）。
 */
class DividendProgressFooterTextTest {

    private fun progress(received: Double, projected: Double) = DividendProgressCalculator.Progress(
        yearReceived = received,
        yearProjected = projected,
        receivedCount = 1,
        nextPayout = null,
        monthly = (1..12).map { DividendProgressCalculator.MonthCash(it, 0.0, 0.0) }
    )

    @Test
    fun `未全部到账时显示完成百分比与剩余金额`() {
        assertEquals("已完成 60.0%，还剩 ¥200.00", dividendProgressFooterText(progress(300.0, 500.0)))
    }

    @Test
    fun `恰好全部到账不显示超额也不提示检查数据`() {
        val text = dividendProgressFooterText(progress(500.0, 500.0))
        assertEquals("今年预计已全部到账", text)
        assertFalse(text.contains("超额"))
        assertFalse(text.contains("检查"))
    }

    @Test
    fun `差不到半分视为全部到账_不出现负零超额`() {
        // 截图实证：已除息与预计都显示 3882.58，但差值 -0.003 落进旧 else 分支 → 超额 ¥-0.00
        val text = dividendProgressFooterText(progress(3882.577, 3882.580))
        assertEquals("今年预计已全部到账", text)
        assertFalse(text.contains("-0.00"))
        assertFalse(text.contains("超额"))
    }

    @Test
    fun `真正超额时才提示检查分红数据且金额为正`() {
        assertEquals(
            "今年预计已全部到账，超额 ¥0.01（请检查分红数据）",
            dividendProgressFooterText(progress(500.01, 500.0))
        )
    }

    @Test
    fun `超额在半分以内不误报`() {
        assertEquals("今年预计已全部到账", dividendProgressFooterText(progress(500.004, 500.0)))
    }
}
