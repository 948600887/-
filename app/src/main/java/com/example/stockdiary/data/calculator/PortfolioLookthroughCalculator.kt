package com.example.stockdiary.data.calculator

import com.example.stockdiary.database.Asset
import com.example.stockdiary.database.AssetType
import com.example.stockdiary.network.FundHoldingParser
import com.example.stockdiary.utils.totalValueCny

/**
 * 基金前十大持仓穿透的**纯计算**：资产列表 + 各基金持仓快照 → 标的敞开汇总。
 *
 * ## 口径（钉死，别改）
 *
 * - 标的敞口 = **基金市值 × 占净值比**；基金市值取 [Asset.totalValue]
 *   （有 currentPrice 时即 `balance × currentPrice`，无行情时按 App 统一口径回落成本价）；
 * - 占比取 `JZBL / 100`（报文里是百分数值 9.96 = 9.96%），**不再乘汇率**——
 *   汇率只由资产侧的 `totalValueCny` 承担，在 ratio 里再乘一次会把敞口算小；
 * - 用户直接持有的股票按 [totalValueCny] 计入同一个归一键（直接 + 间接相加）；
 * - 按归一键归并求和、按总敞口降序输出；同一标的来自多只基金的来源逐条保留。
 *
 * 不改资产库、不回写 Asset、不参与总资产口径——这是只读派生视图。
 */
object PortfolioLookthroughCalculator {

    /** 一条来源明细：某只基金的某只前十大持仓贡献了多少敞口。 */
    data class ExposureSource(
        val fundSymbol: String,
        val fundName: String,
        /** 该基金的市值（原币种；本 App 的基金均为 CNY 计价） */
        val fundMarketValue: Double,
        val ratioPercent: Double,
        val exposureCny: Double,
        val reportDate: String
    )

    /** 归一键后的一行标的敞口。 */
    data class UnderlyingExposure(
        val key: String,
        val name: String,
        val market: String,
        val industry: String,
        /** 间接来源 + 自持金额，排序与列表金额都用它。 */
        val totalExposureCny: Double,
        val sources: List<ExposureSource>,
        /** 其中「用户自己直接持有」的部分（已包含在 totalExposureCny 里）。 */
        val directHoldingCny: Double,
        /** 该行来源里最新的报告期（yyyy-MM-dd 字典序即时间序） */
        val reportDate: String
    )

    /** 没能穿透的基金（没有快照 / 没披露股票持仓 / 抓失败），单列并展示市值。 */
    data class UnpenetratedFund(
        val fundSymbol: String,
        val fundName: String,
        val marketValueCny: Double,
        val reason: String
    )

    /** 页面一次性需要的全部派生结果。 */
    data class Result(
        val exposures: List<UnderlyingExposure>,
        val unpenetrated: List<UnpenetratedFund>,
        val penetratedFundCount: Int,
        val totalFundCount: Int,
        /** 报告期范围，如 `2026-03-31 ~ 2026-06-30`；无来源时为 `—`。 */
        val reportDateRange: String
    ) {
        companion object {
            val EMPTY = Result(
                exposures = emptyList(),
                unpenetrated = emptyList(),
                penetratedFundCount = 0,
                totalFundCount = 0,
                reportDateRange = "—"
            )
        }
    }

    /** 归并中间态；只在本文件内使用。 */
    private class Accumulator {
        var name: String = ""
        var industry: String = ""
        var reportDate: String = ""
        var indirectCny: Double = 0.0
        var directCny: Double = 0.0
        val sources = mutableListOf<ExposureSource>()

        fun offerName(value: String) {
            if (name.isEmpty() && value.isNotEmpty()) name = value
        }

        fun offerIndustry(value: String) {
            if (industry.isEmpty() && value.isNotEmpty()) industry = value
        }

        fun offerReportDate(value: String) {
            if (value.isNotEmpty() && value > reportDate) reportDate = value
        }
    }

    /**
     * 计算穿透结果。无 IO、无时钟依赖，同样输入必得同样输出。
     *
     * @param assets 持仓页的完整资产列表（基金与直接持股都在里面）
     * @param snapshots key = [LookthroughSymbolNormalizer.normalizeFund] 后的基金代码，
     *   value = 抓取成功的持仓快照；抓失败的基金**不要**放进这张表，会进未穿透列表
     * @param failedFunds 抓取失败的基金归一键集合，仅用于给未穿透列表写清原因
     */
    fun calculate(
        assets: List<Asset>,
        snapshots: Map<String, FundHoldingParser.Snapshot>,
        failedFunds: Set<String> = emptySet()
    ): Result {
        val funds = assets.filter { asset ->
            asset.type == AssetType.FUND && !asset.symbol.isNullOrBlank()
        }
        val accumulators = LinkedHashMap<String, Accumulator>()
        val unpenetrated = mutableListOf<UnpenetratedFund>()

        funds.forEach { fund ->
            val fundKey = LookthroughSymbolNormalizer.normalizeFund(fund.symbol)
            // 基金市值：有 currentPrice 时就是 balance × currentPrice；
            // 无行情时按 Asset.totalValue 的统一兜底（成本价）走，不让穿透页另立口径。
            val marketValue = fund.totalValue
            val snapshot = snapshots[fundKey]

            when {
                snapshot == null -> {
                    val reason = if (fundKey in failedFunds) {
                        "持仓抓取失败"
                    } else {
                        "无持仓数据"
                    }
                    unpenetrated += UnpenetratedFund(fundKey, fund.name, marketValue, reason)
                }
                snapshot.stocks.isEmpty() -> {
                    unpenetrated += UnpenetratedFund(
                        fundKey, fund.name, marketValue, "未披露前十大股票持仓"
                    )
                }
                marketValue <= 0.0 -> {
                    unpenetrated += UnpenetratedFund(fundKey, fund.name, marketValue, "基金市值无效")
                }
                else -> {
                    snapshot.stocks.forEach { stock ->
                        val key = LookthroughSymbolNormalizer.normalizeUnderlying(
                            stock.code, stock.exchange
                        )
                        if (key.isEmpty()) return@forEach
                        // JZBL 是百分数值；/100 得到倍数。这里绝不出现汇率因子。
                        val exposure = marketValue * (stock.ratioPercent / 100.0)
                        val acc = accumulators.getOrPut(key) { Accumulator() }
                        acc.offerName(stock.name)
                        acc.offerIndustry(stock.industry)
                        acc.offerReportDate(snapshot.reportDate)
                        acc.indirectCny += exposure
                        acc.sources += ExposureSource(
                            fundSymbol = fundKey,
                            fundName = fund.name,
                            fundMarketValue = marketValue,
                            ratioPercent = stock.ratioPercent,
                            exposureCny = exposure,
                            reportDate = snapshot.reportDate
                        )
                    }
                }
            }
        }

        // 用户直接持股：按归一键并入同一行。只认 STOCK 类型——基金已被当作穿透来源，
        // 加密 / 存款 / 负债没有证券归一键，混进来只会污染列表。
        assets.filter { it.type == AssetType.STOCK && !it.symbol.isNullOrBlank() }
            .forEach { asset ->
                val key = LookthroughSymbolNormalizer.normalizeUnderlying(asset.symbol)
                if (key.isEmpty()) return@forEach
                val acc = accumulators.getOrPut(key) { Accumulator() }
                acc.offerName(asset.name)
                acc.directCny += asset.totalValueCny
            }

        val exposures = accumulators.map { (key, acc) ->
            UnderlyingExposure(
                key = key,
                name = acc.name,
                market = LookthroughSymbolNormalizer.marketOf(key),
                industry = acc.industry,
                totalExposureCny = acc.indirectCny + acc.directCny,
                sources = acc.sources.sortedByDescending { it.exposureCny },
                directHoldingCny = acc.directCny,
                reportDate = acc.reportDate
            )
        }.sortedByDescending { it.totalExposureCny }

        // 范围要覆盖**所有来源**的报告期：每行的 reportDate 只保留最新一期，
        // 拿行级字段算范围会把较早的那期丢掉（两只基金分别披露 03-31 / 06-30 时
        // 本该显示范围，却只显示 06-30）。
        val dates = exposures.flatMap { it.sources }
            .mapNotNull { source -> source.reportDate.takeIf { it.isNotEmpty() } }
            .distinct()
            .sorted()
        val range = when {
            dates.isEmpty() -> "—"
            dates.size == 1 -> dates.first()
            else -> "${dates.first()} ~ ${dates.last()}"
        }

        return Result(
            exposures = exposures,
            unpenetrated = unpenetrated,
            penetratedFundCount = funds.size - unpenetrated.size,
            totalFundCount = funds.size,
            reportDateRange = range
        )
    }
}
