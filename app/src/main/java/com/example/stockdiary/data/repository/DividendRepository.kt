package com.example.stockdiary.data.repository

import android.annotation.SuppressLint
import android.content.Context
import com.example.stockdiary.data.dividend.DividendRecord
import com.example.stockdiary.data.dividend.isFetchedToday
import com.example.stockdiary.database.Dividend
import com.example.stockdiary.database.StockDatabase
import com.example.stockdiary.database.SymbolCount
import com.example.stockdiary.network.AnnualDividendLookup
import com.example.stockdiary.network.EastmoneyDividendApiService
import com.example.stockdiary.network.FundDividendApiService
import com.example.stockdiary.network.FundDividendFetchOutcome
import com.example.stockdiary.network.FundDividendPageVerdict
import com.example.stockdiary.network.FundMobileGuard
import com.example.stockdiary.network.FuyaoFetchOutcome
import com.example.stockdiary.network.HostTrafficGate
import com.example.stockdiary.network.OtcBackoffStore
import com.example.stockdiary.network.SinaFundDividendResult
import com.example.stockdiary.network.SourceIdentity
import com.example.stockdiary.utils.AppLogger
import com.example.stockdiary.utils.StockCodeManager
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow

// ==========================================================================
// 分红仓库（编排层）
//
// 拆分后的职责边界：
// - 抓取状态 / 新鲜度簿记 → DividendFetchStateStore
// - 内存缓存 + 三层读取判定 → DividendMemoryCache / DividendCacheReader
// - 东财合并请求批量预取 → DividendBatchPrefetcher
// - 三个数据源适配与解析映射 → DividendSourceFetcher / DividendRecordMapping
// - 写库与残缺解析保护 → DividendWriter
// - 策略纯函数（退避 / 负缓存 / 切块 / 汇总文案）→ DividendRepositoryPolicy
//
// 本类只保留：单例与公开契约、单标的查询编排、逐条预取的预算与互斥编排。
// ==========================================================================

class DividendRepository private constructor(
    private val context: Context
) {
    private val eastmoneyApi by lazy { EastmoneyDividendApiService(context) }
    private val dividendDao by lazy { StockDatabase.getInstance(context).dividendDao() }

    /** 抓取状态（SharedPreferences）簿记 */
    private val fetchStateStore by lazy { DividendFetchStateStore(context) }

    /** 内存缓存与命中统计 */
    private val memoryCache = DividendMemoryCache()

    /** 缓存三层判定（内存 / Room / 「抓过」时间戳） */
    private val cacheReader by lazy { DividendCacheReader(memoryCache, fetchStateStore, dividendDao) }

    /** 数据源适配（东财 / 新浪 / 天天基金） */
    private val sourceFetcher by lazy { DividendSourceFetcher(eastmoneyApi, context) }

    /** 批量预取（东财合并请求） */
    private val batchPrefetcher by lazy { DividendBatchPrefetcher(eastmoneyApi, cacheReader) }

    /** 写库与残缺解析保护 */
    private val writer by lazy { DividendWriter(context, dividendDao, memoryCache) }

    init {
        // 注入跨进程退避持久化：使天天基金限流(514/429)与主机不可达(DNS)退避窗口在冷启动后
        // 仍能记得，避免「进程被系统回收 → 内存退避全丢 → 冷启动又打一波 514」的放大器。
        // backoffStore 是进程级 companion 字段，所有 FundDividendApiService 实例共享同一份。
        FundDividendApiService.backoffStore = SharedPreferencesOtcBackoffStore(context)
    }

    /** 设置页计数/导出用：全部分红（流） */
    fun getAllDividendsFlow(): Flow<List<Dividend>> = dividendDao.getAllFlow()

    /** 设置页导出用：同步取全部分红（避免 ViewModel 直连 DAO） */
    suspend fun getAllDividendsSync(): List<Dividend> = dividendDao.getAllSync()

    /** 设置页计数用：SQL COUNT/GROUP BY 只发 symbol→行数，不读整行分红。 */
    fun getCountsBySymbolFlow(): Flow<List<SymbolCount>> = dividendDao.getCountsBySymbolFlow()

    /** 导出分页读取（按 date DESC 逐页取，避免整表进内存）。 */
    suspend fun getDividendsPaged(offset: Int, limit: Int): List<Dividend> =
        dividendDao.getDividendsPaged(offset, limit)

    /**
     * 本轮 [prefetchDividends] 是否撞过天天基金限流（514/429）。
     *
     * 进程级的 [FundDividendApiService.otcRateLimitSignal] 是只增计数，
     * 每轮预取在轮首/轮末各取一次做差，判「这一轮」是否新增了限流；
     * 这里存的是「本轮新增过」的结论，由 [consumeOtcRateLimitWarning] 消费一次（读即清零）。
     */
    @Volatile
    private var _otcRateLimitedThisCycle: Boolean = false

// ==========================================================================
// §1 抓取状态 / 新鲜度（委托 DividendFetchStateStore）
// ==========================================================================

    /**
     * 清空全部抓取状态簿记（"清除所有数据"时调用）。
     *
     * 否则库清空了，但每条标的仍带着「X 分钟/7 天内抓过且没分红」的时间戳，
     * [shouldReuseEmptyResult] 会把它们当成"确实没分红"复用，最长 7 天不再真正重抓，
     * 用户以为清干净了、分红却一直空白。见 [AssetRepository.deleteAllData]。
     */
    fun clearFetchState() {
        fetchStateStore.clear()
    }

    /**
     * 某标的分红数据的新鲜度（只供 UI 提示，不参与抓取 / 缓存 / 退避）。
     *
     * 读的是本次改动新写的两个键：正常升级上来的老用户第一次命中「空结果保留
     * 旧值」时 `lastDataAt` 还是 null，此时提示退化为不带天数的文案，不会编造天数。
     */
    fun dividendFreshness(symbol: String): DividendDataFreshness = fetchStateStore.freshness(symbol)

    /**
     * 某标的最近一次自动分红的抓取溯源（来源页面 / 指纹 / 观测代码 / 当次记录）。
     *
     * 侧车存储，不改 Room；用于排查「这批分红到底是从哪张页面抓来的」。
     */
    internal fun dividendProvenance(symbol: String): DividendProvenance? =
        fetchStateStore.provenance(symbol)

    /**
     * 按页面指纹批量找出共享同一来源页的标的（串页批量纠错入口）。
     *
     * 同一个指纹 = 同一张页面。确认某张页面属于别的基金后，用它可以一次定位所有被污染的
     * symbol，而不必逐个翻库。空指纹返回空列表。
     */
    internal fun findDividendProvenanceByFingerprint(fingerprint: String): List<DividendProvenance> =
        fetchStateStore.findByFingerprint(fingerprint)

// ==========================================================================
// §2 批量预取（委托 DividendBatchPrefetcher）
// ==========================================================================

    /**
     * 一次性把一批标的的分红抓完，结果**按次返回**，由调用方在随后的逐条
     * [getDividendsBySymbol] 里作为 `batchResults` 传回来。
     *
     * 结果按次返回而不是放共享字段：资产页与持仓页同时刷新时，两个预取周期
     * 曾互相 clear / remove，整批退化成逐条级联，请求风暴照旧。
     */
    suspend fun prefetchDividendsBatch(
        symbols: List<String>,
        forceRefresh: Boolean = false
    ): Map<String, List<DividendRecord>> = batchPrefetcher.prefetch(symbols, forceRefresh)

// ==========================================================================
// §3 缓存读取（委托 DividendCacheReader）
// ==========================================================================

    /**
     * 冷启动专用的缓存读取：**TTL 过期也照用**，只留一个很硬的上限。
     *
     * 返回值可能是**空列表**：那表示「抓过，且确实没有分红」，是有效答案，不是没数据。
     * 只有 null 才代表调用方该去抓。
     */
    suspend fun getCachedAllowingStale(symbol: String): List<DividendRecord>? =
        cacheReader.getCachedAllowingStale(symbol)

    /**
     * 批量版 [getCachedAllowingStale]：一次读 N 个标的（2 次 IO 取代 2N 次）。
     *
     * @param primeCache true = 把宽口径（24h~30 天）读到的记录也写进内存缓存，
     *        供进程刚重启时预热；默认 false，既有调用方行为完全不变。
     * @return symbol（已规范化）→ 记录；值为 null 表示「连过期数据都没有，该去抓」。
     */
    suspend fun getCachedAllowingStaleBatch(
        symbols: List<String>,
        primeCache: Boolean = false
    ): Map<String, List<DividendRecord>?> = cacheReader.getCachedAllowingStaleBatch(symbols, primeCache)

    /**
     * 把库里有记录的标的预热进内存缓存，返回「仍然需要联网抓取」的 symbol 列表。
     *
     * 冷启动先用本方法做一次宽口径批量读（零网络、2 次 IO）把有库记录的标的
     * 预热进内存缓存，只让「连过期数据都没有」的标的去联网 —— 否则日历页会为
     * 每个标的都判 TTL 过期、全量重抓。
     *
     * @param forceRefresh true = 不预热、直接返回全部 symbol 让调用方全量重抓
     * @return 仍需抓取的 symbol（**原始 symbol**，未规范化）
     */
    suspend fun primeDividendCache(symbols: List<String>, forceRefresh: Boolean): List<String> =
        cacheReader.prime(symbols, forceRefresh)

// ==========================================================================
// §4 预取轮次编排（委托 DividendPrefetchBudgetScheduler）
// ==========================================================================

    /** 预取编排：预算 / 互斥 / 限速都在 [DividendPrefetchBudgetScheduler]，抓取入口按调用注入。 */
    private val prefetchScheduler by lazy {
        DividendPrefetchBudgetScheduler(memoryCache = memoryCache, fetchStateStore = fetchStateStore)
    }

// ==========================================================================
// §5 单例与缓存维护
// ==========================================================================

    companion object {
        /** 场外基金退避窗口持久化名（跨进程存活，见 [SharedPreferencesOtcBackoffStore]）。 */
        private const val OTC_BACKOFF_PREFS = "otc_backoff_state"

        /** 新浪基金分红 JSON 的溯源标识（侧 car provenance 用）。 */
        private const val SOURCE_SINA_FUND = "sina_fund_dividend"

        /** 东财年度分红库的溯源标识。 */
        private const val SOURCE_ANNUAL = "eastmoney_annual_dividend"

        /** 同花顺扶摇分红（可选补充源）的溯源标识。 */
        private const val SOURCE_FUYAO = "fuyao_dividend"

        @SuppressLint("StaticFieldLeak")
        @Volatile
        private var instance: DividendRepository? = null

        fun getInstance(context: Context): DividendRepository {
            return instance ?: synchronized(this) {
                instance ?: DividendRepository(context.applicationContext).also { instance = it }
            }
        }
    }

    fun clearCache() {
        memoryCache.clear()
    }

    /**
     * 一次性脏数据清理删除某个 symbol 的自动记录后调用。
     *
     * 只清该 symbol 的内存缓存与抓取簿记，不动其它标的；清完同一轮预取才会真正重建。
     * 抓取簿记里刻意保留拆分标记（历史事实），见 [DividendFetchStateStore.clearForSymbol]。
     */
    internal fun clearSymbolStateAfterCleanup(symbol: String) {
        val normalized = StockCodeManager.normalizeSymbol(symbol)
        memoryCache.remove(normalized)
        fetchStateStore.clearForSymbol(normalized)
    }

    /** 删资产时清掉该 symbol 的分红抓取状态 key（以及内存缓存），避免下次误复用旧空结果。 */
    fun clearFetchStateForSymbol(symbol: String) {
        clearSymbolStateAfterCleanup(symbol)
    }

    fun getCacheStats(): Map<String, Any> = memoryCache.stats()

    fun close() {
        memoryCache.clear()
    }

    /**
     * 场外基金退避窗口的 SharedPreferences 持久化实现（跨进程存活）。
     *
     * 只存两个**确定性短退避窗口**（限流 514/429、主机不可达 DNS），不持久化 fhsp 整源熔断
     * —— 后者是动态状态机、已有自愈机制，跨进程持久化反而可能误判「已恢复的源为熔断」。
     */
    private class SharedPreferencesOtcBackoffStore(ctx: Context) : OtcBackoffStore {
        private val prefs = ctx.getSharedPreferences(OTC_BACKOFF_PREFS, Context.MODE_PRIVATE)
        override fun get(key: String): Long =
            runCatching { prefs.getLong(key, 0L) }.getOrDefault(0L)
        override fun set(key: String, value: Long) {
            runCatching { prefs.edit().putLong(key, value).apply() }
        }
    }

    /**
     * 消费本轮「天天基金限流」信号。
     *
     * 返回 true 表示这一轮手动刷新撞过 514/429（部分场外基金分红因限流没抓全），
     * 并**清零**，避免下一次刷新（或同一轮别处的入口）重复提示。
     */
    internal fun consumeOtcRateLimitWarning(): Boolean {
        val hit = _otcRateLimitedThisCycle
        _otcRateLimitedThisCycle = false
        return hit
    }

// ==========================================================================
// §6 单标的查询与抓取编排
// getDividendsBySymbol 总入口 → cacheReader 三层判定 → fetchSource 按标的分派
// 到东财 / 新浪 / 场外基金。失败抛 NoDividendAnswer 而不是返回 emptyList——
// 「没问到」与「没有分红」不能混。
// ==========================================================================

    /**
     * 判断 [symbol] 今天是否已经成功抓过一次分红。
     *
     * 基于「上次抓取时间戳」与**同一自然日**比较（按设备时区），跨零点刷新也要算「今天」。
     */
    private fun isFetchedToday(symbol: String): Boolean =
        isFetchedToday(fetchStateStore.lastFetchedAt(symbol), System.currentTimeMillis())

    /**
     * 取某个标的的分红记录。
     *
     * @param forceRefresh true 时跳过缓存强制重抓（用户点「刷新」走这条）
     * @param batchResults 同一批 [prefetchDividendsBatch] 的结果，key 是**标准化后**的 symbol。
     *        命中就跳过逐条级联；为 null 时行为与从前完全一致（单标的查询传 null）。
     */
    /**
     * 上一次抓取是「失败」还是「确实没有分红」。
     *
     * 全源未应答、且内存与库里都没有旧值时，[getDividendsBySymbol] 返回的是**空列表**，
     * 与「抓过、确实没有分红」完全同形；区别只在 [DividendFetchStateStore] 里记了一笔
     * markFailed。收入计算据此把这类标的标成「未知」而不是按 0 计入 ——
     * 否则一次限流/抽风就会让「预计年度收入」静默变小，而用户会以为分红真的降了。
     *
     * 成功抓取会 clearFailure 清掉失败标记，所以「失败过、后来又成功了」返回 false。
     */
    internal fun wasLastFetchFailed(symbol: String): Boolean {
        val normalized = StockCodeManager.normalizeSymbol(symbol)
        val failedAt = fetchStateStore.lastFailedAt(normalized) ?: return false
        val fetchedAt = fetchStateStore.lastFetchedAt(normalized)
        return fetchedAt == null || failedAt > fetchedAt
    }

    /** 该标的最近一次拆分/份额折算日（yyyy-MM-dd）；没记录过返回 null。 */
    fun splitDate(symbol: String): String? {
        val normalized = StockCodeManager.normalizeSymbol(symbol)
        return fetchStateStore.splitDate(normalized)
    }

    /**
     * 批量读取折算日：入参用调用方的原始 symbol 作 key，方便直接按 `asset.symbol` 取。
     * 存储侧按归一化后的 symbol 记，所以这里两边各归一一次。
     */
    fun splitDates(symbols: Collection<String>): Map<String, String> {
        if (symbols.isEmpty()) return emptyMap()
        val normalizedDates = fetchStateStore.splitDates(
            symbols.map { StockCodeManager.normalizeSymbol(it) }.distinct()
        )
        if (normalizedDates.isEmpty()) return emptyMap()
        val out = LinkedHashMap<String, String>()
        for (symbol in symbols) {
            normalizedDates[StockCodeManager.normalizeSymbol(symbol)]?.let { out[symbol] = it }
        }
        return out
    }

    // ---- 备份 / 恢复：折算日与拆分标记（委托 DividendFetchStateStore） ----
    // 折算日存在 SharedPreferences，不在 Room 7 表里；不随备份走的话，恢复后
    // splitDate 缺失会让 DividendYieldCalculator 按前后相加的旧口径静默算年度预计。

    /** 备份导出用：全部已记录的折算日（归一化 symbol → yyyy-MM-dd）。 */
    fun readAllSplitDates(): Map<String, String> = fetchStateStore.readAllSplitDates()

    /** 备份导出用：全部置为 true 的拆分/折算标记（归一化 symbol → true）。 */
    fun readAllSplitFlags(): Map<String, Boolean> = fetchStateStore.readAllSplitFlags()

    /**
     * 恢复备份后回填折算日与拆分标记。**必须在 [clearFetchState] 之后调用**——
     * clear 会清掉整个 prefs，顺序反了刚回填的折算日就被抹掉。
     */
    fun restoreSplitDates(dates: Map<String, String>, flags: Map<String, Boolean>) {
        fetchStateStore.restoreSplitDates(dates, flags)
    }

    suspend fun getDividendsBySymbol(
        symbol: String,
        forceRefresh: Boolean = false,
        batchResults: Map<String, List<DividendRecord>>? = null
    ): List<DividendRecord> {
        val normalizedSymbol = StockCodeManager.normalizeSymbol(symbol)

        if (!forceRefresh) {
            cacheReader.tryGetFromCache(normalizedSymbol)?.let { return it }

            // 上一轮所有数据源都没应答，且还在退避窗内 → 这一轮一个请求都不发，
            // 只用已经有的（内存旧值 / 库里记录）。场外基金没有批量入口，
            // 上百只失败标的每轮各重打一次就是请求风暴
            if (shouldSkipAfterFailure(
                    lastFailedAt = fetchStateStore.lastFailedAt(normalizedSymbol),
                    now = System.currentTimeMillis(),
                    ttl = computeFailureBackoff(
                        count = fetchStateStore.failureCount(normalizedSymbol),
                        everSucceeded = fetchStateStore.lastFetchedAt(normalizedSymbol) != null
                    )
                )
            ) {
                return memoryCache.get(normalizedSymbol)?.data
                    ?: dividendRecordsFromDb(dividendDao.getBySymbol(normalizedSymbol))
            }
        }

        memoryCache.recordMiss()

        val existingEntry = memoryCache.get(normalizedSymbol)
        // forceRefresh=true 时强制全量刷新，避免旧错误数据通过增量合并残留
        val isIncremental = !forceRefresh && existingEntry != null && !existingEntry.needsFullFetch()

        return try {
            // 场外基金本轮返回的空结论（若页面真的被问到）。只有带「明确无分红 + 属于本基金」
            // 标记的结论才允许清空旧自动记录，其余空结果一律保留旧值。
            val fundOutcome = AtomicReference<FundDividendFetchOutcome?>(null)
            // 库内自动记录数（与 DividendWriter 全量刷新判定同口径：非手动且 amount>0），
            // 供 fetchDividendData 的 shortfall 并集判定使用。fetchDividendData 刻意不碰 Room
            // （ConvertibleBondRoutingTest 既有契约：它本身不读写 Room），所以在这里读好传下去。
            val storedAutoCount = dividendDao.getBySymbol(normalizedSymbol)
                .count { !it.isManual && it.amount > 0 }
            // shortfall 兜底穷尽防抖标记（P2-5a）：上一次兜底穷尽且合并仍少于库内的时间戳。
            // 由这里读好传下去（fetchDividendData 本身不碰存储的读侧口径由调用方注入，
            // 与 storedAutoCount 同一模式），既给瀑布兜底做跳过判定，也是下面 cache-bust
            // 同轮去重（P2-5b）的依据。
            val shortfallExhaustedAt = fetchStateStore.lastShortfallExhaustedAt(normalizedSymbol)
            var data = fetchDividendData(
                normalizedSymbol, batchResults, fundOutcome, storedAutoCount,
                shortfallExhaustedAt = shortfallExhaustedAt
            )

            // 诊断暴露的「有效记录(5) 远少于库里(38)」「空结果但库里有 10 条」：
            // 页面可能只返回了前几行，或 CDN 把残缺页缓存住了。此处按库里自动记录数
            // 做一次 cache-bust 重抓；拿到更多记录就用新结果，仍少则交给 writer 保留旧值。
            //
            // 但「库里本来就 0 条 + 页面空」**不能**一律重抓（2026-12-15 窄改法，判据见
            // [shouldCacheBustRefetch]）：空结论出自 fhsp 自己时再问同一个源没有新信息，
            // 只白花 1 个请求（12-15 那轮 8 只空基金 = 8 次），而且 007460 那条幻影记录
            // 正是「fhsp 说无分红 → 立刻再用 fhsp 重抓 → 补回 1 条」补进来的，让对账天天报；
            // 空结论出自新浪/年度库时必须保留这次重抓 —— 它们有覆盖缺口，且可信空分支
            // 压根不问 fhsp，砍掉就等于永久漏分红（见 [shouldCacheBustRefetch] 的 KDoc）。
            val isOtcFund = StockCodeManager.isOTCFund(normalizedSymbol)
            val existingAutoCount = if (isOtcFund) {
                dividendDao.getBySymbol(normalizedSymbol).count { !it.isManual }
            } else {
                0
            }
            // P2-5b（同轮/近轮 fhsp 双问去重）：若级联 shortfall 刚问过 fhsp 且合并仍少于
            // 库内（24h 防抖窗内），这里**不再** cache-bust 重问同一个 fhsp —— 同源自问
            // 自答没有新信息，只白花 1 个请求。标记要在 fetchDividendData **之后**重读：
            // 同一轮级联里刚写下的穷尽标记（或刚因凑够被清除）必须立即可见。
            // 窗外（>24h）或从未穷尽过时保持原有判定，一字不改。
            val shortfallExhaustedRecently = isShortfallExhaustedWithinBackoff(
                lastExhaustedAt = fetchStateStore.lastShortfallExhaustedAt(normalizedSymbol),
                now = System.currentTimeMillis()
            )
            if (shouldCacheBustRefetch(
                    isOtcFund = isOtcFund,
                    fetchedCount = data.size,
                    existingAutoCount = existingAutoCount,
                    emptyConclusionSource = fundOutcome.get()?.source
                ) && !shortfallExhaustedRecently
            ) {
                val pureCode = StockCodeManager.fundRequestCode(normalizedSymbol)
                AppLogger.w(
                    "分红页记录(${data.size})少于库里自动记录($existingAutoCount)，cache-bust 重抓一次: $normalizedSymbol",
                    "DividendRepository"
                )
                val retried = try {
                    fetchFromFundApiFresh(pureCode)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    AppLogger.w("cache-bust 重抓失败，保留本次结果: ${e.message}", "DividendRepository")
                    null
                }
                if (retried != null && retried.records.size > data.size) {
                    AppLogger.i(
                        "cache-bust 重抓补回 ${retried.records.size - data.size} 条分红: $normalizedSymbol",
                        "DividendRepository"
                    )
                    data = retried.records
                    fundOutcome.set(retried)
                }
            }

            // 增量轮拿到可信空结论时也必须清：下面 mergedData 不能再把内存里的旧值合并回来。
            var trustworthyEmptyCleared = false
            if (data.isNotEmpty()) {
                writer.saveFromFetch(normalizedSymbol, data, isIncremental)
                // 展示簿记：这批记录确实是「今天抓回来的」，陈旧提示据此折算天数
                fetchStateStore.markDataFetched(normalizedSymbol)
            } else {
                // 空结果：清库前先看这次空结论是否可信。
                //
                // 真机诊断：刷新时 forceRefresh=true 走全量路径，一批基金页面「有表头但解析 0 条」
                // 曾被当成「确实无分红」，这里 deleteNonManualBySymbol 把旧记录删光并写 7 天负缓存，
                // 年化收入当场缩水；另一批标的撞 514 限流又保留旧值，于是每轮分红集合都在洗牌。
                // 上游已把「解析可疑的 0 条」改成失败（不走到这里）；此处再按页面结论分级：
                // 只有「页面明确声明暂无分红 **且** 页面确属本基金」的空结论才清空旧自动记录，
                // 其余空结果（反爬页 / 404 / title 缺失 / 非基金源）一律保留旧值。
                // 手动记录始终保留。
                //
                // **不再用 `!isIncremental` 当闸门**：增量只说明「不需要全量重建缓存」，
                // 不代表页面结论不可信。015598 的 16 条自动记录就是这么留下来的——页面明明
                // 写「暂无分红信息」且身份匹配，但内存里有 24h 内的旧缓存 → isIncremental=true
                // → 整个空结果分支被跳过，自动记录一直清不掉。可信空结论是页面给的权威答案，
                // 增量/全量都该执行；不可信空结论两种路径都保留（下面 else 分支）。
                val currentAutoCount = dividendDao.getBySymbol(normalizedSymbol).count { !it.isManual }
                val trustworthyEmpty = fundOutcome.get()?.isTrustworthyEmpty == true
                if (trustworthyEmpty) {
                    AppLogger.w(
                        "页面明确无分红且确属本基金，清理 $currentAutoCount 条旧自动记录: " +
                            "$normalizedSymbol（增量=$isIncremental）",
                        "DividendRepository"
                    )
                    dividendDao.deleteNonManualBySymbol(normalizedSymbol)
                    trustworthyEmptyCleared = true
                } else if (currentAutoCount > 0) {
                    // 展示簿记：这次确实没取到新数据，旧记录继续沿用 ——
                    // 详情页据此提示「最近一次未取到、来自 N 天前」
                    fetchStateStore.markEmptyResult(normalizedSymbol)
                    AppLogger.w(
                        "空结果无可信页面结论（结论=${fundOutcome.get()?.verdict}），" +
                            "库里 $currentAutoCount 条自动分红记录保留不清库: $normalizedSymbol",
                        "DividendRepository"
                    )
                } else {
                    AppLogger.w(
                        "空结果清理非手动分红记录: $normalizedSymbol，删除 0 条（库里本就无自动记录）",
                        "DividendRepository"
                    )
                    dividendDao.deleteNonManualBySymbol(normalizedSymbol)
                }
            }

            val mergedData = if (isIncremental && existingEntry != null && !trustworthyEmptyCleared) {
                // 增量落库后优先从 DB 读回完整记录：DB 里已包含源对自动记录的字段更正，
                // 且保留用户手动记录；DAOs 为空（纯缓存场景）时才退回缓存+增量合并。
                val dbRecords = dividendDao.getBySymbol(normalizedSymbol)
                if (dbRecords.isNotEmpty()) {
                    dividendRecordsFromDb(dbRecords)
                } else {
                    mergeDividendRecords(existingEntry.data, data)
                }
            } else {
                // 全量刷新后从数据库读取完整记录（含保留的手动记录），保证缓存与DB一致
                val dbRecords = dividendDao.getBySymbol(normalizedSymbol)
                if (dbRecords.isNotEmpty()) {
                    dividendRecordsFromDb(dbRecords)
                } else {
                    data
                }
            }

            // 侧车溯源：只在场外基金页面真的被问到（带页面指纹）时记录，
            // 记的是「当前这批自动记录最近来自哪一页」，供同指纹批量纠错使用。
            fundOutcome.get()?.let { outcome ->
                // 拆分/份额折算一旦出现就是永久事实：置位后对账会跳过这只基金的
                // 净值恒等式（折算前后「每 10 份分红」与净值差不同口径），但记录本身照常保存。
                // 同时记下最近一次折算日（只前进不回退），TTM/年度预计据此只算折算日之后的记录。
                if (outcome.hasSplit) fetchStateStore.markHasSplit(normalizedSymbol)
                outcome.splitDate?.let { fetchStateStore.markSplitDate(normalizedSymbol, it) }
                outcome.pageFingerprint?.let { fingerprint ->
                    fetchStateStore.recordProvenance(
                        DividendProvenance(
                            symbol = normalizedSymbol,
                            source = outcome.source,
                            fetchedAt = System.currentTimeMillis(),
                            pageFingerprint = fingerprint,
                            observedCode = outcome.observedCode,
                            records = outcome.records
                        )
                    )
                }
            }

            // 抓成功了就记一笔，**不管抓没抓到**。空结果也是结论，不记下来
            // 下次冷启动会再抓一遍。「抓成功」≠「抓到了」：所有数据源都没应答时
            // fetchDividendData 抛 DividendSourceUnavailableException，直接落到下面的
            // catch —— 那时一个字都不写，否则一次网络抖动会被固化成「这只没有分红」最长 7 天
            fetchStateStore.markFetched(normalizedSymbol)
            // 抓通过了就清掉失败退避标记，让它立刻回到正常的 TTL 节奏
            fetchStateStore.clearFailure(normalizedSymbol)

            memoryCache.put(
                normalizedSymbol,
                DividendCacheEntry(
                    data = mergedData,
                    timestamp = System.currentTimeMillis(),
                    lastFullFetch = if (isIncremental) existingEntry?.lastFullFetch ?: System.currentTimeMillis() else System.currentTimeMillis()
                )
            )
            memoryCache.trimIfNeeded()
            mergedData
        } catch (e: CancellationException) {
            throw e
        } catch (e: DividendIncompleteFetchException) {
            // 抓到了但比库内少：按失败处理（记失败退避、不写库、不 markFetched、不返回残缺结果），
            // 保留内存/库里的旧记录 —— 绝不把「残缺集合」当成功结论固化
            AppLogger.w(
                "分红抓取不完整[$normalizedSymbol]（有效 ${e.fetchedCount} 条 < 库内 ${e.storedCount} 条），" +
                    "按失败处理并保留旧值",
                "DividendRepository"
            )
            fetchStateStore.markFailed(normalizedSymbol)
            memoryCache.get(normalizedSymbol)?.data
                ?: dividendRecordsFromDb(dividendDao.getBySymbol(normalizedSymbol))
        } catch (e: DividendSourceUnavailableException) {
            // 所有数据源都没应答：只记失败退避，**不写** markFetched —— 那会把一次
            // 网络抖动固化成「这只没有分红」最长 7 天，界面还一声不吭
            AppLogger.w(
                "分红数据源未应答[$normalizedSymbol]，退避中不再重打: ${e.message}",
                "DividendRepository"
            )
            fetchStateStore.markFailed(normalizedSymbol)
            memoryCache.get(normalizedSymbol)?.data
                ?: dividendRecordsFromDb(dividendDao.getBySymbol(normalizedSymbol))
        } catch (e: Exception) {
            AppLogger.e("获取分红数据失败: ${e.message}", e, "DividendRepository")
            // 抓不回来也不该让已入库的分红凭空消失：内存有旧值用旧值，没有就退回
            // 数据库记录（离线/限流时 24h TTL 刚过期的常见场景）
            memoryCache.get(normalizedSymbol)?.data
                ?: dividendRecordsFromDb(dividendDao.getBySymbol(normalizedSymbol))
        }
    }

    /**
     * 批量取多只标的的分红记录（日历/详情一次生成用）。
     *
     * 先用一次 `IN` 查询把内存/数据库能覆盖的标的一次拿齐，只有「连过期数据都没有」的
     * 标的才回落到逐符号抓取——回落路径就是 [getDividendsBySymbol] 本身，因此 TTL、失败
     * 退避、空结果 vs 无数据等语义与逐 symbol 完全一致。
     *
     * 返回的 key 是调用方传入的原始 symbol，方便直接按 `asset.symbol` 取值。
     *
     * ⚠️ **「这个 symbol 没出现在返回值里」与「它出现在返回值里但是空列表」都不代表
     * 「它真的没有分红」**：前者是本方法 catch 住了单只异常，后者最常见的原因是
     * [getDividendsBySymbol] 内所有数据源都没应答（它不抛异常，直接返回空并 markFailed）。
     * 要区分「没问到」与「确实没有」，调用方必须再调 [batchFailedSymbols] —— 它把这两类
     * 都算进「没问到」，与 [wasLastFetchFailed] 同一口径。
     */
    suspend fun getDividendRecordsBatch(symbols: List<String>): Map<String, List<DividendRecord>> {
        val distinct = symbols.distinct()
        if (distinct.isEmpty()) return emptyMap()
        // 走公开成员而不是 cacheReader：保留「调用方可整体替换批量读」的既有行为（含单测桩）
        val cached = getCachedAllowingStaleBatch(distinct, primeCache = false)
        val out = LinkedHashMap<String, List<DividendRecord>>(distinct.size)
        for (symbol in distinct) {
            val records = cached[StockCodeManager.normalizeSymbol(symbol)]
            if (records != null) {
                out[symbol] = records
                continue
            }
            try {
                out[symbol] = getDividendsBySymbol(symbol)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // 单只失败只影响它自己：与逐 symbol 循环里的 try/catch 行为一致。
                // 刻意**不**往 out 里塞 emptyList() 冒充成功 —— 那会和「真的没分红」
                // 混回一起；失败的标的由 batchFailedSymbols 按「缺席」判出来
                AppLogger.w("批量读取分红失败[$symbol]，按无记录处理: ${e.message}", "DividendRepository")
            }
        }
        return out
    }

    /**
     * 调一个数据源：应答过就置位 [answered] 并返回数据（**可以是空列表**），
     * 没应答就记一条警告返回空。用累加器而不是返回值，是因为成员函数改不到调用方的
     * 局部变量，而「本轮有没有人应答过」是所有数据源的共同结论。
     */
    private suspend fun fetchSource(
        sourceName: String,
        code: String,
        answered: AtomicBoolean,
        block: suspend () -> List<DividendRecord>
    ): List<DividendRecord> = try {
        recordSourceSegment(sourceName)
        block().also { answered.set(true) }
    } catch (e: CancellationException) {
        throw e
    } catch (e: DividendSourceUnavailableException) {
        AppLogger.w("${sourceName}分红源未应答[$code]: ${e.message}", "DividendRepository")
        emptyList()
    }

    // ==========================================================================
    // 分红级联「每源分段计数」（2026-12-21，纯观测）
    //
    // 从前只能从逐标的 WARN 里肉眼看「这一轮新浪基金打了几次、东财年度库兜了几次」，
    // 一轮 100+ 标的根本还原不出来。这里只在每个源真正发起时 +1，轮次收尾读一次并清零。
    // 计数器**不参与**任何抓取 / 退避 / 缓存决策，读空也只是少一行数字。
    // ==========================================================================
    private val sourceSegmentCounts =
        java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicInteger>()

    private fun recordSourceSegment(source: String) {
        sourceSegmentCounts
            .getOrPut(source) { java.util.concurrent.atomic.AtomicInteger(0) }
            .incrementAndGet()
    }

    /**
     * 读并清零本轮各源分段计数（只观测）。
     *
     * 返回 `源名=发起次数`，次数为 0 的源不列出（避免固定输出一串 0）。
     * 读即清零的语义与 [FundDividendApiService] 的 514 信号一致：一轮一次，不累计跨轮。
     */
    internal fun consumeSourceSegmentCounts(): Map<String, Int> {
        val out = LinkedHashMap<String, Int>()
        sourceSegmentCounts.forEach { (source, counter) ->
            val count = counter.getAndSet(0)
            if (count > 0) out[source] = count
        }
        return out
    }

    internal suspend fun fetchFromFundApiFresh(fundCode: String): FundDividendFetchOutcome =
        sourceFetcher.fetchFromFundApiFresh(fundCode)

    /**
     * @param fundOutcomeOut 场外基金源若真的应答过，把它的完整结论写到这里，
     *        供 [getDividendsBySymbol] 判断空结果能否清空旧自动记录。
     */
    internal suspend fun fetchDividendData(
        normalizedSymbol: String,
        batchResults: Map<String, List<DividendRecord>>?,
        fundOutcomeOut: AtomicReference<FundDividendFetchOutcome?>? = null,
        /**
         * 库内该标的自动记录数（DividendWriter 同口径：非手动且 amount>0）。
         * 由调用方读好传进来（本函数刻意不碰 Room）。默认 0 时 shortfall 判定恒不命中，
         * 行为与从前一字不差 —— 既有测试与单标的调用无需改动。
         */
        storedAutoCount: Int = 0,
        /**
         * 最近一次「shortfall 兜底穷尽且合并仍少于库内」的时间戳（P2-5a 防抖）。
         * 由调用方从 [DividendFetchStateStore] 读好传进来；null 表示从未穷尽过。
         * 24h 防抖窗内再 shortfall 时直接按「不 shortfall」处理（瀑布短路照旧），
         * 不再重发兜底请求。
         */
        shortfallExhaustedAt: Long? = null
    ): List<DividendRecord> {
        // 批量预取优先。[prefetchDividendsBatch] 已经用少量请求把这批标的问完了，
        // 命中就直接用，省掉逐条的级联（ETF 空手还要顺序试三种代码格式，再 3 个请求）
        val prefetched = batchResults?.get(normalizedSymbol)

        // 有条目 ⇔ 这个标的参与过东财批量查询（场外基金与批量失败时无条目，行为不变）。
        // 批量说没有的标的，级联里跳过重复问东财那一步，但保留 Sina 兜底 ——
        // 那是独立的第二来源，不能因为合并了请求就把它一起省掉
        val eastmoneyAnswered = prefetched != null

        // fund_ 前缀必须在这里剥掉。extractPureCode 只认 sh/sz/bj，不认 fund_，
        // 不剥的话 stockCode 会带着 "fund_" 传下去，于是 isOTCFundCode / isETF 全部判错，
        // 最后拿着 "fund_004502" 去请求接口——场外基金的分红永远抓不到，而且失败是静默的
        val pureSymbol = StockCodeManager.stripFundPrefix(normalizedSymbol)
        // 请求码统一走 fundRequestCode（大小写不敏感）：SH515080 这类大写前缀也必须剥成纯数字。
        val stockCode = StockCodeManager.fundRequestCode(normalizedSymbol)
        // 剥完前缀还不够：fund_ 本身就是「场外份额」的显式标记，但 400030 / 420102
        // 落在 400/420 号段，isOTCFundCode 按号段认不出它们。不把前缀算进场外判定，
        // 这些真基金会被送进东财 + 新浪股票接口，而场外基金的分红只在天天基金有
        val isOTCFund = StockCodeManager.isOTCFund(normalizedSymbol)
        val isEtf = !StockCodeManager.hasFundPrefix(normalizedSymbol) &&
            StockCodeManager.isETF(pureSymbol)

        // 场内交易型基金：含 ETF 与「非 ETF 的场内基金」（REITs 508xxx、封闭式基金 500/501xxx），
        // 以及 LOF（16xxxx/18xxxx）。它们的分红/收益分配只在天天基金有，
        // 东财股票分红报告与 Sina 都不覆盖。从前只把 isEtf 当门槛，导致 REIT 永远到不了
        // 基金分红源、静默显示 0 并被 7 天负缓存固化（见 sh508085）。
        val category = StockCodeManager.classifyCode(pureSymbol)
        val isExchangeFund = isEtf || (!StockCodeManager.hasFundPrefix(normalizedSymbol) &&
            (category == StockCodeManager.CodeCategory.EXCHANGE_FUND ||
                category == StockCodeManager.CodeCategory.LOF))

        // 批量结果只对**股票**短路：场内基金的批量来自东财股票分红报告，而基金分红
        // 主源已经改成新浪基金 JSON（覆盖 ETF/REIT/LOF），不能被一份覆盖面更窄的
        // 批量结果抢先返回。场外基金本来就不进批量。
        //
        // shortfall 并集兜底（2027-01-02）：批量答案非空但**少于库内自动记录**（东财分红
        // 报告只覆盖部分年份/行级丢行）时不再整批短路，落下去走东财逐条 + 新浪股票
        // 补抓合并 —— 否则「批量抓 N 条 vs 库内 M 条」会与基金瀑布同款地长期漏抓。
        // 判定不命中时照旧短路，零额外请求。每源只问一次，不做循环补抓。
        var shortfallPrefetched: List<DividendRecord>? = null
        if (prefetched != null && prefetched.isNotEmpty() && !isOTCFund && !isExchangeFund) {
            if (!shouldCascadeFallbackOnShortfall(prefetched.size, storedAutoCount)) {
                return prefetched
            }
            // P2-5a 防抖：24h 内兜底已穷尽（每源问过一遍也没凑够库内数）→ 不再重发兜底请求；
            // 但也不能把残缺的批量答案当成功返回（抓不到就报失败，绝不返回比库内更少）
            if (isShortfallExhaustedWithinBackoff(shortfallExhaustedAt, System.currentTimeMillis())) {
                throw DividendIncompleteFetchException(
                    symbol = normalizedSymbol,
                    fetchedCount = prefetched.size,
                    storedCount = storedAutoCount
                )
            }
            shortfallPrefetched = prefetched
            AppLogger.i(
                "批量预取记录(${prefetched.size})少于库内自动记录($storedAutoCount)，" +
                    "触发单标的兜底补抓: $normalizedSymbol",
                "DividendRepository"
            )
        }

        // 「本轮有没有任何一个数据源应答过」。只要有一个应答，空结果就是有效结论
        // （该写负缓存）；一个都没应答说明是网络/限流问题，上抛让调用方什么都不写。
        //
        // A19 修复（阻断）：东财批量只覆盖股票/场外基金的分红报告，场内基金（ETF/REIT/LOF）
        // 的分红**不在**东财股票分红报告里。因此标的「在批量里且返回空」对场内基金
        // **不代表**它没分红——批量预取本来就不问它的基金源。只有「东财确实是该标的的
        // 权威来源（股票）且批量已应答」才预置 answered=true；场内基金一律留空。
        val answered = AtomicBoolean(eastmoneyAnswered && !isExchangeFund)

        var data: List<DividendRecord> = when {
            // 基金（场外 + ETF/REIT/LOF/封基）：新浪基金 JSON → 东财年度库 → fhsp。
            // 两条链路的分工见 [fetchFundDividendCascade]。
            isOTCFund || isExchangeFund ->
                fetchFundDividendCascade(
                    stockCode, isExchangeFund, fundOutcomeOut, storedAutoCount,
                    bookkeepingSymbol = normalizedSymbol,
                    shortfallExhaustedAt = shortfallExhaustedAt
                )
                    .also { answered.set(true) }
            // shortfall 模式下批量答案只是「部分正确」，不能当空结论用 —— 必须逐条重问东财
            eastmoneyAnswered && shortfallPrefetched == null -> emptyList()
            else -> fetchSource("东方财富", stockCode, answered) { fetchFromEastmoney(stockCode) }
        }

        if (shortfallPrefetched != null) {
            // shortfall 并集（股票路径）：东财逐条（上一步）→（仍不足再）新浪股票，
            // 每源只问一次；凑够库内数即跳过后续源。合并走 mergeDividendRecords
            // （同 symbol+除息日收敛为一条，与批量 distinctBy{exDividendDate}、
            // writer 同日合并同一口径）。合并结果仍少于库内时在收口处统一抛
            // DividendIncompleteFetchException（抓不到就报失败，绝不返回比库内更少）。
            var merged = mergeDividendRecords(shortfallPrefetched, data)
            // P2-6 可观测性：同日金额两侧都非空且相对差 >1% 时告警（含 symbol/日期/两值）。
            // 只告警不改值——同日收敛语义仍是「并入源为准」。
            findAmountConflicts(shortfallPrefetched, data).forEach { conflict ->
                AppLogger.w(
                    "股票分红 shortfall 同日金额差异（保留并入源为准）: $normalizedSymbol $conflict",
                    "DividendRepository"
                )
            }
            if (merged.size < storedAutoCount && !isOTCFund && !isExchangeFund) {
                val market = StockCodeManager.getMarketPrefix(pureSymbol)
                val sina = fetchSource("新浪", stockCode, answered) { fetchFromSina(stockCode, market) }
                if (sina.isNotEmpty()) {
                    findAmountConflicts(merged, sina).forEach { conflict ->
                        AppLogger.w(
                            "股票分红 shortfall 同日金额差异（保留并入源为准）: $normalizedSymbol $conflict",
                            "DividendRepository"
                        )
                    }
                    merged = mergeDividendRecords(merged, sina)
                }
            }
            AppLogger.i(
                "批量预取 shortfall 合并完成：主源 ${shortfallPrefetched.size} 条 → " +
                    "合并 ${merged.size} 条: $normalizedSymbol",
                "DividendRepository"
            )
            // P2-5a 防抖簿记：凑够库内数 → 清除标记（下次 shortfall 立即恢复兜底）；
            // 仍少于库内 → 记穷尽时间戳（24h 内不再重发兜底请求）
            if (merged.size >= storedAutoCount) {
                fetchStateStore.clearShortfallExhausted(normalizedSymbol)
            } else {
                fetchStateStore.markShortfallExhausted(normalizedSymbol)
            }
            data = merged
        } else if (data.isEmpty() && !isOTCFund && !isExchangeFund) {
            val market = StockCodeManager.getMarketPrefix(pureSymbol)
            data = fetchSource("新浪", stockCode, answered) { fetchFromSina(stockCode, market) }
        }

        if (!answered.get()) {
            throw DividendSourceUnavailableException(
                "分红数据源全部未应答[$normalizedSymbol]（场外=$isOTCFund ETF=$isEtf 场内=$isExchangeFund 批量=$eastmoneyAnswered）"
            )
        }

        // 抓不到就报失败，绝不返回比库内更少的记录（2027-01-02 口径）：
        // 有库内自动记录时，非可信空的「结果少于库内」一律抛失败 —— 上层保留旧值并记失败退避，
        // 不 markFetched、不写残缺结果、不把残缺集合当成下一轮基线。
        val trustworthyEmpty = fundOutcomeOut?.get()?.isTrustworthyEmpty == true
        if (shouldFailIncompleteFetch(data.size, storedAutoCount, trustworthyEmpty)) {
            throw DividendIncompleteFetchException(
                symbol = normalizedSymbol,
                fetchedCount = data.size,
                storedCount = storedAutoCount
            )
        }

        return data
    }

    /**
     * 基金分红链：新浪基金 JSON → 东财年度库 → fhsp。
     *
     * ## 空结论的判定（用户已拍板的口径）
     *
     * 新浪对不存在的代码也返回 `fh:[]`，**不能单独当「确实没分红」**。只有三条同时成立
     * 才返回可信空结论（[FundDividendFetchOutcome.isTrustworthyEmpty]）：
     * 新浪空、基金档案接口确认该代码存在、东财年度库该基金无记录。
     * 任一不成立就继续落 fhsp；最终仍无可信结论时抛 [DividendSourceUnavailableException]，
     * 让仓库层保留旧值、不写负缓存、不清库。
     *
     * ## 同日金额的「位置性语义」（P2-4 复查已明说，当前接受）
     *
     * shortfall 并集的同日收敛是「金额以并入源为准」，而并入顺序就是瀑布顺位 —— 这是
     * **位置性**而非权威性语义：fhsp 排在最后并入，所以它给出的金额不会被后续源覆盖
     * （权威值安全）；但年度库 / 扶摇排在新浪之后，它们会把新浪的同日金额覆盖掉。
     * 若上游确认某源金额更权威，应显式声明优先级而不是依赖现在的排列顺序。
     *
     * @param onExchange 场内份额（ETF/REIT/LOF）：新浪日期优先取 `*_cn`；场外取 `*_cw`。
     * @param bookkeepingSymbol shortfall 防抖标记（P2-5a）的簿记键：必须是**规范化 symbol**
     *        （与 [DividendFetchStateStore] 其它键同口径），不是这里的请求码 fundCode。
     * @param shortfallExhaustedAt 最近一次兜底穷尽的时间戳（调用方读好传入；null=从未穷尽），
     *        24h 防抖窗内再 shortfall 时按「不 shortfall」处理。
     */
    private suspend fun fetchFundDividendCascade(
        fundCode: String,
        onExchange: Boolean,
        fundOutcomeOut: AtomicReference<FundDividendFetchOutcome?>?,
        /**
         * 库内该基金自动记录数（DividendWriter 同口径）。>主源条数时启用 shortfall
         * 并集兜底；默认 0 时判定恒不命中，瀑布短路行为与从前一字不差。
         */
        storedAutoCount: Int = 0,
        bookkeepingSymbol: String = fundCode,
        shortfallExhaustedAt: Long? = null
    ): List<DividendRecord> {
        // 1. 新浪基金分红（主源）
        var sinaAnsweredEmpty = false
        var sinaHasSplit = false
        var sinaSplitDate: String? = null
        //
        // shortfall 并集累积器（2027-01-02，结构性根因修复）：主源非空但少于库内自动
        // 记录时（新浪 JSON 行级静默丢行 vs 库内全量多来自 fhsp 年代），不再逐源短路
        // return，而是把后续每个非空源按既有同日收敛口径并入（mergeDividendRecords，
        // 与批量 distinctBy{exDividendDate} / writer 同日合并同一口径），凑够库内数即
        // 提前收口（shouldStopShortfallMerge）。每源只问一次，不做循环补抓。
        // 合并结果仍少于库内时在 fetchDividendData 收口处统一抛失败（抓不到就报失败，
        // 绝不返回比库内更少）；writer 的「只 upsert 不删库」仍作为纵深防御保留。
        var shortfallMerged: List<DividendRecord>? = null
        var shortfallPrimaryCount = 0

        fun mergedOutcome(records: List<DividendRecord>): FundDividendFetchOutcome =
            FundDividendFetchOutcome(
                records = records,
                verdict = FundDividendPageVerdict.HAS_RECORDS,
                identity = SourceIdentity.MATCH,
                observedCode = fundCode,
                source = SOURCE_SINA_FUND,
                hasSplit = sinaHasSplit,
                splitDate = sinaSplitDate
            )

        /**
         * P2-5a 防抖簿记：shortfall 并集收口时结算防抖标记。
         * 凑够库内数 → 清除标记（下次 shortfall 立即恢复兜底）；
         * 仍少于库内 → 记穷尽时间戳（[SHORTFALL_RETRY_BACKOFF_MS] 内不再重发兜底请求）。
         */
        fun settleShortfallBookkeeping(union: List<DividendRecord>) {
            if (union.size >= storedAutoCount) {
                fetchStateStore.clearShortfallExhausted(bookkeepingSymbol)
            } else {
                fetchStateStore.markShortfallExhausted(bookkeepingSymbol)
            }
        }

        try {
            recordSourceSegment("新浪基金")
            val sina = fetchFromSinaFund(fundCode, onExchange)
            sinaHasSplit = sina.hasSplit
            sinaSplitDate = sina.splitDate
            if (sina.records.isNotEmpty()) {
                if (shouldCascadeFallbackOnShortfall(sina.records.size, storedAutoCount)) {
                    // P2-5a 防抖：24h 内兜底已穷尽 → 不再重发兜底请求（只回主源，零额外请求）；
                    // 少于库内的残缺结果会在 fetchDividendData 收口处统一按失败抛出
                    if (isShortfallExhaustedWithinBackoff(shortfallExhaustedAt, System.currentTimeMillis())) {
                        fundOutcomeOut?.set(
                            FundDividendFetchOutcome(
                                records = sina.records,
                                verdict = FundDividendPageVerdict.HAS_RECORDS,
                                identity = SourceIdentity.MATCH,
                                observedCode = fundCode,
                                source = SOURCE_SINA_FUND,
                                hasSplit = sina.hasSplit,
                                splitDate = sina.splitDate
                            )
                        )
                        return sina.records
                    }
                    AppLogger.i(
                        "基金分红主源记录(${sina.records.size})少于库内自动记录($storedAutoCount)，" +
                            "触发多源并集兜底: $fundCode",
                        "DividendRepository"
                    )
                    shortfallPrimaryCount = sina.records.size
                    shortfallMerged = sina.records
                } else {
                    fundOutcomeOut?.set(
                        FundDividendFetchOutcome(
                            records = sina.records,
                            verdict = FundDividendPageVerdict.HAS_RECORDS,
                            identity = SourceIdentity.MATCH,
                            observedCode = fundCode,
                            source = SOURCE_SINA_FUND,
                            hasSplit = sina.hasSplit,
                            splitDate = sina.splitDate
                        )
                    )
                    return sina.records
                }
            } else {
                sinaAnsweredEmpty = true
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: DividendSourceUnavailableException) {
            AppLogger.w("新浪基金分红源未应答[$fundCode]: ${e.message}", "DividendRepository")
        }

        // 2. 东财年度库（兜底 + 对账）
        var annualAnswered = false
        var annualNoRecord = false
        try {
            recordSourceSegment("东财年度库")
            val annual = fetchFromEastmoneyAnnual(fundCode)
            annualAnswered = true
            if (annual.records.isNotEmpty()) {
                val merged = shortfallMerged
                if (merged == null) {
                    fundOutcomeOut?.set(
                        FundDividendFetchOutcome(
                            records = annual.records,
                            verdict = FundDividendPageVerdict.HAS_RECORDS,
                            identity = SourceIdentity.MATCH,
                            observedCode = fundCode,
                            source = SOURCE_ANNUAL,
                            hasSplit = sinaHasSplit,
                            splitDate = sinaSplitDate
                        )
                    )
                    return annual.records
                }
                // shortfall 并集：并入年度库继续，不短路。
                // 每源明细日志降 DEBUG（降噪，2027-01-02 复查 P3）：触发与收口各留一条 INFO
                // 已足以还原一轮兜底，中间每源一条 INFO 会让每基金每轮 4-5 条、整轮刷屏。
                val union = mergeDividendRecords(merged, annual.records)
                shortfallMerged = union
                AppLogger.d(
                    "基金分红并集兜底：并入东财年度库 ${annual.records.size} 条 → " +
                        "合并 ${union.size} 条: $fundCode",
                    "DividendRepository"
                )
                if (shouldStopShortfallMerge(union.size, storedAutoCount)) {
                    settleShortfallBookkeeping(union)
                    fundOutcomeOut?.set(mergedOutcome(union))
                    return union
                }
            }
            annualNoRecord = !annual.codeFound
        } catch (e: CancellationException) {
            throw e
        } catch (e: DividendSourceUnavailableException) {
            AppLogger.w("东财年度分红库未应答[$fundCode]: ${e.message}", "DividendRepository")
        }

        // 3. 扶摇（第三顺位，仅在用户配置了 Key 时参与；未配置时零请求、零日志）
        //
        // 已知整只基金缺失（110011 返回 0 条），所以空记录**不能**作为可信空依据，
        // 只允许「有则用、无则继续落 fhsp」。
        if (isFuyaoConfigured()) {
            recordSourceSegment("扶摇")
            when (val fuyao = fetchFromFuyao(fundCode, onExchange)) {
                is FuyaoFetchOutcome.Success -> {
                    if (fuyao.records.isNotEmpty()) {
                        val merged = shortfallMerged
                        if (merged == null) {
                            fundOutcomeOut?.set(
                                FundDividendFetchOutcome(
                                    records = fuyao.records,
                                    verdict = FundDividendPageVerdict.HAS_RECORDS,
                                    identity = SourceIdentity.MATCH,
                                    observedCode = fundCode,
                                    source = SOURCE_FUYAO,
                                    hasSplit = sinaHasSplit,
                                    splitDate = sinaSplitDate
                                )
                            )
                            return fuyao.records
                        }
                        // shortfall 并集：并入扶摇继续，不短路（每源明细日志降 DEBUG，同年度库）
                        val union = mergeDividendRecords(merged, fuyao.records)
                        shortfallMerged = union
                        AppLogger.d(
                            "基金分红并集兜底：并入扶摇 ${fuyao.records.size} 条 → " +
                                "合并 ${union.size} 条: $fundCode",
                            "DividendRepository"
                        )
                        if (shouldStopShortfallMerge(union.size, storedAutoCount)) {
                            settleShortfallBookkeeping(union)
                            fundOutcomeOut?.set(mergedOutcome(union))
                            return union
                        }
                    }
                }
                FuyaoFetchOutcome.RateLimited -> Unit  // 已进入被动退避，本轮静默回落
                FuyaoFetchOutcome.Backoff -> Unit
                FuyaoFetchOutcome.Unconfigured -> Unit  // 双重保险：外层已判过 Key
                is FuyaoFetchOutcome.Failed ->
                    AppLogger.w("扶摇分红未应答[$fundCode]: ${fuyao.reason}", "DividendRepository")
            }
        }

        // 4. 可信空：三条同时成立
        //
        // shortfall 并集模式下（shortfallMerged != null ⇒ 新浪非空 ⇒ sinaAnsweredEmpty=false）
        // 本分支天然不可达，无需额外守卫。
        var profileExists: Boolean? = null
        if (sinaAnsweredEmpty && annualAnswered && annualNoRecord) {
            profileExists = try {
                fundProfileExists(fundCode)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            }
            if (profileExists == true) {
                fundOutcomeOut?.set(
                    FundDividendFetchOutcome(
                        records = emptyList(),
                        verdict = FundDividendPageVerdict.NO_DIVIDEND_DECLARED,
                        identity = SourceIdentity.MATCH,
                        observedCode = fundCode,
                        source = SOURCE_SINA_FUND,
                        hasSplit = sinaHasSplit,
                        splitDate = sinaSplitDate
                    )
                )
                AppLogger.i(
                    "基金分红确认为空（新浪空 + 档案存在 + 年度库无记录）: $fundCode",
                    "DividendRepository"
                )
                return emptyList()
            }
            if (FundMobileGuard.isQuarantined() ||
                HostTrafficGate.isBlocked(HostTrafficGate.HOST_FUND_MOBILE)
            ) {
                // 2027-01-02 诊断：59 次「档案接口=null」里绝大多数是移动端 IP 配额串号（161226）
                // 或同域熔断后的预期跳过——请求已不再发出，这里降为 DEBUG 且不再混用
                // 「档案接口=null」字样，避免和真正的档案接口失败（下面 WARN）混为一谈。
                AppLogger.d(
                    "基金分红空结果暂缓确认（移动端串号静默窗/同域熔断中，已跳过档案确认），继续落 fhsp: $fundCode",
                    "DividendRepository"
                )
            } else {
                AppLogger.w(
                    "基金分红空结果无法确认（档案接口=$profileExists），继续落 fhsp: $fundCode",
                    "DividendRepository"
                )
            }
        }

        // 5. 最后一道：保留现有 fhsp HTML 链路（含熔断/退避/身份校验）
        try {
            recordSourceSegment("fhsp")
            val outcome = if (onExchange) {
                fetchFromFundApiForETF(fundCode)
            } else {
                fetchFromFundApi(fundCode)
            }
            val merged = shortfallMerged
            if (merged != null) {
                // shortfall 并集：fhsp 是最后一个源，问完即收口（每源明细日志降 DEBUG）
                val union = if (outcome.records.isNotEmpty()) {
                    val u = mergeDividendRecords(merged, outcome.records)
                    AppLogger.d(
                        "基金分红并集兜底：并入 fhsp ${outcome.records.size} 条 → " +
                            "合并 ${u.size} 条: $fundCode",
                        "DividendRepository"
                    )
                    u
                } else {
                    merged
                }
                // fhsp 真有应答时保留它的页面指纹/溯源（records 换成并集），否则回挂主源结论
                settleShortfallBookkeeping(union)
                fundOutcomeOut?.set(
                    if (outcome.records.isNotEmpty()) outcome.copy(records = union)
                    else mergedOutcome(union)
                )
                AppLogger.i(
                    "基金分红并集兜底完成：主源 $shortfallPrimaryCount 条 → 合并 ${union.size} 条: $fundCode",
                    "DividendRepository"
                )
                return union
            }
            fundOutcomeOut?.set(outcome)
            if (outcome.records.isNotEmpty() || outcome.isTrustworthyEmpty) {
                return outcome.records
            }
            AppLogger.w(
                "fhsp 空结论不可信（verdict=${outcome.verdict} identity=${outcome.identity}），保留旧值: $fundCode",
                "DividendRepository"
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: DividendSourceUnavailableException) {
            AppLogger.w("天天基金分红源未应答[$fundCode]: ${e.message}", "DividendRepository")
        }

        // 5→6. shortfall 并集的最终收口：fhsp 未应答（限流/熔断/异常）时也必须把已合并的
        // 并集返回 —— 不能落到下面的「无任何可信结论」把主源结果整个丢掉重抓。
        shortfallMerged?.let { union ->
            settleShortfallBookkeeping(union)
            fundOutcomeOut?.set(mergedOutcome(union))
            AppLogger.i(
                "基金分红并集兜底完成：主源 $shortfallPrimaryCount 条 → 合并 ${union.size} 条: $fundCode",
                "DividendRepository"
            )
            return union
        }

        // 6. 没有一个可信结论：抛未应答，绝不能把空结果固化成「确实没分红」
        throw DividendSourceUnavailableException(
            "基金分红无任何可信结论[$fundCode]（新浪空=$sinaAnsweredEmpty 年度库空=$annualNoRecord 档案=$profileExists 场内=$onExchange）"
        )
    }

    // 数据源访问保留为成员方法：既有单测用 spyk 桩掉 fetchFromSina / fetchFromFundApiForETF
    // 来验证路由，成员方法委托给 DividendSourceFetcher，公开与 internal 权限不变。
    // internal（与同文件其它源访问方法一致，仅测试可见）：shortfall 股票补抓的单标的
    // 路由回归要用 spyk 桩掉它来断言「批量 shortfall → 逐条东财兜底」的调用次数。
    internal suspend fun fetchFromEastmoney(stockCode: String): List<DividendRecord> =
        sourceFetcher.fetchFromEastmoney(stockCode)

    internal suspend fun fetchFromSinaFund(
        fundCode: String,
        onExchange: Boolean
    ): SinaFundDividendResult = sourceFetcher.fetchFromSinaFund(fundCode, onExchange)

    internal suspend fun fetchFromEastmoneyAnnual(fundCode: String): AnnualDividendLookup =
        sourceFetcher.fetchFromEastmoneyAnnual(fundCode)

    internal suspend fun fundProfileExists(fundCode: String): Boolean? =
        sourceFetcher.fundProfileExists(fundCode)

    internal fun isFuyaoConfigured(): Boolean = sourceFetcher.isFuyaoConfigured()

    internal suspend fun fetchFromFuyao(
        fundCode: String,
        onExchange: Boolean
    ): FuyaoFetchOutcome = sourceFetcher.fetchFromFuyao(fundCode, onExchange)

    internal suspend fun fetchFromFundApiForETF(fundCode: String): FundDividendFetchOutcome =
        sourceFetcher.fetchFromFundApiForETF(fundCode)

    internal suspend fun fetchFromSina(stockCode: String, market: String): List<DividendRecord> =
        sourceFetcher.fetchFromSina(stockCode, market)

    // internal（仅测试可见）：可转债路由回归要断言「真场外基金仍走天天基金」，
    // 用 spyk 桩住本成员即可，不必构建 DividendSourceFetcher 的网络依赖。
    internal suspend fun fetchFromFundApi(fundCode: String): FundDividendFetchOutcome =
        sourceFetcher.fetchFromFundApi(fundCode)

// ==========================================================================
// §7 写库（委托 DividendWriter）
// ==========================================================================

    suspend fun saveDividends(symbol: String, records: List<DividendRecord>) {
        writer.saveDividends(symbol, records)
    }

    /**
     * 手动添加或更新分红记录。用于用户纠错。
     * @return 保存后的 Dividend id
     */
    suspend fun saveManualDividend(dividend: Dividend): Long = writer.saveManualDividend(dividend)

    /** 手动删除分红记录 */
    suspend fun deleteManualDividend(id: Int, symbol: String) {
        writer.deleteManualDividend(id, symbol)
    }

    /** 获取数据库中某资产的手动/自动分红记录（原始 Dividend 实体） */
    suspend fun getDbDividendsBySymbol(symbol: String): List<Dividend> =
        dividendDao.getBySymbol(StockCodeManager.normalizeSymbol(symbol))

// ==========================================================================
// §8 prefetchDividends（按 SyncBudget 预算的预取编排）
// 与 §2 的批量预取并存：这版按调用方传入的预算跳过后续代码、超时不写缓存
// （「抓过且没有分红」的结论留空，之后按需抓取再补，不丢数据）。
// 互斥分工（2027-01-01 补记）：本节的互斥闸与预算只覆盖经由 DividendPrefetchBudgetScheduler
// 的预取轮次（前台刷新 / 日历预取 / Worker 补齐共用一把闸）；§2 的批量预取**不经这把闸**——
// 它既是本节每轮的第一步（结果按次返回、无共享字段，见 §2 KDoc），也被收入计算路径
// （DividendIncomeLoader）直接调用。分工上 §2 只管「少量请求问完整批」，
// 本节管轮次编排（互斥、预算、重排、限流汇总）。
// ==========================================================================

    /**
     * 老入口：逐条抓一批标的的分红（内部先跑一次 [prefetchDividendsBatch] 批量预取）。
     *
     * 先批量再逐条是这次修复的核心：刷新按钮（forceRefresh=true）从前完全绕开批量预取，
     * 每个标的各打一遍完整级联，59 个标的打出 250~400 个请求 —— 就是用户看到的
     * 「按了刷新就闪退」。
     *
     * 整段强制跑在 [Dispatchers.IO] 上：调用方可能是 `viewModelScope`
     * （`Dispatchers.Main.immediate`），52 个代码的协程启动与续体挤在主线程
     * Looper 里，就是「点刷新黑屏、日志还全静默」的直接原因之一。
     *
     * @param timeBudgetMs 本阶段的时间预算（毫秒），<=0 表示不设限。
     *        超时后跳过的代码不写缓存，「抓过且没有分红」的结论留空，之后按需抓取时还会补上。
     */
    suspend fun prefetchDividends(
        symbols: List<String>,
        forceRefresh: Boolean = false,
        timeBudgetMs: Long = 0L
    ) {
        prefetchScheduler.prefetch(
            symbols = symbols,
            forceRefresh = forceRefresh,
            timeBudgetMs = timeBudgetMs,
            prefetchBatch = { batchSymbols, batchForce -> prefetchDividendsBatch(batchSymbols, batchForce) },
            fetchSingle = { symbol, force, batchResults ->
                getDividendsBySymbol(symbol, force, batchResults)
            },
            onOtcRateLimited = { _otcRateLimitedThisCycle = true },
            // 每源分段计数（读即清零）：只拼一行文本，不参与任何抓取/退避决策
            sourceSegments = {
                consumeSourceSegmentCounts()
                    .entries
                    .sortedByDescending { it.value }
                    .joinToString(",") { "${it.key}=${it.value}" }
            }
        )
    }

}

/**
 * 某标的分红数据的「新鲜度」快照（纯展示，不参与任何抓取 / 缓存 / 退避判定）。
 *
 * @param lastDataAt 最近一次真正抓到**非空**分红并写库的时间
 * @param lastMissedAt 最近一次「源返回空结果、沿用库内旧记录」的时间
 */
data class DividendDataFreshness(
    val lastDataAt: Long?,
    val lastMissedAt: Long?
)

/**
 * 从一次 [DividendRepository.getDividendRecordsBatch] 的结果里挑出「**没问到**」的标的。
 *
 * ## 为什么需要它
 *
 * 批量读的分红结果里，「单只失败」和「确实没有分红」是**同形**的：
 * - 本方法 catch 到单只异常 → 该 symbol 干脆不出现在 map 里；
 * - 更常见的是 [DividendRepository.getDividendsBySymbol] 内部所有数据源都没应答，
 *   它不抛异常、直接返回空列表（只 markFailed），于是 map 里是 `symbol -> []`。
 *
 * 消费端若直接 `recordsBySymbol[symbol].orEmpty()` 按 0 条渲染，就等于把「没问到」
 * 说成「该标的没有分红」—— 日历上那几格分红静默消失，而仓库口径（见
 * [DividendSourceUnavailableException]）明确区分这两件事。
 *
 * ## 判据（与 [DividendRepository.wasLastFetchFailed] 同一口径）
 *
 * 一个 symbol 算「没问到」，当且仅当：
 * - 它**不在** map 里（批量读的 catch 分支），或
 * - 它在 map 里是空列表 **且** [wasLastFetchFailed] 为真（全源未应答 / 退避中）。
 *
 * 空列表但上一轮抓成功过（确实没分红）不会入选，所以「真的没有分红」不会被误报成失败。
 *
 * @param wasLastFetchFailed 通常传 `dividendRepository::wasLastFetchFailed`；
 *   做成入参是为了让本函数保持**纯函数**，便于单测直接钉住三个分支
 */
internal fun batchFailedSymbols(
    symbols: List<String>,
    recordsBySymbol: Map<String, List<DividendRecord>>,
    wasLastFetchFailed: (String) -> Boolean
): Set<String> = symbols.distinct()
    .filter { symbol ->
        val records = recordsBySymbol[symbol]
        records == null || (records.isEmpty() && wasLastFetchFailed(symbol))
    }
    .toSet()

/**
 * 分红覆盖不全的提示文案（纯函数，便于单测钉死措辞）。
 *
 * 措辞与首页「N 个标的未取到分红，收入按已有数据估算」保持同一套口径
 * （只把后半句换成日历语境，不另造第二套说法）。
 *
 * @param failedCount 本轮「没问到」的标的数；<= 0 时不提示（返回 null）
 */
internal fun dividendCoverageHint(failedCount: Int): String? {
    if (failedCount <= 0) return null
    return "$failedCount 个标的未取到分红，日历按已有数据展示"
}

private const val DAY_MS = 24L * 60 * 60 * 1000

/**
 * 分红陈旧提示文案（纯函数，便于单测钉死措辞与边界）。
 *
 * 只在「最近一次抓取是空结果（[DividendDataFreshness.lastMissedAt] 晚于
 * 最近一次取到数据）」时返回文案：
 * - 有旧记录时间 → 「分红数据最近一次未取到，当前沿用 N 天前的记录」；
 * - 老用户升级上来还没写过该键 → 退化为「当前沿用更早的记录」，**不编造天数**。
 *
 * 之后若又成功取到非空数据（lastDataAt >= lastMissedAt），提示自动消失。
 */
internal fun staleDividendHint(freshness: DividendDataFreshness, now: Long): String? {
    val missedAt = freshness.lastMissedAt ?: return null
    val dataAt = freshness.lastDataAt
    if (dataAt == null) return "分红数据最近一次未取到，当前沿用更早的记录"
    if (dataAt >= missedAt) return null
    val days = ((now - dataAt).coerceAtLeast(0L) / DAY_MS).coerceAtLeast(1L)
    return "分红数据最近一次未取到，当前沿用 $days 天前的记录"
}
