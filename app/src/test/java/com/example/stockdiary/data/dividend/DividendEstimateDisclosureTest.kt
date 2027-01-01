package com.example.stockdiary.data.dividend

import com.example.stockdiary.data.export.CsvContent
import com.example.stockdiary.data.export.dividendCnyTotalLabel
import com.example.stockdiary.data.export.statementDividendCnyTotalLabel
import com.example.stockdiary.data.sync.dividendNotificationMessage
import com.example.stockdiary.database.Asset
import com.example.stockdiary.database.AssetType
import com.example.stockdiary.database.Dividend
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 估算口径标注回归：措辞统一为「按当前持仓估算」，出现在汇总区/标题行/通知/导出合计列名，
 * 且不逐行重复堆标注。
 */
class DividendEstimateDisclosureTest {

    private val stock = Asset(
        name = "长江电力", type = AssetType.STOCK, symbol = "600900", account = "默认",
        balance = 1000.0, currency = "CNY"
    )

    @Test
    fun `标题与卡片说明使用统一措辞`() {
        val title = titleWithEstimateDisclosure("今年收息进度")
        assertEquals("今年收息进度（按当前持仓估算）", title)
        assertTrue(title.contains(ESTIMATED_BY_CURRENT_HOLDINGS))

        val note = estimateDisclosureNote("年度/月均分红")
        assertEquals("年度/月均分红按当前持仓估算", note)
        assertTrue(note.contains(ESTIMATED_BY_CURRENT_HOLDINGS))
    }

    @Test
    fun `分红导出_合计列名带估算口径_逐行数据不重复标注`() {
        val text = CsvContent.dividends(
            listOf(
                Dividend(symbol = "600900", name = "长江电力", amount = 10.0, date = "2026-06-01"),
                Dividend(symbol = "600900", name = "长江电力", amount = 2.5, date = "2026-07-01")
            ),
            listOf(stock)
        )
        val lines = text.lines().filter { it.isNotBlank() }
        val summaryLine = lines.single { it.startsWith(dividendCnyTotalLabel()) }
        assertTrue(summaryLine.contains(ESTIMATED_BY_CURRENT_HOLDINGS))

        // 逐行数据行（以代码开头）不应带估算标注，只在汇总行出现一次
        val dataLines = lines.filter { it.startsWith("600900,") }
        assertEquals(2, dataLines.size)
        dataLines.forEach { line ->
            assertFalse("逐行数据不应重复标注: $line", line.contains(ESTIMATED_BY_CURRENT_HOLDINGS))
        }
        assertEquals(1, lines.count { it.contains(ESTIMATED_BY_CURRENT_HOLDINGS) })
    }

    @Test
    fun `综合对账单_分红合计行带估算口径`() {
        val text = CsvContent.statement(
            assets = listOf(stock),
            transactions = emptyList(),
            snapshots = emptyList(),
            dividends = listOf(
                Dividend(symbol = "600900", name = "长江电力", amount = 10.0, date = "2026-06-01")
            )
        )
        assertTrue(statementDividendCnyTotalLabel().contains(ESTIMATED_BY_CURRENT_HOLDINGS))
        assertTrue(text.contains(statementDividendCnyTotalLabel()))
        // 分红数据行本身不逐行标注
        val dividendRow = text.lines().first { it.startsWith("分红,") }
        assertFalse(dividendRow.contains(ESTIMATED_BY_CURRENT_HOLDINGS))
    }

    @Test
    fun `分红通知正文带估算口径且只标一次`() {
        val message = dividendNotificationMessage("长江电力", 1234.5)
        assertTrue(message.contains(ESTIMATED_BY_CURRENT_HOLDINGS))
        assertEquals(1, Regex(Regex.escape(ESTIMATED_BY_CURRENT_HOLDINGS)).findAll(message).count())
    }
}
