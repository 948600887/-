package com.example.stockdiary.data.price

import com.example.stockdiary.common.ApiManager
import com.example.stockdiary.common.SourceIds
import com.example.stockdiary.network.EastmoneySkillApi

/**
 * 行情数据源的**唯一配置表**。
 *
 * ## 为什么要有它
 *
 * 候选顺序此前散在三处各写一遍：逐标的 [StockDataManager.candidateSourceNames]、批量预取
 * （`UnifiedPriceService.prewarmStockPrices` 直接写死新浪）、数据源体检
 * （`DataSourceHealthChecker.checkAllHealth` 自己再排一遍「妙想→新浪→腾讯」）。
 * 三处只要有一处漏改，就会出现「逐标的自动降级到腾讯，批量却还在打新浪」这种
 * 自相矛盾的诊断。
 *
 * ## 顺序规则
 *
 * 顺序由「哪些源已配置」决定，不读用户偏好：
 * 妙想 Skill 只有配置了 API Key 才参与（没 Key 时白试一次还会污染源级熔断计数）；
 * 新浪、腾讯始终参与。批量只挑**第一个已配置且支持批量**的源，所以当前恒为新浪——
 * 但这是配置表算出来的，不是调用点里另写了一遍。
 */
internal object PriceSourceCatalog {

    /**
     * 一个股票/场内基金行情源。
     *
     * @param supportsBatch 是否提供真正的批量端点（一次请求多代码）。妙想与腾讯只能逐只问，
     *        批量预取挑源时必须跳过，否则会把「一批」退化成 N 次单标的请求。
     */
    internal data class StockSourceSpec(
        val apiName: String,
        val sourceId: String,
        val supportsBatch: Boolean,
        val isConfigured: () -> Boolean
    )

    /** 固定顺序：妙想（需 Key）→ 新浪 → 腾讯。 */
    private val STOCK_SOURCES = listOf(
        StockSourceSpec(
            apiName = ApiManager.API_SKILL,
            sourceId = SourceIds.EASTMONEY_SKILL,
            supportsBatch = false,
            isConfigured = { EastmoneySkillApi.isApiKeyConfigured() }
        ),
        StockSourceSpec(
            apiName = ApiManager.API_SINA,
            sourceId = SourceIds.SINA,
            supportsBatch = true,
            isConfigured = { true }
        ),
        StockSourceSpec(
            apiName = ApiManager.API_TENCENT,
            sourceId = SourceIds.TENCENT,
            supportsBatch = false,
            isConfigured = { true }
        )
    )

    /** 当前已配置的股票源，顺序即降级顺序。 */
    internal fun configuredStockSources(): List<StockSourceSpec> =
        STOCK_SOURCES.filter { it.isConfigured() }

    /** 逐标的候选链（[StockDataManager.candidateSourceNames] 的唯一实现）。 */
    internal fun candidateSourceNames(): List<String> =
        configuredStockSources().map { it.apiName }

    /**
     * 批量预取选用的源：第一个已配置且支持批量端点的源。
     *
     * 返回 null 时调用方应跳过批量、直接走逐标的兜底（语义与「批量失败」一致）。
     */
    internal fun preferredBatchStockSource(): StockSourceSpec? =
        configuredStockSources().firstOrNull { it.supportsBatch }
}
