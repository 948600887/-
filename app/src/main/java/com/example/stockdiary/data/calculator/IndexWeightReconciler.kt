package com.example.stockdiary.data.calculator

import com.example.stockdiary.network.FundHoldingParser
import kotlin.math.abs

/**
 * 指数权重对账（阶段 3）：拿**中证官方指数权重**和**基金实际持仓快照**比偏差。
 *
 * ## 只提示、不覆盖
 *
 * 指数权重是「指数口径」，ETF 的实际持仓受现金拖累、跟踪误差、抽样复制、期货替代影响，
 * 两者本就不会完全一致；直接拿指数权重当穿透结果会把「基金真实买了什么」换成
 * 「指数理论上该有什么」。所以这里只产出**一行提示**，敞口金额永远来自实际持仓快照。
 *
 * ## 偏差怎么算
 *
 * 只在双方都有的标的上比较（交集）：
 * - `coveragePercent`：交集占**指数权重**的合计，衡量这次比较有没有代表性；
 * - `deviationPp`：交集上 `Σ|w_基金 − w_指数| / 2`，即总变差距离（单位：百分点）。
 *   两只完全一致的组合得 0；把 1% 从 A 挪到 B 得 1pp。
 *
 * 交集太小（< [MIN_COMPARED] 只）或覆盖太低（< [MIN_COVERAGE_PERCENT]）时**不给结论**
 * —— 例如只披露了前十大时，拿 10 只和 300 只比出来的偏差没有意义。
 */
object IndexWeightReconciler {

    /** 偏差超过它就算「偏差偏大」，只影响提示语气，不影响任何金额。 */
    const val WARN_DEVIATION_PP = 5.0

    /** 至少要能对上几只，否则不做结论。 */
    const val MIN_COMPARED = 5

    /** 交集至少要覆盖指数权重的百分比，否则不做结论。 */
    const val MIN_COVERAGE_PERCENT = 30.0

    /** 一次对账结论。 */
    data class Check(
        val fundKey: String,
        val indexCode: String,
        val indexName: String,
        val weightDate: String,
        val comparedCount: Int,
        val coveragePercent: Double,
        val deviationPp: Double
    ) {
        val exceedsThreshold: Boolean get() = deviationPp > WARN_DEVIATION_PP

        /** 覆盖率卡上的一行提示；明确写「不覆盖实际持仓」，避免被当成新敞口口径。 */
        val message: String
            get() {
                val prefix = if (exceedsThreshold) "指数权重偏差偏大" else "指数权重对账"
                return prefix + "：与「" + indexName + "」偏离 " +
                    String.format(java.util.Locale.CHINA, "%.1f", deviationPp) + "pp（比对 " +
                    comparedCount + " 只、覆盖指数权重 " +
                    String.format(java.util.Locale.CHINA, "%.0f", coveragePercent) +
                    "%），仅提示、不覆盖实际持仓"
            }
    }

    /**
     * 比对一份快照与一份指数权重。
     *
     * @param indexWeights 成分券代码 → 权重（百分数值）；代码按 A 股 6 位给出
     * @return 交集不足时返回 null（调用方据此不显示任何提示）
     */
    fun compare(
        snapshot: FundHoldingParser.Snapshot,
        fundKey: String,
        indexCode: String,
        indexName: String,
        weightDate: String,
        indexWeights: Map<String, Double>
    ): Check? {
        if (indexWeights.isEmpty()) return null

        val fundWeights = LinkedHashMap<String, Double>()
        snapshot.validStocks.forEach { row ->
            val key = LookthroughSymbolNormalizer.normalizeUnderlying(row.code, row.exchange)
            if (key.isEmpty()) return@forEach
            fundWeights[key] = (fundWeights[key] ?: 0.0) + row.ratioPercent
        }
        if (fundWeights.isEmpty()) return null

        val indexByKey = LinkedHashMap<String, Double>(indexWeights.size)
        indexWeights.forEach { (code, weight) ->
            val key = LookthroughSymbolNormalizer.normalizeUnderlying(code)
            if (key.isNotEmpty() && weight > 0.0) {
                indexByKey[key] = (indexByKey[key] ?: 0.0) + weight
            }
        }

        var compared = 0
        var coverage = 0.0
        var deviation = 0.0
        indexByKey.forEach { (key, indexWeight) ->
            val fundWeight = fundWeights[key] ?: return@forEach
            compared++
            coverage += indexWeight
            deviation += abs(fundWeight - indexWeight)
        }

        if (compared < MIN_COMPARED || coverage < MIN_COVERAGE_PERCENT) return null
        return Check(
            fundKey = fundKey,
            indexCode = indexCode,
            indexName = indexName,
            weightDate = weightDate,
            comparedCount = compared,
            coveragePercent = coverage.coerceAtMost(100.0),
            deviationPp = deviation / 2.0
        )
    }
}
