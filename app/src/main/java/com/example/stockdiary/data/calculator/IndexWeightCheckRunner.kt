package com.example.stockdiary.data.calculator

import com.example.stockdiary.network.CsiIndexApi
import com.example.stockdiary.network.FundHoldingParser
import com.example.stockdiary.utils.AppLogger
import com.example.stockdiary.utils.StockCodeManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 指数权重对账的执行器（阶段 3）：**整段跑在 [Dispatchers.IO]**。
 *
 * ## 为什么必须自己切线程（2026-12-19 线上 P0）
 *
 * 对账链路是阻塞式 OkHttp（档案页 HTML、指数搜索 JSON、xls 字节），原先直接挂在
 * `viewModelScope`（Main）上执行，真机三条 `NetworkOnMainThreadException`
 * （jbgk_110008 / 004475 / 007467）之后整轮对账静默归零。切到 IO 是这条链路
 * 唯一正确的执行上下文；ViewModel 里不要再用 `withContext` 包外面，入口就这一个。
 *
 * ## 三条硬约束
 *
 * 1. 只取**半年报/年报全量快照**——季报/前十大只有 20%~28% 覆盖，和指数权重比出来的
 *    偏差没有意义；
 * 2. 最多 [MAX_CHECKS] 只，按「场内 ETF 优先 + 基金市值降序」选：场内 ETF 跟踪指数
 *    最明确，市值大的对页面影响最大；
 * 3. 失败即跳过——映射不到（深证/国证指数、非指数基金）或下载失败都不提示，
 *    绝不把对账失败暴露成页面错误。
 */
internal object IndexWeightCheckRunner {

    private const val TAG = "IndexWeightCheck"

    /** 每轮最多对几只基金做对账：每只要 1 次档案页 + 1 次指数搜索 + 1 份 xls。 */
    const val MAX_CHECKS = 3

    /**
     * @param snapshots 基金归一键 → 合并后的快照（调用方传**未做联接替换**的那份）
     * @param marketValueByKey 基金归一键 → 基金市值（CNY），用于「市值大优先」
     * @param resolve 取数注入点（单测替换成假映射），默认走 [CsiIndexApi]
     */
    suspend fun run(
        snapshots: Map<String, FundHoldingParser.Snapshot>,
        marketValueByKey: Map<String, Double> = emptyMap(),
        resolve: suspend (String) -> CsiIndexApi.Resolution? = { CsiIndexApi.resolve(it) }
    ): List<IndexWeightReconciler.Check> = withContext(Dispatchers.IO) {
        val targets = snapshots.entries
            // 空表快照（档案明确无持仓）没有可比对的持仓，别占掉 3 个名额。
            .filter { (_, snapshot) -> snapshot.isFullHoldings && snapshot.hasHoldings }
            .sortedWith(
                compareByDescending<Map.Entry<String, FundHoldingParser.Snapshot>> {
                    isOnExchange(it.key)
                }.thenByDescending { marketValueByKey[it.key] ?: 0.0 }
            )
            .take(MAX_CHECKS)
        if (targets.isEmpty()) return@withContext emptyList()

        val checks = ArrayList<IndexWeightReconciler.Check>(targets.size)
        targets.forEach { (key, snapshot) ->
            try {
                val requestCode = StockCodeManager.fundRequestCode(key)
                if (requestCode.isEmpty()) return@forEach
                val resolution = resolve(requestCode) ?: return@forEach
                val check = IndexWeightReconciler.compare(
                    snapshot = snapshot,
                    fundKey = key,
                    indexCode = resolution.index.indexCode,
                    indexName = resolution.index.indexName,
                    weightDate = resolution.table.weightDate,
                    indexWeights = resolution.table.constituents
                )
                if (check != null) checks += check
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLogger.v("指数权重对账跳过: $key ${e.message}", TAG)
            }
        }
        checks
    }

    /** 场内（仅 sh/sz 前缀；bj 场内基金不在对账口径内）：跟踪指数最明确，对账价值高于同名场外份额。 */
    private fun isOnExchange(key: String): Boolean =
        key.startsWith("sh") || key.startsWith("sz")
}
