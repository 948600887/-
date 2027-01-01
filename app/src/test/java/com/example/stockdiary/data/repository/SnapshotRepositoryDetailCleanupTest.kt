package com.example.stockdiary.data.repository

import android.content.Context
import com.example.stockdiary.common.DataMaintenanceGate
import com.example.stockdiary.common.MarketClock
import com.example.stockdiary.data.calculator.SnapshotAmountInput
import com.example.stockdiary.data.repository.PriceSyncPreferencesManager
import com.example.stockdiary.database.Asset
import com.example.stockdiary.database.AssetDao
import com.example.stockdiary.database.AssetSnapshot
import com.example.stockdiary.database.AssetType
import com.example.stockdiary.database.SnapshotDao
import com.example.stockdiary.database.StockDatabase
import com.example.stockdiary.data.price.ExchangeRateManager
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkAll
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import java.time.LocalDateTime
import java.util.concurrent.Executor

/**
 * F-05：快照明细（asset_snapshot_details）不能成孤儿。
 *
 * 明细按 snapshotId 挂在表头下，各删除/覆盖入口必须同事务先清明细：
 * - 同日覆盖（createSnapshot）：先删明细再删表头再插入；
 * - 手动改金额（updateSnapshotAmounts）：表头金额变了，旧明细小计已对不上，同事务清掉；
 * - deleteSnapshot / deleteSnapshotsByDate：先清明细。
 * 另钉住 F-01：维护期（清空/恢复）不建快照、不改金额。
 */
class SnapshotRepositoryDetailCleanupTest {

    private val today = "2026-12-31"

    private val ctx = mockk<Context>(relaxed = true)
    private val mockDb = mockk<StockDatabase>(relaxed = true)
    private val snapshotDao = mockk<SnapshotDao>(relaxed = true)
    private val assetDao = mockk<AssetDao>(relaxed = true)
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

        mockkObject(MarketClock)
        every { MarketClock.todayKey() } returns today
        every { MarketClock.now() } returns LocalDateTime.of(2026, 12, 31, 16, 0)

        mockkObject(PriceSyncPreferencesManager)
        every { PriceSyncPreferencesManager.getInstance(any()) } returns prefs
        every { prefs.getLastFullSyncResult(any()) } returns null

        mockkObject(ExchangeRateManager)
        every { ExchangeRateManager.isKnownCurrency(any()) } returns true

        coEvery { assetDao.getAllAssets() } returns flowOf(
            listOf(Asset(name = "测试存款", type = AssetType.BANK_DEPOSIT, account = "测试账户"))
        )
        coEvery { snapshotDao.getSnapshotByDate(any()) } returns null
        coEvery { snapshotDao.getLatestSnapshot() } returns null
        coEvery { snapshotDao.insertSnapshot(any()) } returns 10L
    }

    @After
    fun tearDown() {
        DataMaintenanceGate.resetForTesting()
        unmockkAll()
    }

    private fun repository(): SnapshotRepository {
        val ctor = SnapshotRepository::class.java.getDeclaredConstructor(Context::class.java)
        ctor.isAccessible = true
        return ctor.newInstance(ctx)
    }

    private fun snapshot(id: Long = 9L) = AssetSnapshot(
        id = id,
        date = today,
        timestamp = 1_000L,
        totalAssets = 100.0,
        totalLiabilities = 0.0,
        netAssets = 100.0,
        stockValue = 100.0
    )

    @Test
    fun `同日覆盖快照先删当日明细再删表头最后插入`() = runBlocking {
        coEvery { snapshotDao.getSnapshotByDate(today) } returns snapshot(id = 7L)

        repository().createSnapshot(today)

        coVerifyOrder {
            snapshotDao.deleteSnapshotDetailsByDate(today)
            snapshotDao.deleteSnapshotsByDate(today)
            snapshotDao.insertSnapshot(any())
        }
    }

    @Test
    fun `编辑快照金额时同事务清掉当日明细`() = runBlocking {
        coEvery { snapshotDao.getSnapshotByDate(today) } returns snapshot()

        val updated = repository().updateSnapshotAmounts(
            today,
            SnapshotAmountInput(stock = 50.0)
        )

        assertEquals(true, updated)
        coVerifyOrder {
            snapshotDao.updateSnapshot(match { it.stockValue == 50.0 && it.netAssets == 50.0 })
            snapshotDao.deleteSnapshotDetailsByDate(today)
        }
        coVerify(exactly = 0) { snapshotDao.deleteSnapshotsByDate(any()) }
    }

    @Test
    fun `编辑快照金额零改动时不写库也不清明细`() = runBlocking {
        coEvery { snapshotDao.getSnapshotByDate(today) } returns snapshot()

        val updated = repository().updateSnapshotAmounts(
            today,
            SnapshotAmountInput(stock = 100.0)
        )

        assertEquals(false, updated)
        coVerify(exactly = 0) { snapshotDao.updateSnapshot(any()) }
        coVerify(exactly = 0) { snapshotDao.deleteSnapshotDetailsByDate(any()) }
    }

    @Test
    fun `删除单个快照时先删其明细`() = runBlocking {
        val target = snapshot(id = 9L)

        repository().deleteSnapshot(target)

        coVerifyOrder {
            snapshotDao.deleteSnapshotDetailsBySnapshotId(9L)
            snapshotDao.deleteSnapshot(target)
        }
    }

    @Test
    fun `按日期删除快照时同事务先清明细`() = runBlocking {
        repository().deleteSnapshotsByDate(today)

        coVerifyOrder {
            snapshotDao.deleteSnapshotDetailsByDate(today)
            snapshotDao.deleteSnapshotsByDate(today)
        }
    }

    @Test
    fun `维护期不建快照不改金额_不动已有行`() = runBlocking {
        coEvery { snapshotDao.getSnapshotByDate(today) } returns snapshot()
        DataMaintenanceGate.begin()
        try {
            assertNull(repository().createSnapshot(today))
            assertFalse(repository().updateSnapshotAmounts(today, SnapshotAmountInput(stock = 50.0)))

            coVerify(exactly = 0) { snapshotDao.deleteSnapshotDetailsByDate(any()) }
            coVerify(exactly = 0) { snapshotDao.deleteSnapshotsByDate(any()) }
            coVerify(exactly = 0) { snapshotDao.insertSnapshot(any()) }
            coVerify(exactly = 0) { snapshotDao.updateSnapshot(any()) }
        } finally {
            DataMaintenanceGate.end()
        }
    }
}
