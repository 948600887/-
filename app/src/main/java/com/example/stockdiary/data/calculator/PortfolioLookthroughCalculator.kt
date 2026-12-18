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
 * - 标的敞口 = **基金市值(CNY) × 占净值比**；基金市值取 [Asset.totalValueCny]
 *   （有 currentPrice 时即 `balance × currentPrice`，无行情时按 App 统一口径回落成本价，
 *   再按资产币种折算成人民币）——与首页 / 快照 / 分红 / 日历同源；
 * - 占比取 `JZBL / 100`（报文里是百分数值 9.96 = 9.96%），**不再乘汇率**——
 *   汇率只由资产侧的 `totalValueCny` 承担，在 ratio 里再乘一次会把敞口算小；
 * - 只接受 `(0, 100]` 的占比：0 不产生 ¥0.00 噪音行，>100 视为报文异常；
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
        /** 该基金的市值（**CNY**，已按资产币种折算） */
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
        val reportDateRange: String,
        /** 全部基金前十大贡献的敞口合计（CNY，**不含**自持），用于与基金总市值对账。 */
        val indirectExposureCny: Double = 0.0,
        /** 全部基金市值合计（CNY，含未穿透），对账分母。 */
        val fundMarketValueCny: Double = 0.0
    ) {
        /** 前十大敞口 ÷ 基金总市值；基金市值为 0 时返回 null（UI 不显示比例）。 */
        val coverageRatio: Double?
            get() = if (fundMarketValueCny > 0.0) indirectExposureCny / fundMarketValueCny else null

        companion object {
            val EMPTY = Result(
                exposures = emptyList(),
                unpenetrated = emptyList(),
                penetratedFundCount = 0,
                totalFundCount = 0,
                reportDateRange = "—",
                indirectExposureCny = 0.0,
                fundMarketValueCny = 0.0
            )
        }
    }

    /**
     * 单只标的上限：占净值比不可能超过 100%。
     *
     * 超过一律视为报文异常（不参与敞口），0 则视为无意义的空行——两者都会产出
     * 「¥0.00 或比基金还大的标的」这种一眼假的数据。
     */
    private const val MAX_RATIO_PERCENT = 100.0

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
     * @param failureReasons key = 基金归一键，value = 抓取失败原因（写进未穿透列表）；
     *   只有失败的基金才放进来，成功但无持仓的基金由快照自身归因
     */
    fun calculate(
        assets: List<Asset>,
        snapshots: Map<String, FundHoldingParser.Snapshot>,
        failureReasons: Map<String, String> = emptyMap()
    ): Result {
        val funds = assets.filter { asset ->
            asset.type == AssetType.FUND && !asset.symbol.isNullOrBlank()
        }
        val accumulators = LinkedHashMap<String, Accumulator>()
        // 未穿透按**归一键**聚合：同一只基金分两个账户持有时只应出现一行、市值相加，
        // 否则「未穿透基金」列表会按账户重复，金额也分散在两行里看不出总量。
        val unpenetrated = LinkedHashMap<String, UnpenetratedFund>()
        val penetratedKeys = HashSet<String>()
        val totalFundKeys = LinkedHashSet<String>()
        var fundMarketValueTotal = 0.0
        var indirectExposureTotal = 0.0

        fun markUnpenetrated(key: String, name: String, value: Double, reason: String) {
            val existing = unpenetrated[key]
            unpenetrated[key] = if (existing == null) {
                UnpenetratedFund(key, name, value, reason)
            } else {
                existing.copy(marketValueCny = existing.marketValueCny + value)
            }
        }

        funds.forEach { fund ->
            val fundKey = LookthroughSymbolNormalizer.normalizeFund(fund.symbol)
            if (fundKey.isEmpty()) return@forEach
            totalFundKeys += fundKey
            // 基金市值统一走 totalValueCny：基金币种可能是 USD/HKD（添加/编辑表单可改、
            // 基金E账户导入按「结算币种」落库）。用原币 totalValue 会按 1:1 当人民币，
            // 非 CNY 基金的敞口与未穿透市值都会少算一个汇率倍数。
            val marketValue = fund.totalValueCny
            fundMarketValueTotal += marketValue
            val snapshot = snapshots[fundKey]
            // 只接受 (0, 100] 的占比：0 会产出 ¥0.00 噪音行，>100 是报文异常
            // （单只股票不可能超过基金净值 100%），两者都不能当成真实敞口。
            val validRows = snapshot?.stocks.orEmpty().filter {
                it.ratioPercent > 0.0 && it.ratioPercent <= MAX_RATIO_PERCENT
            }

            when {
                snapshot == null -> {
                    val reason = failureReasons[fundKey]
                        ?.takeIf { it.isNotBlank() }
                        ?.let { "持仓抓取失败：$it" }
                        ?: "无持仓数据"
                    markUnpenetrated(fundKey, fund.name, marketValue, reason)
                }
                validRows.isEmpty() -> markUnpenetrated(
                    fundKey, fund.name, marketValue, unpenetratedReason(snapshot)
                )
                marketValue <= 0.0 -> {
                    markUnpenetrated(fundKey, fund.name, marketValue, "基金市值无效")
                }
                else -> {
                    penetratedKeys += fundKey
                    validRows.forEach { stock ->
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
                        indirectExposureTotal += exposure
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

        // 同一只基金若一行有市值、另一行（同 symbol 的另一账户）市值为 0，会同时进
        // penetratedKeys 与 unpenetrated；这里以「已穿透」为准，不把 0 值噪声重复列出。
        val unpenetratedList = unpenetrated.values.filter { it.fundSymbol !in penetratedKeys }

        return Result(
            exposures = exposures,
            unpenetrated = unpenetratedList,
            penetratedFundCount = totalFundKeys.count { it in penetratedKeys },
            totalFundCount = totalFundKeys.size,
            reportDateRange = range,
            indirectExposureCny = indirectExposureTotal,
            fundMarketValueCny = fundMarketValueTotal
        )
    }

    /**
     * 快照覆盖不到股票敞口时的原因文案。
     *
     * 债券 / FOF 计数必须在这里消费：纯债基金与 FOF 的 `fundStocks` 为空，但它们**确实**
     * 披露了持仓（债券 / 基金），归成「未披露」是错误归因，会让用户以为抓取失败。
     */
    private fun unpenetratedReason(snapshot: FundHoldingParser.Snapshot): String {
        if (snapshot.stocks.isEmpty()) {
            return when {
                snapshot.bondCount > 0 && snapshot.fofCount > 0 ->
                    "仅披露债券 ${snapshot.bondCount} 只 / FOF ${snapshot.fofCount} 只（无股票前十大）"
                snapshot.bondCount > 0 ->
                    "仅披露债券 ${snapshot.bondCount} 只（无股票前十大）"
                snapshot.fofCount > 0 ->
                    "仅披露 FOF ${snapshot.fofCount} 只（无股票前十大）"
                else -> "未披露前十大股票持仓"
            }
        }
        return if (snapshot.stocks.any { it.ratioPercent > MAX_RATIO_PERCENT }) {
            "持仓占比异常（>100%）"
        } else {
            "持仓占比无效（0%）"
        }
    }
}
