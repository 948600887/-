package com.example.stockdiary.data.repository

import android.content.Context
import android.content.SharedPreferences
import com.example.stockdiary.common.DataMaintenanceGate
import io.mockk.every
import io.mockk.mockk
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * [DividendFetchStateStore] 折算日 / 拆分标记的备份读写往返（备份格式 v3 的 `prefs` 节）。
 *
 * 核心命题：
 * - 导出侧能把 prefs 里**全部**折算日与标记读出来，且 `split_` 与 `split_date_` 前缀重叠不串读；
 * - `clear()` 之后用导出的快照 [DividendFetchStateStore.restoreSplitDates] 能原样写回，
 *   跨实例可见，且**不受维护闸门早退影响**（恢复流程正是在闸门开着时调用它）；
 * - 格式不合法的条目读取时被排除、回填时被跳过，不抛错。
 */
class DividendFetchStateSplitBackupTest {

    private val prefs = FakePrefs()
    private val context = mockk<Context>(relaxed = true)
    private val store: DividendFetchStateStore

    init {
        // 必须先桩好 getSharedPreferences，再构造 store（构造函数会立即取 prefs）
        every { context.getSharedPreferences(any(), any()) } returns prefs
        store = DividendFetchStateStore(context)
    }

    @Before
    fun setUp() {
        DataMaintenanceGate.resetForTesting()
    }

    @After
    fun tearDown() {
        DataMaintenanceGate.resetForTesting()
    }

    @Test
    fun `导出侧读出全部折算日与标记_前缀重叠不串读`() {
        store.markSplitDate("sz161226", "2025-05-13")
        store.markSplitDate("fund_160719", "2024-01-31")
        // 只置过标记、没记过日期的标的
        store.markHasSplit("sz510300")

        val dates = store.readAllSplitDates()
        val flags = store.readAllSplitFlags()

        assertEquals(mapOf("sz161226" to "2025-05-13", "fund_160719" to "2024-01-31"), dates)
        // 记过折算日的标的同时带标记；`split_date_<symbol>` 不得被当成 `split_<symbol>` 误读
        assertEquals(mapOf("sz161226" to true, "fund_160719" to true, "sz510300" to true), flags)
        assertTrue("标记只导出 true，不得混入日期串", flags.values.all { it })
    }

    @Test
    fun `导出侧排除格式不合法的折算日与空标的`() {
        prefs.values["split_date_bad_shape"] = "2025/05/13"
        prefs.values["split_date_wrong_type"] = 20250513L
        prefs.values["split_date_"] = "2025-05-13"
        prefs.values["split_"] = true
        prefs.values["split_explicit_false"] = false
        // 其它簿记不进备份
        prefs.values["sz161226"] = 1L
        prefs.values["failed_sz161226"] = 2L
        store.markSplitDate("sz161226", "2025-05-13")

        assertEquals(mapOf("sz161226" to "2025-05-13"), store.readAllSplitDates())
        assertEquals(mapOf("sz161226" to true), store.readAllSplitFlags())
    }

    @Test
    fun `clear之后用导出快照回填_跨实例原样可读`() {
        store.markSplitDate("sz161226", "2025-05-13")
        store.markSplitDate("fund_160719", "2024-01-31")
        store.markHasSplit("sz510300")
        val dates = store.readAllSplitDates()
        val flags = store.readAllSplitFlags()

        // 模拟恢复流程：clearFetchState() 清掉整个 prefs，再回填
        store.clear()
        assertTrue(store.readAllSplitDates().isEmpty())
        assertTrue(store.readAllSplitFlags().isEmpty())
        assertNull(store.splitDate("sz161226"))

        store.restoreSplitDates(dates, flags)

        val reloaded = DividendFetchStateStore(context)
        assertEquals(dates, reloaded.readAllSplitDates())
        assertEquals(flags, reloaded.readAllSplitFlags())
        assertEquals("2025-05-13", reloaded.splitDate("sz161226"))
        assertTrue(reloaded.hasSplit("sz161226"))
        assertTrue(reloaded.hasSplit("sz510300"))
    }

    @Test
    fun `维护闸门打开时回填仍然生效_不受markSplitDate早退影响`() {
        // 对照：闸门开着时常规入口会早退
        DataMaintenanceGate.begin()
        store.markSplitDate("sz161226", "2025-05-13")
        assertNull(store.splitDate("sz161226"))

        store.restoreSplitDates(mapOf("sz161226" to "2025-05-13"), emptyMap())

        assertEquals("2025-05-13", store.splitDate("sz161226"))
        assertTrue(store.hasSplit("sz161226"))
    }

    @Test
    fun `回填时跳过非法条目_合法条目照常写入且不抛错`() {
        store.restoreSplitDates(
            dates = mapOf(
                "sz161226" to "2025-05-13",
                "bad_shape" to "2025/05/13",
                "" to "2025-05-13"
            ),
            flags = mapOf("sz510300" to true, "" to true, "false_one" to false)
        )

        assertEquals(mapOf("sz161226" to "2025-05-13"), store.readAllSplitDates())
        assertEquals(mapOf("sz161226" to true, "sz510300" to true), store.readAllSplitFlags())
        assertFalse(store.hasSplit("false_one"))
    }

    @Test
    fun `回填只写入给定条目_不触碰其它抓取簿记`() {
        prefs.values["sz161226"] = 1_700_000_000_000L
        prefs.values["failed_sz161226"] = 2L

        store.restoreSplitDates(mapOf("sz161226" to "2025-05-13"), emptyMap())

        assertEquals(1_700_000_000_000L, prefs.getLong("sz161226", 0L))
        assertEquals(2L, prefs.getLong("failed_sz161226", 0L))
    }

    /** 仅实现本测试用到的最小 SharedPreferences 语义（与 DividendFetchStateProvenanceTest 同款）。 */
    private class FakePrefs : SharedPreferences {
        val values = mutableMapOf<String, Any?>()

        override fun getAll(): MutableMap<String, *> = values
        override fun getString(key: String, defValue: String?): String? = values[key] as? String ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String, defValues: MutableSet<String>?): MutableSet<String>? =
            values[key] as? MutableSet<String> ?: defValues
        override fun getInt(key: String, defValue: Int): Int = values[key] as? Int ?: defValue
        override fun getLong(key: String, defValue: Long): Long = values[key] as? Long ?: defValue
        override fun getFloat(key: String, defValue: Float): Float = values[key] as? Float ?: defValue
        override fun getBoolean(key: String, defValue: Boolean): Boolean = values[key] as? Boolean ?: defValue
        override fun contains(key: String): Boolean = values.containsKey(key)
        override fun edit(): SharedPreferences.Editor = Editor()
        override fun registerOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?
        ) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?
        ) = Unit

        private inner class Editor : SharedPreferences.Editor {
            private val puts = mutableMapOf<String, Any?>()
            private val removes = mutableSetOf<String>()
            private var clearAll = false

            override fun putString(key: String, value: String?): SharedPreferences.Editor {
                puts[key] = value
                return this
            }

            override fun putStringSet(key: String, values: MutableSet<String>?): SharedPreferences.Editor {
                puts[key] = values
                return this
            }

            override fun putInt(key: String, value: Int): SharedPreferences.Editor {
                puts[key] = value
                return this
            }

            override fun putLong(key: String, value: Long): SharedPreferences.Editor {
                puts[key] = value
                return this
            }

            override fun putFloat(key: String, value: Float): SharedPreferences.Editor {
                puts[key] = value
                return this
            }

            override fun putBoolean(key: String, value: Boolean): SharedPreferences.Editor {
                puts[key] = value
                return this
            }

            override fun remove(key: String): SharedPreferences.Editor {
                removes.add(key)
                return this
            }

            override fun clear(): SharedPreferences.Editor {
                clearAll = true
                return this
            }

            override fun commit(): Boolean {
                if (clearAll) values.clear()
                removes.forEach { values.remove(it) }
                puts.forEach { (key, value) -> if (value == null) values.remove(key) else values[key] = value }
                return true
            }

            override fun apply() {
                commit()
            }
        }
    }
}
