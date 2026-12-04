package com.example.stockdiary.data.repository

import com.example.stockdiary.database.AssetDao
import com.example.stockdiary.database.AssetType
import com.example.stockdiary.database.DividendDao
import com.example.stockdiary.database.TransactionDao
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [RoomSymbolRenamePort] 与 [RoomSymbolCascadeDao] 的**生产实现**直测：
 * 三张表是否都在同一个事务里被改到、以及「最后一跳」有没有打对表。
 *
 * ## 为什么这个文件必须存在
 *
 * 这里是全任务唯一「做错了用户会静默丢数据」的地方：`dividend.symbol` 与
 * `transactions.symbol` 是字符串外键，改资产 symbol 而漏改任一张表，历史分红或流水
 * 就在那一刻整段失联 —— 不报错、不崩溃，只表现为「这只标的没有历史记录」。
 *
 * 两轮 QA 变异各打穿过一层：
 * 1. 删掉 `RoomSymbolRenamePort` 里的级联调用 → 当时测试用假 store 自己实现级联，全绿。
 *    修法：把三个写操作抽成窄接口 [SymbolCascadeDao]，Port 只剩「按顺序调三次」，
 *    本文件断言**方法、参数、顺序、事务边界**。
 * 2. [RoomSymbolCascadeDao] 里的真实 DAO 委托仍零覆盖：把 `renameDividend` 改成去改
 *    transactions 表（两个方法签名完全相同，编译不报错），全量用例仍全绿。
 *    修法：它改为构造注入三个 DAO，本文件用 mockk 假 DAO 断言「dividend 走的确实是
 *    dividendDao、参数是 old→new」，两个同名方法写反立刻红。
 */
class AmbiguousSymbolRenameTest {

    /** 记录每次 DAO 调用（名字 / 参数 / 调用时的事务深度）。 */
    private class RecordingCascade : SymbolCascadeDao {
        data class Call(val name: String, val args: String, val depth: Int)

        val calls = mutableListOf<Call>()
        var depth = 0
        var throwOnDividend: Throwable? = null

        override suspend fun updateAssetSymbolAndType(
            assetId: Long,
            symbol: String,
            type: AssetType,
            updateTime: Long
        ) {
            calls += Call("asset", "$assetId|$symbol|$type", depth)
        }

        override suspend fun renameDividend(oldSymbol: String, newSymbol: String) {
            calls += Call("dividend", "$oldSymbol->$newSymbol", depth)
            throwOnDividend?.let { throw it }
        }

        override suspend fun renameTransaction(oldSymbol: String, newSymbol: String) {
            calls += Call("transaction", "$oldSymbol->$newSymbol", depth)
        }
    }

    /** 事务执行器替身：记录进入/退出，并把 [RecordingCascade.depth] 拨进拨出。 */
    private class RecordingTransaction(private val cascade: RecordingCascade) {
        val boundaries = mutableListOf<String>()

        suspend fun run(block: suspend () -> Unit) {
            boundaries += "begin"
            cascade.depth++
            try {
                block()
                boundaries += "commit"
            } catch (e: Throwable) {
                boundaries += "rollback"
                throw e
            } finally {
                cascade.depth--
            }
        }
    }

    private fun newPort(): Triple<RecordingCascade, RecordingTransaction, RoomSymbolRenamePort> {
        val cascade = RecordingCascade()
        val tx = RecordingTransaction(cascade)
        return Triple(cascade, tx, RoomSymbolRenamePort(cascade) { block -> tx.run(block) })
    }

    // ---- 最后一跳：真实 DAO 委托有没有打对表 ---------------------------------

    @Test
    fun 级联调用必须打到各自那张表的DAO_两个同名renameSymbol不得写反() = runTest {
        // dividend 与 transactions 的 renameSymbol 签名完全相同，写反了编译不报错、
        // 运行时也不报错 —— 用户只会发现分红整段没了。这里逐个钉死「打到哪张表」。
        val assetDao = mockk<AssetDao>(relaxed = true)
        val dividendDao = mockk<DividendDao>(relaxed = true)
        val transactionDao = mockk<TransactionDao>(relaxed = true)
        val cascade = RoomSymbolCascadeDao(assetDao, dividendDao, transactionDao)

        cascade.renameDividend("fund_127110", "sz127110")
        coVerify(exactly = 1) { dividendDao.renameSymbol("fund_127110", "sz127110") }
        coVerify(exactly = 0) { transactionDao.renameSymbol(any(), any()) }
        coVerify(exactly = 0) { assetDao.updateSymbolAndTypeById(any(), any(), any(), any()) }

        cascade.renameTransaction("fund_127110", "sz127110")
        coVerify(exactly = 1) { transactionDao.renameSymbol("fund_127110", "sz127110") }
        // 上一步的分红不动：两次调用的目标表互不串台
        coVerify(exactly = 1) { dividendDao.renameSymbol("fund_127110", "sz127110") }
    }

    @Test
    fun 资产行更新必须打到AssetDao的定向UPDATE_参数含id符号类型() = runTest {
        val assetDao = mockk<AssetDao>(relaxed = true)
        val dividendDao = mockk<DividendDao>(relaxed = true)
        val transactionDao = mockk<TransactionDao>(relaxed = true)
        val cascade = RoomSymbolCascadeDao(assetDao, dividendDao, transactionDao)

        cascade.updateAssetSymbolAndType(
            assetId = 7L,
            symbol = "sz127110",
            type = AssetType.STOCK,
            updateTime = 1_700_000_000_000L
        )

        // 必须是定向 UPDATE（不是 updateAsset 整行写回），否则会覆盖并发写进去的 currentPrice
        coVerify(exactly = 1) {
            assetDao.updateSymbolAndTypeById(
                id = 7L,
                symbol = "sz127110",
                type = AssetType.STOCK,
                updateTime = 1_700_000_000_000L
            )
        }
        coVerify(exactly = 0) { assetDao.updateAsset(any()) }
        coVerify(exactly = 0) { dividendDao.renameSymbol(any(), any()) }
        coVerify(exactly = 0) { transactionDao.renameSymbol(any(), any()) }
    }

    @Test
    fun 改符号时资产分红交易流水三条级联调用都在同一事务内且顺序固定() = runTest {
        val (cascade, tx, port) = newPort()

        port.renameSymbol(
            assetId = 7L,
            oldSymbol = "fund_127110",
            newSymbol = "sz127110",
            newType = AssetType.STOCK
        )

        // 三条都要被调用，参数原样透传
        assertEquals(
            listOf(
                "asset|7|sz127110|STOCK",
                "dividend|fund_127110->sz127110",
                "transaction|fund_127110->sz127110"
            ),
            cascade.calls.map { "${it.name}|${it.args}" }
        )
        // 顺序必须是 asset → dividend → transaction（先改主键行，再迁两张外键表）
        assertEquals(listOf("asset", "dividend", "transaction"), cascade.calls.map { it.name })
        // 三次调用都发生在事务内（深度 1），事务只开一次并正常提交
        assertTrue("级联必须在事务内", cascade.calls.all { it.depth == 1 })
        assertEquals(listOf("begin", "commit"), tx.boundaries)
    }

    @Test
    fun 只纠type时只更新资产行_不发两级联() = runTest {
        val (cascade, tx, port) = newPort()

        port.renameSymbol(
            assetId = 3L,
            oldSymbol = "sz127110",
            newSymbol = "sz127110",
            newType = AssetType.STOCK
        )

        // symbol 没变：分红/流水只认 symbol，改名调用纯属噪声，不能发
        assertEquals(listOf("asset|3|sz127110|STOCK"), cascade.calls.map { "${it.name}|${it.args}" })
        assertEquals(listOf("begin", "commit"), tx.boundaries)
    }

    @Test
    fun 级联过程中抛错时异常必须外抛_让调用方记ERROR且不记结论() = runTest {
        val (cascade, tx, port) = newPort()
        cascade.throwOnDividend = IllegalStateException("UNIQUE constraint failed: dividend.symbol, dividend.date")

        var thrown: Throwable? = null
        try {
            port.renameSymbol(1L, "fund_127110", "sz127110", AssetType.STOCK)
        } catch (e: Throwable) {
            thrown = e
        }

        assertTrue("事务失败必须外抛，不能吞掉", thrown is IllegalStateException)
        assertEquals("必须在失败处回滚", listOf("begin", "rollback"), tx.boundaries)
        // 分红之后的那次流水改名不该被执行（异常已经中断）
        assertFalse(cascade.calls.any { it.name == "transaction" })
    }
}
