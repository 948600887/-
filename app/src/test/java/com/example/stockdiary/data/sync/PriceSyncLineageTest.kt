package com.example.stockdiary.data.sync

import android.content.Context
import android.content.SharedPreferences
import com.example.stockdiary.data.price.SyncResult
import com.example.stockdiary.data.repository.AssetRepository
import com.example.stockdiary.data.repository.PriceSyncPreferencesManager
import com.example.stockdiary.database.Asset
import com.example.stockdiary.database.AssetType
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkAll
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Test

/**
 * 价格轮次血缘（`priceRound` / `staleAssets`）产出侧回归。
 *
 * 真机现场：手动刷新 15:47 的轮次完成并落库，快照却写着 `priceRound=13:50`，
 * 因为旧实现读的是只由 Worker/冷启动推进的 `lastSyncTimeMillis`。这里钉住
 * 「同步引擎把轮次完成时刻 + 成功资产集合带进 SyncResult，协调器原样落账」。
 */
class PriceSyncLineageTest {

    private val fakePrefs = FakePrefs()
    private val prefCtx = mockk<Context>(relaxed = true)
    private lateinit var manager: PriceSyncPreferencesManager

    @Before
    fun setUp() {
        every { prefCtx.applicationContext } returns prefCtx
        every { prefCtx.getSharedPreferences(any(), any()) } returns fakePrefs
        manager = PriceSyncPreferencesManager(prefCtx)
        mockkObject(PriceSyncPreferencesManager)
        every { PriceSyncPreferencesManager.getInstance(any()) } returns manager
    }

    @After
    fun tearDown() {
        unmockkAll()
    }

    @Test
    fun `手动刷新轮次由协调器记入血缘_覆盖旧的lastSyncTime`() = runTest {
        manager.setLastSyncTimeMillis(1_791_818_615_598L)
        mockkObject(AssetSyncManager)
        coEvery {
            AssetSyncManager.syncAllAssets(any(), any(), any(), any(), any(), any(), any(), any(), any())
        } returns SyncResult(
            successCount = 2,
            failedCount = 0,
            roundId = 118_751_233,
            roundCompletedAtMillis = 1_793_935_237_000L,
            succeededAssetIds = setOf(10L, 11L)
        )

        PriceSyncCoordinator.sync(
            context = mockk<Context>(relaxed = true),
            repository = mockk<AssetRepository>(relaxed = true),
            request = PriceSyncRequest(
                scenario = SyncScenario.DASHBOARD_FULL_REFRESH,
                assets = listOf(
                    Asset(id = 10L, name = "A", type = AssetType.STOCK, account = "a"),
                    Asset(id = 11L, name = "B", type = AssetType.STOCK, account = "a")
                )
            )
        )

        val round = manager.getLastPriceRound()
        assertEquals(118_751_233, round?.roundId)
        assertEquals(1_793_935_237_000L, round?.completedAtMillis)
        assertEquals(2, round?.successCount)
        assertEquals(setOf(10L, 11L), round?.updatedAssetIds)
        assertFalse("同步结束后不得残留进行中标记", PriceSyncCoordinator.isFullSyncInProgress())
    }

    @Test
    fun `统计结果携带本轮完成时刻与成功资产ID`() {
        val stats = SyncRoundStats(roundId = 77, trigger = "test", totalCount = 2)
        stats.recordSuccess()
        stats.markSucceeded(1L)
        stats.recordSuccess()
        stats.markSucceeded(2L)

        val result = stats.toResult(elapsedMs = 12L, sourceStats = emptyList(), completedAtMillis = 123_456L)

        assertEquals(123_456L, result.roundCompletedAtMillis)
        assertEquals(setOf(1L, 2L), result.succeededAssetIds)
    }

    @Test
    fun `零成功轮次不覆盖上一轮真实产出价格的血缘`() {
        manager.recordPriceRound(roundId = 5, completedAtMillis = 2000L, successCount = 1, updatedAssetIds = setOf(1L))
        manager.recordPriceRound(roundId = 6, completedAtMillis = 3000L, successCount = 0, updatedAssetIds = emptySet())

        val round = manager.getLastPriceRound()
        assertEquals("全跳过/全失败没有产出新价，仍需归因到上一轮真正产价的轮次", 2000L, round?.completedAtMillis)
        assertEquals(5, round?.roundId)
    }

    private class FakePrefs : SharedPreferences {
        private val values = mutableMapOf<String, Any?>()

        override fun getString(key: String?, defValue: String?): String? =
            values[key] as? String ?: defValue

        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            (values[key] as? Set<String>)?.toMutableSet() ?: defValues

        override fun getInt(key: String?, defValue: Int): Int = values[key] as? Int ?: defValue

        override fun getLong(key: String?, defValue: Long): Long = values[key] as? Long ?: defValue

        override fun getFloat(key: String?, defValue: Float): Float = values[key] as? Float ?: defValue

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
