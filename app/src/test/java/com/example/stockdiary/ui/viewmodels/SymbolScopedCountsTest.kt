package com.example.stockdiary.ui.viewmodels

import com.example.stockdiary.database.SymbolCount
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「我的」页展示口径 vs 导出口径的笔数拆分（2026-12-10 QA 回归打回的第二处）。
 *
 * 背景：换标的时不迁移历史（用户 2026-12-09 拍板），孤儿流水/分红留在库里。
 * 「我的」页笔数只数当前资产 [symbolScopedCounts] 的 scoped 值；而**导出写的是整张表**
 * （`SettingsViewModel.exportData` 用 `getAllFlow().first()` / `getAllDividendsSync()`，
 * `DataExporter` 直接按 list.size 落 CSV），所以导出对话框必须用 total 值。
 *
 * 这两个数字混用的两个真实后果（本用例钉住）：
 * ① 对话框显示「交易 2 笔」，导出出来的 CSV 却是 3 行；
 * ② 记录只剩孤儿时 scoped==0 → 导出对话框里「交易对账单」选项直接消失，
 *    但数据仍在库里、备份也带得出来，用户没有任何入口导出它。
 */
class SymbolScopedCountsTest {

    @Test
    fun `混合场景_scoped 只数当前资产_total 是整张表`() {
        val counts = symbolScopedCounts(
            countsBySymbol = listOf(
                SymbolCount("sz127110", 1),
                SymbolCount("fund_110022", 1),
                SymbolCount("OLD_SYMBOL", 1)
            ),
            currentSymbols = setOf("sz127110", "fund_110022")
        )
        assertEquals("「我的」页口径：孤儿不计", 2, counts.scoped)
        assertEquals("导出口径：整张表（含孤儿）", 3, counts.total)
    }

    @Test
    fun `只剩孤儿时_scoped 为0 但 total 必须大于0_否则导出选项会消失`() {
        val counts = symbolScopedCounts(
            countsBySymbol = listOf(SymbolCount("OLD_SYMBOL", 1), SymbolCount("OLD_SYMBOL_2", 1)),
            currentSymbols = emptySet()
        )
        assertEquals(0, counts.scoped)
        assertEquals("导出对话框靠 total 决定选项是否出现，它绝不能是 0", 2, counts.total)
        assertTrue("两个口径必须能分出差异，否则这条拆分没有意义", counts.total > counts.scoped)
    }

    @Test
    fun `没有孤儿时两个口径相等_不引入无谓的数字差`() {
        val counts = symbolScopedCounts(
            countsBySymbol = listOf(SymbolCount("sh600519", 2), SymbolCount("sz000001", 3)),
            currentSymbols = setOf("sh600519", "sz000001")
        )
        assertEquals(5, counts.scoped)
        assertEquals(5, counts.total)
    }

    @Test
    fun `空表两个口径都是0`() {
        val counts = symbolScopedCounts(countsBySymbol = emptyList(), currentSymbols = setOf("sh600519"))
        assertEquals(0, counts.scoped)
        assertEquals(0, counts.total)
    }
}
