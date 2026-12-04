package com.example.stockdiary.ui.viewmodels

import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「解析出 0 条」三种成因的文案回归。
 *
 * ## 为什么要专门钉文案
 *
 * 用户看到的只有这一句话。原先三种成因（版式不符 / 图糊 / 图被裁）共用一句
 * 「没从这张图里读到持仓」，用户拿不到任何可执行的下一步——不知道是该重截、
 * 该改用导出文件、还是该怀疑自己截错了页面。
 *
 * 更糟的是**这个函数纯拼字符串、不碰 Android**，所以它是 JVM 可测的：
 * 改文案时若手滑把某个分支删掉，这里会红，而不是等到真机上用户来报。
 *
 * 走 [HoldingSnapshotViewModel.zeroHoldingMessage] 而不是构造整个 ViewModel：
 * 后者要 Context / 协程调度，测出来的东西跟文案无关。
 */
class HoldingSnapshotZeroMessageTest {

    // ---------- 成因一：一个表头都没认出 → 版式不符或图糊 ----------

    @Test
    fun 零条且零处没读懂_提示版式不符或图片太糊() {
        val msg = HoldingSnapshotViewModel.zeroHoldingMessage(
            HoldingSnapshotViewModel.Source.FUND_EXPORT,
            incompleteCount = 0
        )
        assertTrue("要说清是「没找到持仓表格」", msg.contains("没找到持仓表格"))
        assertTrue("要给出两个可能：不是这个页面 / 图片太糊", msg.contains("图片太糊"))
        assertTrue("基金这条路要引导改用导出文件", msg.contains("建议改用导出文件（更完整）"))
        assertTrue("导出明细的位置要写清楚", msg.contains("公募基金查询"))
    }

    // ---------- 成因二：认出了表头但读不全 → 被裁或分辨率低 ----------

    @Test
    fun 零条但有没读懂的行_提示读不全并给出行数() {
        val msg = HoldingSnapshotViewModel.zeroHoldingMessage(
            HoldingSnapshotViewModel.Source.FUND_EXPORT,
            incompleteCount = 7
        )
        assertTrue("要说「认出了表格」", msg.contains("认出了表格但读不全"))
        assertTrue("行数要带出来，用户才知道差多少", msg.contains("7 行"))
        assertTrue(msg.contains("分辨率过低") || msg.contains("被裁"))
        assertTrue(msg.contains("建议改用导出文件（更完整）"))
    }

    @Test
    fun 两种成因的文案必须不同() {
        // 防「改了分支但其实两条路返回同一句话」这种假修复
        val notFound = HoldingSnapshotViewModel.zeroHoldingMessage(
            HoldingSnapshotViewModel.Source.FUND_EXPORT, incompleteCount = 0
        )
        val unreadable = HoldingSnapshotViewModel.zeroHoldingMessage(
            HoldingSnapshotViewModel.Source.FUND_EXPORT, incompleteCount = 3
        )
        assertTrue(notFound != unreadable)
        assertTrue(!notFound.contains("认出了表格"))
        assertTrue(!unreadable.contains("没找到持仓表格"))
    }

    // ---------- 一码通那条路的措辞 ----------

    @Test
    fun 一码通来源不能提基金E账户与导出文件() {
        val msg = HoldingSnapshotViewModel.zeroHoldingMessage(
            HoldingSnapshotViewModel.Source.STOCK_SNAPSHOT,
            incompleteCount = 0
        )
        assertTrue(msg.contains("一码通"))
        assertTrue("一码通没有导出文件这条路，别乱指路", !msg.contains("导出文件"))
        assertTrue(msg.contains("重新截图"))
    }

    @Test
    fun 两种来源都要给排障出口() {
        HoldingSnapshotViewModel.Source.entries.forEach { source ->
            val msg = HoldingSnapshotViewModel.zeroHoldingMessage(source, incompleteCount = 0)
            assertTrue(
                "$source 的文案丢了「查看识别原文」这个排障出口",
                msg.contains("查看识别原文")
            )
        }
    }
}
