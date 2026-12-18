package com.example.stockdiary.network

import org.json.JSONObject

/**
 * 天天基金移动端持仓明细（`FundMNInverstPosition`）的**纯解析**。
 *
 * 数据源实测字段（探针 `fund_holding_probe.py`，2026-12-17）：
 * - 顶层 `Expansion` = 报告期（`yyyy-MM-dd`），`Success` / `ErrCode` = 业务状态；
 * - `Datas.fundStocks[]`：`GPDM`（代码）、`GPJC`（名称）、`JZBL`（占净值比，
 *   **百分数值**：9.96 表示 9.96%）、`NEWTEXCH`（交易所）、
 *   `INDEXCODE`（行业代码）、`INDEXNAME`（行业名称）；
 * - `Datas.fundboods[]` 债券持仓、`Datas.fundfofs[]` FOF 持仓。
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
 * `stocks=[]`、`bondCount=0`、`fofCount=0`），由 `PortfolioLookthroughCalculator` 的
 * `snapshot.stocks.isEmpty()` 分支归为「未披露前十大股票持仓」。
 * 若 `reportDate` 为空但**有**持仓（例如有股票行）→ 仍是结构异常，照旧抛异常；
 * `Datas` 缺失同样照旧抛异常。
 *
 * `JZBL` 是百分数值，这里**原样保留**为 [StockHolding.ratioPercent]；
 * 换算成倍数（/100）在 `PortfolioLookthroughCalculator` 做，且那里**不再乘汇率**
 * ——汇率已由资产侧 `totalValueCny` 承担，重复乘会把敞口算小一个汇率倍数。
 */
object FundHoldingParser {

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
        val fetchedAt: Long = System.currentTimeMillis(),
        /** 由 [FundHoldingAPI] 在命中内存缓存时置 true，解析器本身恒为 false。 */
        val isFromCache: Boolean = false
    )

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
        val kind: FailureKind = FailureKind.SYMBOL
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
        val bondCount = datas.optJSONArray("fundboods")?.length() ?: 0
        val fofCount = datas.optJSONArray("fundfofs")?.length() ?: 0
        val reportDate = extractReportDate(root)

        if (reportDate.isEmpty()) {
            if (stocks.isEmpty() && bondCount == 0 && fofCount == 0) {
                return Snapshot(
                    fundCode = fundCode,
                    reportDate = "",
                    stocks = emptyList(),
                    bondCount = 0,
                    fofCount = 0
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
            fofCount = fofCount
        )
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
}
