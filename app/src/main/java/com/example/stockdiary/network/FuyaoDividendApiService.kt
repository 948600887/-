package com.example.stockdiary.network

import com.example.stockdiary.common.APIEndpoints
import com.example.stockdiary.common.Timeouts
import com.example.stockdiary.data.dividend.DividendDateValidator
import com.example.stockdiary.data.dividend.DividendRecord
import com.example.stockdiary.utils.AppLogger
import com.example.stockdiary.utils.StockCodeManager
import java.math.BigDecimal
import java.time.Instant
import java.time.ZoneId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject

/** 扶摇请求的三种结局：可用记录 / 被动退避 / 其它失败（都不得被当成「确实没分红」）。 */
internal sealed interface FuyaoFetchOutcome {
    data class Success(val records: List<DividendRecord>) : FuyaoFetchOutcome
    data object Unconfigured : FuyaoFetchOutcome
    data object RateLimited : FuyaoFetchOutcome
    data object Backoff : FuyaoFetchOutcome
    data class Failed(val reason: String) : FuyaoFetchOutcome
}

/**
 * 同花顺扶摇「基金分红记录」补充源（**第三顺位**，只做分红，不做净值）。
 *
 * ## 为什么只做分红
 *
 * 扶摇没有累计净值，接进 `LJJZ - DWJZ` 对账会直接打断恒等式。它只在分红链里做
 * 「新浪/年度库都没给、但这里可能有」的补充。
 *
 * ## 空结果绝不可信
 *
 * 已知 110011 在扶摇返回 0 条（整只基金缺失），所以本源只允许「有则用、无则回落」；
 * 仓库层**不会**拿它作为可信空依据。
 *
 * ## 无数据形态
 *
 * `dividend_count=0` 时 `item` 里可能仍有一条字段全 null 的记录。判定必须
 * `dividend_count` + null 过滤**双判**，不能看 `item.count > 0`（会解析出一条空记录）。
 *
 * ## 限流
 *
 * 响应头不可信，只对 HTTP 429 / 业务 `code=4001` 做被动退避：命中后本进程内静默跳过
 * 一段时间，不重试、不计源统计、不喂熔断。
 */
class FuyaoDividendApiService(
    private val apiKeyProvider: () -> String?
) {

    internal var client: OkHttpClient = NetworkClient.defaultClient

    @Volatile
    private var backoffUntilMs: Long = 0L

    internal suspend fun fetchDividendHistory(
        fundCode: String,
        onExchange: Boolean
    ): FuyaoFetchOutcome = withContext(Dispatchers.IO) {
        val apiKey = apiKeyProvider()?.trim().orEmpty()
        if (apiKey.isEmpty()) return@withContext FuyaoFetchOutcome.Unconfigured
        if (System.currentTimeMillis() < backoffUntilMs ||
            HostTrafficGate.isBlocked(HostTrafficGate.HOST_FUYAO)
        ) {
            return@withContext FuyaoFetchOutcome.Backoff
        }
        val thsCode = fuyaoThsCode(fundCode, onExchange)
            ?: return@withContext FuyaoFetchOutcome.Failed("无法构造 thscode[$fundCode]")

        try {
            HostTrafficGate.acquire(HostTrafficGate.HOST_FUYAO, TrafficPriority.BACKGROUND)
            val url = "$BASE_URL?thscode=$thsCode"
            AppLogger.apiUrl("GET", url, TAG)
            val request = Request.Builder()
                .url(url)
                .header("X-api-key", apiKey)
                .header("User-Agent", USER_AGENT)
                .build()
            val response = client.newCall(request).awaitResponse(Timeouts.REQUEST_HARD_DEADLINE_MS)
            response.use { resp ->
                if (resp.code == 429) {
                    enterBackoff()
                    HostTrafficGate.markThrottled(
                        HostTrafficGate.HOST_FUYAO,
                        "fuyao:$fundCode",
                        resp.code
                    )
                    return@withContext FuyaoFetchOutcome.RateLimited
                }
                if (!resp.isSuccessful) {
                    return@withContext FuyaoFetchOutcome.Failed("HTTP ${resp.code}")
                }
                val text = ResponseBodyLimits.readTextLimited(resp.body)
                    ?: return@withContext FuyaoFetchOutcome.Failed("响应体为空或超限")
                when (val parsed = parseFuyaoDividendResponse(text)) {
                    is FuyaoParseResult.Success -> FuyaoFetchOutcome.Success(parsed.records)
                    FuyaoParseResult.RateLimited -> {
                        enterBackoff()
                        HostTrafficGate.markThrottled(
                            HostTrafficGate.HOST_FUYAO,
                            "fuyao:$fundCode"
                        )
                        FuyaoFetchOutcome.RateLimited
                    }
                    is FuyaoParseResult.Failure -> FuyaoFetchOutcome.Failed(parsed.reason)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.w("扶摇分红获取失败[$fundCode]: ${e.message}", TAG)
            FuyaoFetchOutcome.Failed(e.message ?: "未知异常")
        }
    }

    private fun enterBackoff() {
        backoffUntilMs = System.currentTimeMillis() + RATE_LIMIT_BACKOFF_MS
        AppLogger.w("扶摇分红触发限流，进入 ${RATE_LIMIT_BACKOFF_MS / 60_000} 分钟被动退避", TAG)
    }

    companion object {
        private const val TAG = "FuyaoDividend"
        private const val BASE_URL = "https://fuyao.aicubes.cn/api/fund/corporate-actions/dividends"
        private const val USER_AGENT =
            APIEndpoints.Headers.USER_AGENT

        /** 429 / code=4001 后的被动退避时长。响应头不可信，固定窗口、不递增。 */
        internal const val RATE_LIMIT_BACKOFF_MS = 10 * 60_000L
    }
}

internal sealed interface FuyaoParseResult {
    data class Success(val records: List<DividendRecord>) : FuyaoParseResult
    data object RateLimited : FuyaoParseResult
    data class Failure(val reason: String) : FuyaoParseResult
}

/**
 * 解析扶摇分红真实应答。
 *
 * 关键约束见类注释：`dividend_count` 与 null 记录双判；`per_ten_cash_before_tax` 是元/10 份，
 * `dividend_total` 是元/份，只取前者。
 */
internal fun parseFuyaoDividendResponse(json: String): FuyaoParseResult = runCatching {
    val root = JSONObject(json)
    val code = root.optInt("code", Int.MIN_VALUE)
    if (code == CODE_RATE_LIMITED) return FuyaoParseResult.RateLimited
    if (code != 0) {
        val message = root.optString("message").take(120)
        return FuyaoParseResult.Failure("code=$code $message")
    }
    val data = root.optJSONObject("data")
        ?: return FuyaoParseResult.Failure("应答缺少 data")
    val count = data.optInt("dividend_count", -1)
    if (count < 0) return FuyaoParseResult.Failure("应答缺少 dividend_count")
    if (count == 0) return FuyaoParseResult.Success(emptyList())

    val items = data.optJSONArray("item")
        ?: return FuyaoParseResult.Failure("dividend_count=$count 但缺少 item")

    val records = mutableListOf<DividendRecord>()
    for (index in 0 until items.length()) {
        val item = items.optJSONObject(index) ?: continue
        // 无数据时 item 里会有一条「字段全 null」的记录；它必须被过滤掉，
        // 不能因为 item.length()>0 就当成有分红。
        if (FUYAO_ITEM_FIELDS.all { item.isNull(it) || !item.has(it) }) continue
        val amountValue = item.opt(ITEM_PER_TEN_CASH)
        if (amountValue !is Number) continue
        val amount = runCatching {
            val value = BigDecimal(amountValue.toString())
            if (value <= BigDecimal.ZERO) return@runCatching null
            value.stripTrailingZeros().toPlainString()
        }.getOrNull() ?: continue
        val exDate = msToShanghaiDate(item.optLong(ITEM_EX_DATE_MS, 0L)) ?: continue
        val announceDate = msToShanghaiDate(item.optLong(ITEM_PUBLISH_DATE_MS, 0L))
            ?: msToShanghaiDate(item.optLong(ITEM_REGISTRATION_DATE_MS, 0L))
            ?: exDate
        records.add(
            DividendRecord(
                exDividendDate = exDate,
                dividendPerShare = amount,
                announceDate = announceDate,
                fiscalYear = exDate.take(4),
                paymentDate = msToShanghaiDate(item.optLong(ITEM_PAYMENT_DATE_MS, 0L))
            )
        )
    }
    FuyaoParseResult.Success(records.sortedByDescending { it.exDividendDate })
}.getOrElse { FuyaoParseResult.Failure(it.message ?: "应答无法解析") }

/**
 * 应用内 6 位基金代码 → 扶摇 `thscode`。
 *
 * 场外份额 → `{code}.OF`；场内（ETF/REIT/LOF）按交易所取 `.SH` / `.SZ`。
 */
internal fun fuyaoThsCode(fundCode: String, onExchange: Boolean): String? {
    val digits = fundCode.filter { it.isDigit() }
    val code = digits.takeLast(6)
    if (code.length != 6) return null
    if (!onExchange) return "$code.OF"
    return when (StockCodeManager.getMarketPrefix(code).uppercase()) {
        "SH" -> "$code.SH"
        "SZ" -> "$code.SZ"
        else -> null
    }
}

private fun msToShanghaiDate(ms: Long): String? {
    if (ms <= 0L) return null
    return runCatching {
        Instant.ofEpochMilli(ms)
            .atZone(ZoneId.of("Asia/Shanghai"))
            .toLocalDate()
            .toString()
    }.getOrNull()?.let { DividendDateValidator.normalizeOrNull(it) }
}

private const val CODE_RATE_LIMITED = 4001
private const val ITEM_PER_TEN_CASH = "per_ten_cash_before_tax"
private const val ITEM_PUBLISH_DATE_MS = "publish_date_ms"
private const val ITEM_REGISTRATION_DATE_MS = "registration_date_ms"
private const val ITEM_EX_DATE_MS = "ex_dividend_date_ms"
private const val ITEM_PAYMENT_DATE_MS = "payment_date_ms"

private val FUYAO_ITEM_FIELDS = listOf(
    ITEM_PER_TEN_CASH,
    "per_ten_cash_after_tax",
    "progress",
    ITEM_PUBLISH_DATE_MS,
    ITEM_REGISTRATION_DATE_MS,
    ITEM_EX_DATE_MS,
    ITEM_PAYMENT_DATE_MS,
    "reinvestment_date_ms",
    "profit_base_date_ms",
    "in_dividend_date_ms"
)
