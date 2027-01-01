package com.example.stockdiary.data.repository

import android.content.Context
import android.content.SharedPreferences
import androidx.room.withTransaction
import com.example.stockdiary.data.prefs.SnapshotFloorPointStore
import com.example.stockdiary.data.repository.PriceSyncPreferencesManager
import com.example.stockdiary.database.Asset
import com.example.stockdiary.database.AssetDao
import com.example.stockdiary.database.AssetSnapshot
import com.example.stockdiary.database.AssetType
import com.example.stockdiary.database.SnapshotDao
import com.example.stockdiary.database.StockDatabase
import com.example.stockdiary.utils.AppLogger
import com.example.stockdiary.data.price.ExchangeRateManager
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkAll
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.Executor

/**
 * 2026-12-22 真机暴露的快照写入血缘回归：
 * 1. `priceRound` 必须等于真正产出这批价格的同步轮次，而不是手动刷新从不更新的
 *    `lastSyncTimeMillis`（旧日志 15:47 写了 13:50 那轮）；
 * 2. 本轮没取到新价、只能沿用旧价的行情资产必须在写入日志里以 `staleAssets=N` 区分；
 * 3. 同日多次写入仍以最后一次为准（一行），同一轮次同值重复写要合并，旧轮不得覆盖新轮。
 */
class SnapshotWriteLineageTest {

    private val ctx = mockk<Context>(relaxed = true)
    private val prefCtx = mockk<Context>(relaxed = true)
    private val fakePrefs = FakePrefs()
    private lateinit var syncPrefs: PriceSyncPreferencesManager

    private val mockDb = mockk<StockDatabase>(relaxed = true)
    private val snapshotDao = mockk<SnapshotDao>(relaxed = true)
    private val assetDao = mockk<AssetDao>(relaxed = true)
    private val txExecutor = mockk<Executor>()
    private val floorStore = mockk<SnapshotFloorPointStore>(relaxed = true)

    private val rows = mutableListOf<AssetSnapshot>()
    private var nextId = 1L
    private var insertCount = 0

    private val date = "2026-12-22"

    @Before
    fun setUp() {
        every { ctx.applicationContext } returns ctx
        every { prefCtx.applicationContext } returns prefCtx
        every { prefCtx.getSharedPreferences(any(), any()) } returns fakePrefs
        syncPrefs = PriceSyncPreferencesManager(prefCtx)
        every { txExecutor.execute(any()) } answers { firstArg<Runnable>().run() }

        mockkObject(StockDatabase)
        every { StockDatabase.getInstance(any()) } returns mockDb
        every { mockDb.snapshotDao() } returns snapshotDao
        every { mockDb.assetDao() } returns assetDao
        every { mockDb.transactionExecutor } returns txExecutor

        mockkObject(PriceSyncPreferencesManager)
        every { PriceSyncPreferencesManager.getInstance(any()) } returns syncPrefs

        mockkObject(ExchangeRateManager)
        every { ExchangeRateManager.isKnownCurrency(any()) } returns true

        mockkObject(SnapshotFloorPointStore)
        every { SnapshotFloorPointStore.getInstance(any()) } returns floorStore

        coEvery { snapshotDao.getSnapshotByDate(any()) } answers {
            val target = firstArg<String>()
            rows.filter { it.date == target }.maxByOrNull { it.timestamp }
        }
        coEvery { snapshotDao.getLatestSnapshot() } answers {
            rows.maxByOrNull { it.timestamp }
        }
        coEvery { snapshotDao.deleteSnapshotsByDate(any()) } answers {
            val target = firstArg<String>()
            rows.removeAll { it.date == target }
        }
        coEvery { snapshotDao.insertSnapshot(any()) } answers {
            val snapshot = firstArg<AssetSnapshot>()
            val id = nextId++
            insertCount += 1
            rows += snapshot.copy(id = id)
            id
        }

        AppLogger.resetForTesting()
    }

    @After
    fun tearDown() {
        AppLogger.resetForTesting()
        unmockkAll()
    }

    @Test
    fun `priceRound用本轮真正产出价格的轮次_不是手动刷新不更新的lastSyncTime`() = runBlocking {
        val oldRoundMillis = 1_791_818_615_598L // 13:50 那轮
        val currentRoundMillis = 1_793_935_237_000L // 15:47 本轮
        syncPrefs.setLastSyncTimeMillis(oldRoundMillis)
        syncPrefs.recordPriceRound(
            roundId = 118_751_233,
            completedAtMillis = currentRoundMillis,
            successCount = 2,
            updatedAssetIds = setOf(1L, 2L)
        )

        val assets = listOf(
            stockAsset(id = 1L, balance = 10.0, price = 100.0),
            stockAsset(id = 2L, balance = 20.0, price = 50.0)
        )
        coEvery { assetDao.getAllAssets() } returns MutableStateFlow(assets)

        repository().createSnapshot(date)

        val logLine = snapshotWriteLog()
        assertTrue("priceRound 必须是本轮完成时刻: $logLine", logLine.contains("priceRound=$currentRoundMillis"))
        assertTrue("应带 roundId 便于对上轮次日志: $logLine", logLine.contains("roundId=118751233"))
        assertFalse("不能把 13:50 的旧轮写成当前血缘: $logLine", logLine.contains("priceRound=$oldRoundMillis"))
        assertTrue("全部资产本轮都取到新价时 staleAssets=0: $logLine", logLine.contains("staleAssets=0"))
        assertEquals(2000.0, rows.single().netAssets, 1e-6)
    }

    @Test
    fun `本轮未取到新价只能用旧价的资产记入staleAssets`() = runBlocking {
        syncPrefs.recordPriceRound(
            roundId = 99,
            completedAtMillis = 1_793_935_237_000L,
            successCount = 1,
            updatedAssetIds = setOf(1L)
        )
        val assets = listOf(
            stockAsset(id = 1L, balance = 10.0, price = 100.0),
            stockAsset(id = 2L, balance = 10.0, price = 100.0),
            deposit(id = 3L, balance = 500.0)
        )
        coEvery { assetDao.getAllAssets() } returns MutableStateFlow(assets)

        repository().createSnapshot(date)

        val logLine = snapshotWriteLog()
        assertTrue("本轮只有 1 只取到新价，另一只行情资产必须显式标 staleAssets=1: $logLine", logLine.contains("staleAssets=1"))
        assertEquals(2500.0, rows.single().netAssets, 1e-6)
    }

    @Test
    fun `同日多次写入以最后一次为准_同轮重复写合并_旧轮不覆盖新轮`() = runBlocking {
        val assets = MutableStateFlow(listOf(stockAsset(id = 1L, balance = 10.0, price = 100.0)))
        coEvery { assetDao.getAllAssets() } returns assets

        syncPrefs.recordPriceRound(roundId = 1, completedAtMillis = 1000L, successCount = 1, updatedAssetIds = setOf(1L))
        repository().createSnapshot(date)
        assertEquals(1, insertCount)
        assertEquals(1000.0, rows.single().netAssets, 1e-6)

        // 新轮次价格更新：同日覆盖为最新值，仍只留一行
        assets.value = listOf(stockAsset(id = 1L, balance = 10.0, price = 110.0))
        syncPrefs.recordPriceRound(roundId = 2, completedAtMillis = 2000L, successCount = 1, updatedAssetIds = setOf(1L))
        repository().createSnapshot(date)
        assertEquals("同日更新仍只有一行", 1, rows.size)
        assertEquals(2, insertCount)
        assertEquals(1100.0, rows.single().netAssets, 1e-6)
        assertEquals(2, syncPrefs.getLastSnapshotWriteLineage()?.roundId)
        assertEquals(2000L, syncPrefs.getLastSnapshotWriteLineage()?.roundAtMillis)

        // 同一价格轮次、金额未变：合并重复写入，不再 delete+insert
        repository().createSnapshot(date)
        assertEquals("同一价格轮次同值重复写入应被合并", 2, insertCount)
        assertEquals(1, rows.size)
        assertEquals(1100.0, rows.single().netAssets, 1e-6)

        // 迟到的旧轮血缘不能倒退覆盖新轮
        syncPrefs.recordPriceRound(roundId = 3, completedAtMillis = 1500L, successCount = 1, updatedAssetIds = setOf(1L))
        assertEquals(2000L, syncPrefs.getLastPriceRound()?.completedAtMillis)
        assertEquals(2, syncPrefs.getLastPriceRound()?.roundId)
    }

    private fun snapshotWriteLog(): String {
        val lines = AppLogger.recentQueuedLines(500)
        return lines.firstOrNull { it.contains("快照写入 ") }
            ?: error("没有找到快照写入日志，现有尾部日志: ${lines.takeLast(5).joinToString("\n")}")
    }

    private fun repository(): SnapshotRepository {
        val ctor = SnapshotRepository::class.java.getDeclaredConstructor(Context::class.java)
        ctor.isAccessible = true
        return ctor.newInstance(ctx)
    }

    private fun stockAsset(id: Long, balance: Double, price: Double) = Asset(
        id = id,
        name = "测试股票$id",
        type = AssetType.STOCK,
        symbol = "sh60000$id",
        account = "测试账户",
        balance = balance,
        purchasePrice = price,
        currentPrice = price
    )

    private fun deposit(id: Long, balance: Double) = Asset(
        id = id,
        name = "测试存款$id",
        type = AssetType.BANK_DEPOSIT,
        account = "测试账户",
        balance = balance
    )

    /** 支持 int/long/boolean/String/StringSet 的内存 SharedPreferences，覆盖血缘读写路径。 */
    private class FakePrefs : SharedPreferences {
        private val values = mutableMapOf<String, Any?>()

        override fun getString(key: String?, defValue: String?): String? =
            values[key] as? String ?: defValue

        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            (values[key] as? Set<String>)?.toMutableSet() ?: defValues

        override fun getInt(key: String?, defValue: Int): Int =
            values[key] as? Int ?: defValue

        override fun getLong(key: String?, defValue: Long): Long =
            values[key] as? Long ?: defValue

        override fun getFloat(key: String?, defValue: Float): Float =
            values[key] as? Float ?: defValue

        override fun getBoolean(key: String?, defValue: Boolean): Boolean =
            values[key] as? Boolean ?: defValue

        override fun contains(key: String?): Boolean = values.containsKey(key)

        override fun getAll(): MutableMap<String, Any?> = HashMap(values)

        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = mutableMapOf<String, Any?>()
            private val removals = mutableSetOf<String>()
            private var clearAll = false

            override fun putString(key: String?, value: String?): SharedPreferences.Editor =
                apply { if (key != null) pending[key] = value }

            override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor =
                apply { if (key != null) pending[key] = values?.toSet() }

            override fun putInt(key: String?, value: Int): SharedPreferences.Editor =
                apply { if (key != null) pending[key] = value }

            override fun putLong(key: String?, value: Long): SharedPreferences.Editor =
                apply { if (key != null) pending[key] = value }

            override fun putFloat(key: String?, value: Float): SharedPreferences.Editor =
                apply { if (key != null) pending[key] = value }

            override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor =
                apply { if (key != null) pending[key] = value }

            override fun remove(key: String?): SharedPreferences.Editor =
                apply { if (key != null) removals += key }

            override fun clear(): SharedPreferences.Editor = apply { clearAll = true }

            override fun commit(): Boolean {
                apply()
                return true
            }

            override fun apply() {
                if (clearAll) values.clear()
                removals.forEach { values.remove(it) }
                values.putAll(pending)
            }
        }

        override fun registerOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?
        ) = Unit

        override fun unregisterOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?
        ) = Unit
    }
}
