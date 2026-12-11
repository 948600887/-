package com.example.stockdiary.data.repository

import android.content.Context
import com.example.stockdiary.data.prefs.SnapshotManualAdjustmentStore
import com.example.stockdiary.data.sync.MarketClock
import com.example.stockdiary.data.sync.PriceSyncPreferencesManager
import com.example.stockdiary.data.sync.SyncResult
import com.example.stockdiary.database.Asset
import com.example.stockdiary.database.AssetDao
import com.example.stockdiary.database.AssetType
import com.example.stockdiary.database.DividendDao
import com.example.stockdiary.database.SnapshotDao
import com.example.stockdiary.database.StockDatabase
import com.example.stockdiary.database.TransactionDao
import com.example.stockdiary.utils.AppLogger
import com.example.stockdiary.utils.ExchangeRateManager
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkAll
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.time.LocalDateTime
import java.util.concurrent.Executor

/**
 * 编辑页改资产代码时，历史记录（分红 + 交易流水）的迁移契约。
 *
 * 用户拍板：只有「6 位代码相同 + 大类相同」的形态纠正才迁移；换成另一只标的时
 * 两者都留在原 symbol 下。这里用假 DAO 直接断言两条历史表的调用次数与 WARN 文案，
 * 而不是只测纯策略函数——纯函数绿不能证明调用方真的把两条表都放进了同一个 if。
 *
 * `updateAsset` 末尾还会刷新当日快照，但**本类只关心改名迁移契约**，所以让快照刷新在
 * 「最近一轮全量同步不完整」这道生产保护处短路（见 [setUp]），并在 [update] 末尾断言
 * 快照 dao 零写入。注意这不是「靠异常被 catch 掉」的碰巧绿：2026-12-11 起资产变更路径
 * 已无 15:00 闸门，短路一旦失效，快照会真的落库，零写入断言立刻变红。
 *
 * 事务执行器就地跑 Runnable，让 room-ktx 的 `withTransaction` 在 JVM 单测里真正
 * 进入事务块；没有它，写表断言根本走不到，容易变成假绿。
 */
class RenameHistoryGuardTest {

    private val ctx = mockk<Context>(relaxed = true)
    private val mockDb = mockk<StockDatabase>(relaxed = true)
    private val assetDao = mockk<AssetDao>(relaxed = true)
    private val dividendDao = mockk<DividendDao>(relaxed = true)
    private val transactionDao = mockk<TransactionDao>(relaxed = true)
    private val snapshotDao = mockk<SnapshotDao>(relaxed = true)
    private val prefs = mockk<PriceSyncPreferencesManager>(relaxed = true)
    private val adjustmentStore = mockk<SnapshotManualAdjustmentStore>(relaxed = true)
    private val txExecutor = mockk<Executor>()

    @Before
    fun setUp() {
        every { ctx.applicationContext } returns ctx
        every { txExecutor.execute(any()) } answers { firstArg<Runnable>().run() }

        mockkObject(StockDatabase)
        every { StockDatabase.getInstance(any()) } returns mockDb
        every { mockDb.assetDao() } returns assetDao
        every { mockDb.snapshotDao() } returns snapshotDao
        every { mockDb.dividendDao() } returns dividendDao
        every { mockDb.transactionDao() } returns transactionDao
        every { mockDb.transactionExecutor } returns txExecutor

        // 快照刷新只在这里短路：让「最近一轮全量同步被截断」这道**真实生产保护**
        // （SnapshotRepository 的 isSyncResultCompleteForSnapshot）生效，
        // 从而把断言留在改名迁移上，不把三例变成快照写入的副产物。
        mockkObject(PriceSyncPreferencesManager)
        every { PriceSyncPreferencesManager.getInstance(any()) } returns prefs
        every { prefs.getLastFullSyncResult() } returns SyncResult(
            successCount = 5,
            failedCount = 0,
            truncatedByTimeLimit = true
        )

        mockkObject(SnapshotManualAdjustmentStore)
        every { SnapshotManualAdjustmentStore.getInstance(any()) } returns adjustmentStore
        every { adjustmentStore.dates } returns MutableStateFlow(emptySet())

        mockkObject(ExchangeRateManager)
        every { ExchangeRateManager.isKnownCurrency(any()) } returns true

        // 给一条**真实可计入的持仓**：万一上面的完整性短路失效，createSnapshot 会真的
        // 走到删/插并让 [assertNoSnapshotWrite] 变红；而不是靠 relaxed mock 的
        // `getAllAssets().first()` 抛异常、再被上层 catch 吃掉——那是碰巧绿。
        coEvery { assetDao.getAllAssets() } returns flowOf(
            listOf(
                Asset(name = "测试持仓", type = AssetType.BANK_DEPOSIT, account = "测试账户", balance = 1_000.0)
            )
        )

        // 只提供「今天是哪天」；资产变更路径自 2026-12-11 起不再受 15:00 闸门约束，
        // 这里钉 10:00 也不会让它早退，别再把这段注释当成闸门。
        mockkObject(MarketClock)
        every { MarketClock.now() } returns LocalDateTime.of(2026, 12, 6, 10, 0)
        every { MarketClock.todayKey() } returns "2026-12-06"

        mockkObject(AppLogger)
        every { AppLogger.i(any<String>(), any<String>()) } just Runs
        every { AppLogger.w(any<String>(), any<String>()) } just Runs
    }

    @After
    fun tearDown() = unmockkAll()

    /** 绕开 getInstance 单例，确保每例用的是本例的假 DAO。 */
    private fun repository(): AssetRepository {
        val constructor = AssetRepository::class.java.getDeclaredConstructor(
            AssetDao::class.java,
            SnapshotDao::class.java,
            Context::class.java
        )
        constructor.isAccessible = true
        return constructor.newInstance(assetDao, snapshotDao, ctx)
    }

    private fun asset(symbol: String, type: AssetType = AssetType.FUND) = Asset(
        id = 1L,
        name = "测试持仓",
        type = type,
        symbol = symbol,
        account = "测试账户"
    )

    private fun update(oldSymbol: String, newSymbol: String, type: AssetType = AssetType.FUND) {
        coEvery { assetDao.getAssetById(1L) } returns asset(oldSymbol, type)
        runBlocking { repository().updateAsset(asset(newSymbol, type)) }
        // 三例共用：改名的同时不许把当日快照写一遍（本类只验迁移契约，快照另有专测）。
        assertNoSnapshotWrite()
    }

    /**
     * 快照这条附属链路零写入。
     *
     * 立在「全量同步被截断」的短路之上，而不是靠异常兜底：一旦短路失效（或被谁改成
     * 「有成功就落点」），createSnapshot 会真的删/插，这里立刻红。
     */
    private fun assertNoSnapshotWrite() {
        coVerify(exactly = 0) { snapshotDao.deleteSnapshotsByDate(any()) }
        coVerify(exactly = 0) { snapshotDao.insertSnapshot(any()) }
        verify(exactly = 0) { adjustmentStore.clear(any()) }
    }

    private fun assertNoWarn() {
        verify(exactly = 0) { AppLogger.w(any<String>(), any<String>()) }
    }

    @Test
    fun `换成另一只标的_分红与流水都不迁移`() {
        update("sz161226", "sz160719")

        coVerify(exactly = 0) { dividendDao.renameSymbolMerging(any(), any()) }
        coVerify(exactly = 0) { transactionDao.renameSymbol(any(), any()) }

        val warnings = mutableListOf<String>()
        verify(exactly = 1) { AppLogger.w(capture(warnings), any<String>()) }
        assertTrue(
            "WARN 应明确分红/流水都保留：$warnings",
            warnings.any {
                it.contains("改名未迁移历史记录（分红/流水均保留在原 symbol 下）") &&
                    it.contains("sz161226 → sz160719")
            }
        )
    }

    @Test
    fun `仅前缀形态纠正_分红与流水都迁移`() {
        update("161226", "fund_161226")

        coVerify(exactly = 1) { dividendDao.renameSymbolMerging("161226", "fund_161226") }
        coVerify(exactly = 1) { transactionDao.renameSymbol("161226", "fund_161226") }
        assertNoWarn()
    }

    @Test
    fun `同代码但跨大类_分红与流水都不迁移`() {
        update("sh600519", "fund_600519")

        coVerify(exactly = 0) { dividendDao.renameSymbolMerging(any(), any()) }
        coVerify(exactly = 0) { transactionDao.renameSymbol(any(), any()) }
        val warnings = mutableListOf<String>()
        verify(exactly = 1) { AppLogger.w(capture(warnings), any<String>()) }
        assertTrue(
            "WARN 应明确分红/流水都保留：$warnings",
            warnings.any { it.contains("改名未迁移历史记录（分红/流水均保留在原 symbol 下）") }
        )
    }
}
