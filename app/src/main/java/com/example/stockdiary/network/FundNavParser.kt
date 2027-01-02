package com.example.stockdiary.network

import com.example.stockdiary.data.dividend.DividendDateValidator
import org.json.JSONObject

/**
 * 轻量净值源（天天基金移动端 FundMNBasicInformation）的**纯解析**。
 *
 * ## 为什么要有这个源
 *
 * [FundAPI] 原来取净值走 `fund.eastmoney.com/pingzhongdata/{code}.js`：那份响应是
 * 基金的**完整历史净值**，实测 0.5~2MB，而我们要的只是最新一期一个数。
 * 106 只标的在一次刷新里叠起来就是几十到上百 MB 的峰值内存，足以让系统
 * 在刷新过程中把进程回收（用户看到的是「点刷新黑屏然后闪退」，零崩溃报告）。
 *
 * 移动端接口 `FundMNewApi/FundMNBasicInformation` 只回最新一期净值，约 2.5KB，
 * 且**带基金名称**（[FundAPI.FundInfo.name] 非空是行情门面的硬契约，不能丢）。
 *
 * ## 为什么解析要抽成纯函数
 *
 * 纯 String 进、[FundAPI.FundInfo] 出，不碰网络不碰时钟，才能用真实抓到的
 * 报文做单测 —— 尤其是货币基金那条分支（见下）。
 *
 * ## 货币基金的坑（本文件最关键的十几行）
 *
 * 货币基金的单位净值恒为 1.0000，接口 `Datas.DWJZ` 里给的是**每万份收益**
 * （实测 004972 返回 `DWJZ="0.2812"`，与 legacy 文件里
 * `Data_millionCopiesIncome` 的最后一项完全一致）。
 * 把它当成单位净值，货币基金的市值会被乘成 0.2812 倍 —— 比我们要修的内存
 * 问题严重得多，因为它是**静默算错**，用户只会觉得「钱少了」。
 *
 * 所以货币基金一律：`price = 1.0`、`netWorth = 1.0`、
 * `millionCopiesIncome = DWJZ`、`changePercent = null`。
 */
object FundNavParser {

    /**
     * 货币基金的类型码：`Datas.FUNDTYPE` 为该值时 `DWJZ` 是每万份收益而非单位净值。
     *
     * 与 [MONEY_FUND_TYPE_TEXT] 取**或**：类型码是权威字段，类型文案是兜底，
     * 两个信号只要有一个说是货币基金就按货币基金处理（宁可按 1.0 处理，
     * 也不要把 0.2812 当净值）。
     */
    internal const val MONEY_FUND_TYPE_CODE = "005"

    /** 货币基金的类型文案（如 `货币型-普通货币`）。 */
    private const val MONEY_FUND_TYPE_TEXT = "货币"

    /** 货币基金的单位净值恒为 1.0。 */
    private const val MONEY_FUND_UNIT_NAV = 1.0

    /**
     * 基金画像：类型文案 `FTYPE`、类型码 `FUNDTYPE` 与跟踪指数代码 `INDEXCODE`。
     *
     * 只服务穿透页的状态归因（指数/联接、QDII 基金中基金、货币基金），**不参与**净值解析与计价。
     * 字段都可能缺失：无跟踪指数的主动基金 `INDEXCODE` 实测为 `--`；货币基金
     * `FUNDTYPE = 005` / `FTYPE = 货币型-普通货币`，是识别货币基金的权威字段。
     */
    data class FundMeta(
        val fundType: String,
        val indexCode: String,
        val fundTypeCode: String = ""
    ) {
        val isUsable: Boolean
            get() = fundType.isNotEmpty() || indexCode.isNotEmpty() || fundTypeCode.isNotEmpty()
    }

    /**
     * 解析 `FundMNBasicInformation` 的响应。
     *
     * 任一环节不成立都返回 null（调用方据此回退到 legacy 数据源），
     * **绝不返回半截数据**：
     *
     * 1. 报文可解析为 JSON 对象；
     * 2. `ErrCode` 存在且非 0 → 视为业务失败（不带头/带错 UA 时东财会回 61136）；
     * 3. `Datas` 是对象（不存在/为 null/为数组一律失败 —— 不存在的基金码
     *    返回的就是 `Datas: null`）；
     * 4. `Datas.SHORTNAME` 非空（[FundAPI.FundInfo.name] 的非空契约）；
     * 5. `Datas.FSRQ` 能归一为合法 `yyyy-MM-dd`（空值/脏日期落库后无法判断新旧，
     *    还会让字符串日期比较与复用判定失真，2026-12-31 DS-07）；
     * 6. `Datas.DWJZ` 能解析成有限且 > 0 的数 —— 与 [FundAPI] 里 legacy 路径
     *    `naw <= 0.0` 直接丢弃的语义保持一致。
     *
     * @param json HTTP 响应体
     * @param fundCode 请求时用的基金码，`Datas.FCODE` 缺失时用它兜底
     * @return 解析成功的最新一期净值；失败返回 null
     */
    /**
     * 轻量源解析结果。
     *
     * 区分 [IdentityMismatch] 与 [Failed] 是为了让调用方把「源返回了**别的基金**的数据」
     * 按**源级故障**记账（喂整源熔断 / 切 legacy 限流档），而不是按「这只基金没有净值」
     * 的符号级缺口处理：2026-12-31 22:35 真机事故中移动端接口对多只基金全部返回同一只
     * 基金（161226）的数据，旧实现把每次身份不符都记成符号级缺口 → 整源熔断永远不触发，
     * 每只基金都先白请求一次再回退下载 0.5~2MB 的 legacy 全量历史，叠加 4 路并发把进程
     * 推到约 700MB 被系统 LMK。
     */
    internal sealed interface ParseOutcome {
        data class Success(val info: FundAPI.FundInfo) : ParseOutcome
        /** 响应 FCODE 与请求代码不一致（源端缓存串号/串页） */
        object IdentityMismatch : ParseOutcome
        /** 报文缺失/畸形/字段缺失/业务报错等普通失败 */
        object Failed : ParseOutcome
    }

    fun parseBasicInfo(json: String, fundCode: String): FundAPI.FundInfo? =
        (parseBasicInfoOutcome(json, fundCode) as? ParseOutcome.Success)?.info

    internal fun parseBasicInfoOutcome(json: String, fundCode: String): ParseOutcome {
        if (json.isBlank()) return ParseOutcome.Failed

        val root = try {
            JSONObject(json)
        } catch (e: Exception) {
            return ParseOutcome.Failed
        }

        if (hasBusinessError(root)) return ParseOutcome.Failed

        val datas = root.optJSONObject("Datas") ?: return ParseOutcome.Failed

        val name = datas.optString("SHORTNAME", "").trim()
        if (name.isEmpty()) return ParseOutcome.Failed

        // 入口日期校验（trim → 取前10字符 → 形态 → 真实日历日期）：与分红日期同口径，
        // 拒收 2026/12/31、2026-1-5、2026-13-01 等脏值，避免写入缓存后无法复用/覆盖。
        val navDate = DividendDateValidator.normalizeOrNull(datas.optString("FSRQ", ""))
            ?: return ParseOutcome.Failed

        val rawNav = datas.optString("DWJZ", "").trim()
        val nav = rawNav.toDoubleOrNull()
        if (nav == null || !nav.isFinite()) return ParseOutcome.Failed
        // 货币基金 DWJZ 是「每万份收益」而非单位净值，当天无收益时合法为 0；
        // 其单位净值恒为 1.0（下方 isMoneyFund 分支处理），故不在此按 <=0 拒绝，
        // 否则货币基金偶发 0 收益会被整条剔除、退化到 legacy 路径。
        if (!isMoneyFund(datas) && nav <= 0.0) return ParseOutcome.Failed

        val observedCode = datas.optString("FCODE", "").trim()
        val code = observedCode.ifEmpty { fundCode }
        if (observedCode.isEmpty()) {
            SourceIdentityGuard.record(
                source = "fund_nav",
                requestedCode = fundCode,
                observedCode = null,
                status = SourceIdentity.UNVERIFIABLE,
                detail = "响应缺少 FCODE，沿用请求代码"
            )
        } else if (SourceIdentityGuard.checkCode(fundCode, observedCode) == SourceIdentity.MISMATCH) {
            SourceIdentityGuard.record(
                source = "fund_nav",
                requestedCode = fundCode,
                observedCode = observedCode,
                status = SourceIdentity.MISMATCH,
                detail = "净值响应属于其他基金"
            )
            // 任何 FCODE 身份不符都会打开移动端全链路静默窗，不限于 161226 串号这种
            // 已知形态：身份对不上本身就说明该出口 IP 此刻不可信。健康检查等旁路调用
            // 也会因静默窗生效而立刻停止后续无效请求。
            FundMobileGuard.markIdentityMismatch("fund_nav", fundCode, observedCode)
            return ParseOutcome.IdentityMismatch
        }

        // 累计净值只给分红对账用：LJJZ - DWJZ 应约等于历史每份分红之和。
        // 缺字段 / 非有限值时留 null（对账侧跳过），不影响净值的既有口径。
        val cumulativeNav = datas.optString("LJJZ", "").trim().toDoubleOrNull()
            ?.takeIf { it.isFinite() }

        // 货币基金：DWJZ 是每万份收益，单位净值恒为 1.0（见类注释）
        if (isMoneyFund(datas)) {
            return ParseOutcome.Success(FundAPI.FundInfo(
                name = name,
                code = code,
                price = MONEY_FUND_UNIT_NAV,
                netWorth = MONEY_FUND_UNIT_NAV,
                changePercent = null,
                date = navDate,
                millionCopiesIncome = nav,
                cumulativeNav = cumulativeNav
            ))
        }

        return ParseOutcome.Success(FundAPI.FundInfo(
            name = name,
            code = code,
            price = nav,
            // 与 legacy 路径一致：netWorth 沿用单位净值，不要在这里改成 LJJZ
            // （累计净值），否则会静默改变下游的口径
            netWorth = nav,
            // 日增长率缺失/占位符 "--" 时 toDoubleOrNull 为 null；"NaN"/"Infinity" 也会被
            // parseDouble 接受，必须过滤，否则下游 change = price * pct / 100 会变成非有限值
            changePercent = datas.optString("RZDF", "").trim().toDoubleOrNull()
                ?.takeIf { it.isFinite() },
            date = navDate,
            millionCopiesIncome = null,
            cumulativeNav = cumulativeNav
        ))
    }

    /**
     * 只解析基金画像（`FTYPE` / `INDEXCODE`），不做净值字段校验。
     *
     * 穿透层只对「没有可用股票行」的基金补这一次请求，用它替代名称启发式：
     * - `FTYPE = 指数型-海外股票` + `INDEXCODE = NDX100 / HSTECH` → 指数/联接；
     * - `FTYPE` 含 `QDII` 且 `INDEXCODE` 为空 → QDII 基金中基金。
     *
     * 报文不是 JSON / 业务报错 / `Datas` 缺失一律返回 null；`"--"`、字面量 `"null"`
     * 与空串都按「没有该字段」处理（东财的无值占位符）。
     */
    fun parseMeta(json: String, expectedCode: String): FundMeta? {
        if (json.isBlank()) return null
        val root = try {
            JSONObject(json)
        } catch (e: Exception) {
            return null
        }
        if (hasBusinessError(root)) return null
        val datas = root.optJSONObject("Datas") ?: return null
        // 身份校验（2027-01-01 真机诊断）：fundmobapi 出口 IP 配额用尽后，任意 FCODE 都回
        // 同一只基金（实测全变成 161226）的完整画像；不校验会把别的基金的 FTYPE / INDEXCODE
        // 当成这只的。缺失 FCODE 同样按「无法确认」拒绝（返回 null 退回名称启发式），不猜。
        val observed = datas.optString("FCODE", "").trim()
        if (observed.isEmpty()) {
            SourceIdentityGuard.record(
                source = "fund_profile",
                requestedCode = expectedCode,
                observedCode = null,
                status = SourceIdentity.UNVERIFIABLE,
                detail = "画像响应缺少 FCODE"
            )
            return null
        }
        if (SourceIdentityGuard.checkCode(expectedCode, observed) == SourceIdentity.MISMATCH) {
            SourceIdentityGuard.record(
                source = "fund_profile",
                requestedCode = expectedCode,
                observedCode = observed,
                status = SourceIdentity.MISMATCH,
                detail = "画像响应属于其他基金"
            )
            FundMobileGuard.markIdentityMismatch("fund_profile", expectedCode, observed)
            return null
        }
        val meta = FundMeta(
            fundType = readMetaText(datas, "FTYPE"),
            indexCode = readMetaText(datas, "INDEXCODE"),
            fundTypeCode = readMetaText(datas, "FUNDTYPE")
        )
        return meta.takeIf { it.isUsable }
    }

    /** 读画像字段：JSON null、`"null"`、`"--"` 一律当空。 */
    private fun readMetaText(obj: JSONObject, key: String): String {
        val raw = obj.opt(key) ?: return ""
        if (raw == JSONObject.NULL) return ""
        val text = raw.toString().trim()
        return if (text == "--" || text.equals("null", ignoreCase = true)) "" else text
    }

    /**
     * 业务层是否报错：`ErrCode` 存在且不等于 0。
     *
     * `ErrCode` 缺失时不算错 —— 该字段在部分响应里本来就不带，
     * 真正的可用性由后面的 `Datas` / 净值字段把关。
     */
    private fun hasBusinessError(root: JSONObject): Boolean {
        if (!root.has("ErrCode") || root.isNull("ErrCode")) return false
        return root.optInt("ErrCode", -1) != 0
    }

    /** 货币基金判定：类型码与类型文案取或，任一命中即按货币基金处理。 */
    private fun isMoneyFund(datas: JSONObject): Boolean {
        val typeCode = datas.optString("FUNDTYPE", "").trim()
        if (typeCode == MONEY_FUND_TYPE_CODE) return true
        return datas.optString("FTYPE", "").trim().contains(MONEY_FUND_TYPE_TEXT)
    }
}
