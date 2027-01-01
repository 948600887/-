package com.example.stockdiary.data.repository

import com.example.stockdiary.common.DataMaintenanceGate
import com.example.stockdiary.data.contract.withHeartbeat
import com.example.stockdiary.data.dividend.DividendRecord
import com.example.stockdiary.data.dividend.isFetchedToday
import com.example.stockdiary.data.dividend.shouldRefetchOtc
import com.example.stockdiary.network.FundDividendApiService
import com.example.stockdiary.utils.AppLogger
import com.example.stockdiary.utils.StockCodeManager
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 分红预取的轮次编排（按 SyncBudget 预算推进）。
 *
 * 从 [DividendRepository] 外提：本类只决定「这一轮抓哪些、并发多少、何时因预算收手」，
 * 单标的的缓存判定、抓取与写库仍由仓库注入的两个函数完成。限速 / 退避 / 预算语义
 * 与改造前逐行一致。
 *
 * 与 [DividendRepository.prefetchDividendsBatch] 并存：这版按调用方传入的预算跳过后续代码、
 * 超时不写缓存（「抓过且没有分红」的结论留空，之后按需抓取再补，不丢数据）。
 *
 * 命名说明（2027-01-01）：原类名 DividendPrefetchScheduler 与 data/sync 包下 WorkManager
 * 周期调度的同名类撞名，本类管的是**进程内预算编排**，故更名 DividendPrefetchBudgetScheduler；
 * WorkManager 侧的类名不变。
 */
internal class DividendPrefetchBudgetScheduler(
    private val memoryCache: DividendMemoryCache,
    private val fetchStateStore: DividendFetchStateStore
) {

    /**
     * 预取分红逐条抓取的并发上限。
     *
     * 从前是 8，在天天基金这一唯一场外基金主源上，8 并发首发会在一波内打出多个 514；
     * 现降到 2，与基金源 fhsp 健康档(2) 对齐、刻意低于同步总闸(6)，根治 514 首发浪涌。
     */
    private val maxConcurrentFetch = 2

    /**
     * 预取互斥闸：前台刷新后的后台预取、日历页预取、定期补齐 Worker 只能有一份在跑。
     *
     * 抢不到锁时**不再直接丢弃本轮**：
     * - 先短等 [GATE_WAIT_MS]：旧轮被取消后 `finally` 里还有一次 NonCancellable 落盘，
     *   紧接着启动的新轮若立即 tryLock 会撞上这把锁，表现为日志里大量
     *   「已有分红预取在进行，本轮跳过」——短等即可接住这种毫秒级竞态；
     * - 若锁仍被长轮（如 Worker 4 分钟预算）持有，则把本次请求**并入待续跑队列**，
     *   由当前持有者在结束本轮后按顺序接续执行，不再丢弃。
     * 前台刷新本身不会被 Worker 的剩余预算阻塞（最多等 [GATE_WAIT_MS] 即返回）。
     */
    private val prefetchGate = Mutex()

    /** 一次待执行的分红预取请求（含调用方注入的抓取入口，接续时按各自回调执行） */
    private data class PrefetchRequest(
        val symbols: List<String>,
        val forceRefresh: Boolean,
        val timeBudgetMs: Long,
        val prefetchBatch: suspend (List<String>, Boolean) -> Map<String, List<DividendRecord>>,
        val fetchSingle: suspend (String, Boolean, Map<String, List<DividendRecord>>?) -> List<DividendRecord>,
        val onOtcRateLimited: () -> Unit,
        val sourceSegments: (() -> String)?
    )

    /** 待续跑队列：只在锁外入队、持锁时出队，用独立锁保护 */
    private val pendingLock = Any()
    private val pendingRequests = ArrayDeque<PrefetchRequest>()

    /**
     * 老入口：逐条抓一批标的的分红（内部先跑一次 [prefetchBatch] 批量预取）。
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
    suspend fun prefetch(
        symbols: List<String>,
        forceRefresh: Boolean = false,
        timeBudgetMs: Long = 0L,
        /** 批量预取入口；**按调用传入**而不是构造时捕获，保证 spyk 的桩仍然生效。 */
        prefetchBatch: suspend (List<String>, Boolean) -> Map<String, List<DividendRecord>>,
        /** 单标的抓取入口；同上，按调用传入以保持可测性。 */
        fetchSingle: suspend (String, Boolean, Map<String, List<DividendRecord>>?) -> List<DividendRecord>,
        /** 本轮撞到天天基金限流（514/429）时回调，由仓库记下供 UI 只提示一次。 */
        onOtcRateLimited: () -> Unit,
        /**
         * 读并清零「本轮各源分段计数」的文本（2026-12-21）。
         *
         * 按调用传入而不是构造时捕获：调度器只拿到几个 lambda，拿不到仓库实例；
         * 默认 null = 不采集（测试替身 / 旧调用方），此时汇总行不追加 `源分段` 段，
         * 既有断言与口径完全不变。
         */
        sourceSegments: (() -> String)? = null
    ) {
        // F-01：清空数据/恢复备份期间不抓分红、不写抓取状态
        if (DataMaintenanceGate.isActive()) {
            AppLogger.i("数据维护中，跳过分红预取", "DividendRepository")
            return
        }
        val request = PrefetchRequest(
            symbols = symbols,
            forceRefresh = forceRefresh,
            timeBudgetMs = timeBudgetMs,
            prefetchBatch = prefetchBatch,
            fetchSingle = fetchSingle,
            onOtcRateLimited = onOtcRateLimited,
            sourceSegments = sourceSegments
        )
        if (!acquireGate()) {
            val queued = enqueuePending(request)
            AppLogger.i(
                "已有分红预取在进行，本轮并入待续跑队列（队列 $queued 个，当前轮结束后接续，不丢弃）",
                "DividendRepository"
            )
            return
        }
        try {
            // 持锁期间循环执行：先跑本轮，再依次接续在等待期间入队的请求。
            // 每个请求独立 begin/endBatch，预算与进度各自结算。
            var current: PrefetchRequest? = request
            while (current != null) {
                val req = current
                // 维护期（清空数据/恢复备份）到来：放弃剩余排队请求，本轮直接收尾
                if (DataMaintenanceGate.isActive()) {
                    AppLogger.i("数据维护中，终止分红预取轮次（含待续跑队列）", "DividendRepository")
                    synchronized(pendingLock) { pendingRequests.clear() }
                    break
                }
                // 整轮抓取状态改成「内存即时 + 轮末一次 commit」：逐只 apply 的异步落盘
                // 在进程刚被回收时会丢，导致下一轮冷启动重抓。批次内的读取仍即时准确。
                fetchStateStore.beginBatch()
                try {
                    prefetchLocked(
                        req.symbols, req.forceRefresh, req.timeBudgetMs,
                        req.prefetchBatch, req.fetchSingle, req.onOtcRateLimited, req.sourceSegments
                    )
                } finally {
                    // 正常结束、预算用尽、取消、抛异常都要落盘；NonCancellable 保证取消后
                    // 仍能切到 IO 完成这一次同步 commit（不能在主线程做磁盘写）
                    withContext(NonCancellable + Dispatchers.IO) {
                        fetchStateStore.endBatch()
                    }
                }
                current = synchronized(pendingLock) { pendingRequests.removeFirstOrNull() }
            }
        } finally {
            prefetchGate.unlock()
        }
    }

    /** 先直接抢锁；失败时短等收尾落盘释放，仍拿不到返回 false（由调用方并入待续跑队列） */
    private suspend fun acquireGate(): Boolean {
        if (prefetchGate.tryLock()) return true
        return withTimeoutOrNull(GATE_WAIT_MS) { prefetchGate.lock() } != null
    }

    private fun enqueuePending(request: PrefetchRequest): Int = synchronized(pendingLock) {
        if (pendingRequests.size >= MAX_PENDING_REQUESTS) {
            val tail = pendingRequests.removeLast()
            pendingRequests.addLast(
                tail.copy(
                    symbols = (tail.symbols + request.symbols).distinct(),
                    forceRefresh = tail.forceRefresh || request.forceRefresh,
                    timeBudgetMs = maxOf(tail.timeBudgetMs, request.timeBudgetMs)
                )
            )
        } else {
            pendingRequests.addLast(request)
        }
        pendingRequests.size
    }

    /** [prefetch] 的加锁实现：互斥与去重只在上一层处理，抓取语义原样保留 */
    private suspend fun prefetchLocked(
        symbols: List<String>,
        forceRefresh: Boolean,
        timeBudgetMs: Long,
        prefetchBatch: suspend (List<String>, Boolean) -> Map<String, List<DividendRecord>>,
        fetchSingle: suspend (String, Boolean, Map<String, List<DividendRecord>>?) -> List<DividendRecord>,
        onOtcRateLimited: () -> Unit,
        /** 每源分段计数入口，见 [prefetch] 同名参数 */
        sourceSegments: (() -> String)? = null
    ) {
        withContext(Dispatchers.IO) {
            // 本轮观测标识与起点：prefetch 也会被日历页直接调用（不经价格同步
            // 轮次），所以自带一个轻量序号；roundStartMs 用来判定 markFetched / markFailed
            // 写下的时间戳是否属于本轮。两者只服务于收尾那一行 INFO，不参与任何决策。
            val roundId = prefetchRoundSeq.incrementAndGet()
            val roundStartMs = System.currentTimeMillis()

            // 本轮「天天基金限流」信号：只记开始值，**不清零**共享计数。
            // 资产页刷新与日历预取并发时，任何一方清零都会抹掉对方的信号；
            // 轮末用前后差值判断「这一轮」是否新增了限流。
            val rateLimitSignalAtStart = FundDividendApiService.otcRateLimitSignal

            if (DataMaintenanceGate.isActive()) return@withContext
            val normalizedSymbols = symbols.map { StockCodeManager.normalizeSymbol(it) }.distinct()

            val batchResults = prefetchBatch(normalizedSymbols, forceRefresh)

            // 逐条阶段按「最久没发生过（成功或失败）」重排（批量阶段保持调用方原顺序，不受影响）。
            // 时间预算会自然截断一轮的抓取量，排序保证每轮推进的是**不同的一批**：
            // 上轮被 514/退避短路的仍留队首，本轮刚成功/刚失败的因时间戳排到队尾。
            // 只按 lastFetchedAt 排不够——反复失败的标的 lastFetchedAt 永远是 null，
            // 会一直钉在队首、每轮先吃预算，后面的标的被时间预算长期截断（饿死）。
            // 把失败时间也算进「最后一次尝试」，失败者让位给还没轮到过的标的；
            // 退避窗仍由 markFailed 负责，这里只改顺序、不新增任何请求。
            val orderedSymbols = prioritizeDividendSymbols(
                symbols = normalizedSymbols,
                lastFetchedAt = normalizedSymbols.associateWith { fetchStateStore.lastFetchedAt(it) },
                // 「最后尝试」同时取失败时间与预取轮次进度时间：本轮真正处理过的标的（含缓存命中/
                // 通用异常）排到队尾，预算跳过的没有进度标记仍留队首，下一轮从断点接续而不是从头撞预算。
                lastAttemptAt = normalizedSymbols.associateWith {
                    val failedAt = fetchStateStore.lastFailedAt(it) ?: 0L
                    val attemptedAt = fetchStateStore.lastPrefetchAttemptAt(it) ?: 0L
                    maxOf(failedAt, attemptedAt).takeIf { v -> v > 0L }
                }
            )

            // 预算截止时刻：超时后不再启动新代码的逐条抓取
            val deadline = if (timeBudgetMs > 0L) System.currentTimeMillis() + timeBudgetMs else 0L
            val checkedCount = AtomicInteger(0)

            // 本轮收尾汇总所需的纯观测簿记。逐标的的 WARN 会被 app.log 的环形缓冲冲掉
            // 大半，事后只能靠正则从几 MB 日志里捞；这里在并发子任务里只做内存计数，
            // 最后统一打一行 INFO，不新增任何循环内日志、不改抓取 / 缓存 / 退避行为。
            val successCount = AtomicInteger(0)
            val unavailableCount = AtomicInteger(0)
            val skippedCodes = ConcurrentLinkedQueue<String>()

            // 心跳：这个阶段是刷新链路里第二长的静默期（批量之后是逐条级联），
            // 从前只有开始/结束各一行日志，卡住时完全看不出走到哪
            withHeartbeat(
                tag = "DividendRepository",
                phase = "分红预取",
                status = {
                    val leftSeconds =
                        if (deadline > 0L) ((deadline - System.currentTimeMillis()) / 1000).coerceAtLeast(0L)
                        else null
                    "已检查 ${checkedCount.get()}/${normalizedSymbols.size} 个代码" +
                        (leftSeconds?.let { "，预算剩余 ${it}s" } ?: "")
                }
            ) {
                // 本轮真正发起逐条抓取的标的数（含被时间预算拦下的）。
                // 先按重排后的顺序筛出待抓集合，再以 maxConcurrentFetch 个一片顺序推进：
                // 从前「一次性 launch N 个 async + Semaphore」的恢复顺序不确定，上一轮跳过
                // 的队首标的可能被并发调度挤到后面；分片顺序执行既保持原并发上限，又保证
                // 接续顺序严格按 prioritizeDividendSymbols 的队列前进。
                val toFetch = orderedSymbols.filter { symbol ->
                    val entry = memoryCache.get(symbol)
                    val isOtc = StockCodeManager.isOTCFund(symbol)
                    val ttlExpired = entry == null || !entry.isValid(DIVIDEND_CACHE_TTL_MS)
                    if (isOtc) {
                        // 手动刷新(forceRefresh)时，场外基金只补抓「TTL 已过期 且 今天还没成功抓过」的，
                        // 避免每次刷新把所有场外基金打一遍再踩 514 请求风暴；非手动刷新维持原 TTL 语义。
                        shouldRefetchOtc(
                            ttlExpired = ttlExpired,
                            forceRefresh = forceRefresh,
                            fetchedToday = isFetchedToday(symbol)
                        )
                    } else {
                        // 非场外基金：forceRefresh 之外，还要求「今天没成功抓过」。
                        // 缓存是进程内的，进程被杀后必然为空；只看 ttlExpired 会让
                        // 定期任务在冷启动后把前台今天刚抓过的标的全量重拉一遍。
                        forceRefresh || (ttlExpired && !isFetchedToday(symbol))
                    }
                }
                val attempted = toFetch.size
                coroutineScope {
                    for (chunk in toFetch.chunked(maxConcurrentFetch)) {
                        chunk.map { symbol ->
                            async {
                                // 维护期到来：本片不发请求（也不记尝试进度）
                                if (DataMaintenanceGate.isActive()) {
                                    skippedCodes.add(symbol)
                                    return@async
                                }
                                // 预算检查放在真正启动这一片之前（而不是创建协程时）：
                                // 排在后面的片要等前一片结束才进入，预算耗尽时会被拦下。
                                if (deadline > 0L && System.currentTimeMillis() > deadline) {
                                    AppLogger.w(
                                        "分红预取达到时间预算，跳过 $symbol（留待下轮接续）",
                                        "DividendRepository"
                                    )
                                    // 预算跳过的标的本轮同样没取到数，只记进汇总清单，
                                    // 不额外打一行日志（原有 WARN 保持原样）。
                                    skippedCodes.add(symbol)
                                    return@async
                                }
                                checkedCount.incrementAndGet()
                                try {
                                    fetchSingle(symbol, forceRefresh, batchResults)
                                } finally {
                                    // 无论成功/失败/命中缓存/抛异常都记本轮进度，保证每轮推进不同批次
                                    fetchStateStore.markPrefetchAttempted(symbol)
                                }

                                // 纯观测分类：fetchSingle 内部把「源应答」
                                // 写进 fetchState（markFetched），把「全源未应答」
                                // 写进失败标记（markFailed），两者都在仓库作用域可读。
                                // 只比时间戳，不改变任何返回语义、不触发重试 / 退避。
                                val fetchedAt = fetchStateStore.lastFetchedAt(symbol)
                                if (fetchedAt != null && fetchedAt >= roundStartMs) {
                                    successCount.incrementAndGet()
                                } else {
                                    skippedCodes.add(symbol)
                                    val failedAt = fetchStateStore.lastFailedAt(symbol)
                                    if (failedAt != null && failedAt >= roundStartMs) {
                                        unavailableCount.incrementAndGet()
                                    }
                                }
                            }
                        }.awaitAll()
                    }
                }

                // 轮末做差：只有本轮新增的限流才计入提示；不消费也不清零共享计数，
                // 并发轮次各自判断、互不影响。仓库实例级结论由 consumeOtcRateLimitWarning
                // 读即清零，供 VM 每次刷新只提示一次。
                if (FundDividendApiService.otcRateLimitSignal > rateLimitSignalAtStart) {
                    onOtcRateLimited()
                }

                // ===== 分红预取阶段收尾：只打一行汇总 =====
                // 纯观测：不把 514 当错误处理、不触发任何重试 / 退避 / 缓存写入。
                val rateLimitDelta =
                    (FundDividendApiService.otcRateLimitSignal - rateLimitSignalAtStart)
                        .coerceAtLeast(0L).toInt()
                AppLogger.i(
                    formatDividendPrefetchSummary(
                        roundId = roundId,
                        totalSymbols = normalizedSymbols.size,
                        attempted = attempted,
                        success = successCount.get(),
                        unavailable = unavailableCount.get(),
                        rateLimitDelta = rateLimitDelta,
                        skippedCodes = skippedCodes.toList(),
                        // 每源分段计数（读即清零）：回答「这一轮请求花在哪个源上」。
                        // 未传采集入口时为空串 → 汇总行不追加该段（既有口径不变）。
                        sourceSegments = runCatching { sourceSegments?.invoke() ?: "" }
                            .getOrDefault("")
                    ),
                    "DividendRepository"
                )
            }
        }
    }

    private fun isFetchedToday(symbol: String): Boolean =
        isFetchedToday(fetchStateStore.lastFetchedAt(symbol), System.currentTimeMillis())

    private companion object {
        /** 撞锁时的短等待：覆盖「取消旧轮 → 新轮立即启动」的收尾落盘窗口，不长时间阻塞调用方 */
        const val GATE_WAIT_MS = 1_000L

        /** 待续跑队列上限；超出时与队尾合并（合并 symbols / 强制刷新 / 取较大预算），避免无限堆积 */
        const val MAX_PENDING_REQUESTS = 4

        /**
         * 分红预取轮次序号（进程内自增，仅供收尾汇总日志做归属）。
         *
         * [prefetch] 不总在 [com.example.stockdiary.data.sync.AssetSyncManager]
         * 的同步轮次里（日历页也会直接调它），所以自带一套轻量序号。纯观测：只给一行 INFO 用。
         */
        val prefetchRoundSeq = AtomicInteger(0)
    }
}
