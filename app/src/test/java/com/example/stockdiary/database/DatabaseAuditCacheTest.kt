package com.example.stockdiary.database

import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

/**
 * 启动体检「每天最多一次」门控：成功才置日期，失败不置位，并缓存脏日期行数供历史页短路。
 */
class DatabaseAuditCacheTest {

    private val prefs = FakePrefs()
    private var today = LocalDate.of(2026, 1, 1)
    private val cache = DatabaseAuditCache(prefs) { today }

    @Test
    fun `成功体检后当天不再执行_次日重新执行`() {
        assertTrue(cache.shouldRunToday())
        val report = cache.runIfDue { DatabaseAuditReport() }
        assertEquals(0, report?.invalidSnapshotDates)
        assertFalse("当天已成功体检，门控应拦住第二次", cache.shouldRunToday())
        assertNull("当天第二次不调用体检回调", cache.runIfDue { error("不应执行") })
        assertEquals(0, cache.cachedInvalidSnapshotDates())

        today = LocalDate.of(2026, 1, 2)
        assertTrue("跨日后允许再体检一次", cache.shouldRunToday())
    }

    @Test
    fun `体检失败不置日期_下次启动仍会重试`() {
        assertTrue(cache.shouldRunToday())
        var failed = false
        try {
            cache.runIfDue { throw IllegalStateException("db busy") }
        } catch (e: IllegalStateException) {
            failed = true
        }
        assertTrue("异常应向上抛出，由启动流程记录日志", failed)
        assertTrue("失败不能置位门控，下次启动必须重试", cache.shouldRunToday())
        assertNull(cache.cachedInvalidSnapshotDates())

        // 重试成功后才置位并写入缓存
        cache.runIfDue { DatabaseAuditReport(invalidSnapshotDates = 0) }
        assertFalse(cache.shouldRunToday())
        assertEquals(0, cache.cachedInvalidSnapshotDates())
    }

    @Test
    fun `缓存记录脏日期行数_非零不短路`() {
        cache.runIfDue { DatabaseAuditReport(invalidSnapshotDates = 3) }
        assertEquals(3, cache.cachedInvalidSnapshotDates())
    }

    private class FakePrefs : SharedPreferences {
        private val values = mutableMapOf<String, Any?>()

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
            override fun putString(key: String?, value: String?) = apply { if (key != null) pending[key] = value }
            override fun putStringSet(key: String?, values: MutableSet<String>?) = apply {
                if (key != null) pending[key] = values
            }
            override fun putInt(key: String?, value: Int) = apply { if (key != null) pending[key] = value }
            override fun putLong(key: String?, value: Long) = apply { if (key != null) pending[key] = value }
            override fun putFloat(key: String?, value: Float) = apply { if (key != null) pending[key] = value }
            override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) pending[key] = value }
            override fun remove(key: String?) = apply { if (key != null) pending.remove(key) }
            override fun clear() = apply { pending.clear() }
            override fun commit(): Boolean { apply(); return true }
            override fun apply() { values.putAll(pending) }
        }

        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
    }
}
