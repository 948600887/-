package com.example.stockdiary.network

import com.example.stockdiary.utils.AppLogger
import org.json.JSONArray
import org.json.JSONObject

/**
 * 天天基金移动端持仓明细（`FundMNInverstPosition`）的**纯解析**。
 *
 * 数据源实测字段（探针 `fund_holding_probe.py`，2026-12-17）：
 * - 顶层 `Expansion` = 报告期（`yyyy-MM-dd`），`Success` / `ErrCode` = 业务状态；
 * - `Datas.fundStocks[]`：`GPDM`（代码）、`GPJC`（名称）、`JZBL`（占净值比，
 *   **百分数值**：9.96 表示 9.96%）、`NEWTEXCH`（交易所）、
 *   `INDEXCODE`（行业代码）、`INDEXNAME`（行业名称）；
 * - `Datas.fundboods[]` 债券持仓、`Datas.fundfofs[]` FOF 持仓：占比字段是 `ZJZBL`
 *   （同样是百分数值），2026-12-18 起按行累加成债券 / FOF 总占比，不再只数条数；
 * - `Datas.ETFCODE` / `Datas.ETFSHORTNAME`：ETF 联接基金的目标 ETF，供二次穿透
 *
 * ## 为什么失败必须抛异常，不能返回空列表
 *
 * 持仓是「看穿一层」的输入：解析失败若被静默当成「这只基金没有持仓」，
 * 覆盖率卡会把失败基金算成「已穿透 0 只标的」，用户看到的是**假的完整结果**，
 * 而不是「抓取失败、请重试」。所以业务失败 / 结构异常 / 单行占比非法一律
 * 抛 [FundHoldingParseException]，由 [FundHoldingAPI] 转成明确的 Result.failure。
 *
 * ## 唯一例外：合法「尚未披露」返回空快照（2026-12-18）
 *
 * `Success=true` / `ErrCode=0`、`Expansion` 为空且 `fundStocks` / `fundboods` / `fundfofs`
 * 三类持仓都没有（null 或空数组）——实测 031567（创金合信全球芯片(QDII)T 份额）即此形态。
 * 这不是抓取失败，是基金还没披露季报前十大，因此返回空快照（`reportDate=""`、
 * `stocks=[]`、`bondCount=0`、`fofCount=0`）。这种形态与「代码不存在」完全同形，
 * 计算层只能按报告期有无 / 债券 FOF 占比归为「尚未披露」或「无法判断」，
 * 本地唯一可靠的区分信号是代码形态（见 `LookthroughSymbolNormalizer.isValidFundCode`）。
 * 若 `reportDate` 为空但**有**持仓（例如有股票行）→ 仍是结构异常，照旧抛异常；
 * `Datas` 缺失同样照旧抛异常。
 *
 * `JZBL` 是百分数值，这里**原样保留**为 [StockHolding.ratioPercent]；
 * 换算成倍数（/100）在 `PortfolioLookthroughCalculator` 做，且那里**不再乘汇率**
 * ——汇率已由资产侧 `totalValueCny` 承担，重复乘会把敞口算小一个汇率倍数。
 */
object FundHoldingParser {

    /**
     * 单只标的占净值比上限：超过 100% 不可能，0 则是无意义的空行。
     *
     * 计算层（敞口）与二次穿透（判断目标 ETF 有没有可用持仓）共用这一条，
     * 避免两处各写一个 100.0 后漂移。
     */
    const val MAX_RATIO_PERCENT = 100.0

    /**
     * 快照补全口径版本（2027-01-02）。
     *
     * 旧版本在「档案空表 + 移动端静默窗」时会把画像 / 基金投资占比全丢掉，留下
     * `isEmptyArchive` 且 `etfCode` 为空、`fundInvestmentPercent=0` 的空快照并按 24 小时
     * 缓存——501312 / 501225 / 013402 因此一直显示无数据，且装新包后旧快照仍命中缓存、
     * 不点强刷就永远不重抓。磁盘 JSON 里没有 `enrichmentVersion` 字段的旧文件读回为 0，
     * 由 [FundHoldingTtlPolicy] 视作已过期，让进入态静默补抓一次自愈；新抓到的快照由
     * [FundHoldingAPI] 统一盖成当前版本。
     */
    const val ENRICHMENT_VERSION = 1

    private const val TAG = "FundHoldingParser"

    /**
     * 快照的来源标识：决定缓存 TTL、覆盖率卡文案与「数据来源」汇总。
     *
     * - [SOURCE_ARCHIVE_FULL]：网页端档案接口的半年报 / 年报**全部持仓**（覆盖率 90%+，
     *   按披露周期最长 30 天）；档案接口明确返回空表（货币 ETF 等）也用这个来源，
     *   由快照自身的「无持仓」把状态归为「无股票持仓」，不再单设来源常量（2026-12-19 产品裁决）；
     * - [SOURCE_ARCHIVE_QUARTER]：网页端档案接口的**季报明细**（行数远多于前十大，
     *   按披露周期最长 30 天）；
     * - [SOURCE_ARCHIVE_BOND]：债券 ETF 的 `zqcc` 债券持仓（无股票行，6 小时短 TTL）；
     * - [SOURCE_MOBILE]：移动端 `FundMNInverstPosition` 回落（前十大，7 天；514 限流回落 3 小时）。
     */
    const val SOURCE_ARCHIVE_FULL = "archive_full"
    const val SOURCE_ARCHIVE_QUARTER = "archive_quarter"
    const val SOURCE_ARCHIVE_BOND = "archive_bond"
    const val SOURCE_MOBILE = "mobile"

    /** 一行股票持仓（`Datas.fundStocks[]`）。 */
    data class StockHolding(
        val code: String,
        val name: String,
        /** 占净值比的**百分数值**：9.96 = 9.96%，计算敞口时要 /100。 */
        val ratioPercent: Double,
        val exchange: String,
        val indexCode: String,
        val industry: String
    )

    /**
     * 解析后的持仓快照。
     *
     * [fetchedAt] 是**抓取时刻**（不是报告期）：内存缓存复用时原样带着它，
     * UI 可以显示「这份数据什么时候抓的」，不会把缓存误认成刚抓到的。
     */
    data class Snapshot(
        val fundCode: String,
        /** 报告期（`Expansion`，形如 `2026-06-30`）；合法「尚未披露」响应为空串。 */
        val reportDate: String,
        val stocks: List<StockHolding>,
        val bondCount: Int,
        val fofCount: Int,
        /** 债券持仓 `ZJZBL` 合计（百分数值）；解析失败的行按 0 计，仅用于构成展示。 */
        val bondRatioPercent: Double = 0.0,
        /** FOF 持仓 `ZJZBL` 合计（百分数值）；同上。 */
        val fofRatioPercent: Double = 0.0,
        /** ETF 联接基金的目标 ETF 代码（`Datas.ETFCODE`），非联接为空串。 */
        val etfCode: String = "",
        /** 目标 ETF 简称（`Datas.ETFSHORTNAME`），UI 上标「经目标 ETF XXX 穿透」。 */
        val etfName: String = "",
        /**
         * 联接基金持有目标 ETF 的**占净值比**（百分数值，来自 `FundMNAssetAllocation.JJ`）。
         *
         * 二次穿透用它缩放目标 ETF 的持仓占比：真实敞口 = 本基金市值 × 本比例 × ETF 内占比。
         * `0.0` = **未取得**（非联接 / 接口没给），此时不缩放，并由穿透说明与日志明确标注，
         * 不静默按 100% 冒充已缩放。
         */
        val etfRatioPercent: Double = 0.0,
        /**
         * 基金类型文案（移动端基本信息的 `FTYPE`，如「指数型-海外股票」「QDII-普通股票」「货币型-普通货币」）。
         *
         * 只在**没有可用股票行**时补抓一次（`FundHoldingAPI.withFundProfile`），
         * 用于替代名称启发式判断「指数/联接」「QDII 基金中基金」「货币基金」。空串 = 未取得。
         */
        val fundType: String = "",
        /**
         * 基金类型码（移动端基本信息的 `FUNDTYPE`，如 `005` = 货币型）。
         *
         * 与 [fundType] 一起作为货币基金的权威判据；空串 = 未取得（旧缓存 / 请求失败）。
         */
        val fundTypeCode: String = "",
        /** 跟踪指数代码（`INDEXCODE`，如 `NDX100` / `HSTECH`）；无跟踪指数时为空串。 */
        val indexCode: String = "",
        /**
         * 基金投资占净值比（移动端资产配置的 `JJ`，百分数值）。
         *
         * 与 [fofRatioPercent] 分开：后者是 `fundfofs` 明细行的合计，QDII 基金中基金
         * 的明细不公开、只有这个总占比（实测 501312 2026-09-30 = 94.67）。
         */
        val fundInvestmentPercent: Double = 0.0,
        val fetchedAt: Long = System.currentTimeMillis(),
        /** 由 [FundHoldingAPI] 在命中内存缓存时置 true，解析器本身恒为 false。 */
        val isFromCache: Boolean = false,
        /**
         * 这份快照覆盖了多少净值（合法股票占比合计，百分数值）。
         *
         * 半年报 / 年报全量约 90%~99%，季报明细 19%~28%，移动端前十大 9%~22%，
         * 债券快照为 0（占比记在 [bondRatioPercent]）。覆盖率卡用它解释「敞口合计」
         * 与「基金市值」的差额，不再假设差额只是「前十大之外」。
         */
        val coveragePercent: Double = 0.0,
        /** 来源标识，取值见 `SOURCE_*` 常量；默认移动端（历史快照都是它）。 */
        val source: String = SOURCE_MOBILE,
        /**
         * 这份快照是不是「档案接口被限流（HTTP 514）后回落移动端」的产物。
         *
         * [FundHoldingAPI] 在档案闸关闭（514 熔断 / 单只负缓存）时置 true；
         * 覆盖率卡据此把「限流回落」与「真的只有前十大」分开，不再混成一个数。
         * 仅对 [SOURCE_MOBILE] 快照有意义，档案快照恒为 false。
         * **不跨进程**（2026-12-20 修正）：它对应 3 小时短 TTL，[FundHoldingAPI] 不把这类
         * 快照写盘、启动读回时也直接跳过；覆盖率卡据此显示「档案限流回落，预计 X 后重试」。
         */
        val archiveThrottled: Boolean = false,
        /**
         * 补全口径版本：默认当前版本（新构造的快照都算新口径）；磁盘旧文件没有该字段时
         * 由 [FundHoldingDiskStore] 显式读成 0，交给 TTL 策略判定为需要补抓的旧快照。
         */
        val enrichmentVersion: Int = ENRICHMENT_VERSION
    ) {
        /** 参与敞口计算的股票行：占比必须落在 `(0, 100]`。 */
        val validStocks: List<StockHolding>
            get() = stocks.filter {
                it.ratioPercent > 0.0 && it.ratioPercent <= MAX_RATIO_PERCENT
            }

        /** 是否半年报 / 年报的全量持仓（决定文案标「全量」；缓存最长 30 天且不超披露截止日）。 */
        val isFullHoldings: Boolean
            get() = source == SOURCE_ARCHIVE_FULL

        /**
         * 这份快照是否真的披露了持仓（股票 / 债券 / FOF 任一非空）。
         *
         * 档案接口明确返回空表时也会产出快照（`source=archive_*`、无报告期、三类全空），
         * 覆盖率卡与状态分型靠它把「无股票持仓」和「全量」区分开——空表不是全量。
         */
        val hasHoldings: Boolean
            get() = validStocks.isNotEmpty() || bondCount > 0 || fofCount > 0

        /**
         * 档案接口回了空表、且移动端也没给到任何明细：**这只基金没有任何可穿透的数据**。
         *
         * 由 [FundHoldingAPI] 在「jjcc + zqcc 都没回报告期」且移动端回落无明细时产出：
         * 来源仍是档案（`archive_*`）、报告期为空、三类持仓全空。
         * 编排层据此把它从「已补 X/Y」里排除（2026-12-21）——它不是「补到了」，
         * 只是「档案和移动端都没有」；不排除的话界面上的已补数会虚高。
         *
         * 与 [hasHoldings] 的区别：`archive_bond`（只有债券前十大）也是 `hasHoldings=true`，
         * 那是真的有数据；空表则两个维度都为空。
         */
        val isEmptyArchive: Boolean
            get() = !hasHoldings && reportDate.isBlank() && source != SOURCE_MOBILE
    }

    /**
     * 失败归属：决定这次失败要不要喂「整源熔断」。
     *
     * - [SOURCE]：源级故障（网络/网关/反爬/接口契约变化）→ 计入连续失败，可熔断；
     * - [SYMBOL]：单只基金的数据缺口（代码不存在、某行占比非法、缺报告期）→ **不计入**，
     *   否则库里 3 只异常代码就能把整个穿透页永久禁用（2026-12-18 审查 P0-2）。
     *
     * 与 [com.example.stockdiary.network.FundAPI] 的 `NavFailureKind.SYMBOL` 同一口径：
     * 个别标的数据缺失不该连坐整个源。
     */
    enum class FailureKind { SOURCE, SYMBOL }

    /** 明确的解析/业务失败；message 已含基金码与原因，可直接展示或记日志。 */
    class FundHoldingParseException(
        message: String,
        val kind: FailureKind = FailureKind.SYMBOL,
        /**
         * true = 客户端限流闸门短路（串号静默窗 / 同域限流熔断中），**不是**真的源级失败。
         *
         * 2027-01-02：静默窗内每只无档案明细的基金都会走移动端回落并被闸门短路，
         * 若计进连续失败 8 次就把整条持仓源熔断 60s（真机 003545 显示「冷却中」），
         * 连档案明明可用的基金也一起挡住。这类闸门短路只记日志、不喂熔断。
         */
        val gateShortCircuited: Boolean = false
    ) : Exception(message)

    /**
     * 解析一份持仓响应。业务 / 结构失败一律抛 [FundHoldingParseException]，绝不返回半截数据；
     * 唯一例外是「合法尚未披露」：`Expansion` 为空且三类持仓都没有 → 返回空快照（reportDate=""）。
     *
     * @param json HTTP 响应体
     * @param fundCode 请求用的基金码，用于错误信息定位
     */
    fun parse(json: String, fundCode: String): Snapshot {
        if (json.isBlank()) {
            throw FundHoldingParseException(
                "持仓响应为空: fundCode=$fundCode",
                FailureKind.SOURCE
            )
        }

        val root = try {
            JSONObject(json)
        } catch (e: Exception) {
            throw FundHoldingParseException(
                "持仓响应不是合法 JSON: fundCode=$fundCode（${e.message ?: e.javaClass.simpleName}）",
                FailureKind.SOURCE
            )
        }

        checkBusinessStatus(root, fundCode)

        // 持仓字段必须先于报告期判空读取：合法「尚未披露」响应只有「报告期空 + 三类持仓都空」
        // 这一种形态（031567 实测）；报告期空但有持仓仍是结构异常。Datas 缺失照旧抛错。
        val datas = root.optJSONObject("Datas")
            ?: throw FundHoldingParseException(
                "持仓响应 Datas 缺失或不是对象: fundCode=$fundCode",
                FailureKind.SOURCE
            )

        val stocks = parseStocks(datas, fundCode)
        val bonds = datas.optJSONArray("fundboods")
        val fofs = datas.optJSONArray("fundfofs")
        val bondCount = bonds?.length() ?: 0
        val fofCount = fofs?.length() ?: 0
        val bondRatio = sumRatioPercent(bonds, "ZJZBL", "ZQBL")
        val fofRatio = sumRatioPercent(fofs, "ZJZBL", "JJBL")
        val etfCode = readText(datas, "ETFCODE")
        val etfName = readText(datas, "ETFSHORTNAME")
        val reportDate = extractReportDate(root)

        if (reportDate.isEmpty()) {
            if (stocks.isEmpty() && bondCount == 0 && fofCount == 0) {
                return Snapshot(
                    fundCode = fundCode,
                    reportDate = "",
                    stocks = emptyList(),
                    bondCount = 0,
                    fofCount = 0,
                    bondRatioPercent = 0.0,
                    fofRatioPercent = 0.0,
                    etfCode = etfCode,
                    etfName = etfName,
                    coveragePercent = 0.0,
                    source = SOURCE_MOBILE
                )
            }
            throw FundHoldingParseException(
                "持仓响应缺少报告期 Expansion: fundCode=$fundCode",
                FailureKind.SYMBOL
            )
        }

        return Snapshot(
            fundCode = fundCode,
            reportDate = reportDate,
            stocks = stocks,
            bondCount = bondCount,
            fofCount = fofCount,
            bondRatioPercent = bondRatio,
            fofRatioPercent = fofRatio,
            etfCode = etfCode,
            etfName = etfName,
            // 移动端快照的覆盖率就是前十大的合法占比合计；调用方（覆盖率卡）据此
            // 解释「敞口 + 未穿透 < 基金市值」的差额，不再把所有差额都叫「前十大之外」。
            coveragePercent = stocks.sumOf { row ->
                row.ratioPercent.takeIf { it > 0.0 && it <= MAX_RATIO_PERCENT } ?: 0.0
            },
            source = SOURCE_MOBILE
        )
    }

    /**
     * 读文本字段：JSON null 与字符串 `"null"` 一律当空。
     *
     * 坑：Android `JSONObject.optString(key, "")` 对 `"ETFCODE": null` 返回的是字面量
     * `"null"`（不是 fallback），不是空串。2026-12-19 线上 82 只非联接基金因此被当成
     * 联接（etfCode 非空）进了二次穿透回落分支，覆盖率卡还把它们算成「目标 ETF 未取到」。
     */
    private fun readText(obj: JSONObject, key: String): String {
        val raw = obj.opt(key) ?: return ""
        if (raw == JSONObject.NULL) return ""
        val text = raw.toString().trim()
        return if (text.equals("null", ignoreCase = true)) "" else text
    }

    /**
     * 债券 / FOF 持仓行的占比累加（百分数值）。
     *
     * 字段名按实测优先级取 [keys] 里第一个能解析出数字的：新报文是 `ZJZBL`，
     * 早期版本 / 其它接口形态给的是 `ZQBL`（债）/ `JJBL`（基金）。
     *
     * 与股票行不同，这里的占比只用于「基金构成」展示，不参与金额计算，因此**不抛异常**：
     * 单行缺失 / 非数字 / 越界一律跳过，避免一个展示字段把整只基金的穿透打挂。
     * 合计封顶 100%，防止脏数据把占比显示成 180%。
     */
    private fun sumRatioPercent(array: JSONArray?, vararg keys: String): Double {
        if (array == null) return 0.0
        var sum = 0.0
        for (index in 0 until array.length()) {
            val row = array.optJSONObject(index) ?: continue
            val value = keys.firstNotNullOfOrNull { key -> readPercent(row, key) } ?: continue
            if (!value.isFinite() || value <= 0.0 || value > 100.0) continue
            sum += value
        }
        return sum.coerceAtMost(100.0)
    }

    /** 从一行里读百分数值：JSON 数字或数字字符串都接受；缺失 / 非法返回 null。 */
    private fun readPercent(row: JSONObject, key: String): Double? = when (val raw = row.opt(key)) {
        is Number -> raw.toDouble()
        is String -> raw.trim().toDoubleOrNull()
        else -> null
    }

    /**
     * `Success=false` 或 `ErrCode!=0` 一律判失败；字段缺失也算失败。
     *
     * 不设「ErrCode 缺失就当 0」的默认值：那正是「静默丢数据」的入口。
     */
    private fun checkBusinessStatus(root: JSONObject, fundCode: String) {
        val success = root.optBoolean("Success", false)
        val errCodeValue = root.opt("ErrCode")
        if (errCodeValue == null) {
            throw FundHoldingParseException(
                "持仓响应缺少 ErrCode: fundCode=$fundCode",
                FailureKind.SOURCE
            )
        }
        val errCode = errCodeValue.toString().trim()
        val errMsg = root.optString("ErrMsg", "")
            .ifBlank { root.optString("Message", "") }
            .ifBlank { "无错误描述" }

        if (!success || errCode != "0" && errCode != "0.0") {
            throw FundHoldingParseException(
                "持仓源业务失败: fundCode=$fundCode Success=$success ErrCode=$errCode ErrMsg=$errMsg",
                businessFailureKind(errCode, errMsg)
            )
        }
    }

    /**
     * 业务失败是「源挂了」还是「这只基金没有」。
     *
     * - 61136403 是东财「网络繁忙」的固定码（2026-12-18 真机 109 只全挂就是它）→ 源级；
     * - 描述里明确说代码不存在/查不到 → 符号级；
     * - 其余默认源级：宁可熔断让用户稍后重试，也不要把一次全站故障当成 109 只基金各自缺失、
     *   每只都重打一遍请求。
     */
    private fun businessFailureKind(errCode: String, errMsg: String): FailureKind {
        if (errCode == "61136403") return FailureKind.SOURCE
        val symbolLevel = listOf("不存在", "无此", "没有", "未找到", "not found", "无数据")
        return if (symbolLevel.any { errMsg.contains(it, ignoreCase = true) }) {
            FailureKind.SYMBOL
        } else {
            FailureKind.SOURCE
        }
    }

    /**
     * 报告期：正常是字符串（`2026-06-30`）；个别版本会给单键对象，
     * 取其中第一个非空字符串，避免整份数据因包装形态变化被判失败。
     */
    private fun extractReportDate(root: JSONObject): String {
        return when (val raw = root.opt("Expansion")) {
            is String -> raw.trim()
            is JSONObject -> raw.keys().asSequence()
                .map { key -> raw.optString(key, "") }
                .firstOrNull { it.isNotBlank() }
                ?.trim()
                .orEmpty()
            else -> ""
        }
    }

    /**
     * 逐行解析股票持仓。代码为空或占比非法都抛异常：
     * 静默跳过一行 = 少算一份敞口，且没有任何提示，比整只基金失败更难发现。
     */
    private fun parseStocks(datas: JSONObject, fundCode: String): List<StockHolding> {
        val array = datas.optJSONArray("fundStocks") ?: return emptyList()
        val result = ArrayList<StockHolding>(array.length())
        for (index in 0 until array.length()) {
            val row = array.optJSONObject(index)
                ?: throw FundHoldingParseException(
                    "持仓股票第 ${index + 1} 行不是对象: fundCode=$fundCode"
                )
            val code = row.optString("GPDM", "").trim()
            if (code.isEmpty()) {
                throw FundHoldingParseException(
                    "持仓股票第 ${index + 1} 行缺少 GPDM: fundCode=$fundCode"
                )
            }
            val ratioText = row.optString("JZBL", "").trim()
            val ratio = ratioText.toDoubleOrNull()
            if (ratio == null || !ratio.isFinite() || ratio < 0.0) {
                throw FundHoldingParseException(
                    "持仓股票 ${code} 的 JZBL 非法（'$ratioText'）: fundCode=$fundCode"
                )
            }
            result.add(
                StockHolding(
                    code = code,
                    name = row.optString("GPJC", "").trim(),
                    ratioPercent = ratio,
                    exchange = row.optString("NEWTEXCH", "").trim(),
                    indexCode = row.optString("INDEXCODE", "").trim(),
                    industry = row.optString("INDEXNAME", "").trim()
                )
            )
        }
        return result
    }

    /**
     * 解析 `FundMNAssetAllocation`（移动端资产配置）里的**基金投资占净值比** `JJ`。
     *
     * 联接基金只持有目标 ETF 一只基金，`JJ` 就是「持有目标 ETF 的比例」（实测
     * 000961 2026-09-30 = 90.23、110020 = 91.x），二次穿透用它缩放目标 ETF 的持仓占比。
     *
     * 取 `FSRQ`（报告期）最新的一行；字段缺失 / 非数字 / 越界（≤0 或 >100）一律返回 null，
     * 由调用方按「未取得」处理并标注，绝不默默按 100% 计。纯解析、不抛异常：
     * 这只是展示精度的增强，不能因为它把整份持仓快照打挂。
     *
     * @param fundCode 请求码（6 位数字），用于行级身份自检：实测该接口行里带 `FCODE`
     * 字段（2027-01-02 复核），与请求码不符的行直接丢弃并 WARN——不参考持仓链路的
     * 串号静默窗（该接口无历史串号记录），只防单行错配。null = 不校验（兼容旧调用）。
     */
    fun parseFundInvestmentRatio(json: String, fundCode: String? = null): Double? {
        if (json.isBlank()) return null
        val root = try {
            JSONObject(json)
        } catch (e: Exception) {
            return null
        }
        val rows = root.optJSONArray("Datas") ?: return null
        var latestDate = ""
        var latestRatio: Double? = null
        for (index in 0 until rows.length()) {
            val row = rows.optJSONObject(index) ?: continue
            val date = row.optString("FSRQ", "").trim()
            if (latestRatio != null && date <= latestDate) continue
            // 行级身份自检：接口行里带 FCODE（该接口无历史串号记录，不开静默窗），
            // 只做「不符则丢弃该行并 WARN」——行里没带 FCODE 时不拦截，保持宽容解析。
            val rowFcode = row.optString("FCODE", "").trim()
            if (fundCode != null && rowFcode.isNotEmpty() && rowFcode != fundCode) {
                AppLogger.w(
                    "资产配置行 FCODE=$rowFcode 与请求码 $fundCode 不符，丢弃该行 JJ",
                    TAG
                )
                continue
            }
            val value = readPercent(row, "JJ") ?: continue
            if (!value.isFinite() || value <= 0.0 || value > MAX_RATIO_PERCENT) continue
            latestDate = date
            latestRatio = value
        }
        return latestRatio
    }
}
