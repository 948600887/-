package com.example.stockdiary.data.repository

import com.example.stockdiary.database.AssetType
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [RoomSymbolRenamePort] 的**生产实现**直测：三张表是否都在同一个事务里被改到。
 *
 * ## 为什么这个文件必须存在
 *
 * 这里是全任务唯一「做错了用户会静默丢数据」的地方：`dividend.symbol` 与
 * `transactions.symbol` 是字符串外键，改资产 symbol 而漏改任一张表，历史分红或流水
 * 就在那一刻整段失联 —— 不报错、不崩溃，只表现为「这只标的没有历史记录」。
 *
 * QA 的变异验证曾经打穿过它：删掉 `renameDividend` 那行，2126 个用例全绿。
 * 根因是当时的测试用假 store 自己实现了一份级联。修法是把三个 DAO 写操作抽成窄接口
 * [SymbolCascadeDao]，让生产实现只剩「按顺序调三次」这点逻辑，可以被记录型假实现
 * 逐条断言：**方法、参数、顺序、事务边界**。删掉任一行都会让本文件与
 * `AmbiguousSymbolProbeRunTest` 同时变红。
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
