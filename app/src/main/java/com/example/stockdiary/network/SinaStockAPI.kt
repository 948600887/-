package com.example.stockdiary.network

import android.content.Context
import com.example.stockdiary.utils.AppLogger
import com.example.stockdiary.utils.FailureLogFormat
import com.example.stockdiary.common.BoundedTtlCache
import com.example.stockdiary.common.PriceCacheClearRegistry
import com.example.stockdiary.common.PriceFreshnessPolicy
import com.example.stockdiary.common.RoundSourceFailureScope
import com.example.stockdiary.common.SourceIds
import com.example.stockdiary.common.Result
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CompletableDeferred
import okhttp3.*
import java.io.IOException
import java.nio.charset.Charset
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
import com.example.stockdiary.common.APIEndpoints
import com.example.stockdiary.common.RequestLimits
import com.example.stockdiary.utils.PerformanceMonitor
import com.example.stockdiary.utils.StockCodeManager
import com.example.stockdiary.data.price.PriceCacheManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

object SinaStockAPI : StockAPI {
    private const val TAG = "SinaStockAPI"
    private const val BASE_URL_REALTIME = APIEndpoints.Sina.HQ_API + "/list="

    private const val CACHE_DURATION = PriceFreshnessPolicy.SINA_MEMORY_TTL_MS
    private const val MAX_CACHE_SIZE = 200

    /**
     * 新浪内存价缓存。统一实现见 [com.example.stockdiary.common.BoundedTtlCache]；
     * 这里保留自己的 **5 分钟扁平 TTL**（与 [PriceCacheManager] 的交易时段动态口径不同）。
     *
     * ⚠️ 本层只做「最近成功报价」的内存镜像（供缓存统计 / 清理登记），**不再作为取价命中**：
     * 从前 `getRealtimeData` 会把这里 5 分钟内的旧价塞进 `cachedResults`，批请求失败时
     * 它仍让 `allResults` 非空、绕过 `lastBatchException` 被当成功返回，上层重写缓存时间
     * 并把盘前价洗成收盘价（详见 `needRequest` 分支注释）。
     */
    private val stockDataCache =
        BoundedTtlCache<String, SinaStockData>(MAX_CACHE_SIZE)
    private const val MAX_RETRY_COUNT = RequestLimits.MAX_RETRY
    
    private val pendingRequests = ConcurrentHashMap<String, kotlinx.coroutines.CompletableDeferred<Result<SinaStockData>>>()
    private val batchPendingRequests = ConcurrentHashMap<String, kotlinx.coroutines.CompletableDeferred<Result<Map<String, SinaStockData>>>>()
    private val requestLock = Any()

    init {
        // 清缓存注册制：设置页清缓存由 PriceCacheMaintenance 统一遍历，本层只登记自己的清理动作
        PriceCacheClearRegistry.register("sina-memory") { invalidateCache() }
    }

    /**
     * 批量行情的有界并发度：每轮同步里新浪批量接口原本是串行
     * （N/20 批 × (耗时 + 300ms 批间延迟)），改成有界并发后最多同时发出
     * [MAX_BATCH_CONCURRENCY] 批，既提速又不会因并发过高把新浪打爆或触发更严的限流。
     */
    private const val MAX_BATCH_CONCURRENCY = 4

    /** 批量行情并发信号量：限制同时进行的批请求数（见 [getRealtimeData] 与 [fetchBatch]） */
    private val batchSemaphore = Semaphore(MAX_BATCH_CONCURRENCY)
    
    private val client = createSinaHttpClient()

    /**
     * 构造新浪行情专用 OkHttpClient。
     *
     * 抽成 internal 供单测直接驱动**真实** client 配置做端到端 gzip 契约验证
     * （见 SinaStockGzipDecompressionTest）——测试里若另建一个裸 client，
     * 恰好会把要防的回归（有人给请求加回手动 Accept-Encoding）漏掉。
     */
    internal fun createSinaHttpClient(): OkHttpClient = NetworkClient.sinaClient.newBuilder()
        .addInterceptor {
            val request = it.request().newBuilder()
                .addHeader("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36")
                .addHeader("Referer", "https://finance.sina.com.cn")
                // 注意：**绝不能**手动加 Accept-Encoding（如 gzip/deflate）！
                // OkHttp 的 BridgeInterceptor 规则：请求若已带 Accept-Encoding，它就认为
                // 「调用方要自己解压」而**不再自动解压**。新浪对稍大的响应会返回 gzip 压缩体
                // （魔数 1f 8b），App 拿到压缩字节直接按 GBK 解码成乱码 → 正则
                // `var hq_str_(\w+)="..."` 匹配不到任何代码 → 新浪行情全部解析失败、
                // 静默回退腾讯（2026-10-25 诊断日志 12:56 轮「新浪成0/符败13」即此）。
                // 删掉这个头后，OkHttp 自动加 `Accept-Encoding: gzip` 并自动解压，
                // 上游拿到明文，解析恢复正常。
                .build()
            it.proceed(request)
        }
        .build()

    /**
     * 测试覆写：注入 mock OkHttpClient，在单测里驱动**真实**的批处理 / sink 转换逻辑
     * （不碰网络、不让 [getRealtimeData] 被 mock 掉）。null = 用上面的真实 [client]。
     * 见 [resetHttpClientForTesting]。
     */
    internal var httpClientForTesting: OkHttpClient? = null

    private val activeClient: OkHttpClient get() = httpClientForTesting ?: client

    /** 测试专用复位：还原真实 OkHttpClient */
    internal fun resetHttpClientForTesting() {
        httpClientForTesting = null
        HostTrafficGate.resetHostForTesting(HostTrafficGate.HOST_SINA_HQ)
    }

    /**
     * 构造新浪实时行情 URL。
     *
     * 注意：**不能**追加 `&rn=timestamp` 之类的 query 参数做缓存 bust——
     * hq.sinajs.cn 是老接口，只认路径里的 `list=<代码>`，会把 `&rn=...` 整体当成
     * 股票代码的一部分，导致返回 `var hq_str_sh601728&rn=...="";`（41 字节空响应），
     * 于是上层把它当「该源不支持此代码」静默回退腾讯，新浪事实上彻底失效。
     *
     * 而 [NetworkClient.sinaClient] 派生自 baseClient，未配置任何 OkHttp 磁盘缓存，
     * 没有缓存可 bust，故直接用裸路径即可（详见 2026-10-25 全面逻辑审计）。
     */
    internal fun buildRealtimeUrl(codeString: String): String = "$BASE_URL_REALTIME$codeString"
    
    fun initCache(context: Context) {
        PriceCacheManager.init(context)
    }
    
    override suspend fun getStockData(stockCode: String): Result<SinaStockData> {
        // 停牌代码集合必须是**每次调用一份**，不能用进程级共享字段：
        // 价格同步是 3 并发扇出的（手动刷新与后台 Worker 还可能撞车），共享字段会被
        // 别的协程 clear()/addAll() 抹掉或串味——后果是「停牌」被误判成「源级失败」
        // 喂给熔断器，累积到阈值可能把整个新浪源误禁；并发 add/clear 在非线程安全的
        // LinkedHashSet 上还可能抛 ConcurrentModificationException。
        val suspendedCodes = ConcurrentHashMap.newKeySet<String>()
        val result = getRealtimeData(listOf(stockCode), suspendedOut = suspendedCodes)
        return result.mapCatching { map ->
            map[stockCode] ?: if (stockCode in suspendedCodes) {
                // 明确告诉上层「这是停牌，不是数据源坏了」，不要去累计失败次数
                throw QuoteSuspendedException(stockCode)
            } else {
                throw IOException("无法获取股票数据: $stockCode")
            }
        }
    }
    
    suspend fun getRealtimeData(
        stockCodes: List<String>,
        context: Context? = null,
        forceRefresh: Boolean = false,
        /**
         * 停牌代码的收集出口：解析中发现「响应里出现了、但报价无效」的代码会写进这里。
         *
         * 由调用方传入**自己这次调用**的集合——绝不能用进程级共享字段：并发调用会互相
         * clear()/addAll()，把停牌误判成源级失败喂熔断器（见 [getStockData]）。
         */
        suspendedOut: MutableSet<String>? = null
    ): Result<Map<String, SinaStockData>> {
        return withContext(Dispatchers.IO) {
            if (stockCodes.isEmpty()) {
                return@withContext Result.failure(IllegalArgumentException("股票代码列表不能为空"))
            }
            // 每次调用独立会话计时：并发扇出共用 "network_request" 会彼此覆盖 startTime、
            // 先完成者 end 时把 key 删掉导致后完成者耗时丢成 0。
            val perfSession = PerformanceMonitor.startSession("network_request")
            try {
                context?.let { PriceCacheManager.init(it) }
                
                val uniqueStockCodes = stockCodes.distinct()
                val cachedResults = mutableMapOf<String, SinaStockData>()
                val needRequest = mutableListOf<String>()
                
                if (!forceRefresh) {
                    for (code in uniqueStockCodes) {
                        // 磁盘缓存依赖 context（PriceCacheManager 要它做初始化）
                        val cached = if (context != null) PriceCacheManager.getCachedPrice(code) else null
                        if (cached != null) {
                            cachedResults[code] = cached
                            stockDataCache.put(code, cached)
                        } else {
                            // 5 分钟内存缓存（`getCachedData`）**不得**当缓存命中塞进 cachedResults：
                            // 它在收盘锚作废后（14:55 抓、15:00 后的下一轮）仍会命中，批请求失败
                            // 或该代码没被响应命中时，这些旧价会混在 allResults 里被当成功返回
                            // （绕过下方 lastBatchException 分支），上层据此重写缓存时间、记成功、
                            // 写库并固化进当日快照，把盘前价洗成收盘价。
                            // 短期复用只认 PriceCacheManager（动态 TTL + 收盘锚）的命中；
                            // 其余代码本轮必须真发请求，失败就走失败语义。
                            needRequest.add(code)
                        }
                    }
                    
                    if (needRequest.isEmpty() && cachedResults.isNotEmpty()) {
                        AppLogger.d("所有数据来自缓存，无需请求API", TAG)
                        return@withContext Result.success(cachedResults)
                    }
                } else {
                    needRequest.addAll(uniqueStockCodes)
                }
                
                val batchSize = RequestLimits.BATCH_SIZE
                val batches = needRequest.chunked(batchSize)
                val allResults = mutableMapOf<String, SinaStockData>()
                allResults.putAll(cachedResults)

                // 批间跟踪「首个批级异常」：批内 catch 历来把任何异常（超时/连接失败/403限流/空body）
                // 都吞成「部分缓存结果」，allResults 空时又被统一扔成符号级文案「未获取到股票数据」，
                // 导致上层源级熔断器把真·源级故障误判成「代码不支持」而永不熔禁（饿死）。
                // 这里把原始异常记下，空结果时优先透出它（见下方 allResults.isEmpty 分支）。
                // 并行化后用 AtomicReference 保证多个批并发失败时只记第一次、不竞态覆盖。
                val lastBatchException = AtomicReference<Exception?>(null)

                // 批次并行：用信号量把同时进行的批请求限制在 [MAX_BATCH_CONCURRENCY] 以内，
                // 删除原先批间串行的 300ms 延迟——限流已改由信号量兜底。每批内部仍保留
                // batchPendingRequests 的并发去重与 request 收尾（见 [fetchBatch]）。
                val batchResults = coroutineScope {
                    batches.map { batch ->
                        async {
                            batchSemaphore.withPermit { fetchBatch(batch, context, suspendedOut, lastBatchException) }
                        }
                    }.awaitAll()
                }

                batchResults.forEach { batchResult ->
                    allResults.putAll(batchResult)
                }
                
                if (allResults.isEmpty()) {
                    val batchError = lastBatchException.get()
                    if (batchError != null) {
                        // 曾有批级异常（超时 / 连接失败 / 403 限流 / 空 body）：透出原始异常，
                        // 让上层源级熔断器与 NetworkRetryHelper 拿到真实原因，而不是被吞成
                        // 「未获取到股票数据」这种符号级文案——那会把真·源级故障误判成「代码不支持」，
                        // 导致新浪熔断器被饿死（每个标的仍先白烧一轮新浪才回落腾讯）。
                        AppLogger.w("所有批次失败，透出原始异常: ${batchError.message}", batchError, TAG)
                        return@withContext Result.failure(batchError)
                    }
                    // 所有批次都正常应答、但没有任何代码命中：这才是真·符号级失败
                    AppLogger.w("未获取到股票数据（所有批次正常应答但无代码命中）", tag = TAG)
                    return@withContext Result.failure(IOException("未获取到股票数据，请检查股票代码"))
                }
                
                AppLogger.d("API调用成功，返回 ${allResults.size} 条数据", TAG)
                PerformanceMonitor.endSession(perfSession)
                Result.success(allResults)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                PerformanceMonitor.endSession(perfSession)
                AppLogger.w("异常: ${e.message}", e, TAG)
                Result.failure(e)
            }
        }
    }
    
    /**
     * 抓一批代码（≤[RequestLimits.BATCH_SIZE] 个）的实时行情。
     *
     * 从 [getRealtimeData] 的批循环里抽出来的独立单元，便于在 [getRealtimeData] 里用
     * 有界并发（[batchSemaphore]）并行跑多批。保持全部既有行为不变：
     * - [batchPendingRequests] 并发去重（同一批 key 在飞只复用一次）；
     * - 成功写内存缓存 + 磁盘缓存（context != null 时）；
     * - 失败按既有规则透传原始异常、用旧缓存做部分回填、并收尾 [CompletableDeferred]
     *   （否则并发 await 它的协程会永久挂起）。
     *
     * @param lastBatchException 跨批共享的「首个批级异常」记录点（AtomicReference，并发安全）。
     */
    private suspend fun fetchBatch(
        batch: List<String>,
        context: Context?,
        suspendedOut: MutableSet<String>?,
        lastBatchException: AtomicReference<Exception?>
    ): Map<String, SinaStockData> {
        // 放在最外层 try 之前：try 块内声明的局部变量对其自身 catch 不可见（兄弟作用域），
        // 而内/外两层 catch 的日志都要带出失败 URL，故声明在最外层 try 外面。
        var reqUrl: String = "(未构造URL)"
        // 失败行统一带轮次/批次/源/原因/耗时，便于和源统计对上
        val roundId = RoundSourceFailureScope.currentRoundId()
        val startedAt = System.currentTimeMillis()
        val batchLabel = batch.firstOrNull()?.let { first ->
            if (batch.size > 1) "$first…(共${batch.size}只)" else first
        } ?: "(空批次)"
        // 抽成独立函数后必须显式 return（块体函数不会像原内联 lambda 那样隐式返回末表达式）。
        return try {
            val batchKey = batch.sorted().joinToString(",")

            // 并发去重 + 登记。先查有没有在飞的同批请求，没有再用 putIfAbsent 抢占登记：
            // 旧代码「先读后写」两步，两个协程同时走到这里会各自发一批，后写者还把先登记者
            // 的 deferred 直接顶掉（等待方所在的另一条同步轮被丢下）。putIfAbsent 保证只有
            // 一个赢家；输家回到循环 await 赢家的结果（含他域取消后摘掉失效登记自己接手）。
            var ownedRequest: CompletableDeferred<Result<Map<String, SinaStockData>>>? = null
            var sharedResult: Result<Map<String, SinaStockData>>? = null
            while (ownedRequest == null && sharedResult == null) {
                val existingRequest = batchPendingRequests[batchKey]
                if (existingRequest != null) {
                    // 复用别人的在飞请求：失败必须**照原样透出**并记进 lastBatchException。
                    // 若像以前那样直接 getOrElse { emptyMap() } 把失败吞成空结果，这个批次的
                    // 原始异常就丢了：下面 allResults.isEmpty() 分支因为拿不到批级异常，
                    // 会退化成符号级文案「未获取到股票数据」→ 上层源级熔断器把真·源级故障
                    // （超时 / 连接失败 / 403 限流）误判成「代码不支持」而**永不熔禁**——
                    // 恰恰是本函数上方注释要修掉的「饿死」问题，而且在并发去重路径上
                    // （手动刷新撞上后台 Worker）必然命中。
                    //
                    // 但他域取消不能当成自己取消：持有者被取消时 finally 会 request.cancel()，
                    // 等待方的 await() 随之抛 CancellationException。原样重抛会把这**另一个**
                    // 作用域（手动刷新 / 后台 Worker）的整轮同步截断。只有本协程确实不活跃
                    // （真的被取消）才重抛；否则按身份摘掉这条已失效的登记，回到循环自己接手。
                    val shared = try {
                        existingRequest.await()
                    } catch (e: CancellationException) {
                        if (!currentCoroutineContext().isActive) throw e
                        batchPendingRequests.remove(batchKey, existingRequest)
                        null
                    }
                    if (shared != null) {
                        sharedResult = shared
                        break
                    }
                    continue
                }
                val candidate = CompletableDeferred<Result<Map<String, SinaStockData>>>()
                // putIfAbsent 返回 null = 抢到了登记权；非 null = 同时有人先登记，回循环 await 它
                if (batchPendingRequests.putIfAbsent(batchKey, candidate) == null) {
                    ownedRequest = candidate
                }
            }

            sharedResult?.let { shared ->
                shared.exceptionOrNull()?.let { err ->
                    if (lastBatchException.get() == null) {
                        lastBatchException.compareAndSet(null, err as? Exception ?: Exception(err))
                    }
                }
                return shared.getOrElse { emptyMap() }
            }

            // 循环退出且没有共享结果时 ownedRequest 必然非空；用空 map 兜底而非 !!，
            // 避免任何不可达路径上抛 NPE。
            val request = ownedRequest ?: return emptyMap()

            try {
                val codeString = batch.joinToString(",") { StockCodeManager.formatToSinaCode(it) }
                val url = buildRealtimeUrl(codeString)

                val httpRequest = Request.Builder()
                    .url(url)
                    .build()

                if (HostTrafficGate.isBlocked(HostTrafficGate.HOST_SINA_HQ)) {
                    throw IOException("新浪行情同域流量闸熔断中")
                }
                // 批量价是后台高频只读：走后台优先级（给交互请求让行），
                // 速率 4/s 与批量并发度 MAX_BATCH_CONCURRENCY 一致。
                HostTrafficGate.acquire(HostTrafficGate.HOST_SINA_HQ, TrafficPriority.BACKGROUND)
                val response = activeClient.newCall(httpRequest).execute()
                reqUrl = httpRequest.url.toString()
                response.use {
                    if (!it.isSuccessful) {
                        // 诊断增强：新浪偶发被限流/封禁时只给个 code 很难定位，
                        // 这里把 URL 和响应体前 200 字一起记下来，方便区分
                        // 「被墙/403 限流」与「真·源级故障」（上层源级熔断靠这个判断）。
                        val bodyPeek = runCatching { it.body?.string()?.take(200) }.getOrNull().orEmpty()
                        AppLogger.e(
                            FailureLogFormat.batchFailureLine(
                                roundId, batchLabel, "新浪",
                                "HTTP ${it.code} 非成功 | url=$reqUrl | 响应体前200=$bodyPeek",
                                System.currentTimeMillis() - startedAt
                            ),
                            tag = TAG
                        )
                        if (it.code == 403) {
                            HostTrafficGate.markThrottled(
                                HostTrafficGate.HOST_SINA_HQ,
                                "sina-batch:${batch.firstOrNull() ?: "-"}",
                                it.code
                            )
                            throw IOException("API请求频率过高，请稍后再试")
                        }
                        throw IOException("API响应错误: ${it.code}")
                    }

                    val responseBody = it.body
                    if (responseBody == null) {
                        throw IOException("API返回空数据")
                    }
                    val bytes = responseBody.use { body -> body.bytes() }
                    if (bytes.isEmpty()) {
                        AppLogger.e(
                            FailureLogFormat.batchFailureLine(
                                roundId, batchLabel, "新浪", "返回空 body | url=$reqUrl",
                                System.currentTimeMillis() - startedAt
                            ),
                            tag = TAG
                        )
                        throw IOException("API返回空数据")
                    }
                    val text = String(bytes, Charset.forName("GBK"))

                    val suspended = mutableSetOf<String>()
                    val batchResult = parseRealtimeData(text, batch, suspended)
                    suspendedOut?.addAll(suspended)

                    batchResult.forEach { (code, data) ->
                        cacheData(code, data)
                        if (context != null) {
                            PriceCacheManager.cachePrice(code, data, SourceIds.SINA)
                        }
                    }

                    request.complete(Result.success(batchResult))
                    return@use batchResult
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLogger.w(
                    FailureLogFormat.batchFailureLine(
                        roundId, batchLabel, "新浪", "批次请求失败: ${e.message} | url=$reqUrl",
                        System.currentTimeMillis() - startedAt
                    ),
                    e, TAG
                )
                request.complete(Result.failure(e))
                // 并发下多个批可能同时失败：只记第一个（CAS 保证），避免后面的异常覆盖先到的根因。
                if (lastBatchException.get() == null) {
                    lastBatchException.compareAndSet(null, e)
                }
                // 批失败时不把缓存价塞回成功结果：批量预取的结果会经 batchResult
                // 短路（UnifiedPriceService.getPrice 的短路先于 forceRefresh 判定），
                // 旧价一旦混进去就会被当新价写库、刷新 lastSyncTime、甚至固化进当日快照。
                // 逐标的路径有 StalePriceCacheException 守卫，让它去取价才安全；
                // 缓存价本身仍留在 PriceCacheManager，断网兜底路径照旧可读。
                emptyMap()
            } finally {
                // 按身份移除：等待方在持有者被取消后会登记自己的新请求，
                // 无条件 remove(batchKey) 会把别人的新请求一起抹掉（后续调用于是重复发请求）。
                batchPendingRequests.remove(batchKey, request)
                // 取消路径（以及任何异常提前退出）必须把 deferred 收尾：
                // CompletableDeferred 没有父 Job，**不会**随本协程取消而完成。
                // 不显式 cancel，其它作用域里已经 await() 它的协程会永久挂起
                // （典型：AssetSyncManager 看门狗超预算 cancel 了本轮，
                //   而后台 Worker 的同步正 await 同一个批次键 → 卡到 WorkManager 超时）。
                // 与 UnifiedPriceService 里的同一道保险对齐。
                if (!request.isCompleted) {
                    request.cancel()
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.w(
                FailureLogFormat.batchFailureLine(
                    roundId, batchLabel, "新浪", "批次请求异常: ${e.message} | url=$reqUrl",
                    System.currentTimeMillis() - startedAt
                ),
                e, TAG
            )
            if (lastBatchException.get() == null) {
                lastBatchException.compareAndSet(null, e)
            }
            // 同上：批失败不返回缓存价，避免旧价经 batchResult 短路被当新价写库。
            // 这些代码会回落逐标的路径，由那里的陈旧缓存守卫处理。
            emptyMap()
        }
    }

    /**
     * 解析新浪实时行情。
     *
     * @return 正常报价的映射。`suspended` 收集「响应里出现了、但报价无效」的代码
     *   （停牌 / 退市整理期 / 集合竞价前）。它们不能混在失败里——见 [QuoteSuspendedException]。
     */
    internal fun parseRealtimeData(
        text: String,
        codes: List<String>,
        suspended: MutableSet<String> = mutableSetOf()
    ): Map<String, SinaStockData> {
        val result = mutableMapOf<String, SinaStockData>()

        // 请求侧对美股用了新浪的 `gb_` 形态，响应里的变量名也是 `gb_spy`；
        // 而调用方（缓存键、批量回填、库内 symbol）用的是内部规范形态 `usSPY`。
        // 这里按「请求码 → 响应变量名」建别名表，把结果键换回调用方的码，
        // 否则 `map[stockCode]` 永远查不到，逐只路径会被判成取价失败。
        val wireToCode = if (codes.isEmpty()) emptyMap() else codes.associateBy { StockCodeManager.formatToSinaCode(it) }
        
        try {
            val lines = text.split("\n").filter { it.isNotBlank() }
            
            for (line in lines) {
                // 变量名允许 `$`：美股类别股的新浪请求码与响应变量名都写成 `gb_brk$b`
                // （BRK.B），旧 `\w+` 匹配不到 `$` 会让整行被丢掉、判成取价失败。
                val dataMatch = Regex("""var hq_str_([A-Za-z0-9_$.]+)="([^"]+)"""").find(line)
                if (dataMatch != null) {
                    val wireCode = dataMatch.groupValues[1]
                    // codes 为空表示“解析全部响应”（测试/兼容路径）；调用方传了 codes 时
                    // 只接受请求集合内的代码，避免批量响应里多出来的代码污染缓存。
                    val code = if (codes.isEmpty()) wireCode else wireToCode[wireCode]
                    if (code == null) {
                        // 批量响应里混入未请求的代码：不落到任何 symbol，也不污染缓存。
                        SourceIdentityGuard.recordUnrequested("sina", wireCode)
                        continue
                    }
                    val dataStr = dataMatch.groupValues[2]
                    val fields = dataStr.split(",")

                    // 美股（新浪 gb_ 形态）字段布局与 A 股完全不同，必须单独解析：
                    // 0=名称 1=现价 2=涨跌幅% 3=时间 4=涨跌额 5=开盘 6=最高 7=最低
                    // 10=成交量 26=昨收 30=成交额（实测 2026-11-25，38 个字段）
                    if (wireCode.startsWith("gb_", ignoreCase = true)) {
                        if (fields.size >= 31) {
                            val name = fields[0].removeSurrounding("\"")
                            val current = fields[1].toDoubleOrNull() ?: 0.0
                            val prevClose = fields[26].toDoubleOrNull() ?: 0.0
                            val hasValidPrice = current > 0
                            val effectivePrice = if (hasValidPrice) current else prevClose
                            val change = if (hasValidPrice) fields[4].toDoubleOrNull() ?: 0.0 else 0.0
                            val changePercent = if (hasValidPrice) fields[2].toDoubleOrNull() ?: 0.0 else 0.0
                            val dateTime = fields[3].trim()
                            val date = dateTime.substringBefore(' ')
                            val timeStr = dateTime.substringAfter(' ', "")

                            if (effectivePrice > 0) {
                                result[code] = SinaStockData(
                                    name = name,
                                    code = code,
                                    price = effectivePrice,
                                    change = change,
                                    changePercent = changePercent,
                                    open = fields[5].toDoubleOrNull() ?: 0.0,
                                    prevClose = prevClose,
                                    high = fields[6].toDoubleOrNull() ?: 0.0,
                                    low = fields[7].toDoubleOrNull() ?: 0.0,
                                    volume = fields[10].toLongOrNull() ?: 0L,
                                    amount = fields[30].toDoubleOrNull() ?: 0.0,
                                    date = date,
                                    time = timeStr
                                )
                            } else {
                                suspended.add(code)
                                AppLogger.i(
                                    FailureLogFormat.skipLine(
                                        FailureLogFormat.NO_ROUND, code, "新浪",
                                        "无有效报价（疑似停牌，现价=$current 昨收=$prevClose）"
                                    ),
                                    TAG
                                )
                            }
                        }
                        continue
                    }
                    
                    if (fields.size >= 32) {
                        val name = fields[0].removeSurrounding("\"")
                        val open = fields[1].toDoubleOrNull() ?: 0.0
                        val close = fields[2].toDoubleOrNull() ?: 0.0
                        val current = fields[3].toDoubleOrNull() ?: 0.0
                        val high = fields[4].toDoubleOrNull() ?: 0.0
                        val low = fields[5].toDoubleOrNull() ?: 0.0
                        val volume = fields[8].toLongOrNull() ?: 0L
                        // 新浪字段：9=成交额(元)，30=日期 yyyy-MM-dd，31=时间 HH:mm:ss
                        val amount = fields.getOrNull(9)?.toDoubleOrNull() ?: 0.0
                        val date = fields.getOrNull(30)?.trim() ?: ""
                        val timeStr = fields.getOrNull(31)?.trim() ?: ""

                        // 停牌/集合竞价前/退市整理期：新浪返回的"现价"是 0，但昨收正常。
                        // 直接把 0 当价格会静默污染三层缓存（内存、PriceCacheManager 磁盘、调用方），
                        // 表现为市值归零、涨跌幅 -100%，且下轮拉取前不会自愈。
                        // 处理：现价有效用现价；否则退到昨收并把涨跌记为 0（券商 App 的通行做法）。
                        val hasValidPrice = current > 0
                        val effectivePrice = if (hasValidPrice) current else close
                        val change = if (hasValidPrice && close > 0) current - close else 0.0
                        val changePercent = if (hasValidPrice && close > 0) (change / close) * 100 else 0.0

                        if (effectivePrice > 0) {
                            result[code] = SinaStockData(
                                name = name,
                                code = code,
                                price = effectivePrice,
                                change = change,
                                changePercent = changePercent,
                                open = open,
                                // 昨收必须带上：它会被写进磁盘缓存，断网时 App 完全靠那份缓存显示。
                                // 先前这里没传，恢复出来的 prevClose 恒为 0，
                                // 涨跌幅被重算成「price - 0」，界面上一片异常值。
                                prevClose = close,
                                high = high,
                                low = low,
                                volume = volume,
                                amount = amount,
                                date = date,
                                time = timeStr
                            )
                        } else {
                            // 现价和昨收都是 0：这只标的当前根本没有报价。
                            // 记为「停牌」而不是普通失败，否则会被计入数据源失败次数。
                            suspended.add(code)
                            AppLogger.i(
                                FailureLogFormat.skipLine(
                                    FailureLogFormat.NO_ROUND, code, "新浪",
                                    "无有效报价（疑似停牌，现价=$current 昨收=$close）"
                                ),
                                TAG
                            )
                        }
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.e("解析实时数据错误: ${e.message}", e, TAG)
        }
        
        return result
    }
    
    private fun cacheData(code: String, data: SinaStockData) {
        synchronized(requestLock) {
            stockDataCache.put(code, data)
            // 与旧行为一致：只在超上限时淘汰最旧，不按 5 分钟 TTL 预清
            stockDataCache.trim(Long.MIN_VALUE)
        }
    }
    
    // 内存缓存的读路径已移除：短期命中只认 PriceCacheManager 的动态 TTL + 收盘锚，
    // 避免 5 分钟旧价被当成功新价（详见 getRealtimeData 的 needRequest 分支注释）。
    fun invalidateCache(code: String? = null) {
        synchronized(requestLock) {
            if (code != null) {
                stockDataCache.remove(code)
            } else {
                stockDataCache.clear()
            }
        }
        code?.let { PriceCacheManager.invalidateCache(it) }
    }
    
    fun formatStockCode(code: String): String {
        return StockCodeManager.normalizeSymbol(code)
    }
    
    fun getCacheStats(): CacheStats {
        val cacheStats = PriceCacheManager.getCacheStats()
        val now = System.currentTimeMillis()
        val memoryStats = stockDataCache.snapshot().values.count {
            now - it.timestamp < CACHE_DURATION
        }

        return CacheStats(
            memoryCount = stockDataCache.size(),
            diskCount = cacheStats.totalCount,
            validCount = memoryStats + cacheStats.validCount,
            nextRefreshIn = 0L
        )
    }
    
    data class CacheStats(
        val memoryCount: Int,
        val diskCount: Int,
        val validCount: Int,
        val nextRefreshIn: Long
    )
}

