package com.example.stockdiary.data.prefs

import android.content.Context
import android.content.SharedPreferences
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * `QuoteAsOfStore.markAll`：一轮价格落库的 as-of 日期合并为一次 apply，且删资产 remove 生效。
 */
class QuoteAsOfStoreTest {

    private val prefs = FakePrefs()
    private val store: QuoteAsOfStore = run {
        val context = mockk<Context> {
            every { applicationContext } returns this
            every { getSharedPreferences(any(), any()) } returns prefs
        }
        val ctor = QuoteAsOfStore::class.java.getDeclaredConstructor(Context::class.java)
        ctor.isAccessible = true
        ctor.newInstance(context)
    }

    @Test
    fun `markAll 多标的合并为一次 apply`() {
        prefs.applyCount = 0
        store.markAll(mapOf("sh600519" to "2026-12-31", "sz000001" to " 2026-12-31 ", "sh000001" to ""))
        assertEquals("一轮只允许一次 apply", 1, prefs.applyCount)
        assertEquals("2026-12-31", prefs.getString("sh600519", null))
        assertEquals("2026-12-31", prefs.getString("sz000001", null))
        assertNull("空日期不写入", prefs.getString("sh000001", null))
    }

    @Test
    fun `markAll 空对象不写盘`() {
        prefs.applyCount = 0
        store.markAll(emptyMap())
        assertEquals(0, prefs.applyCount)
    }

    @Test
    fun `remove 清掉单个symbol的as-of记录`() {
        store.markAll(mapOf("sh600519" to "2026-12-31"))
        prefs.applyCount = 0
        store.remove("sh600519")
        assertEquals(1, prefs.applyCount)
        assertFalse(prefs.contains("sh600519"))
    }

    private class FakePrefs : SharedPreferences {
        private val values = mutableMapOf<String, Any?>()
        var applyCount: Int = 0

        override fun getString(key: String?, defValue: String?): String? = values[key] as? String ?: defValue
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? = defValues
        override fun getInt(key: String?, defValue: Int): Int = values[key] as? Int ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = values[key] as? Long ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = values[key] as? Float ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = values[key] as? Boolean ?: defValue
        override fun contains(key: String?): Boolean = values.containsKey(key)
        override fun getAll(): MutableMap<String, Any?> = HashMap(values)

        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = mutableMapOf<String, Any?>()
            private val removals = mutableSetOf<String>()
            override fun putString(key: String?, value: String?) = apply { if (key != null) pending[key] = value }
            override fun putStringSet(key: String?, values: MutableSet<String>?) = apply {
                if (key != null) pending[key] = values
            }
            override fun putInt(key: String?, value: Int) = apply { if (key != null) pending[key] = value }
            override fun putLong(key: String?, value: Long) = apply { if (key != null) pending[key] = value }
            override fun putFloat(key: String?, value: Float) = apply { if (key != null) pending[key] = value }
            override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) pending[key] = value }
            override fun remove(key: String?) = apply { if (key != null) removals += key }
            override fun clear() = apply { removals += values.keys }
            override fun commit(): Boolean { apply(); return true }
            override fun apply() {
                applyCount++
                removals.forEach { values.remove(it) }
                values.putAll(pending)
            }
        }

        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
    }
}
