package com.example.stockdiary.data.repository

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
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

/**
 * 分红预取的轮次编排（按 SyncBudget 预算推进）。
 *
 * 从 [DividendRepository] 外提：本类只决定「这一轮抓哪些、并发多少、何时因预算收手」，
 * 单标的的缓存判定、抓取与写库仍由仓库注入的两个函数完成。限速 / 退避 / 预算语义
 * 与改造前逐行一致。
 *
 * 与 [DividendRepository.prefetchDividendsBatch] 并存：这版按调用方传入的预算跳过后续代码、
 * 超时不写缓存（「抓过且没有分红」的结论留空，之后按需抓取再补，不丢数据）。
 */
internal class DividendPrefetchScheduler(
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
     * 用 [Mutex.tryLock] 而不是 `withLock`：抢不到锁的一侧**立即放弃本轮**，
     * 不排队等待。前台刷新不能被 Worker 的 4 分钟预算拖住；被跳过的一侧下一个周期
     * 自然会续上，已成功的标的由 markFetched 的跨进程时间戳去重。
     */
    private val prefetchGate = Mutex()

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
        if (!prefetchGate.tryLock()) {
            AppLogger.i("已有分红预取在进行，本轮跳过（避免与前台/定期任务重复请求）", "DividendRepository")
            return
        }
        // 整轮抓取状态改成「内存即时 + 轮末一次 commit」：逐只 apply 的异步落盘
        // 在进程刚被回收时会丢，导致下一轮冷启动重抓。批次内的读取仍即时准确。
        fetchStateStore.beginBatch()
        try {
            prefetchLocked(
                symbols, forceRefresh, timeBudgetMs,
                prefetchBatch, fetchSingle, onOtcRateLimited, sourceSegments
            )
        } finally {
            // 正常结束、预算用尽、取消、抛异常都要落盘；NonCancellable 保证取消后
            // 仍能切到 IO 完成这一次同步 commit（不能在主线程做磁盘写）
            withContext(NonCancellable + Dispatchers.IO) {
                fetchStateStore.endBatch()
            }
            prefetchGate.unlock()
        }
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
                lastAttemptAt = normalizedSymbols.associateWith { fetchStateStore.lastFailedAt(it) }
            )

            // 预算截止时刻：超时后不再启动新代码的逐条抓取
            val deadline = if (timeBudgetMs > 0L) System.currentTimeMillis() + timeBudgetMs else 0L
            val semaphore = Semaphore(maxConcurrentFetch)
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
                var attempted = 0
                coroutineScope {
                    orderedSymbols.map { symbol ->
                        val entry = memoryCache.get(symbol)
                        val isOtc = StockCodeManager.isOTCFund(symbol)
                        val ttlExpired = entry == null || !entry.isValid(DIVIDEND_CACHE_TTL_MS)
                        val shouldFetch = if (isOtc) {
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
                        if (shouldFetch) {
                            attempted++
                            async {
                                // 预算检查必须放在「拿到信号量之后」，不能放在 async 开头：
                                // 上面 N 个 async 是**一次性全部 launch** 的，若在 withPermit 之前检查，
                                // 它们全都在 t≈0 落空、之后在信号量上排队恢复时早已错过检查点，
                                // 预算形同虚设（真机日志坐实过：28s 子预算实际跑了 50.3s）。
                                semaphore.withPermit {
                                    if (deadline > 0L && System.currentTimeMillis() > deadline) {
                                        AppLogger.w(
                                            "分红预取达到时间预算，跳过 $symbol（留待按需抓取）",
                                            "DividendRepository"
                                        )
                                        // 预算跳过的标的本轮同样没取到数，只记进汇总清单，
                                        // 不额外打一行日志（原有 WARN 保持原样）。
                                        skippedCodes.add(symbol)
                                        return@withPermit
                                    }
                                    checkedCount.incrementAndGet()
                                    fetchSingle(symbol, forceRefresh, batchResults)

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
                            }
                        } else null
                    }.filterNotNull().forEach { it.await() }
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
        /**
         * 分红预取轮次序号（进程内自增，仅供收尾汇总日志做归属）。
         *
         * [prefetch] 不总在 [com.example.stockdiary.data.sync.AssetSyncManager]
         * 的同步轮次里（日历页也会直接调它），所以自带一套轻量序号。纯观测：只给一行 INFO 用。
         */
        val prefetchRoundSeq = AtomicInteger(0)
    }
}
