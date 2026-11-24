package com.example.stockdiary.ui.viewmodels

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 币安「拉回来一条持仓都没有」的提示文案。
 *
 * 钉住的是一条**用户会被误导**的分叉：空列表既可能是账户真空，也可能是
 * 「有响应但每行都解析失败」。从前两种情况都说「账户里没有可导入的持仓」，
 * 用户会去币安账户页里翻钱，而真因在解析。
 */
class BinanceEmptyResultErrorTest {

    @Test
    fun `全行解析失败时提示解析失败并指向诊断日志`() {
        val msg = binanceEmptyResultError(skippedRows = 3, earnWarning = null, loanWarning = null)

        assertTrue("必须点明解析失败，实际：$msg", msg.contains("解析失败"))
        assertTrue("必须给出跳过行数，实际：$msg", msg.contains("3"))
        // 用户能做的两件事：重试 / 导出诊断日志（日志里已逐行记了警告）
        assertTrue("必须给出重试或导日志的出路，实际：$msg", msg.contains("重试"))
        assertTrue("必须指向诊断日志入口，实际：$msg", msg.contains("诊断日志"))
        // 绝不能再说「没有可导入的持仓」——那会把用户引去查币安账户
        assertFalse(
            "解析失败时不能说「没有可导入的持仓」，实际：$msg",
            msg.contains("没有可导入的持仓")
        )
    }

    @Test
    fun `账户真的为空时仍说没有可导入的持仓`() {
        val msg = binanceEmptyResultError(skippedRows = 0, earnWarning = null, loanWarning = null)

        assertEquals("账户里没有可导入的持仓。可能账户为空或只剩dust零头。", msg)
        assertFalse("没有跳过行时不能提解析失败，实际：$msg", msg.contains("解析失败"))
    }

    @Test
    fun `理财与借币的降级警告两种情况都要带上`() {
        // 现货为空而钱都在 Earn 里是最常见的误判场景，两种文案都必须点明
        val earn = "理财持仓没拉全（API Key 未开通权限），账户里的钱可能有一部分在 Earn 里。"
        val loan = "借币负债没拉到，净资产可能偏高。"

        val empty = binanceEmptyResultError(0, earnWarning = earn, loanWarning = loan)
        assertTrue(empty.contains(earn))
        assertTrue(empty.contains(loan))

        val parseFailed = binanceEmptyResultError(2, earnWarning = earn, loanWarning = loan)
        assertTrue(parseFailed.contains(earn))
        assertTrue(parseFailed.contains(loan))
        assertTrue(parseFailed.contains("解析失败"))
    }

    @Test
    fun `跳过行数为负这种脏输入按没有跳过处理`() {
        // 计数来自 parseBalancesPage 的自增，理论不会是负数；这里只是保证提示不会因此变成
        // 「解析失败（-1 行）」这种明显错乱的文案
        val msg = binanceEmptyResultError(skippedRows = -1, earnWarning = null, loanWarning = null)
        assertTrue(msg.startsWith("账户里没有可导入的持仓。"))
    }

    // ---------- 预览页：列表非空、但部分行被跳过 ----------

    @Test
    fun `预览页有跳过行时给出跳过提示`() {
        // items 非空时从前完全没有提示，用户会以为预览就是全部持仓
        val msg = binanceSkippedRowsWarning(skippedRows = 4)

        assertNotNull(msg)
        assertTrue("必须给出跳过行数，实际：$msg", msg!!.contains("4"))
        assertTrue("必须说明已跳过，实际：$msg", msg.contains("跳过"))
        assertTrue("必须说明这些仓位不会导入，实际：$msg", msg.contains("不会"))
    }

    @Test
    fun `预览页没有跳过行时不出提示`() {
        assertNull(binanceSkippedRowsWarning(skippedRows = 0))
        assertNull(binanceSkippedRowsWarning(skippedRows = -1))
    }
}
