package com.example.stockdiary.network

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
import org.json.JSONArray

/**
 * 东财基金分红年度库（`funddataIndex_Interface.aspx?dt=8`）。
 *
 * ## 定位：兜底与对账，不是主源
 *
 * 这个接口**不能按代码过滤**：一次只返回某一页（100 行）的全市场分红，按代码升序排列。
 * 所以它只做两件事：
 * 1. 新浪空结果时，按代码做**二分页查找**（约 10 个请求）确认这只基金到底有没有分红记录；
 * 2. 作为新浪失败时的第二来源补记录（有则用、无则继续落 fhsp）。
 *
 * 行结构：`[代码, 简称, 登记日, 除息日, 分红元/份, 发放日, 类型]`；
 * `dt=9` 是拆分（本类不读——拆分以新浪 `cf[]` 为准，避免两套口径）。
 */
class EastmoneyFundDividendAnnualApiService {

    internal var client: OkHttpClient = NetworkClient.defaultClient

    /**
     * 查一只基金在年度库里的全部分红记录。
     *
     * @return failure 表示「这次没问成」（网络/结构异常），调用方不得据此写空结论；
     *         [AnnualDividendLookup.codeFound] = false 才表示「年度库确实没有这只基金」。
     */
    internal suspend fun findDividendHistory(fundCode: String): Result<AnnualDividendLookup> =
        withContext(Dispatchers.IO) {
            try {
                val lookup = lookupAnnualDividendByCode(fundCode) { page -> fetchPage(page) }
                    ?: return@withContext Result.failure(
                        IOException("东财年度分红库无法定位[$fundCode]")
                    )
                Result.success(lookup)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLogger.w("东财年度分红库查询失败[$fundCode]: ${e.message}", TAG)
                Result.failure(e)
            }
        }

    private suspend fun fetchPage(page: Int): AnnualDividendPage? {
        val url = "$BASE_URL?dt=8&page=$page&rank=BZDM&sort=asc&gs=&ftype=&year="
        AppLogger.apiUrl("GET", url, TAG)
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .header("Referer", "https://fund.eastmoney.com/")
            .build()
        val response = client.newCall(request).execute()
        val text = response.use { resp ->
            if (!resp.isSuccessful) {
                AppLogger.w("东财年度分红库 HTTP ${resp.code}，按未应答处理", TAG)
                return null
            }
            ResponseBodyLimits.readTextLimited(resp.body)
        } ?: return null
        return parseAnnualDividendPage(text)
    }

    companion object {
        private const val TAG = "EastmoneyAnnualDividend"
        private const val BASE_URL = "https://fund.eastmoney.com/Data/funddataIndex_Interface.aspx"
        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36"
    }
}

/** 年度库的一页：总页数 + 当前页的行。 */
internal data class AnnualDividendPage(
    val totalPages: Int,
    val rows: List<AnnualDividendRow>
)

/** 年度库的一行原始字段（金额仍是元/份，映射时 ×10）。 */
internal data class AnnualDividendRow(
    val code: String,
    val name: String,
    val registerDate: String,
    val exDate: String,
    val cashPerShare: String,
    val payDate: String,
    val type: String
)

/** 年度库查询结论：[codeFound] 是「确实存在这只基金的记录」而不是「解析出了几条」。 */
internal data class AnnualDividendLookup(
    val records: List<DividendRecord>,
    val codeFound: Boolean
)

/**
 * 按代码在年度库里二分查页。
 *
 * @param fetchPage 页号（1 起）→ 页面；返回 null 表示该页没问到（本方法整体返回 null）。
 * @return 结构不可用（首页都拿不到）返回 null；否则给出记录与 codeFound。
 */
internal suspend fun lookupAnnualDividendByCode(
    fundCode: String,
    fetchPage: suspend (Int) -> AnnualDividendPage?
): AnnualDividendLookup? {
    val cache = HashMap<Int, AnnualDividendPage>()
    suspend fun page(number: Int): AnnualDividendPage? {
        if (number < 1) return null
        cache[number]?.let { return it }
        val fetched = fetchPage(number) ?: return null
        // 防御：页号越界时服务端可能返回空页而不是 totalPages 变化
        if (number > fetched.totalPages) return AnnualDividendPage(fetched.totalPages, emptyList())
        cache[number] = fetched
        return fetched
    }

    val first = page(1) ?: return null
    if (first.totalPages <= 1 || first.rows.isEmpty()) {
        val found = first.rows.filter { it.code == fundCode }
        return AnnualDividendLookup(records = found.toRecords(), codeFound = found.isNotEmpty())
    }

    var low = 1
    var high = first.totalPages
    while (low <= high) {
        val mid = (low + high) / 2
        val current = page(mid) ?: return null
        if (current.rows.isEmpty()) {
            high = mid - 1
            continue
        }
        val firstCode = current.rows.first().code
        val lastCode = current.rows.last().code
        when {
            fundCode < firstCode -> high = mid - 1
            fundCode > lastCode -> low = mid + 1
            else -> {
                // 同一代码可能跨页（重复行/多期分红），把相邻页也扫一遍。
                val matched = mutableListOf<AnnualDividendRow>()
                matched += current.rows.filter { it.code == fundCode }
                for (neighbor in listOf(mid - 1, mid + 1)) {
                    if (neighbor < 1 || neighbor > current.totalPages) continue
                    val adjacent = page(neighbor) ?: continue
                    matched += adjacent.rows.filter { it.code == fundCode }
                }
                return AnnualDividendLookup(
                    records = matched.toRecords(),
                    codeFound = matched.isNotEmpty()
                )
            }
        }
    }
    return AnnualDividendLookup(records = emptyList(), codeFound = false)
}

/** 解析年度库的 JS 响应（`var pageinfo = [...]` + `var jjfh_data=[...]`）。 */
internal fun parseAnnualDividendPage(js: String): AnnualDividendPage? = runCatching {
    val info = PAGE_INFO.find(js) ?: return null
    val totalPages = info.groupValues[1].toIntOrNull() ?: return null
    val dataText = sliceJsArray(js, "jjfh_data") ?: return AnnualDividendPage(totalPages, emptyList())
    val array = JSONArray(dataText)
    val rows = mutableListOf<AnnualDividendRow>()
    for (index in 0 until array.length()) {
        val row = array.optJSONArray(index) ?: continue
        if (row.length() < 6) continue
        rows.add(
            AnnualDividendRow(
                code = row.optString(0),
                name = row.optString(1),
                registerDate = row.optString(2),
                exDate = row.optString(3),
                cashPerShare = row.optString(4),
                payDate = row.optString(5),
                type = row.optString(6)
            )
        )
    }
    AnnualDividendPage(totalPages, rows)
}.getOrNull()

private val PAGE_INFO = Regex("var\\s+pageinfo\\s*=\\s*\\[\\s*(\\d+)\\s*,\\s*(\\d+)\\s*,\\s*(\\d+)\\s*\\]")

/**
 * 从 `var jjfh_data=[...];` 里截出数组字面量。
 *
 * 用括号配对而不是正则贪婪：基金简称里可能出现 `]` 或 `;`，按 `];` 截断会切坏 JSON。
 */
private fun sliceJsArray(js: String, variable: String): String? {
    val nameAt = js.indexOf(variable)
    if (nameAt < 0) return null
    val start = js.indexOf('[', nameAt)
    if (start < 0) return null
    var depth = 0
    var inString = false
    var index = start
    while (index < js.length) {
        val char = js[index]
        if (inString) {
            if (char == '\\') {
                index += 2
                continue
            }
            if (char == '"') inString = false
        } else {
            when (char) {
                '"' -> inString = true
                '[' -> depth++
                ']' -> {
                    depth--
                    if (depth == 0) return js.substring(start, index + 1)
                }
            }
        }
        index++
    }
    return null
}

/** 年度库金额是元/份，应用内口径是元/10 份，映射时 ×10 并去尾零。 */
private fun List<AnnualDividendRow>.toRecords(): List<DividendRecord> = mapNotNull { row ->
    val exDate = DividendDateValidator.normalizeOrNull(row.exDate) ?: return@mapNotNull null
    val amount = runCatching {
        val perShare = BigDecimal(row.cashPerShare.trim())
        if (perShare <= BigDecimal.ZERO) return@mapNotNull null
        perShare.multiply(BigDecimal.TEN).stripTrailingZeros().toPlainString()
    }.getOrNull() ?: return@mapNotNull null
    DividendRecord(
        exDividendDate = exDate,
        dividendPerShare = amount,
        announceDate = DividendDateValidator.normalizeOrNull(row.registerDate) ?: exDate,
        fiscalYear = exDate.take(4),
        paymentDate = DividendDateValidator.normalizeOrNull(row.payDate)
    )
}.sortedByDescending { it.exDividendDate }
