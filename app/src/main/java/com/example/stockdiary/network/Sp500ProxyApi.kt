package com.example.stockdiary.network

import com.example.stockdiary.common.APIEndpoints
import com.example.stockdiary.common.PriceCacheClearRegistry
import com.example.stockdiary.common.Timeouts
import com.example.stockdiary.utils.AppLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Request

/**
 * 标普500 **代理权重**的取数入口：iShares Core S&P 500 ETF（IVV）持仓 csv。
 *
 * ## 链路（2026-12-20 实测）
 *
 * `https://www.ishares.com/us/products/239726/ishares-core-s-p-500-etf/latest-holdings.csv`
 * → 200 / 约 96KB / `text/plain` / 无需登录。**旧的 `.ajax?fileType=csv` 端点已失效，别用**。
 * 不用 SPY 的 xlsx：仓库的 `CsiWeightXlsParser` 只认老式 xls，xlsx 要另写 zip+XML，
 * 而 IVV 与 SPY 权重实测平均只差 0.004pp，代理口径足够。
 *
 * ## 缓存与失效
 *
 * - 内存 48 小时（2026-12-22 从 24 小时放宽）：权重表一天只变一次，页面反复进出不必回源；
 * - 解析 / 下载失败**负缓存 1 小时**：挡掉「每次进页面都重打」，又不把临时故障锁一周；
 *   命中负缓存时**仍回退磁盘旧快照**并带降级原因——「刚失败过」不该比「刚回源失败」
 *   更糟，两者都是「源不可用」，都不该把已可用的旧权重藏起来；
 * - 落盘时把 `asOfDate` 一起存；磁盘文件超过 7 天强制回源，避免长期展示过期口径；
 * - 手动刷新（[load] 的 `forceRefresh=true`）绕过内存 / 负缓存，直接回源一次。
 *
 * ## 失败必须可见
 *
 * [Outcome.failureReason] 永远不为 null 地表达「为什么没有可用权重」；有旧快照时
 * 返回旧快照**并**带上原因，由页面写明「更新失败，仍用 {asOf} 数据」。绝不静默返回
 * 空表当成「权重为 0」——那会把代理市值从敞口里凭空抹掉。
 *
 * 只读、不参与快照 / 净资产；与持仓缓存同一套清空注册表。
 */
object Sp500ProxyApi {

    private const val TAG = "Sp500ProxyApi"

    /** 权重来源标签（展示用）：iShares Core S&P 500 ETF 的 ticker。 */
    const val SOURCE_LABEL = "IVV"

    /** 实测可用端点；旧 `.ajax?fileType=csv` 已失效，不要改回去。 */
    const val HOLDINGS_URL =
        "https://www.ishares.com/us/products/239726/ishares-core-s-p-500-etf/latest-holdings.csv"

    /** 内存缓存 48 小时（2026-12-22 放宽；磁盘仍 7 天）。 */
    private const val CACHE_TTL_MS = 48L * 60 * 60 * 1000

    /** 失败负缓存 1 小时。 */
    private const val NEGATIVE_TTL_MS = 60L * 60 * 1000

    /** 磁盘快照最长复用 7 天，超过就强制回源。 */
    private const val DISK_MAX_AGE_MS = 7L * 24 * 60 * 60 * 1000

    /** 响应体上限：实测 96KB，4MB 只用来挡脏响应。 */
    private const val MAX_BODY_BYTES = 4L * 1024 * 1024

    /** 一次可用的权重快照。 */
    data class Snapshot(
        val holdings: List<Sp500HoldingsCsvParser.Holding>,
        /** 文件里的 `Fund Holdings as of`（yyyy-MM-dd）——展示日期只认它。 */
        val asOfDate: String,
        /** 抓取时刻（epoch ms），只用于磁盘 7 天失效判定，不用于展示。 */
        val fetchedAt: Long,
        val source: String = SOURCE_LABEL,
        val fromCache: Boolean = false
    )

    /**
     * 取数结果。
     *
     * @param snapshot 可用快照；null = 完全没有可用权重（页面必须显示 [failureReason]）
     * @param failureReason 失败 / 降级原因；成功且非降级时为 null
     */
    data class Outcome(
        val snapshot: Snapshot?,
        val failureReason: String? = null
    )

    private data class CacheEntry(val snapshot: Snapshot, val storedAtMillis: Long)

    private data class NegativeEntry(val atMillis: Long, val reason: String)

    private val client = NetworkClient.defaultClient
    private val mutex = Mutex()

    @Volatile
    private var cache: CacheEntry? = null

    @Volatile
    private var negative: NegativeEntry? = null

    @Volatile
    private var diskStore: Sp500ProxyDiskStore? = null

    /**
     * 缓存代数：每次 [clearCache] / 复位自增。
     *
     * [load] 在拿到代数后**不持锁跨网络**，下载回来若代数已变（期间用户清了缓存/清库），
     * 旧下载结果不得再写回内存、负缓存或磁盘，否则刚清掉的旧权重会复活。
     */
    @Volatile
    private var cacheEpoch = 0L

    /** 取数注入点（单测替换成假 csv，生产永不改写）。 */
    @Volatile
    internal var textFetcher: suspend (String) -> String? = { url -> httpText(url) }

    /** 时钟注入点：TTL / 7 天失效判定。 */
    @Volatile
    internal var nowProvider: () -> Long = { System.currentTimeMillis() }

    init {
        PriceCacheClearRegistry.register("sp500-proxy") { clearCache() }
    }

    /** 注入磁盘层（Application 启动时调用一次）；传 null 可关闭落盘（单测复位）。 */
    internal fun init(store: Sp500ProxyDiskStore?) {
        diskStore = store
    }

    /**
     * 取权重表。
     *
     * @param forceRefresh true = 手动刷新：绕过内存 / 负缓存与磁盘有效期，直接回源；
     *   回源失败时仍返回磁盘旧快照并把失败原因写进 [Outcome.failureReason]。
     */
    suspend fun load(forceRefresh: Boolean = false): Outcome = withContext(Dispatchers.IO) {
        val now = nowProvider()
        val epochAtStart = cacheEpoch

        // 1) 读内存 / 磁盘 / 负缓存：只在锁内做缓存与磁盘读，**不持锁跨网络**。
        // 磁盘旧快照：7 天内直接复用；超过 7 天只留作「回源失败时的兜底 + 可见降级」。
        val precheck = mutex.withLock {
            if (!forceRefresh) {
                cache?.let { entry ->
                    if (now - entry.storedAtMillis in 0 until CACHE_TTL_MS) {
                        return@withLock Precheck.Hit(Outcome(entry.snapshot.copy(fromCache = true), null))
                    }
                }
            }

            val disk = diskStore?.load()
            if (!forceRefresh && disk != null && now - disk.fetchedAt in 0 until DISK_MAX_AGE_MS) {
                cache = CacheEntry(disk, now)
                return@withLock Precheck.Hit(Outcome(disk.copy(fromCache = true), null))
            }

            if (!forceRefresh) {
                negative?.let { entry ->
                    if (now - entry.atMillis in 0 until NEGATIVE_TTL_MS) {
                        // 负缓存只挡「再打一次源」，**不该连磁盘旧快照一起挡掉**：
                        // 命中负缓存就直接返 null，与下面回源失败那条路径自相矛盾——
                        // 同样是「源不可用」，一次因为刚失败过、一次因为刚回源失败，
                        // 结果却一个有旧快照、一个没有。页面于是从「降级展示」掉成
                        // 「权重不可用」，整笔代理市值被记进未覆盖（2026-12-21）。
                        val fallback = disk?.copy(fromCache = true)
                        return@withLock Precheck.Hit(
                            Outcome(
                                snapshot = fallback,
                                failureReason = if (fallback != null) {
                                    "更新失败：${entry.reason}"
                                } else {
                                    entry.reason
                                }
                            )
                        )
                    }
                }
            }
            Precheck.Miss(stale = disk)
        }
        val stale = when (precheck) {
            is Precheck.Hit -> return@withContext precheck.outcome
            is Precheck.Miss -> precheck.stale
        }

        // 2) 网络下载 + 解析：不持锁，其他调用 / 刷新可以并发读缓存或发起请求。
        val startedAt = System.currentTimeMillis()
        val text = try {
            textFetcher(HOLDINGS_URL)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.w("标普500代理权重下载异常: ${e.message}", TAG)
            null
        }
        val table = text?.let { body ->
            try {
                Sp500HoldingsCsvParser.parse(body)
            } catch (e: Exception) {
                AppLogger.w("标普500代理权重解析异常: ${e.message}", TAG)
                null
            }
        }

        // 3) 写回内存 / 负缓存 / 磁盘：锁内只做内存与落盘，不跨网络。
        mutex.withLock {
            // 下载期间缓存被清空（clearCache / 复位）：旧结果不得写回，仍把本次 Outcome 交给调用方
            val epochChanged = cacheEpoch != epochAtStart
            if (table == null) {
                val reason = if (text == null) {
                    "代理权重下载失败（网络异常或非 200 响应）"
                } else {
                    "代理权重解析失败（表头 / 数据格式不符）"
                }
                if (!epochChanged) {
                    negative = NegativeEntry(now, reason)
                } else {
                    AppLogger.i("缓存已清空，本次失败结果不写回负缓存: $reason", TAG)
                }
                AppLogger.w("标普500代理权重不可用: $reason", TAG)
                val fallback = stale?.copy(fromCache = true)
                return@withLock Outcome(
                    snapshot = fallback,
                    failureReason = if (fallback != null) "更新失败：$reason" else reason
                )
            }

            val snapshot = Snapshot(
                holdings = table.holdings,
                asOfDate = table.asOfDate,
                fetchedAt = now,
                source = SOURCE_LABEL,
                fromCache = false
            )
            if (!epochChanged) {
                cache = CacheEntry(snapshot, now)
                negative = null
                diskStore?.save(snapshot)
            } else {
                AppLogger.i("缓存已清空，本次下载结果不写回内存/磁盘", TAG)
            }
            // 下载结果一行（2026-12-21）：asOf / 行数 / 耗时，配 VM 里的「并入 N 行」一起看。
            AppLogger.i(
                "标普500代理权重下载成功: asOf=${table.asOfDate} 行数=${table.holdings.size} " +
                    "来源=$SOURCE_LABEL 字节=${text.length} " +
                    "costMs=${System.currentTimeMillis() - startedAt}",
                TAG
            )
            Outcome(snapshot, null)
        }
    }

    /** [load] 的前置检查结果：命中缓存直接返回，否则带着磁盘旧快照去回源。 */
    private sealed class Precheck {
        class Hit(val outcome: Outcome) : Precheck()
        class Miss(val stale: Snapshot?) : Precheck()
    }

    /**
     * 清空内存缓存与磁盘快照（「清空缓存」联动）。
     *
     * 自增 [cacheEpoch]：清空时若有一次 [load] 正在下载，它回来后会看到代数变化，
     * 不再把旧结果写回内存 / 磁盘（否则刚清掉的权重立刻复活）。
     */
    fun clearCache() {
        cacheEpoch++
        cache = null
        negative = null
        diskStore?.clear()
    }

    private suspend fun httpText(url: String): String? {
        val request = Request.Builder()
            .url(url)
            .addHeader("User-Agent", APIEndpoints.Headers.USER_AGENT)
            .addHeader("Referer", "https://www.ishares.com/")
            .build()
        val response = client.newCall(request).awaitResponse(Timeouts.REQUEST_HARD_DEADLINE_MS)
        response.use {
            if (!it.isSuccessful) return null
            return ResponseBodyLimits.readTextLimited(it.body, MAX_BODY_BYTES)
        }
    }

    /** 单测专用：恢复出厂取数点与缓存。 */
    internal fun resetForTesting() {
        textFetcher = { url -> httpText(url) }
        nowProvider = { System.currentTimeMillis() }
        cacheEpoch++
        cache = null
        negative = null
        diskStore = null
    }
}
