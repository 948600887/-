package com.example.stockdiary.data.price

import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException

/**
 * 派生缓存清理门面：把「清哪些价格 / 基金缓存」的知识从 UI 层收回数据层。
 *
 * 之前 SettingsViewModel 直接调用 StockDataManager / SinaStockAPI / UnifiedPriceService /
 * FundAPI 的清除方法：设置页因此认识了四个数据源单例，新增一种派生缓存就得改界面层，
 * 也无法在单测里替换清理实现。现在只依赖本接口。
 */
interface PriceCacheMaintenance {
    suspend fun clearDerivedCaches()
}

/**
 * 派生缓存清理**注册表**。
 *
 * 各缓存层在自己的初始化处登记清理动作（key 幂等覆盖），
 * [DefaultPriceCacheMaintenance] 只负责统一遍历——新增一层缓存不必再改维护类。
 * 单项失败不影响其余；**取消必须原样上抛**（不得像 `runCatching` 那样吞掉）。
 */
object PriceCacheClearRegistry {

    private val clearers = ConcurrentHashMap<String, suspend () -> Unit>()

    /** 登记某个缓存层的清理动作；同 key 覆盖，重复初始化不会重复清理。 */
    fun register(key: String, clearer: suspend () -> Unit) {
        clearers[key] = clearer
    }

    /** 按 key 排序后逐项清理，保证清缓存顺序稳定。 */
    internal suspend fun clearAll() {
        clearers.toSortedMap().values.forEach { clearer ->
            try {
                clearer()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // 与旧 runCatching 语义一致：单项失败静默跳过，继续清下一项
            }
        }
    }

    /** 测试专用：清空登记，避免用例之间互相污染。 */
    internal fun resetForTesting() {
        clearers.clear()
    }
}

/**
 * 生产实现：遍历 [PriceCacheClearRegistry] 中已登记的清理动作。
 */
class DefaultPriceCacheMaintenance : PriceCacheMaintenance {
    override suspend fun clearDerivedCaches() {
        PriceCacheClearRegistry.clearAll()
    }
}
