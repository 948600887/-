package com.example.stockdiary.network

import com.example.stockdiary.common.APIEndpoints
import com.example.stockdiary.common.BoundedTtlCache
import com.example.stockdiary.common.PriceCacheClearRegistry
import com.example.stockdiary.common.Result
import com.example.stockdiary.common.ThreeStateCircuitBreaker
import com.example.stockdiary.common.Timeouts
import com.example.stockdiary.utils.AppLogger
import com.example.stockdiary.utils.StockCodeManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.Request
import org.json.JSONObject
import java.net.SocketTimeoutException
import java.util.Calendar
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap

/**
 * 基金前十大持仓明细的取数入口：**内存缓存 + 内部文件落盘**，不落 Room、不建 DAO、不升库版本。
 *
 * ## 为什么不用 Room
 *
 * 持仓明细是**可重抓的派生数据**（季报披露的前十大，纯 JSON 约 2KB/只），
 * 不是用户资产。为它加一张表就要走 v18→v19 migration，而 A7 门禁明确锁死
 * 「本机无 adb，v19 迁移无法真机端到端验证」——这类不可验证的改动不值得。
 * 改为一只一个 JSON 落在 `filesDir/lookthrough/holdings/`（[FundHoldingDiskStore]），
 * 进程被杀后下次启动直接读回，不再「每次打开 App 都整批重抓」。
 *
 * ## 缓存与新鲜度（2026-12-19 起按披露期，2026-12-20 补限流口径）
 *
 * - key = 基金代码，value = [FundHoldingParser.Snapshot]（含报告期 + 抓取时刻 + 来源）；
 * - 有效期由 [FundHoldingTtlPolicy] 判：全量 / 季报从抓取时刻起最长 30 天（下一披露
 *   截止日仅在晚于抓取时刻时作为「报告期被新报告取代」的失效点）、移动端前十大 7 天、
 *   空档案 / 缺 ETFCODE 24 小时；
 * - **因档案 514 限流回落的前十大只留 3 小时**，且**不落盘为可用快照**——它是临时产物，
 *   不能跨进程把一次限流固化成长周期快照；
 * - `archive_bond`（zqcc）只给前十大债券，按 6 小时短 TTL，不按下一份全量报告锁一年；
 * - 上限 160 只（109 只基金 + 最多 32 个目标 ETF + 余量），超限时 [BoundedTtlCache.trim]
 *   只按写入时间淘汰——不再把「仍有长 TTL 有效」的快照按 6 小时清掉；
 * - 磁盘层只存持仓构成，读回时用快照自己的 `fetchedAt` 判新鲜度；格式版本不符或
 *   文件损坏则删除该文件、静默回源；限流回落快照即使旧版本已写盘，读回时也直接跳过；
 * - `forceRefresh=true` 跳过新鲜度判定直接回源，手动刷新按钮走这条路；一轮刷新的开头由
 *   [onManualRefresh] 解除档案闸的熔断遮挡与负缓存，否则刷新是死键；
 * - `cacheOnly=true` 只读缓存、绝不回源，供编排层先把首屏摆出来再增量补抓；
 *   进入态只补「缺失 / 过期」的基金，缓存全新鲜时零回源（2026-12-22）。
 *
 * ## 零股票行的联接也要能二次穿透（2026-12-20）
 *
 * `015299` / `012349` 的季报 `jjcc` 只有 0.00% 打新行（逐行丢弃），`zqcc` 只有一两条国债；
 * 旧实现在 `zqcc` 分支和「两张表都空」分支直接 return，`ETFCODE` / 联接比例全部丢失，
 * 二次穿透被掐断，最后被误判成纯债。现在两条分支都走 [enrichNoStockSnapshot]：
 * 先补 `ETFCODE` / 持有目标 ETF 比例，再补 `FTYPE` / `INDEXCODE` 画像与基金投资占比 `JJ`。
 * 每一步都是纯增强，任何补抓失败都退回原快照。
 *
 * ## 熔断是**本链路自己**的，但口径与净值源对齐
 *
 * 连续失败计数 / 进程级禁用闸都是本对象独有的实例，**不与净值源
 * [FundAPI] 共享**。理由：两个接口、两种频度、两种失败含义，净值源熔断
 * 不该让穿透页也拿不到数据，反之亦然。
 *
 * 但**失败分类**必须与净值源同口径（见 [FundHoldingParser.FailureKind]）：
 * - 只有源级失败（网络/网关/接口契约）计入连续失败，单只基金的数据缺口不计；
 * - 任一成功立即清零并闭路；
 * - 达到阈值后只暂停 [COOLDOWN_MS]（不是进程级粘死），冷却到期或用户手动刷新都放行。
 *
 * 2026-12-18 审查 P0-2：旧实现把「任何异常」都算失败且一开闸就永不恢复，
 * 库里 3 只异常代码就能把整页永久禁用、刷新按钮也救不回。
 */
interface FundHoldingLoader {
    /**
     * @param cacheOnly true = **只读缓存、绝不回源**；没有仍有效的快照就返回失败。
     *   编排层用它先把落盘 / 内存里的数据摆上首屏，再按增量补抓。
     */
    suspend fun getHoldings(
        fundCode: String,
        forceRefresh: Boolean = false,
        cacheOnly: Boolean = false
    ): Result<FundHoldingParser.Snapshot>

    /**
     * 用户手动刷新（`forceRefresh=true`）**开头**调一次：清掉档案闸的熔断遮挡与负缓存。
     *
     * 必须由编排层按「轮」调用，不能每只基金调一次——后者会把刚撞上的 514 立刻抹掉，
     * 整批 109 只又会轮流去撞墙（2026-12-20）。
     */
    fun onManualRefresh() {}

    /**
     * 这只基金上次**真正回源**（无论成败）的时刻（epoch ms）；0 = 从未尝试。
     *
     * 编排层用它给增量补抓排「游标」：按这个时刻从旧到新补，跨进程重启也能接着上次的位置走
     * （2026-12-21 真机：进程重启后游标从头开始，30 只被重复抓两遍）。
     *
     * 与快照自己的 `fetchedAt` 的区别：抓失败 / 限流回落的基金没有可落盘的快照，
     * 但它们的尝试时刻照样要算进游标，否则同一批失败基金每轮都会被排到最前。
     *
     * 默认 0（纯内存实现无需持久化）；`FundHoldingAPI` 读的是落盘的尝试表。
     */
    fun lastAttemptAt(fundCode: String): Long = 0L
}

object FundHoldingAPI : FundHoldingLoader {
    const val TAG = "FundHoldingAPI"

    /**
     * 内存缓存上限。2026-12-18 从 64 提到 128；2026-12-19 再提到 160。
     *
     * 真机持有 109 只基金，二次穿透还会额外缓存最多 32 个目标 ETF：128 装不下两者之和，
     * 每轮都会按写入时间挤掉最早抓到的那十几只，下一轮刷新又要回源。160 覆盖
     * 109 + 32 + 余量；仍超则按写入时间淘汰最旧。
     */
    internal const val MAX_ENTRIES = 160

    /** 连续失败阈值：与净值源同口径（3 次），但计数实例独立。 */
    private const val FAILURE_THRESHOLD = 3

    /** 失败时间窗：两次失败间隔超过 10 分钟就不算同一轮故障。 */
    private const val FAILURE_WINDOW_MS = 10 * 60 * 1000L

    /**
     * 熔断后的暂停时长：60s，与净值/分红链路的限流退避同口径。
     *
     * 不用「进程级粘死」：这是用户主动打开的只读页，一开闸就永不自愈会让刷新按钮
     * 变成死键（2026-12-18 审查 P0-2）。
     */
    private const val COOLDOWN_MS = 60_000L

    /**
     * 覆盖率低于这个值（百分数值）时，额外问一次移动端接口只为拿 `ETFCODE`。
     *
     * 档案接口（[APIEndpoints.Eastmoney.FUND_ARCHIVES_PATH]）不返回 `Datas.ETFCODE`，
     * 而联接基金的二次穿透判据正是它。联接基金在档案接口里的股票行占比只有 0.4%~1.9%
     * （实测 000961 = 1.87%、110020 = 0.44%），所以「覆盖很低」正好是它们的特征：
     * 只对这批基金补一次移动端请求，其余基金不为拿 ETFCODE 多付一次请求。
     * 20.0 与 `LookthroughEtfResolver.FEEDER_TOP10_MAX_PERCENT` 同口径（此处不复用常量是
     * 为了不让 network 层反向依赖 calculator 层；两处漂移由单测钉住）。
     */
    private const val LOW_COVERAGE_FEEDER_PROBE = 20.0

    /**
     * 降级空快照若拿到 ≥ 该值的「基金投资占比」，即视为 QDII 基金中基金（501312 /
     * 501225 / 013402 形态）而不是临时失败：清掉限流标记让它按 QDII 长周期落盘缓存。
     *
     * 60.0 与 `PortfolioLookthroughCalculator.QDII_FOF_MIN_FUND_INVESTMENT_PERCENT`、
     * `FundHoldingTtlPolicy` 同口径；此处不复用常量避免 network 层依赖 calculator 层。
     */
    private const val QDII_FOF_MIN_FUND_INVESTMENT_PERCENT = 60.0

    private val client = NetworkClient.fundClient
    private val cache = BoundedTtlCache<String, FundHoldingParser.Snapshot>(MAX_ENTRIES)
    private val failureWindow = ConsecutiveFailureWindow(
        threshold = FAILURE_THRESHOLD,
        windowMs = FAILURE_WINDOW_MS
    )

    /**
     * 磁盘层（进程重启后复用持仓）：由 Application 在启动时注入。
     *
     * 未注入（JVM 单测 / 早期启动）时整条链路退回纯内存，行为与从前一致。
     * 读盘是**惰性**的：第一次 `getHoldings` 才在 IO 上下文里加载，不在 Application 启动时同步读。
     */
    @Volatile
    private var diskStore: FundHoldingDiskStore? = null

    /**
     * 轮转游标的落盘层：`归一键 → 上次尝试时刻`（进程重启后接着最旧的补）。
     *
     * 由 Application 与 [diskStore] 一起注入；未注入时 [lastAttemptAt] 恒为 0，
     * 排序退回「按市值降序」，与从前一致。
     */
    @Volatile
    private var attemptLedger: FundHoldingAttemptLedger? = null

    @Volatile
    private var diskLoaded = false
    private val diskLoadMutex = Mutex()

    /**
     * 缓存代际：每次 [clearCache] 自增。
     *
     * 在途抓取在开始时记下代际，回来时若已变化就**只返回结果、不写回内存/磁盘**——
     * 否则「设置页清空缓存」与「正在跑的一轮抓取」撞车时，刚清掉的目录会被悄悄写回，
     * 用户看到的就是「清空缓存后磁盘仍有文件」。不清代际也不影响正确性（数据本身有效），
     * 但会让「清缓存」这个动作在真机上不可验证。
     */
    @Volatile
    private var cacheEpoch = 0L

    /**
     * 同一只基金的 in-flight 去重：多账户持有同一只基金时只发一次请求。
     *
     * 缓存命中判据在此之前，所以这里只覆盖「并发首抓 / 并发刷新」；完成后无论成败都移除，
     * 它只是合并并发，不承担缓存职责。
     */
    private val inFlight = ConcurrentHashMap<String, CompletableDeferred<Result<FundHoldingParser.Snapshot>?>>()

    private val gate = ThreeStateCircuitBreaker(
        cooldownMs = COOLDOWN_MS,
        probeTimeoutMs = 0L,
        // 本链路不用 HALF_OPEN 单探针：冷却到期直接放行整批（页面是用户触发的短时任务，
        // 不存在后台轮询），到期判定见 getHoldings 的 blockedUntil 分支。
        allowProbe = { false }
    )

    init {
        // 清缓存注册制：设置页「清空缓存」也要能清掉持仓快照，避免与净值源的维护链分家。
        PriceCacheClearRegistry.register("fund-holding") { clearCache() }
    }

    /**
     * 注入磁盘层（Application 启动时调用一次）。
     *
     * 传 null 可关闭落盘（单测复位用）。读盘是惰性的，注入本身不做任何 IO。
     */
    internal fun init(store: FundHoldingDiskStore?, ledger: FundHoldingAttemptLedger? = null) {
        diskStore = store
        attemptLedger = ledger
        diskLoaded = false
    }

    /**
     * 上次真正回源的时刻（跨进程）：编排层据此排增量补抓的游标。
     *
     * 只读内存里的那张表（加载发生在 [ensureDiskLoaded] 的 IO 上下文里），
     * 因此可以从任意线程调用，不会主线程读盘。
     */
    override fun lastAttemptAt(fundCode: String): Long {
        val key = fundCode.trim()
        if (key.isEmpty()) return 0L
        return attemptLedger?.lastAttemptAt(key) ?: 0L
    }

    /**
     * 回源注入点，默认走真实网络。JVM 单测替换成假源即可钉死缓存 / 熔断语义。
     *
     * 生产代码永不改写它；[resetForTesting] 负责在用例之间恢复出厂值。
     */
    @Volatile
    internal var holdingSource: suspend (String) -> FundHoldingParser.Snapshot = { code ->
        fetchFromNetwork(code)
    }

    /**
     * 档案接口（网页端）的原始响应取数点：`(基金码, 年, 月, 是否债券)` → 响应体。
     *
     * 与 [holdingSource] 分开是为了让单测能**只替换网络**、保留真实的
     * 「档案 → 债券 → 移动端」编排与解析（那是本类最容易写错的部分）。
     */
    private val defaultArchiveFetcher: suspend (String, Int, Int, Boolean) -> String =
        { code, year, month, bond -> fetchArchive(code, year, month, bond) }

    @Volatile
    internal var archiveFetcher: suspend (String, Int, Int, Boolean) -> String = defaultArchiveFetcher

    /** 移动端接口的取数点（回落路径）：返回已解析的快照；注入点同样只为单测。 */
    @Volatile
    internal var mobileFetcher: suspend (String) -> FundHoldingParser.Snapshot = { code ->
        fetchFromMobile(code)
    }

    /**
     * 联接基金「持有目标 ETF 占净值比」的取数点（移动端 `FundMNAssetAllocation` 的 `JJ`）。
     *
     * 只在确认是联接（`ETFCODE` 非空）时才问，返回 null = 未取得。取不到 **不影响** 持仓快照，
     * 二次穿透会退回不缩放并在说明里标注原因（产品裁决 2026-12-19）。
     */
    @Volatile
    internal var allocationFetcher: suspend (String) -> Double? = { code ->
        fetchFundInvestmentRatio(code)
    }

    /**
     * 基金画像（`FTYPE` / `INDEXCODE`）的取数点。
     *
     * 净值链路本来就返回这两个字段（`FundMNBasicInformation`），这里只在**没有可用股票行**
     * 的基金上补问一次，用于替代名称启发式判断「指数/联接」「QDII 基金中基金」。
     * 失败返回 null，不影响持仓快照本身。单测注入假源即可钉死归因路径。
     */
    @Volatile
    internal var profileFetcher: suspend (String) -> FundNavParser.FundMeta? = { code ->
        fetchFundProfile(code)
    }

    /**
     * 时钟注入点：默认系统时间。单测用它推进「冷却到期」而不真的等 60s。
     *
     * 只影响 TTL / 熔断冷却判定，不参与报文内容。
     */
    @Volatile
    internal var nowProvider: () -> Long = { System.currentTimeMillis() }

    override suspend fun getHoldings(
        fundCode: String,
        forceRefresh: Boolean,
        cacheOnly: Boolean
    ): Result<FundHoldingParser.Snapshot> = withContext(Dispatchers.IO) {
        val code = fundCode.trim()
        if (code.isEmpty()) {
            return@withContext Result.failure("基金代码为空，无法抓取持仓")
        }

        // 进程重启后的第一次调用：把磁盘上的持仓一次性读回内存缓存（只做一次）。
        ensureDiskLoaded()

        val now = nowProvider()
        val cached = cache.get(code)
        val fresh = cached != null &&
            FundHoldingTtlPolicy.isFresh(cached.value, cached.timestamp, now)
        if (cacheOnly) {
            // 首屏只摆已有数据：没有仍有效的快照就明确失败，绝不偷偷回源。
            return@withContext if (fresh) {
                Result.success(cached!!.value.copy(isFromCache = true))
            } else {
                Result.failure(IllegalStateException("持仓缓存未命中（只读模式）：$code"))
            }
        }
        if (!forceRefresh && fresh) {
            // 逐只的命中/回源在 verbose 留一行；首屏汇总行在 LookthroughVM（INFO 可见）。
            val hit = cached!!
            AppLogger.v(
                "持仓缓存命中 code=$code source=${hit.value.source} " +
                    "fetchedAt=${hit.value.fetchedAt}（命中缓存，不回源）",
                TAG
            )
            return@withContext Result.success(hit.value.copy(isFromCache = true))
        }

        // 并发去重：多账户持有同一只基金（或刷新与首抓撞车）只发一次请求。
        // 缓存命中已在上面返回，所以这里只合并「真正要回源」的并发。
        // forceRefresh 用独立 key：强刷不与普通在途请求合并（普通请求可能刚出发、
        // 或正要命中旧缓存，强刷必须自己回源）。
        val inFlightKey = if (forceRefresh) "$code#force" else code
        while (true) {
            val mine = CompletableDeferred<Result<FundHoldingParser.Snapshot>?>()
            val existing = inFlight.putIfAbsent(inFlightKey, mine)
            if (existing != null) {
                val shared = existing.await()
                if (shared != null) return@withContext shared
                // 领头协程被取消：取消异常不作为 failure 交给等待者，等待者自己重新回源。
                continue
            }
            try {
                val outcome = fetchAndCache(code, forceRefresh, now, cacheEpoch)
                mine.complete(outcome)
                return@withContext outcome
            } catch (e: CancellationException) {
                // 先摘掉自己再唤醒等待者，避免等待者重试时又拿到同一个已完成的 null。
                inFlight.remove(inFlightKey, mine)
                mine.complete(null)
                throw e
            } finally {
                inFlight.remove(inFlightKey, mine)
            }
        }
        // while (true) 不会正常退出；显式返回满足 withContext 的 Result 返回类型。
        @Suppress("UNREACHABLE_CODE")
        return@withContext Result.failure(IllegalStateException("in-flight 重试未收敛：$code"))
    }

    /**
     * 手动刷新的一轮开始处调一次：解除 [FundArchiveTrafficGate] 的 514 熔断遮挡与负缓存。
     *
     * 不解除的话手动刷新是**死键**——点了刷新还是走移动端、又写回一份前十大，
     * 把短 TTL 重新计时（越刷越坏）。**不清缓存**：限流快照仍先摆着，由编排层按
     * 「限流优先」排进本轮补抓，刷新过程中页面不会突然空掉。
     */
    override fun onManualRefresh() {
        FundArchiveTrafficGate.resetForManualRefresh()
        // 移动端接口与档案不同域名（fundmobapi），手动刷新一并解除它的同域熔断遮挡。
        HostTrafficGate.resetForManualRefresh(HostTrafficGate.HOST_FUND_MOBILE)
    }

    /** 真正回源 + 写缓存 + 落盘；熔断闸在这一段内处理。 */
    private suspend fun fetchAndCache(
        code: String,
        forceRefresh: Boolean,
        now: Long,
        epoch: Long
    ): Result<FundHoldingParser.Snapshot> {
        // 熔断闸：冷却期内直接失败；冷却到期或用户手动刷新都重新放行。
        // 手动刷新（forceRefresh）视为用户主动要求重试——不 reset 的话，页面上的刷新按钮
        // 在熔断后永远救不回来，只能杀进程（2026-12-18 审查 P0-2）。
        if (gate.isUnavailable()) {
            if (forceRefresh || now >= gate.blockedUntil()) {
                resetBreaker()
            } else {
                return Result.failure(
                    IllegalStateException(
                        "基金持仓源连续失败，冷却中（约 ${COOLDOWN_MS / 1000}s 后自动重试，或点刷新）"
                    )
                )
            }
        }

        return try {
            // 游标推进与成败无关：抓过就记，失败的那只下一轮排到后面，不卡住整轮（2026-12-21）。
            val fetched = try {
                holdingSource(code)
            } finally {
                attemptLedger?.record(code, now)
            }
            // 新抓到的快照统一盖当前补全版本（旧磁盘文件读回为 0，只影响旧空档案快照自愈）。
            val snapshot = if (fetched.enrichmentVersion >= FundHoldingParser.ENRICHMENT_VERSION) {
                fetched
            } else {
                fetched.copy(enrichmentVersion = FundHoldingParser.ENRICHMENT_VERSION)
            }
            // 任一成功即闭路：熔断只在「连续源级失败」时维持。
            resetBreaker()
            if (cacheEpoch == epoch) {
                cache.put(code, snapshot, now)
                // 只按容量淘汰：新鲜度由 [FundHoldingTtlPolicy] 判，不再用 6 小时当清理阈值
                // （那会把仍有 7 天/一个季度有效的全量快照清掉）。
                cache.trim(Long.MIN_VALUE)
                // 落盘只存持仓构成；写失败不影响本次结果（内部已吞异常并记 WARN）。
                // **限流回落快照不落盘**：它是「本轮打不开档案」的临时产物，落盘后重启
                // 会被当可用数据（磁盘没有内存里那份 3 小时短 TTL 的上下文）。重启即重抓，
                // 让下一轮有机会拿到全量（2026-12-20 线上 107 只被固化成前十大的修正）。
                // **移动端回落快照同样不落盘**（2027-01-01）：东财配额限流时
                // `FundMNInverstPosition` 对任意 FCODE 回同一份固定前十大且响应无基金码可自证，
                // 误采信一次就不该被固化到磁盘跨进程续命；只留内存按 7 天 / 3 小时 TTL 自愈，
                // 重启后重新回源（档案成功则自然覆盖成真数据）。
                if (!snapshot.archiveThrottled &&
                    snapshot.source != FundHoldingParser.SOURCE_MOBILE
                ) {
                    diskStore?.save(code, snapshot)
                }
            } else {
                // 抓取期间用户清过缓存：结果照常返回本次页面，但不回填，避免「清完又有」。
                AppLogger.i("持仓缓存已在本轮抓取期间清空，$code 的快照不写回", TAG)
            }
            Result.success(snapshot)
        } catch (e: CancellationException) {
            throw e
        } catch (e: FundHoldingParser.FundHoldingParseException) {
            noteFailure(code, e, e.kind)
            Result.failure(e)
        } catch (e: Exception) {
            noteFailure(code, e, FundHoldingParser.FailureKind.SOURCE)
            Result.failure(e)
        }
    }

    /**
     * 惰性读回磁盘缓存：只执行一次，失败只降级为纯内存，不抛给调用方。
     *
     * 读回的条目用**快照自己的 `fetchedAt`** 作为缓存时间戳，这样
     * [FundHoldingTtlPolicy] 判「有效到下个披露期」时不会被重启时刻骗过。
     */
    private suspend fun ensureDiskLoaded() {
        if (diskLoaded) return
        val store = diskStore
        // 尝试表（轮转游标）也要在 IO 里读回一次：之后编排层查 lastAttemptAt 只碰内存。
        attemptLedger?.warmUp()
        if (store == null) {
            diskLoaded = true
            return
        }
        diskLoadMutex.withLock {
            if (diskLoaded) return
            val loaded = try {
                store.loadAll()
            } catch (e: Exception) {
                AppLogger.w("持仓磁盘缓存读取失败，按纯内存运行: ${e.message}", TAG)
                emptyMap()
            }
            loaded.forEach { (key, snapshot) ->
                // 限流回落快照**不跨进程**视为有效：旧版本可能已把它写盘，这里读回后
                // 直接跳过（不删文件，成功回源时会覆盖）。否则重启后又是 107 只前十大。
                if (snapshot.archiveThrottled) return@forEach
                // 移动端回落快照同样不跨进程有效（2027-01-01）：旧版本写盘的移动端快照里
                // 可能混有限流固定包（2027-01-01 真机 4 只基金被写成假前十大并落盘），
                // 读回一律跳过让它重新回源自愈，不把假持仓带进新进程。
                if (snapshot.source == FundHoldingParser.SOURCE_MOBILE) return@forEach
                // 不用「先 get 再 put」：并发抓取刚写入的新快照不该被磁盘里的旧副本覆盖。
                cache.putIfAbsent(key, snapshot, snapshot.fetchedAt)
            }
            // 磁盘可能比内存上限多（换过基金 / 旧版本遗留）：读回后仍要守住容量上限，
            // 否则内存会随文件数增长；淘汰只按写入时间，不按新鲜度。
            cache.trim(Long.MIN_VALUE)
            diskLoaded = true
            if (loaded.isNotEmpty()) {
                AppLogger.i("持仓磁盘缓存恢复 ${loaded.size} 只（按披露期判定新鲜度）", TAG)
            }
        }
    }

    /**
     * 清零失败计数与熔断闸。
     *
     * **计数必须和闸一起清**：只清闸不清计数的话，冷却到期后第一次失败就会
     * 立刻凑满阈值重新开闸，等于每 60s 只放一只基金过去——「可恢复」形同虚设。
     */
    private fun resetBreaker() {
        failureWindow.reset()
        gate.reset()
    }

    /**
     * 记一次失败，并按 [FundHoldingParser.FailureKind] 决定要不要喂熔断。
     *
     * 符号级失败（代码不存在 / 单行占比非法 / 缺报告期）只记日志，不计数：
     * 库里 3 只异常代码不该让整页永久不可用。只有源级失败才累计到阈值并开闸。
     */
    private fun noteFailure(
        code: String,
        e: Exception,
        kind: FundHoldingParser.FailureKind
    ) {
        if (kind == FundHoldingParser.FailureKind.SYMBOL) {
            AppLogger.w("抓取基金持仓失败（单只标的，不计熔断）: $code ${e.message}", TAG)
            return
        }
        // 限流闸门短路（静默窗 / 同域熔断中）不是这只基金取数失败：不计熔断，
        // 否则静默窗里 8 只无档案明细的基金连着回落就会把整条持仓源熔断 60s。
        if (e is FundHoldingParser.FundHoldingParseException && e.gateShortCircuited) {
            AppLogger.w("抓取基金持仓失败（限流闸门短路，不计熔断）: $code ${e.message}", TAG)
            return
        }
        val failures = failureWindow.recordFailure()
        if (failures >= FAILURE_THRESHOLD) {
            gate.tryOpenIfClosed(nowProvider())
            AppLogger.w(
                "基金持仓源连续失败 $failures 次（最后一只 $code），暂停 ${COOLDOWN_MS / 1000}s: ${e.message}",
                TAG
            )
        }
        AppLogger.w("抓取基金持仓失败: $code ${e.message}", TAG)
    }

    /** 清掉内存与磁盘缓存（进程重启等价物）；手动「清空缓存」入口与单测复位共用。 */
    fun clearCache() {
        // 先换代：在途抓取回来时看到代际已变，就不会把刚清掉的目录重新写满。
        cacheEpoch++
        cache.clear()
        diskLoaded = false
        diskStore?.clear()
        // 轮转游标一起清：清缓存后从头开始补是用户预期的「重新来一遍」。
        attemptLedger?.clear()
    }

    /**
     * 单测专用：把源、缓存、失败计数、熔断闸一起恢复出厂值。
     *
     * 这些是进程级单例状态，一个用例改了不还原会污染同批其它用例。
     */
    internal fun resetForTesting() {
        holdingSource = { code -> fetchFromNetwork(code) }
        archiveFetcher = defaultArchiveFetcher
        mobileFetcher = { code -> fetchFromMobile(code) }
        allocationFetcher = { code -> fetchFundInvestmentRatio(code) }
        profileFetcher = { code -> fetchFundProfile(code) }
        nowProvider = { System.currentTimeMillis() }
        failureWindow.reset()
        gate.reset()
        clearMemoryForTesting()
        // 磁盘层不主动删：reset 只解绑，避免单测误删真实 filesDir；需要落盘的用例自己 init。
        diskStore = null
        attemptLedger = null
        // 档案流量闸也是进程级单例：令牌 / 514 熔断 / 负缓存必须一起复位。
        FundArchiveTrafficGate.resetForTesting()
        // 移动端串号静默窗与同指纹表也是进程级的。
        FundMobileGuard.resetForTesting()
    }

    /**
     * 单测专用：只清内存（等价于进程重启），保留已注入的磁盘层。
     *
     * 用来验证「落盘 → 重启 → 读回命中」：先 init(store) 抓一轮，再清内存，
     * 第二次 `getHoldings` 必须命中磁盘而不是回源。
     */
    internal fun clearMemoryForTesting() {
        cache.clear()
        inFlight.clear()
        diskLoaded = false
    }

    /** 当前连续失败次数（单测用） */
    internal fun failureCount(): Int = failureWindow.count()

    /** 本链路是否已熔断（单测用） */
    internal fun isDisabled(): Boolean = gate.isUnavailable()

    /**
     * 把调用方传入的归一键换成接口要的 FCODE（**6 位纯数字**）。
     *
     * 调用方传的是 `LookthroughSymbolNormalizer.normalizeFund` 的结果，实际有两种形态：
     * - 场外基金：`fund_012350`（带 `fund_` 前缀，用于 UI / 缓存归并）；
     * - 场内 ETF / LOF / REIT 以及被 `inferMarketPrefix` 推成 sz 的部分场外基金：
     *   `sh515080` / `sh508080` / `sz159915` / `sz000961`（市场前缀 + 6 位数字）。
     *
     * `FundMNInverstPosition` 只认**纯数字**基金码：带 `fund_` 或 `sh/sz/bj` 前缀都会
     * 静默返回 `Success=true` 但 `Expansion` / `fundStocks` 为空（2026-12-18 真机 109 只
     * 全挂、以及穿透 43/109 后仍失败 11 只的两个根因），解析器随之抛「缺少报告期」。
     *
     * ⚠️ 这里剥 `sh/sz/bj` 是**基金码**语义，不是股票码语义：`requestFcode` 只服务基金
     * 持仓请求，`sh600519` 这种入参同样会被剥成 `600519`（不再「原样保留」）；别把本函数
     * 当通用股票代码清洗器复用。
     *
     * 具体规则收口在 [StockCodeManager.fundRequestCode]（大小写不敏感），分红链路共用同一份；
     * 这里保留薄封装只为让既有回归测试继续钉住「持仓请求码」这条契约。
     */
    internal fun requestFcode(normalizedKey: String): String =
        StockCodeManager.fundRequestCode(normalizedKey)

    /**
     * 真实回源：**档案接口优先，移动端回落**（2026-12-19 数据源升级）。
     *
     * ## 编排顺序
     *
     * 1. 网页端档案 `type=jjcc` 按「最新全量期 → 最新季报期」逐个请求，同一响应内多个
     *    报告期**只取与本次请求期一致**的那块（见 [FundArchivesParser.pickForQuery]：
     *    接口只给请求期全量、其它期只给前十大，跨期取「覆盖率最高」会把前十大误记成全量）。
     *    全量期是半年报 / 年报，实测能覆盖 90%~99% 净值；季报期也能给到 40~80 行明细
     *    （19%~28%），而移动端只有前十大（9%~22%）。
     * 2. 股票档案一行可用行都没有时，再问 `type=zqcc`（债券持仓）——债券 ETF 的
     *    `jjcc` 是空表（实测 511010 年报 12 只债券、5KB），不补这一步会被误判成抓取失败。
     * 3. 仍然没有 → 回落移动端 [fetchFromMobile]（旧接口保留，不删）。
     *
     * 覆盖率低于 [LOW_COVERAGE_FEEDER_PROBE] 时额外问一次移动端，补 `ETFCODE`
     * /`ETFSHORTNAME`，再问一次资产配置补「持有目标 ETF 的比例」`JJ`：联接基金在档案
     * 接口里的股票行只有 0.4%~1.9%，没有 ETFCODE 就无法二次穿透（[LookthroughEtfResolver]
     * 的判据），没有比例就只能不缩放（会在穿透说明里标注），这一份快照本身照常使用。
     *
     * ## 「空表」不等于失败（2026-12-19 产品裁决，2026-12-21 修正回落口径）
     *
     * 货币 ETF 的 `jjcc` 是空表（实测 511990 返回 50 字节空 content），此时先问 `zqcc`
     * （实测 10 行存款/债券类持仓）；两张表都没回报告期时：
     * - **先回落移动端**：拿到任何股票 / 债券 / FOF 明细就用移动端那份（REIT、LOF、老场外
     *   这类标的的档案可能整表为空，但移动端有前十大，2026-12-21 真机 7 只即此类形态）；
     * - 移动端也没有明细 → 才按「档案无数据」返回（无报告期、无持仓，来源沿用档案全量），
     *   由 [Snapshot.isEmptyArchive] 标出来，编排层从「已补成功」计数里排除，不虚高。
     * 空表不抛异常、不计熔断。
     *
     * 注意区分「本期还没披露」：只要接口回了任一报告期（只是与本次请求期不匹配），
     * 就不算空表，仍然回落移动端，避免把「新基金还没到披露日」冒充成「无持仓」。
     *
     * ## 流量闸（2026-12-19 线上 514 事故）
     *
     * 每次 `archiveFetcher` 前都过 [FundArchiveTrafficGate]：先取令牌（1 次/秒、桶容量 1），
     * 再判熔断 / 负缓存。见到一次 514 就 `markThrottled` 并**当轮立刻停手**，
     * 后面的基金不再打档案，直接回落移动端且快照标 `archiveThrottled=true`。
     */
    private suspend fun fetchFromNetwork(code: String): FundHoldingParser.Snapshot {
        val fcode = requestFcode(code)
        val numericFcode = fcode.length == 6 && fcode.all { it.isDigit() }
        // 档案闸已关（514 熔断 / 这只基金自己的 514 负缓存）：整条档案路跳过，
        // 直接回落移动端，并把快照标成「因限流回落」供覆盖率卡区分口径。
        val archiveAllowed = numericFcode && FundArchiveTrafficGate.canUseArchive(code)
        var archiveThrottled = numericFcode && !archiveAllowed
        if (numericFcode && !archiveAllowed) {
            // 一行说清「这次为什么没打档案」：熔断 / 单只负缓存各剩多少秒。
            AppLogger.i(
                "档案请求短路 code=$code type=jjcc,zqcc gate=short " +
                    "cooldown=${FundArchiveTrafficGate.remainingCooldownSeconds()}s " +
                    "negative=${FundArchiveTrafficGate.negativeRemainingSeconds(code)}s http=- → 回落移动端",
                TAG
            )
        }
        var archiveError: Exception? = null
        // 档案接口是否**真的回了报告期**（哪怕本期不匹配）。用于区分「两张表明确为空」
        // 与「本期还没披露、但接口有别的期」——后者必须继续问移动端，不能冒充空表。
        var archiveReturnedPeriods = false

        if (archiveAllowed) {
            val plan = archivePlan(nowProvider())
            // 整个档案阶段（jjcc 两个候选 + zqcc 债券表）共享同一个 30s 墙钟预算：
            // 旧实现每个候选各拿满 awaitResponse 的 30s，且 callTimeout 20s 失败后 catch continue，
            // 两段叠加出真机 13:54:20.032 → 13:55:00.913 的 40.9s 超时。
            val archiveDeadline = RequestDeadline(
                System.currentTimeMillis() + Timeouts.REQUEST_HARD_DEADLINE_MS
            )
            for (query in plan) {
                // 并发里别的基金已经撞上 514：本轮立即停手，不再打档案。
                if (!FundArchiveTrafficGate.canUseArchive(code)) {
                    archiveThrottled = true
                    break
                }
                if (archiveDeadline.remainingMs() <= 0L) {
                    // 上一候选已触发硬截止（或把预算耗尽）：不再拿下一个候选续命
                    archiveError = SocketTimeoutException(
                        "请求超过硬截止时间 ${Timeouts.REQUEST_HARD_DEADLINE_MS}ms"
                    )
                    break
                }
                val body = try {
                    FundArchiveTrafficGate.acquire()
                    // 排队等令牌期间，并发里的另一只基金可能已经撞上 514：这时不能再发，
                    // 否则「见到 514 就当轮停手」会被在途请求各自漏掉一次。
                    if (!FundArchiveTrafficGate.canUseArchive(code)) {
                        archiveThrottled = true
                        null
                    } else {
                        fetchArchiveWithinBudget(
                            fcode,
                            query.year,
                            query.month,
                            false,
                            archiveDeadline
                        )
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: FundArchiveTrafficGate.ThrottledException) {
                    // 514 只由 fetchArchive 抛；注入点单测同样用它模拟。
                    archiveError = e
                    FundArchiveTrafficGate.markThrottled(code)
                    archiveThrottled = true
                    break
                } catch (e: Exception) {
                    archiveError = e
                    // 硬截止/超时后绝不再试下一个候选：否则每段各 20~30s 叠加会突破 30s 墙钟
                    if (e is SocketTimeoutException || archiveDeadline.remainingMs() <= 0L) break
                    continue
                }
                if (body == null) break
                // 档案返回 200：清零 514 计数（移动端回落成功**不**清零）。
                FundArchiveTrafficGate.markArchiveOk(code)
                val parsed = try {
                    FundArchivesParser.parseStockArchive(body, code)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    archiveError = e
                    continue
                }
                // 只要接口回过**带日期的报告期块**就算「回过报告期」——哪怕所有行都是
                // 0.00% 打新行、被逐行丢弃后 periods 为空（015299 形态）。
                // 用 periods.isEmpty() 判断「两张表明确为空」会把这种情况误判成
                // 「确认无股票敞口」。
                if (parsed.sawReportPeriods) archiveReturnedPeriods = true
                val best = FundArchivesParser.pickForQuery(
                    parsed.periods, query.year, query.month
                ) ?: continue
                val snapshot = snapshotOf(code, best, query.source)
                return withFeederInfo(snapshot, code)
            }

            // 债券 ETF：股票表为空不等于「没持仓」，改问债券表。
            // 本轮已被 514 打断（含并发里别的基金触发的熔断）就不再打——514 是源级拒绝，
            // 多打一次只会更糟。
            if (!archiveThrottled && !FundArchiveTrafficGate.canUseArchive(code)) {
                archiveThrottled = true
            }
            // 只有股票侧**完全没回过报告期**时才改问债券表：若股票档案回过报告期、
            // 只是与本次请求期不匹配（新基金未到披露日 / 只回了旧期），债券表不能抢答，
            // 否则会丢掉当期股票前十大（应继续走下面的移动端回落）。
            if (!archiveThrottled && !archiveReturnedPeriods &&
                archiveError !is SocketTimeoutException &&
                archiveDeadline.remainingMs() > 0L
            ) {
                val bondQuery = plan.first()
                val bond = try {
                    FundArchiveTrafficGate.acquire()
                    if (!FundArchiveTrafficGate.canUseArchive(code)) {
                        // 与股票档同一理由：等令牌期间已被 514 熔断，这一次不发了。
                        archiveThrottled = true
                        null
                    } else {
                        val body = fetchArchiveWithinBudget(
                            fcode,
                            bondQuery.year,
                            bondQuery.month,
                            true,
                            archiveDeadline
                        )
                        FundArchiveTrafficGate.markArchiveOk(code)
                        FundArchivesParser.parseBondArchive(body, code)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: FundArchiveTrafficGate.ThrottledException) {
                    archiveError = e
                    FundArchiveTrafficGate.markThrottled(code)
                    archiveThrottled = true
                    null
                } catch (e: Exception) {
                    archiveError = e
                    null
                }
                if (bond != null && bond.bondCount > 0) {
                    // 债券表也是「零股票行」：同样要补 ETFCODE / 联接比例，
                    // 否则 015299 这类「jjcc 只有 0% 打新行、zqcc 有一两条国债」的联接
                    // 会被掐断二次穿透，落成纯债。比例取不到时按不缩放处理并标注。
                    val bondSnapshot = FundHoldingParser.Snapshot(
                        fundCode = code,
                        reportDate = bond.reportDate,
                        stocks = emptyList(),
                        bondCount = bond.bondCount,
                        fofCount = 0,
                        bondRatioPercent = bond.bondRatioPercent,
                        fofRatioPercent = 0.0,
                        coveragePercent = 0.0,
                        source = FundHoldingParser.SOURCE_ARCHIVE_BOND
                    )
                    return enrichNoStockSnapshot(bondSnapshot, code)
                }
            }

            // 股票表、债券表都没回报告期（档案侧没有数据）。2026-12-19 的裁决是「按无持仓
            // 快照返回、不回落移动端」，2026-12-21 收紧为**先回落移动端**：档案回空表不等于
            // 这只基金没有股票敞口（真机 7 只 REIT / LOF 就是这一类），直接当空表会既无明细、
            // 也不标回落；只有移动端同样没有明细时才落成「档案无数据」。
            //
            // 2026-12-20：判据从 `periods.isEmpty()` 换成「接口是否回过报告期块」。
            // 0.00% 打新行被丢弃后 periods 也是空的，那不是「明确为空」，必须继续
            // 回落移动端，否则又会把「有披露但全是 0%」冒充成「确认无股票敞口」。
            if (!archiveThrottled && archiveError == null && !archiveReturnedPeriods) {
                // 档案两表都没回报告期 = 档案侧**没有数据**。这批标的不全是「真的没有
                // 股票敞口」：12-21 真机 7 只（fund_013402 / sh501225 / sh501312 / sh508016 /
                // sh508080 / sh508085 / sz164701）在 12-19 还能走移动端前十大，现在档案回空表，
                // 旧实现直接当「无股票持仓」交出去，界面既没有明细、也不标回落。
                // 所以先回落移动端：拿到任何明细就用它（这本来就是「既有回落链」）。
                val mobile = try {
                    mobileFetcher(code)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    AppLogger.w("档案无数据后回落移动端失败: $code ${e.message}", TAG)
                    null
                }
                if (mobile != null && mobile.hasHoldings) {
                    AppLogger.i(
                        "档案无数据，已回落移动端: code=$code source=${mobile.source} " +
                            "reportDate=${mobile.reportDate.ifEmpty { "-" }} " +
                            "stocks=${mobile.validStocks.size} bond=${mobile.bondCount} " +
                            "fof=${mobile.fofCount}",
                        TAG
                    )
                    return withFundInvestment(
                        withFundProfile(withFeederRatio(mobile, code), code),
                        code
                    )
                }
                val emptySnapshot = FundHoldingParser.Snapshot(
                    fundCode = code,
                    reportDate = "",
                    stocks = emptyList(),
                    bondCount = 0,
                    fofCount = 0,
                    coveragePercent = 0.0,
                    source = plan.first().source
                )
                // 移动端也没有任何明细：明确标成「档案无数据」（[Snapshot.isEmptyArchive]），
                // 编排层据此把它从「已补成功」里排除，界面的 X/Y 才与真实情况一致。
                AppLogger.i(
                    "档案无数据且移动端无明细，标记「档案无数据」: code=$code " +
                        "mobile=${if (mobile == null) "fail" else "empty"}（不计入已补成功）",
                    TAG
                )
                // 移动端刚问过一次，ETFCODE 直接取它的（可能为空）。
                // 不再在为空时调 `withFeederInfo` 再问一次移动端：那会在 1 秒内对同一只
                // 基金连发两次移动端请求（令牌桶 1 次/秒，旧日志 159834 出现过
                // 13:51:30.814 与 13:51:31.816 两次），而且第二次拿到的仍是同一份响应。
                // 拿不到 ETFCODE 时快照走 24 小时重试（见 FundHoldingTtlPolicy），
                // 24 小时后再自愈，不靠同轮重试。
                val withFeeder = if (mobile != null) {
                    emptySnapshot.copy(etfCode = mobile.etfCode, etfName = mobile.etfName)
                } else {
                    emptySnapshot
                }
                if (withFeeder.etfCode.isBlank()) {
                    AppLogger.i(
                        "空档案仍无 ETFCODE，快照按 24 小时重试: code=$code",
                        TAG
                    )
                }
                return withFundInvestment(
                    withFundProfile(withFeederRatio(withFeeder, code), code),
                    code
                )
            }
        }

        val mobile = try {
            // 走注入点而不是直调 fetchFromMobile：单测要能只替换网络、保留本条编排。
            mobileFetcher(code)
        } catch (e: CancellationException) {
            throw e
        } catch (e: FundHoldingParser.FundHoldingParseException) {
            // 2027-01-02：移动端被闸门短路（161226 串号静默窗 / 同域限流）或判为限流固定包时，
            // 若档案侧本身没有可用明细（空表 / 只回了报告期块但无合法行）或被 514 限流，
            // 不要整只抛失败——失败不入缓存，每次进穿透页都会重新回源同一批基金。
            // 降级成「空档案快照 + 画像 + 基金投资占比（资产配置接口不跟随静默窗）」返回并缓存：
            // 501312 / 501225 / 013402 因此仍能拿到 94%+ 的基金投资占比并进入 QDII 季报穿透。
            if ((e.gateShortCircuited || FundMobileGuard.isQuarantined(nowProvider())) &&
                (archiveThrottled || archiveError == null)
            ) {
                return degradedWithoutMobile(code, archiveThrottled)
            }
            // 档案接口与移动端都失败时，把档案侧的真实原因抛出去（通常是网络 / 反爬），
            // 而不是移动端那句「缺少报告期」——后者会把人往「这只基金没披露」上带。
            val cause = archiveError
            if (cause is FundArchiveTrafficGate.ThrottledException) throw cause
            if (cause is FundHoldingParser.FundHoldingParseException &&
                cause.kind == FundHoldingParser.FailureKind.SOURCE
            ) {
                throw cause
            }
            throw e
        } catch (e: Exception) {
            throw archiveError ?: e
        }
        val mobileSnapshot = if (archiveThrottled) mobile.copy(archiveThrottled = true) else mobile
        // 限流回落（514 窗口）：不补持有比例 / 画像 / 基金投资占比，直接返回移动端快照。
        // 二选一的口径是「省请求」：多打一次同域名接口只会延长限流，而且这份快照本就
        // 3 小时短 TTL、不落盘，下一轮重试时再补齐；正常回落仍按下面的完整链补全。
        if (archiveThrottled) return mobileSnapshot
        // 移动端快照自己已经带 ETFCODE，不能再走 withFeederInfo——那会重复请求一次移动端。
        val withRatio = withFeederRatio(mobileSnapshot, code)
        return withFundInvestment(withFundProfile(withRatio, code), code)
    }

    /**
     * 移动端被闸门短路（161226 静默窗 / 同域熔断 / 限流固定包判伪）而档案侧也没有
     * 可用明细时的降级快照（2027-01-02）。
     *
     * 以前这里直接抛失败：失败不写缓存，每次进穿透页都会重新回源同一批基金；
     * 501312 / 501225 / 013402 的档案 jjcc/zqcc 都是空 content，于是永远拿不到数据。
     * 现在统一落成与「档案空表分支」同形的空快照，并继续补画像与基金投资占比：
     * - 占比 ≥ [QDII_FOF_MIN_FUND_INVESTMENT_PERCENT] → 判定为 QDII-FOF 的完整形态，
     *   清掉限流标记让它落盘并按 30 天缓存，随后走证监会季报底层基金穿透；
     * - 其余保守标记 `archiveThrottled=true`（3 小时短 TTL、不落盘），避免把这次
     *   没取到固化成整天无数据；3 小时后再自动重试移动端。
     */
    private suspend fun degradedWithoutMobile(
        code: String,
        archiveThrottled: Boolean
    ): FundHoldingParser.Snapshot {
        val base = FundHoldingParser.Snapshot(
            fundCode = code,
            reportDate = "",
            stocks = emptyList(),
            bondCount = 0,
            fofCount = 0,
            coveragePercent = 0.0,
            source = FundHoldingParser.SOURCE_ARCHIVE_FULL
        )
        val enriched = withFundInvestment(
            withFundProfile(withFeederRatio(base, code), code),
            code
        )
        val isQdiiFof = enriched.fundInvestmentPercent >= QDII_FOF_MIN_FUND_INVESTMENT_PERCENT
        val snapshot = enriched.copy(archiveThrottled = !isQdiiFof)
        AppLogger.i(
            "档案无可用明细且移动端被闸门短路，降级缓存空快照: code=$code " +
                "archiveThrottled=$archiveThrottled fundType=${snapshot.fundType.ifBlank { "-" }} " +
                "fundInvestment=${snapshot.fundInvestmentPercent} qdiiFof=$isQdiiFof",
            TAG
        )
        return snapshot
    }

    /**
     * 「零股票行」快照的统一补全：ETFCODE → 联接比例 → 基金画像 → 基金投资占比。
     *
     * 2026-12-20：`zqcc` 分支与「两张表都空」分支以前直接 return，导致
     * `015299 → 513300`、`012349 → 520920`、`013402 → 513180` 这类「自己只披露了
     * 0%~3% 债券 / 打新行」的联接拿不到 `ETFCODE`，二次穿透被掐断，最后被误判成纯债。
     * 现在 `zqcc` 快照走这里，允许「零股票行」的联接快照进入 [LookthroughEtfResolver]。
     * （「两张表都空」那条分支 2026-12-21 起自己回落移动端、复用同一次响应的 `ETFCODE`，
     * 不再经本函数，见 `fetchFromNetwork` 里的空档案分支。）
     *
     * 每一步都是纯增强：任何一次补抓失败都只退回原快照，不影响持仓构成本身。
     */
    private suspend fun enrichNoStockSnapshot(
        snapshot: FundHoldingParser.Snapshot,
        code: String
    ): FundHoldingParser.Snapshot {
        val withFeeder = withFeederInfo(snapshot, code)
        // withFeederInfo 已在拿到 ETFCODE 时调过 withFeederRatio，这里不再重复调一次
        // （取到比例时 withFeederRatio 自身也会早退，避免多一层无用调用）。
        return withFundInvestment(withFundProfile(withFeeder, code), code)
    }

    /**
     * 补基金画像（`FTYPE` / `FUNDTYPE` / `INDEXCODE`）：只在**没有可用股票行**的
     * 基金上问一次，替代「名称里有没有 REIT / 黄金」这类启发式。
     *
     * 不再按债券 / FOF 占比跳过：货币基金在 `zqcc` 里常有 10 行存款 / 债券类持仓
     * （占比可达 100%），只靠持仓内容会被归成纯债；`FTYPE = 货币型-普通货币` /
     * `FUNDTYPE = 005` 是唯一权威判据，必须补这一次画像请求。
     */
    private suspend fun withFundProfile(
        snapshot: FundHoldingParser.Snapshot,
        code: String
    ): FundHoldingParser.Snapshot {
        if (snapshot.fundType.isNotBlank() || snapshot.indexCode.isNotBlank() ||
            snapshot.fundTypeCode.isNotBlank()
        ) {
            return snapshot
        }
        if (snapshot.validStocks.isNotEmpty()) return snapshot
        val meta = try {
            profileFetcher(code)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.v("补基金画像失败（不影响本次快照）: $code ${e.message}", TAG)
            null
        }
        if (meta == null || !meta.isUsable) return snapshot
        return snapshot.copy(
            fundType = meta.fundType,
            fundTypeCode = meta.fundTypeCode,
            indexCode = meta.indexCode
        )
    }

    /**
     * 补「基金投资占净值比」（`FundMNAssetAllocation.JJ`），用于 QDII 基金中基金的展示。
     *
     * 只在「无股票、无债券、无 FOF 明细、也没有目标 ETF 代码」时问：这正是
     * `501312`（华宝海外科技 QDII-FOF，季报基金投资 94.67%、底层不公开）的形态。
     * 已经明确是货币 / 债券型时跳过——JJ 不会改变它们的归因，不值得多打一次请求。
     */
    private suspend fun withFundInvestment(
        snapshot: FundHoldingParser.Snapshot,
        code: String
    ): FundHoldingParser.Snapshot {
        if (snapshot.fundInvestmentPercent > 0.0) return snapshot
        if (snapshot.validStocks.isNotEmpty()) return snapshot
        if (snapshot.bondCount > 0 || snapshot.fofCount > 0) return snapshot
        if (snapshot.etfCode.isNotBlank()) return snapshot
        if (snapshot.fundType.contains("货币") || snapshot.fundType.contains("债券") ||
            snapshot.fundTypeCode == FundNavParser.MONEY_FUND_TYPE_CODE
        ) {
            return snapshot
        }
        val ratio = try {
            allocationFetcher(code)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.v("取基金投资占比失败: $code ${e.message}", TAG)
            null
        }
        if (ratio == null || !ratio.isFinite() || ratio <= 0.0 ||
            ratio > FundHoldingParser.MAX_RATIO_PERCENT
        ) {
            return snapshot
        }
        return snapshot.copy(fundInvestmentPercent = ratio)
    }

    /**
     * 低覆盖快照补 `ETFCODE`：只为让联接基金能走二次穿透。
     *
     * 移动端自己失败**不影响**这份快照——它的股票行是完整的，缺的只是「目标 ETF 是谁」。
     */
    private suspend fun withFeederInfo(
        snapshot: FundHoldingParser.Snapshot,
        code: String
    ): FundHoldingParser.Snapshot {
        if (snapshot.coveragePercent > LOW_COVERAGE_FEEDER_PROBE) return snapshot
        return try {
            val mobile = mobileFetcher(code)
            if (mobile.etfCode.isBlank()) {
                snapshot
            } else {
                withFeederRatio(
                    snapshot.copy(etfCode = mobile.etfCode, etfName = mobile.etfName),
                    code
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.v("补 ETFCODE 失败（不影响本次快照）: $code ${e.message}", TAG)
            snapshot
        }
    }

    /**
     * 给联接基金补「持有目标 ETF 的比例」（`FundMNAssetAllocation.JJ`）。
     *
     * 只在**疑似联接**（有目标 ETF 代码 + 自己前十大很低）时才问，避免给普通基金白发请求。
     * 取不到就原样返回、记一行 WARN——二次穿透层据此**不缩放**并在说明里标注
     * 「未取得持有比例，按目标 ETF 100% 持仓估算」，绝不静默把 100% 当成真实比例。
     */
    private suspend fun withFeederRatio(
        snapshot: FundHoldingParser.Snapshot,
        code: String
    ): FundHoldingParser.Snapshot {
        if (snapshot.etfCode.isBlank() || snapshot.etfRatioPercent > 0.0) return snapshot
        if (snapshot.coveragePercent > LOW_COVERAGE_FEEDER_PROBE) return snapshot
        val ratio = try {
            allocationFetcher(code)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.v("取联接基金持有目标 ETF 比例失败: $code ${e.message}", TAG)
            null
        }
        if (ratio == null || !ratio.isFinite() || ratio <= 0.0 ||
            ratio > FundHoldingParser.MAX_RATIO_PERCENT
        ) {
            AppLogger.w(
                "联接基金未取得目标 ETF 持有比例，二次穿透不缩放: $code " +
                    "（${snapshot.etfName.ifBlank { snapshot.etfCode }}）",
                TAG
            )
            return snapshot
        }
        return snapshot.copy(etfRatioPercent = ratio)
    }

    /** 档案接口一个报告期的解析结果 → 快照。 */
    private fun snapshotOf(
        code: String,
        period: FundArchivesParser.Period,
        source: String
    ): FundHoldingParser.Snapshot = FundHoldingParser.Snapshot(
        fundCode = code,
        reportDate = period.reportDate,
        stocks = period.stocks,
        bondCount = period.bondCount,
        fofCount = 0,
        bondRatioPercent = period.bondRatioPercent,
        fofRatioPercent = 0.0,
        coveragePercent = period.coveragePercent,
        source = source
    )

    /** 档案接口的一次候选请求。 */
    internal data class ArchiveQuery(val year: Int, val month: Int, val source: String)

    /**
     * 按当前日期给出档案接口的候选报告期：**先最新全量期（半年报 / 年报），再最新季报期**。
     *
     * 披露节奏（法定截止日）：季报 4/30、半年报 8/31、年报次年 4/30。所以：
     * - 9 月及以后：本年半年报（6 月）已披露 → 全量期 = (本年, 6)；否则……
     * - 4~8 月：只有上年年报（12 月）是全量；
     * - 1~3 月：上年半年报（6 月）是最近的全量（上年年报 4/30 才截止，可能还没出）。
     *
     * 季报候选用于「新基金 / 报表还没出全量」的兜底，取最近一个已过披露日的季末。
     * 两个候选都是**月份**语义，与接口的 `month` 参数一一对应（3/6/9/12）。
     */
    internal fun archivePlan(nowMillis: Long): List<ArchiveQuery> {
        val calendar = Calendar.getInstance(TimeZone.getTimeZone("Asia/Shanghai")).apply {
            timeInMillis = nowMillis
        }
        val year = calendar.get(Calendar.YEAR)
        val month = calendar.get(Calendar.MONTH) + 1

        val full = when {
            month >= 9 -> ArchiveQuery(year, 6, FundHoldingParser.SOURCE_ARCHIVE_FULL)
            month >= 4 -> ArchiveQuery(year - 1, 12, FundHoldingParser.SOURCE_ARCHIVE_FULL)
            // 1~3 月：上年年报要 4/30 才截止，3 月还不能当「已披露」；最近的全量是上年半年报
            // （6/30，次年 8/31 已截止）。2026-12-23 前 3 月误与 4 月同支，提前请求年报，
            // 未披露时只能退到 Q3 季报（覆盖率 19%~28%）或移动端前十大。
            else -> ArchiveQuery(year - 1, 6, FundHoldingParser.SOURCE_ARCHIVE_FULL)
        }
        val quarter = when {
            month >= 11 -> ArchiveQuery(year, 9, FundHoldingParser.SOURCE_ARCHIVE_QUARTER)
            month >= 5 -> ArchiveQuery(year, 3, FundHoldingParser.SOURCE_ARCHIVE_QUARTER)
            else -> ArchiveQuery(year - 1, 9, FundHoldingParser.SOURCE_ARCHIVE_QUARTER)
        }
        return listOf(full, quarter)
    }

    /**
     * 受共享 [RequestDeadline] 约束的档案请求入口。
     *
     * 默认走真实网络：把剩余预算放进协程上下文，由 [fetchArchive] 传给 `awaitResponse`；
     * 注入的单测假源不读上下文，用 [withTimeout] 兜底，保证任何形态都不越 30s 墙钟。
     */
    private suspend fun fetchArchiveWithinBudget(
        fcode: String,
        year: Int,
        month: Int,
        bond: Boolean,
        deadline: RequestDeadline
    ): String {
        val remaining = deadline.remainingMs()
        if (remaining <= 0L) {
            AppLogger.w(
                "请求硬截止触发 GET 档案 code=$fcode type=${if (bond) "zqcc" else "jjcc"} " +
                    "period=$year/$month timeout=${Timeouts.REQUEST_HARD_DEADLINE_MS}ms " +
                    "remaining=0ms（不再发起后续候选）",
                TAG
            )
            throw SocketTimeoutException("请求超过硬截止时间 ${Timeouts.REQUEST_HARD_DEADLINE_MS}ms")
        }
        val fetcher = archiveFetcher
        if (fetcher === defaultArchiveFetcher) {
            return withContext(deadline) { fetcher(fcode, year, month, bond) }
        }
        val startedAt = System.currentTimeMillis()
        return try {
            withTimeout(remaining) { fetcher(fcode, year, month, bond) }
        } catch (e: TimeoutCancellationException) {
            // 区分两类 TimeoutCancellationException（它是 CancellationException 的子类）：
            // 1. 本函数自己的 withTimeout 到点（注入假源的兜底墙钟）→ 转成 SocketTimeoutException
            //    走「硬截止」语义，调用方据此不再试下一个候选；
            // 2. 外层协程取消（上级 withTimeout 先到 / cancel）→ 此时当前 Job 已不活跃，
            //    必须原样重抛，否则结构化取消被吞、外层超时被误报成硬截止并继续走移动端回落。
            // 判据：自身超时只取消 withTimeout 的子协程，外层 Job 仍活跃；外层取消时
            // 当前协程的 Job 已取消（isActive=false）。
            if (!currentCoroutineContext().isActive) throw e
            AppLogger.w(
                "请求硬截止触发 档案取数点 code=$fcode type=${if (bond) "zqcc" else "jjcc"} " +
                    "period=$year/$month timeout=${remaining}ms " +
                    "elapsed=${System.currentTimeMillis() - startedAt}ms",
                TAG
            )
            throw SocketTimeoutException("请求超过硬截止时间 ${Timeouts.REQUEST_HARD_DEADLINE_MS}ms")
        }
    }

    /** 网页端档案接口：桌面 UA + Referer（移动端 UA 反而拿不到，与移动端接口相反）。 */
    private suspend fun fetchArchive(
        fcode: String,
        year: Int,
        month: Int,
        bond: Boolean
    ): String {
        val urlType = if (bond) "zqcc" else "jjcc"
        val url = APIEndpoints.Eastmoney.BASE_URL +
            APIEndpoints.Eastmoney.FUND_ARCHIVES_PATH +
            "?type=$urlType" +
            "&code=$fcode&topline=10&year=$year&month=$month&rt=0.1"
        AppLogger.v(AppLogger.sanitizeForLog("GET $url"), TAG)
        val request = Request.Builder()
            .url(url)
            .addHeader("User-Agent", APIEndpoints.Headers.USER_AGENT)
            .addHeader("Referer", "${APIEndpoints.Eastmoney.BASE_URL}/ccmx_$fcode.html")
            .build()
        val startedAt = System.currentTimeMillis()
        val remaining = currentRequestDeadlineRemainingMs(Timeouts.REQUEST_HARD_DEADLINE_MS)
        if (remaining <= 0L) {
            AppLogger.w(
                "请求硬截止触发 GET ${AppLogger.sanitizeForLog(url)} " +
                    "timeout=${Timeouts.REQUEST_HARD_DEADLINE_MS}ms remaining=0ms（候选请求不再发起）",
                TAG
            )
            throw SocketTimeoutException("请求超过硬截止时间 ${Timeouts.REQUEST_HARD_DEADLINE_MS}ms")
        }
        val response = client.newCall(request).awaitResponse(remaining)
        response.use {
            // 档案请求级一行（2026-12-21）：代码 / URL 类型 / 闸门是否放行 / 熔断余量 /
            // HTTP 状态，复盘「这轮为什么没数据」只看这一行。频度被 1 次/秒的令牌桶封顶。
            AppLogger.i(
                "档案请求 code=$fcode type=$urlType period=$year/$month gate=allow " +
                    "cooldown=${FundArchiveTrafficGate.remainingCooldownSeconds()}s " +
                    "http=${it.code} bytes=${it.body?.contentLength() ?: -1L} " +
                    "costMs=${System.currentTimeMillis() - startedAt}",
                TAG
            )
            if (it.code == FundArchiveTrafficGate.THROTTLE_HTTP_CODE) {
                // 东财的「请求过密」：单独一类，编排层据此当轮停用档案并回落移动端。
                throw FundArchiveTrafficGate.ThrottledException(
                    "档案源 HTTP ${it.code}: fundCode=$fcode"
                )
            }
            if (!it.isSuccessful) {
                throw FundHoldingParser.FundHoldingParseException(
                    "档案源 HTTP ${it.code}: fundCode=$fcode",
                    FundHoldingParser.FailureKind.SOURCE
                )
            }
            return ResponseBodyLimits.readTextLimited(it.body)
                ?: throw FundHoldingParser.FundHoldingParseException(
                    "档案响应体为空或超过大小上限: fundCode=$fcode",
                    FundHoldingParser.FailureKind.SOURCE
                )
        }
    }

    /**
     * 移动端回落：只带 UA + Referer，不额外塞 Accept / Accept-Encoding（主链路口径不动）。
     *
     * **同样过 [FundArchiveTrafficGate]**：它和档案接口同域名，回落批也不允许 10~20 次/秒
     * 的瞬时脉冲（2026-12-19 真机事故的直接诱因之一）。
     */
    private suspend fun fetchFromMobile(code: String): FundHoldingParser.Snapshot {
        // 串号静默窗（2027-01-01 真机诊断）：同域任一接口刚发现「返回其他基金的数据」，
        // 说明出口 IP 正处于东财配额限流窗口，此刻移动端持仓对任意 FCODE 都回同一份固定前十大。
        // 窗口内一个请求都不发、一份响应都不采信（连「第一只」也不放过）。
        val guardNow = nowProvider()
        if (FundMobileGuard.isQuarantined(guardNow)) {
            throw FundHoldingParser.FundHoldingParseException(
                "移动端持仓处于限流串号静默窗（剩余 " +
                    "${FundMobileGuard.quarantineRemainingMs(guardNow) / 1000}s）: fundCode=$code",
                FundHoldingParser.FailureKind.SOURCE,
                gateShortCircuited = true
            )
        }
        if (HostTrafficGate.isBlocked(HostTrafficGate.HOST_FUND_MOBILE)) {
            throw FundHoldingParser.FundHoldingParseException(
                "移动端持仓接口同域限流熔断中: fundCode=$code",
                FundHoldingParser.FailureKind.SOURCE,
                gateShortCircuited = true
            )
        }
        try {
            HostTrafficGate.acquire(HostTrafficGate.HOST_FUND_MOBILE, TrafficPriority.INTERACTIVE)
        } catch (e: HostTrafficGate.ThrottledException) {
            throw FundHoldingParser.FundHoldingParseException(
                "移动端持仓接口同域限流熔断中: fundCode=$code",
                FundHoldingParser.FailureKind.SOURCE,
                gateShortCircuited = true
            )
        }
        val fcode = requestFcode(code)
        val url = APIEndpoints.Eastmoney.MOBILE_BASE_URL +
            APIEndpoints.Eastmoney.FUND_HOLDINGS_PATH +
            "?FCODE=$fcode&deviceid=Wap&plat=Wap&product=EFund&version=2.0.0"
        AppLogger.v(AppLogger.sanitizeForLog("GET $url"), TAG)

        val request = Request.Builder()
            .url(url)
            // 移动端接口必须带手机 UA：桌面 UA 会返回 ErrCode=61136403（真机实测 109 只全挂）。
            .addHeader("User-Agent", APIEndpoints.Headers.MOBILE_UA)
            .addHeader("Referer", APIEndpoints.Headers.EASTMONEY_REFERER)
            .build()

        val mobileStartedAt = System.currentTimeMillis()
        val response = client.newCall(request).awaitResponse(Timeouts.REQUEST_HARD_DEADLINE_MS)
        response.use {
            // 移动端请求级一行（2026-12-21）：与档案那行同形（http/bytes/costMs）。
            // 空档案分支现在会问**两次**移动端，没有这一行就分不清「第二次补 ETFCODE 也空」
            // 到底是回了 200 但没代码，还是直接 5xx/超时——决定该改解析还是改重试。
            // 频度同样被 1 次/秒的令牌桶封顶，不会刷屏。
            AppLogger.i(
                "移动端持仓 code=$code fcode=$fcode http=${it.code} " +
                    "bytes=${it.body?.contentLength() ?: -1L} " +
                    "costMs=${System.currentTimeMillis() - mobileStartedAt}",
                TAG
            )
            if (it.code == HostTrafficGate.THROTTLE_HTTP_CODE ||
                it.code == HostTrafficGate.TOO_MANY_REQUESTS_HTTP_CODE
            ) {
                HostTrafficGate.markThrottled(
                    HostTrafficGate.HOST_FUND_MOBILE,
                    "mobile:$code",
                    it.code
                )
            }
            if (!it.isSuccessful) {
                throw FundHoldingParser.FundHoldingParseException(
                    "持仓源 HTTP ${it.code}: fundCode=$code",
                    FundHoldingParser.FailureKind.SOURCE
                )
            }
            val body = ResponseBodyLimits.readTextLimited(it.body)
                ?: throw FundHoldingParser.FundHoldingParseException(
                    "持仓响应体为空或超过大小上限: fundCode=$code",
                    FundHoldingParser.FailureKind.SOURCE
                )
            val snapshot = FundHoldingParser.parse(body, code)
            return validateMobileSnapshot(code, fcode, snapshot)
        }
    }

    /**
     * 移动端持仓回落响应的**身份/伪包防护**（2027-01-01 真机诊断）。
     *
     * `FundMNInverstPosition` 的响应里没有基金代码，限流后对任意 FCODE 都返回同一份
     * 固定前十大（实测 2176 字节、10 只股票、coverage 73.9%），无法直接判身份。两道闸：
     * 1. 先看 [FundMobileGuard] 的串号静默窗（同域净值/画像/档案接口刚发现串号）；
     * 2. 记指纹看同一份持仓是否在窗口内已经属于**另一只基金**：命中后调轻量档案接口
     *    （带 `FCODE`）自证一次。一致 → 是 A/C 份额等共享组合，放行；不符 → 计入身份不符、
     *    打开静默窗并丢弃；无法确认（请求失败/缺 FCODE）→ 同样丢弃，宁缺毋滥。
     */
    private suspend fun validateMobileSnapshot(
        code: String,
        fcode: String,
        snapshot: FundHoldingParser.Snapshot
    ): FundHoldingParser.Snapshot {
        val now = nowProvider()
        if (FundMobileGuard.isQuarantined(now)) {
            throw FundHoldingParser.FundHoldingParseException(
                "移动端持仓处于限流串号静默窗（剩余 " +
                    "${FundMobileGuard.quarantineRemainingMs(now) / 1000}s）: fundCode=$code",
                FundHoldingParser.FailureKind.SOURCE,
                gateShortCircuited = true
            )
        }
        val duplicateOf = FundMobileGuard.recordAndFindDuplicate(fcode, snapshot, now)
            ?: return snapshot
        val probe = probeMobileIdentity(fcode)
        if (probe.status == SourceIdentity.MATCH) {
            AppLogger.i(
                "移动端持仓与 $duplicateOf 同指纹但档案接口身份一致（份额共享组合）: " +
                    "code=$code fcode=$fcode",
                TAG
            )
            return snapshot
        }
        if (probe.status == SourceIdentity.MISMATCH) {
            SourceIdentityGuard.record(
                source = "fund_holding_mobile",
                requestedCode = fcode,
                observedCode = probe.observedCode,
                status = SourceIdentity.MISMATCH,
                detail = "移动端持仓同指纹跨基金，档案接口返回其他基金"
            )
            FundMobileGuard.markIdentityMismatch(
                "fund_holding_mobile", fcode, probe.observedCode, now
            )
        }
        throw FundHoldingParser.FundHoldingParseException(
            "移动端持仓疑似限流固定包（与 $duplicateOf 同指纹，身份自检=${probe.status}" +
                "${probe.observedCode?.let { " observed=$it" } ?: ""}）: fundCode=$code",
            FundHoldingParser.FailureKind.SOURCE
        )
    }

    /**
     * 用带 `FCODE` 的轻量档案接口（`FundMNBasicInformation`）给移动端持仓响应自证身份。
     *
     * 只在「同指纹跨基金」这一罕见分支上调用（A/C 份额 / 限流固定包），不增加常规回落的请求量。
     * 任何失败都归为 [SourceIdentity.UNVERIFIABLE]，由调用方按不可信丢弃。
     */
    private suspend fun probeMobileIdentity(fcode: String): SourceIdentityCheck {
        // 静默窗内任何 fundmobapi 请求只会再拿回 161226，直接判无法自证、不再浪费请求
        if (FundMobileGuard.isQuarantined(nowProvider())) {
            return SourceIdentityCheck(
                SourceIdentity.UNVERIFIABLE, fcode, detail = "串号静默窗中，跳过自证请求"
            )
        }
        val url = APIEndpoints.Eastmoney.MOBILE_BASE_URL +
            APIEndpoints.Eastmoney.FUND_BASIC_INFO_PATH +
            "?FCODE=$fcode&deviceid=Wap&plat=Wap&product=EFund&version=2.0.0"
        val request = Request.Builder()
            .url(url)
            .addHeader("User-Agent", APIEndpoints.Headers.MOBILE_UA)
            .addHeader("Referer", APIEndpoints.Headers.EASTMONEY_REFERER)
            .build()
        return try {
            if (HostTrafficGate.isBlocked(HostTrafficGate.HOST_FUND_MOBILE)) {
                return SourceIdentityCheck(
                    SourceIdentity.UNVERIFIABLE, fcode, detail = "同域限流熔断中，无法自证身份"
                )
            }
            HostTrafficGate.acquire(HostTrafficGate.HOST_FUND_MOBILE, TrafficPriority.INTERACTIVE)
            val response = client.newCall(request).awaitResponse(Timeouts.REQUEST_HARD_DEADLINE_MS)
            response.use {
                if (it.code == HostTrafficGate.THROTTLE_HTTP_CODE ||
                    it.code == HostTrafficGate.TOO_MANY_REQUESTS_HTTP_CODE
                ) {
                    HostTrafficGate.markThrottled(
                        HostTrafficGate.HOST_FUND_MOBILE,
                        "identity:$fcode",
                        it.code
                    )
                }
                if (!it.isSuccessful) {
                    return SourceIdentityCheck(
                        SourceIdentity.UNVERIFIABLE, fcode, detail = "HTTP ${it.code}"
                    )
                }
                val body = ResponseBodyLimits.readTextLimited(it.body)
                    ?: return SourceIdentityCheck(
                        SourceIdentity.UNVERIFIABLE, fcode, detail = "响应为空"
                    )
                val observed = try {
                    JSONObject(body).optJSONObject("Datas")
                        ?.optString("FCODE", "")
                        ?.trim()
                        .orEmpty()
                } catch (e: Exception) {
                    ""
                }
                if (observed.isEmpty()) {
                    return SourceIdentityCheck(
                        SourceIdentity.UNVERIFIABLE, fcode, detail = "响应缺少 FCODE"
                    )
                }
                SourceIdentityCheck(
                    status = SourceIdentityGuard.checkCode(fcode, observed),
                    requestedCode = fcode,
                    observedCode = observed,
                    detail = "移动端持仓身份自检"
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            SourceIdentityCheck(
                SourceIdentity.UNVERIFIABLE, fcode, detail = "身份自检失败: ${e.message}"
            )
        }
    }

    /**
     * 联接基金持有目标 ETF 的占净值比（移动端 `FundMNAssetAllocation` 的 `JJ`）。
     *
     * 纯增强：任何失败（HTTP 非 2xx / 空体 / 字段缺失）都返回 null，由调用方按「未取得」
     * 处理并标注，不影响持仓快照本身。响应约 1KB，只对疑似联接的基金请求。
     */
    private suspend fun fetchFundInvestmentRatio(code: String): Double? {
        // 资产配置接口同样是东财移动端：与移动端持仓共用 fundmobapi 的同域预算。
        if (HostTrafficGate.isBlocked(HostTrafficGate.HOST_FUND_MOBILE)) return null
        // 注意：这里**不**跟随 [FundMobileGuard] 串号静默窗短路。2027-01-02 真机复现：
        // FundMNBasicInformation / FundMNInverstPosition 配额耗尽后整片回 161226 / 固定 10 股时，
        // FundMNAssetAllocation 仍按 FCODE 返回各自真实的 JJ 占比（501225=93.72、013402=94.39）。
        // 若一起短路，fundInvestmentPercent 恒为 0 → QDII-FOF 判定（>=60%）失效 →
        // 501225/013402 从 QDII 穿透掉回「档案与移动端均无明细」。解析器仍校验 0~100 有限值。
        val fcode = requestFcode(code)
        val url = APIEndpoints.Eastmoney.MOBILE_BASE_URL +
            APIEndpoints.Eastmoney.FUND_ASSET_ALLOCATION_PATH +
            "?FCODE=$fcode&deviceid=Wap&plat=Wap&product=EFund&version=2.0.0"
        val request = Request.Builder()
            .url(url)
            .addHeader("User-Agent", APIEndpoints.Headers.MOBILE_UA)
            .addHeader("Referer", APIEndpoints.Headers.EASTMONEY_REFERER)
            .build()
        return try {
            // acquire 在 try 内：排队期间同域熔断抛 ThrottledException → 按未取得处理（null）
            HostTrafficGate.acquire(HostTrafficGate.HOST_FUND_MOBILE, TrafficPriority.INTERACTIVE)
            val response = client.newCall(request).awaitResponse(Timeouts.REQUEST_HARD_DEADLINE_MS)
            response.use {
                if (it.code == HostTrafficGate.THROTTLE_HTTP_CODE ||
                    it.code == HostTrafficGate.TOO_MANY_REQUESTS_HTTP_CODE
                ) {
                    HostTrafficGate.markThrottled(
                        HostTrafficGate.HOST_FUND_MOBILE,
                        "allocation:$code",
                        it.code
                    )
                }
                if (!it.isSuccessful) return null
                val body = ResponseBodyLimits.readTextLimited(it.body) ?: return null
                // 带请求码做行级身份自检：行 FCODE 与请求码不符的行直接丢弃（2027-01-02 复核）。
                FundHoldingParser.parseFundInvestmentRatio(body, fcode)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.v("资产配置接口失败: $fcode ${e.message}", TAG)
            null
        }
    }

    /**
     * 基金画像（`FTYPE` / `INDEXCODE`）：与净值链路同一个移动端端点，只取两个字段。
     *
     * 纯增强：任何失败（HTTP 非 2xx / 空体 / 字段缺失）都返回 null，由调用方按
     * 「画像未取得」退回既有归因；不抛异常、不计熔断。响应约 2~3KB，且只在
     * 「没有可用股票行」的基金上按持仓 TTL 抓一次。
     */
    private suspend fun fetchFundProfile(code: String): FundNavParser.FundMeta? {
        if (HostTrafficGate.isBlocked(HostTrafficGate.HOST_FUND_MOBILE)) return null
        // 串号静默窗内不白跑：限流时任何人问画像都回同一只基金，parseMeta 也会拒。
        if (FundMobileGuard.isQuarantined(nowProvider())) return null
        val fcode = requestFcode(code)
        val url = APIEndpoints.Eastmoney.MOBILE_BASE_URL +
            APIEndpoints.Eastmoney.FUND_BASIC_INFO_PATH +
            "?FCODE=$fcode&deviceid=Wap&plat=Wap&product=EFund&version=2.0.0"
        AppLogger.v(AppLogger.sanitizeForLog("GET $url"), TAG)
        val request = Request.Builder()
            .url(url)
            .addHeader("User-Agent", APIEndpoints.Headers.MOBILE_UA)
            .addHeader("Referer", APIEndpoints.Headers.EASTMONEY_REFERER)
            .build()
        return try {
            // acquire 在 try 内：排队期间同域熔断按画像未取得处理（null）
            HostTrafficGate.acquire(HostTrafficGate.HOST_FUND_MOBILE, TrafficPriority.INTERACTIVE)
            val response = client.newCall(request).awaitResponse(Timeouts.REQUEST_HARD_DEADLINE_MS)
            response.use {
                if (it.code == HostTrafficGate.THROTTLE_HTTP_CODE ||
                    it.code == HostTrafficGate.TOO_MANY_REQUESTS_HTTP_CODE
                ) {
                    HostTrafficGate.markThrottled(
                        HostTrafficGate.HOST_FUND_MOBILE,
                        "profile:$code",
                        it.code
                    )
                }
                if (!it.isSuccessful) return null
                val body = ResponseBodyLimits.readTextLimited(it.body) ?: return null
                FundNavParser.parseMeta(body, fcode)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.v("基金画像接口失败: $fcode ${e.message}", TAG)
            null
        }
    }
}
