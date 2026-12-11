package com.example.stockdiary.data.backup

import com.example.stockdiary.database.Asset
import com.example.stockdiary.database.AssetDao
import com.example.stockdiary.database.AssetSnapshot
import com.example.stockdiary.database.AssetSnapshotDetail
import com.example.stockdiary.database.AssetType
import com.example.stockdiary.database.Dividend
import com.example.stockdiary.database.DividendDao
import com.example.stockdiary.database.FundNavCache
import com.example.stockdiary.database.FundNavCacheDao
import com.example.stockdiary.database.SnapshotDao
import com.example.stockdiary.database.StockBasic
import com.example.stockdiary.database.StockBasicDao
import com.example.stockdiary.database.StockDatabase
import com.example.stockdiary.database.Transaction
import com.example.stockdiary.database.TransactionDao
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.unmockkAll
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * `BackupManager.restore` 的**破坏性守卫**回归（体检第 4 条）。
 *
 * ## 为什么必须有这一组
 *
 * [BackupManager.restore] 是全仓**唯一会整库清空**的功能：单事务内先 `deleteAll` 7 张表、
 * 再逐表写回。写错一个 DAO、把某一步挪到清表之前、或者让版本校验漏进事务里，
 * 代价都是用户账目被清掉，而**功能面上一切正常**——恢复完弹「恢复成功」。
 *
 * ## 与既有 [BackupCodecTest] 的分工（不要重复造，也不要以为已经够了）
 *
 * `BackupCodecTest` 里已有 5 例 `恢复契约_*`，覆盖了「14 步的精确顺序」「版本过高不写表」
 * 「事务内抛错外传」「幂等」。本类**不重抄**那些，只补三处它没钉住的口子：
 *
 * 1. **版本过高时连事务都不许开**。既有用例只断言「DAO 一次没被调」，而把
 *    `payload.formatVersion` 校验从 `withTransaction` **之前**挪到**之内**，
 *    DAO 调用数仍然全是 0（异常在第一步就抛出）——但事务已经开了。本类用
 *    `verify(exactly = 0) { db.beginTransaction() }` 把这条边界钉死。
 * 2. **7 张表全覆盖**。既有用例的零调用断言只点了 4 个 DAO 的 6 个方法，
 *    `transactionDao.deleteAllTransactions()` / `dividendDao.deleteAll()` /
 *    `stockBasicDao.clearAll()` 漏在外面。本类逐个断言 7 个 `deleteAll*` 各恰好 1 次。
 * 3. **`SnapshotDao` 那两个清表方法签名完全相同**（都是 `suspend fun ()`），
 *    是全仓**唯一**一处类型系统挡不住的对调：把 `deleteAllSnapshotDetails()` 写成
 *    `deleteAllSnapshots()` 能编译、能跑，结果是明细表没清、快照表清了两次。
 *    其余 6 张表的方法名/参数类型互不相同，写错**编译不过**——这条不是靠断言，
 *    是靠本类 7 个假 DAO 各自是**不同类型**的 `mockk<...>` 声明出来的。
 *
 * ## 手法
 *
 * 沿用 [com.example.stockdiary.data.BrokerageImportServiceTest] /
 * [com.example.stockdiary.data.repository.RenameHistoryGuardTest] 验证过的做法：
 * `mockk<StockDatabase>(relaxed = true)` + 把 `transactionExecutor` 指到
 * `Dispatchers.Unconfined`，让 room-ktx 的 `withTransaction` 在 JVM 上同步执行，
 * 再用「调用日志」记录事务内每一步的真实先后。
 *
 * ## 测不到的边界（如实说明）
 *
 * JVM 单测里 `StockDatabase` 是 mock，**没有真的 SQLite 事务**，所以
 * 「异常后前 N-1 张表真的回滚了」这件事**验不了**。本类只能验「异常向外抛、
 * 后续表不再写、`setTransactionSuccessful()` 不被调用」——这三条是可执行的近似，
 * 真回滚语义由 Room 保证（`BackupManager` 的 KDoc 已写明）。真机/仪器测试才能验回滚。
 */
class BackupManagerRestoreGuardTest {

    // 7 个**互不相同类型**的假 DAO：类型即约束。
    // 若在 BackupManager 里把 snapshotDao 与 transactionDao 的委托对调，
    // `transactionDao.deleteAllSnapshots()` 根本不存在、`insertAll(payload.snapshots)`
    // 也过不了类型检查 —— 编译期就红，比任何运行时断言都强。
    private lateinit var db: StockDatabase
    private lateinit var assetDao: AssetDao
    private lateinit var snapshotDao: SnapshotDao
    private lateinit var dividendDao: DividendDao
    private lateinit var transactionDao: TransactionDao
    private lateinit var stockBasicDao: StockBasicDao
    private lateinit var fundNavCacheDao: FundNavCacheDao

    private lateinit var manager: BackupManager

    /** 事务内每一步的真实调用顺序（由假 DAO 的 answers 追加）。 */
    private lateinit var calls: MutableList<String>

    @Before
    fun setUp() {
        db = mockk(relaxed = true)
        assetDao = mockk(relaxed = true)
        snapshotDao = mockk(relaxed = true)
        dividendDao = mockk(relaxed = true)
        transactionDao = mockk(relaxed = true)
        stockBasicDao = mockk(relaxed = true)
        fundNavCacheDao = mockk(relaxed = true)
        calls = mutableListOf()

        every { db.assetDao() } returns assetDao
        every { db.snapshotDao() } returns snapshotDao
        every { db.dividendDao() } returns dividendDao
        every { db.transactionDao() } returns transactionDao
        every { db.stockBasicDao() } returns stockBasicDao
        every { db.fundNavCacheDao() } returns fundNavCacheDao
        // 让 withTransaction 的区块在 JVM 上同步执行（项目内已验证的手法）
        every { db.transactionExecutor } returns Dispatchers.Unconfined.asExecutor()

        // 7 个清表
        coEvery { assetDao.deleteAllAssets() } answers { calls.add(CLEAR_ASSETS); Unit }
        coEvery { snapshotDao.deleteAllSnapshots() } answers { calls.add(CLEAR_SNAPSHOTS); Unit }
        coEvery { snapshotDao.deleteAllSnapshotDetails() } answers {
            calls.add(CLEAR_SNAPSHOT_DETAILS); Unit
        }
        coEvery { dividendDao.deleteAll() } answers { calls.add(CLEAR_DIVIDENDS); Unit }
        coEvery { transactionDao.deleteAllTransactions() } answers {
            calls.add(CLEAR_TRANSACTIONS); Unit
        }
        coEvery { stockBasicDao.clearAll() } answers { calls.add(CLEAR_STOCK_BASICS); Unit }
        coEvery { fundNavCacheDao.clear() } answers { calls.add(CLEAR_FUND_NAV_CACHES); Unit }

        // 7 个写回
        coEvery { assetDao.insertAssets(any()) } answers { calls.add(INSERT_ASSETS); Unit }
        coEvery { snapshotDao.insertAllSnapshots(any()) } answers {
            calls.add(INSERT_SNAPSHOTS); Unit
        }
        coEvery { snapshotDao.insertAllSnapshotDetails(any()) } answers {
            calls.add(INSERT_SNAPSHOT_DETAILS); Unit
        }
        coEvery { dividendDao.insertAll(any()) } answers { calls.add(INSERT_DIVIDENDS); Unit }
        coEvery { transactionDao.insertAll(any()) } answers { calls.add(INSERT_TRANSACTIONS); Unit }
        coEvery { stockBasicDao.insertAll(any()) } answers { calls.add(INSERT_STOCK_BASICS); Unit }
        coEvery { fundNavCacheDao.upsertAll(any()) } answers {
            calls.add(INSERT_FUND_NAV_CACHES); Unit
        }

        manager = BackupManager(db)
    }

    @After
    fun tearDown() = unmockkAll()

    // ------------------------------------------------------------------
    // 最小可用载荷：7 张表各 1 行，且**每张表的行类型不同**，便于断言
    // 「写回的是这一张表自己的那批数据」。
    // ------------------------------------------------------------------

    private fun payload(version: Int = BACKUP_FORMAT_VERSION): BackupPayload = BackupPayload(
        formatVersion = version,
        dbVersion = 18,
        exportedAt = 1_700_000_000_000L,
        assets = listOf(
            Asset(
                id = 1L,
                name = "守卫样本-资产",
                type = AssetType.STOCK,
                symbol = "sh600519",
                account = "默认",
                balance = 10.0
            )
        ),
        snapshots = listOf(
            AssetSnapshot(
                id = 1L,
                date = "2026-12-04",
                totalAssets = 100.0,
                totalLiabilities = 0.0,
                netAssets = 100.0
            )
        ),
        snapshotDetails = listOf(
            AssetSnapshotDetail(
                id = 1L,
                snapshotId = 1L,
                assetId = 1L,
                assetName = "守卫样本-明细",
                assetType = AssetType.STOCK,
                balance = 10.0,
                price = 10.0,
                totalValue = 100.0,
                cost = 0.0,
                profit = 0.0,
                yieldRate = 0.0
            )
        ),
        dividends = listOf(
            Dividend(
                id = 1,
                symbol = "sh600519",
                name = "守卫样本-分红",
                amount = 20.0,
                date = "2026-06-01"
            )
        ),
        transactions = listOf(
            Transaction(
                id = 1L,
                symbol = "sh600519",
                name = "守卫样本-流水",
                type = "BUY",
                quantity = 1.0,
                price = 10.0,
                date = "2026-06-01"
            )
        ),
        stockBasics = listOf(
            StockBasic(
                code = "sh600519",
                name = "守卫样本-基础信息",
                market = "sh"
            )
        ),
        fundNavCaches = listOf(
            FundNavCache(
                code = "fund_000001",
                name = "守卫样本-净值缓存",
                nav = 1.0,
                navDate = "2026-12-04"
            )
        )
    )

    // ------------------------------------------------------------------
    // 1. 版本校验必须在事务外：连 beginTransaction 都不许发生
    // ------------------------------------------------------------------

    @Test
    fun `版本过高_连事务都不开_七个DAO一次都不被调用`() {
        val tooNew = payload(version = BACKUP_FORMAT_VERSION + 1)

        assertThrows(UnsupportedBackupVersionException::class.java) {
            runBlocking { manager.restore(tooNew) }
        }

        // 关键断言：把校验挪进 withTransaction 之内时，DAO 调用数仍是 0（异常在第一步抛），
        // 只有这一条会红。它证明「纵深防御校验」真的在事务外。
        verify(exactly = 0) { db.beginTransaction() }
        verify(exactly = 0) { db.setTransactionSuccessful() }
        verify(exactly = 0) { db.endTransaction() }
        assertTrue("事务外校验失败不得有任何 DAO 动作", calls.isEmpty())
        assertNoDaoTouched()
    }

    @Test
    fun `非法版本_同样不进事务不碰DAO`() {
        val illegal = payload(version = 0)

        assertThrows(InvalidBackupException::class.java) {
            runBlocking { manager.restore(illegal) }
        }

        verify(exactly = 0) { db.beginTransaction() }
        assertTrue(calls.isEmpty())
        assertNoDaoTouched()
    }

    // ------------------------------------------------------------------
    // 2. 7 个清表全部先于 7 个写回，且每个动作各恰好一次
    // ------------------------------------------------------------------

    @Test
    fun `七个清表全部先于七个写回`() = runBlocking {
        manager.restore(payload())

        // 分组：日志里 clear.* 与 insert.* 各 7 条
        val clears = calls.filter { it.startsWith("clear.") }
        val inserts = calls.filter { it.startsWith("insert.") }
        assertEquals("必须清 7 张表", 7, clears.size)
        assertEquals("必须写回 7 张表", 7, inserts.size)
        assertEquals("清表动作不得重复或遗漏", CLEAR_OPS.toSet(), clears.toSet())
        assertEquals("写回动作不得重复或遗漏", INSERT_OPS.toSet(), inserts.toSet())

        // 顺序：任一清表都必须早于任一写回（结构化断言，加表后不会像硬编码下标那样假红）
        val lastClearIndex = calls.indexOfLast { it.startsWith("clear.") }
        val firstInsertIndex = calls.indexOfFirst { it.startsWith("insert.") }
        assertTrue(
            "第 $firstInsertIndex 步就开始写回了，而最后一次清表在第 $lastClearIndex 步：" +
                "先清后写的顺序被破坏，中途异常会留下「旧数据已删、新数据没写」的库",
            firstInsertIndex > lastClearIndex
        )

        // 7 个清表方法各恰好 1 次（少清一张 = 该表残留旧数据；清两次 = 白跑）
        coVerify(exactly = 1) { assetDao.deleteAllAssets() }
        coVerify(exactly = 1) { snapshotDao.deleteAllSnapshots() }
        coVerify(exactly = 1) { snapshotDao.deleteAllSnapshotDetails() }
        coVerify(exactly = 1) { dividendDao.deleteAll() }
        coVerify(exactly = 1) { transactionDao.deleteAllTransactions() }
        coVerify(exactly = 1) { stockBasicDao.clearAll() }
        coVerify(exactly = 1) { fundNavCacheDao.clear() }

        // 写回的必须是**这一张表自己的**那批数据（不是空列表、不是别人的表）
        val p = payload()
        coVerify(exactly = 1) { assetDao.insertAssets(p.assets) }
        coVerify(exactly = 1) { snapshotDao.insertAllSnapshots(p.snapshots) }
        coVerify(exactly = 1) { snapshotDao.insertAllSnapshotDetails(p.snapshotDetails) }
        coVerify(exactly = 1) { dividendDao.insertAll(p.dividends) }
        coVerify(exactly = 1) { transactionDao.insertAll(p.transactions) }
        coVerify(exactly = 1) { stockBasicDao.insertAll(p.stockBasics) }
        coVerify(exactly = 1) { fundNavCacheDao.upsertAll(p.fundNavCaches) }
    }

    // ------------------------------------------------------------------
    // 3. SnapshotDao 那两个清表方法签名相同，是唯一挡不住的对调点
    // ------------------------------------------------------------------

    @Test
    fun `快照两张表各自清一次_不可互相顶替`() = runBlocking {
        // deleteAllSnapshots() 与 deleteAllSnapshotDetails() 都是 `suspend fun ()`：
        // 把后者写成前者**能编译、能跑**，后果是明细表整表残留旧数据、
        // 而快照表被清了两次。其余 6 张表方法名/参数类型互不相同，写错编译不过。
        // 所以这一处只能靠「各恰好一次 + 名字集合完整」钉住。
        manager.restore(payload())

        coVerify(exactly = 1) { snapshotDao.deleteAllSnapshots() }
        coVerify(exactly = 1) { snapshotDao.deleteAllSnapshotDetails() }
        assertEquals(
            "快照表与明细表必须各清一次；出现两次 clear.snapshots 说明明细表被漏清",
            1,
            calls.count { it == CLEAR_SNAPSHOTS }
        )
        assertEquals(
            1,
            calls.count { it == CLEAR_SNAPSHOT_DETAILS }
        )
    }

    // ------------------------------------------------------------------
    // 4. 中途失败：异常外传 + 后续表一个都不写 + 不提交事务
    // ------------------------------------------------------------------

    @Test
    fun `第一张表就清不动_后续一步都不执行且不提交事务`() {
        // 最坏情形：清第一张表就抛。此时不该有任何写回动作，也不该提交事务。
        val boom = IllegalStateException("模拟清表失败")
        coEvery { assetDao.deleteAllAssets() } throws boom

        val thrown = assertThrows(IllegalStateException::class.java) {
            runBlocking { manager.restore(payload()) }
        }

        assertEquals("模拟清表失败", thrown.message)
        assertTrue("异常必须原样外传，不能被 BackupManager 吞掉", calls.isEmpty())
        coVerify(exactly = 0) { assetDao.insertAssets(any()) }
        coVerify(exactly = 0) { fundNavCacheDao.upsertAll(any()) }
        // withTransaction 异常路径：仍会 endTransaction()，但绝不 setTransactionSuccessful()
        verify(exactly = 1) { db.endTransaction() }
        verify(exactly = 0) { db.setTransactionSuccessful() }
    }

    @Test
    fun `写到第四张表失败_后续三张表不再写且不提交事务`() {
        // 前 3 张表已写（事务内），第 4 张（dividendDao.insertAll）抛错：
        // 后面的 3 张表一个都不许再动，否则「半份新数据」会留在事务里。
        val boom = IllegalStateException("模拟写回失败")
        coEvery { dividendDao.insertAll(any()) } throws boom

        val thrown = assertThrows(IllegalStateException::class.java) {
            runBlocking { manager.restore(payload()) }
        }

        assertEquals("模拟写回失败", thrown.message)
        // 失败点之前的动作确实执行过（说明不是「一开始就没进事务」而误判）
        assertTrue(calls.contains(CLEAR_ASSETS))
        assertTrue(calls.contains(INSERT_SNAPSHOT_DETAILS))
        // 失败点之后的三张表一个都没写
        coVerify(exactly = 0) { transactionDao.insertAll(any()) }
        coVerify(exactly = 0) { stockBasicDao.insertAll(any()) }
        coVerify(exactly = 0) { fundNavCacheDao.upsertAll(any()) }
        assertTrue(calls.none { it == INSERT_TRANSACTIONS })
        assertTrue(calls.none { it == INSERT_STOCK_BASICS })
        assertTrue(calls.none { it == INSERT_FUND_NAV_CACHES })
        // 不提交 = 交给 Room 回滚（JVM 单测验不到真实回滚，见类 KDoc「测不到的边界」）
        verify(exactly = 1) { db.endTransaction() }
        verify(exactly = 0) { db.setTransactionSuccessful() }
    }

    // ------------------------------------------------------------------

    /** 7 个 DAO 的所有写/清方法一次都没被调用（版本校验失败时的总断言）。 */
    private fun assertNoDaoTouched() {
        coVerify(exactly = 0) { assetDao.deleteAllAssets() }
        coVerify(exactly = 0) { assetDao.insertAssets(any()) }
        coVerify(exactly = 0) { snapshotDao.deleteAllSnapshots() }
        coVerify(exactly = 0) { snapshotDao.deleteAllSnapshotDetails() }
        coVerify(exactly = 0) { snapshotDao.insertAllSnapshots(any()) }
        coVerify(exactly = 0) { snapshotDao.insertAllSnapshotDetails(any()) }
        coVerify(exactly = 0) { dividendDao.deleteAll() }
        coVerify(exactly = 0) { dividendDao.insertAll(any()) }
        coVerify(exactly = 0) { transactionDao.deleteAllTransactions() }
        coVerify(exactly = 0) { transactionDao.insertAll(any()) }
        coVerify(exactly = 0) { stockBasicDao.clearAll() }
        coVerify(exactly = 0) { stockBasicDao.insertAll(any()) }
        coVerify(exactly = 0) { fundNavCacheDao.clear() }
        coVerify(exactly = 0) { fundNavCacheDao.upsertAll(any()) }
    }

    private companion object {
        const val CLEAR_ASSETS = "clear.assets"
        const val CLEAR_SNAPSHOTS = "clear.snapshots"
        const val CLEAR_SNAPSHOT_DETAILS = "clear.snapshotDetails"
        const val CLEAR_DIVIDENDS = "clear.dividends"
        const val CLEAR_TRANSACTIONS = "clear.transactions"
        const val CLEAR_STOCK_BASICS = "clear.stockBasics"
        const val CLEAR_FUND_NAV_CACHES = "clear.fundNavCaches"

        const val INSERT_ASSETS = "insert.assets"
        const val INSERT_SNAPSHOTS = "insert.snapshots"
        const val INSERT_SNAPSHOT_DETAILS = "insert.snapshotDetails"
        const val INSERT_DIVIDENDS = "insert.dividends"
        const val INSERT_TRANSACTIONS = "insert.transactions"
        const val INSERT_STOCK_BASICS = "insert.stockBasics"
        const val INSERT_FUND_NAV_CACHES = "insert.fundNavCaches"

        val CLEAR_OPS = listOf(
            CLEAR_ASSETS,
            CLEAR_SNAPSHOTS,
            CLEAR_SNAPSHOT_DETAILS,
            CLEAR_DIVIDENDS,
            CLEAR_TRANSACTIONS,
            CLEAR_STOCK_BASICS,
            CLEAR_FUND_NAV_CACHES
        )

        val INSERT_OPS = listOf(
            INSERT_ASSETS,
            INSERT_SNAPSHOTS,
            INSERT_SNAPSHOT_DETAILS,
            INSERT_DIVIDENDS,
            INSERT_TRANSACTIONS,
            INSERT_STOCK_BASICS,
            INSERT_FUND_NAV_CACHES
        )
    }
}
