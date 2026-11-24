package com.example.stockdiary.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * [NumberFormatUtils.parseNumber] 的回归。
 *
 * 这条函数是三个导入源（交割单 / 银河截图 / 基金E账户）解析数量与价格的唯一入口，
 * 一旦它把非法值放出去，脏数据会一路进库。下面两组用例分别钉住两件事：
 *
 * 1. **非有限值必须被拒**：`String.toDoubleOrNull()` 认得 `Infinity` / `NaN` / `1e999`，
 *    从前它们被原样返回，`1e999` → `POSITIVE_INFINITY` 还能通过调用方的 `<= 0` 检查，
 *    于是持仓 `balance` 落成 Infinity，总资产/收益率全部污染，备份再被 `isFinite` 永久拒绝。
 * 2. **正常写法不能被改坏**：千分位、全角逗号、括号负、全角负号这些真实账单里的形态
 *    必须继续解析正确——修 Bug 不能顺手把既有口径改掉。
 */
class NumberFormatUtilsTest {

    // ========== 非有限值：一律拒绝（返回 null） ==========

    @Test
    fun `parseNumber 拒绝 Infinity`() {
        assertNull(NumberFormatUtils.parseNumber("Infinity"))
        // 大小写与前后空格也不放过（toDoubleOrNull 都认）
        assertNull(NumberFormatUtils.parseNumber("infinity"))
        assertNull(NumberFormatUtils.parseNumber(" Infinity "))
    }

    @Test
    fun `parseNumber 拒绝负无穷`() {
        assertNull(NumberFormatUtils.parseNumber("-Infinity"))
        // 括号负 + 无穷：取负之前就要挡住，否则 -Infinity 仍是 Infinity
        assertNull(NumberFormatUtils.parseNumber("(Infinity)"))
    }

    @Test
    fun `parseNumber 拒绝 NaN`() {
        assertNull(NumberFormatUtils.parseNumber("NaN"))
        assertNull(NumberFormatUtils.parseNumber("nan"))
    }

    @Test
    fun `parseNumber 拒绝超出Double范围的1e999`() {
        // toDoubleOrNull("1e999") 返回 POSITIVE_INFINITY，不是 null —— 必须在这里挡住
        assertNull(NumberFormatUtils.parseNumber("1e999"))
        assertNull(NumberFormatUtils.parseNumber("-1e999"))
        assertNull(NumberFormatUtils.parseNumber("1E400"))
    }

    // ========== 正常值：口径不能被改坏 ==========

    @Test
    fun `parseNumber 解析普通小数`() {
        assertEquals(1.5, NumberFormatUtils.parseNumber("1.5")!!, 1e-9)
        assertEquals(0.0, NumberFormatUtils.parseNumber("0")!!, 1e-9)
        assertEquals(-3.25, NumberFormatUtils.parseNumber("-3.25")!!, 1e-9)
    }

    @Test
    fun `parseNumber 去掉千分位逗号`() {
        assertEquals(1234.56, NumberFormatUtils.parseNumber("1,234.56")!!, 1e-9)
        assertEquals(1000.0, NumberFormatUtils.parseNumber("1,000")!!, 1e-9)
        // 全角逗号（部分券商导出/OCR 结果）
        assertEquals(1234.56, NumberFormatUtils.parseNumber("1，234.56")!!, 1e-9)
    }

    @Test
    fun `parseNumber 括号负与全角负号归一`() {
        assertEquals(-5.0, NumberFormatUtils.parseNumber("(5.00)")!!, 1e-9)
        assertEquals(-12.3, NumberFormatUtils.parseNumber("－12.3")!!, 1e-9)
        assertEquals(-12.3, NumberFormatUtils.parseNumber("−12.3")!!, 1e-9)
    }

    @Test
    fun `parseNumber 空串与乱码返回null`() {
        assertNull(NumberFormatUtils.parseNumber(""))
        assertNull(NumberFormatUtils.parseNumber("   "))
        assertNull(NumberFormatUtils.parseNumber("乱码一串"))
        assertNull(NumberFormatUtils.parseNumber("--"))
    }
}
