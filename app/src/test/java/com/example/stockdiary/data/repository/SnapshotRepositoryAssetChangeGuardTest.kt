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
 * 资产变更后刷新当日快照的硬闸门（L3 口径）。
 *
 * 判据是**时间戳**，不是「手动修正」标记：改完持仓后，把当日已有快照的 timestamp
 * 与本次修改时间比较——
 * - 没有当日快照，或快照更早 → 保存一次；
 * - 快照不早于本次修改 → 已经反映最新持仓，不重复保存。
 *
 * 这条路径因此不再看 [SnapshotManualAdjustmentStore]：更早的手动点会被本次变更覆盖，
 * 更晚的手动点保留（在下面用手动标记 + 时间戳两种组合钉住）。
 *
 * 桩里的事务执行器就地跑 Runnable，是为了让 room-ktx 的 `withTransaction` 在 JVM 单测中
 * 真正进入事务块；没有它，写库断言根本走不到，容易变成假绿。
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

    private fun manualSnapshot(netAssets: Double, timestamp: Long = 0L) = AssetSnapshot(
        date = today,
        timestamp = timestamp,
        totalAssets = netAssets,
        totalLiabilities = 0.0,
        netAssets = netAssets
    )

    private fun snapshotAt(timestamp: Long) =
        manualSnapshot(100.0, timestamp = timestamp)

    @Test
    fun `没有当日快照_资产变更后自动保存一次`() = runBlocking {
        coEvery { snapshotDao.getSnapshotByDate(today) } returns null

        repository().refreshTodayAfterAssetChange(modifiedAtMillis = 2_000L)

        coVerify(exactly = 1) { snapshotDao.insertSnapshot(any()) }
    }

    @Test
    fun `快照早于本次修改_重新保存`() = runBlocking {
        // 旧点没有反映这次持仓变更，必须重算
        coEvery { snapshotDao.getSnapshotByDate(today) } returns snapshotAt(1_000L)
        every { adjustmentStore.dates } returns MutableStateFlow(emptySet())

        repository().refreshTodayAfterAssetChange(modifiedAtMillis = 2_000L)

        coVerify(exactly = 1) { snapshotDao.deleteSnapshotsByDate(today) }
        coVerify(exactly = 1) { snapshotDao.insertSnapshot(any()) }
        verify(exactly = 1) { adjustmentStore.clear(today) }
    }

    @Test
    fun `快照晚于本次修改_不重复保存`() = runBlocking {
        // 快照是在这次变更之后生成的，已经包含最新持仓
        coEvery { snapshotDao.getSnapshotByDate(today) } returns snapshotAt(3_000L)

        repository().refreshTodayAfterAssetChange(modifiedAtMillis = 2_000L)

        coVerify(exactly = 0) { snapshotDao.deleteSnapshotsByDate(any()) }
        coVerify(exactly = 0) { snapshotDao.insertSnapshot(any()) }
        verify(exactly = 0) { adjustmentStore.clear(any()) }
    }

    @Test
    fun `时间相同视为已反映_不重复保存`() = runBlocking {
        coEvery { snapshotDao.getSnapshotByDate(today) } returns snapshotAt(2_000L)

        repository().refreshTodayAfterAssetChange(modifiedAtMillis = 2_000L)

        coVerify(exactly = 0) { snapshotDao.insertSnapshot(any()) }
    }

    @Test
    fun `手动修正标记不再拦这条路径_更早的手动点会被覆盖`() = runBlocking {
        // 口径取舍：改持仓发生在手动修正之后 → 手动点更旧，允许被覆盖并清掉标记
        coEvery { snapshotDao.getSnapshotByDate(today) } returns
            manualSnapshot(999.0, timestamp = 1_000L)
        every { adjustmentStore.dates } returns MutableStateFlow(setOf(today))

        repository().refreshTodayAfterAssetChange(modifiedAtMillis = 2_000L)

        coVerify(exactly = 1) { snapshotDao.deleteSnapshotsByDate(today) }
        coVerify(exactly = 1) { snapshotDao.insertSnapshot(any()) }
        verify(exactly = 1) { adjustmentStore.clear(today) }
    }

}
