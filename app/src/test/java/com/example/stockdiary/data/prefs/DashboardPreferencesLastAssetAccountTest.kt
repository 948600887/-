package com.example.stockdiary.data.prefs

import android.content.Context
import android.content.SharedPreferences
import com.example.stockdiary.database.AssetType
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「添加资产」账户记忆的持久化契约：按 [AssetType] 分键、互不串值。
 *
 * 回归点：旧实现只有一个全局 `last_asset_account`，上次以「币安」存了加密货币后，
 * 再新增基金/股票时账户框仍预填币安，用户不留意直接保存就落成 account="币安"，
 * 持仓页于是出现多个同名账户头。这里钉住新键的分类型隔离，以及「不再回退旧全局键」。
 *
 * 内存版 SharedPreferences：不引入 Robolectric，又能驱动真实的 Manager 逻辑。
 */
class DashboardPreferencesLastAssetAccountTest {

    /** 全类型内存版 SharedPreferences：apply 立即生效，行为贴近真机 */
    private class FakePrefs : SharedPreferences {
        val values = LinkedHashMap<String, Any?>()

        override fun getAll(): MutableMap<String, Any?> = LinkedHashMap(values)

        override fun getString(key: String?, defValue: String?): String? =
            if (values.containsKey(key)) values[key] as? String else defValue

        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            (values[key] as? Set<String>)?.toMutableSet() ?: defValues

        override fun getInt(key: String?, defValue: Int): Int = values[key] as? Int ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = values[key] as? Long ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = values[key] as? Float ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean =
            values[key] as? Boolean ?: defValue

        override fun contains(key: String?): Boolean = values.containsKey(key)
        override fun edit(): SharedPreferences.Editor = FakeEditor(values)

        override fun registerOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?
        ) = Unit

        override fun unregisterOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?
        ) = Unit
    }

    private class FakeEditor(private val values: MutableMap<String, Any?>) : SharedPreferences.Editor {
        private val pending = LinkedHashMap<String, Any?>()
        private var cleared = false

        override fun putString(key: String, value: String?): SharedPreferences.Editor {
            pending[key] = value
            return this
        }

        override fun putStringSet(key: String, value: MutableSet<String>?): SharedPreferences.Editor {
            pending[key] = value?.toSet()
            return this
        }

        override fun putInt(key: String, value: Int): SharedPreferences.Editor {
            pending[key] = value
            return this
        }

        override fun putLong(key: String, value: Long): SharedPreferences.Editor {
            pending[key] = value
            return this
        }

        override fun putFloat(key: String, value: Float): SharedPreferences.Editor {
            pending[key] = value
            return this
        }

        override fun putBoolean(key: String, value: Boolean): SharedPreferences.Editor {
            pending[key] = value
            return this
        }

        override fun remove(key: String): SharedPreferences.Editor {
            pending[key] = null
            return this
        }

        override fun clear(): SharedPreferences.Editor {
            cleared = true
            return this
        }

        override fun commit(): Boolean {
            flush()
            return true
        }

        override fun apply() = flush()

        /** 语义对齐真机：clear 先清整张表，再套用本次 remove/put */
        private fun flush() {
            if (cleared) values.clear()
            pending.forEach { (key, value) ->
                if (value == null) values.remove(key) else values[key] = value
            }
            pending.clear()
            cleared = false
        }
    }

    private fun managerWith(prefs: FakePrefs): DashboardPreferencesManager {
        val context = mockk<Context>()
        every { context.getSharedPreferences(any(), any()) } returns prefs
        return DashboardPreferencesManager(context)
    }

    @Test
    fun `加密货币存币安后股票与基金读不到_不串账户`() {
        val prefs = FakePrefs()
        val manager = managerWith(prefs)

        manager.saveLastAssetAccount(AssetType.CRYPTO, "币安")
        assertEquals("币安", manager.loadLastAssetAccount(AssetType.CRYPTO))
        assertEquals("", manager.loadLastAssetAccount(AssetType.STOCK))
        assertEquals("", manager.loadLastAssetAccount(AssetType.FUND))
        // 新键写入不再碰旧全局键，老用户的残留值也不会回来污染其它类型
        assertFalse(prefs.values.containsKey("last_asset_account"))

        manager.saveLastAssetAccount(AssetType.STOCK, "华泰证券")
        manager.saveLastAssetAccount(AssetType.FUND, "天天基金")
        assertEquals("华泰证券", manager.loadLastAssetAccount(AssetType.STOCK))
        assertEquals("天天基金", manager.loadLastAssetAccount(AssetType.FUND))
        assertEquals("币安", manager.loadLastAssetAccount(AssetType.CRYPTO))

        // 同类型再存一次覆盖旧值，但不能波及其它类型
        manager.saveLastAssetAccount(AssetType.CRYPTO, "币安小号")
        assertEquals("币安小号", manager.loadLastAssetAccount(AssetType.CRYPTO))
        assertEquals("华泰证券", manager.loadLastAssetAccount(AssetType.STOCK))
        assertEquals("天天基金", manager.loadLastAssetAccount(AssetType.FUND))
    }

    @Test
    fun `全部资产类型各自独立存储_键不会互相覆盖`() {
        val manager = managerWith(FakePrefs())
        val accounts = AssetType.entries.associateWith { "账户-${it.name}" }

        accounts.forEach { (type, account) -> manager.saveLastAssetAccount(type, account) }

        accounts.forEach { (type, account) ->
            assertEquals("$type 的账户记忆被其它类型覆盖", account, manager.loadLastAssetAccount(type))
        }
    }

    @Test
    fun `同类型读写往返保真并去掉首尾空白`() {
        val manager = managerWith(FakePrefs())

        manager.saveLastAssetAccount(AssetType.FUND, "  招商银行  ")
        assertEquals("招商银行", manager.loadLastAssetAccount(AssetType.FUND))
    }

    @Test
    fun `新键为空时不回退旧全局键_不把别的类型账户带进来`() {
        val prefs = FakePrefs()
        prefs.values["last_asset_account"] = "老账户"
        val manager = managerWith(prefs)

        // 旧全局键无法区分资产类型，回退等于把别的类型账户静默带进来；
        // 该类型没有记录时一律留空，交给候选列表让用户自己选。
        assertEquals("", manager.loadLastAssetAccount(AssetType.STOCK))
        assertEquals("", manager.loadLastAssetAccount(AssetType.FUND))
        assertEquals("", manager.loadLastAssetAccount(AssetType.CRYPTO))

        manager.saveLastAssetAccount(AssetType.STOCK, "新账户")
        assertEquals("新账户", manager.loadLastAssetAccount(AssetType.STOCK))
        assertEquals("", manager.loadLastAssetAccount(AssetType.FUND))
        assertEquals("旧全局键只读不写、也不参与任何类型", "老账户", prefs.values["last_asset_account"])
    }

    @Test
    fun `空白账户不写入记忆_旧值保留`() {
        val prefs = FakePrefs()
        val manager = managerWith(prefs)

        manager.saveLastAssetAccount(AssetType.STOCK, "   ")
        assertFalse("空白账户不应创建分类型键", prefs.values.containsKey("last_asset_account_STOCK"))
        assertEquals("", manager.loadLastAssetAccount(AssetType.STOCK))

        manager.saveLastAssetAccount(AssetType.STOCK, "华泰证券")
        manager.saveLastAssetAccount(AssetType.STOCK, "\t\n ")
        assertEquals("已有记忆不应被空白输入抹掉", "华泰证券", manager.loadLastAssetAccount(AssetType.STOCK))
    }

    @Test
    fun `撞码选择按6位代码全局记忆_不同类型的代码互不影响`() {
        val prefs = FakePrefs()
        val manager = managerWith(prefs)

        assertEquals("没选过时应返回 null，触发一次询问", null, manager.loadAmbiguousCodeChoice("127110"))
        manager.saveAmbiguousCodeChoice("127110", AssetType.STOCK)
        manager.saveAmbiguousCodeChoice("110022", AssetType.FUND)

        assertEquals(AssetType.STOCK, manager.loadAmbiguousCodeChoice("127110"))
        assertEquals(AssetType.FUND, manager.loadAmbiguousCodeChoice("110022"))
        assertEquals("未记录过的代码不能被别的选择串值", null, manager.loadAmbiguousCodeChoice("128456"))

        // 与账户记忆共用同一个 prefs 文件，但键互不重叠
        assertFalse(prefs.values.keys.any { it.startsWith("last_asset_account_") })
    }

    @Test
    fun `撞码选择只接受股票与基金_非法存档值退化为null`() {
        val prefs = FakePrefs()
        val manager = managerWith(prefs)

        // 非 STOCK/FUND 不写入
        manager.saveAmbiguousCodeChoice("127110", AssetType.CRYPTO)
        assertEquals(null, manager.loadAmbiguousCodeChoice("127110"))

        // 存档被跨版本/备份还原写坏时只退化为再问一次，不能崩
        prefs.values["ambiguous_code_choice_127110"] = "BROKEN"
        assertEquals(null, manager.loadAmbiguousCodeChoice("127110"))
    }
}
