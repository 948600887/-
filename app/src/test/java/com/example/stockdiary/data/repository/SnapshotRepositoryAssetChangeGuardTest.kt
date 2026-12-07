package com.example.stockdiary.data.repository

import android.content.Context
import androidx.room.withTransaction
import com.example.stockdiary.data.prefs.SnapshotManualAdjustmentStore
import com.example.stockdiary.data.sync.MarketClock
import com.example.stockdiary.data.sync.PriceSyncPreferencesManager
import com.example.stockdiary.data.sync.SKIP_REASON_FUND_NAV_STALE
import com.example.stockdiary.data.sync.SyncResult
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
import java.time.LocalDateTime
import java.util.concurrent.Executor

/**
 * 资产变更后刷新当日快照的硬闸门（L3 口径）。
 *
 * **15:00 收盘闸门 + 最近一轮全量同步完整性**先过，之后判据才是**时间戳**：
 * - 15:00 前不写（盘中/隔夜价不能当收盘点）；
 * - 最近一轮全量同步截断 / 失败率过半 / 20:00 后基金仍 T-1 → 不写（不能拿半旧数据覆盖）；
 * - 通过后：没有当日快照，或快照 timestamp 早于本次修改 → 保存一次；
 * - 快照不早于本次修改 → 已经反映最新持仓，不重复保存。
 *
 * 用户口径（2026-12-07）：允许覆盖手动修正点，以最新最准确的数据为准；覆盖由
 * createSnapshot 清掉「手动修正」标记。下面用手动标记 + 时间戳组合钉住。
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
    private val prefs = mockk<PriceSyncPreferencesManager>(relaxed = true)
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
        // 默认 16:00（收盘闸门已开）；P1-1 的用例单独改到 14:59。
        every { MarketClock.now() } returns LocalDateTime.of(2026, 12, 6, 16, 0)

        mockkObject(PriceSyncPreferencesManager)
        every { PriceSyncPreferencesManager.getInstance(any()) } returns prefs
        // 默认没有全量同步记录：沿用旧口径，避免老用户升级后被无端拦住。
        every { prefs.getLastFullSyncResult() } returns null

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

    // ---------- P1-1 / P1-2(c)：收盘闸门与「不全的数据不覆盖」 ----------

    @Test
    fun `15点前资产变更_不写当日快照`() = runBlocking {
        every { MarketClock.now() } returns LocalDateTime.of(2026, 12, 6, 14, 59)
        coEvery { snapshotDao.getSnapshotByDate(today) } returns null

        repository().refreshTodayAfterAssetChange(modifiedAtMillis = 2_000L)

        coVerify(exactly = 0) { snapshotDao.deleteSnapshotsByDate(any()) }
        coVerify(exactly = 0) { snapshotDao.insertSnapshot(any()) }
        verify(exactly = 0) { adjustmentStore.clear(any()) }
    }

    @Test
    fun `最近一轮全量同步被截断_资产变更不覆盖手改`() = runBlocking {
        every { prefs.getLastFullSyncResult() } returns SyncResult(
            successCount = 20,
            failedCount = 0,
            truncatedByTimeLimit = true
        )
        coEvery { snapshotDao.getSnapshotByDate(today) } returns
            manualSnapshot(999.0, timestamp = 1_000L)
        every { adjustmentStore.dates } returns MutableStateFlow(setOf(today))

        repository().refreshTodayAfterAssetChange(modifiedAtMillis = 2_000L)

        coVerify(exactly = 0) { snapshotDao.deleteSnapshotsByDate(any()) }
        coVerify(exactly = 0) { snapshotDao.insertSnapshot(any()) }
        verify(exactly = 0) { adjustmentStore.clear(any()) }
    }

    @Test
    fun `20点后基金仍T1_资产变更不覆盖手改`() = runBlocking {
        // 12-07 是周一（交易日）：20:00 后仍 T-1 才是「不完整」；周末 stale 是正常状态。
        every { MarketClock.now() } returns LocalDateTime.of(2026, 12, 7, 21, 0)
        every { prefs.getLastFullSyncResult() } returns SyncResult(
            successCount = 20,
            failedCount = 0,
            skippedByReason = mapOf(SKIP_REASON_FUND_NAV_STALE to 2)
        )
        coEvery { snapshotDao.getSnapshotByDate(today) } returns
            manualSnapshot(999.0, timestamp = 1_000L)
        every { adjustmentStore.dates } returns MutableStateFlow(setOf(today))

        repository().refreshTodayAfterAssetChange(modifiedAtMillis = 2_000L)

        coVerify(exactly = 0) { snapshotDao.deleteSnapshotsByDate(any()) }
        coVerify(exactly = 0) { snapshotDao.insertSnapshot(any()) }
        verify(exactly = 0) { adjustmentStore.clear(any()) }
    }

    @Test
    fun `最近一轮同步完整_仍按时间戳覆盖手改并清标记`() = runBlocking {
        every { prefs.getLastFullSyncResult() } returns SyncResult(successCount = 20, failedCount = 0)
        coEvery { snapshotDao.getSnapshotByDate(today) } returns
            manualSnapshot(999.0, timestamp = 1_000L)
        every { adjustmentStore.dates } returns MutableStateFlow(setOf(today))

        repository().refreshTodayAfterAssetChange(modifiedAtMillis = 2_000L)

        coVerify(exactly = 1) { snapshotDao.insertSnapshot(any()) }
        verify(exactly = 1) { adjustmentStore.clear(today) }
    }

}
