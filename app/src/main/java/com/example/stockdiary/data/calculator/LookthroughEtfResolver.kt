package com.example.stockdiary.data.calculator

import com.example.stockdiary.common.Result
import com.example.stockdiary.network.FundHoldingParser
import com.example.stockdiary.utils.AppLogger
import com.example.stockdiary.utils.StockCodeManager

/**
 * ETF 联接基金的**二次穿透**：联接基金 → 目标 ETF → 底层股票，只穿一层。
 *
 * ## 为什么需要
 *
 * 联接基金 90%+ 的净值都投在目标 ETF 上，自己的股票前十大往往只有 0~5%，
 * 直接按它的前十大算敞口，等于把这只基金当成「几乎空仓」——金额不会错，
 * 但穿透结果没有意义。
 *
 * ## 判据（宁可漏穿，不可错穿）
 *
 * 同时满足两条才算联接：`Datas.ETFCODE` 非空 + 自己前十大合计 ≤ [FEEDER_TOP10_MAX_PERCENT]。
 * 只看 ETFCODE 不够：少数 FOF 也会带 ETFCODE，但自己有完整前十大，这种不该被替换。
 *
 * 2026-12-20：`015299` 这类联接的 `jjcc` 只有 0.00% 打新行、`zqcc` 只有一两条国债，
 * 「零股票行」同样必须能进本层——[com.example.stockdiary.network.FundHoldingAPI] 的两条早退分支现在会补
 * `ETFCODE` / 联接比例后再返回，否则它们会被误判成纯债。
 *
 * ## 请求量护栏
 *
 * - 多个联接基金指向同一只 ETF 时**只请求一次**（按目标代码去重）；
 * - 目标 ETF 用户自己也持有、本轮已抓到快照时直接复用（[known]），不再回源；
 * - 目标数量超过 [MAX_ETF_TARGETS] 时不再新增请求，多出来的回落本基金直接持股并说明；
 * - 目标请求串行执行：主批次已经并发过一轮，这里再并发会放大瞬时压力。
 *
 * ## 只穿一层
 *
 * 目标 ETF 自己的 `ETFCODE` 一律忽略——不递归、不再发起第三次请求。
 *
 * ## 按「持有目标 ETF 的比例」缩放（2026-12-19）
 *
 * 联接基金不是 100% 持有目标 ETF：还有 2%~4% 的现金 / 直接股票。真实敞口应是
 * `本基金市值 × 持有 ETF 占净值比 × ETF 内个股权重`。比例来自
 * `FundMNAssetAllocation.JJ`（见 `FundHoldingParser.parseFundInvestmentRatio`），
 * 随快照一起缓存 / 落盘（[FundHoldingParser.Snapshot.etfRatioPercent]）。
 *
 * 拿不到比例时**不缩放**（等价于按 100%），但会在 [Path.etfRatioPercent] 留 null，
 * 由计算层在穿透说明里明写「未取得持有比例，按目标 ETF 100% 持仓估算」，并记 WARN。
 */
object LookthroughEtfResolver {

    private const val TAG = "LookthroughEtf"

    /** 前十大合计不超过该值（百分数值）才视为「几乎只持有目标 ETF」。 */
    const val FEEDER_TOP10_MAX_PERCENT = 20.0

    /** 单轮最多为多少只不同的目标 ETF 发起二次穿透；防止脏数据把请求量放大。 */
    const val MAX_ETF_TARGETS = 32

    /** 目标 ETF 回落的原因分类：只有真正取数失败才算「抓取失败」。 */
    enum class FallbackKind {
        /** 目标 ETF 请求失败 / 抛异常：真正的取数失败。 */
        FETCH_FAILED,

        /** 目标 ETF 拿到了，但自己没有可用股票行（未披露 / 空表）：不是取数失败。 */
        TARGET_NO_HOLDINGS,

        /** 本轮目标 ETF 数量超过 [MAX_ETF_TARGETS]，未发起二次穿透：不是取数失败。 */
        TARGET_LIMIT
    }

    /** 一只联接基金的二次穿透路径。 */
    data class Path(
        val etfCode: String,
        val etfName: String,
        /**
         * 这只联接基金持有目标 ETF 的占净值比（百分数值）。
         *
         * `null` = 未取得：目标 ETF 的持仓占比**没有缩放**（等价按 100% 计），
         * 计算层必须在文案里标注，不允许静默。
         */
        val etfRatioPercent: Double? = null,
        /**
         * 目标 ETF 快照的来源（`FundHoldingParser.SOURCE_*`）。
         *
         * 计算层据此在穿透说明里标出目标 ETF 自己是「全量」还是「仅前十大」——
         * 目标 ETF 也只有前十大时，二次穿透后的敞口依然不完整，不标会被误读成全量口径
         * （2026-12-20 文案修正）。`null` = 来源未知（旧数据 / 单测手构路径）。
         */
        val targetSource: String? = null,
        /**
         * 非空 = 没拿到目标 ETF 的可用持仓，已**回落**到本基金自己的前十大。
         * 值为给用户看的原因（请求失败 / 代码无法识别 / 超出上限 / 目标也没披露）。
         */
        val fallbackReason: String? = null,
        /**
         * 回落原因分类；`null`（旧路径 / 单测手构 Path）按 [FallbackKind.FETCH_FAILED] 处理，
         * 保持既有「目标 ETF 失败」语义。
         */
        val fallbackKind: FallbackKind? = null
    ) {
        val isFallback: Boolean get() = fallbackReason != null

        /** 是否真正的取数失败；目标 ETF 自己无股票行 / 超上限未尝试都不算。 */
        val isFetchFailure: Boolean
            get() = isFallback &&
                (fallbackKind == null || fallbackKind == FallbackKind.FETCH_FAILED)
    }

    /** 解析结果：快照换成目标 ETF 的，路径留给计算层标注来源。 */
    data class Resolution(
        /** 基金归一键 → 实际用于穿透的快照（联接基金已换成目标 ETF 的）。 */
        val snapshots: Map<String, FundHoldingParser.Snapshot>,
        /** 基金归一键 → 二次穿透路径；没走二次穿透的基金不在表里。 */
        val paths: Map<String, Path>
    )

    /**
     * 是否 ETF 联接：目标 ETF 代码**能请求**，且自己的股票前十大合计很低。
     *
     * 代码必须先是 6 位纯数字（`fund_` / 市场前缀会先被剥掉）：
     * 2026-12-19 线上 `"ETFCODE": null` 被 Android `optString` 读成字面量 `"null"`，
     * 非空就进了联接分支，82 只债基/混合基金被误标「目标 ETF 未取到」。现在空值、
     * `"null"`、乱码都直接按**非联接**处理——不建 Path、不请求、不计回落。
     */
    fun isFeeder(snapshot: FundHoldingParser.Snapshot): Boolean {
        if (snapshot.etfCode.isBlank()) return false
        if (!LookthroughSymbolNormalizer.isValidFundCode(snapshot.etfCode)) return false
        // 任意一行占比 >100% 属异常报文：不能据此认定为联接基金去追目标 ETF（与计算层同口径）
        if (snapshot.stocks.any { it.ratioPercent > FundHoldingParser.MAX_RATIO_PERCENT }) {
            return false
        }
        val top10 = snapshot.stocks.sumOf { stock ->
            stock.ratioPercent.takeIf {
                it > 0.0 && it <= FundHoldingParser.MAX_RATIO_PERCENT
            } ?: 0.0
        }
        return top10 <= FEEDER_TOP10_MAX_PERCENT
    }

    /**
     * 为联接基金补抓目标 ETF 的持仓。
     *
     * @param direct 基金归一键 → 本基金自己的快照（含非联接基金，原样透传）
     * @param known 请求码（6 位）→ 本轮已经抓到的快照，用于复用「用户也直接持有目标 ETF」的情况
     * @param fetch 回源函数；单测注入假实现
     */
    suspend fun resolve(
        direct: Map<String, FundHoldingParser.Snapshot>,
        known: Map<String, FundHoldingParser.Snapshot> = emptyMap(),
        fetch: suspend (String) -> Result<FundHoldingParser.Snapshot>
    ): Resolution {
        if (direct.isEmpty()) return Resolution(direct, emptyMap())

        val paths = LinkedHashMap<String, Path>()
        // 目标 ETF 请求码 → 复用它的联接基金归一键（去重的关键）
        val byTarget = LinkedHashMap<String, MutableList<String>>()
        direct.forEach { (key, snapshot) ->
            if (!isFeeder(snapshot)) return@forEach
            val code = StockCodeManager.fundRequestCode(snapshot.etfCode)
            byTarget.getOrPut(code) { mutableListOf() } += key
        }
        if (byTarget.isEmpty()) return Resolution(direct, paths)

        val out = LinkedHashMap(direct)
        var requested = 0
        for ((code, keys) in byTarget) {
            if (requested >= MAX_ETF_TARGETS) {
                keys.forEach { key ->
                    val own = direct.getValue(key)
                    paths[key] = Path(
                        etfCode = code,
                        etfName = own.etfName,
                        fallbackReason = "本轮目标 ETF 超过 $MAX_ETF_TARGETS 只，未发起二次穿透",
                        fallbackKind = FallbackKind.TARGET_LIMIT
                    )
                }
                continue
            }
            requested++

            val outcome = known[code]?.let { Result.success(it) } ?: fetch(code)
            val target = outcome.getOrNull()
            keys.forEach { key ->
                val own = direct.getValue(key)
                when {
                    target == null -> {
                        paths[key] = Path(
                            etfCode = code,
                            etfName = own.etfName,
                            fallbackReason = outcome.exceptionOrNull()?.message
                                ?: "目标 ETF 持仓抓取失败",
                            fallbackKind = FallbackKind.FETCH_FAILED
                        )
                    }
                    // 目标拿到了但没有可用股票行（例如它自己也没披露）：回落，
                    // 否则会把这只联接基金算成「已穿透、零敞口」。
                    // 这是「目标本身没有股票行」，不是取数失败，不能据此判抓取失败。
                    target.validStocks.isEmpty() -> {
                        paths[key] = Path(
                            etfCode = code,
                            etfName = own.etfName.ifBlank { target.etfName },
                            fallbackReason = "目标 ETF 未披露股票持仓",
                            fallbackKind = FallbackKind.TARGET_NO_HOLDINGS
                        )
                    }
                    else -> {
                        val ratio = own.etfRatioPercent.takeIf {
                            it > 0.0 && it <= FundHoldingParser.MAX_RATIO_PERCENT
                        }
                        out[key] = if (ratio == null) {
                            AppLogger.w(
                                "联接基金未取得目标 ETF 持有比例，二次穿透不缩放: $key → $code" +
                                    "（${own.etfName.ifBlank { own.etfCode }}）",
                                TAG
                            )
                            target
                        } else {
                            scaleByEtfRatio(target, ratio)
                        }
                        paths[key] = Path(
                            etfCode = code,
                            etfName = own.etfName.ifBlank { target.etfName },
                            etfRatioPercent = ratio,
                            targetSource = target.source,
                            fallbackReason = null
                        )
                    }
                }
            }
        }
        return Resolution(out, paths)
    }

    /**
     * 按「持有目标 ETF 的比例」缩放目标 ETF 的持仓占比。
     *
     * 必须返回**副本**：目标 ETF 的快照可能同时被用户直接持有、或被多只联接共用，
     * 原地改会污染其它路径的敞口。缩放后 `ratioPercent` 就是「对这只联接基金净值的贡献」，
     * 计算层继续用「基金市值 × ratioPercent / 100」即得真实敞口；覆盖率同步缩放。
     */
    private fun scaleByEtfRatio(
        target: FundHoldingParser.Snapshot,
        ratioPercent: Double
    ): FundHoldingParser.Snapshot {
        val factor = ratioPercent / 100.0
        if (factor >= 1.0) return target
        return target.copy(
            stocks = target.stocks.map { it.copy(ratioPercent = it.ratioPercent * factor) },
            coveragePercent = target.coveragePercent * factor
        )
    }
}
