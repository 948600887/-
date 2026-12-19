package com.example.stockdiary.network

import com.example.stockdiary.common.APIEndpoints
import com.example.stockdiary.common.BoundedTtlCache
import com.example.stockdiary.common.PriceCacheClearRegistry
import com.example.stockdiary.utils.AppLogger
import okhttp3.Request
import org.json.JSONObject
import org.jsoup.Jsoup

/**
 * 中证指数「跟踪标的 → 指数代码 → 全成分权重」的取数入口（**阶段 3：只做对账**）。
 *
 * ## 三步链路（2026-12-19 全部实测）
 *
 * 1. `fundf10.eastmoney.com/jbgk_<基金码>.html` 里 `跟踪标的` 一行给中文指数名
 *    （510300 → `沪深300指数`，**只有名字没有代码**）；
 * 2. `csindex-home/indexInfo/index-fuzzy-search?searchInput=沪深300` 把名称换成指数代码
 *    （返回 `{"data":[{"indexCode":"000300","indexName":"沪深300"}…]}`）；
 * 3. `oss-ch.csindex.com.cn/.../closeweight/000300closeweight.xls` 取全成分权重
 *    （301 行 × 10 列，权重合计 100.00，截至上月末）。
 *
 * ## 边界
 *
 * - **只读、只提示**：这里拿到的权重只用于和实际持仓比偏差，绝不覆盖持仓口径；
 * - 全链路失败一律返回 null，不抛异常 —— 对账是锦上添花，不能把穿透页拖挂；
 * - 深证/国证系指数（399xxx）在中证权重目录是 404，映射不到就自然降级为「没有提示」；
 * - 权重与映射结果都是**纯内存缓存 7 天**，与持仓缓存同一套淘汰 / 清空注册表机制，
 *   不落库、不参与快照与净资产。
 * - **失败也缓存**（[NEGATIVE_TTL_MS]，1 小时）：映射不到 / 权重 404 是稳定结果，
 *   不缓存的话每次冷启动都会为同样几只为对账重复打 9~12 次请求（2026-12-19 产品裁决）。
 * - 指数名匹配**不退化**到「搜索首条」：宁可这轮不给结论，也不能把沪深300的持仓
 *   拿去和中证500的权重比偏差（张冠李戴比没有提示更糟，2026-12-19 产品裁决）。
 */
internal object CsiIndexApi {

    private const val TAG = "CsiIndexApi"

    /** 映射与权重缓存上限：一只基金一个映射、一个指数一份权重，64 足够覆盖真实持仓。 */
    private const val CACHE_MAX = 64

    /** 7 天：权重文件是上月末口径，映射关系更是季度级才变。 */
    private const val CACHE_TTL_MS = 7L * 24 * 60 * 60 * 1000

    /** 失败结果的负缓存：1 小时。既挡住「每次冷启动重打」，又不会把临时故障锁一周。 */
    private const val NEGATIVE_TTL_MS = 60L * 60 * 1000

    /** 单个权重文件上限：实测 231KB（中证1000），留 8MB 余量防脏响应。 */
    private const val MAX_WEIGHT_BYTES = 8 * 1024 * 1024

    /** 指数映射结果。 */
    data class IndexRef(val indexCode: String, val indexName: String)

    /** 一次对账取数：基金 → 跟踪指数 → 权重表。 */
    data class Resolution(
        val fundCode: String,
        val index: IndexRef,
        val table: CsiWeightXlsParser.WeightTable
    )

    /** 取数注入点（单测替换成假网页 / 假 xls，生产永不改写）。 */
    @Volatile
    internal var textFetcher: suspend (String) -> String? = { url -> httpText(url) }

    @Volatile
    internal var bytesFetcher: suspend (String) -> ByteArray? = { url -> httpBytes(url) }

    @Volatile
    internal var nowProvider: () -> Long = { System.currentTimeMillis() }

    /** 命中缓存的结果包装：`ref == null` 表示「已确认查不到」，避免反复打档案页。 */
    private data class RefSlot(val ref: IndexRef?)

    /** 权重缓存包装：`table == null` = 已确认下载 / 解析失败（负缓存）。 */
    private data class WeightSlot(val table: CsiWeightXlsParser.WeightTable?)

    private val client = NetworkClient.fundClient
    private val refCache = BoundedTtlCache<String, RefSlot>(CACHE_MAX)
    private val weightCache = BoundedTtlCache<String, WeightSlot>(CACHE_MAX)

    init {
        PriceCacheClearRegistry.register("csi-index") {
            refCache.clear()
            weightCache.clear()
        }
    }

    /**
     * 取某只基金的指数权重（用于对账）。
     *
     * @param fundCode 6 位基金代码（调用方用 `StockCodeManager.fundRequestCode` 归好）
     * @return 映射或权重任一失败都返回 null
     */
    suspend fun resolve(fundCode: String): Resolution? {
        val code = fundCode.trim()
        if (code.isEmpty()) return null
        val ref = indexRef(code) ?: return null
        val table = weights(ref.indexCode) ?: return null
        return Resolution(code, ref, table)
    }

    /** 名称 → 指数代码；失败（含「没有跟踪标的」）按 [NEGATIVE_TTL_MS] 负缓存，不反复回源。 */
    private suspend fun indexRef(fundCode: String): IndexRef? {
        val now = nowProvider()
        val cached = refCache.get(fundCode)
        if (cached != null) {
            // 成功缓 7 天，失败只缓 1 小时：失败可能是临时的，不该锁一周。
            val ttl = if (cached.value.ref == null) NEGATIVE_TTL_MS else CACHE_TTL_MS
            if (now - cached.timestamp < ttl) return cached.value.ref
        }

        val target = trackingTarget(fundCode)
        val ref = target?.let { lookupIndex(it) }
        refCache.put(fundCode, RefSlot(ref), now)
        refCache.trim(now - CACHE_TTL_MS)
        return ref
    }

    /** 基金档案页的「跟踪标的」；非指数基金 / 页面改版都返回 null。 */
    private suspend fun trackingTarget(fundCode: String): String? {
        val url = APIEndpoints.Eastmoney.BASE_URL +
            APIEndpoints.Csindex.FUND_PROFILE_PATH.format(fundCode)
        val html = fetchText(url) ?: return null
        val document = Jsoup.parse(html)
        val header = document.select("th:contains(跟踪标的)").firstOrNull() ?: return null
        val value = header.nextElementSibling()?.text()?.trim().orEmpty()
        return value.ifBlank { null }
    }

    /**
     * 名字换代码：只接受**精确匹配**或「指数名包含候选名」。
     *
     * 匹配不到就返回 null（这轮对账跳过），**不再退化成搜索首条**：中证模糊搜索对
     * 「中证A500」「沪深300」这类名字会返回一串相近指数，取首条可能把持仓拿去和
     * 另一个指数的权重比偏差——错误提示比没有提示更糟（2026-12-19 产品裁决）。
     */
    private suspend fun lookupIndex(name: String): IndexRef? {
        val candidates = listOf(
            name,
            name.removeSuffix("指数").replace("全收益", "").trim()
        ).filter { it.isNotEmpty() }.distinct()

        for (candidate in candidates) {
            val url = APIEndpoints.Csindex.BASE_URL +
                APIEndpoints.Csindex.FUZZY_SEARCH_PATH +
                "?searchInput=${urlEncode(candidate)}&pageNum=1&pageSize=5"
            val body = fetchText(url) ?: continue
            val list = parseIndexList(body)
            if (list.isEmpty()) continue
            val exact = list.firstOrNull { it.indexName == candidate }
            if (exact != null) return exact
            val contains = list.firstOrNull {
                it.indexName.contains(candidate.removeSuffix("指数"))
            }
            if (contains != null) return contains
            AppLogger.v(
                "指数名匹配不到（不给结论，跳过对账）: $candidate → " +
                    list.joinToString { "${it.indexCode}:${it.indexName}" },
                TAG
            )
        }
        return null
    }

    private fun parseIndexList(body: String): List<IndexRef> {
        val data = try {
            JSONObject(body).optJSONArray("data") ?: return emptyList()
        } catch (e: Exception) {
            return emptyList()
        }
        val out = ArrayList<IndexRef>(data.length())
        for (index in 0 until data.length()) {
            val row = data.optJSONObject(index) ?: continue
            val code = row.optString("indexCode").trim()
            val name = row.optString("indexName").trim()
            if (code.isEmpty()) continue
            out += IndexRef(code, name)
        }
        return out
    }

    /** 指数代码 → 权重表；404 / 旧域名 403 / 解析失败都返回 null，并做负缓存。 */
    private suspend fun weights(indexCode: String): CsiWeightXlsParser.WeightTable? {
        val now = nowProvider()
        val cached = weightCache.get(indexCode)
        if (cached != null) {
            val ttl = if (cached.value.table == null) NEGATIVE_TTL_MS else CACHE_TTL_MS
            if (now - cached.timestamp < ttl) return cached.value.table
        }

        val url = "${APIEndpoints.Csindex.WEIGHT_BASE_URL}/${indexCode}closeweight.xls"
        val bytes = try {
            bytesFetcher(url)
        } catch (e: Exception) {
            AppLogger.v("指数权重下载失败: $indexCode ${e.message}", TAG)
            null
        }
        val table = bytes?.let {
            try {
                CsiWeightXlsParser.parse(it)
            } catch (e: Exception) {
                AppLogger.v("指数权重解析失败: $indexCode ${e.message}", TAG)
                null
            }
        }
        // 失败也入缓存（1 小时）：否则每次冷启动都会为同一个 404 再打一次。
        weightCache.put(indexCode, WeightSlot(table), now)
        weightCache.trim(now - CACHE_TTL_MS)
        return table
    }

    private suspend fun fetchText(url: String): String? = try {
        textFetcher(url)
    } catch (e: Exception) {
        AppLogger.v("指数信息下载失败: ${e.message}", TAG)
        null
    }

    private fun urlEncode(value: String): String =
        java.net.URLEncoder.encode(value, "UTF-8")

    private suspend fun httpText(url: String): String? {
        val response = client.newCall(request(url)).execute()
        response.use {
            if (!it.isSuccessful) return null
            return ResponseBodyLimits.readTextLimited(it.body)
        }
    }

    private suspend fun httpBytes(url: String): ByteArray? {
        val response = client.newCall(request(url)).execute()
        response.use {
            if (!it.isSuccessful) return null
            val body = it.body ?: return null
            if (body.contentLength() > MAX_WEIGHT_BYTES) return null
            val bytes = body.bytes()
            return if (bytes.size > MAX_WEIGHT_BYTES) null else bytes
        }
    }

    private fun request(url: String): Request = Request.Builder()
        .url(url)
        .addHeader("User-Agent", APIEndpoints.Headers.USER_AGENT)
        .addHeader("Referer", "https://www.csindex.com.cn/")
        .build()

    /** 单测专用：恢复出厂取数点与缓存。 */
    internal fun resetForTesting() {
        textFetcher = { url -> httpText(url) }
        bytesFetcher = { url -> httpBytes(url) }
        nowProvider = { System.currentTimeMillis() }
        refCache.clear()
        weightCache.clear()
    }
}
