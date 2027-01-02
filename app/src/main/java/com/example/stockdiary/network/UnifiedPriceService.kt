package com.example.stockdiary.network

import android.content.Context
import com.example.stockdiary.common.APIEndpoints
import com.example.stockdiary.common.ApiManager
import com.example.stockdiary.database.AssetType
import com.example.stockdiary.common.LineageOrigin
import com.example.stockdiary.common.PriceCacheClearRegistry
import com.example.stockdiary.common.PriceFreshnessPolicy
import com.example.stockdiary.common.PriceLineage
import com.example.stockdiary.common.PriceLineageRecorder
import com.example.stockdiary.common.RoundSourceFailureScope
import com.example.stockdiary.common.SourceIds
import com.example.stockdiary.common.Timeouts
import com.example.stockdiary.data.price.PriceSourceCatalog
import com.example.stockdiary.data.price.SourceStats
import com.example.stockdiary.data.price.StockDataManager
import com.example.stockdiary.network.model.AssetPrice
import com.example.stockdiary.network.model.CryptoData
import com.example.stockdiary.network.model.FundData
import com.example.stockdiary.utils.AppLogger
import com.example.stockdiary.utils.StockCodeManager
import kotlinx.coroutines.*
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject

/**
 * 行情统一入口（门面）。
 *
 * 调用方（资产同步 / 添加资产回显 / 币安导入估值）只面对本对象：
 * - 进程内 60s TTL 内存缓存 + in-flight 单飞去重（[pendingRequests]）；
 * - STOCK / 场内基金 → 委托 [StockDataManager]（多源容错 + 失败熔断 + 三级缓存）；
 * - FUND / CRYPTO → 本类内部实现（场外基金经 [FundAPI]，加密货币直连币安）。
 */
object UnifiedPriceService {
    private const val TAG = "UnifiedPriceService"

    /**
     * 股票/场内基金行情策略（多源容错 + 失败熔断 + 三级缓存）。
     *
     * 门面自己不再直连腾讯：STOCK 分支委托给它，本类退化为
     * 「60s TTL + 单飞」的统一入口。经 [init] 在应用启动时注入；
     * 未注入时 STOCK 分支返回失败而非崩溃（单测里整个对象会被 mock，走不到这里）。
     */
    @Volatile
    private var stockDataManager: StockDataManager? = null

    /** 应用上下文（仅用于持久化已知无效交易对；单测未 init 时为 null，自动退化为纯内存） */
    @Volatile
    private var appContext: Context? = null

    init {
        // 清缓存注册制：设置页清缓存由 PriceCacheMaintenance 统一遍历，本层只登记自己的清理动作
        PriceCacheClearRegistry.register("unified-price") { clearCache() }
    }

    /** 注入股票行情策略。在 Application.onCreate 调用一次。 */
    fun init(context: Context) {
        stockDataManager = StockDataManager.getInstance(context)
        val app = context.applicationContext
        appContext = app
        loadPersistedNonTradable(app)
    }

    /**
     * 行情价的进程内有效期。
     *
     * 缓存原本没有 TTL：同一个进程里第一次取到价格后就永远命中缓存，
     * 非 forceRefresh 的刷新（含后台定时同步）拿到的永远是启动那一刻的价。
     */
    private const val PRICE_CACHE_TTL_MS = PriceFreshnessPolicy.QUOTE_FACADE_TTL_MS

    /** 进程内价格缓存上限：与 [com.example.stockdiary.data.price.PriceCacheManager] / [SinaStockAPI] 同量级（~200），避免长会话里无限增长 */
    private const val PRICE_CACHE_MAX_ENTRIES = 200

    /**
     * 缓存条目：价格 + 写入时间，用于判断过期。
     *
     * [asOf] 是数据 as-of 时间，取写入时间戳。血缘源标识不在这里存：缓存条目只写不读
     * 的 `sourceId` 曾恒写新浪，会把腾讯源的价格标的血缘说成新浪；现在由各处真实
     * 取价路径上报（见下方 FUND/CRYPTO 分支与 StockDataManager）。
     */
    private data class CacheEntry(
        val price: AssetPrice,
        val timestamp: Long,
        val asOf: Long
    )

    private val priceCache =
        com.example.stockdiary.common.BoundedTtlCache<String, CacheEntry>(PRICE_CACHE_MAX_ENTRIES)
    private val pendingRequests = ConcurrentHashMap<String, CompletableDeferred<Result<AssetPrice>>>()

    /**
     * 「已知不可交易」黑名单：code 与交易对两份（币安现货无交易对）。
     *
     * 逐只回落 [getCryptoPrice] 向币安确认某 code 底层无现货盘（400 无效符号 /
     * LD 理财无底层）后登记 code 与实际请求过的交易对；后续 [prewarmCryptoPrices]
     * 构建批量请求前按 code **和交易对**双重剔除、[getCryptoPrice] 入口直接短路——
     * 避免这些标的每轮污染批量整片导致整片 400 → 切小重试 → 逐只白打网络
     * （真机诊断 20261026/1029/20261230：SPY / SHIB2 类标的反复 400）。
     *
     * 与旧版仅进程内不同：现在持久化到 SharedPreferences（7 天 TTL），冷启动后第一轮
     * 批量就能先剔除已知无效交易对，不再每次启动都重演 60 个一片整片 400；
     * 清价格缓存（[clearCache]）会同时清掉持久化黑名单，币安上新交易对后可恢复重试。
     * 线程安全：getCryptoPrice 被同步扇出 6 并发调用，写入点并发，故用并发集合。
     */
    private val nonTradableCodes = ConcurrentHashMap.newKeySet<String>()
    private val nonTradablePairs = ConcurrentHashMap.newKeySet<String>()

    private const val NON_TRADABLE_PREFS = "binance_non_tradable"
    private const val NON_TRADABLE_CODES_KEY = "codes"
    private const val NON_TRADABLE_PAIRS_KEY = "pairs"
    private const val NON_TRADABLE_TTL_MS = 7L * 24 * 60 * 60 * 1000
    private val nonTradablePersistLock = Any()

    /** 登记已知不可交易 code / 交易对，并持久化（未 init / 单测环境无 Context 时只写内存） */
    private fun markNonTradable(priceCode: String, pair: String? = null) {
        val code = priceCode.uppercase().trim()
        val normalizedPair = pair?.uppercase()?.trim()?.takeIf { it.isNotEmpty() }
        if (code.isNotEmpty()) nonTradableCodes.add(code)
        if (normalizedPair != null) nonTradablePairs.add(normalizedPair)
        persistNonTradable(code.takeIf { it.isNotEmpty() }, normalizedPair)
    }

    private fun persistNonTradable(code: String?, pair: String?) {
        val context = appContext ?: return
        synchronized(nonTradablePersistLock) {
            runCatching {
                val prefs = context.getSharedPreferences(NON_TRADABLE_PREFS, Context.MODE_PRIVATE)
                val now = System.currentTimeMillis()
                val codes = parseFreshInvalidKeys(prefs.getString(NON_TRADABLE_CODES_KEY, null), now)
                    .toMutableSet()
                val pairs = parseFreshInvalidKeys(prefs.getString(NON_TRADABLE_PAIRS_KEY, null), now)
                    .toMutableSet()
                if (code != null) codes.add(code)
                if (pair != null) pairs.add(pair)
                prefs.edit()
                    .putString(NON_TRADABLE_CODES_KEY, encodeInvalidKeys(codes, now))
                    .putString(NON_TRADABLE_PAIRS_KEY, encodeInvalidKeys(pairs, now))
                    .apply()
            }.onFailure {
                AppLogger.w("持久化无效交易对黑名单失败: ${it.message}", TAG)
            }
        }
    }

    private fun loadPersistedNonTradable(context: Context) {
        runCatching {
            val prefs = context.getSharedPreferences(NON_TRADABLE_PREFS, Context.MODE_PRIVATE)
            val now = System.currentTimeMillis()
            nonTradableCodes.addAll(
                parseFreshInvalidKeys(prefs.getString(NON_TRADABLE_CODES_KEY, null), now)
            )
            nonTradablePairs.addAll(
                parseFreshInvalidKeys(prefs.getString(NON_TRADABLE_PAIRS_KEY, null), now)
            )
        }.onFailure {
            AppLogger.w("读取持久化无效交易对黑名单失败: ${it.message}", TAG)
        }
    }

    private fun clearPersistedNonTradable() {
        val context = appContext ?: return
        synchronized(nonTradablePersistLock) {
            runCatching {
                context.getSharedPreferences(NON_TRADABLE_PREFS, Context.MODE_PRIVATE)
                    .edit()
                    .remove(NON_TRADABLE_CODES_KEY)
                    .remove(NON_TRADABLE_PAIRS_KEY)
                    .apply()
            }
        }
    }

    /** 源统计里的稳定名字，与股票/基金链路共用同一个 [SourceStats] 模型 */
    private const val SOURCE_CRYPTO = "币安-镜像"

    /** 公开行情主机（从端点常量派生，避免两处漂移） */
    private val CRYPTO_HOST: String =
        APIEndpoints.Binance.MARKET_DATA_BASE_URL.substringAfter("://").substringBefore("/")

    /**
     * 加密链路轮次级统计（只观测，不参与取价 / 缓存 / 熔断判定）。
     *
     * 记录批量分片结果、成功与失败计数、耗时、以及主机熔断/地区封锁的降级原因，
     * 由同步编排器并入 `SyncResult.sourceStats`，与股票/基金同一条提示。
     */
    private val cryptoStats = SourceStatsCounter(SOURCE_CRYPTO, host = CRYPTO_HOST)

    /** 兼容签名：清掉 roundId=0 的加密统计（非同步路径 / 既有单测） */
    internal fun resetSourceStats() = resetSourceStats(0)

    /** 每轮同步开始时清零**本轮**的加密统计，不碰并发中的其它轮次 */
    internal fun resetSourceStats(roundId: Int) {
        cryptoStats.reset(roundId)
    }

    /** 轮末释放该轮的统计桶，避免轮次字典无限增长（快照之后调用） */
    internal fun discardSourceStats(roundId: Int) {
        cryptoStats.discard(roundId)
    }

    /** 兼容签名：roundId=0 的加密统计快照 */
    internal fun cryptoSourceStatsSnapshot(): List<SourceStats> = cryptoSourceStatsSnapshot(0)

    /**
     * 指定轮次的加密链路源统计快照。
     *
     * 只读该轮（`roundId` 各一份计数）：手动轮与后台 Worker 并发时互不串数、互不清零。
     * 本轮没有任何批量动作时返回空，不制造噪音。
     */
    internal fun cryptoSourceStatsSnapshot(roundId: Int): List<SourceStats> =
        if (cryptoStats.hasActivity(roundId)) listOf(cryptoStats.snapshot(roundId)) else emptyList()

    private fun isFresh(entry: com.example.stockdiary.common.BoundedTtlCache.Entry<CacheEntry>): Boolean =
        System.currentTimeMillis() - entry.timestamp < PRICE_CACHE_TTL_MS

    /**
     * 价格缓存超过上限时淘汰最旧条目，防止进程内无限增长。
     * 先清一遍已过 TTL 的条目（新鲜度优先），还不够再按写入时间淘汰最旧的——
     * 刷新窗口内刚写入的条目时间戳最新，不会被误删（不会在同步进行中丢热点键）。
     * 淘汰算法本身在 [com.example.stockdiary.common.BoundedTtlCache.trim]，与其它链路共用。
     */
    private fun trimPriceCacheIfNeeded() {
        priceCache.trim(System.currentTimeMillis() - PRICE_CACHE_TTL_MS)
    }

    suspend fun getPrice(
        code: String,
        type: AssetType,
        forceRefresh: Boolean = false,
        /**
         * 批量预取回填的现成价格。非 null 时直接返回它，**完全跳过**门面 60s 缓存与下游取价，
         * 用于刷新编排器把一批 STOCK/场内基金价格一次性批量取回后，逐标的不再重复发请求
         * （见 [AssetSyncManager]）。这是 P3 批量取价的关键短路点。
         */
        batchResult: AssetPrice? = null,
        /**
         * 本次同步开始时一次性算好的网络可用性。传入后 [StockDataManager]
         * 不再每个标的都去问 ConnectivityManager（O(n) 冗余系统调用，P4）。
         * 为 null 时回落到原行为（实时读取）。
         *
         * 数据源顺序是全自动的（妙想Skill(配置了Key才参与) > 新浪 > 腾讯，失败由数据源级
         * 熔断器自动降级），没有任何用户偏好参数——「我的 → 行情数据源」设置已去除。
         */
        networkAvailable: Boolean? = null
    ): Result<AssetPrice> = withContext(Dispatchers.IO) {
        val cacheKey = "${type.name}_$code"

        // 批量回填优先：刷新编排器已经把这只标的的价取回来了，直接返回，绝不重复打网络
        if (batchResult != null) return@withContext Result.success(batchResult)

        if (!forceRefresh) {
            val cached = priceCache.get(cacheKey)
            if (cached != null && isFresh(cached)) {
                return@withContext Result.success(cached.value.price)
            }
        }

        // 如果已有相同请求正在进行，直接 await 其完成，避免自旋等待。
        // 他域取消不算自己取消：持有者协程被取消时 finally 会 cancel 掉 deferred，
        // 等待方的 await 随之抛 CancellationException；原样重抛会把另一个作用域
        // （手动刷新 / 后台 Worker）的这轮取价无故截断。见 [awaitPendingOrNull]。
        pendingRequests[cacheKey]?.let { pending ->
            awaitPendingOrNull(pending)?.let { return@withContext it }
        }

        val deferred = CompletableDeferred<Result<AssetPrice>>()
        val existing = pendingRequests.putIfAbsent(cacheKey, deferred)
        if (existing != null) {
            awaitPendingOrNull(existing)?.let { return@withContext it }
            // 复用被持有者取消：自己接手取价。这份 deferred 没有注册进 map
            // （putIfAbsent 返回了别人），只在下面 finally 收尾，不会影响其它调用方。
        }

        try {
            val result: Result<AssetPrice> = when (type) {
                AssetType.STOCK -> getStockData(code, forceRefresh, networkAvailable)
                AssetType.FUND -> getFundPrice(code, forceRefresh).map { AssetPrice.Fund(it) }
                AssetType.CRYPTO -> getCryptoPrice(code, forceRefresh = forceRefresh).map { AssetPrice.Crypto(it) }
                else -> Result.failure(Exception("不支持的资产类型: $type"))
            }

            val lineageRoundId = currentCoroutineContext()[RoundSourceFailureScope.Key]?.roundId ?: 0
            result.onSuccess { price ->
                val entryTimestamp = System.currentTimeMillis()
                // 域默认值：STOCK→新浪、FUND→东方财富、CRYPTO→币安（见 CacheEntry）
                val sourceId = when (type) {
                    AssetType.STOCK -> SourceIds.SINA
                    AssetType.FUND -> SourceIds.EASTMONEY_FUND
                    AssetType.CRYPTO -> SourceIds.BINANCE
                    else -> SourceIds.SINA
                }
                priceCache.put(
                    cacheKey,
                    CacheEntry(
                        price = price,
                        timestamp = entryTimestamp,
                        asOf = entryTimestamp
                    ),
                    entryTimestamp
                )
                trimPriceCacheIfNeeded()
                // G5 血缘：仅 FUND/CRYPTO 在此上报（STOCK 已在 StockDataManager 落 PriceCacheManager
                // 处上报，避免同一笔股价被重复记录）。
                // 基金命中 Room/持久化缓存才算 ROOM_FUND_NAV；实时抓取或内存缓存都是 IN_MEMORY。
                if (type == AssetType.FUND || type == AssetType.CRYPTO) {
                    val origin = if (type == AssetType.FUND &&
                        (price as? AssetPrice.Fund)?.data?.isFromCache == true
                    ) {
                        LineageOrigin.ROOM_FUND_NAV
                    } else {
                        LineageOrigin.IN_MEMORY
                    }
                    PriceLineageRecorder.report(
                        code,
                        PriceLineage(
                            code = code,
                            sourceId = sourceId,
                            origin = origin,
                            asOf = entryTimestamp,
                            fetchedAt = entryTimestamp,
                            roundId = lineageRoundId
                        )
                    )
                }
            }

            deferred.complete(result)
            result
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val failure = Result.failure<AssetPrice>(e)
            deferred.complete(failure)
            failure
        } finally {
            // 必须按「是不是自己」删除：无条件的 pendingRequests.remove(cacheKey)
            // 会在并发下误删别人刚放进去的 deferred（例如期间被 clearCache 清过一次），
            // 去重失效、同一标的重复打网络。
            pendingRequests.remove(cacheKey, deferred)
            // 走到这里只剩两条路：上面的 catch 抛了 CancellationException，
            // 或 try 里抛了 Error。deferred 是没有父 Job 的独立 CompletableDeferred，
            // 不会随本协程取消 —— 不显式收尾，其它作用域里 await() 它的协程会永久挂起。
            if (!deferred.isCompleted) {
                deferred.cancel()
            }
        }
    }
    
    /**
     * await 一个「别人的在飞请求」，并把他域取消与自身取消区分开。
     *
     * 持有者协程被取消时 finally 会 `deferred.cancel()`，等待方的 `await()` 随之抛
     * [CancellationException]。若原样重抛，会把**另一个**作用域（手动刷新 / 后台 Worker）
     * 的整轮取价无故截断——它并没有被要求取消。
     *
     * 因此只在「本协程确实不活跃」时才重抛；否则返回 null，表示这条复用作废、
     * 调用方自己接手取价（宁可多打一次网络，也不要静默失败或挂死）。
     */
    private suspend fun awaitPendingOrNull(
        deferred: CompletableDeferred<Result<AssetPrice>>
    ): Result<AssetPrice>? = try {
        deferred.await()
    } catch (e: CancellationException) {
        if (!currentCoroutineContext().isActive) throw e
        null
    }

    /**
     * 股票行情：委托 [StockDataManager]（多源容错策略实现）。
     *
     * 门面的 60s TTL 与单飞在 [getPrice] 里已经先生效，能走到这里意味着
     * 确实需要新鲜数据；[StockDataManager] 内部的三级缓存与熔断行为不变。
     * forceRefresh 一并透传——调用方显式要求刷新时，策略层的缓存也要让路。
     */
    private suspend fun getStockData(
        code: String,
        forceRefresh: Boolean,
        networkAvailable: Boolean? = null
    ): Result<AssetPrice> {
        val manager = stockDataManager
            ?: return Result.failure(IllegalStateException("行情门面未初始化（UnifiedPriceService.init 未调用）"))
        // StockDataManager 用 common.Result，门面对外是 kotlin.Result，这里做转换
        return when (val result = manager.getStockData(code, forceRefresh, networkAvailable)) {
            is com.example.stockdiary.common.Result.Success -> Result.success(AssetPrice.Stock(result.data))
            is com.example.stockdiary.common.Result.Error -> Result.failure(result.exception)
            is com.example.stockdiary.common.Result.Loading -> Result.failure(IllegalStateException("行情结果尚未加载完成"))
        }
    }

    /**
     * 批量预取 STOCK/场内基金行情（走新浪批量接口，N 个代码 ≈ ⌈N/20⌉ 次请求）。
     *
     * 刷新编排器在逐标的扇出**之前**调用一次：结果会双写本门面的 60s 缓存
     * （[priceCache]）与下层 StockDataManager / PriceCacheManager，使得随后每个标的的
     * [getPrice] 命中 [batchResult] 短路或 60s 缓存，**完全不再逐标的打网络**。
     *
     * @return `kotlin.Result` 包着的 `code -> AssetPrice.Stock` 映射（仅含成功取回的代码）。
     *   网络不可用或代码为空时返回空 map；底层批量失败时也返回空 map——
     *   调用方据此让逐标的 [getPrice] 走原有多源兜底，绝不因批量失败而放大请求量。
     */
    suspend fun prewarmStockPrices(
        codes: List<String>,
        forceRefresh: Boolean,
        networkAvailable: Boolean,
        /**
         * 本轮同步的时间预算截止点（epoch ms，默认 [Long.MAX_VALUE] 表示不限）。
         *
         * 批量预取发生在逐标的扇出**之前**、看门狗启动**之前**（见 AssetSyncManager），
         * 从前这里没有任何预算口径：只要调用方已经拖到预算边缘，这一批仍会照发，
         * 单次请求最长吃满 `callTimeout`（20s），把整轮推过 `SyncBudget` 记录的
         * 「~83 秒被系统 LMK 静默击毙」那条线。超预算时直接返回空 map，让逐标的
         * 走多源兜底（正确性不丢），而不是硬发一批必然超时的请求。
         */
        deadlineMs: Long = Long.MAX_VALUE
    ): kotlin.Result<Map<String, AssetPrice>> = withContext(Dispatchers.IO) {
        if (!networkAvailable || codes.isEmpty()) return@withContext Result.success(emptyMap())
        if (System.currentTimeMillis() >= deadlineMs) {
            AppLogger.w("批量预取 STOCK 已达时间预算，跳过本次预取（回落逐标的/下一轮）", "UnifiedPriceService")
            return@withContext Result.success(emptyMap())
        }
        val manager = stockDataManager
            ?: return@withContext Result.failure(
                IllegalStateException("行情门面未初始化（UnifiedPriceService.init 未调用）")
            )
        // 妙想用户 Key 后台加载完成后才读配置表，避免首次预取漏掉已配置的妙想源。
        EastmoneySkillApi.awaitUserApiKeyLoaded()
        // 批量源由配置表算出（第一个「已配置且支持批量」的源），不在调用点写死新浪。
        val batchSource = PriceSourceCatalog.preferredBatchStockSource()
            ?: return@withContext Result.success(emptyMap())
        if (batchSource.apiName != ApiManager.API_SINA) {
            // 当前只有新浪有真正的批量端点；其它源不把「一批」退化成 N 次单标的请求。
            return@withContext Result.success(emptyMap())
        }
        when (val result = manager.getBatchStockDataThroughSina(codes, forceRefresh)) {
            is com.example.stockdiary.common.Result.Success -> {
                val priceMap = result.data.mapValues { (_, stockData) -> AssetPrice.Stock(stockData) }
                // 写门面 60s 缓存：即便 batchResult 短路没兜住，逐标的 getPrice 也能命中这里
                priceMap.forEach { (code, price) ->
                    val entryTimestamp = System.currentTimeMillis()
                    priceCache.put(
                        "${AssetType.STOCK.name}_$code",
                        CacheEntry(
                            price = price,
                            timestamp = entryTimestamp,
                            asOf = entryTimestamp
                        ),
                        entryTimestamp
                    )
                }
                Result.success(priceMap)
            }
            is com.example.stockdiary.common.Result.Error -> Result.failure(result.exception)
            is com.example.stockdiary.common.Result.Loading ->
                Result.failure(IllegalStateException("行情结果尚未加载完成"))
        }
    }

    /**
     * 加密货币批量行情的单片符号数上限。
     *
     * 币安批量端点 `GET /ticker/24hr?symbols=["A","B",...]` 一次可取上百个交易对，
     * 但 URL 不能无限长（过长会被中间节点拒 / HTTP 414）。取 60：真实组合 129 个加密标的
     * → 2~3 次请求；即便上千标的也是十几次，远比逐标的划算。
     */
    internal const val CRYPTO_BATCH_SYMBOLS = 60

    /**
     * 整片失败时的**切小重试**子片大小。
     *
     * 有两类整片失败值得切一层（见 [prewarmCryptoPrices] 的分支）：
     *
     * 1. **400 非法符号**：币安对「含任一非法 symbol」的整批直接 400——于是用户组合里
     *    长期存在的填错 symbol（LDSHIB2 / LD1MBBDOGE…）会让它所在的整片（最多 60 个）
     *    **每轮**都被打回逐标的，批量预取的收益被长期吃掉一块。
     * 2. **片太大导致的超时**：`/ticker/24hr` 的响应体随 symbols 数量线性膨胀，60 个交易对
     *    要算 60 份 24 小时统计；真机 12-13 12:15 一轮三片（60/60/25）里两个 60 片各
     *    timeout 20s、25 片正常返回——病根是片大，不是主机不可达。不切小就要回落
     *    60 次逐标的请求，比 6 个子片贵得多。
     *
     * 故按本常量切成子片重试**一层**：把「一个坏码 / 一整片超时拖累 60 个」降级成
     * 「只拖累它所在子片（最多 10 个）」。取 10 是请求数与连带损失的折中——
     * 再小（如 1）请求数会退回逐标的数量级，失去批量意义。
     *
     * ⚠️ 只切**一层**、不递归：子片再失败就直接回落逐标的（见 [prewarmCryptoPrices]）。
     */
    internal const val CRYPTO_BATCH_RETRY_SYMBOLS = 10

    /**
     * 切小后的子片仍 400（或初始片 ≤10 直接 400）时，逐交易对隔离坏符号的**额外请求上限**。
     *
     * 币安 400 只回 `-1121 Invalid symbol.`，不告诉是哪一个 symbol；若止步于「整片回落逐标的」，
     * 一个坏码会把同子片其余 9 个合法标的也拖去逐只请求（诊断包：SHIB2USDT / SPYUSDT 混进
     * 批量导致整片 400、只能逐标的回落）。这里逐对拆成单符号批量请求，把坏码精确找出并拉黑，
     * 同子片合法标的仍从预取拿价；全坏时用本上限硬收敛请求数，不会退化成 60 次递归探测。
     */
    internal const val CRYPTO_BATCH_ISOLATION_MAX_PROBES = 12

    /**
     * 整片超时切小重试的**本地剩余预算闸门**（毫秒）：剩余预算 ≥ 本值才值得切小，否则直接回落逐标的。
     *
     * 为什么不用 [Timeouts.CALL_MS]：CALL_MS 是「单次网络调用的最长等待」——2027-01-02 起
     * 它被上调到 35s，作为 30s 请求硬截止之后的最终保险；而这里要的是「剩余时间预算还够不够
     * **赌一把**切小重试」的语义，两者只是数值上相近、含义完全不同。若直接引用 CALL_MS，
     * 它随硬截止一起上调后会超过 30s 的轮预算颗粒度，闸门条件恒假，「币安整片超时 → 切小
     * 救回」的路径就**永久死亡**（2027-01-02 出包复查坐实的回归）。故钉独立常量：60 片切成
     * 6 个子片后大概率秒级返回，剩余 20s 是充分余量；不足就不拿整轮预算去赌。
     */
    private const val CRYPTO_SPLIT_MIN_BUDGET_MS = 20_000L

    /**
     * 批量预取加密货币行情（走币安批量端点，N 个标的 ≈ ⌈N/[CRYPTO_BATCH_SYMBOLS]⌉ 次请求）。
     *
     * ## 为什么要有它
     *
     * 真机诊断（20261026_230142）：每轮同步为每个加密标的各发一次 `?symbol=XXXUSDT`，
     * 单轮约 **129 次**币安请求、全轮约 230 次；而稳态单请求仅 152ms，786 条样本里慢请求
     * 全是网络等待、无一例解析慢——瓶颈是**请求数 × 并发度 6**，不是解析。批量端点把
     * 129 次压到 2~3 次，是这个头号耗时源最直接的提速点。
     *
     * ## 与 [prewarmStockPrices] 同构
     *
     * 刷新编排器在逐标的扇出**之前**调用一次：结果双写本门面 60s 缓存（[priceCache]），
     * 并作为 `batchResult` 回填，使随后每个标的的 [getPrice] 命中
     * **第 108 行的 batchResult 短路**（该短路在 `when(type)` 之前，对 CRYPTO 同样生效），
     * 完全不再逐标的打网络。
     *
     * ## 归一化必须与 [getCryptoPrice] 完全一致
     *
     * 稳定币 → 1.0；LD 理财/锁仓 → [BinanceAPI.earnUnderlyingPair] 剥底层（底层是稳定币壳
     * 如 LDUSDT → 1.0）；底层再走 [BinanceAPI.cryptoSymbolCandidates] + [BinanceAPI.toUsdtPair]。
     * 结果一律按**原始 code** 建 map 与填 `CryptoData.code`（如 LDBNB，绝不能写成底层
     * BNBUSDT）——理由见 [getCryptoPrice] 里那段注释。
     *
     * ## 失败语义（照抄 [prewarmStockPrices]）：绝不放大请求量
     *
     * 某片失败 / 非 2xx / 解析为空时，该片对应的 code **不进 map**，让它们回落逐标的
     * [getCryptoPrice] 原路径；整体仍返回成功（partial 也算成功）。
     *
     * **切小重试一层**只给两类整片失败（其余一律直接回落，见 [CRYPTO_BATCH_RETRY_SYMBOLS]）：
     * - HTTP 400：币安对「含任一非法 symbol」的整批直接 400，用户组合里填错的 symbol
     *   （LDSHIB2 / LD1MBBDOGE…）长期存在，会让它所在的整片（最多 [CRYPTO_BATCH_SYMBOLS] 个）
     *   **每轮**都被打回逐标的、长期吃掉批量收益；
     * - **超时**（[isBatchTimeoutWorthSplitting]）：一片 60 个交易对的 24hr 统计本身就重，
     *   真机形态是「60 的两片 timeout 20s、25 的那片成功」。切小重试同时受两条闸门约束：
     *   剩余预算不足 [CRYPTO_SPLIT_MIN_BUDGET_MS]（20s，本地独立常量）时不切（不拿剩下的
     *   预算去赌；刻意不用 [Timeouts.CALL_MS]，原因见该常量的 KDoc），
     *   子片也超时时**立即收手**（主机真慢时不再把剩下 5 个子片各烧一次硬截止）。
     *
     * 5xx / 451 / 429 / 解析为空 / 非超时网络异常一律不重试——那是源或网络层面的问题，
     * 切小救不回来，重试只会把 1 次 20s 放大成 6 次 20s。
     *
     * ## 熔断口径（照抄 [getCryptoPrice]）：一次预取只记一次
     *
     * 451/403 → [FailureType.REGION_BLOCKED]；网络异常、429 限流、5xx 服务端异常 →
     * [FailureType.TRANSIENT]；**确有分片取到行情**才 [BinanceHostGate.onSuccess] 复位计数。
     * 400/解析失败既不喂失败、也不清零——否则一次机房 5xx 就把累计的瞬断计数洗白。
     * ⚠️ 一次预取**只调一次**熔断记账，绝不按片数、更不按片内标的数量重复记账——
     * 否则一次批量超时就把阈值（8）打满，整机误熔。
     *
     * 429/5xx 喂瞬断是为了打断回落风暴（P2-06）：整片 429 后对应 code 会回落逐只
     * [getCryptoPriceFromBinance]，逐只 429/5xx 同样逐次计入瞬断（阈值 8 不变），
     * 累计到阈值即熔断短路剩余标的，不再把 ~129 只全部各打一遍。
     *
     * @param forceRefresh false 时跳过门面 60s 缓存里仍新鲜的标的（它们本就会命中缓存，
     *   预取纯属浪费请求）；true 时全部回源。
     * @param client 取价用的客户端，默认全局 [NetworkClient.binanceClient]；仅单测注入假
     *   [okhttp3.Interceptor] 驱动不同 HTTP 语义（与 [getCryptoPrice] 同惯例）。
     * @param deadlineMs 本轮同步的时间预算截止点（epoch ms，默认 [Long.MAX_VALUE] 表示不限）。
     *   请求已统一走可取消硬截止（[awaitResponse]），协程取消会立即 `Call.cancel()`；
     *   本截止点仍作为片间的主动预算闸门，避免请求回归正常但总耗时仍把刷新预算吃光
     *   （见调用方 AssetSyncManager 的看门狗注释）。
     * @return `code -> AssetPrice.Crypto` 映射（仅含成功取回的代码）。
     */
    internal suspend fun prewarmCryptoPrices(
        codes: List<String>,
        forceRefresh: Boolean,
        client: OkHttpClient = NetworkClient.binanceClient,
        deadlineMs: Long = Long.MAX_VALUE
    ): Result<Map<String, AssetPrice>> = withContext(Dispatchers.IO) {
        if (codes.isEmpty()) return@withContext Result.success(emptyMap())

        // 一次预取只取一次轮次上下文：下面所有统计都记到同一轮，避免逐条查上下文
        val roundId = RoundSourceFailureScope.currentRoundId()

        val resultMap = LinkedHashMap<String, AssetPrice>()
        /** 原 code -> 要查的交易对（多个 code 可能归一到同一交易对，如 BTC 与 BTCUSDT） */
        val codeToPair = LinkedHashMap<String, String>()

        for (rawCode in codes.distinct()) {
            val code = rawCode.trim()
            if (code.isEmpty()) continue
            val codeNorm = code.uppercase()
            // 剥掉 #loan / #collateral 等库内后缀再查价：`#` 在 URL 里是 fragment 分隔符，
            // 带后缀的 code 拼进 ?symbol= 会被截断（见 BinanceAPI.cryptoPriceCode）。
            val priceCode = BinanceAPI.cryptoPriceCode(code)

            // 已知在币安现货无交易对的 code（逐只回落时已向币安确认过）：直接剔除，不进
            // 批量请求——否则会污染整片、导致整片 400 吃掉批量预取收益（见 [nonTradableCodes]）。
            if (priceCode in nonTradableCodes) {
                AppLogger.d("跳过已知不可交易标的 $code，不进批量行情请求", TAG)
                continue
            }

            // 代币化美股（SPY / SPYB / SPYBUSDT 这类）在币安现货没有交易对：
            // 放进批量会拖累整片 400（真机日志里 60 个交易对的批量请求反复 400）。
            // 这里只把它们剔出批量；逐只 getCryptoPrice 仍按原逻辑尝试并回退美股源，
            // 不改变 SPY 等标的的最终取价路径。
            if (tokenizedUsStockCode(priceCode) != null) {
                AppLogger.d("跳过代币化美股 $code，不进币安批量行情请求", TAG)
                continue
            }
            // 永续合约形态（如 SPYUSDT / COINUSDT）：基础 ticker 是代币化美股白名单，
            // 但现货没有这个交易对。不能像旧逻辑那样等整片 400 再逐只回落确认，批量前直接剔除。
            if (isTokenizedStockPerpPair(priceCode)) {
                AppLogger.d("跳过代币化美股永续形态 $code，不进币安批量行情请求", TAG)
                continue
            }

            // 稳定币锚定 1 美元：币安上没有自我交易对，查价必然空——直接按 1.0 计，不进批量请求
            // 稳定币识别统一走 BinanceAPI.isLikelyStablecoin（白名单 + 命名兜底），
            // 与导入路径口径一致——白名单外、命名疑似稳定币的币（如 NEWUSD/USDG）
            // 也能按 1.0 美元计，不再退化成裸码查价 → 查不到 → 市值 0。
            if (BinanceAPI.isLikelyStablecoin(priceCode)) {
                resultMap[code] = AssetPrice.Crypto(stableCoinData(codeNorm))
                continue
            }

            val candidates: List<String> = if (BinanceAPI.isEarnProduct(priceCode)) {
                val underlying = BinanceAPI.earnUnderlyingPair(priceCode)
                if (underlying == null) {
                    // 底层仍是稳定币壳（如 LDUSDT）：没有现货交易对，但锚定 1 美元，
                    // 与现货稳定币同口径按 1.0 计（否则存量 LDUSDT 市值恒为 0）
                    val stripped = priceCode.removePrefix("LD")
                    if (BinanceAPI.isLikelyStablecoin(stripped)) {
                        resultMap[code] = AssetPrice.Crypto(stableCoinData(codeNorm))
                    }
                    // 其余无底层的理财壳：不进 map，回落逐标的（那里会抛 NonTradableAssetException）
                    continue
                }
                BinanceAPI.cryptoSymbolCandidates(underlying)
            } else {
                BinanceAPI.cryptoSymbolCandidates(priceCode)
            }

            // 批量端点一次查多个 symbols，一个非法符号会拖累整片 400。所以批量前按候选顺序
            // 选第一个未被确认无效的交易对（主候选坏了可退到兜底候选，如 WBETH → WBETHUSDT）；
            // 全部候选都在黑名单里才跳过，本轮不进 map，回落逐标的 [getCryptoPrice]。
            val candidatePairs = candidates
                .mapNotNull { rawCandidate ->
                    BinanceAPI.toUsdtPair(rawCandidate).takeIf { it.isNotEmpty() }
                }
                .distinct()
            if (candidatePairs.isEmpty()) continue
            val pricedPair = candidatePairs.firstOrNull { it.uppercase() !in nonTradablePairs }
            if (pricedPair == null) {
                AppLogger.d("跳过已知无效交易对 ${candidatePairs.joinToString("/")}（$code），不进批量行情请求", TAG)
                continue
            }

            // 非强制刷新时跳过门面 60s 缓存里仍新鲜的标的：它们本就会命中缓存，
            // 预取纯属浪费请求（这批不进 map，逐标的 getPrice 走缓存返回同一个价）。
            if (!forceRefresh) {
                val cached = priceCache.get("${AssetType.CRYPTO.name}_$code")
                if (cached != null && isFresh(cached)) continue
            }
            codeToPair[code] = pricedPair
        }

        // 交易对去重：BTC 与 BTCUSDT 归一到同一个 BTCUSDT，只查一次
        val pairsToFetch = codeToPair.values.distinct()
        if (pairsToFetch.isEmpty()) {
            // 全是稳定币 / 不可交易 / 命中新鲜缓存：一次请求都不用发
            writeCryptoPricesToCache(resultMap, roundId)
            return@withContext Result.success(resultMap)
        }

        // 主机级熔断闸门：一次批量预取 = 一次主机探测（不按片、更不按标的重复记账）
        if (!BinanceHostGate.tryAcquireProbe(System.currentTimeMillis())) {
            // 只记降级事实、不增加失败计数：本轮压根没发请求，不该假装「源败了 N 次」
            cryptoStats.markDegraded(
                roundId,
                if (BinanceHostGate.isRegionBlocked()) {
                    "HTTP 451/403 地区封锁，主机熔断粘死，本轮未请求"
                } else {
                    "主机连续网络失败已熔断，本轮未请求"
                }
            )
            AppLogger.d("币安主机熔断中，跳过加密货币批量预取（回落逐标的）", TAG)
            writeCryptoPricesToCache(resultMap, roundId)
            return@withContext Result.success(resultMap)
        }

        var sawRegionBlocked = false
        var sawTransient = false
        /** 本轮是否真有片取到行情：全是 5xx/400/解析空时**不能**当成功去复位熔断计数 */
        var sawQuotes = false

        /**
         * 记一次片级失败。**只置标记、不直接调熔断器**——整轮结束时统一记一次
         * （见下方 when），保证「一次预取只记一次成败」的语义不被重试打破。
         */
        fun noteFailure(type: FailureType?) {
            when (type) {
                FailureType.REGION_BLOCKED -> sawRegionBlocked = true
                FailureType.TRANSIENT -> sawTransient = true
                null -> Unit // 400/解析失败：与 getCryptoPrice 同口径，不喂熔断器
            }
        }

        /**
         * 把一片的报价回填到 [resultMap]，只处理 [scope]（本次请求的交易对）内的 code。
         * 查不到报价的交易对（币安没返回）不进 map，回落逐标的。
         *
         * @return 本片实际回填的 code 数（供源统计记账；0 表示本片一个都没命中）
         */
        fun applyQuotes(quotes: Map<String, CryptoQuote>, scope: Set<String>): Int {
            var applied = 0
            for ((code, pair) in codeToPair) {
                val p = pair.uppercase()
                if (p !in scope) continue
                val quote = quotes[p] ?: continue
                resultMap[code] = AssetPrice.Crypto(quote.toCryptoData(code))
                applied++
            }
            return applied
        }

        /**
         * 批内已确认无效的单符号交易对：立即登记并持久化，下一轮发起批量前直接过滤，
         * 不必等逐只回落 [getCryptoPrice] 再次打到币安确认。只对「单符号片仍 400」调用——
         * 这类 400 的责任明确落到该交易对，不会误伤同片合法标的。
         */
        fun markBatchRejectedPair(pair: String) {
            val normalizedPair = pair.uppercase()
            val affectedCodes = codeToPair
                .filterValues { it.equals(normalizedPair, ignoreCase = true) }
                .keys
            if (affectedCodes.isEmpty()) {
                markNonTradable("", normalizedPair)
            } else {
                affectedCodes.forEach { code ->
                    markNonTradable(BinanceAPI.cryptoPriceCode(code), normalizedPair)
                }
            }
        }

        /** 片级失败原因归类（只用于统计展示，不参与熔断判定） */
        fun shardFailureReason(fetched: ShardFetch): String = when {
            fetched.failureType == FailureType.REGION_BLOCKED ->
                "HTTP ${fetched.httpCode ?: 451} 地区封锁"
            // 429 / 5xx 也带 TRANSIENT（P2-06 喂熔断闸），但统计展示保留各自的专用文案，
            // 所以这两类要排在通用 TRANSIENT 分支之前，避免「服务端异常」等字样丢失
            fetched.httpCode == 429 -> "HTTP 429 限流"
            fetched.httpCode != null && fetched.httpCode in 500..599 ->
                "HTTP ${fetched.httpCode} 服务端异常"
            fetched.failureType == FailureType.TRANSIENT ->
                fetched.httpCode?.let { "HTTP $it" } ?: "网络异常/超时"
            fetched.httpCode != null -> "HTTP ${fetched.httpCode}"
            else -> "响应解析为空"
        }

        val context = currentCoroutineContext()
        val batchStartedAt = System.currentTimeMillis()
        var shardsAttempted = 0
        var failedShards = 0
        var isolationProbesRemaining = CRYPTO_BATCH_ISOLATION_MAX_PROBES

        /**
         * 把 400 失败片里的交易对逐个用单符号批量请求隔离：合法的照常回填，
         * 单符号仍 400 的登记为该交易对无效（下一轮批量前直接过滤），并受
         * [CRYPTO_BATCH_ISOLATION_MAX_PROBES] / 时间预算 / 取消约束。
         * @return 本片回填的 code 数
         */
        suspend fun isolateRejectedSymbols(symbols: List<String>): Int {
            var applied = 0
            for ((index, pair) in symbols.withIndex()) {
                if (isolationProbesRemaining <= 0 ||
                    !context.isActive ||
                    System.currentTimeMillis() >= deadlineMs
                ) {
                    val pending = symbols.size - index
                    if (pending > 0) {
                        cryptoStats.recordSymbolFailure(roundId = roundId, count = pending)
                    }
                    break
                }
                isolationProbesRemaining--
                val probe = fetchCryptoTickerShard(listOf(pair), client)
                if (probe.quotes != null) {
                    sawQuotes = true
                    val probeApplied = applyQuotes(probe.quotes, setOf(pair.uppercase()))
                    applied += probeApplied
                    cryptoStats.recordSuccess(roundId = roundId, count = probeApplied)
                } else if (probe.httpCode == 400) {
                    markBatchRejectedPair(pair)
                    cryptoStats.recordSymbolFailure(roundId = roundId, count = 1)
                } else {
                    cryptoStats.recordSourceFailure(roundId, shardFailureReason(probe), 1)
                    noteFailure(probe.failureType)
                    if (probe.timedOut) {
                        val pending = symbols.size - index - 1
                        if (pending > 0) {
                            cryptoStats.recordSymbolFailure(roundId = roundId, count = pending)
                        }
                        break
                    }
                }
            }
            return applied
        }

        try {
            for (shard in pairsToFetch.chunked(CRYPTO_BATCH_SYMBOLS)) {
                // 取消 / 预算：请求本身可被硬截止与取消打断，这里仍在片与片之间主动收手，
                // 避免在已取消/超预算后继续发后续分片。
                // 这两种情况下**不做熔断记账**（不是主机不可达的证据），直接带着已取得的价返回。
                if (!context.isActive || System.currentTimeMillis() >= deadlineMs) {
                    if (context.isActive) {
                        AppLogger.w("加密货币批量预取已达时间预算，跳过剩余分片", TAG)
                    }
                    writeCryptoPricesToCache(resultMap, roundId)
                    return@withContext Result.success(resultMap)
                }

                shardsAttempted++
                var appliedFromShard = 0
                val fetched = fetchCryptoTickerShard(shard, client)
                if (fetched.quotes != null) {
                    sawQuotes = true
                    appliedFromShard = applyQuotes(fetched.quotes, shard.toHashSet())
                    cryptoStats.recordSuccess(roundId = roundId, count = appliedFromShard)
                    continue
                }

                // 整片失败。只有两类值得切小重试一层：
                // - **400（非法符号）**：币安对「含任一非法 symbol」的整批直接 400；
                // - **超时**（[isBatchTimeoutWorthSplitting]）：`/ticker/24hr` 的响应随 symbols
                //   数量线性膨胀，真机 12-13 12:15 三片 60/60/25 里两个 60 片各 timeout 20s、
                //   25 片正常——病根是片大而不是主机不可达，切小后大概率能拿到价。
                // 5xx/451/429/解析为空/非超时网络异常不重试：切小救不回来，只会放大请求量。
                //
                // 超时型的切小是**投机**的：剩余预算不足 [CRYPTO_SPLIT_MIN_BUDGET_MS]（20s，
                // 本地独立常量）时就干脆别切——拿整轮预算去赌会把同步推过时间预算线，直接回落
                // 逐标的——那里有逐标的的预算闸门兜着。刻意不用 [Timeouts.CALL_MS]：它已上调
                // 到 35s（> 30s 硬截止），引用它会让本闸门恒假、超时切小永久死亡。
                // 400 那种是确定性拆雷（坏码必然被隔离），不受此闸。
                val timeoutSplitAffordable =
                    System.currentTimeMillis() + CRYPTO_SPLIT_MIN_BUDGET_MS <= deadlineMs
                // 片本身已不大于子片大小（≤10）时再「切小」等于原样重发同一请求，白烧一次 400；
                // 直接走下方失败回落，由逐只路径确认无效符号并登记黑名单。
                val canSplit = shard.size > CRYPTO_BATCH_RETRY_SYMBOLS
                val splitReason = when {
                    fetched.httpCode == 400 && canSplit -> "整片 400（无效交易对），已切小重试"
                    fetched.timedOut && timeoutSplitAffordable && canSplit -> "整片超时，已切小重试"
                    else -> null
                }
                if (splitReason != null) {
                    AppLogger.w(
                        "加密货币批量行情${if (fetched.httpCode == 400) "整片 400" else "整片超时"}" +
                            "（${shard.size} 个交易对），" +
                            "按 $CRYPTO_BATCH_RETRY_SYMBOLS 个一片切小重试一次",
                        TAG
                    )
                    // 降级事实：整片 400 不是「源故障」而是片内混了无效交易对；整片超时是
                    // 「片太大」而不是主机不可达。两者都已在切小重试，如实留痕。
                    cryptoStats.markDegraded(roundId, splitReason)
                    for (subShard in shard.chunked(CRYPTO_BATCH_RETRY_SYMBOLS)) {
                        // 切小重试同样受取消与预算约束：一个超时片再切 6 个子片，
                        // 不拦的话单轮可再烧掉 6 × callTimeout
                        if (!context.isActive || System.currentTimeMillis() >= deadlineMs) break
                        val subFetched = fetchCryptoTickerShard(subShard, client)
                        if (subFetched.quotes != null) {
                            sawQuotes = true
                            val subApplied = applyQuotes(subFetched.quotes, subShard.toHashSet())
                            appliedFromShard += subApplied
                            cryptoStats.recordSuccess(roundId = roundId, count = subApplied)
                        } else {
                            // 子片仍失败：直接回落逐标的，**不再往下切**（只切一层，不递归）
                            if (subFetched.httpCode == 400) {
                                if (subShard.size == 1) {
                                    // 子片只剩 1 个交易对：它就是这个坏码，立刻拉黑进下一轮过滤
                                    cryptoStats.recordSymbolFailure(roundId = roundId, count = 1)
                                    markBatchRejectedPair(subShard[0])
                                } else {
                                    // 子片仍 400：逐对隔离，别让一个坏码拖垮同子片其余合法标的
                                    val isolatedApplied = isolateRejectedSymbols(subShard)
                                    appliedFromShard += isolatedApplied
                                }
                            } else {
                                cryptoStats.recordSourceFailure(
                                    roundId,
                                    shardFailureReason(subFetched),
                                    subShard.size
                                )
                            }
                            noteFailure(subFetched.failureType)
                            // 子片也超时 → 链路此刻慢到连 10 个交易对都答不完，
                            // 再切剩下 5 个子片只是把 20s × 5 烧光：立即收手，交回落逐标的的预算兜底。
                            if (subFetched.timedOut) break
                        }
                    }
                    // 切小重试后仍一个都没取到：这一片算最终失败
                    if (appliedFromShard == 0) failedShards++
                    continue
                }

                // 小片（≤10）整片 400 且不止一个交易对：逐对隔离，避免单个坏码拖垮整片
                if (fetched.httpCode == 400 && shard.size > 1) {
                    cryptoStats.markDegraded(roundId, "整片 400（无效交易对），已逐对隔离")
                    val isolatedApplied = isolateRejectedSymbols(shard)
                    if (isolatedApplied == 0) failedShards++
                    continue
                }

                // 非切小类的整片失败：对应 code 不进 map，回落逐标的，不重试
                failedShards++
                if (fetched.httpCode == 400) {
                    // 单符号片 400 是无效交易对（符号级），不是源故障；直接确认并拉黑
                    cryptoStats.recordSymbolFailure(roundId = roundId, count = 1)
                    markBatchRejectedPair(shard[0])
                } else {
                    cryptoStats.recordSourceFailure(roundId, shardFailureReason(fetched), shard.size)
                }
                noteFailure(fetched.failureType)
            }
        } finally {
            // 提前返回（预算 / 取消）也照常落到这里：耗时不因中途收手而丢失
            cryptoStats.addDuration(roundId, System.currentTimeMillis() - batchStartedAt)
            cryptoStats.setBatchShards(roundId, shardsAttempted, failedShards)
        }

        // 协程已取消（切后台等）：这一轮记账不算数，不喂熔断器，直接返回已采集的部分
        if (!context.isActive) {
            writeCryptoPricesToCache(resultMap, roundId)
            return@withContext Result.success(resultMap)
        }

        // 整轮只记一次成败：只要有任意一片真的取到行情就记成功——部分分片瞬时失败不代表
        // 主机不可用，若按最坏分片记失败会把累计瞬断计数越攒越高、误触熔断。
        // 只有**全片失败**时才看失败类型：地区封锁优先于瞬断（语义更重）。
        val now = System.currentTimeMillis()
        when {
            sawQuotes -> BinanceHostGate.onSuccess()
            sawRegionBlocked -> BinanceHostGate.onNetworkFailure(now, FailureType.REGION_BLOCKED)
            sawTransient -> BinanceHostGate.onNetworkFailure(now, FailureType.TRANSIENT)
            else -> Unit
        }

        // 熔断状态归类：把「451/403 粘死」与普通瞬断熔断分开写进降级原因，
        // 让提示能直接说清「是地区封锁还是网络抖动」，而不是只给一句源级失败。
        when {
            sawRegionBlocked && BinanceHostGate.isRegionBlocked() ->
                cryptoStats.markDegraded(roundId, "HTTP 451/403 地区封锁，主机已熔断粘死")
            sawRegionBlocked ->
                cryptoStats.markDegraded(roundId, "HTTP 451/403 地区封锁，主机熔断中")
            BinanceHostGate.isUnavailable() ->
                cryptoStats.markDegraded(roundId, "主机连续网络失败，已熔断")
        }

        writeCryptoPricesToCache(resultMap, roundId)
        AppLogger.i("加密货币批量预取 ${codes.distinct().size} 个代码，命中 ${resultMap.size} 个", TAG)
        Result.success(resultMap)
    }

    /** 稳定币 / LD 稳定币壳的 1.0 美元锚定行情（与 [getCryptoPrice] 同口径） */
    private fun stableCoinData(codeNorm: String): CryptoData =
        CryptoData(code = codeNorm, name = codeNorm, price = 1.0, change = null, changePercent = null)

    /**
     * 双写门面 60s 缓存：即便 batchResult 短路没兜住，逐标的 [getPrice] 也能命中这里。
     *
     * 同时**按 code 补血缘**：批量预取的结果走 `getPrice` 的 batchResult 短路，
     * 那条路径在 `when(type)` 之前就 return 了，不会经过 [getPrice] 里的
     * `PriceLineageRecorder.report` —— 这正是真机诊断里「146 个加密资产没有价格血缘」
     * 的原因（`价格血缘` 只剩新浪 12 + 东财基金 95）。这里预取的每个出口
     * （命中 / 预算截断 / 取消 / 主机熔断提前返回）都会经过本函数，是最省事的统一收口。
     *
     * @param roundId 本轮同步轮次；0 表示非同步路径（既有单测 / 前台单标的调用），
     *        此时不写血缘，避免把已结束轮次的记录覆盖成 0 号轮。
     */
    private fun writeCryptoPricesToCache(priceMap: Map<String, AssetPrice>, roundId: Int) {
        if (priceMap.isEmpty()) return
        val now = System.currentTimeMillis()
        priceMap.forEach { (code, price) ->
            priceCache.put(
                "${AssetType.CRYPTO.name}_$code",
                CacheEntry(
                    price = price,
                    timestamp = now,
                    asOf = now
                ),
                now
            )
            // 与 getPrice 成功路径同口径（来源币安、口径 IN_MEMORY、as-of 取抓取时刻）
            if (roundId != 0) {
                PriceLineageRecorder.report(
                    code,
                    PriceLineage(
                        code = code,
                        sourceId = SourceIds.BINANCE,
                        origin = LineageOrigin.IN_MEMORY,
                        asOf = now,
                        fetchedAt = now,
                        roundId = roundId
                    )
                )
            }
        }
        trimPriceCacheIfNeeded()
    }

    /** 单条批量行情的原始报价（解析中间态，最终按原始 code 组装成 [CryptoData]） */
    private data class CryptoQuote(
        val price: Double,
        val change: Double?,
        val changePercent: Double?,
        val high: Double?,
        val low: Double?,
        val volume: Long?
    ) {
        fun toCryptoData(code: String): CryptoData = CryptoData(
            code = code,
            name = code,
            price = price,
            change = change,
            changePercent = changePercent,
            high = high,
            low = low,
            volume = volume,
            timestamp = System.currentTimeMillis()
        )
    }

    /**
     * 单片批量请求的结果。
     *
     * @param quotes 解析出的 `交易对 -> 报价`；null = 本片失败，对应 code 应回落逐标的
     * @param failureType 失败时要喂给 [BinanceHostGate] 的类型；null = 不喂
     *   （400 / 解析为空：与 [getCryptoPrice] 同口径不记账；429 与 5xx 为
     *   [FailureType.TRANSIENT]，用于打断「整片失败 → 逐只回落」的限流风暴）
     * @param httpCode 失败时的 HTTP 状态码；null = 网络异常或解析为空。
     * @param timedOut 失败是**超时**收尾（不是连不上/解析为空）：这类整片失败值得切小重试
     *   （见 [isBatchTimeoutWorthSplitting] 与 [prewarmCryptoPrices]）。
     */
    private data class ShardFetch(
        val quotes: Map<String, CryptoQuote>?,
        val failureType: FailureType?,
        val httpCode: Int? = null,
        val timedOut: Boolean = false
    )

    /**
     * 发一次批量行情请求（`?symbols=["A","B",...]`）并解析。
     *
     * 失败一律通过 [ShardFetch] 返回，**不抛异常**：调用方据此让该片回落逐标的，
     * 而不是让整个预取失败。[CancellationException] 例外——协程取消必须向上传播。
     */
    private suspend fun fetchCryptoTickerShard(shard: List<String>, client: OkHttpClient): ShardFetch {
        val symbolsJson = shard.joinToString(",", prefix = "[", postfix = "]") { "\"${it.uppercase()}\"" }
        val url = "${APIEndpoints.Binance.MARKET_DATA_BASE_URL}/ticker/24hr?symbols=" +
            URLEncoder.encode(symbolsJson, "UTF-8")
        val request = Request.Builder()
            .url(url)
            .addHeader("User-Agent", APIEndpoints.Headers.USER_AGENT_BARE)
            .build()
        val startTime = System.currentTimeMillis()
        return try {
            client.newCall(request).awaitResponse(Timeouts.REQUEST_HARD_DEADLINE_MS).use { resp ->
                val duration = System.currentTimeMillis() - startTime
                // 高频成功流水：进 VERBOSE（独立 app.verbose.log），点上「耗时 / 片大小」便于复盘
                AppLogger.v(
                    "币安批量行情 status=${resp.code} shards=${shard.size} costMs=$duration",
                    TAG
                )
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    AppLogger.w(
                        "加密货币批量行情 HTTP ${resp.code}（${shard.size} 个交易对），本片回落逐标的",
                        TAG
                    )
                    // 451/403 = 地区封锁（主机可达但本用户用不了），走粘死小阈值；
                    // 429 限流与 5xx 服务端异常 = 主机级瞬断，喂 TRANSIENT 计入主机熔断
                    // （阈值 8 不变），连续异常时短路后续逐只回落，不再放大成请求风暴；
                    // 其它 4xx（如 400 参数/符号问题）不喂。
                    val type = when {
                        resp.code == 451 || resp.code == 403 -> FailureType.REGION_BLOCKED
                        resp.code == 429 || resp.code in 500..599 -> FailureType.TRANSIENT
                        else -> null
                    }
                    ShardFetch(null, type, resp.code)
                } else {
                    val quotes = parseBinanceTickerArray(body)
                    if (quotes.isEmpty()) {
                        AppLogger.w(
                            "加密货币批量行情解析为空（${shard.size} 个交易对），本片回落逐标的",
                            TAG
                        )
                        ShardFetch(null, null)
                    } else {
                        ShardFetch(quotes, null)
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.e("加密货币批量行情请求失败（${shard.size} 个交易对）", e, TAG)
            // 超时（callTimeout/read/connect 超时）单独标出来：这类整片失败值得切小重试，
            // 其余（连不上/域名解析不了）切小救不回来，直接回落逐标的。
            ShardFetch(null, FailureType.TRANSIENT, timedOut = isBatchTimeoutWorthSplitting(e))
        }
    }

    /**
     * 解析币安批量行情的 JSON 数组（`[{symbol,lastPrice,...}, ...]`）。
     *
     * 与单只路径的 [parseBinanceCrypto]（正则抠字段）不同：批量响应是数组、字段值多为
     * 字符串数字（`"67000.00000000"`），用 org.json 逐对象解析更稳，也避免正则跨对象串味。
     */
    private fun parseBinanceTickerArray(body: String): Map<String, CryptoQuote> {
        val out = LinkedHashMap<String, CryptoQuote>()
        return try {
            val arr = JSONArray(body)
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val symbol = obj.optString("symbol", "").uppercase()
                if (symbol.isEmpty()) continue
                val price = obj.optDouble("lastPrice", Double.NaN)
                // 与其它行情源同口径：非有限值 / 0 / 负价一律丢弃，绝不写进缓存与资产表
                if (!price.isFinite() || price <= 0.0) continue
                out[symbol] = CryptoQuote(
                    price = price,
                    change = obj.optDoubleOrNull("priceChange"),
                    changePercent = obj.optDoubleOrNull("priceChangePercent"),
                    high = obj.optDoubleOrNull("highPrice"),
                    low = obj.optDoubleOrNull("lowPrice"),
                    volume = obj.optDoubleOrNull("volume")?.toLong()
                )
            }
            out
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.e("解析加密货币批量行情失败", e, TAG)
            emptyMap()
        }
    }

    /** 取可空 double：字段缺失 / 显式 null / 非数字时返回 null（与单只路径的 null 语义对齐） */
    private fun JSONObject.optDoubleOrNull(key: String): Double? =
        if (has(key) && !isNull(key)) optDouble(key, Double.NaN).takeIf { !it.isNaN() } else null

    private suspend fun getFundPrice(code: String, forceRefresh: Boolean): Result<FundData> = withContext(Dispatchers.IO) {
        try {
            // 走带缓存的版本：原来直接调 getFundInfo 会绕过 FundAPI 的 5 分钟缓存，
            // 每次同步都重新打天天基金接口，既慢又容易被限流。
            val result = FundAPI.getFundInfoWithCache(code, forceRefresh)
            val fundInfo = result.getOrNull()
            if (fundInfo != null && fundInfo.name.isNotEmpty()) {
                val fundData = FundData(
                    code = fundInfo.code.ifEmpty { code },
                    name = fundInfo.name,
                    price = fundInfo.price,
                    change = fundInfo.changePercent?.let { fundInfo.price * it / 100.0 },
                    changePercent = fundInfo.changePercent,
                    netWorth = fundInfo.netWorth,
                    netWorthDate = fundInfo.date,
                    millionCopiesIncome = fundInfo.millionCopiesIncome,
                    isStale = fundInfo.isStale,
                    isFromCache = fundInfo.isFromCache
                )
                Result.success(fundData)
            } else {
                Result.failure(Exception("未找到基金数据"))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // 单只基金取不到是「本轮降级、下次自愈」，按 WARN 记（ERROR 只留给需人介入）
            AppLogger.w("获取基金价格失败: $code | ${e.message}", e, TAG)
            Result.failure(e)
        }
    }
    
    /**
     * 币安代币化美股的白名单（只放**币安发行过**的美股/美股 ETF ticker）。
     *
     * ## 为什么是显式清单而不是「1~5 字母就当美股」
     *
     * 用户的 SPY 是「币安买的代币化标普500 ETF」，库里类型仍是 CRYPTO、账户仍是币安：
     * 这两项都不能动（持仓分组 / 市值口径全依赖它们）。可用的入参却只有 `code` 一个字符串，
     * 没有账户上下文。纯字母 1~5 位的口径会误伤 BTC / ETH / LINK / APE 等大量真加密资产——
     * 它们币安取价失败时若也去打一次新浪美股，纯属多一次请求，还可能撞上一个同名的美股代码
     * 把价格错安上去。所以选**最小可靠口径**：只认这里列出的 ticker；bStocks 上新时往这里加。
     *
     * 币安代币化持仓的规范形态只有三种：`SPY`、`SPYB`（壳层 B 后缀）、`SPYBUSDT`
     * （B 壳层 + 补报价币）。**不接受 `SPYUSDT` 这种无 B 的裸 ticker + USDT 形态**：
     * 那是 U 本位永续合约的命名（如 `COINUSDT` 是 Coinbase 永续、不是代币化股票），
     * 一旦接受就会被剥成 `COIN` 命中白名单，把永续合约的价格静默换成美股正股价，
     * 而落库 symbol / 缓存 key / 血缘仍写着 `COINUSDT`，用户无从分辨。
     */
    private val BINANCE_TOKENIZED_US_TICKERS = setOf(
        "SPY", "QQQ", "AAPL", "TSLA", "NVDA", "MSFT", "AMZN", "GOOGL", "META", "COIN", "AMD", "NFLX"
    )

    /**
     * 把币安代币化持仓代码归一成美股 ticker，非白名单返回 null。
     *
     * 只做代码形态判定，不碰账户/分组/落库 symbol；返回的是**美股行情链路**要用的代码
     * （`usSPY` 这种内部规范形态），调用方拿它走 [getStockData]。
     *
     * 形态判定严格按 [BINANCE_TOKENIZED_US_TICKERS] 的三种规范形态，防止永续合约
     * （`XXXUSDT`）被误判为代币化股票：
     * - `SPY`      → 直接命中白名单；
     * - `SPYB`     → 剥尾部 B 后命中；
     * - `SPYBUSDT` → 先剥 USDT 得到 `SPYB`，再剥 B 后命中；
     * - `SPYUSDT`  → 剥 USDT 得到 `SPY` 直接命中，**这是永续合约形态，必须拒绝**。
     * 因此剥 USDT 后若仍是白名单裸 ticker（没有 B 壳层），一律返回 null。
     */
    /**
     * 判断代码是否是「币安代币化美股白名单基础 ticker + USDT」的永续/无效现货形态
     * （如 `SPYUSDT`、`COINUSDT`）。这类代码在币安现货没有交易对，发进批量会拖累整片 400；
     * 批量前直接剔除，逐只路径仍按既有逻辑尝试并回落美股源。
     */
    private fun isTokenizedStockPerpPair(priceCode: String): Boolean {
        if (!priceCode.endsWith("USDT")) return false
        val base = priceCode.removeSuffix("USDT")
        return base in BINANCE_TOKENIZED_US_TICKERS
    }

    internal fun tokenizedUsStockCode(code: String): String? {
        val normalized = BinanceAPI.cryptoPriceCode(code).uppercase()
        val ticker = if (normalized.endsWith("USDT")) {
            // 带 USDT 的形态必须先有 B 壳层才可能是代币化股票；无 B 的直接拒绝（永续合约）
            val withoutQuote = normalized.removeSuffix("USDT")
            if (withoutQuote.length <= 1 || !withoutQuote.endsWith("B")) return null
            withoutQuote.dropLast(1)
        } else {
            normalized
        }
        // 无 USDT 的形态：裸 ticker 直接命中，或 `SPYB` 剥 B 后命中
        val finalTicker = if (ticker in BINANCE_TOKENIZED_US_TICKERS) {
            ticker
        } else if (ticker.length > 1 && ticker.endsWith("B") && ticker.dropLast(1) in BINANCE_TOKENIZED_US_TICKERS) {
            ticker.dropLast(1)
        } else {
            return null
        }
        return StockCodeManager.toUsSymbol(finalTicker)
    }

    /**
     * 取加密货币最新价：币安源优先；**仅币安明确回「没有这个交易对」时**，
     * 代币化美股回退到美股行情源。
     *
     * 回退放在门面这一层，延续「能不能取价只此一处判定」的约定（同步侧不复制第二份口径）。
     * 币安成功时直接返回，不产生任何额外美股请求；非白名单资产（BTC / 1INCH / LD 理财壳…）
     * 失败时也不回退，行为与改动前完全一致。
     *
     * ## 只有「无此交易对」能触发回退
     *
     * 币安回 400 `-1121 Invalid symbol` 才是「这个代码在现货没有市场」的确定性证据
     * （见 [NonTradableAssetException.invalidSymbol]）。网络失败、超时、451/403 地区封锁、
     * 429 限流、5xx 都只是「这次没取到」：此时回退美股源会把一段网络故障静默伪装成成功，
     * 同步侧因此清掉旧价上的「上次更新未成功」标记，用户完全看不到币安已经连不上。
     * 这些情况原样返回失败，由同步侧保留旧价并继续标记失败。
     *
     * 回退成功返回 `Result.success`，**不**记任何加密源失败计数；失败统计只走原有的
     * 批量/同步链路，门面不新增第二份记账。
     *
     * ## 双源都失败时返回的是「普通失败」，不是 [NonTradableAssetException]
     *
     * 币安 `-1121` + 美股源也取不到价：这是「这次没取到」，不是「本就无可交易行情」。
     * 若把币安的 `NonTradableAssetException` 原样抛出去，同步侧会记成**跳过**
     * （`AssetSyncManager` 的 `isNonTradable` 分支），既不计失败、卡片也不会变红，
     * 用户看到的是「一切正常」而价格其实已经停在旧值上。所以这条分支返回普通
     * [IOException]，让它走正常失败记账。
     *
     * 回退拿到的仍是**美元价**（新浪/腾讯 usSPY 口径），这里不自作主张乘汇率——
     * 人民币换算由后续市值计算统一处理，避免汇率在两处各乘一次。
     */
    internal suspend fun getCryptoPrice(
        code: String,
        client: OkHttpClient = NetworkClient.binanceClient,
        /**
         * 是否绕过缓存强制重抓。**必须一路透传到回退分支**：
         *
         * 从前这里没有这个参数，回退写死 `getStockData(usCode, forceRefresh = false)`，
         * 而 [com.example.stockdiary.data.price.PriceCacheManager] 在 15:00 之后按
         * `STOCK_AFTER_CLOSE_TTL_MS`（MAX）把「今天取到的那个价」锁到次日 —— 美股 21:30
         * 才开盘，用户晚上点刷新时回退拿到的仍是下午锁住的旧价，表现为「只有代币化美股不动」。
         * 默认 false 保持既有调用方行为不变。
         */
        forceRefresh: Boolean = false
    ): Result<CryptoData> = withContext(Dispatchers.IO) {
        val binanceResult = getCryptoPriceFromBinance(code, client)
        if (binanceResult.isSuccess) return@withContext binanceResult

        // 只有「币安明确无此交易对」才允许回退；网络/地区封锁/限流/5xx 一律按失败返回
        val binanceFailure = binanceResult.exceptionOrNull()
        if (!NonTradableAssetException.isInvalidSymbol(binanceFailure)) {
            return@withContext binanceResult
        }

        val usCode = tokenizedUsStockCode(code)
            ?: return@withContext binanceResult
        AppLogger.w(
            "币安代币化美股 $code 取价失败（${binanceResult.exceptionOrNull()?.message}），回退美股源 $usCode",
            TAG
        )
        // forceRefresh 必须透传：写死 false 会在 15:00 后命中 PriceCacheManager 的收盘锚
        // （STOCK_AFTER_CLOSE_TTL_MS = MAX），美股 21:30 开盘后手动刷新也只能拿到下午锁住的旧价。
        val stockResult = getStockData(usCode, forceRefresh)
        val stock = (stockResult.getOrNull() as? AssetPrice.Stock)?.data
        if (stock == null || stock.price <= 0.0) {
            val stockFailure = stockResult.exceptionOrNull()?.message ?: "美股源无有效价格"
            AppLogger.w(
                "币安代币化美股 $code 与美股源 $usCode 双双失败（美股源：$stockFailure），本次取价记失败",
                TAG
            )
            // 不能原样返回 binanceResult：它是 NonTradableAssetException(invalidSymbol=true)，
            // 同步侧会按「币安本就无可交易行情」记成**跳过**（AssetSyncManager 的 isNonTradable
            // 分支），既不计失败、也不会让卡片显示「上次更新未成功」。
            // 双源都失败是「这次没取到」，必须走正常失败记账 → 这里换成普通 IO 失败。
            // 单源 invalid 且另一源成功的路径不受影响（上面就 return 成功结果了）。
            Result.failure(
                IOException("币安与美股源均未取到 $code 的价格（币安无此交易对，回退 $usCode 也失败：$stockFailure）")
            )
        } else {
            AppLogger.i("币安代币化美股 $code 回退美股源成功，美元价 ${stock.price}", TAG)
            Result.success(
                CryptoData(
                    // 落库 key 仍是原 symbol（SPY / SPYBUSDT），只换取价口径
                    code = code.uppercase().trim(),
                    name = stock.name,
                    price = stock.price,
                    change = stock.change,
                    changePercent = stock.changePercent,
                    high = stock.high,
                    low = stock.low,
                    volume = stock.volume,
                    amount = stock.amount,
                    timestamp = stock.timestamp
                )
            )
        }
    }

    /**
     * 取币安现货最新价（原 getCryptoPrice 实现）。
     *
     * ## 交易对映射（本项目踩过的坑，别再改回去）
     *
     * 库里存的 symbol 有两种形态：币安**导入**存的是 `BTCUSDT`（`baseAssetToSymbol` 转过），
     * **手动添加**的则是用户原样输入的 `BTC`。早期实现直接拿 `code.uppercase()` 拼 URL，
     * 于是手动添加的币永远拼出 `?symbol=BTC` —— 币安没有这个交易对，返回 400，
     * 症状是"手动加的加密货币永远取不到价，而导入的可以"。
     *
     * 现在统一走 [BinanceAPI.cryptoTradingPairFor]：它先判「自身就是报价币」再判
     * 「以报价币结尾」，两种形态都认，稳定币还能省掉一次注定为空的请求。
     *
     * ## 理财/锁仓（LD 前缀）按底层 1:1 计价
     *
     * `LD` 是 Simple Earn / Locked Staking 的持仓壳层标记，币安没有 `LDXXXUSDT`
     * 市场，直接拿它查价只会 400 或超时。但 LD 与底层资产 1:1 可赎回
     * （LDBNB 就是 1 个 BNB），所以剥掉 LD 用底层交易对查价（见
     * [BinanceAPI.earnUnderlyingPair]）——这些持仓导入时 purchasePrice = 0，
     * 不查价 totalValue 就恒为 0，总资产会少算整整一块。
     *
     * ## 错误提示
     *
     * 复用 [BinanceAccountAPI.binanceError]：币安按条款挡部分地区/IP（常返 451），
     * 早期这里只甩一句 `HTTP 451`，用户不知道该干嘛。同一套口径现在也告诉用户
     * "更换到允许地区的节点后重试"。
     */
    internal suspend fun getCryptoPriceFromBinance(
        code: String,
        /**
         * 取价用的 OkHttp 客户端。**默认走全局 [NetworkClient.binanceClient]**；
         * 仅单测会传入带假 [okhttp3.Interceptor] 的客户端来驱动不同 HTTP 语义
         * （2xx / 451 地区封锁 / 超时），避免真出网。生产调用一律用默认值。
         */
        client: OkHttpClient = NetworkClient.binanceClient
    ): Result<CryptoData> = withContext(Dispatchers.IO) {
        // 逐只补价与批量预取共用同一轮源统计：这里必须取当前轮次号
        val roundId = RoundSourceFailureScope.currentRoundId()
        val codeNorm = code.uppercase().trim()
        // 剥掉 #loan / #collateral 等库内后缀再查价：`#` 在 URL 里是 fragment 分隔符，
        // 带后缀的 code 拼进 ?symbol= 会被截断（USDT#loan 实际请求成 symbol=USDT → 恒 400）。
        // 落库 / 结果里的 code 仍用原始 codeNorm，只换查价口径。
        val priceCode = BinanceAPI.cryptoPriceCode(code)
        // 是否币安理财/锁仓（LD 前缀）产品：这类持仓的底层交易对若在币安现货根本没有
        // 可交易对（如 1MBBDOGE / SHIB2 这类币安理财持仓但无 USDT 现货盘），应归为
        // 「不可交易」（NonTradableAssetException，不计同步失败），而非网络/符号错误。
        val isLdProduct = BinanceAPI.isEarnProduct(priceCode)

        // 稳定币识别统一走 BinanceAPI.isLikelyStablecoin（白名单 + 命名兜底），
        // 与导入路径口径一致——白名单外、命名疑似稳定币的币（如 NEWUSD/USDG）
        // 也能按 1.0 美元计，不再退化成裸码查价 → 查不到 → 市值 0。
        if (BinanceAPI.isLikelyStablecoin(priceCode)) {
            AppLogger.d("稳定币 $code 按 1.0 美元计，跳过查价", TAG)
            return@withContext Result.success(
                CryptoData(code = codeNorm, name = codeNorm, price = 1.0, change = null, changePercent = null)
            )
        }

        // 已知在币安现货无交易对的 code（本轮同步逐只回落时已向币安确认过 400 无效符号）：
        // 直接判不可交易、不再发网络请求，也不进批量预取（否则每轮整片 400 吃掉批量收益）。
        if (priceCode in nonTradableCodes) {
            return@withContext Result.failure(
                NonTradableAssetException(
                    "$code 在币安现货无交易对（已知不可交易）",
                    invalidSymbol = true
                )
            )
        }

        // 候选交易对：先按既有映射算出（多数情况正确），再补一个「裸码 + USDT」兜底，
        // 解决 WBETH 这类 ticker 以报价币名结尾、被误判成已是交易对导致永远 400 的问题
        // （详见 [BinanceAPI.cryptoSymbolCandidates]）。LD 理财/锁仓走底层 1:1 计价，
        // 但底层本身也可能是 WBETH 这种「以报价币结尾」的码——所以锁仓分支同样套用
        // cryptoSymbolCandidates（而非裸 listOf），让 WBETH 类底层也能落到 WBETHUSDT 兜底。
        val candidates: List<String> = if (isLdProduct) {
            val underlying = BinanceAPI.earnUnderlyingPair(priceCode)
            if (underlying == null) {
                // 底层仍是稳定币壳（如 LDUSDT）：没有现货交易对，但锚定 1 美元，
                // 与现货稳定币同口径按 1.0 计，而不是当成「无行情」跳过——
                // 否则存量 LDUSDT 的 currentPrice 永远留着导入前的 0，市值恒为 0
                // （用户看到的「USDT 价格默认为 0」正是这个）。earnUnderlyingPair
                // 返回 null 当且仅当剥掉 LD 后底层是稳定币，所以这里判一次集合即可。
                val stripped = priceCode.removePrefix("LD")
                if (BinanceAPI.isLikelyStablecoin(stripped)) {
                    AppLogger.d("理财/锁仓稳定币 $code 按 1.0 美元计", TAG)
                    return@withContext Result.success(
                        CryptoData(code = codeNorm, name = codeNorm, price = 1.0, change = null, changePercent = null)
                    )
                }
                AppLogger.d("理财/锁仓产品 $code 无底层交易对，跳过查价", TAG)
                markNonTradable(priceCode)
                return@withContext Result.failure(
                    NonTradableAssetException("$code 是币安理财/锁仓产品，没有现货行情")
                )
            }
            AppLogger.d("理财/锁仓产品 $code 按底层 $underlying 1:1 计价", TAG)
            BinanceAPI.cryptoSymbolCandidates(underlying)
        } else {
            BinanceAPI.cryptoSymbolCandidates(priceCode)
        }

        if (candidates.isEmpty()) {
            AppLogger.d("无可用交易对（无法归一化的符号）：$code，跳过查价", TAG)
            markNonTradable(priceCode)
            return@withContext Result.failure(NonTradableAssetException("$code 没有可用的现货行情"))
        }

        // 所有候选交易对都已知无效（之前确认过 / 持久化跨进程保留）：直接判不可交易，
        // 不再为每个标的重复发一次必然 400 的单只请求（SPY / SHIB2 类日志刷屏的根因）。
        val candidatePairs = candidates.mapNotNull { raw ->
            BinanceAPI.toUsdtPair(raw).takeIf { it.isNotEmpty() }
        }
        if (candidatePairs.isNotEmpty() && candidatePairs.all { it.uppercase() in nonTradablePairs }) {
            AppLogger.d("$code 的候选交易对均已知无效（黑名单），跳过网络请求", TAG)
            markNonTradable(priceCode)
            return@withContext Result.failure(
                NonTradableAssetException(
                    if (isLdProduct) "$code 的底层资产在币安现货无交易对"
                    else "$code 在币安现货无交易对（已知无效交易对）",
                    invalidSymbol = true
                )
            )
        }

        // 主机级熔断闸门：币安连续网络级失败达阈值后，冷却期内直接短路、不发请求。
        // 主机压根连不上时，逐个标的各烧最多 20s 连接超时纯属浪费，且会计入
        // 同步失败数触发误导性通知（见 BinanceHostGate）。tryAcquireProbe 带副作用：
        // 冷却结束那一刻，竞争到的这一个请求会成为半开探测（只此一个，其余仍拒）。
        if (!BinanceHostGate.tryAcquireProbe(System.currentTimeMillis())) {
            return@withContext Result.failure(
                BinanceHostUnavailableException(
                    "币安接口连续失败，已暂停访问 ${BinanceHostGate.COOLDOWN_MS / 1000} 秒"
                )
            )
        }

        // 顺序尝试候选交易对：正常币首个候选即命中（零额外请求）；WBETH 这类首候选 400 时
        // 才落到「裸码 + USDT」兜底。仅 400（非法符号）重试，451/403/429/5xx 与网络异常不重试。
        var lastFailure: Throwable? = null
        for (rawPair in candidates) {
            val pricedPair = BinanceAPI.toUsdtPair(rawPair)
            if (pricedPair == null) {
                // 兜底裸码本身是个稳定币（理论上走不到，上面已拦截），按 1.0 计
                AppLogger.d("稳定币 $rawPair 按 1.0 美元计", TAG)
                return@withContext Result.success(
                    CryptoData(code = codeNorm, name = codeNorm, price = 1.0, change = null, changePercent = null)
                )
            }

            // 该候选对已知无效：跳过，继续尝试下一个候选（或落到循环后的统一判定）
            if (pricedPair.uppercase() in nonTradablePairs) {
                AppLogger.d("跳过已知无效交易对 $pricedPair（$code），不发单只请求", TAG)
                continue
            }

            // 公开行情走 data-api.binance.vision（不做地区封锁）；api.binance.com 在部分地区回 451，换 IP 无效。
            val url = "${APIEndpoints.Binance.MARKET_DATA_BASE_URL}/ticker/24hr?symbol=$pricedPair"

            try {
                val request = Request.Builder()
                    .url(url)
                    .addHeader("User-Agent", APIEndpoints.Headers.USER_AGENT_BARE)
                    .build()

                val startTime = System.currentTimeMillis()
                // 与币安其他客户端一致：同主机、同连接池（绝对 URL 下 BaseUrlInterceptor 直通）
                val response = client.newCall(request).awaitResponse(Timeouts.REQUEST_HARD_DEADLINE_MS)
                response.use {
                    val duration = System.currentTimeMillis() - startTime

                    // 同批量那条：成功流水进 VERBOSE，不占 app.log 的主线
                    AppLogger.v(
                        "币安行情 status=${it.code} pair=$rawPair costMs=$duration",
                        TAG
                    )

                    val body = it.body?.string() ?: return@withContext Result.failure(Exception("币安返回了空响应"))

                    if (!it.isSuccessful) {
                        // 451/403 = 地区封锁 / 访问被拒：主机可达但本用户用不了，等同「主机不可用」，
                        // 喂给熔断器使其 OPEN 短路后续请求，避免每个币都白打一次 451、还各计一次
                        // 同步失败（旧代码在 isSuccessful 检查前就调 onSuccess，把 451 探活当成功，
                        // 熔断一解除又被 451、循环空转——地区封锁用户每轮同步都被 451 刷屏）。
                        if (it.code == 451 || it.code == 403) {
                            // 地区封锁（451/403）喂 REGION_BLOCKED：据此熔断后即粘死，永久拒探测，
                            // 不再每轮空探一次 451（灭掉旧实现里「每 5 分钟空探、无限循环」的问题）。
                            BinanceHostGate.onNetworkFailure(System.currentTimeMillis(), FailureType.REGION_BLOCKED)
                            return@withContext Result.failure(BinanceAccountAPI.binanceError(body, it.code))
                        }
                        // 400 非法符号：候选还有下一个就试，否则判失败（主机其实可达，
                        // 按旧口径不喂熔断，价格本轮失败，详见上面 451 分支说明）。
                        if (it.code == 400 && rawPair != candidates.last()) {
                            AppLogger.d("币安 400 非法符号 $pricedPair，尝试下一个候选交易对", TAG)
                            lastFailure = BinanceAccountAPI.binanceError(body, it.code)
                            return@use
                        }
                        // 429 限流 / 5xx 服务端异常：与批量分片同口径记一次主机瞬断（阈值 8 不变）。
                        // 批量整片 429 后这里会被逐只回落调用：每只 429 都计数，达阈值即熔断短路，
                        // 剩余标的在 tryAcquireProbe 处直接失败，不再把整轮持仓全部打一遍。
                        if (it.code == 429 || it.code in 500..599) {
                            BinanceHostGate.onNetworkFailure(System.currentTimeMillis(), FailureType.TRANSIENT)
                        }
                        val err = BinanceAccountAPI.binanceError(body, it.code)
                        // 币安明确回 400「-1121 Invalid symbol」：这个代码在现货没有市场。
                        // - LD 理财/锁仓（如 LDSHIB2）：底层无盘，按不可交易，不计同步失败
                        // - 普通代码（如 SHIB2，用户从别的渠道抄来的旧码）：同样无盘可查；
                        //   登记黑名单后后续轮次不再每轮 400，也不再污染批量整片（见 [nonTradableCodes]）
                        // 注意 SHIB2 绝不映射成 SHIB：两者在持仓里是独立记录，映射会把总资产算重。
                        if (it.code == 400 && isInvalidSymbolError(err)) {
                            AppLogger.i(
                                "$code 在币安现货无交易对（无效符号），按不可交易处理",
                                TAG
                            )
                            markNonTradable(priceCode, pricedPair)
                            return@withContext Result.failure(
                                NonTradableAssetException(
                                    if (isLdProduct) "$code 的底层资产在币安现货无交易对"
                                    else "$code 在币安现货无交易对（无效符号）",
                                    invalidSymbol = true
                                )
                            )
                        }
                        return@withContext Result.failure(err)
                    }

                    if (!body.contains("lastPrice")) {
                        return@withContext Result.failure(Exception("响应格式错误"))
                    }

                    // 2xx：真正成功。复位熔断连续失败计数，并（若正处于半开探测）闭路。
                    // ⚠️ 必须在 isSuccessful 检查之后才调用——否则 451 会被当成成功、熔断永远
                    // 顶不上地区封锁，反而每轮被 451 刷屏（见上面的 451 分支说明）。
                    BinanceHostGate.onSuccess()

                    // 注意传的是原 code（如 LDBNB）而不是底层交易对：落库 key 必须是
                    // 原 symbol，价格才是底层币 1:1 的市价——不能把资产名/代码改成 BNBUSDT
                    val cryptoData = parseBinanceCrypto(code, body)

                    return@withContext if (cryptoData != null) {
                        // 逐标的补价与批量预取共用同一套源统计：分片失败后回落到这里拿到行情，
                        // 也必须记一次成功，否则健康面板会显示「有价、0 成功」。
                        cryptoStats.recordSuccess(roundId = roundId)
                        Result.success(cryptoData)
                    } else {
                        Result.failure(Exception("解析加密货币数据失败"))
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // 网络级失败（连不上 / 超时 / 域名解析失败 / IO 错误）喂给主机级熔断器：
                // 主机不可达时每轮同步会为每个加密货币各烧最多 20s，全计失败还触发
                // 「同步多次失败」通知；连续达阈值后冷却期内直接短路（见 BinanceHostGate）。
                // CancellationException 已在上面重抛，不会被误计成失败。
                // 网络异常对所有候选都一样，不再试后续候选。
                // 「我们自己放弃」不算主机不可达的证据，绝不喂熔断器。
                // 典型是切后台（MainActivity onStop 取消同步）：协程取消后请求立即被
                // Call.cancel() 收尾，不把这次取消记成主机不可达。
                // 这些失败若计入，一次切后台就能凑满阈值、把整个主机熔断 5 分钟——
                // 真机日志实锤：20:06:59 切后台 → 20:07:05 六个 35s 超时 → 触发熔断。
                val gaveUp = !currentCoroutineContext().isActive || isCancellationArtifact(e)
                if (!gaveUp && (e is ConnectException || e is SocketTimeoutException || e is UnknownHostException || e is IOException)) {
                    // 偶发网络级失败（连不上 / 超时 / 域名解析失败 / IO 错误）喂 TRANSIENT：
                    // 按标准三态累计 / 冷却 / 半开探测自愈，不粘死（地区封锁才粘死，见 451 分支）。
                    BinanceHostGate.onNetworkFailure(System.currentTimeMillis(), FailureType.TRANSIENT)
                }
                // 单只币取不到是「本轮降级、下次自愈」，按 WARN 记（ERROR 只留给需人介入）
                AppLogger.w("获取加密货币价格失败: $code | ${e.message}", e, TAG)
                // 连接类失败（连不上/超时/域名解析不了）换成一句人话：OkHttp 原始 message
                // 形如 "failed to connect to data-api.binance.vision/2001:… after 10000ms"，
                // 既看不懂又把设备 IP/端口抖给用户。币安国际站在部分网络/地区连不上是常态
                // （公开行情已改走 data-api.binance.vision 绕开地区封锁，这里兜的是镜像也不可达的极端情况）。
                val userFacing = if (e is ConnectException || e is SocketTimeoutException || e is UnknownHostException) {
                    Exception("连不上币安行情服务器，可能被网络或地区限制，请检查网络或代理后重试")
                } else {
                    e
                }
                return@withContext Result.failure(userFacing)
            }
        }

        // 所有候选都因 400 失败（如 SHIB2USDT → SHIB2USDTUSDT 这类无盘符号）。
        val finalError = lastFailure ?: Exception("所有候选交易对均查询失败: $code")
        // 全部候选都是「非法符号」(-1121)：币安现货确定没有这个代码的市场。
        // 统一归为不可交易（不计同步失败），登记后后续轮次不再重试，与上面的单候选分支同口径。
        if (lastFailure != null && (isInvalidSymbolError(finalError) || finalError is NonTradableAssetException)) {
            AppLogger.i("$code 的候选交易对均无效（无现货盘），按不可交易处理", TAG)
            markNonTradable(priceCode, candidatePairs.lastOrNull())
            Result.failure(
                NonTradableAssetException(
                    if (isLdProduct) "$code 的底层资产在币安现货无交易对"
                    else "$code 在币安现货无交易对（无效符号）",
                    invalidSymbol = true
                )
            )
        } else {
            Result.failure(finalError)
        }
    }
    
    private fun parseBinanceCrypto(code: String, response: String): CryptoData? {
        return try {
            val json = JSONObject(response)
            // 用 optString + toDoubleOrNull：字段缺失→null（与原正则解析语义一致），
            // 且能正确处理带引号/千分位的数字（原正则 [^",\}] 会把 "1,234.56" 截断成 "1"）。
            val price = json.optString("lastPrice", "").toDoubleOrNull() ?: return null
            // 非有限 / 0 / 负价视为无有效行情（同步侧不再校验价格，必须在这里拦住）
            if (!price.isFinite() || price <= 0.0) return null
            val change = json.optString("priceChange", "").toDoubleOrNull()?.takeIf { it.isFinite() }
            val changePercent = json.optString("priceChangePercent", "")
                .toDoubleOrNull()?.takeIf { it.isFinite() }
            val high = json.optString("highPrice", "").toDoubleOrNull()?.takeIf { it.isFinite() }
            val low = json.optString("lowPrice", "").toDoubleOrNull()?.takeIf { it.isFinite() }
            val volume = json.optString("volume", "").toDoubleOrNull()?.toLong()
            CryptoData(
                code = code,
                name = code,
                price = price,
                change = change,
                changePercent = changePercent,
                high = high,
                low = low,
                volume = volume,
                timestamp = System.currentTimeMillis()
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.e("解析加密货币数据失败", e, TAG)
            null
        }
    }

    /**
     * 测试专用：只清本门面的 60 秒缓存，不碰 FundAPI / CacheManager（它们在 JVM 单测里需要 Context）。
     *
     * 预取会把结果双写进 [priceCache]，用例之间不清就会命中上一条用例的价，
     * 换了假 client 也拿不到「这次真的发了请求」的证据，出现假绿。
     */
    internal fun clearPriceCacheForTesting() {
        priceCache.clear()
        pendingRequests.clear()
    }

    /** 供测试断言黑名单：只读快照，避免测试直接改内部并发集合 */
    internal fun nonTradablePairsForTesting(): Set<String> = nonTradablePairs.toSet()

    /** 测试隔离用：清空 [nonTradableCodes] / [nonTradablePairs]（object 单例跨用例共享，必须复位） */
    internal fun clearNonTradableForTesting() {
        nonTradableCodes.clear()
        nonTradablePairs.clear()
        clearPersistedNonTradable()
    }

    /**
     * 测试专用：替换 / 复位美股行情策略。
     *
     * 代币化美股回退要驱动 [getStockData] 的成功与失败两种语义，不能真打新浪/腾讯；
     * 用这个接缝注入 mock，用例结束传 null 复位，避免污染同 JVM 的其它测试类。
     */
    internal fun setStockDataManagerForTesting(manager: StockDataManager?) {
        stockDataManager = manager
    }

    fun clearCache() {
        val sizeBefore = priceCache.size()
        priceCache.clear()
        pendingRequests.clear()
        // 基金净值走的是 FundAPI 自己的 5 分钟缓存（本类的 getFundPrice 委托给它）。
        // 只清这里的 60 秒缓存而不清 FundAPI 那份，「清完缓存还是拿到旧净值」。
        FundAPI.clearCache()
        // 清缓存同时清掉无效交易对黑名单（内存 + 持久化）：币安上新交易对后可恢复重试，
        // 不让 7 天 TTL 内的旧结论继续挡住新盘。
        nonTradableCodes.clear()
        nonTradablePairs.clear()
        clearPersistedNonTradable()
        // G4：清掉行情缓存的同时清血缘。清缓存后展示旧血缘是预期（非 bug）：
        // 进程内血缘本就「重启即空」，缓存被清意味着旧价不可信，旧血缘没有继续展示的意义。
        PriceLineageRecorder.clear()
        AppLogger.i("价格缓存已清空 (${sizeBefore} 条)", TAG)
    }
}

/**
 * 判断异常是不是「我们自己放弃导致的收尾产物」，而不是「主机不可达」的证据。
 *
 * 必须排除的两类（否则一次切后台就能凑满熔断阈值，把整个币安主机熔断 5 分钟）：
 * - [CancellationException]：协程被取消（调用方最上面已重抛，这里兜底）；
 * - OkHttp 的 `IOException("Canceled")`：[okhttp3.Call] 被 cancel 后以这个形态收尾。
 *
 * 刻意**不**排除带 timeout 语义的 [java.io.InterruptedIOException]（message="timeout"）：
 * 那是真的等到超时，本身是网络状况的证据；它是否该计入由调用方另用
 * `currentCoroutineContext().isActive` 判定（放弃之后的超时不算数）。
 *
 * 放文件级是为了能直接 JVM 单测（与 isRealDividendPage / isHostUnreachable 同惯例）。
 */
internal fun isCancellationArtifact(e: Throwable): Boolean {
    if (e is CancellationException) return true
    // OkHttp 取消 call 后抛 IOException("Canceled")
    if (e is IOException && e.message?.equals("canceled", ignoreCase = true) == true) return true
    return false
}

/**
 * 判断「整片批量行情失败」是不是**片太大导致的超时**——只有这类才值得切小重试一层。
 *
 * 真机依据（2026-12-13 12:15 一轮）：145 个加密标的切成三片 60/60/25，
 * 两个 60 片各自 `InterruptedIOException: timeout`（20s），25 片正常返回、整个预取
 * 仍拿满 145 个价、耗时 40.5s —— 病根是**片太大**（`/ticker/24hr` 的响应体随 symbols
 * 数量线性膨胀），不是主机不可达。切小后单片 payload 与 24 小时统计量都小得多。
 *
 * 只认超时（[InterruptedIOException]，[java.net.SocketTimeoutException] 是它的子类；
 * OkHttp 的 callTimeout 也是以它收尾）：
 * - 普通 [IOException]（连不上 / 域名解析失败）：主机不可达，切成 6 片也只是 6 次失败；
 * - 解析为空 / 5xx / 451 / 429：源层面问题，切小救不回来，重试只会放大请求量。
 *
 * 放文件级是为了能直接 JVM 单测（与 isCancellationArtifact / isInvalidSymbolError 同惯例）。
 */
internal fun isBatchTimeoutWorthSplitting(e: Throwable): Boolean = e is InterruptedIOException

/**
 * 判断异常是不是币安「非法符号」（-1121 Invalid symbol）。
 *
 * [BinanceAccountAPI.binanceError] 对这类错误统一格式化为
 * "币安拒绝请求（-1121）：Invalid symbol."。LD 理财/锁仓产品的底层交易对
 * （如 1MBBDOGE → 1MBBDOGEUSDT）在币安现货根本没有可交易对时就会回这个错——
 * 它不是同步故障、也不是用户填错符号，而是「底层无行情」，应归为
 * [NonTradableAssetException]（不计同步失败），见 [getCryptoPrice]。
 */
internal fun isInvalidSymbolError(e: Throwable): Boolean {
    val msg = e.message ?: return false
    return msg.contains("-1121") || msg.contains("Invalid symbol", ignoreCase = true)
}

/**
 * 解析持久化的无效交易对/代码黑名单（`{"SHIB2USDT": 1700000000000}`）。
 *
 * 只保留 7 天内写入的条目：币安上新或恢复交易对后，过期条目自动失效，避免永久误杀。
 * 损坏的 JSON 按空集合处理（黑名单是优化，不能影响取价主流程）。
 */
internal fun parseFreshInvalidKeys(
    json: String?,
    now: Long,
    ttlMs: Long = 7L * 24 * 60 * 60 * 1000
): Set<String> = runCatching {
    if (json.isNullOrBlank()) return emptySet()
    val obj = JSONObject(json)
    val result = HashSet<String>()
    val keys = obj.keys()
    while (keys.hasNext()) {
        val key = keys.next()
        val ts = obj.optLong(key, 0L)
        if (key.isNotBlank() && ts > 0L && now - ts <= ttlMs) {
            result.add(key.uppercase())
        }
    }
    result
}.getOrDefault(emptySet())

/** 把无效交易对/代码集合编码成 `key -> 时间戳` JSON，供下次启动/下一轮批量前剔除。 */
internal fun encodeInvalidKeys(keys: Set<String>, now: Long): String = runCatching {
    val obj = JSONObject()
    keys.forEach { key -> if (key.isNotBlank()) obj.put(key.uppercase(), now) }
    obj.toString()
}.getOrDefault("{}")
