package com.example.stockdiary.data.calculator

import com.example.stockdiary.database.Asset
import com.example.stockdiary.database.AssetType
import com.example.stockdiary.network.FundHoldingParser
import com.example.stockdiary.network.FundHoldingTtlPolicy
import com.example.stockdiary.network.FundNavParser
import com.example.stockdiary.network.QdiiFundHoldings
import com.example.stockdiary.network.Sp500ProxyApi
import com.example.stockdiary.utils.NameMatchText
import com.example.stockdiary.utils.totalValueCny
import java.util.Locale

/**
 * 基金前十大持仓穿透的**纯计算**：资产列表 + 各基金持仓快照 → 标的敞口汇总。
 *
 * ## 口径（钉死，别改）
 *
 * - 标的敞口 = **基金市值(CNY) × 占净值比**；基金市值取 [Asset.totalValueCny]
 *   （有 currentPrice 时即 `balance × currentPrice`，无行情时按 App 统一口径回落成本价，
 *   再按资产币种折算成人民币）——与首页 / 快照 / 分红 / 日历同源；
 * - 占比取 `JZBL / 100`（报文里是百分数值 9.96 = 9.96%），**不再乘汇率**——
 *   汇率只由资产侧的 `totalValueCny` 承担，在 ratio 里再乘一次会把敞口算小；
 * - 只接受 `(0, 100]` 的占比：0 不产生 ¥0.00 噪音行，>100 视为报文异常
 *   （规则单源在 [FundHoldingParser.MAX_RATIO_PERCENT] / `Snapshot.validStocks`）；
 * - 用户直接持有的股票按 [totalValueCny] 计入同一个归一键（直接 + 间接相加）；
 * - 标普500 代理（代币化 SPY / SPYB）按 IVV 权重折算成 `usTICKER` 归一键，**并入同一个
 *   主列表**（2026-12-21）：与自持 / 基金实盘持有的同一只美股合成一行，各来源金额分别
 *   记在 [UnderlyingExposure.origins]，不做聚合行、不设金额门槛；
 * - 覆盖率 = `(基金前十大敞口 + 代理敞口) ÷ (基金市值 + 代理市值)`：分子分母同口径，
 *   自持两边都不计。代理敞口进分子却不进分母会让比例虚高（2026-12-21 修正）；
 * - 按归一键归并求和、按总敞口降序输出；同一标的来自多只基金的来源逐条保留。
 *
 * ## 状态分型（2026-12-18）
 *
 * 「拿不到」与「还没披露」必须能分开：接口对不存在的代码也返回
 * `Success=true / ErrCode=0 / 三类持仓全空 / Expansion 空`，与真未披露同形。
 * 本地唯一可靠的信号是**代码形态**（不是 6 位数字 → 代码无效，见
 * [LookthroughSymbolNormalizer.isValidFundCode]）；其余同形响应一律归
 * [LookthroughStatus.UNKNOWN]（无法判断），不硬猜「代码失效」。
 *
 * 不改资产库、不回写 Asset、不参与总资产口径——这是只读派生视图。
 */
object PortfolioLookthroughCalculator {

    /**
     * 一只基金在穿透页上的状态。
     *
     * [label] 直接给 UI 用，避免文案在 Screen 里再分一套。
     */
    enum class LookthroughStatus(val label: String) {
        /** 正常按前十大穿透。 */
        PENETRATED("已穿透"),

        /** ETF 联接：用目标 ETF 的持仓穿透。 */
        VIA_ETF("经目标 ETF 穿透"),

        /** ETF 联接：目标 ETF 没取到，回落到本基金直接持股。 */
        VIA_ETF_FALLBACK("目标 ETF 失败，已回落"),

        /** 请求失败 / 拿不到（网络、网关、单只基金接口异常）。 */
        FETCH_FAILED("抓取失败"),

        /** 货币基金（单位净值恒为 1，无股票持仓）。 */
        MONEY_FUND("货币基金"),

        /** 债券型（纯债）。 */
        PURE_BOND("纯债基金"),

        /** 二级债 / 偏债（有债券也有少量股票）。 */
        SECONDARY_BOND("二级债/偏债"),

        /** 可转债基金（名称含「转债」且有债券持仓）。 */
        CONVERTIBLE_BOND("可转债基金"),

        /** 基金中基金（FOF），持仓是别的基金。 */
        FOF("FOF"),

        /** 公募 REITs。 */
        REIT("REITs"),

        /** 商品类 QDII（黄金 / 原油 / 豆粕等）。 */
        COMMODITY_QDII("商品类 QDII"),

        /**
         * QDII 基金中基金：持有海外基金 / ETF，但季报不公开底层持仓，无法再穿透。
         *
         * 与国内 FOF 区分：底层在境外、披露口径不同（季报「权益投资」为 `-`，
         * 基金投资 93%~95%），页面上不应显示成「纯债」或「尚未披露」。
         */
        QDII_FOF("QDII 基金中基金（不支持穿透）"),

        /**
         * QDII 基金中基金已拿到季报「前十名基金投资明细」：已列到底层基金层。
         *
         * 海外基金/ETF 到此为止（不再往下拆到股票）；若底层是境内 ETF 且能解析出基金代码，
         * 会继续穿透到股票并把这只基金计入「有股票敞口」。只有没有任何股票敞口时
         * 才落这个状态（仍进未穿透列表，但市值对账口径不变）。
         */
        QDII_FOF_FUNDS("QDII 基金中基金（已列底层基金）"),

        /**
         * 指数型海外股票 / 联接基金：FTYPE 与 INDEXCODE 已确认是指数产品，
         * 但目标 ETF 没取到、自己又没有股票前十大。
         *
         * 不能因为债券表里有一两条国债就落到「纯债」（015299 形态）。
         */
        INDEX_FEEDER("指数/联接"),

        /** 披露了（有报告期）但前十大为空。 */
        NOT_DISCLOSED("尚未披露"),

        /**
         * 档案接口两张表都明确为空：货币 / 纯债类确实没有股票持仓。
         *
         * 与「尚未披露」区分：这不是没拿到，也不是还没披露，而是**确认没有股票敞口**。
         * 2026-12-21 起档案两表都没回报告期时会先回落移动端；移动端也无明细才落成这个状态。
         */
        NO_STOCK_HOLDINGS("无股票持仓"),

        /** 接口返回空且无报告期：与「代码失效」同形，无法判断。 */
        UNKNOWN("无法判断"),

        /** 代码形态就不是基金代码，未发起请求。 */
        INVALID_CODE("代码无效")
    }

    /** 基金构成画像（按前十大 / 债券 / FOF 占比推断，只用于展示）。 */
    enum class FundProfile(val label: String) {
        EQUITY("股票/混合"),
        PURE_BOND("纯债"),
        SECONDARY_BOND("二级债/偏债"),
        CONVERTIBLE_BOND("可转债"),
        FOF("FOF"),
        UNKNOWN("无法判断")
    }

    /** 一条来源明细：某只基金的某只前十大持仓贡献了多少敞口。 */
    data class ExposureSource(
        val fundSymbol: String,
        val fundName: String,
        /** 该基金的市值（**CNY**，已按资产币种折算） */
        val fundMarketValue: Double,
        val ratioPercent: Double,
        val exposureCny: Double,
        val reportDate: String,
        /** 二次穿透说明：「经目标 ETF XXX 穿透」/「目标 ETF 失败，回落本基金前十大」。 */
        val penetrationNote: String? = null
    )

    /**
     * 一行敞口里**某一个来源**的金额。
     *
     * 同一只美股可能同时被三处持有：用户自持、基金实盘穿透、标普500 代理权重。
     * 三者合并成一行，但必须**分别标出各是多少**——只写一个合计会让用户以为整行都来自
     * 同一口径（2026-12-21 产品口径）。
     */
    data class OriginPart(
        /** 来源标签，直接给 UI 用（`自持` / `基金实盘` / `标普500 代理权重（IVV，2026-12-18）`）。 */
        val label: String,
        val amountCny: Double
    )

    /** 归一键后的一行标的敞口。 */
    data class UnderlyingExposure(
        val key: String,
        val name: String,
        val market: String,
        val industry: String,
        /** 间接来源 + 自持金额 + 代理折算，排序与列表金额都用它。 */
        val totalExposureCny: Double,
        val sources: List<ExposureSource>,
        /** 其中「用户自己直接持有」的部分（已包含在 totalExposureCny 里）。 */
        val directHoldingCny: Double,
        /** 该行来源里最新的报告期（yyyy-MM-dd 字典序即时间序）；代理行没有报告期，为空串。 */
        val reportDate: String,
        /** 其中「标普500 代理权重」折算的部分（已包含在 totalExposureCny 里）。 */
        val proxyExposureCny: Double = 0.0,
        /** 该标的在代理权重表里的权重（百分数值）；0 = 不是代理成分股。 */
        val proxyWeightPercent: Double = 0.0,
        /** 三部分来源各自金额，顺序固定：自持 → 基金实盘 → 代理权重。 */
        val origins: List<OriginPart> = emptyList()
    )

    /** 没能穿透的基金（抓失败 / 未披露 / 债基 FOF / 代码无效），单列并展示市值。 */
    data class UnpenetratedFund(
        val fundSymbol: String,
        val fundName: String,
        val marketValueCny: Double,
        /** 给用户看的一行原因（已含占比 / 报告期等细节）。 */
        val reason: String,
        /** 机器可读的状态分型，UI 用 `status.label` 做标签。 */
        val status: LookthroughStatus = LookthroughStatus.UNKNOWN
    )

    /** QDII-FOF 一层基金穿透里的一行底层基金（季报口径）。 */
    data class QdiiUnderlyingFundRow(
        val name: String,
        /** 占本基金净值的百分数值（季报原值） */
        val ratioPercent: Double,
        /** 按当前基金市值折算的金额（CNY）：基金市值 × 占净值比 */
        val allocatedCny: Double,
        val fundType: String = "",
        val manager: String = "",
        /** 是否已继续穿透到股票（仅境内 ETF 且持仓快照可用时为 true） */
        val penetratedToStocks: Boolean = false,
        /** 已核验可解析的境内基金代码；null = 海外基金或未收录的境内基金 */
        val resolvedDomesticCode: String? = null
    )

    /** 一只 QDII-FOF 的一层基金穿透结果（季报「前十名基金投资明细」）。 */
    data class QdiiFundLookthrough(
        val fundKey: String,
        val fundName: String,
        val marketValueCny: Double,
        val reportDate: String,
        val funds: List<QdiiUnderlyingFundRow>,
        /** 继续穿透到股票的底层基金只数（境内 ETF 且持仓可用） */
        val domesticPenetratedCount: Int,
        /** 只到基金层的底层基金只数（海外基金/ETF 或境内未取到持仓） */
        val fundOnlyCount: Int,
        /** 这只 QDII 已穿透到股票的敞口合计（CNY） */
        val stockExposureCny: Double
    )

    /** 基金构成：债券 / FOF 占比不再只数条数，而是给出占总净值的比例。 */
    data class FundComposition(
        val fundKey: String,
        val fundName: String,
        val profile: FundProfile,
        val stockRatioPercent: Double,
        val bondRatioPercent: Double,
        val fofRatioPercent: Double,
        val status: LookthroughStatus
    ) {
        /** 形如「债券 92% · 基金 3% · 股票 1%」，只列非零项。 */
        val ratioText: String
            get() {
                val parts = ArrayList<String>(3)
                if (bondRatioPercent > 0.0) {
                    parts += "债券 ${formatPercent(bondRatioPercent)}"
                }
                if (fofRatioPercent > 0.0) {
                    parts += "基金 ${formatPercent(fofRatioPercent)}"
                }
                if (stockRatioPercent > 0.0) {
                    parts += "股票 ${formatPercent(stockRatioPercent)}"
                }
                return if (parts.isEmpty()) "未给出占比" else parts.joinToString(" · ")
            }
    }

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
        val fundMarketValueCny: Double = 0.0,
        /** 已成功产出敞口的基金市值合计（CNY）；用于算「前十大之外」的剩余仓位。 */
        val penetratedFundMarketValueCny: Double = 0.0,
        /** 经目标 ETF 二次穿透成功的基金数（按去重归一键）。 */
        val etfPenetratedFundCount: Int = 0,
        /** 目标 ETF 没取到、已回落本基金直接持股的基金数。 */
        val etfFallbackFundCount: Int = 0,
        /** 债券 / FOF 等非股票型基金的构成（含占比），供「基金构成」卡展示。 */
        val compositions: List<FundComposition> = emptyList(),
        /**
         * 持仓来源汇总，如「全量 62 只 · 季报 9 只 · 债券 3 只 · 前十大 12 只」。
         *
         * 覆盖率卡必须显示它：半年报/年报全量（90%+）、季报明细（19%~28%）、移动端
         * 前十大（9%~22%）混在同一张列表里，不标来源用户会以为同一份口径。
         */
        val sourceSummary: String = "—",
        /** 半年报 / 年报**全量**快照的基金数（覆盖率通常 90%+）。 */
        val fullHoldingsFundCount: Int = 0,
        /**
         * 其中「档案接口被 514 限流、回落移动端前十大」的基金数。
         *
         * 与「本来就只有前十大」分开：前者是**本可以更全**、短 TTL 后自动重试的口径，
         * 后者是数据源就到这里。覆盖率卡把它并进「数据来源」一行。
         */
        val throttledFallbackCount: Int = 0,
        /**
         * 限流回落快照最早何时过期（epoch ms）；UI 用它显示具体重试时间，不再写
         * 「稍后重试可改善」这种和实际行为对不上的话。
         */
        val throttledRetryAtMillis: Long? = null,
        /**
         * 本轮增量补抓没轮到的基金数（无快照，下一轮接着补）。
         *
         * 与「抓取失败」分开：它们没被尝试，不该出现在未穿透列表里吓人；
         * 金额仍计入 [pendingValueCny]，对账恒等式才不会被打破。
         */
        val pendingFundCount: Int = 0,
        /** 待补抓基金的市值合计（CNY）。 */
        val pendingValueCny: Double = 0.0,
        /**
         * 标普500 代理（币安代币化 SPY / SPYB）的市值合计（CNY）。
         *
         * 与基金那组字段**独立**：[fundMarketValueCny] 只统计基金，代理市值单列。
         * 两者相加才是覆盖率的分母（见 [exposureDenominatorCny]）。
         */
        val proxyMarketValueCny: Double = 0.0,
        /** 代理市值 × 代理权重合计（IVV 的 Market Weight 合计）折算出的敞口（CNY）。 */
        val proxyExposureCny: Double = 0.0,
        /** 权重表文件里的 `Fund Holdings as of`（yyyy-MM-dd）；没有可用权重时为空串。 */
        val proxyAsOf: String = "",
        /** 权重来源标签（当前固定 `IVV`）。 */
        val proxySource: String = "",
        /** 代理权重表覆盖的权重合计（百分数值，实测 99.87；不是 100）。 */
        val proxyCoveragePercent: Double = 0.0,
        /** QDII 基金中基金的一层基金穿透明细（季报口径）；非空时页面单列一卡。 */
        val qdiiLookthroughs: List<QdiiFundLookthrough> = emptyList()
    ) {
        /**
         * 覆盖率 = [attributedExposureCny] ÷ [exposureDenominatorCny]；分母为 0 时返回 null。
         *
         * 分子分母**同口径**（2026-12-21 修正）：代理敞口进了分子，代理市值就必须进分母；
         * 否则「分子含代理、分母只算基金」会让比例虚高。自持两边都不计（它不是穿透出来的钱）。
         */
        val coverageRatio: Double?
            get() = if (exposureDenominatorCny > 0.0) {
                attributedExposureCny / exposureDenominatorCny
            } else {
                null
            }

        /** 已归因到具体标的的敞口（CNY）：基金前十大 + 代理权重折算。 */
        val attributedExposureCny: Double
            get() = indirectExposureCny + proxyExposureCny

        /** 覆盖率分母（CNY）：基金市值 + 代理市值，**不含**自持。 */
        val exposureDenominatorCny: Double
            get() = fundMarketValueCny + proxyMarketValueCny

        /**
         * 未穿透市值：没有任何股票敞口的基金（纯债 / 货币 / REIT / 商品 QDII / 失败 / 未披露）。
         *
         * UI 直接用它做对账的一项，不要在页面里再 sum 一遍。
         */
        val unpenetratedValueCny: Double
            get() = unpenetrated.sumOf { it.marketValueCny }

        /**
         * 已穿透基金里、持仓明细之外的剩余仓位（CNY）——**只算基金侧**。
         *
         * 这份快照未覆盖的部分（半年报/年报全量约 1%~5%，季报明细约 70%~80%）。剩下的钱
         * 不是算丢了，只是这份报告期没披露到具体标的。
         *
         * 代理侧残差**不并进来**（2026-12-21 修正）：代理权重合计只有 99.87%，代币化 SPY
         * 的代理市值和基金市值是两笔钱，混在同一行会让「基金未披露明细」凭空多出代理残差；
         * 代理权重整个取不到时更会凭空多出整笔代理市值。代理残差单列在 [proxyResidualCny]。
         *
         * **不再 coerceAtLeast(0)**：若基金占比合计异常（>100%）导致间接敞口超过已穿透基金
         * 市值，这里会出现负值——那正是要暴露的统计异常，不能钳成 0 静默吞掉。
         * 基金侧已由 [MAX_TOTAL_RATIO_PERCENT] 把这类快照整只归入未穿透，正常数据不会为负。
         */
        val beyondTop10ValueCny: Double
            get() = penetratedFundMarketValueCny - indirectExposureCny

        /**
         * 代理权重未覆盖的部分（CNY）：`代理市值 − 代理敞口`。
         *
         * IVV 权重合计 99.87%（现金 / 期货 / 权证不进代理表；类别股 BRK.B / BF.B 已计入）；权重整表
         * 取不到时等于整笔代理市值——必须能看见，不能并进基金口径的未披露明细。
         */
        val proxyResidualCny: Double
            get() = proxyMarketValueCny - proxyExposureCny

        /**
         * 分母里没归因到具体标的的部分合计（CNY）：
         * `未披露明细 + 代理权重未覆盖 + 未穿透 + 待补抓`。
         *
         * 它与 [attributedExposureCny] 相加应等于 [exposureDenominatorCny]（缺额见
         * [reconciliationGapCny]）。UI 直接展示这四项，别在页面里再拼一遍——
         * 旧文案只列三项、漏了待补抓，数字与分母对不上（2026-12-21 修正）。
         */
        val unattributedValueCny: Double
            get() = beyondTop10ValueCny +
                proxyResidualCny +
                unpenetratedValueCny +
                pendingValueCny

        /**
         * 对账缺口：`分母 − 已归因敞口 − 未归因四项`。
         *
         * 正常应恒为 0；非 0 说明有基金既没进敞口也没进未穿透 / 待补抓（统计漏算），
         * 单测把它钉死（含代理口径），避免下次再出现无法解释的差额。
         */
        val reconciliationGapCny: Double
            get() = exposureDenominatorCny - attributedExposureCny - unattributedValueCny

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

    /** 债券占比达到这个值（%）才按债券型基金归因；低于它更像混合 / 股票型。 */
    private const val BOND_PROFILE_MIN_PERCENT = 15.0

    /** FOF 占比达到这个值（%）按 FOF 归因。 */
    private const val FOF_PROFILE_MIN_PERCENT = 60.0

    /** 股票占比达到这个值（%）先按股票 / 混合型，不再往债券型猜。 */
    private const val STOCK_PROFILE_MIN_PERCENT = 40.0

    /** 股票占比超过这个值（%）才把债券基金算「二级债 / 偏债」而不是纯债。 */
    private const val SECONDARY_BOND_STOCK_MIN_PERCENT = 5.0

    /** 基金投资占比达到这个值（%）且没有目标 ETF 代码时，按 QDII 基金中基金归因。 */
    private const val QDII_FOF_MIN_FUND_INVESTMENT_PERCENT = 60.0

    /** 指数型海外股票里，能确认是「境外指数联接」的跟踪代码。 */
    private val OVERSEAS_INDEX_CODES = setOf("NDX100", "HSTECH")

    /**
     * 单只基金占比合计上限（%）。
     *
     * 每行 JZBL 已在 [FundHoldingParser.MAX_RATIO_PERCENT] 限过 (0, 100]，但多行相加
     * 仍可能 > 100（报文异常 / 缓存串期）。超过它就整只归未穿透：否则间接敞口会大于
     * 基金市值，覆盖率 > 100%，「前十大之外」的残差也会变成负数。
     * 留 1e-6 容差给浮点求和。
     */
    private const val MAX_TOTAL_RATIO_PERCENT = 100.0

    /**
     * 商品类基金名称关键词（匹配前先用 [NameMatchText.simplify] 做繁→简归一，
     * 否则用户资产名里的繁体「白銀 / 黃金」全部不命中，2027-01-02 真机 161226 被误标成纯债）。
     * 「上海金」覆盖 018392 / 014662 这类上海金 ETF 联接。
     */
    private val COMMODITY_NAME_KEYWORDS = listOf(
        "黄金", "白银", "原油", "商品", "豆粕", "天然气", "能源化工", "上海金"
    )

    /** 来源标签：用户自己直接持有的部分。 */
    private const val ORIGIN_DIRECT = "自持"

    /** 来源标签：基金实盘持仓（季报 / 半年报披露）穿透出来的部分。 */
    private const val ORIGIN_FUND = "基金实盘穿透"

    /** 归并中间态；只在本文件内使用。 */
    private class Accumulator {
        var name: String = ""
        var industry: String = ""
        var reportDate: String = ""
        var indirectCny: Double = 0.0
        var directCny: Double = 0.0
        /** 标普500 代理权重折算出的敞口（与基金敞口分开记，UI 要按来源分别展示）。 */
        var proxyCny: Double = 0.0
        var proxyWeightPercent: Double = 0.0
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
     *   value = 抓取成功的持仓快照（联接基金已由 [LookthroughEtfResolver] 换成目标 ETF 的）
     * @param failureReasons key = 基金归一键，value = 抓取失败原因（写进未穿透列表）；
     *   只有失败的基金才放进来，成功但无持仓的基金由快照自身归因
     * @param penetrationPaths key = 基金归一键，value = 二次穿透路径（成功或回落）
     * @param pendingKeys 本轮增量补抓没轮到的基金归一键：它们**未尝试**、不是失败，
     *   只计入待补抓数量与市值，不进未穿透列表。
     * @param proxySnapshot 标普500 代理权重（IVV）快照；null = 还没取到 / 取数失败。
     *   代理市值照样进分母，权重缺失的部分单列为「代理权重未覆盖」，不静默抹成 0。
     */
    fun calculate(
        assets: List<Asset>,
        snapshots: Map<String, FundHoldingParser.Snapshot>,
        failureReasons: Map<String, String> = emptyMap(),
        penetrationPaths: Map<String, LookthroughEtfResolver.Path> = emptyMap(),
        pendingKeys: Set<String> = emptySet(),
        proxySnapshot: Sp500ProxyApi.Snapshot? = null,
        /**
         * QDII 基金中基金的季报底层基金（key = 基金归一键）。
         * 只有确实抓到季报「前十名基金投资明细」的基金才放进来。
         */
        qdiiHoldings: Map<String, QdiiFundHoldings> = emptyMap(),
        /**
         * 境内底层 ETF 的持仓快照（key = 6 位基金代码），用于 QDII → 境内 ETF → 股票
         * 的二次穿透。海外 ETF 没有可用持仓源，不在表里。
         */
        qdiiUnderlyingSnapshots: Map<String, FundHoldingParser.Snapshot> = emptyMap()
    ): Result {
        val funds = assets.filter { asset ->
            asset.type == AssetType.FUND && !asset.symbol.isNullOrBlank()
        }
        // LOF 场内外同码（`fund_501312` / `sh501312`）在穿透层合并成同一个键：
        // 否则同一只基金会产出两条未穿透行、抓取层也会打两次请求。资产落库口径不动，
        // 这里只影响本页的归并与展示键。
        val canonicalFundKeys = LookthroughSymbolNormalizer.canonicalFundKeys(
            funds.map { it.symbol }
        )
        val accumulators = LinkedHashMap<String, Accumulator>()
        // 未穿透按**归一键**聚合：同一只基金分两个账户持有时只应出现一行、市值相加，
        // 否则「未穿透基金」列表会按账户重复，金额也分散在两行里看不出总量。
        val unpenetrated = LinkedHashMap<String, UnpenetratedFund>()
        val penetratedKeys = HashSet<String>()
        val totalFundKeys = LinkedHashSet<String>()
        val compositions = LinkedHashMap<String, FundComposition>()
        val qdiiLookthroughs = ArrayList<QdiiFundLookthrough>()
        var fundMarketValueTotal = 0.0
        var indirectExposureTotal = 0.0
        // 待补抓：没有快照、且本轮没轮到。金额必须单列，否则对账恒等式会出现缺口。
        // 只按归一键计数（同一基金多账户持有时仍算一只），金额按账户累加。
        var pendingFundCount = 0
        var pendingValue = 0.0
        val pendingSeen = HashSet<String>()
        // 真正产出了敞口的基金市值：它减去间接敞口就是「前十大之外」的剩余仓位，
        // 用于把「敞口 + 未穿透 < 基金市值」的缺口显式解释掉。
        var penetratedFundValue = 0.0

        fun markUnpenetrated(key: String, name: String, value: Double, reason: String, status: LookthroughStatus) {
            val existing = unpenetrated[key]
            unpenetrated[key] = if (existing == null) {
                UnpenetratedFund(key, name, value, reason, status)
            } else {
                existing.copy(marketValueCny = existing.marketValueCny + value)
            }
        }

        funds.forEach { fund ->
            val normalizedKey = LookthroughSymbolNormalizer.normalizeFund(fund.symbol)
            val fundKey = canonicalFundKeys[normalizedKey] ?: normalizedKey
            if (fundKey.isEmpty()) return@forEach
            totalFundKeys += fundKey
            // 基金市值统一走 totalValueCny：基金币种可能是 USD/HKD（添加/编辑表单可改、
            // 基金E账户导入按「结算币种」落库）。用原币 totalValue 会按 1:1 当人民币，
            // 非 CNY 基金的敞口与未穿透市值都会少算一个汇率倍数。
            val marketValue = fund.totalValueCny
            fundMarketValueTotal += marketValue
            val snapshot = snapshots[fundKey]
            val path = penetrationPaths[fundKey]
            val validRows = snapshot?.validStocks.orEmpty()
            // QDII 季报「前十名基金投资明细」占比之和与单行都要校验（P2-10）：
            // 以前只在分支里逐行取数，没有合计守卫，异常报文会让股票敞口超过基金市值。
            val qdiiFunds = qdiiHoldings[fundKey]?.funds.orEmpty()

            if (snapshot != null) {
                val (status, _) = describe(
                    fund.name, fund.symbol, snapshot, null, path, fund.millionCopiesIncome
                )
                offerComposition(compositions, fundKey, fund.name, snapshot, status)
            }

            when {
                // 本轮增量补抓没轮到：不当作失败，也不进未穿透列表；金额单列待补抓。
                snapshot == null && fundKey in pendingKeys -> {
                    if (pendingSeen.add(fundKey)) pendingFundCount += 1
                    pendingValue += marketValue
                }
                snapshot == null -> {
                    val (status, reason) = describe(
                        fund.name, fund.symbol, null, failureReasons[fundKey], path,
                        fund.millionCopiesIncome
                    )
                    markUnpenetrated(fundKey, fund.name, marketValue, reason, status)
                }
                marketValue <= 0.0 -> {
                    markUnpenetrated(
                        fundKey, fund.name, marketValue, "基金市值无效", LookthroughStatus.UNKNOWN
                    )
                }
                // 任意一行占比 >100% 属异常报文：整只快照不可信，整只归未穿透。
                // 不能只让 validStocks 把异常行滤掉、继续拿其余合法行算敞口——
                // 「合法行 + 异常行」混合时异常会被静默吞掉，覆盖率还会虚高。
                snapshot.stocks.any { it.ratioPercent > FundHoldingParser.MAX_RATIO_PERCENT } -> {
                    markUnpenetrated(
                        fundKey, fund.name, marketValue, "持仓占比异常（>100%）",
                        LookthroughStatus.UNKNOWN
                    )
                }
                // QDII 底层基金单行占比 >100%：异常报文整只归未穿透（与普通持仓同口径）
                validRows.isEmpty() && snapshot != null && isQdiiFundOfFunds(snapshot) &&
                    qdiiFunds.any { it.ratioPercent > FundHoldingParser.MAX_RATIO_PERCENT } -> {
                    markUnpenetrated(
                        fundKey, fund.name, marketValue, "持仓占比异常（>100%）",
                        LookthroughStatus.UNKNOWN
                    )
                }
                // QDII 底层基金占比合计 >100%：整只归未穿透，保证间接敞口 ≤ 基金市值、
                // 覆盖率 ≤ 100%（P2-10；普通前十大分支下方有同一守卫，QDII 分支此前缺）
                validRows.isEmpty() && snapshot != null && isQdiiFundOfFunds(snapshot) &&
                    qdiiFunds.isNotEmpty() &&
                    qdiiFunds.sumOf { it.ratioPercent } > MAX_TOTAL_RATIO_PERCENT + 1e-6 -> {
                    markUnpenetrated(
                        fundKey, fund.name, marketValue, "持仓占比合计异常（>100%）",
                        LookthroughStatus.UNKNOWN
                    )
                }
                // QDII 基金中基金：季报披露了底层基金（前十名基金投资明细）。
                // 海外基金/ETF 只列到基金层；境内 ETF 若已核验映射到基金代码且持仓可用，
                // 再乘权重穿透到股票（敞口 = 基金市值 × 底层基金占比 × 个股权重）。
                validRows.isEmpty() && snapshot != null && isQdiiFundOfFunds(snapshot) &&
                    !qdiiHoldings[fundKey]?.funds.isNullOrEmpty() -> {
                    val qdii = qdiiHoldings.getValue(fundKey)
                    val rows = ArrayList<QdiiUnderlyingFundRow>(qdii.funds.size)
                    var stockExposureTotal = 0.0
                    var domesticPenetrated = 0
                    qdii.funds.forEach { underlying ->
                        val allocatedCny = marketValue * (underlying.ratioPercent / 100.0)
                        val domesticCode = QdiiUnderlyingFundResolver.domesticFundCode(underlying.name)
                        val target = domesticCode?.let { qdiiUnderlyingSnapshots[it] }
                        val targetStocks = target?.validStocks.orEmpty()
                        // 嵌套境内 ETF 同样校验单行与合计占比：合计 >100% 的混合
                        // 异常快照不可再穿透（否则乘出来的个股敞口超过底层基金市值，P2-10）
                        val targetAnomalous = target?.stocks?.any {
                            it.ratioPercent > FundHoldingParser.MAX_RATIO_PERCENT
                        } == true ||
                            targetStocks.sumOf { it.ratioPercent } > MAX_TOTAL_RATIO_PERCENT + 1e-6
                        val penetrated = domesticCode != null && !targetAnomalous &&
                            targetStocks.isNotEmpty()
                        var rowStockExposure = 0.0
                        if (penetrated && target != null) {
                            domesticPenetrated++
                            targetStocks.forEach { stock ->
                                val stockKey = LookthroughSymbolNormalizer.normalizeUnderlying(
                                    stock.code, stock.exchange
                                )
                                if (stockKey.isEmpty()) return@forEach
                                val stockExposure = allocatedCny * (stock.ratioPercent / 100.0)
                                if (stockExposure <= 0.0) return@forEach
                                val acc = accumulators.getOrPut(stockKey) { Accumulator() }
                                acc.offerName(stock.name)
                                acc.offerIndustry(stock.industry)
                                acc.offerReportDate(qdii.reportDate)
                                acc.indirectCny += stockExposure
                                acc.sources += ExposureSource(
                                    fundSymbol = fundKey,
                                    fundName = fund.name,
                                    fundMarketValue = marketValue,
                                    // 折算成「相对本 QDII 净值的有效占比」，与 exposure 对得上：
                                    // exposure = marketValue × ratioPercent / 100
                                    ratioPercent = underlying.ratioPercent * stock.ratioPercent / 100.0,
                                    exposureCny = stockExposure,
                                    reportDate = qdii.reportDate,
                                    penetrationNote = "经 QDII 底层基金 ${underlying.name}" +
                                        "（占本基金 ${formatPercent(underlying.ratioPercent)}）穿透"
                                )
                                stockExposureTotal += stockExposure
                                rowStockExposure += stockExposure
                            }
                        }
                        rows += QdiiUnderlyingFundRow(
                            name = underlying.name,
                            ratioPercent = underlying.ratioPercent,
                            allocatedCny = allocatedCny,
                            fundType = underlying.fundType,
                            manager = underlying.manager,
                            penetratedToStocks = rowStockExposure > 0.0,
                            resolvedDomesticCode = domesticCode
                        )
                    }
                    qdiiLookthroughs += QdiiFundLookthrough(
                        fundKey = fundKey,
                        fundName = fund.name,
                        marketValueCny = marketValue,
                        reportDate = qdii.reportDate,
                        funds = rows,
                        domesticPenetratedCount = domesticPenetrated,
                        fundOnlyCount = rows.count { !it.penetratedToStocks },
                        stockExposureCny = stockExposureTotal
                    )
                    if (stockExposureTotal > 0.0) {
                        // 有股票敞口即算「已穿透」：未穿透部分（海外基金/ETF 及境内 ETF
                        // 前十大之外）进「未披露明细」残差，对账恒等式保持成立。
                        penetratedKeys += fundKey
                        penetratedFundValue += marketValue
                        indirectExposureTotal += stockExposureTotal
                    } else {
                        val hasUnfetchedDomestic = rows.any {
                            it.resolvedDomesticCode != null && !it.penetratedToStocks
                        }
                        val reason = if (hasUnfetchedDomestic) {
                            "已披露底层基金 ${rows.size} 只（境内 ETF 持仓暂未取到，未再穿透到股票）"
                        } else {
                            val ratio = snapshot.fundInvestmentPercent.takeIf { it > 0.0 }
                                ?: rows.sumOf { it.ratioPercent }.coerceAtMost(100.0)
                            val ratioText = if (ratio > 0.0) "约 ${formatPercent(ratio)}，" else ""
                            "持有海外基金/ETF ${ratioText}已披露底层基金 ${rows.size} 只" +
                                "（仅到基金层，海外基金未再穿透）"
                        }
                        markUnpenetrated(
                            fundKey, fund.name, marketValue, reason,
                            LookthroughStatus.QDII_FOF_FUNDS
                        )
                    }
                }
                validRows.isEmpty() -> {
                    val (status, reason) = describe(
                        fund.name, fund.symbol, snapshot, failureReasons[fundKey], path,
                        fund.millionCopiesIncome
                    )
                    markUnpenetrated(fundKey, fund.name, marketValue, reason, status)
                }
                validRows.sumOf { it.ratioPercent } > MAX_TOTAL_RATIO_PERCENT + 1e-6 -> {
                    // 多行相加 > 100%：整只归未穿透，保证间接敞口 ≤ 基金市值、覆盖率 ≤ 100%。
                    // 不能 clamp 敞口，也不能让「前十大之外」出现负数后被静默吞掉。
                    markUnpenetrated(
                        fundKey, fund.name, marketValue, "持仓占比合计异常（>100%）",
                        LookthroughStatus.UNKNOWN
                    )
                }
                else -> {
                    penetratedKeys += fundKey
                    penetratedFundValue += marketValue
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
                            reportDate = snapshot.reportDate,
                            penetrationNote = penetrationNote(path)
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
                val value = asset.totalValueCny
                // 零市值自持不产生空来源行（origins / sources 全空、合计 ¥0.00 的噪音行）。
                if (value <= 0.0) return@forEach
                val acc = accumulators.getOrPut(key) { Accumulator() }
                acc.offerName(asset.name)
                acc.directCny += value
            }

        // 标普500 代理（币安 SPY / SPYB）：市值单列、不进基金口径；敞口 = 代理市值 ×
        // IVV 权重合计。必须在建 exposures 之前算好：代理成分要按归一键并进主列表。
        // 权重整表取不到时代理敞口为 0，整笔市值落在「代理权重未覆盖」，对账仍为 0。
        val proxyMarketValue = assets
            .filter { Sp500ProxyTarget.isProxyAsset(it) }
            .sumOf { it.totalValueCny }
        val proxyHoldings = proxySnapshot?.holdings.orEmpty()
        val proxyCoveragePercent = proxyHoldings.sumOf { it.weightPercent }
        val proxyExposure = proxyMarketValue * (proxyCoveragePercent / 100.0)
        val proxyLabel = proxyOriginLabel(proxySnapshot)

        // 代理成分并入同一个归一键：与自持 / 基金实盘持有的同一只美股合成一行，
        // 金额按来源分别记账（`origins`），不做「三者相加只写一个来源」。
        // 产品口径（2026-12-21）：503 只全部铺开、各自成行，不聚合、不设金额门槛。
        // 代理市值 ≤ 0（没有持仓 / 已清仓）时整表跳过：否则会凭空多出 503 行 ¥0.00。
        if (proxyMarketValue > 0.0) {
            proxyHoldings.forEach { holding ->
                val key = LookthroughSymbolNormalizer.normalizeUnderlying(holding.ticker)
                if (key.isEmpty()) return@forEach
                val acc = accumulators.getOrPut(key) { Accumulator() }
                // 名称只在没有基金 / 自持名字时才用代理表里的英文名，避免覆盖中文名。
                acc.offerName(holding.name)
                acc.proxyWeightPercent += holding.weightPercent
                acc.proxyCny += proxyMarketValue * (holding.weightPercent / 100.0)
            }
        }

        val exposures = accumulators.map { (key, acc) ->
            val origins = buildList {
                if (acc.directCny > 0.0) add(OriginPart(ORIGIN_DIRECT, acc.directCny))
                if (acc.sources.isNotEmpty()) add(OriginPart(ORIGIN_FUND, acc.indirectCny))
                if (acc.proxyCny > 0.0) add(OriginPart(proxyLabel, acc.proxyCny))
            }
            UnderlyingExposure(
                key = key,
                name = acc.name,
                market = LookthroughSymbolNormalizer.marketOf(key),
                industry = acc.industry,
                totalExposureCny = acc.indirectCny + acc.directCny + acc.proxyCny,
                sources = acc.sources.sortedByDescending { it.exposureCny },
                directHoldingCny = acc.directCny,
                reportDate = acc.reportDate,
                proxyExposureCny = acc.proxyCny,
                proxyWeightPercent = acc.proxyWeightPercent,
                origins = origins
            )
        }.sortedByDescending { it.totalExposureCny }

        // 范围要覆盖**所有来源**的报告期：每行的 reportDate 只保留最新一期，
        // 拿行级字段算范围会把较早的那期丢掉（两只基金分别披露 03-31 / 06-30 时
        // 本该显示范围，却只显示 06-30）。代理权重没有报告期，不参与这个范围。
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
            fundMarketValueCny = fundMarketValueTotal,
            penetratedFundMarketValueCny = penetratedFundValue,
            // 只计当前仍持有的基金：penetrationPaths 来自抓取层，可能残留已清仓/不在本轮
            // totalFundKeys 里的旧路径，按 Map 全量计数会把它们算进覆盖卡片（虚高）。
            etfPenetratedFundCount = penetrationPaths.count { (key, path) ->
                key in totalFundKeys && !path.isFallback
            },
            etfFallbackFundCount = penetrationPaths.count { (key, path) ->
                key in totalFundKeys && path.isFallback
            },
            compositions = compositions.values.toList(),
            sourceSummary = buildSourceSummary(snapshots),
            fullHoldingsFundCount = snapshots.values.count { it.isFullHoldings && it.hasHoldings },
            throttledFallbackCount = snapshots.values.count {
                it.source == FundHoldingParser.SOURCE_MOBILE && it.archiveThrottled
            },
            throttledRetryAtMillis = snapshots.values
                .filter { it.source == FundHoldingParser.SOURCE_MOBILE && it.archiveThrottled }
                .minOfOrNull { it.fetchedAt + FundHoldingTtlPolicy.THROTTLED_TTL_MS },
            pendingFundCount = pendingFundCount,
            pendingValueCny = pendingValue,
            proxyMarketValueCny = proxyMarketValue,
            proxyExposureCny = proxyExposure,
            proxyAsOf = proxySnapshot?.asOfDate.orEmpty(),
            proxySource = proxySnapshot?.source.orEmpty(),
            proxyCoveragePercent = proxyCoveragePercent,
            qdiiLookthroughs = qdiiLookthroughs
        )
    }

    /**
     * 代理来源标签：「标普500 代理权重（IVV，2026-12-18）」。
     *
     * 由计算层出，不让 UI 各自拼一套——列表每行都要标它，三处拼法漂移就会让同一份
     * 代理敞口看起来来自不同口径。asOf 是权重表自己的 `Fund Holdings as of`，不是抓取时刻。
     */
    private fun proxyOriginLabel(snapshot: Sp500ProxyApi.Snapshot?): String {
        val source = snapshot?.source.orEmpty()
        val asOf = snapshot?.asOfDate.orEmpty()
        return when {
            source.isNotEmpty() && asOf.isNotEmpty() -> "标普500 代理权重（$source，$asOf）"
            source.isNotEmpty() -> "标普500 代理权重（$source）"
            else -> "标普500 代理权重"
        }
    }

    /**
     * 覆盖率卡的「数据来源」行：把不同来源的基金数拼成一行人话。
     *
     * 只在有快照时才有内容；全空返回 `—`，UI 直接展示、不再自己判空。
     */
    private fun buildSourceSummary(
        snapshots: Map<String, FundHoldingParser.Snapshot>
    ): String {
        if (snapshots.isEmpty()) return "—"
        // 档案空表（无股票 / 债券持仓）不再有自己的来源常量：按**快照内容**单列一档，
        // 否则它们会被算进「全量」，覆盖率卡与状态标签（无股票持仓）对不上。
        // 移动端空快照仍留在「前十大」档，与本轮口径无关。
        val archiveEmpty = snapshots.values.count {
            it.source != FundHoldingParser.SOURCE_MOBILE && !it.hasHoldings
        }
        val counts = snapshots.values
            .filter { it.hasHoldings || it.source == FundHoldingParser.SOURCE_MOBILE }
            .groupingBy { it.source }
            .eachCount()
        val parts = ArrayList<String>(5)
        counts[FundHoldingParser.SOURCE_ARCHIVE_FULL]?.let { parts += "全量 $it 只" }
        counts[FundHoldingParser.SOURCE_ARCHIVE_QUARTER]?.let { parts += "季报明细 $it 只" }
        counts[FundHoldingParser.SOURCE_ARCHIVE_BOND]?.let { parts += "债券 $it 只" }
        if (archiveEmpty > 0) parts += "无股票持仓 $archiveEmpty 只"
        counts[FundHoldingParser.SOURCE_MOBILE]?.let { mobile ->
            // 「限流回落」并进前十大这一档，而不是单独一档：它的口径同样是前十大，
            // 区别只在「为什么退回前十大」——不标出来会被当成数据源本来就这么全。
            val throttled = snapshots.values.count {
                it.source == FundHoldingParser.SOURCE_MOBILE && it.archiveThrottled
            }
            parts += if (throttled > 0) {
                "前十大 $mobile 只（其中 $throttled 只因档案限流回落）"
            } else {
                "前十大 $mobile 只"
            }
        }
        val known = setOf(
            FundHoldingParser.SOURCE_ARCHIVE_FULL,
            FundHoldingParser.SOURCE_ARCHIVE_QUARTER,
            FundHoldingParser.SOURCE_ARCHIVE_BOND,
            FundHoldingParser.SOURCE_MOBILE
        )
        val others = counts.filterKeys { it !in known }.values.sum()
        if (others > 0) parts += "其它 $others 只"
        return if (parts.isEmpty()) "—" else parts.joinToString(" · ")
    }

    /**
     * 状态 + 文案的唯一出口。
     *
     * 顺序即优先级：先判「有没有可用股票行」，再按名称（REIT / 商品）与占比（债 / FOF）
     * 归因，最后才在「有报告期 = 已披露但为空」与「无报告期 = 无法判断」之间二选一。
     */
    private fun describe(
        fundName: String,
        fundSymbol: String?,
        snapshot: FundHoldingParser.Snapshot?,
        failureReason: String?,
        path: LookthroughEtfResolver.Path?,
        millionCopiesIncome: Double? = null
    ): Pair<LookthroughStatus, String> {
        if (snapshot == null) {
            if (!LookthroughSymbolNormalizer.isValidFundCode(fundSymbol)) {
                return LookthroughStatus.INVALID_CODE to "不是 6 位数字基金代码，未发起请求"
            }
            val detail = failureReason?.takeIf { it.isNotBlank() }
            return if (detail == null) {
                LookthroughStatus.UNKNOWN to "无持仓数据（尚未抓取）"
            } else {
                LookthroughStatus.FETCH_FAILED to detail
            }
        }

        // 持仓占比 >100% 的异常报文：必须在「有可用股票行」与「空档案」两个分支之前判——
        // validStocks 会把 >100% 的行滤掉，混合快照若先走 validStocks 分支会把异常静默吞掉；
        // 零合法行时若不提前判，又会被当成档案空表归成「无股票持仓」。
        if (snapshot.stocks.any { it.ratioPercent > FundHoldingParser.MAX_RATIO_PERCENT }) {
            return LookthroughStatus.UNKNOWN to "持仓占比异常（>100%）"
        }

        if (snapshot.validStocks.isNotEmpty()) {
            if (path != null && path.isFallback) {
                return LookthroughStatus.VIA_ETF_FALLBACK to fallbackWithOwnHoldingsReason(path)
            }
            if (path != null) {
                return LookthroughStatus.VIA_ETF to
                    "经目标 ETF ${path.etfName.ifBlank { path.etfCode }.ifBlank { "目标 ETF" }} 穿透" +
                    etfScaleSuffix(path) + targetSourceSuffix(path)
            }
            return LookthroughStatus.PENETRATED to ""
        }

        // 只有真正取数失败才判 FETCH_FAILED；目标 ETF 自己无股票行 / 超上限未尝试
        // 不算取数失败，必须继续按商品 / QDII / 指数联接 / 债券等归因。
        if (path != null && path.isFallback && path.isFetchFailure) {
            return LookthroughStatus.FETCH_FAILED to
                "目标 ETF ${path.etfName.ifBlank { path.etfCode }.ifBlank { "目标 ETF" }} 抓取失败（${path.fallbackReason}），且本基金无股票前十大"
        }

        // 货币基金：FTYPE / FUNDTYPE 权威字段，或资产侧万份收益已确认是货基。
        // 必须在债券 / 空档案归因之前判：货基 zqcc 的存款 / 债券行会被误归成纯债。
        if (isMoneyFund(snapshot, millionCopiesIncome)) {
            return LookthroughStatus.MONEY_FUND to
                "货币基金无股票持仓（单位净值恒为 1，收益按每万份收益计）"
        }

        // 名称已经能确认是 REIT / 商品 QDII 的，先按名称归因：
        // 它们的 `FTYPE` 也可能含 QDII 且没有跟踪指数代码，不能因此被 QDII-FOF 抢走。
        if (isReit(fundName, fundSymbol, snapshot)) {
            // 不能只写「无股票前十大」：REIT 的底层是基础设施项目（不是股票），
            // 东财股票持仓表本来就没有它，写清楚才不会被当成「数据没抓到」。
            return LookthroughStatus.REIT to "东财无股票持仓表（REIT 底层为基础设施项目）"
        }
        if (isCommodity(fundName, snapshot)) {
            return LookthroughStatus.COMMODITY_QDII to "无股票前十大"
        }

        // QDII 基金中基金：季报只给「基金投资 93%~95%」，底层持仓不公开。
        // 必须在「档案空表」之前判：它本来就没有股票 / 债券行，否则会被归成
        // 「无股票持仓」，用户看不出这是 QDII-FOF（501312 / 501225 形态）。
        if (isQdiiFundOfFunds(snapshot)) {
            return LookthroughStatus.QDII_FOF to qdiiFofReason(snapshot)
        }

        // 指数型海外股票：FTYPE + INDEXCODE 已能确认是指数产品，只是目标 ETF 没取到。
        // 不能因为债券表残留 3% 国债就落到「纯债基金」（015299 / 013402 形态）。
        if (isOverseasIndexFeeder(snapshot)) {
            val targetBit = if (snapshot.etfCode.isNotBlank()) {
                "联接目标未取到"
            } else {
                "股票前十大未披露"
            }
            val tracking = snapshot.indexCode.takeIf { it.isNotBlank() }?.let { " · 跟踪 $it" }.orEmpty()
            return LookthroughStatus.INDEX_FEEDER to
                "${snapshot.fundType}$tracking，$targetBit（底层未公开）"
        }

        // 档案侧没有可用明细（见 FundHoldingAPI.fetchFromNetwork 的空档案分支）：
        // 从 2026-12-21 起档案回空表会**先回落移动端**，所以这里必须分两型，
        // 不能再一律写「档案接口返回空表」——那对已经回落过的基金是假陈述，
        // 用户会以为「再等等档案就有」，实际两条路都走过了。
        if (snapshot.source != FundHoldingParser.SOURCE_MOBILE && !snapshot.hasHoldings) {
            return if (snapshot.isEmptyArchive) {
                LookthroughStatus.NO_STOCK_HOLDINGS to "源端本身无披露（档案与移动端均无明细）"
            } else {
                LookthroughStatus.NO_STOCK_HOLDINGS to
                    "档案无股票 / 债券明细（报告期 ${snapshot.reportDate}）"
            }
        }

        val stockRatio = snapshot.stocks.sumOf {
            it.ratioPercent.takeIf { r -> r > 0.0 && r <= FundHoldingParser.MAX_RATIO_PERCENT } ?: 0.0
        }
        val bondRatio = snapshot.bondRatioPercent
        val fofRatio = snapshot.fofRatioPercent
        val profile = profileOf(fundName, snapshot.fundType, stockRatio, bondRatio, fofRatio)
        val composition = compositionText(stockRatio, bondRatio, fofRatio)

        when (profile) {
            FundProfile.CONVERTIBLE_BOND -> return LookthroughStatus.CONVERTIBLE_BOND to
                "$composition（无股票前十大）"
            FundProfile.PURE_BOND -> return LookthroughStatus.PURE_BOND to
                "$composition（无股票前十大）"
            FundProfile.SECONDARY_BOND -> return LookthroughStatus.SECONDARY_BOND to
                "$composition（无股票前十大）"
            FundProfile.FOF -> return LookthroughStatus.FOF to
                "$composition，底层基金未穿透"
            else -> Unit
        }

        // 有占比但没达到画像门槛（例如联接基金残留 3.03% 国债）：按真实占比写清楚，
        // 不能退回「未给出占比」，也不能因为「有债券行」就硬标纯债。
        if (bondRatio > 0.0 || fofRatio > 0.0) {
            return LookthroughStatus.UNKNOWN to "$composition（无股票前十大）"
        }

        // 只有债券占比与 FOF 占比**都为 0** 时，才退回按条数归因：
        // 报文没给 ZJZBL（字段变更 / 老版本缓存）时需要它区分「披露了别的持仓」
        // 与「未披露股票」。现有的 `bondCount=8 → 纯债` 用例保留。
        if (snapshot.bondCount > 0 || snapshot.fofCount > 0) {
            return when {
                snapshot.bondCount > 0 && snapshot.fofCount > 0 -> LookthroughStatus.PURE_BOND to
                    "披露债券 ${snapshot.bondCount} 只 / FOF ${snapshot.fofCount} 只（未给出占比）"
                snapshot.bondCount > 0 -> LookthroughStatus.PURE_BOND to
                    "披露债券 ${snapshot.bondCount} 只（未给出占比）"
                else -> LookthroughStatus.FOF to
                    "披露 FOF ${snapshot.fofCount} 只（未给出占比）"
            }
        }

        // 快照有持仓行但占比全非法：仍是数据异常，不冒充「未披露」。
        if (snapshot.stocks.isNotEmpty()) {
            val reason = if (snapshot.stocks.any { it.ratioPercent > FundHoldingParser.MAX_RATIO_PERCENT }) {
                "持仓占比异常（>100%）"
            } else {
                "持仓占比无效（0%）"
            }
            return LookthroughStatus.UNKNOWN to reason
        }

        return if (snapshot.reportDate.isNotEmpty()) {
            LookthroughStatus.NOT_DISCLOSED to "报告期 ${snapshot.reportDate}"
        } else {
            LookthroughStatus.UNKNOWN to "接口返回空，可能尚未披露或代码已失效"
        }
    }

    /**
     * 是否 QDII 基金中基金（底层不公开、无法再穿透）。
     *
     * 两条判据取或（2026-12-20 产品口径）：
     * 1. 没有目标 ETF 代码 + 没有股票 / 债券 / FOF 明细行 + 基金投资占比 ≥60%；
     * 2. `FTYPE` 含 QDII 且没有跟踪指数代码（`501312` = `QDII-普通股票` + `INDEXCODE=--`）。
     *
     * 判据 1 的排除项（2026-12-21）：`FTYPE` 含「指数型」或 `INDEXCODE` 非空时不判 QDII-FOF
     * ——那已经能确认是指数产品，基金投资占比高只是「买了指数基金/ETF」，
     * 不是「FOF 底层不公开」。不排除的话，指数型的海外基金会先被 QDII-FOF 抢走，
     * 永远落不到下面「指数 / 联接」那一档。
     *
     * 只对**零股票行**生效；QDII 债基（有债券行）仍走债券归因。
     */
    internal fun isQdiiFundOfFunds(snapshot: FundHoldingParser.Snapshot): Boolean {
        if (snapshot.validStocks.isNotEmpty()) return false
        if (snapshot.bondCount > 0) return false
        val noDetailRows = snapshot.fofCount == 0
        val byInvestmentRatio = snapshot.etfCode.isBlank() &&
            noDetailRows &&
            snapshot.fundInvestmentPercent >= QDII_FOF_MIN_FUND_INVESTMENT_PERCENT
        val isIndexLike = snapshot.fundType.contains("指数型") || snapshot.indexCode.isNotBlank()
        // 指数型 QDII 联接（013402：指数型-海外股票 + HSTECH、基金投资 94%）在拿不到 etfCode 时
        // 同样只能靠 QDII 季报「前十名基金投资明细」定位目标 ETF；非 QDII 的境内指数联接仍排除，
        // 不把普通境内指数基金错归成 QDII_FOF。拿到 etfCode 时 byInvestmentRatio=false，
        // 仍走既有 ETF 联接解析路径。
        val isOverseasIndex = snapshot.fundType.contains("海外") ||
            snapshot.indexCode.uppercase(Locale.ROOT) in OVERSEAS_INDEX_CODES
        if (isIndexLike && !(byInvestmentRatio && isOverseasIndex)) return false
        val byFundType = snapshot.fundType.contains("QDII", ignoreCase = true) &&
            snapshot.indexCode.isBlank()
        return byInvestmentRatio || byFundType
    }

    /** QDII-FOF 文案：有基金投资占比时写出来，没有就只说明底层未公开。 */
    private fun qdiiFofReason(snapshot: FundHoldingParser.Snapshot): String {
        val ratio = snapshot.fundInvestmentPercent
        return if (ratio > 0.0) {
            "持有海外基金/ETF 约 ${formatPercent(ratio)}，底层未公开"
        } else {
            "持有海外基金/ETF，底层未公开"
        }
    }

    /**
     * 是否「指数型海外股票」：`FTYPE` 已明确「指数型 + 海外」即境外指数产品。
     *
     * 用净值链路本来就返回的 `FTYPE`，不再靠名称里有没有「指数」猜。
     * 2027-01-02 起不再要求 `INDEXCODE` 必须落在 `NDX100 / HSTECH` 白名单里
     * （其它海外指数代码 / 代码缺失同样是指数联接，落「无法判断」反而误导）；
     * 命中后即使是零股票行也不落到债券档，而是归「指数/联接」。
     */
    private fun isOverseasIndexFeeder(snapshot: FundHoldingParser.Snapshot): Boolean {
        val type = snapshot.fundType
        return type.contains("指数型") && type.contains("海外")
    }

    /**
     * 构成画像：全部是**启发式**，只用「位」不用「量」——宁可归到「股票/混合」或
     * 「无法判断」，也不把一只混合基金硬标成纯债。
     *
     * 2027-01-02：债券占比阈值只作兜底。占比 <15% 的纯债基金（真机 9 只，8.2%~14.2%）
     * 以前一律「无法判断」，与同页 ≥15% 的同类「纯债基金」割裂；现在只要快照确有债券占比，
     * `FTYPE` 含「债券」或名称（繁简归一后）像债券基金即可归债类。`FTYPE` 缺失（静默窗）
     * 时名称兜底仍生效；「可转债」认名称（含繁体「轉債」）或 `FTYPE` 含可转债/可转换。
     */
    private fun profileOf(
        fundName: String,
        fundType: String,
        stockRatio: Double,
        bondRatio: Double,
        fofRatio: Double
    ): FundProfile {
        if (stockRatio >= STOCK_PROFILE_MIN_PERCENT) return FundProfile.EQUITY
        if (fofRatio >= FOF_PROFILE_MIN_PERCENT) return FundProfile.FOF
        val name = NameMatchText.simplify(fundName)
        val convertible = name.contains("转债") ||
            fundType.contains("可转债") || fundType.contains("可转换")
        // 只认「债券型-…」这类权威类型；「混合型-偏债」不算（不该被归成纯债）
        val typedBond = fundType.contains("债券")
        val namedBond = looksLikeBondName(name)
        val bondLike = bondRatio >= BOND_PROFILE_MIN_PERCENT ||
            (bondRatio > 0.0 && (typedBond || namedBond || convertible))
        if (bondLike) {
            if (convertible) return FundProfile.CONVERTIBLE_BOND
            val secondary = stockRatio > SECONDARY_BOND_STOCK_MIN_PERCENT ||
                fundType.contains("二级")
            return if (secondary) FundProfile.SECONDARY_BOND else FundProfile.PURE_BOND
        }
        if (stockRatio > 0.0) return FundProfile.EQUITY
        if (fofRatio > 0.0) return FundProfile.FOF
        return FundProfile.UNKNOWN
    }

    /**
     * 名称（已繁简归一）像不像债券基金：含「债」、不是可转债、也不是混合/股票/权益类。
     * 只作为 `FTYPE` 缺失时的兜底，且调用方仍要求快照确有债券占比（>0）。
     */
    private fun looksLikeBondName(simplifiedName: String): Boolean {
        if (!simplifiedName.contains("债")) return false
        if (simplifiedName.contains("转债")) return false
        return !(simplifiedName.contains("混合") || simplifiedName.contains("股票") ||
            simplifiedName.contains("权益") || simplifiedName.contains("偏股"))
    }

    /** 债券 / FOF 占比有值的基金才进「基金构成」卡，避免把全部未披露基金都塞进去。 */
    private fun offerComposition(
        into: MutableMap<String, FundComposition>,
        fundKey: String,
        fundName: String,
        snapshot: FundHoldingParser.Snapshot,
        status: LookthroughStatus
    ) {
        val stockRatio = snapshot.stocks.sumOf {
            it.ratioPercent.takeIf { r -> r > 0.0 && r <= FundHoldingParser.MAX_RATIO_PERCENT } ?: 0.0
        }
        val bondRatio = snapshot.bondRatioPercent
        val fofRatio = snapshot.fofRatioPercent
        if (status == LookthroughStatus.MONEY_FUND) return
        val profile = profileOf(fundName, snapshot.fundType, stockRatio, bondRatio, fofRatio)
        if (profile == FundProfile.EQUITY) return
        val bondLike = status == LookthroughStatus.PURE_BOND ||
            status == LookthroughStatus.SECONDARY_BOND ||
            status == LookthroughStatus.CONVERTIBLE_BOND ||
            status == LookthroughStatus.FOF
        if (!bondLike && bondRatio <= 0.0 && fofRatio <= 0.0) return
        into.getOrPut(fundKey) {
            FundComposition(
                fundKey = fundKey,
                fundName = fundName,
                profile = profile,
                stockRatioPercent = stockRatio,
                bondRatioPercent = bondRatio,
                fofRatioPercent = fofRatio,
                status = status
            )
        }
    }

    private fun penetrationNote(path: LookthroughEtfResolver.Path?): String? = when {
        path == null -> null
        path.isFallback -> "目标 ETF ${path.etfName.ifBlank { path.etfCode }.ifBlank { "目标 ETF" }} 未取到，回落本基金前十大"
        else -> "经目标 ETF ${path.etfName.ifBlank { path.etfCode }.ifBlank { "目标 ETF" }} 穿透" +
            etfScaleSuffix(path) + targetSourceSuffix(path)
    }

    /**
     * 目标 ETF 自身的快照口径：全量 / 季报明细 / 仅前十大。
     *
     * 目标 ETF 也只有前十大时，二次穿透后的金额仍然只是「前十大 × 持有比例」，
     * 不标出来用户会以为已经穿了全量。来源未知（旧路径 / 手构 Path）不追加，避免文案漂移。
     */
    private fun targetSourceSuffix(path: LookthroughEtfResolver.Path): String {
        val label = when (path.targetSource) {
            null -> return ""
            FundHoldingParser.SOURCE_ARCHIVE_FULL -> "全量"
            FundHoldingParser.SOURCE_ARCHIVE_QUARTER -> "季报明细"
            FundHoldingParser.SOURCE_ARCHIVE_BOND -> "债券"
            FundHoldingParser.SOURCE_MOBILE -> "仅前十大"
            else -> "来源未知"
        }
        return "（目标 ETF $label）"
    }

    /**
     * 二次穿透的缩放说明：**必须**把「有没有拿到持有比例」写出来。
     *
     * 拿不到时按目标 ETF 100% 持仓估算（不缩放），这里明写「未取得」——
     * 否则用户会把「含 2%~4% 现金的高估敞口」当成精确值（产品裁决 2026-12-19）。
     */
    private fun etfScaleSuffix(path: LookthroughEtfResolver.Path): String {
        val ratio = path.etfRatioPercent
        return if (ratio == null) {
            "（未取得持有比例，按目标 ETF 100% 持仓估算）"
        } else {
            "（按持有目标 ETF ${formatPercent(ratio)} 缩放）"
        }
    }

    /** 目标 ETF 已回落、本基金自己有股票行时的状态文案（区分真正取数失败与目标无股票行）。 */
    private fun fallbackWithOwnHoldingsReason(path: LookthroughEtfResolver.Path): String {
        val target = path.etfName.ifBlank { path.etfCode }.ifBlank { "目标 ETF" }
        return when (path.fallbackKind) {
            LookthroughEtfResolver.FallbackKind.TARGET_NO_HOLDINGS ->
                "目标 ETF $target 未披露股票持仓，已回落本基金直接持股"
            LookthroughEtfResolver.FallbackKind.TARGET_LIMIT ->
                "目标 ETF $target 本轮未发起二次穿透（${path.fallbackReason}），已回落本基金直接持股"
            else ->
                "目标 ETF $target 抓取失败（${path.fallbackReason}），已回落本基金直接持股"
        }
    }

    /**
     * 是否货币基金：只认权威信号，不靠名称 / 持仓内容猜。
     *
     * 1. 资产侧已有万份收益（净值链路已按 `FUNDTYPE=005` / `FTYPE` 确认过，货基专属）；
     * 2. 快照画像 `FUNDTYPE = 005`；
     * 3. 快照画像 `FTYPE` 含「货币」。
     *
     * 纯债基金三者皆不命中（`FTYPE` 是「债券型…」、`FUNDTYPE=003`、无万份收益），
     * 不会被误归成货币基金。
     */
    private fun isMoneyFund(
        snapshot: FundHoldingParser.Snapshot,
        millionCopiesIncome: Double?
    ): Boolean {
        if (millionCopiesIncome != null) return true
        if (snapshot.fundTypeCode == FundNavParser.MONEY_FUND_TYPE_CODE) return true
        return snapshot.fundType.contains("货币")
    }

    /**
     * 是否公募 REITs：名称含 REIT（拉丁字母，无繁简问题）/ `FTYPE` 含 REIT / 代码段 508xxx、180xxx。
     *
     * 2027-01-02：只认名称里的「REIT」会漏掉用户用自己的短名命名的 REIT
     * （真机「北京亦庄」508080、「恒泰租住」508085 落到「无股票持仓·档案与移动端均无明细」）。
     */
    private fun isReit(
        fundName: String,
        fundSymbol: String?,
        snapshot: FundHoldingParser.Snapshot
    ): Boolean {
        if (NameMatchText.simplify(fundName).contains("REIT", ignoreCase = true)) return true
        if (snapshot.fundType.contains("REIT", ignoreCase = true)) return true
        return isReitCode(fundSymbol)
    }

    /** REITs 代码段：沪市 508xxx、深市 180xxx（带 sh/sz/bj 或 fund_ 前缀均可）。 */
    private fun isReitCode(fundSymbol: String?): Boolean {
        val raw = fundSymbol?.trim()?.lowercase(Locale.ROOT) ?: return false
        val code = raw.removePrefix("fund_")
            .removePrefix("sh").removePrefix("sz").removePrefix("bj")
            // 交易所**后缀**形态（`508080.SH`，大小写不敏感——已先 lowercase）：券商
            // 导入常见这种写法，不剥后缀会因带点落到 6 位数字校验失败。
            .removeSuffix(".sh").removeSuffix(".sz")
        if (code.length != 6 || !code.all { it.isDigit() }) return false
        return code.startsWith("508") || code.startsWith("180")
    }

    /**
     * 是否商品类基金：`FTYPE` 含「商品」（商品 / QDII-商品）优先，其次名称关键词（繁简归一后）。
     *
     * 2027-01-02：不再只靠简体名称关键词——161226 资产名是「国投白銀LOF」（繁体銀）时
     * 会被误归到债券占比兜底的「纯债基金」。
     */
    private fun isCommodity(
        fundName: String,
        snapshot: FundHoldingParser.Snapshot
    ): Boolean {
        if (snapshot.fundType.contains("商品")) return true
        val name = NameMatchText.simplify(fundName)
        return COMMODITY_NAME_KEYWORDS.any { name.contains(it) }
    }

    private fun compositionText(stock: Double, bond: Double, fof: Double): String {
        val parts = ArrayList<String>(3)
        if (bond > 0.0) parts += "债券 ${formatPercent(bond)}"
        if (fof > 0.0) parts += "基金 ${formatPercent(fof)}"
        if (stock > 0.0) parts += "股票 ${formatPercent(stock)}"
        return if (parts.isEmpty()) "无持仓占比" else parts.joinToString(" · ")
    }

    private fun formatPercent(value: Double): String =
        String.format(Locale.CHINA, "%.1f%%", value)
}
