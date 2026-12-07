package com.example.stockdiary.data.repository

import android.content.Context
import androidx.room.withTransaction
import com.example.stockdiary.data.prefs.SnapshotManualAdjustmentStore
import com.example.stockdiary.data.sync.MarketClock
import com.example.stockdiary.database.Asset
import com.example.stockdiary.database.AssetDao
import com.example.stockdiary.database.AssetSnapshot
import com.example.stockdiary.database.AssetType
import com.example.stockdiary.database.SnapshotDao
import com.example.stockdiary.database.StockDatabase
import com.example.stockdiary.utils.ExchangeRateManager
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkAll
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import java.util.concurrent.Executor

/**
 * 资产变更后刷新当日快照的硬闸门。
 *
 * [SnapshotRepository.refreshTodayAfterAssetChange] 会走 [SnapshotRepository.createSnapshot]，
 * 后者成功时清掉当日「手动修正」标记。用户在历史页改过的金额必须优先于机器重算：
 * 新增/编辑/删除资产不代表用户放弃自己确认的金额。这里用 DAO 级桩钉住两条路径：
 * - 今日已被手动修正 → 不删旧行、不插入新行、不清标记；
 * - 未被手动修正 → 正常删旧行 + 插入机器重算值 + 清标记（不回归）。
 *
 * 桩里的事务执行器就地跑 Runnable，是为了让 room-ktx 的 `withTransaction` 在 JVM 单测中
 * 真正进入事务块；没有它，非手动路径根本走不到写库断言，容易变成假绿。
 */
class SnapshotRepositoryAssetChangeGuardTest {

    private val today = "2026-12-06"

    private val ctx = mockk<Context>(relaxed = true)
    private val mockDb = mockk<StockDatabase>(relaxed = true)
    private val snapshotDao = mockk<SnapshotDao>(relaxed = true)
    private val assetDao = mockk<AssetDao>(relaxed = true)
    private val adjustmentStore = mockk<SnapshotManualAdjustmentStore>(relaxed = true)
    private val txExecutor = mockk<Executor>()

    @Before
    fun setUp() {
        every { ctx.applicationContext } returns ctx
        every { txExecutor.execute(any()) } answers { firstArg<Runnable>().run() }

        mockkObject(StockDatabase)
        every { StockDatabase.getInstance(any()) } returns mockDb
        every { mockDb.snapshotDao() } returns snapshotDao
        every { mockDb.assetDao() } returns assetDao
        every { mockDb.transactionExecutor } returns txExecutor

        mockkObject(SnapshotManualAdjustmentStore)
        every { SnapshotManualAdjustmentStore.getInstance(any()) } returns adjustmentStore

        mockkObject(MarketClock)
        every { MarketClock.todayKey() } returns today

        mockkObject(ExchangeRateManager)
        every { ExchangeRateManager.isKnownCurrency(any()) } returns true

        // 非手动路径要能走到 delete/insert：给一条最小可计入持仓。
        coEvery { assetDao.getAllAssets() } returns flowOf(
            listOf(Asset(name = "测试持仓", type = AssetType.BANK_DEPOSIT, account = "测试账户"))
        )
        coEvery { snapshotDao.getLatestSnapshot() } returns null
        coEvery { snapshotDao.insertSnapshot(any()) } returns 1L
    }

    @After
    fun tearDown() = unmockkAll()

    private fun repository(): SnapshotRepository = SnapshotRepository.getInstance(ctx)

    private fun manualSnapshot(netAssets: Double) = AssetSnapshot(
        date = today,
        totalAssets = netAssets,
        totalLiabilities = 0.0,
        netAssets = netAssets
    )

    @Test
    fun `今日快照手动修正后_资产变更不改快照`() = runBlocking {
        val kept = manualSnapshot(999.0)
        coEvery { snapshotDao.getSnapshotByDate(today) } returns kept
        every { adjustmentStore.dates } returns MutableStateFlow(setOf(today))

        repository().refreshTodayAfterAssetChange()

        assertEquals(kept, snapshotDao.getSnapshotByDate(today))
        assertEquals(999.0, kept.netAssets, 0.0)
        coVerify(exactly = 0) { snapshotDao.deleteSnapshotsByDate(any()) }
        coVerify(exactly = 0) { snapshotDao.insertSnapshot(any()) }
        verify(exactly = 0) { adjustmentStore.clear(any()) }
    }

    @Test
    fun `未手动修正时_资产变更正常刷新`() = runBlocking {
        coEvery { snapshotDao.getSnapshotByDate(today) } returns manualSnapshot(100.0)
        every { adjustmentStore.dates } returns MutableStateFlow(emptySet())

        repository().refreshTodayAfterAssetChange()

        coVerify(exactly = 1) { snapshotDao.deleteSnapshotsByDate(today) }
        coVerify(exactly = 1) { snapshotDao.insertSnapshot(any()) }
        verify(exactly = 1) { adjustmentStore.clear(today) }
    }

    @Test
    fun `今日没有快照时_资产变更不新建快照`() = runBlocking {
        coEvery { snapshotDao.getSnapshotByDate(today) } returns null
        every { adjustmentStore.dates } returns MutableStateFlow(emptySet())

        repository().refreshTodayAfterAssetChange()

        coVerify(exactly = 0) { snapshotDao.deleteSnapshotsByDate(any()) }
        coVerify(exactly = 0) { snapshotDao.insertSnapshot(any()) }
        verify(exactly = 0) { adjustmentStore.clear(any()) }
    }
}
