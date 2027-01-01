package com.example.stockdiary.ui.dialogs

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PositionInputValidationTest {

    private fun errors(
        action: PositionAction = PositionAction.ADD,
        amount: String = "100",
        currentBalance: Double = 1000.0,
        label: String = "买卖数量"
    ) = validatePositionInput(action, amount, currentBalance, label)

    // ---------- 合法输入 ----------

    @Test
    fun 加仓数量合法时没有任何错误() {
        val e = errors()
        assertTrue(e.isValid)
        assertNull(e.summary)
        assertNull(e.firstField)
    }

    @Test
    fun 加仓数量可以等于当前持仓_不受减仓限制约束() {
        assertTrue(errors(action = PositionAction.ADD, amount = "1000").isValid)
    }

    @Test
    fun 减仓数量小于持仓是合法的() {
        assertTrue(errors(action = PositionAction.REDUCE, amount = "999").isValid)
    }

    // ---------- 数量字段（B 后不再有成交单价字段） ----------

    @Test
    fun 数量不是数字时报错在数量字段上() {
        val e = errors(amount = "abc")
        assertFalse(e.isValid)
        assertEquals("买卖数量", e.amount?.label)
        assertEquals("请输入有效数字", e.amount?.message)
        assertEquals("amount", e.firstField)
        assertEquals("请检查：买卖数量", e.summary)
    }

    @Test
    fun 数量为零或负数报错() {
        assertEquals("必须大于 0", errors(amount = "0").amount?.message)
        assertEquals("必须大于 0", errors(amount = "-5").amount?.message)
    }

    // ---------- 减仓边界 ----------

    @Test
    fun 减仓数量超过持仓报错() {
        val e = errors(action = PositionAction.REDUCE, amount = "1001", currentBalance = 1000.0)
        assertFalse(e.isValid)
        // 提示里带具体持仓数，整数不拖小数点
        assertEquals("减仓数量不能超过持仓 1000", e.amount?.message)
    }

    @Test
    fun 减仓数量等于持仓报错_因为那等于删除资产() {
        val e = errors(action = PositionAction.REDUCE, amount = "1000", currentBalance = 1000.0)
        assertFalse(e.isValid)
        assertEquals("会清空该持仓（等于删除资产），若要清仓请用删除", e.amount?.message)
    }

    @Test
    fun 持仓为小数时提示不拖多余的零() {
        val e = errors(action = PositionAction.REDUCE, amount = "1", currentBalance = 0.5)
        assertEquals("减仓数量不能超过持仓 0.5", e.amount?.message)
    }

    @Test
    fun 提示里的数量叫法跟随资产类型() {
        assertEquals("买卖份额", errors(label = "买卖份额", amount = "x").amount?.label)
    }
}
