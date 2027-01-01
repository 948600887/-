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
import java.util.concurrent.ConcurrentHashMap
import org.json.JSONArray

/**
 * 年度库分页的**跨标的复用**快照。
 *
 * 一次二分查找的每一页都经由 [page] 取：命中就零请求，未命中才去拉。
 * 快照由 [EastmoneyFundDividendAnnualApiService] 持有，过了 [TTL_MS] 整体丢弃重建。
 *
 * @param createdAt 快照建立时刻（epoch ms，由调用方时钟给出，便于单测注入）
 */
internal class AnnualDividendPageCache(val createdAt: Long) {

    /**
     * 页码 → 该页内容。
     *
     * 键只用页码：本类请求 URL 的其余维度（`dt=8&rank=BZDM&sort=asc&year=`）都是编译期
     * 常量（见 [EastmoneyFundDividendAnnualApiService] 的 `fetchPage`），没有第二个维度。
     * 哪天要按年份分表查，必须把年份并进键里，否则会拿到别的年份的页。
     */
    private val pages = ConcurrentHashMap<Int, AnnualDividendPage>()

    fun isExpired(now: Long): Boolean = now - createdAt > TTL_MS

    /**
     * 取第 [number] 页。
     *
     * **未应答不写进快照**：`fetchPage` 返回 null 代表这次没问到（网络/HTTP 非 2xx/解析失败），
     * 绝不缓存成一张空页——否则一次抖动会被固化成「这只基金在年度库里没有记录」，
     * 进而让上层误判成「可信空结论」（那是会清库的分支）。下次照常重试。
     *
     * @param fetchPage 真正发请求的入口；只有未命中时才被调用
     * @return 该页内容；null = 这次没问到
     */
    suspend fun page(number: Int, fetchPage: suspend (Int) -> AnnualDividendPage?): AnnualDividendPage? {
        pages[number]?.let { return it }
        val fetched = fetchPage(number) ?: return null
        // 并发时两个协程可能同时抓同一页：putIfAbsent 让先到者胜出，
        // 后到者丢弃自己那份（内容等价，丢哪份都不影响正确性）。
        return pages.putIfAbsent(number, fetched) ?: fetched
    }

    /** 测试专用：当前快照里已缓存几页。 */
    internal fun cachedPageCountForTesting(): Int = pages.size

    companion object {
        /**
         * 快照存活期：10 分钟。
         *
         * 取值依据：
         * - 一轮预取最多 4 分钟（后台 Worker 240s）、前台一轮 28s，10 分钟能保证
         *   **一整轮**（含紧接着的下一轮）都吃同一份页集合，二分的前提「页按代码升序、
         *   totalPages 固定」始终成立；
         * - 不设永不过期：进程常驻时页内容会越来越旧，而年度库是「按年累计的整市场快照」，
         *   新的一年/新一期分红进来后 totalPages 与页边界都会漂，二分定位会错页；
         * - 也不设更短（如 1 分钟）：二分要 ~7 页、单页 100 行，太短等于每轮重拉，
         *   白丢掉复用收益。年度库一个月只增几条，10 分钟的陈旧最坏是「本轮晚 10 分钟看到」，
         *   下一次抓取自然补上。
         */
        internal const val TTL_MS = 10 * 60_000L
    }
}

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
 *
 * ## 分页快照必须**跨标的**复用（2026-12-15）
 *
 * 真机 12-15 21:20 一轮预取：28s 里只抓到 8 只场外基金，却发了 **104 个请求** ——
 * 其中 80 个是这个年度库（每只基金各跑一遍二分，10 页/只）。病根是
 * [lookupAnnualDividendByCode] 里的 `cache` 是**方法内局部** HashMap：只让「同一次查找」
 * 不重复问同一页，跨标的完全复用不到，8 只基金把同十几个页反复拉了 8 遍。
 *
 * 现在按 [AnnualDividendPageCache] 复用：一次预取轮次（乃至整个进程内
 * [AnnualDividendPageCache.TTL_MS] 窗口）里，同一页只拉一次 → 那一轮的 80 个请求收敛到十几个。
 *
 * ### 为什么用 ConcurrentHashMap 而不是给 cache 加 Mutex
 *
 * 预取并发是 2（`DividendPrefetchBudgetScheduler.maxConcurrentFetch`，本类不改它），
 * 两个协程会同时查不同标的、也可能同时查同一页：
 * - Mutex 包住 HTTP → 把 2 并发压成 1，等于废掉并发常量，不可接受；
 * - Mutex 只包缓存读写（「先查、再锁着写」）→ 两个协程都会 miss、都会发请求，
 *   既没省请求、还要自己处理「谁的结果作废」；
 * - `ConcurrentHashMap.putIfAbsent` → 无锁、无竞态，最坏是同一页被抓两次（多 1 个请求），
 *   先到者的页内容胜出，页内容不可变（[AnnualDividendPage] 是只读数据类），不存在半写脏读。
 *
 * 「当前快照」本身是 `@Volatile` + 整体替换引用，而不是修改同一个 map 的内容：
 * 一次查找拿到 [AnnualDividendPageCache] 引用后会一直用它，即使别的协程换了新快照，
 * 本次查找的二分仍建立在一份**自洽**的页集合上（不会出现「前半用旧页、后半用新页」
 * 导致 totalPages 与页内容不同代的撕裂）。
 */
class EastmoneyFundDividendAnnualApiService {

    internal var client: OkHttpClient = NetworkClient.defaultClient

    /** 时钟：只用于页快照的 TTL 判定；做成可替换以便 JVM 单测推进时间而不真等。 */
    internal var clock: () -> Long = { System.currentTimeMillis() }

    /** 当前分页快照（整体替换引用，见类 KDoc「为什么用 ConcurrentHashMap」）。 */
    @Volatile
    private var pageCache: AnnualDividendPageCache? = null

    /**
     * 查一只基金在年度库里的全部分红记录。
     *
     * @return failure 表示「这次没问成」（网络/结构异常），调用方不得据此写空结论；
     *         [AnnualDividendLookup.codeFound] = false 才表示「年度库确实没有这只基金」。
     */
    internal suspend fun findDividendHistory(fundCode: String): Result<AnnualDividendLookup> =
        withContext(Dispatchers.IO) {
            try {
                val now = clock()
                val snapshot = snapshotAt(now)
                val lookup = lookupAnnualDividendByCode(fundCode) { page ->
                    snapshot.page(page) { number -> fetchPage(number) }
                } ?: return@withContext Result.failure(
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

    /**
     * 取当前页快照：没建过或已过 [AnnualDividendPageCache.TTL_MS] 就换一份新的。
     *
     * 并发下两个协程可能各建一份，最后写入者生效；两者各自用自己的快照都不影响正确性
     * （各自的二分都在自洽的页集合上跑），最坏只是多拉几页。
     */
    private fun snapshotAt(now: Long): AnnualDividendPageCache {
        val current = pageCache
        if (current != null && !current.isExpired(now)) return current
        val fresh = AnnualDividendPageCache(now)
        pageCache = fresh
        return fresh
    }

    /** 测试专用：清掉页快照（单例实例跨用例共享时必须复位）。 */
    internal fun clearPageCacheForTesting() {
        pageCache = null
    }

    private suspend fun fetchPage(page: Int): AnnualDividendPage? {
        if (HostTrafficGate.isBlocked(HostTrafficGate.HOST_FUND_LEGACY)) return null
        HostTrafficGate.acquire(HostTrafficGate.HOST_FUND_LEGACY, TrafficPriority.BACKGROUND)
        val url = "$BASE_URL?dt=8&page=$page&rank=BZDM&sort=asc&gs=&ftype=&year="
        AppLogger.apiUrl("GET", url, TAG)
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .header("Referer", "https://fund.eastmoney.com/")
            .build()
        val response = client.newCall(request).awaitResponse(Timeouts.REQUEST_HARD_DEADLINE_MS)
        val text = response.use { resp ->
            if (!resp.isSuccessful) {
                if (resp.code == HostTrafficGate.THROTTLE_HTTP_CODE ||
                    resp.code == HostTrafficGate.TOO_MANY_REQUESTS_HTTP_CODE
                ) {
                    HostTrafficGate.markThrottled(
                        HostTrafficGate.HOST_FUND_LEGACY,
                        "annual-dividend:$page",
                        resp.code
                    )
                }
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
            APIEndpoints.Headers.USER_AGENT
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
 * 这里的局部 `cache` **只服务「同一次查找」**：二分会在几轮里反复问同一页（越界防御、
 * 相邻页补扫），局部表保证一次查找内不重复请求。**跨标的/跨轮复用**靠调用方传入的
 * [AnnualDividendPageCache]（见 [EastmoneyFundDividendAnnualApiService] 的类 KDoc）——
 * 只把它当「每页最多问一次」的包装，别指望它跨标的省请求。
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
                // 相邻页抓取失败不能当「没有跨页行」静默跳过：残缺结果会作为
                // codeFound=true 的完整结论交给上层（2026-12-31 DS-08），
                // 这里返回 null 让整次查找按「源未应答」失败、下次重试。
                val matched = mutableListOf<AnnualDividendRow>()
                matched += current.rows.filter { it.code == fundCode }
                for (neighbor in listOf(mid - 1, mid + 1)) {
                    if (neighbor < 1 || neighbor > current.totalPages) continue
                    val adjacent = page(neighbor) ?: return null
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
    // 有 pageinfo 却缺 jjfh_data 是异常页（反爬/错误页），不能当成「这一页确实为空」——
    // 否则二分会把该页当空区间回退，异常时可能得出 codeFound=false 的假「无分红」结论
    //（2026-12-31 DS-08）。
    val dataText = sliceJsArray(js, "jjfh_data") ?: return null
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
