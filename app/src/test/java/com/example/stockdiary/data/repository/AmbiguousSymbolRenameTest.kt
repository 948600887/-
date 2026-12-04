package com.example.stockdiary.data.repository

import com.example.stockdiary.database.Asset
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
import java.io.File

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
 *
 * ## 第三层（复审第 1 / 2 条）：判定与落库之间的并发窗口
 *
 * 判定读的是轮次开始时的内存快照，与写库之间没有锁。本文件后半部分钉死事务内的两道复查：
 * 资产行被改过（条件更新 0 行）→ 一行不写；目标符号被并发占用 → 一行不写。
 * 另外用纯函数用例钉死「源 symbol 被别的资产共用 → 放弃改名」。
 */
class AmbiguousSymbolRenameTest {

    /** 记录每次 DAO 调用（名字 / 参数 / 调用时的事务深度）。 */
    private class RecordingCascade : SymbolCascadeDao {
        data class Call(val name: String, val args: String, val depth: Int)

        val calls = mutableListOf<Call>()
        var depth = 0
        var throwOnDividend: Throwable? = null

        /** 条件更新命中几行。0 = 资产在判定之后被改过。 */
        var updatedRows: Int = 1

        /** 事务内复查「目标 symbol 已有几条别的资产」。> 0 = 用户刚新增了一条同 symbol。 */
        var assetsWithTargetSymbol: Int = 0

        override suspend fun updateAssetSymbolAndType(
            assetId: Long,
            oldSymbol: String,
            symbol: String,
            type: AssetType,
            updateTime: Long
        ): Int {
            calls += Call("asset", "$assetId|$oldSymbol->$symbol|$type", depth)
            return updatedRows
        }

        override suspend fun countAssetsWithSymbol(symbol: String, excludeAssetId: Long): Int {
            calls += Call("count", "$symbol|exclude=$excludeAssetId", depth)
            return assetsWithTargetSymbol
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

    private fun asset(
        id: Long,
        symbol: String,
        type: AssetType = AssetType.STOCK,
        account: String = "默认"
    ) = Asset(
        id = id,
        name = symbol,
        type = type,
        symbol = symbol,
        account = account,
        balance = 1.0
    )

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
        coVerify(exactly = 0) { assetDao.updateSymbolAndTypeByIdIfUnchanged(any(), any(), any(), any(), any()) }

        cascade.renameTransaction("fund_127110", "sz127110")
        coVerify(exactly = 1) { transactionDao.renameSymbol("fund_127110", "sz127110") }
        // 上一步的分红不动：两次调用的目标表互不串台
        coVerify(exactly = 1) { dividendDao.renameSymbol("fund_127110", "sz127110") }
    }

    @Test
    fun 资产行更新必须打到AssetDao的带旧值条件定向UPDATE_参数含id新旧符号类型() = runTest {
        val assetDao = mockk<AssetDao>(relaxed = true)
        val dividendDao = mockk<DividendDao>(relaxed = true)
        val transactionDao = mockk<TransactionDao>(relaxed = true)
        val cascade = RoomSymbolCascadeDao(assetDao, dividendDao, transactionDao)

        val rows = cascade.updateAssetSymbolAndType(
            assetId = 7L,
            oldSymbol = "fund_127110",
            symbol = "sz127110",
            type = AssetType.STOCK,
            updateTime = 1_700_000_000_000L
        )

        // 必须是带 `AND symbol = :oldSymbol` 的定向 UPDATE（不是 updateAsset 整行写回，
        // 也不是无条件按 id 更新）：前者会覆盖并发写进去的 currentPrice，后者会覆盖用户编辑
        coVerify(exactly = 1) {
            assetDao.updateSymbolAndTypeByIdIfUnchanged(
                id = 7L,
                oldSymbol = "fund_127110",
                symbol = "sz127110",
                type = AssetType.STOCK,
                updateTime = 1_700_000_000_000L
            )
        }
        // 受影响行数必须原样透传（调用方靠它判断「资产已被改过」）
        assertEquals("relaxed mockk 返回 0 时必须透传 0", 0, rows)
        coVerify(exactly = 0) { assetDao.updateAsset(any()) }
        coVerify(exactly = 0) { dividendDao.renameSymbol(any(), any()) }
        coVerify(exactly = 0) { transactionDao.renameSymbol(any(), any()) }
    }

    @Test
    fun 目标符号占用复查必须打到AssetDao且排除当前资产() = runTest {
        val assetDao = mockk<AssetDao>(relaxed = true)
        val cascade = RoomSymbolCascadeDao(assetDao, mockk(relaxed = true), mockk(relaxed = true))

        cascade.countAssetsWithSymbol("sz127110", 7L)

        coVerify(exactly = 1) { assetDao.countAssetsBySymbolExcludingId("sz127110", 7L) }
    }

    @Test
    fun 改符号时资产分红交易流水三条级联调用都在同一事务内且顺序固定() = runTest {
        val (cascade, tx, port) = newPort()

        val result = port.renameSymbol(
            assetId = 7L,
            oldSymbol = "fund_127110",
            newSymbol = "sz127110",
            newType = AssetType.STOCK
        )

        assertEquals(RenameApplyResult.APPLIED, result)
        // 三条都要被调用，参数原样透传（旧 symbol 也透传给条件更新）
        assertEquals(
            listOf(
                "count|sz127110|exclude=7",
                "asset|7|fund_127110->sz127110|STOCK",
                "dividend|fund_127110->sz127110",
                "transaction|fund_127110->sz127110"
            ),
            cascade.calls.map { "${it.name}|${it.args}" }
        )
        // 写操作顺序必须是 asset → dividend → transaction（先改主键行，再迁两张外键表）
        assertEquals(
            listOf("count", "asset", "dividend", "transaction"),
            cascade.calls.map { it.name }
        )
        // 全部调用都发生在事务内（深度 1），事务只开一次并正常提交
        assertTrue("级联必须在事务内", cascade.calls.all { it.depth == 1 })
        assertEquals(listOf("begin", "commit"), tx.boundaries)
    }

    @Test
    fun 只纠type时只更新资产行_不发两级联也不查目标符号() = runTest {
        val (cascade, tx, port) = newPort()

        val result = port.renameSymbol(
            assetId = 3L,
            oldSymbol = "sz127110",
            newSymbol = "sz127110",
            newType = AssetType.STOCK
        )

        assertEquals(RenameApplyResult.APPLIED, result)
        // symbol 没变：分红/流水只认 symbol，改名调用纯属噪声，不能发；
        // 目标符号就是自己，不需要复查占用
        assertEquals(listOf("asset|3|sz127110->sz127110|STOCK"), cascade.calls.map { "${it.name}|${it.args}" })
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

    // ---- 复审第 1 条：判定与落库之间的并发窗口 -------------------------------

    @Test
    fun 资产已被用户改过时条件更新命中0行_放弃且三张表一行都不迁() = runTest {
        val (cascade, tx, port) = newPort()
        // 模拟：checkSymbolRename 通过之后，用户到编辑页把这条资产的 symbol/type 改掉了
        cascade.updatedRows = 0

        val result = port.renameSymbol(
            assetId = 7L,
            oldSymbol = "fund_127110",
            newSymbol = "sz127110",
            newType = AssetType.STOCK
        )

        assertEquals("命中 0 行必须明确回报放弃原因", RenameApplyResult.ASSET_CHANGED, result)
        // 关键：不做三表级联 —— 按旧 symbol 整表迁移会把另一条记录的历史也搬走
        assertFalse("资产已被改过时不许迁分红", cascade.calls.any { it.name == "dividend" })
        assertFalse("资产已被改过时不许迁流水", cascade.calls.any { it.name == "transaction" })
        assertEquals("资产更新只发了一次（返回 0 行的那次）", 1, cascade.calls.count { it.name == "asset" })
        // 事务正常结束（没有写入需要回滚），调用方据 ASSET_CHANGED 记结论
        assertEquals(listOf("begin", "commit"), tx.boundaries)
    }

    @Test
    fun 目标符号在判定之后被新增_事务内复查放弃且一行都不写() = runTest {
        val (cascade, tx, port) = newPort()
        // 模拟：checkSymbolRename 用的轮次快照里没有这条，但用户刚刚新增了一条同 symbol 的资产
        cascade.assetsWithTargetSymbol = 1

        val result = port.renameSymbol(
            assetId = 7L,
            oldSymbol = "fund_127110",
            newSymbol = "sz127110",
            newType = AssetType.STOCK
        )

        assertEquals(RenameApplyResult.TARGET_TAKEN, result)
        // 资产行一次都不许改：否则库里会出现两行同 symbol（快照聚合会把持仓算错）
        assertFalse("目标被占时连资产行都不许写", cascade.calls.any { it.name == "asset" })
        assertFalse(cascade.calls.any { it.name == "dividend" })
        assertFalse(cascade.calls.any { it.name == "transaction" })
        assertEquals(listOf("begin", "commit"), tx.boundaries)
    }

    // ---- 复审第 2 条：源 symbol 被多账户共用 → 放弃改名（纯函数） -------------

    @Test
    fun 源符号被另一账户的资产共用时判定为放弃_分红流水无法区分归属() {
        val assets = listOf(
            asset(1L, "sz127110", account = "A 账户"),
            asset(2L, "sz127110", account = "B 账户")
        )

        val verdict = checkSymbolRename(
            assets = assets,
            assetId = 1L,
            oldSymbol = "sz127110",
            newSymbol = "fund_127110",
            oldDividendDates = setOf("2026-01-05"),
            newDividendDates = emptySet()
        )

        assertEquals(
            "同 symbol 多账户必须放弃：dividend/transactions 没有 account 列，整表迁移会把另一账户搬走",
            RenameVerdict.SymbolShared(sharedWith = listOf(2L)),
            verdict
        )
    }

    @Test
    fun 独占符号且目标未被占用时判定为允许() {
        val assets = listOf(asset(1L, "sz127110", account = "A 账户"))

        val verdict = checkSymbolRename(
            assets = assets,
            assetId = 1L,
            oldSymbol = "sz127110",
            newSymbol = "fund_127110",
            oldDividendDates = setOf("2026-01-05"),
            newDividendDates = setOf("2026-06-20")
        )

        assertEquals(RenameVerdict.Allowed, verdict)
    }

    @Test
    fun 只纠type时不受源符号共用影响_因为根本没有整表迁移() {
        val assets = listOf(
            asset(1L, "sz127110", account = "A 账户"),
            asset(2L, "sz127110", account = "B 账户")
        )

        val verdict = checkSymbolRename(
            assets = assets,
            assetId = 1L,
            oldSymbol = "sz127110",
            newSymbol = "sz127110",
            oldDividendDates = emptySet(),
            newDividendDates = emptySet()
        )

        assertEquals("symbol 没变就没有迁移动作，共不共用都该允许", RenameVerdict.Allowed, verdict)
    }

    @Test
    fun 目标符号被占仍然判为SymbolTaken_新分支没有打乱原有判定() {
        val assets = listOf(
            asset(1L, "fund_127110", account = "A 账户"),
            asset(2L, "sz127110", account = "A 账户")
        )

        val verdict = checkSymbolRename(
            assets = assets,
            assetId = 1L,
            oldSymbol = "fund_127110",
            newSymbol = "sz127110",
            oldDividendDates = emptySet(),
            newDividendDates = emptySet()
        )

        assertEquals(RenameVerdict.SymbolTaken(takenBy = listOf(2L)), verdict)
    }

    // ---- AssetDao 的 SQL 文本（JVM 单测跑不了真 Room，只能钉 SQL 本身） --------

    @Test
    fun 探测写入口的两条SQL必须带判定条件_去掉就会覆盖用户编辑或写出重复symbol() {
        // 为什么用读源码而不是真 Room：本项目没有 adb / Robolectric（见
        // `tools/check_invariants.py` 的 A7），DAO 的 @Query 文本在 JVM 单测里执行不到。
        // 上面的假 DAO 是按这两条 SQL 的语义手写的，所以「假 DAO 有条件」并不等于
        // 「真 SQL 有条件」—— SQL 掉了条件，运行时用例照样全绿，是真正的假绿。
        // 这个项目已有同类做法（`StartupRepairOrderTest` 读源码钉接线）。
        val source = File("src/main/java/com/example/stockdiary/database/AssetDao.kt").readText()
        val normalized = source.replace(Regex("\\s+"), " ")

        assertTrue(
            "资产行更新必须带 `AND symbol = :oldSymbol`：" +
                "去掉就会按旧快照覆盖用户的编辑，再按旧 symbol 整表迁移历史",
            normalized.contains("WHERE id = :id AND symbol = :oldSymbol")
        )
        assertTrue(
            "目标符号复查必须排除当前资产（`id != :excludeId`）：" +
                "否则会把自己算成占用，任何改名都改不成",
            normalized.contains("WHERE symbol = :symbol AND id != :excludeId")
        )
    }
}
