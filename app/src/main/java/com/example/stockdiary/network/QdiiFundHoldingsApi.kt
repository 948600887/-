package com.example.stockdiary.network

import com.example.stockdiary.common.APIEndpoints
import com.example.stockdiary.common.PriceCacheClearRegistry
import com.example.stockdiary.common.Result
import com.example.stockdiary.common.Timeouts
import com.example.stockdiary.data.export.writeAtomically
import com.example.stockdiary.utils.AppLogger
import com.example.stockdiary.utils.StockCodeManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap

/**
 * QDII 基金中基金（QDII-FOF）**一层基金穿透**的取数入口：证监会基金电子披露平台
 * XBRL 季报「前十名基金投资明细」→ 内存 + 文件磁盘缓存（不建 Room 表、不升 DB 版本）。
 *
 * ## 数据链路（2026-12-31 实网验证）
 *
 * 1. `https://eid.csrc.gov.cn/fund/disclose/advanced_search_xbrl.do`
 *    （DataTables GET，`aoData` 含 `reportTypeCode=FB030`、`fundCode=<6位>`）→ 季报列表 JSON，
 *    取最新一期「第 X 季度报告」的 `uploadInfoId` 与报告年度；
 * 2. `https://eid.csrc.gov.cn/fund/disclose/instance_html_view.do?instanceid=<id>`
 *    → 302 到 `http://eid.csrc.gov.cn/xbrl/REPORT/HTML/...`；本 App 禁止明文 HTTP，
 *    因此**不自动跟随重定向**，读出 `Location` 后把 `http://` 换成 `https://` 再取 HTML；
 * 3. `QdiiFundHoldingsParser.parseFundHoldings` 按表头文字定位「前十名基金投资明细」表。
 *
 * ## 为什么单独一个入口，不塞进 FundHoldingAPI
 *
 * - 这只影响 QDII-FOF 形态（无股票行、`FTYPE` 含 QDII）；普通基金不白发请求；
 * - 它的"报告期"来自季报 XBRL 榜单而非 `FundMNInverstPosition.Expansion`，缓存周期
 *   （30 天复查是否有新季报）与既有持仓快照 TTL（按半年报/年报披露期）不同；
 * - 失败只影响增强展示：返回 `Result.failure`，上层继续按既有 QDII_FOF 状态展示，
 *   不影响既有持仓快照的抓取与落盘。
 *
 * ## 缓存
 *
 * - 内存 `fundCode(6位)` → [QdiiFundHoldings]，TTL [CACHE_TTL_MS]（30 天复查一次新季报，
 *   季报一处只更新 4 次/年，30 天一次远低于请求压力上限）；
 * - 磁盘 `filesDir/lookthrough/qdii_funds.json`（单文件，`v=1`；坏文件/版本不符整份丢弃）；
 * - `forceRefresh=true` 跳过缓存（手动刷新时与持仓一起刷新）；
 * - `cacheOnly=true` 只读缓存，不命中直接失败（首屏先摆缓存、后台再补抓）；
 * - 清缓存注册到 [PriceCacheClearRegistry]，设置页「清空缓存」可一并清掉。
 */
object QdiiFundHoldingsApi : QdiiFundHoldingsLoader {

    private const val TAG = "QdiiFundHoldingsApi"

    private const val XBRL_LIST_URL =
        "https://eid.csrc.gov.cn/fund/disclose/advanced_search_xbrl.do"
    private const val XBRL_HTML_VIEW_URL =
        "https://eid.csrc.gov.cn/fund/disclose/instance_html_view.do"
    private const val REFERER = "https://eid.csrc.gov.cn/fund/disclose/index.html"

    /** 季报里基金投资明细按季度更新；30 天后复查一次是否有新一期季报 */
    internal const val CACHE_TTL_MS = 30L * 24 * 60 * 60 * 1000L

    private const val DISK_VERSION = 1
    private const val DISK_FILE_NAME = "lookthrough/qdii_funds.json"

    private val cache = ConcurrentHashMap<String, QdiiFundHoldings>()

    @Volatile
    private var diskFile: File? = null

    @Volatile
    private var diskLoaded = false
    private val diskMutex = Mutex()

    /** 清缓存代际：在途请求回来时代际已变则不写回内存/磁盘 */
    @Volatile
    private var cacheEpoch = 0L

    /** 网络回源注入点（单测替换；默认真实抓取） */
    @Volatile
    internal var fetcher: suspend (String) -> QdiiFundHoldings = { code -> fetchFromNetwork(code) }

    /** 时钟注入点（单测推进 TTL） */
    @Volatile
    internal var nowProvider: () -> Long = { System.currentTimeMillis() }

    private val redirectlessClient by lazy {
        NetworkClient.fundClient.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }

    init {
        PriceCacheClearRegistry.register("qdii-fund-holdings") { clearCache() }
    }

    /** Application 启动时注入文件缓存目录（未注入时退回纯内存）。 */
    internal fun init(filesDir: File) {
        diskFile = File(filesDir, DISK_FILE_NAME)
        diskLoaded = false
    }

    override suspend fun getHoldings(
        fundCode: String,
        forceRefresh: Boolean,
        cacheOnly: Boolean
    ): Result<QdiiFundHoldings> = withContext(Dispatchers.IO) {
        val code = StockCodeManager.fundRequestCode(fundCode)
        if (code.length != 6 || !code.all { it.isDigit() }) {
            return@withContext Result.failure(
                IllegalArgumentException("不是 6 位基金代码，无法查 QDII 底层基金: $fundCode")
            )
        }
        ensureDiskLoaded()
        val now = nowProvider()
        // stale = 任意已有缓存（含过期）；cached = 仅 TTL 内的新鲜缓存。
        // 过期缓存不能直接当日缓存返回，但回源失败时仍应兜底展示上次已知季报
        //（2026-12-31 DS-05：此前过期条目被 takeIf 过滤，注释说「沿用缓存」实际不生效）。
        val stale = cache[code]
        val cached = stale?.takeIf { isFresh(it, now) }
        if (cacheOnly) {
            return@withContext if (cached != null) {
                Result.success(cached.copy(isFromCache = true))
            } else {
                Result.failure(IllegalStateException("QDII 底层基金缓存未命中：$code"))
            }
        }
        if (!forceRefresh && cached != null) {
            return@withContext Result.success(cached.copy(isFromCache = true))
        }
        val epoch = cacheEpoch
        try {
            val fresh = fetcher(code)
            if (epoch == cacheEpoch) {
                cache[code] = fresh
                saveDiskLocked()
            }
            Result.success(fresh)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val fallback = stale ?: cached
            if (fallback != null) {
                // 刷新失败但已有旧数据：沿用（与持仓链路「刷新失败沿用缓存」同口径）；
                // 过期缓存也兜底，避免断网超 30 天后整块 QDII 季报卡消失。
                val note = if (isFresh(fallback, now)) "缓存" else "过期缓存（${fallback.reportDate}）"
                AppLogger.w("QDII 底层基金刷新失败，沿用${note}: $code ${e.message}", TAG)
                Result.success(fallback.copy(isFromCache = true))
            } else {
                AppLogger.w("QDII 底层基金抓取失败: $code ${e.message}", TAG)
                Result.failure(e)
            }
        }
    }

    /** 清空内存与磁盘缓存（设置页「清空缓存」/ 单测复位共用）。 */
    fun clearCache() {
        cacheEpoch++
        cache.clear()
        try {
            diskFile?.delete()
        } catch (e: Exception) {
            AppLogger.w("QDII 底层基金缓存清理失败: ${e.message}", TAG)
        }
        diskLoaded = false
    }

    /** 单测复位：恢复默认取数点/时钟并清内存；不删除外部注入的磁盘文件由用例自管。 */
    internal fun resetForTesting() {
        cacheEpoch++
        cache.clear()
        fetcher = { code -> fetchFromNetwork(code) }
        nowProvider = { System.currentTimeMillis() }
        diskFile = null
        diskLoaded = false
        HostTrafficGate.resetHostForTesting(HostTrafficGate.HOST_CSRC_EID)
    }

    private fun isFresh(entry: QdiiFundHoldings, now: Long): Boolean {
        if (entry.fetchedAt <= 0L) return false
        return now - entry.fetchedAt in 0 until CACHE_TTL_MS
    }

    // ==================== 网络 ====================

    private suspend fun fetchFromNetwork(fundCode: String): QdiiFundHoldings {
        val listJson = fetchText(buildXbrlListUrl(fundCode))
        val report = QdiiFundHoldingsParser.parseLatestQuarterlyReport(listJson)
            ?: throw IOException("未见季报 XBRL 披露: fundCode=$fundCode")
        val html = fetchXbrlHtml(report.uploadInfoId)
        val funds = QdiiFundHoldingsParser.parseFundHoldings(html)
        if (funds.isEmpty()) {
            throw IOException("季报未解析到基金投资明细: fundCode=$fundCode report=${report.reportDate}")
        }
        AppLogger.i(
            "QDII 季报底层基金: code=$fundCode report=${report.reportDate} " +
                "funds=${funds.size} uploadInfoId=${report.uploadInfoId}",
            TAG
        )
        return QdiiFundHoldings(
            fundCode = fundCode,
            reportDate = report.reportDate,
            funds = funds,
            reportTitle = report.title,
            fetchedAt = nowProvider()
        )
    }

    internal fun buildXbrlListUrl(fundCode: String): String {
        val ao = JSONArray()
        fun add(name: String, value: Any) {
            ao.put(JSONObject().put("name", name).put("value", value))
        }
        add("sEcho", 1)
        add("iColumns", 7)
        add("sColumns", "")
        for (index in 0 until 7) add("mDataProp_$index", index)
        add("iDisplayStart", 0)
        add("iDisplayLength", 20)
        add("sSearch", "")
        add("bRegex", false)
        for (index in 0 until 7) {
            add("bSearchable_$index", true)
            add("bSortable_$index", true)
        }
        add("iSortingCols", 0)
        add("fundType", "")
        add("reportTypeCode", "FB030")
        add("reportYear", "")
        add("fundCompanyShortName", "")
        add("fundCode", fundCode)
        add("fundShortName", "")
        add("startUploadDate", "")
        add("endUploadDate", "")
        val encoded = URLEncoder.encode(ao.toString(), "UTF-8").replace("+", "%20")
        return "$XBRL_LIST_URL?aoData=$encoded"
    }

    private suspend fun fetchXbrlHtml(uploadInfoId: Long): String {
        val host = HostTrafficGate.HOST_CSRC_EID
        if (HostTrafficGate.isBlocked(host)) {
            throw IOException("证监会披露平台限流熔断中，跳过本次请求")
        }
        HostTrafficGate.acquire(host, TrafficPriority.BACKGROUND)
        val viewUrl = "$XBRL_HTML_VIEW_URL?instanceid=$uploadInfoId"
        val request = Request.Builder()
            .url(viewUrl)
            .addHeader("User-Agent", APIEndpoints.Headers.USER_AGENT)
            .addHeader("Referer", REFERER)
            .build()
        val htmlUrl: String
        val directBody: String?
        redirectlessClient.newCall(request).awaitResponse(Timeouts.REQUEST_HARD_DEADLINE_MS).use { response ->
            val code = response.code
            if (code == HostTrafficGate.TOO_MANY_REQUESTS_HTTP_CODE ||
                code == HostTrafficGate.THROTTLE_HTTP_CODE
            ) {
                HostTrafficGate.markThrottled(host, "qdii:view:$uploadInfoId", code)
                throw IOException("XBRL 报告视图被限流 HTTP $code: instanceid=$uploadInfoId")
            }
            when {
                code in 300..399 -> {
                    val location = response.header("Location").orEmpty().trim()
                    if (location.isEmpty()) {
                        throw IOException("XBRL 报告重定向缺少 Location: instanceid=$uploadInfoId")
                    }
                    // 2026-12-31 实测 Location 是 http://，而 App usesCleartextTraffic=false；
                    // 手动升级成 https 再取，避免跳明文被系统拦截。
                    htmlUrl = if (location.startsWith("http://")) {
                        "https://" + location.removePrefix("http://")
                    } else {
                        location
                    }
                    directBody = null
                }
                code in 200..299 -> {
                    htmlUrl = viewUrl
                    directBody = ResponseBodyLimits.readTextLimited(response.body)
                        ?: throw IOException("XBRL 报告响应为空: instanceid=$uploadInfoId")
                }
                else -> throw IOException("XBRL 报告视图 HTTP $code: instanceid=$uploadInfoId")
            }
        }
        return directBody ?: fetchText(htmlUrl)
    }

    private suspend fun fetchText(url: String): String {
        val host = HostTrafficGate.HOST_CSRC_EID
        if (HostTrafficGate.isBlocked(host)) {
            throw IOException("证监会披露平台限流熔断中，跳过本次请求")
        }
        // 与其它源共用 host 级令牌桶/熔断；acquire 排队醒来后会复查熔断并抛 ThrottledException
        HostTrafficGate.acquire(host, TrafficPriority.BACKGROUND)
        val request = Request.Builder()
            .url(url)
            .addHeader("User-Agent", APIEndpoints.Headers.USER_AGENT)
            .addHeader("Referer", REFERER)
            .build()
        NetworkClient.fundClient.newCall(request).awaitResponse(Timeouts.REQUEST_HARD_DEADLINE_MS).use { response ->
            if (response.code == HostTrafficGate.TOO_MANY_REQUESTS_HTTP_CODE ||
                response.code == HostTrafficGate.THROTTLE_HTTP_CODE
            ) {
                HostTrafficGate.markThrottled(host, "qdii:$url", response.code)
            }
            if (!response.isSuccessful) {
                throw IOException("HTTP ${response.code}: $url")
            }
            return ResponseBodyLimits.readTextLimited(response.body)
                ?: throw IOException("响应体为空或超限: $url")
        }
    }

    // ==================== 磁盘 ====================

    private suspend fun ensureDiskLoaded() {
        if (diskLoaded) return
        diskMutex.withLock {
            if (diskLoaded) return
            val file = diskFile
            if (file != null && file.exists()) {
                try {
                    val root = JSONObject(file.readText())
                    if (root.optInt("v", -1) == DISK_VERSION) {
                        val entries = root.optJSONObject("entries")
                        entries?.keys()?.forEach { code ->
                            entries.optJSONObject(code)?.let { obj ->
                                parseEntry(code, obj)?.let { cache[code] = it }
                            }
                        }
                    } else {
                        file.delete()
                    }
                } catch (e: Exception) {
                    AppLogger.w("QDII 底层基金磁盘缓存读取失败，丢弃重抓: ${e.message}", TAG)
                    try {
                        file.delete()
                    } catch (_: Exception) {
                    }
                }
            }
            diskLoaded = true
        }
    }

    private suspend fun saveDiskLocked() {
        val file = diskFile ?: return
        diskMutex.withLock {
            try {
                val entries = JSONObject()
                cache.forEach { (code, entry) ->
                    entries.put(code, toEntryJson(entry))
                }
                val root = JSONObject().put("v", DISK_VERSION).put("entries", entries)
                file.parentFile?.let { parent ->
                    if (!parent.isDirectory && !parent.mkdirs() && !parent.isDirectory) {
                        AppLogger.w("QDII 底层基金缓存目录创建失败: ${parent.absolutePath}", TAG)
                        return@withLock
                    }
                }
                writeAtomically(file, root.toString())
            } catch (e: Exception) {
                AppLogger.w("QDII 底层基金磁盘缓存写入失败: ${e.message}", TAG)
            }
        }
    }

    private fun toEntryJson(entry: QdiiFundHoldings): JSONObject {
        val funds = JSONArray()
        entry.funds.forEach { fund ->
            funds.put(
                JSONObject()
                    .put("name", fund.name)
                    .put("ratioPercent", fund.ratioPercent)
                    .put("fundType", fund.fundType)
                    .put("manager", fund.manager)
                    .apply { fund.amountCny?.let { put("amountCny", it) } }
            )
        }
        return JSONObject()
            .put("fundCode", entry.fundCode)
            .put("reportDate", entry.reportDate)
            .put("reportTitle", entry.reportTitle)
            .put("fetchedAt", entry.fetchedAt)
            .put("funds", funds)
    }

    private fun parseEntry(code: String, obj: JSONObject): QdiiFundHoldings? {
        val rows = obj.optJSONArray("funds") ?: return null
        val funds = ArrayList<QdiiUnderlyingFund>(rows.length())
        for (index in 0 until rows.length()) {
            val row = rows.optJSONObject(index) ?: continue
            val name = row.optString("name", "").trim()
            val ratio = row.optDouble("ratioPercent", Double.NaN)
            if (name.isEmpty() || !ratio.isFinite() || ratio <= 0.0 ||
                ratio > FundHoldingParser.MAX_RATIO_PERCENT
            ) {
                continue
            }
            funds += QdiiUnderlyingFund(
                name = name,
                ratioPercent = ratio,
                fundType = row.optString("fundType", ""),
                manager = row.optString("manager", ""),
                amountCny = if (row.has("amountCny")) row.optDouble("amountCny") else null
            )
        }
        if (funds.isEmpty()) return null
        return QdiiFundHoldings(
            fundCode = obj.optString("fundCode", code).ifBlank { code },
            reportDate = obj.optString("reportDate", ""),
            funds = funds,
            reportTitle = obj.optString("reportTitle", ""),
            fetchedAt = obj.optLong("fetchedAt", 0L)
        )
    }
}
