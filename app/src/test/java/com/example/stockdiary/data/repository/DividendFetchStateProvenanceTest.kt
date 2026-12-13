package com.example.stockdiary.data.repository

import android.content.Context
import android.content.SharedPreferences
import com.example.stockdiary.data.dividend.DividendRecord
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [DividendFetchStateStore] 侧车溯源回归。
 *
 * 核心命题：
 * - 溯源记录（source / 时间 / 页面指纹 / 观测代码 / 当次记录）能完整往返；
 * - 同一指纹能批量捞出所有共享该页面的 symbol（串页纠错入口）；
 * - 空指纹不被当成「同一页」；clear 会一并清掉溯源。
 */
class DividendFetchStateProvenanceTest {

    private val prefs = FakePrefs()
    private val context = mockk<Context>(relaxed = true)
    private val store: DividendFetchStateStore

    init {
        // 必须先桩好 getSharedPreferences，再构造 store（构造函数会立即取 prefs）
        every { context.getSharedPreferences(any(), any()) } returns prefs
        store = DividendFetchStateStore(context)
    }

    private fun record(exDate: String, amount: String) = DividendRecord(
        exDividendDate = exDate,
        dividendPerShare = amount,
        announceDate = "2024-05-10",
        fiscalYear = exDate.take(4),
        paymentDate = "2024-05-20"
    )

    @Test
    fun `溯源记录可完整回读`() {
        store.recordProvenance(
            DividendProvenance(
                symbol = "sz161226",
                source = "eastmoney_fhsp",
                fetchedAt = 1_700_000_000_000L,
                pageFingerprint = "fp-001",
                observedCode = "009451",
                records = listOf(record("2024-05-13", "0.5"), record("2023-05-13", "0.4"))
            )
        )

        val loaded = store.provenance("sz161226")
        assertNotNull(loaded)
        assertEquals("eastmoney_fhsp", loaded!!.source)
        assertEquals(1_700_000_000_000L, loaded.fetchedAt)
        assertEquals("fp-001", loaded.pageFingerprint)
        assertEquals("009451", loaded.observedCode)
        assertEquals(2, loaded.records.size)
        assertEquals("2024-05-13", loaded.records[0].exDividendDate)
        assertEquals("0.5", loaded.records[0].dividendPerShare)
        assertEquals("2024-05-20", loaded.records[0].paymentDate)
    }

    @Test
    fun `同一指纹批量捞出所有被污染标的`() {
        store.recordProvenance(
            DividendProvenance("sz161226", "eastmoney_fhsp", 1L, "fp-bad", "009451", emptyList())
        )
        store.recordProvenance(
            DividendProvenance("fund_160719", "eastmoney_fhsp", 2L, "fp-bad", "007161", emptyList())
        )
        store.recordProvenance(
            DividendProvenance("sz110011", "eastmoney_fhsp", 3L, "fp-good", "110011", emptyList())
        )

        val hit = store.findByFingerprint("fp-bad")
        assertEquals(2, hit.size)
        assertTrue(hit.all { it.pageFingerprint == "fp-bad" })
        assertTrue(hit.any { it.symbol == "sz161226" })
        assertTrue(hit.any { it.symbol == "fund_160719" })
    }

    @Test
    fun `空指纹不匹配任何记录`() {
        store.recordProvenance(
            DividendProvenance("sz161226", "eastmoney_fhsp", 1L, null, null, emptyList())
        )

        assertTrue(store.findByFingerprint("").isEmpty())
        assertTrue(store.findByFingerprint("   ").isEmpty())
        assertNull(store.provenance("sz160719"))
    }

    @Test
    fun `清空状态时一并清掉溯源`() {
        store.recordProvenance(
            DividendProvenance("sz161226", "eastmoney_fhsp", 1L, "fp-001", "161226", emptyList())
        )
        assertNotNull(store.provenance("sz161226"))

        store.clear()

        assertNull(store.provenance("sz161226"))
        assertTrue(store.allProvenance().isEmpty())
    }

    @Test
    fun `拆分标记只写不清_可跨实例读取`() {
        assertFalse(store.hasSplit("sz260101"))

        store.markHasSplit("sz260101")

        assertTrue(store.hasSplit("sz260101"))
        // 另起一个实例（模拟下次启动）仍能读到；没有把 true 洗回 false 的入口
        assertTrue(DividendFetchStateStore(context).hasSplit("sz260101"))
    }

    /** 仅实现本测试用到的最小 SharedPreferences 语义。 */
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
