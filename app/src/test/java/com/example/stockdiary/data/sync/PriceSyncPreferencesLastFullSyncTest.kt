package com.example.stockdiary.data.sync

import android.content.Context
import android.content.SharedPreferences
import com.example.stockdiary.common.MarketClock
import com.example.stockdiary.data.price.SyncResult
import com.example.stockdiary.data.price.isSyncResultCompleteForSnapshot
import com.example.stockdiary.data.repository.PriceSyncPreferencesManager
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkAll
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.time.LocalDate
import java.time.LocalDateTime

/**
 * 「最近一轮全量同步结果」的**日期归属**（P2-04）。
 *
 * 现场：前一日那一轮全量同步不完整（截断 / 全跳过 / 失败率过半）被持久化且永不过期，
 * 次日资产变更走 `SnapshotRepository.refreshTodayAfterAssetChange` 直接读到它 → 不重写
 * 当日快照；首页数字已变、历史页今日点不动，纯加密 / 存款组合能一直卡到手动刷新。
 * 修法：写入时带完成时刻，读取时只认「今天」那一轮，跨日按无记录回落（null）。
 *
 * 这里直接跑真实的 [PriceSyncPreferencesManager] + 内存 prefs（JVM 可跑），
 * 把「当日不完整仍否决 / 跨日不完整不否决」两条都钉死。
 */
class PriceSyncPreferencesLastFullSyncTest {

    private val fakePrefs = FakePrefs()
    private val ctx = mockk<Context>(relaxed = true)
    private lateinit var manager: PriceSyncPreferencesManager

    private val zone = MarketClock.zone

    private fun millisAt(date: String, hour: Int, minute: Int): Long =
        LocalDate.parse(date).atTime(hour, minute).atZone(zone).toInstant().toEpochMilli()

    @Before
    fun setUp() {
        every { ctx.applicationContext } returns ctx
        every { ctx.getSharedPreferences(any(), any()) } returns fakePrefs
        manager = PriceSyncPreferencesManager(ctx)
    }

    @After
    fun tearDown() {
        unmockkAll()
    }

    private fun truncatedResult() = SyncResult(
        successCount = 20,
        failedCount = 0,
        truncatedByTimeLimit = true
    )

    @Test
    fun `当日不完整_仍按记录否决`() {
        manager.setLastFullSyncResult(truncatedResult(), completedAtMillis = millisAt("2026-12-06", 21, 40))

        val read = manager.getLastFullSyncResult(LocalDate.of(2026, 12, 6))

        assertNotNull("当日那一轮必须读得到", read)
        assertEquals(20, read?.successCount)
        assertTrue("截断标记必须原样带出", read?.truncatedByTimeLimit == true)
        assertFalse(
            "当日不完整仍要否决落点（这条是原有保护，不能被 P2-04 顺手拆掉）",
            isSyncResultCompleteForSnapshot(read!!, LocalDateTime.of(2026, 12, 6, 21, 40))
        )
    }

    @Test
    fun `昨日的不完整记录_跨日按无记录回落_不否决今日`() {
        // 昨天 21:40 的全量轮被截断，今天 16:00 用户改完持仓再落点
        manager.setLastFullSyncResult(truncatedResult(), completedAtMillis = millisAt("2026-12-05", 21, 40))

        assertNull(
            "跨日的全量同步记录与今天这张快照无关，必须按无记录回落",
            manager.getLastFullSyncResult(LocalDate.of(2026, 12, 6))
        )
        assertNull(
            "隔了两天更不能算当日",
            manager.getLastFullSyncResult(LocalDate.of(2026, 12, 7))
        )
        assertNotNull(
            "但昨天自己那一天仍读得到（判定按日期，不是直接丢掉记录）",
            manager.getLastFullSyncResult(LocalDate.of(2026, 12, 5))
        )
    }

    @Test
    fun `跨零点的完成时刻按北京时间归日`() {
        // 23:56 起跑的补偿轮跨午夜 00:02 收尾：完成时刻落在 12-07 00:02（北京），
        // 那么它对 12-07 而言是「今天的记录」，对 12-06 不算。
        manager.setLastFullSyncResult(truncatedResult(), completedAtMillis = millisAt("2026-12-07", 0, 2))

        assertNotNull(manager.getLastFullSyncResult(LocalDate.of(2026, 12, 7)))
        assertNull(manager.getLastFullSyncResult(LocalDate.of(2026, 12, 6)))
    }

    @Test
    fun `老版本残留_只有计数没有时间戳_按无记录回落`() {
        // 老版本升级上来：五个计数字段还在，但没有 last_full_sync_at。
        // 不写时间戳的记录无法判断是哪一天的，按无记录回落（宁可走旧口径，也别用隔夜记录卡死今天）。
        fakePrefs.edit()
            .putInt("last_full_sync_success", 20)
            .putInt("last_full_sync_failed", 0)
            .putInt("last_full_sync_skipped", 0)
            .putInt("last_full_sync_stale_funds", 0)
            .putBoolean("last_full_sync_truncated", true)
            .apply()

        assertNull(manager.getLastFullSyncResult(LocalDate.of(2026, 12, 6)))
    }

    @Test
    fun `从未有过记录_返回null`() {
        assertNull(manager.getLastFullSyncResult(LocalDate.of(2026, 12, 6)))
    }

    @Test
    fun `默认today取北京时间今天`() {
        // 生产调用方（冷启动、快照写入的日志归因）不传 today，走默认值 MarketClock.today()。
        mockkObject(MarketClock)
        every { MarketClock.today() } returns LocalDate.of(2026, 12, 6)
        manager.setLastFullSyncResult(
            SyncResult(successCount = 5, failedCount = 0),
            completedAtMillis = millisAt("2026-12-06", 15, 30)
        )

        assertNotNull("当日的记录按默认日期必须读得到", manager.getLastFullSyncResult())
    }

    @Test
    fun `清理派生状态_一并清掉全量同步的时间戳`() {
        manager.setLastFullSyncResult(truncatedResult(), completedAtMillis = millisAt("2026-12-06", 21, 40))
        manager.clearDerivedSyncState()

        assertNull(
            "恢复备份后不留下旧数据集的完整记录（原来只清计数、新加的时间戳也必须一起清）",
            manager.getLastFullSyncResult(LocalDate.of(2026, 12, 6))
        )
    }

    @Test
    fun `写入默认完成时刻_按当前时刻归日`() {
        // 不传 completedAtMillis 时用当前时刻（默认参数），写入后当天必须读得到。
        manager.setLastFullSyncResult(SyncResult(successCount = 3, failedCount = 0))

        assertNotNull(manager.getLastFullSyncResult(MarketClock.today()))
    }

    @Test
    fun `一轮收尾合并写盘_只 apply 一次并写全所有键`() {
        manager.setConsecutiveFailureCount(2)
        manager.setLastErrorType("OLD_ERROR")
        fakePrefs.applyCount = 0

        val attempts = manager.applySyncRoundFinish(
            successNotifyAtMillis = 111L,
            lastSyncAtMillis = 222L,
            clearConsecutiveFailures = true,
            clearLastErrorType = true,
            closeRefresh = PriceSyncPreferencesManager.CloseRefreshPrefsUpdate.Attempt("2026-12-06")
        )

        assertEquals("一轮收尾只允许一次磁盘 apply", 1, fakePrefs.applyCount)
        assertEquals("首次补偿尝试计数为 1", 1, attempts)
        assertEquals(111L, manager.getLastSuccessNotifyTimeMillis())
        assertEquals(222L, manager.getLastSyncTimeMillis())
        assertEquals(0, manager.getConsecutiveFailureCount())
        assertNull(manager.getLastErrorType())
        assertEquals("2026-12-06", manager.getCloseRefreshAttemptDate())
        assertEquals(1, manager.getCloseRefreshAttemptCount())

        // 同日再次补偿尝试：计数递增仍只一次 apply
        fakePrefs.applyCount = 0
        val secondAttempts = manager.applySyncRoundFinish(
            closeRefresh = PriceSyncPreferencesManager.CloseRefreshPrefsUpdate.Attempt("2026-12-06")
        )
        assertEquals(1, fakePrefs.applyCount)
        assertEquals(2, secondAttempts)
        assertEquals(2, manager.getCloseRefreshAttemptCount())

        // 补偿完成：写完成时间 + 清尝试计数/日期，合并在一次 apply
        fakePrefs.applyCount = 0
        manager.applySyncRoundFinish(
            closeRefresh = PriceSyncPreferencesManager.CloseRefreshPrefsUpdate.Completed(999L)
        )
        assertEquals(1, fakePrefs.applyCount)
        assertEquals(999L, manager.getLastCloseRefreshTimeMillis())
        assertNull(manager.getCloseRefreshAttemptDate())
        assertEquals(0, manager.getCloseRefreshAttemptCount())
    }

    @Test
    fun `失败收尾一次 apply 同时写计数错误类型与时间`() {
        fakePrefs.applyCount = 0
        manager.recordSyncFailure("NETWORK", 333L, persistedFailureCount = 2)

        assertEquals(1, fakePrefs.applyCount)
        assertEquals(2, manager.getConsecutiveFailureCount())
        assertEquals("NETWORK", manager.getLastErrorType())
        assertEquals(333L, manager.getLastErrorTimeMillis())
    }

    /** 与 `PriceSyncLineageTest` 同款的内存 SharedPreferences（JVM 可跑，无需 Robolectric）。 */
    private class FakePrefs : SharedPreferences {
        private val values = mutableMapOf<String, Any?>()
        var applyCount: Int = 0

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
                applyCount++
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
