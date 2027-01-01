package com.example.stockdiary.network

import com.example.stockdiary.common.APIEndpoints
import com.example.stockdiary.common.BoundedTtlCache
import com.example.stockdiary.common.PriceCacheClearRegistry
import com.example.stockdiary.common.Timeouts
import com.example.stockdiary.utils.AppLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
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
 * - **只缓存确定性否结论**（[NEGATIVE_TTL_MS]，1 小时）：映射不到 / 权重 404 是稳定结果，
 *   不缓存的话每次冷启动都会为同样几只为对账重复打 9~12 次请求（2026-12-19 产品裁决）；
 *   但闸短路 / 限流 / 超时 / 5xx / IOException 等临时失败**绝不写负缓存**（P3-09）——
 *   抖动一次就锁一小时会让对账提示整小时消失，下次进入仍应允许重试。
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
    private const val MAX_WEIGHT_BYTES = 8L * 1024 * 1024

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

    /**
     * 档案页（`jbgk_<基金码>.html`）取数点：`(基金码, url) → 正文`。
     *
     * 与 [textFetcher] 分开是因为这一条**必须过 [FundArchiveTrafficGate]**、还必须在
     * HTTP 514 时把基金码交给闸门做熔断（2026-12-21：它此前完全绕过闸门，
     * 12-19 那波 514 里就有它，且真机报过三条主线程网络异常）。
     */
    @Volatile
    internal var profileFetcher: suspend (String, String) -> String? = { code, url ->
        httpProfile(code, url)
    }

    @Volatile
    internal var bytesFetcher: suspend (String) -> ByteArray? = { url -> httpBytes(url) }

    @Volatile
    internal var nowProvider: () -> Long = { System.currentTimeMillis() }

    /** 命中缓存的结果包装：`ref == null` 表示「已确认查不到」，避免反复打档案页。 */
    private data class RefSlot(val ref: IndexRef?)

    /** 权重缓存包装：`table == null` = 已确认下载 / 解析失败（负缓存）。 */
    private data class WeightSlot(val table: CsiWeightXlsParser.WeightTable?)

    /**
     * 临时失败标记：闸短路 / 被限流 / 超时 / 5xx / IO 等。
     *
     * 只用于区分「确定性否结论」（可写 1 小时负缓存）与「这次没取到」（本轮跳过但不缓存，
     * 下次进入仍可重试）。默认 http* 取数点在这些条件下抛出它；注入的假取数点抛任意
     * 非取消异常也按临时失败处理。
     */
    private class TransientFetchException(message: String) : Exception(message)

    /** 档案页取「跟踪标的」的三态结果：找到 / 页面确定没有 / 临时失败（不写负缓存）。 */
    private sealed interface TargetOutcome {
        data class Found(val name: String) : TargetOutcome
        object NoTarget : TargetOutcome
        object Transient : TargetOutcome
    }

    /** 指数搜索换代码的三态结果：精确命中 / 确定匹配不到 / 临时失败（不写负缓存）。 */
    private sealed interface LookupOutcome {
        data class Found(val ref: IndexRef) : LookupOutcome
        object NoMatch : LookupOutcome
        object Transient : LookupOutcome
    }

    /** 权重表的三态结果：命中 / 确定性失败（负缓存）/ 临时失败（不写负缓存）。 */
    private sealed interface WeightOutcome {
        data class Found(val table: CsiWeightXlsParser.WeightTable) : WeightOutcome
        object Failed : WeightOutcome
        object Transient : WeightOutcome
    }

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
    suspend fun resolve(fundCode: String): Resolution? = withContext(Dispatchers.IO) {
        val code = fundCode.trim()
        if (code.isEmpty()) return@withContext null
        val ref = indexRef(code) ?: return@withContext null
        return@withContext when (val outcome = weights(ref.indexCode)) {
            is WeightOutcome.Found -> Resolution(code, ref, outcome.table)
            else -> null
        }
    }

    /**
     * 名称 → 指数代码。
     *
     * 只有**确定性否结论**（页面正常但没有跟踪标的 / 精确匹配不到）才按 [NEGATIVE_TTL_MS]
     * 负缓存；闸短路 / 限流 / 超时 / 5xx / IO 这类临时失败本轮返回 null 但不写缓存，
     * 下次进入还能重试（P3-09）。
     */
    private suspend fun indexRef(fundCode: String): IndexRef? {
        val now = nowProvider()
        val cached = refCache.get(fundCode)
        if (cached != null) {
            // 成功缓 7 天，失败只缓 1 小时：失败可能是临时的，不该锁一周。
            val ttl = if (cached.value.ref == null) NEGATIVE_TTL_MS else CACHE_TTL_MS
            if (now - cached.timestamp < ttl) return cached.value.ref
        }

        val lookup = when (val target = trackingTarget(fundCode)) {
            is TargetOutcome.Found -> lookupIndex(target.name)
            TargetOutcome.NoTarget -> LookupOutcome.NoMatch
            // 档案页临时失败：没有结论，不写负缓存
            TargetOutcome.Transient -> return null
        }
        // 取数完成后再读时钟：缓存时间戳取「结论产生时刻」而非请求发起时刻，
        // 网络慢时用旧时间戳会让 1 小时负缓存提前过期、7 天正缓存提前失效。
        val finishedAt = nowProvider()
        return when (lookup) {
            is LookupOutcome.Found -> {
                refCache.put(fundCode, RefSlot(lookup.ref), finishedAt)
                refCache.trim(finishedAt - CACHE_TTL_MS)
                lookup.ref
            }
            LookupOutcome.NoMatch -> {
                refCache.put(fundCode, RefSlot(null), finishedAt)
                refCache.trim(finishedAt - CACHE_TTL_MS)
                null
            }
            // 搜索临时失败：不写负缓存，下次仍可重试
            LookupOutcome.Transient -> null
        }
    }

    /**
     * 基金档案页的「跟踪标的」；非指数基金 / 页面改版都返回 null。
     *
     * **必须过档案流量闸**（2026-12-21）：`fundf10.eastmoney.com` 与档案接口同属一个
     * 反爬配额，这页此前是唯一一条不过闸的东财请求。
     */
    private suspend fun trackingTarget(fundCode: String): TargetOutcome {
        val url = APIEndpoints.Eastmoney.BASE_URL +
            APIEndpoints.Csindex.FUND_PROFILE_PATH.format(fundCode)
        if (!FundArchiveTrafficGate.canUseArchive(fundCode)) {
            // 被闸短路：一行说清原因（熔断 / 单只负缓存各剩多少秒），这一轮不配对账。
            AppLogger.i(
                "档案请求 code=$fundCode type=jbgk gate=short " +
                    "cooldown=${FundArchiveTrafficGate.remainingCooldownSeconds()}s " +
                    "negative=${FundArchiveTrafficGate.negativeRemainingSeconds(fundCode)}s " +
                    "http=- → 跳过对账",
                TAG
            )
            // 闸短路是临时状态（熔断会恢复、负缓存会过期），不能写成「这只基金没有跟踪标的」的负缓存
            return TargetOutcome.Transient
        }
        // 与档案 / 移动端共用同一只 1 次/秒的令牌桶：对账是旁路，不能抢占穿透主链的额度。
        // 排队期间同域被熔断会抛 ThrottledException（2026-12-31 DS-02）：对账跳过即可。
        try {
            FundArchiveTrafficGate.acquire()
        } catch (e: FundArchiveTrafficGate.ThrottledException) {
            AppLogger.i("档案请求 code=$fundCode type=jbgk 同域流量闸熔断中（等令牌后复查），跳过对账", TAG)
            return TargetOutcome.Transient
        }
        if (!FundArchiveTrafficGate.canUseArchive(fundCode)) {
            AppLogger.i(
                "档案请求 code=$fundCode type=jbgk gate=short(排队期间熔断) " +
                    "cooldown=${FundArchiveTrafficGate.remainingCooldownSeconds()}s http=- → 跳过对账",
                TAG
            )
            return TargetOutcome.Transient
        }
        val html = try {
            profileFetcher(fundCode, url)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.v("指数信息下载失败: ${e.message}", TAG)
            // 超时 / IO / 5xx 等临时失败：不写负缓存
            return TargetOutcome.Transient
        } ?: return TargetOutcome.NoTarget
        val document = Jsoup.parse(html)
        val header = document.select("th:contains(跟踪标的)").firstOrNull() ?: return TargetOutcome.NoTarget
        val value = header.nextElementSibling()?.text()?.trim().orEmpty()
        return if (value.isNotBlank()) TargetOutcome.Found(value) else TargetOutcome.NoTarget
    }

    /**
     * 名字换代码：只接受**归一后完全相等**（仅允许相差尾部「指数」二字）。
     *
     * 匹配不到就返回 null（这轮对账跳过），**不退化成分词包含匹配**：中证模糊搜索对
     * 「中证500」会返回「中证500成长 / 中证500等权重」等相近指数，旧实现精确未命中时
     * 取「包含候选名」首条，仍可能张冠李戴（2026-12-31 DS-06）；错误提示比没有提示更糟。
     */
    private suspend fun lookupIndex(name: String): LookupOutcome {
        val candidates = listOf(
            name,
            name.removeSuffix("指数").replace("全收益", "").trim()
        ).filter { it.isNotEmpty() }.distinct()

        var sawTransient = false
        for (candidate in candidates) {
            val url = APIEndpoints.Csindex.BASE_URL +
                APIEndpoints.Csindex.FUZZY_SEARCH_PATH +
                "?searchInput=${urlEncode(candidate)}&pageNum=1&pageSize=5"
            val body = try {
                fetchText(url)
            } catch (e: TransientFetchException) {
                // 这一候选临时失败：继续试下一个候选，但最终没有命中时不能当「确定匹配不到」
                sawTransient = true
                continue
            } ?: continue
            val list = parseIndexList(body)
            if (list.isEmpty()) continue
            val key = indexNameKey(candidate)
            val exact = list.firstOrNull { indexNameKey(it.indexName) == key }
            if (exact != null) return LookupOutcome.Found(exact)
            AppLogger.v(
                "指数名匹配不到（不给结论，跳过对账）: $candidate → " +
                    list.joinToString { "${it.indexCode}:${it.indexName}" },
                TAG
            )
        }
        return if (sawTransient) LookupOutcome.Transient else LookupOutcome.NoMatch
    }

    /** 指数名归一：去掉首尾空白与尾部「指数」二字；只用于等值比较，不做包含匹配。 */
    private fun indexNameKey(name: String): String =
        name.trim().removeSuffix("指数").trim()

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

    /**
     * 指数代码 → 权重表。
     *
     * 404 / 解析失败是确定性否结论，写 1 小时负缓存；闸短路 / 限流 / 超时 / 5xx / IO
     * 这类临时失败只返回 [WeightOutcome.Transient]，不写负缓存（P3-09）。
     */
    private suspend fun weights(indexCode: String): WeightOutcome {
        val now = nowProvider()
        val cached = weightCache.get(indexCode)
        if (cached != null) {
            val ttl = if (cached.value.table == null) NEGATIVE_TTL_MS else CACHE_TTL_MS
            if (now - cached.timestamp < ttl) {
                return cached.value.table?.let { WeightOutcome.Found(it) } ?: WeightOutcome.Failed
            }
        }

        val url = "${APIEndpoints.Csindex.WEIGHT_BASE_URL}/${indexCode}closeweight.xls"
        val bytes = try {
            bytesFetcher(url)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.v("指数权重下载临时失败: $indexCode ${e.message}", TAG)
            return WeightOutcome.Transient
        }
        val table = bytes?.let {
            try {
                CsiWeightXlsParser.parse(it)
            } catch (e: Exception) {
                AppLogger.v("指数权重解析失败: $indexCode ${e.message}", TAG)
                null
            }
        }
        // 取数完成后再读时钟：缓存时间戳取结论产生时刻
        val finishedAt = nowProvider()
        // 确定性失败（下载 404 / 解析失败）才入负缓存：否则每次冷启动都会为同一个 404 再打一次
        weightCache.put(indexCode, WeightSlot(table), finishedAt)
        weightCache.trim(finishedAt - CACHE_TTL_MS)
        return if (table != null) WeightOutcome.Found(table) else WeightOutcome.Failed
    }

    /**
     * 取搜索接口正文。
     *
     * 返回 null = 确定性无结果（如 404，可继续下一候选并最终负缓存）；
     * 抛 [TransientFetchException] = 临时失败（不写负缓存）。
     */
    private suspend fun fetchText(url: String): String? = try {
        textFetcher(url)
    } catch (e: CancellationException) {
        throw e
    } catch (e: TransientFetchException) {
        throw e
    } catch (e: Exception) {
        AppLogger.v("指数信息下载失败: ${e.message}", TAG)
        // 超时 / IO / 限流等：按临时失败上抛，调用方据此不写负缓存
        throw TransientFetchException(e.message ?: e::class.simpleName ?: "临时失败")
    }

    private fun urlEncode(value: String): String =
        java.net.URLEncoder.encode(value, "UTF-8")

    private suspend fun httpText(url: String): String? {
        val host = HostTrafficGate.hostOf(url)
            ?: throw TransientFetchException("无法解析域名")
        if (HostTrafficGate.isBlocked(host)) {
            throw TransientFetchException("同域流量闸熔断中: $host")
        }
        // 对账是旁路：后台批量让行，不与穿透主链抢令牌。
        HostTrafficGate.acquire(host, TrafficPriority.BACKGROUND)
        val response = client.newCall(request(url)).awaitResponse(Timeouts.REQUEST_HARD_DEADLINE_MS)
        response.use {
            if (it.code == HostTrafficGate.THROTTLE_HTTP_CODE ||
                it.code == HostTrafficGate.TOO_MANY_REQUESTS_HTTP_CODE
            ) {
                HostTrafficGate.markThrottled(host, url, it.code)
                throw TransientFetchException("HTTP ${it.code} 限流")
            }
            if (it.code in 500..599) throw TransientFetchException("HTTP ${it.code} 服务端异常")
            if (!it.isSuccessful) return null
            return ResponseBodyLimits.readTextLimited(it.body)
        }
    }

    /**
     * `jbgk_<基金码>.html`：**与档案接口同一条限流口径**（2026-12-21）。
     *
     * 这条路径此前完全绕过 [FundArchiveTrafficGate]：12-19 15:59 那波 5 秒 273 次 514 里
     * 就有它，紧邻的三条 `NetworkOnMainThreadException`（jbgk_110008 / 004475 / 007467）
     * 也是它。现在：令牌桶（[FundArchiveTrafficGate.acquire]，调用方已取）+ 514 立即熔断 +
     * 请求级一行 INFO（代码 / 类型 / 闸门 / 剩余冷却 / HTTP 状态）。
     */
    private suspend fun httpProfile(fundCode: String, url: String): String? {
        val startedAt = System.currentTimeMillis()
        val response = client.newCall(request(url)).awaitResponse(Timeouts.REQUEST_HARD_DEADLINE_MS)
        response.use {
            val bodyLength = it.body?.contentLength() ?: -1L
            // 档案请求级一行：频度被 1 次/秒的令牌桶封顶，不会刷屏。
            AppLogger.i(
                "档案请求 code=$fundCode type=jbgk gate=allow " +
                    "cooldown=${FundArchiveTrafficGate.remainingCooldownSeconds()}s " +
                    "http=${it.code} bytes=$bodyLength " +
                    "costMs=${System.currentTimeMillis() - startedAt}",
                TAG
            )
            if (it.code == FundArchiveTrafficGate.THROTTLE_HTTP_CODE) {
                // 514：交给闸门熔断 45 分钟，本轮对账直接放弃，别继续冲配额。
                FundArchiveTrafficGate.markThrottled(fundCode)
                throw TransientFetchException("HTTP ${it.code} 限流")
            }
            if (it.code == 429 || it.code in 500..599) {
                throw TransientFetchException("HTTP ${it.code} 服务端异常")
            }
            if (!it.isSuccessful) return null
            return ResponseBodyLimits.readTextLimited(it.body)
        }
    }

    private suspend fun httpBytes(url: String): ByteArray? {
        val host = HostTrafficGate.hostOf(url)
            ?: throw TransientFetchException("无法解析域名")
        if (HostTrafficGate.isBlocked(host)) {
            throw TransientFetchException("同域流量闸熔断中: $host")
        }
        HostTrafficGate.acquire(host, TrafficPriority.BACKGROUND)
        val response = client.newCall(request(url)).awaitResponse(Timeouts.REQUEST_HARD_DEADLINE_MS)
        response.use {
            if (it.code == HostTrafficGate.THROTTLE_HTTP_CODE ||
                it.code == HostTrafficGate.TOO_MANY_REQUESTS_HTTP_CODE
            ) {
                HostTrafficGate.markThrottled(host, url, it.code)
                throw TransientFetchException("HTTP ${it.code} 限流")
            }
            if (it.code in 500..599) throw TransientFetchException("HTTP ${it.code} 服务端异常")
            if (!it.isSuccessful) return null
            // 边读边计数封顶：不能先 bytes() 整份读入再判大小（chunked 大响应会先占内存）
            return ResponseBodyLimits.readBytesLimited(it.body, MAX_WEIGHT_BYTES)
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
        profileFetcher = { code, url -> httpProfile(code, url) }
        bytesFetcher = { url -> httpBytes(url) }
        nowProvider = { System.currentTimeMillis() }
        refCache.clear()
        weightCache.clear()
        // 同域流量闸是进程级状态，用例之间必须复位（令牌/熔断/负缓存）。
        HostTrafficGate.resetForTesting()
    }
}
