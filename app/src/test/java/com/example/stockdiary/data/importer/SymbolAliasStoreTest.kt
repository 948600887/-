package com.example.stockdiary.data.importer

import android.content.Context
import android.content.SharedPreferences
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * SymbolAliasStore：损坏 JSON 清空、trimToLimit 淘汰最早条目、归一化键读写去重。
 *
 * 用内存版 SharedPreferences（不依赖 Android 运行时），通过反射拿私有构造器，
 * 避免污染 getInstance 单例。
 */
class SymbolAliasStoreTest {

    private val prefs = InMemorySharedPreferences()

    private val store: SymbolAliasStore by lazy {
        val context = mockk<Context>()
        every { context.applicationContext } returns context
        every { context.getSharedPreferences(any(), any()) } returns prefs
        val ctor = SymbolAliasStore::class.java.getDeclaredConstructor(Context::class.java)
        ctor.isAccessible = true
        ctor.newInstance(context)
    }

    private fun rawJson(): String? = prefs.getString("name_to_symbol", null)

    @Test
    fun `损坏 JSON 读取时清空存储且返回空表`() {
        prefs.putRaw("name_to_symbol", "{这不是合法 JSON")
        assertTrue(store.all().isEmpty())
        assertEquals("坏数据必须从磁盘移除，避免每次读取都重新解析失败", null, rawJson())
        assertTrue(store.allRaw().isEmpty())
    }

    @Test
    fun `JSON 类型不符也按损坏清空`() {
        prefs.putRaw("name_to_symbol", "[1,2,3]")
        assertTrue(store.all().isEmpty())
        assertEquals(null, rawJson())
    }

    @Test
    fun `put 与归一化键_空白差异不产生重复条目`() {
        assertTrue(store.put("中证 红利", "sh510880"))
        assertEquals("sh510880", store.all()["中证红利"])
        // 已存在的归一化键：不同空白/全角空格不重复写，也不返回变化
        assertFalse(store.put("中证红利", "sh510880"))
        assertFalse(store.put(" 中证　红利 ", "sh510880"))
        assertEquals(1, store.allRaw().size)
    }

    @Test
    fun `put 同一归一化键新代码覆盖旧条目且保留最新位置`() {
        assertTrue(store.put("贵州 茅台", "sh600519"))
        assertTrue(store.put("贵州茅台", "sh600520"))

        assertEquals(1, store.allRaw().size)
        assertEquals("sh600520", store.all()["贵州茅台"])
    }

    @Test
    fun `all 对历史未归一化键做归一化并过滤空白`() {
        prefs.putRaw(
            "name_to_symbol",
            """{"中证 红利":"sh510880","  ":"sz000001","*ST 测试":"sz000002","贵州茅台":"sh600519"}"""
        )

        val all = store.all()
        assertEquals("sh510880", all["中证红利"])
        assertEquals("sz000002", all["st测试"])
        assertEquals("sh600519", all["贵州茅台"])
        assertFalse(all.containsKey(""))
        assertEquals("raw 视图保持磁盘原始键", 4, store.allRaw().size)
    }

    @Test
    fun `put 拒绝空白名称或空白代码`() {
        assertFalse(store.put("   ", "sh600519"))
        assertFalse(store.put("贵州茅台", "   "))
        assertEquals(null, rawJson())
        assertTrue(store.all().isEmpty())
    }

    @Test
    fun `remove 按归一化名删除条目`() {
        store.put("中证红利", "sh510880")
        store.put("贵州茅台", "sh600519")

        store.remove("中证 红利")
        assertFalse(store.all().containsKey("中证红利"))
        assertEquals("sh600519", store.all()["贵州茅台"])

        store.remove("不存在")
        assertEquals(1, store.allRaw().size)
    }

    @Test
    fun `trimToLimit 超过 1000 条淘汰最早条目并保留最新`() {
        val entries = (0 until 1000).joinToString(",") { "\"n$it\":\"s$it\"" }
        prefs.putRaw("name_to_symbol", "{$entries}")

        assertTrue(store.put("n1000", "s1000"))

        val raw = store.allRaw()
        assertEquals(1000, raw.size)
        assertFalse("最早条目 n0 应被淘汰", raw.containsKey("n0"))
        assertTrue("被淘汰一条后次早条目 n1 仍在窗口内", raw.containsKey("n1"))
        assertTrue("最新条目必须保留", raw.containsKey("n1000"))
        assertTrue("尾部上一条 n999 必须保留", raw.containsKey("n999"))
    }

    @Test
    fun `超过上限一次淘汰多条仍保留最后 1000 条`() {
        val entries = (0 until 1005).joinToString(",") { "\"n$it\":\"s$it\"" }
        prefs.putRaw("name_to_symbol", "{$entries}")

        assertTrue(store.put("new", "sh600000"))

        val raw = store.allRaw()
        assertEquals(1000, raw.size)
        assertFalse(raw.containsKey("n5"))
        assertTrue(raw.containsKey("n6"))
        assertTrue(raw.containsKey("new"))
    }

    /** 极简内存 SharedPreferences：只实现 SymbolAliasStore 用到的 getString/edit。 */
    private class InMemorySharedPreferences : SharedPreferences {
        private val map = mutableMapOf<String, String?>()

        fun putRaw(key: String, value: String?) {
            map[key] = value
        }

        override fun getAll(): MutableMap<String, *> = map.toMutableMap()
        override fun getString(key: String?, defValue: String?): String? = map[key] ?: defValue
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? = defValues
        override fun getInt(key: String?, defValue: Int): Int = defValue
        override fun getLong(key: String?, defValue: Long): Long = defValue
        override fun getFloat(key: String?, defValue: Float): Float = defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = defValue
        override fun contains(key: String?): Boolean = map.containsKey(key)
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            override fun putString(key: String?, value: String?): SharedPreferences.Editor {
                map[key ?: ""] = value
                return this
            }
            override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor = this
            override fun putInt(key: String?, value: Int): SharedPreferences.Editor = this
            override fun putLong(key: String?, value: Long): SharedPreferences.Editor = this
            override fun putFloat(key: String?, value: Float): SharedPreferences.Editor = this
            override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor = this
            override fun remove(key: String?): SharedPreferences.Editor {
                map.remove(key)
                return this
            }
            override fun clear(): SharedPreferences.Editor {
                map.clear()
                return this
            }
            override fun commit(): Boolean = true
            override fun apply() = Unit
        }
    }
}
