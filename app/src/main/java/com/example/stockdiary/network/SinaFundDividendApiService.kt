package com.example.stockdiary.network

import com.example.stockdiary.common.APIEndpoints
import com.example.stockdiary.common.Timeouts
import com.example.stockdiary.data.dividend.DividendDateValidator
import com.example.stockdiary.data.dividend.DividendRecord
import com.example.stockdiary.utils.AppLogger
import java.io.IOException
import java.math.BigDecimal
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject

/**
 * 新浪基金分红 JSON 源（`FdFundService.getJJFHAll`）。
 *
 * ## 为什么把它放在基金分红链的最前面
 *
 * fhsp 是 HTML 页面：解析受表头改版、反爬页、串页身份校验影响，且一次只覆盖一只基金。
 * 新浪这个接口一次返回**全历史**结构化 JSON，覆盖场外、ETF、LOF、REIT 与老封基，
 * 字段口径（元/10 份）与 [DividendRecord.dividendPerShare] 一致，映射不需要二次换算。
 *
 * ## 空结果不能单独当结论
 *
 * 新浪对**不存在的代码**也返回同样的 `fh:[]`（`999999` 与「真的没分红」同形），
 * 所以本类只负责「把应答解析成记录」；「空结果是否可信」由仓库层结合基金档案
 * （[fundExists]）与东财年度库（[EastmoneyFundDividendAnnualApiService]）三方判定。
 *
 * ## 拆分判定
 *
 * `cf[]` 是拆分/份额折算。非空就说明这只基金发生过拆分——比在 HTML 里扫拆分表更准，
 * 而且这个事实会影响分红对账的净值恒等式（见 `FundDividendFetchOutcome.hasSplit`）。
 */
class SinaFundDividendApiService {

    internal var client: OkHttpClient = NetworkClient.defaultClient

    /**
     * 拉取一只基金的全历史分红。
     *
     * @param onExchange 场内份额（ETF / REIT / LOF）为 true：除息日与派息日优先取 `*_cn`；
     *        场外份额为 false：优先取 `*_cw`。两套日期在场内外可能不同，不能混用。
     * @return 失败（HTTP 非 2xx / JSON 异常 / status.code != 0）返回 failure；
     *         成功但无分红返回 success(空记录)，**不代表**「确实没分红」。
     */
    internal suspend fun fetchDividendHistory(
        fundCode: String,
        onExchange: Boolean
    ): Result<SinaFundDividendResult> = withContext(Dispatchers.IO) {
        try {
            if (HostTrafficGate.isBlocked(HostTrafficGate.HOST_SINA_FUND_DIVIDEND)) {
                return@withContext Result.failure(IOException("新浪基金分红同域流量闸熔断中"))
            }
            HostTrafficGate.acquire(
                HostTrafficGate.HOST_SINA_FUND_DIVIDEND,
                TrafficPriority.BACKGROUND
            )
            val url = "$BASE_URL?symbol=$fundCode"
            AppLogger.apiUrl("GET", url, TAG)
            val request = Request.Builder()
                .url(url)
                .header("User-Agent", APIEndpoints.Headers.USER_AGENT_BARE)
                .build()
            val response = client.newCall(request).awaitResponse(Timeouts.REQUEST_HARD_DEADLINE_MS)
            val text = response.use { resp ->
                if (!resp.isSuccessful) {
                    if (resp.code == HostTrafficGate.THROTTLE_HTTP_CODE ||
                        resp.code == HostTrafficGate.TOO_MANY_REQUESTS_HTTP_CODE
                    ) {
                        HostTrafficGate.markThrottled(
                            HostTrafficGate.HOST_SINA_FUND_DIVIDEND,
                            "sina-dividend:$fundCode",
                            resp.code
                        )
                    }
                    return@withContext Result.failure(IOException("新浪基金分红 HTTP ${resp.code}"))
                }
                ResponseBodyLimits.readTextLimited(resp.body)
                    ?: return@withContext Result.failure(IOException("新浪基金分红响应体为空或超限"))
            }
            val parsed = parseSinaFundDividendResponse(text, onExchange)
                ?: return@withContext Result.failure(IOException("新浪基金分红响应无法解析[$fundCode]"))
            Result.success(parsed)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.w("新浪基金分红获取失败[$fundCode]: ${e.message}", TAG)
            Result.failure(e)
        }
    }

    /**
     * 基金档案是否存在（用东财轻量档 `FundMNBasicInformation`）。
     *
     * 只回答「这个代码是不是一只真实存在的基金」，不返回净值/名称。
     * 网络失败或响应异常返回 `null`（未知），调用方**不得**把未知当「不存在」。
     */
    suspend fun fundExists(fundCode: String): Boolean? = withContext(Dispatchers.IO) {
        try {
            // 与 FundAPI 轻量净值接口同一套 fundmobapi 请求口径（Wap/EFund/2.0.0 + Mozilla UA）：
            // 旧的 deviceid=1&plat=Android&version=1 会被服务端回 Success=false，解析成 null，
            // 日志里满屏「档案接口=null」，可信空结论永远确认不了、只能反复回落 fhsp。
            // 2027-01-02 诊断：源端配额耗尽后该接口同样串号回 161226，静默窗内直接按「未知」
            // 返回 null、不再请求——否则一次分红同步会连撞几十次「来源身份不符[fund_profile]」。
            if (FundMobileGuard.isQuarantined()) return@withContext null
            if (HostTrafficGate.isBlocked(HostTrafficGate.HOST_FUND_MOBILE)) return@withContext null
            HostTrafficGate.acquire(HostTrafficGate.HOST_FUND_MOBILE, TrafficPriority.BACKGROUND)
            val request = Request.Builder()
                .url("$PROFILE_URL?FCODE=$fundCode&deviceid=Wap&plat=Wap&product=EFund&version=2.0.0")
                .header("User-Agent", APIEndpoints.Headers.USER_AGENT_BARE)
                .build()
            val response = client.newCall(request).awaitResponse(Timeouts.REQUEST_HARD_DEADLINE_MS)
            val text = response.use { resp ->
                if (resp.code == HostTrafficGate.THROTTLE_HTTP_CODE ||
                    resp.code == HostTrafficGate.TOO_MANY_REQUESTS_HTTP_CODE
                ) {
                    HostTrafficGate.markThrottled(
                        HostTrafficGate.HOST_FUND_MOBILE,
                        "fund-exists:$fundCode",
                        resp.code
                    )
                }
                if (!resp.isSuccessful) return@withContext null
                ResponseBodyLimits.readTextLimited(resp.body) ?: return@withContext null
            }
            parseFundProfileExists(text, fundCode)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.w("基金档案确认失败[$fundCode]: ${e.message}", TAG)
            null
        }
    }

    companion object {
        private const val TAG = "SinaFundDividend"
        private const val BASE_URL =
            "https://stock.finance.sina.com.cn/fundInfo/api/openapi.php/FdFundService.getJJFHAll"
        private const val PROFILE_URL =
            "https://fundmobapi.eastmoney.com/FundMNewApi/FundMNBasicInformation"
    }
}

/**
 * 新浪基金分红的一次应答：记录 + 是否发生过拆分 + 最近一次拆分/份额折算日。
 *
 * `splitDate` 取 `cf[]` 里各条折算的除权日（`cqcxr_*`）中**最晚**的一条（yyyy-MM-dd）；
 * 拿不到可解析日期时为 null，此时仍保留 `hasSplit=true`（只影响对账跳过，不影响记录过滤）。
 */
internal data class SinaFundDividendResult(
    val records: List<DividendRecord>,
    val hasSplit: Boolean,
    val splitDate: String? = null
)

/**
 * 解析新浪 `getJJFHAll` 的真实应答。
 *
 * @return 结构不可用（status.code != 0 / 缺 data）返回 null；空 `fh` 返回空记录。
 */
internal fun parseSinaFundDividendResponse(
    json: String,
    onExchange: Boolean
): SinaFundDividendResult? = runCatching {
    val root = JSONObject(json)
    val result = root.optJSONObject("result") ?: return null
    val statusCode = result.optJSONObject("status")?.optInt("code", -1) ?: -1
    if (statusCode != 0) return null
    val data = result.optJSONObject("data") ?: return null

    val splitArray = data.optJSONArray("cf")
    val hasSplit = splitArray != null && splitArray.length() > 0
    val splitDate = splitArray?.let { parseSinaSplitDate(it, onExchange) }

    val fh = data.optJSONArray("fh") ?: return SinaFundDividendResult(emptyList(), hasSplit, splitDate)
    val records = mutableListOf<DividendRecord>()
    for (index in 0 until fh.length()) {
        val item = fh.optJSONObject(index) ?: continue
        val registerDate = DividendDateValidator.normalizeOrNull(item.optString("qydjr"))
        val exRaw = if (onExchange) {
            firstNonBlank(item.optString("cqcxr_cn"), item.optString("cqcxr_cw"))
        } else {
            firstNonBlank(item.optString("cqcxr_cw"), item.optString("cqcxr_cn"))
        }
        val exDate = DividendDateValidator.normalizeOrNull(exRaw)
            ?: registerDate
            ?: continue
        val amount = normalizeAmountPerTen(item.optString("sqhlmsf")) ?: continue
        val payRaw = if (onExchange) {
            firstNonBlank(item.optString("hlffr_cn"), item.optString("hlffr_cw"))
        } else {
            firstNonBlank(item.optString("hlffr_cw"), item.optString("hlffr_cn"))
        }
        records.add(
            DividendRecord(
                exDividendDate = exDate,
                dividendPerShare = amount,
                announceDate = registerDate ?: exDate,
                fiscalYear = exDate.take(4),
                paymentDate = DividendDateValidator.normalizeOrNull(payRaw)
            )
        )
    }
    SinaFundDividendResult(
        records = records.sortedByDescending { it.exDividendDate },
        hasSplit = hasSplit,
        splitDate = splitDate
    )
}.getOrNull()

/** 从新浪 `cf[]` 提取最近一次拆分/份额折算的除权日（yyyy-MM-dd），字段缺失/不可解析返回 null。 */
private fun parseSinaSplitDate(
    splitArray: org.json.JSONArray,
    onExchange: Boolean
): String? {
    var latest: String? = null
    for (index in 0 until splitArray.length()) {
        val item = splitArray.optJSONObject(index) ?: continue
        val raw = if (onExchange) {
            firstNonBlank(item.optString("cqcxr_cn"), item.optString("cqcxr_cw"))
        } else {
            firstNonBlank(item.optString("cqcxr_cw"), item.optString("cqcxr_cn"))
        }
        val date = DividendDateValidator.normalizeOrNull(raw) ?: continue
        if (latest == null || date > latest) latest = date
    }
    return latest
}

/**
 * 基金档案接口：`Datas` 非空且 FCODE 对得上才算存在。
 *
 * 返回 null 表示「未知」（网络/业务繁忙、响应缺少 FCODE、或响应属于另一只基金——
 * 东财出口 IP 配额限流后会整片回同一只基金的数据），调用方不得当不存在；
 * 只有响应明确 `Success=true` 但 Datas 为空，或业务错误明确说「基金代码不存在」时才返回 false。
 */
internal fun parseFundProfileExists(json: String, fundCode: String): Boolean? = runCatching {
    val root = JSONObject(json)
    val errCode = root.optInt("ErrCode", 0)
    val errMsg = root.optString("ErrMsg")
    val success = root.optBoolean("Success", errCode == 0)
    if (!success || errCode != 0) {
        // 业务错误里明确「基金代码不存在」才是确定性的 false；限流/网络繁忙仍是未知
        return if (errMsg.contains("不存在")) false else null
    }
    val datas = root.optJSONObject("Datas") ?: return false
    val code = datas.optString("FCODE", "").trim()
    when {
        // 缺身份字段：既不能当存在也不能当不存在（限流串号 / 字段变更）→ 未知。
        code.isEmpty() -> null
        SourceIdentityGuard.checkCode(fundCode, code) == SourceIdentity.MATCH -> true
        else -> {
            // 响应明确属于另一只基金（2027-01-01 真机：限流后全部回 161226）。
            // 旧实现返回 false 会把「限流串号」当成「这只基金不存在」，导致误报
            // 「基金分红空结果无法确认：档案接口=false」并触发错误的下游分支。
            SourceIdentityGuard.record(
                source = "fund_profile",
                requestedCode = fundCode,
                observedCode = code,
                status = SourceIdentity.MISMATCH,
                detail = "基金档案接口返回其他基金的数据"
            )
            FundMobileGuard.markIdentityMismatch("fund_profile_exists", fundCode, code)
            null
        }
    }
}.getOrNull()

/**
 * 把「元/10 份」字符串去掉尾零，对齐现有 `DividendRecord.dividendPerShare` 形态。
 * 非数字或 <= 0 返回 null（该行丢弃）。
 */
internal fun normalizeAmountPerTen(raw: String): String? = runCatching {
    val value = BigDecimal(raw.trim())
    if (value <= BigDecimal.ZERO) return null
    value.stripTrailingZeros().toPlainString()
}.getOrNull()

private fun firstNonBlank(first: String, second: String): String =
    first.trim().ifEmpty { second.trim() }
