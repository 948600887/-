package com.example.stockdiary.data.repository

import android.content.Context
import android.os.Looper
import com.example.stockdiary.common.DataMaintenanceGate
import com.example.stockdiary.data.dividend.DividendRecord
import com.example.stockdiary.utils.AppLogger
import com.example.stockdiary.utils.StockCodeManager
import org.json.JSONArray
import org.json.JSONObject

/**
 * 分红抓取状态簿记（SharedPreferences，跨进程存活）。
 *
 * 从 [DividendRepository] 外提：这里只管「抓过 / 刚失败 / 抓到了非空数据」三类时间戳的读写，
 * 不参与缓存、解析或编排。键名与前缀保持原样，旧安装升级后状态可直接沿用。
 *
 * ## 为什么支持批量落盘
 *
 * 一次预取会逐只写 [markFetched] / [markFailed]，110 只标的若逐只 `commit()` 就是 110 次
 * 同步磁盘写；而原来的逐只 `apply()` 又是异步的——进程在预取刚结束、落盘队列还没刷完时被杀，
 * 「今天抓过」的结论会全部丢失，下一轮冷启动重抓一遍。
 *
 * 所以预取轮次内改为：**内存立即可见 + 分段检查点 + 轮末收尾**。
 * [beginBatch] / [endBatch] 由编排层包住整轮（正常结束、预算用尽、取消、抛异常都会走到 `finally`）。
 * 轮内每累计 [CHECKPOINT_MAX_PENDING] 条待落盘记录，或距上次落盘超过
 * [CHECKPOINT_MAX_INTERVAL_MS]，就先合并落盘一次：进程被杀时最多丢一个检查点区间，
 * 而不是整轮。读取方法会先查批次内待落盘的值，因此同一轮里的 [isFetchedToday] 去重仍然即时准确。
 *
 * ## 落盘口径：检查点按调用线程分流，轮末恒定同步 commit
 *
 * - 后台线程的检查点（预取 Worker / IO，常态）：同步 `commit()`。这是 a9d804b 的立身之本——
 *   `apply()` 依赖 `QueuedWork`，而预取跑在 Worker 里，进程被低内存 SIGKILL 时
 *   没有任何 Activity/Service 生命周期点兜底，「今天抓过」的结论会整段落空。
 * - 主线程的检查点（详情页 `Main.immediate` 里抓单只后 [markFetched]）：退化为 `apply()`。
 *   命中检查点时同步 `commit()` 就是主线程一次 fsync（StrictMode DiskWriteViolation、掉帧），
 *   而且主线程随后的读取要排队等同一把 [lock]，阻塞时长 = 对方的落盘时长。
 * - 轮末 [endBatch]：**无条件**同步 `commit()`（常量 true，不经过线程判定）。
 *   它的调用点在 `NonCancellable + Dispatchers.IO` 上，是本轮结论的最后一道保证。
 *
 * 三种情况都不影响「同轮立刻可见」：读取先查待落盘表，与该表何时落盘无关。
 * 检查点的作用始终只是「别攒整轮」，最多丢一个检查点区间。
 *
 * 不在批次内时保持原有 `apply()` 行为（单标的查询、详情页等零星写入）。
 */
internal class DividendFetchStateStore(
    context: Context,
    /**
     * 当前是否运行在主线程。抽成注入参数有两个原因：纯 JVM 单测要能直接验分流；
     * 真机上 `Looper` 也可能在极端时序下不可用，绝不能因此崩掉簿记。
     *
     * 默认实现必须 **fail-safe 到 false**（视为非主线程 → 走同步 commit）：
     * JVM 单测开了 `unitTests.isReturnDefaultValues = true`，`Looper.getMainLooper()`
     * 返回 null，若写成 `myLooper() == getMainLooper()` 就是 `null == null` → true，
     * 会把检查点全线误判成主线程、持久性悄悄退回 apply。
     *
     * 注意参数顺序：现有调用与单测用尾随 lambda（`DividendFetchStateStore(context) { now }`），
     * 尾随 lambda 只绑定**最后一个**参数，所以本参数必须排在 [clock] 之前。
     */
    private val isMainThread: () -> Boolean = {
        runCatching { Looper.getMainLooper()?.thread === Thread.currentThread() }.getOrDefault(false)
    },
    /** 时钟可注入，仅用于单测推进 30 秒检查点窗口；生产默认系统时间 */
    private val clock: () -> Long = { System.currentTimeMillis() }
) {

    private val prefs = context.getSharedPreferences(FETCH_STATE_PREFS, Context.MODE_PRIVATE)

    /** 保护批次深度与待落盘表；所有读写都要拿它，保证批次内读取看到即时值 */
    private val lock = Any()

    private var batchDepth = 0

    /** 上一次批量落盘（检查点或轮末）的时刻；批次开始时重置 */
    private var lastFlushAtMs = 0L

    /** 待落盘：symbol → 抓取完成时间 */
    private val pendingFetched = HashMap<String, Long>()

    /** 待落盘：symbol → 最近失败时间 */
    private val pendingFailureAt = HashMap<String, Long>()

    /** 待落盘：symbol → 本轮累计后的连续失败次数 */
    private val pendingFailureCount = HashMap<String, Int>()

    /** 待落盘：本轮已 clearFailure 的 symbol（落盘时删除失败键） */
    private val pendingFailureCleared = HashSet<String>()

    /** 待落盘：symbol → 最近抓到非空数据 / 最近空结果的时间（UI 陈旧提示用） */
    private val pendingDataAt = HashMap<String, Long>()
    private val pendingMissAt = HashMap<String, Long>()

    /**
     * 待落盘：symbol → 最近一次**预取轮次真正尝试抓取**的时间。
     *
     * 与 markFetched / markFailed 独立：缓存命中、通用异常等「尝试过但没写成功/失败」的
     * 标的也会记一笔，预取排序据此把本轮处理过的标的移到队尾，下一轮从上次停下的地方
     * 接续，而不是每次从头再撞时间预算。
     */
    private val pendingPrefetchAttemptAt = HashMap<String, Long>()

    /** 开始一个预取批次；可重入（深度归零时才真正收尾落盘） */
    fun beginBatch() {
        synchronized(lock) {
            if (batchDepth == 0) lastFlushAtMs = clock()
            batchDepth++
        }
    }

    /**
     * 结束批次：深度归零时把本轮所有待落盘值合并成**一次同步 commit**。
     *
     * 这里必须是**常量 true**，不经过 [isMainThread] 判定：调用点在
     * `NonCancellable + Dispatchers.IO`（`DividendRepository` 的 finally），
     * 是本轮结论的最后一道保证。若改成 `!isMainThread()`，一旦 endBatch 恰好在主线程
     * 被调用，最后一次保底同步落盘也会退化成 apply，a9d804b 的收尾保证被打穿。
     *
     * 失败只记日志不抛：本轮结论留在内存，最多导致下次冷启动多抓一轮，不能影响预取收尾。
     * 调用方必须在 `finally` 里执行（取消 / 异常路径同样要落盘）。
     */
    fun endBatch() {
        synchronized(lock) {
            if (batchDepth == 0) return
            batchDepth--
            if (batchDepth == 0) {
                // F-01：维护期（清空数据/恢复备份）丢弃本轮待落盘簿记，别把旧状态写回刚清空的 prefs
                if (DataMaintenanceGate.isActive()) {
                    AppLogger.i(
                        "数据维护中，丢弃本轮分红抓取状态落盘（${pendingEntryCountLocked()} 条）",
                        TAG
                    )
                    clearPendingLocked()
                } else {
                    flushLocked(synchronous = true)
                }
            }
        }
    }

    /**
     * 清空全部簿记（「清除所有数据」时调用）。同步 commit：调用点都在 IO 协程，避免异步落盘来不及。
     *
     * commit 返回 false 说明没写进磁盘：旧簿记（含折算日）残留后，随后的 [restoreSplitDates]
     * 直写会用备份值覆盖本机较新的折算日。只 ERROR 留痕、不改行为——清理失败不该阻断恢复流程。
     */
    fun clear() {
        synchronized(lock) {
            clearPendingLocked()
            runCatching { prefs.edit().clear().commit() }
                .onSuccess { committed ->
                    if (!committed) {
                        AppLogger.e(
                            "折算簿记清理可能未落盘(commit=false)：旧抓取/失败/折算日簿记可能残留，" +
                                "恢复回填可能覆盖较新折算日",
                            tag = TAG
                        )
                    }
                }
        }
    }

    /**
     * 清掉**单个** symbol 的全部抓取簿记（一次性脏数据清理后用）。
     *
     * 只删 Room 行不够：这里还留着「今天抓过」的时间戳与旧来源页指纹，同一轮预取的
     * `tryGetFromCache` 会直接命中旧结论，刚清掉的分红要等 24h TTL 才重建。
     *
     * 刻意**不清**拆分标记 `split_`：拆分/折算一旦发生就是永久事实，清理污染记录
     * 不代表这只基金没拆分过。
     *
     * 同步 commit：调用点在 `DividendPrefetchWorker` 开头的 IO 上下文中，且紧接着就要
     * 发起预取，异步 apply 的排队窗口里进程被杀会让「已清掉」的结论复活。
     */
    fun clearForSymbol(symbol: String) {
        val normalized = StockCodeManager.normalizeSymbol(symbol)
        synchronized(lock) {
            pendingFetched.remove(normalized)
            pendingFailureAt.remove(normalized)
            pendingFailureCount.remove(normalized)
            pendingFailureCleared.remove(normalized)
            pendingDataAt.remove(normalized)
            pendingMissAt.remove(normalized)
            pendingPrefetchAttemptAt.remove(normalized)
        }
        runCatching {
            prefs.edit()
                .remove(normalized)
                .remove(FAILURE_KEY_PREFIX + normalized)
                .remove(FAILURE_COUNT_PREFIX + normalized)
                .remove(DATA_AT_PREFIX + normalized)
                .remove(MISS_AT_PREFIX + normalized)
                .remove(PREFETCH_AT_PREFIX + normalized)
                .remove(PROVENANCE_KEY_PREFIX + normalized)
                // 防抖标记也要清：脏数据清理后该标的按首抓重建，shortfall 应立即恢复兜底能力
                .remove(SHORTFALL_EXHAUSTED_PREFIX + normalized)
                .commit()
        }
    }

    /** 记录一次抓取完成（不管抓没抓到）。必须在抓取**成功**后写，失败时写会把错误固化 24 小时 */
    fun markFetched(symbol: String) {
        if (DataMaintenanceGate.isActive()) return
        val now = clock()
        synchronized(lock) {
            if (batchDepth > 0) {
                pendingFetched[symbol] = now
                maybeCheckpointLocked()
                return
            }
        }
        runCatching { prefs.edit().putLong(symbol, now).apply() }
    }

    /**
     * 记一次抓取失败（所有数据源都没应答）。
     *
     * 与 [markFetched] 是两个独立状态：这里按 [computeFailureBackoff] 指数退避，
     * 混在一起会把错误固化成结论。读-改-写必须原子：两个页面可能同时抓同一只标的。
     *
     * 批次内失败次数先在内存累加（以持久化值为基数），读取立即反映新档位；轮末一次落盘。
     */
    fun markFailed(symbol: String) {
        if (DataMaintenanceGate.isActive()) return
        val now = clock()
        synchronized(lock) {
            if (batchDepth > 0) {
                pendingFailureCleared.remove(symbol)
                pendingFailureAt[symbol] = now
                val countKey = FAILURE_COUNT_PREFIX + symbol
                val base = pendingFailureCount[symbol]
                    ?: runCatching { prefs.getInt(countKey, 0) }.getOrDefault(0)
                pendingFailureCount[symbol] = base + 1
                maybeCheckpointLocked()
                return
            }
        }
        runCatching {
            synchronized(prefs) {
                val countKey = FAILURE_COUNT_PREFIX + symbol
                val newCount = prefs.getInt(countKey, 0) + 1
                prefs.edit()
                    .putLong(FAILURE_KEY_PREFIX + symbol, now)
                    .putInt(countKey, newCount)
                    .apply()
            }
        }
    }

    /** 抓取成功即清除失败标记与连续失败计数，让它立刻回到正常的 TTL 节奏 */
    fun clearFailure(symbol: String) {
        if (DataMaintenanceGate.isActive()) return
        synchronized(lock) {
            if (batchDepth > 0) {
                pendingFailureAt.remove(symbol)
                pendingFailureCount.remove(symbol)
                pendingFailureCleared.add(symbol)
                maybeCheckpointLocked()
                return
            }
        }
        runCatching {
            prefs.edit()
                .remove(FAILURE_KEY_PREFIX + symbol)
                .remove(FAILURE_COUNT_PREFIX + symbol)
                .apply()
        }
    }

    fun lastFetchedAt(symbol: String): Long? {
        synchronized(lock) {
            // 批次内待落盘的值优先：否则同一轮里刚抓过的标的会被判成「没抓过」而重抓
            pendingFetched[symbol]?.let { return it.takeIf { value -> value > 0L } }
        }
        val value = runCatching { prefs.getLong(symbol, 0L) }.getOrDefault(0L)
        return value.takeIf { it > 0L }
    }

    fun lastFailedAt(symbol: String): Long? {
        synchronized(lock) {
            pendingFailureAt[symbol]?.let { return it.takeIf { value -> value > 0L } }
            if (pendingFailureCleared.contains(symbol)) return null
        }
        val value = runCatching { prefs.getLong(FAILURE_KEY_PREFIX + symbol, 0L) }.getOrDefault(0L)
        return value.takeIf { it > 0L }
    }

    /**
     * 记一次预取轮次内的「已尝试」进度（无论这次是成功、失败还是命中缓存）。
     *
     * 只用于 [prioritizeDividendSymbols] 的接续排序：预算耗尽时被跳过的标的不会写这个
     * 时间戳，下一轮仍排在队首先被处理；本轮真正处理过的则排到队尾，保证轮次推进。
     */
    fun markPrefetchAttempted(symbol: String) {
        if (DataMaintenanceGate.isActive()) return
        val now = clock()
        synchronized(lock) {
            if (batchDepth > 0) {
                pendingPrefetchAttemptAt[symbol] = now
                maybeCheckpointLocked()
                return
            }
        }
        runCatching { prefs.edit().putLong(PREFETCH_AT_PREFIX + symbol, now).apply() }
    }

    /** 最近一次预取轮次尝试该 symbol 的时间；null 表示从未进入过逐条抓取阶段 */
    fun lastPrefetchAttemptAt(symbol: String): Long? {
        synchronized(lock) {
            pendingPrefetchAttemptAt[symbol]?.let { return it.takeIf { value -> value > 0L } }
        }
        val value = runCatching { prefs.getLong(PREFETCH_AT_PREFIX + symbol, 0L) }.getOrDefault(0L)
        return value.takeIf { it > 0L }
    }

    /** 该 symbol 连续抓取失败的次数（成功一次即清零） */
    fun failureCount(symbol: String): Int {
        synchronized(lock) {
            pendingFailureCount[symbol]?.let { return it }
            if (pendingFailureCleared.contains(symbol)) return 0
        }
        return runCatching { prefs.getInt(FAILURE_COUNT_PREFIX + symbol, 0) }.getOrDefault(0)
    }

    /** 记录一次**真正取到非空分红**的时间（与 [markFetched] 的「抓过」区分） */
    fun markDataFetched(symbol: String) {
        writeAuxTimestamp(symbol, DATA_AT_PREFIX, pendingDataAt)
    }

    /** 记录一次「源返回空结果、沿用库内旧记录」。只做展示簿记，不参与清库 / 负缓存 / 退避判定 */
    fun markEmptyResult(symbol: String) {
        writeAuxTimestamp(symbol, MISS_AT_PREFIX, pendingMissAt)
    }

    /**
     * 记一次「shortfall 兜底已穷尽且合并结果仍少于库内」的时间戳（P2-5a 防抖标记）。
     *
     * 语义：这一天兜底源（年度库 / fhsp / 扶摇 / 新浪）全部问过一遍也没凑够库内数，
     * 在 [com.example.stockdiary.data.repository.SHORTFALL_RETRY_BACKOFF_MS]（24h）内
     * 再 shortfall 时不再重发兜底请求 —— 兜底源覆盖面一天内不会有实质变化，重发只是
     * 把同样的请求打一遍。过期后由 [lastShortfallExhaustedAt] 的调用方按
     * isShortfallExhaustedWithinBackoff 判过期、再试并刷新本标记。
     *
     * **刻意不走批次待落盘机制**（与 [markDataFetched] 等不同，直写 apply）：防抖标记
     * 只影响「要不要多花几个兜底请求」，丢了无害（下一轮多兜底一次）、进程被杀丢了也
     * 无须检查点保真，不值得为它扩检查点计数与 flush 管道。既有行为基准 markHasSplit
     * / markSplitDate 同样直写，这里对齐。
     */
    fun markShortfallExhausted(symbol: String) {
        if (DataMaintenanceGate.isActive()) return
        val now = clock()
        runCatching {
            prefs.edit().putLong(SHORTFALL_EXHAUSTED_PREFIX + symbol, now).apply()
        }
    }

    /** 最近一次 shortfall 兜底穷尽的时间戳；从未穷尽过返回 null。 */
    fun lastShortfallExhaustedAt(symbol: String): Long? =
        runCatching {
            prefs.getLong(SHORTFALL_EXHAUSTED_PREFIX + symbol, 0L)
        }.getOrDefault(0L).takeIf { it > 0L }

    /**
     * 清除 shortfall 防抖标记：合并成功凑够库内数（或同日收敛后并集已达库内）时调用，
     * 让下次 shortfall 立即恢复兜底能力。
     */
    fun clearShortfallExhausted(symbol: String) {
        if (DataMaintenanceGate.isActive()) return
        runCatching { prefs.edit().remove(SHORTFALL_EXHAUSTED_PREFIX + symbol).apply() }
    }

    /**
     * 记录该基金页面出现过拆分/份额折算。
     *
     * **只置 true、不清除**：拆分是历史事实，某次页面残缺没渲染出拆分表时，
     * 不能把标记洗回 false，否则对账会重新开始误报。
     */
    fun markHasSplit(symbol: String) {
        if (DataMaintenanceGate.isActive()) return
        runCatching { prefs.edit().putBoolean(SPLIT_KEY_PREFIX + symbol, true).apply() }
    }

    /** 该基金是否曾出现拆分/份额折算（对账据此跳过净值恒等式）。 */
    fun hasSplit(symbol: String): Boolean =
        runCatching { prefs.getBoolean(SPLIT_KEY_PREFIX + symbol, false) }.getOrDefault(false)

    /**
     * 记录该基金最近一次拆分/份额折算日（yyyy-MM-dd），并同时置位拆分标记。
     *
     * **只前进、不回退**：折算日是历史事实，同一只基金多次折算取最晚一次；某次页面残缺
     * 只解析出更早/空的日期时，不能把已记下的折算日改旧。
     */
    fun markSplitDate(symbol: String, date: String?) {
        if (DataMaintenanceGate.isActive()) return
        val normalized = date?.trim()?.takeIf { it.matches(Regex("\\d{4}-\\d{2}-\\d{2}")) } ?: return
        val existing = splitDate(symbol)
        val latest = if (existing != null && existing > normalized) existing else normalized
        runCatching {
            prefs.edit()
                .putBoolean(SPLIT_KEY_PREFIX + symbol, true)
                .putString(SPLIT_DATE_KEY_PREFIX + symbol, latest)
                .apply()
        }
    }

    /** 该基金最近一次拆分/份额折算日（yyyy-MM-dd）；没记录过返回 null。 */
    fun splitDate(symbol: String): String? =
        runCatching {
            prefs.getString(SPLIT_DATE_KEY_PREFIX + symbol, null)
                ?.takeIf { it.matches(Regex("\\d{4}-\\d{2}-\\d{2}")) }
        }.getOrNull()

    /** 批量读取多只基金的折算日，只返回有记录的条目。 */
    fun splitDates(symbols: Collection<String>): Map<String, String> {
        if (symbols.isEmpty()) return emptyMap()
        val all = runCatching { prefs.all }.getOrNull() ?: return emptyMap()
        val out = LinkedHashMap<String, String>()
        for (symbol in symbols) {
            val value = all[SPLIT_DATE_KEY_PREFIX + symbol] as? String
            if (value != null && value.matches(Regex("\\d{4}-\\d{2}-\\d{2}"))) {
                out[symbol] = value
            }
        }
        return out
    }

    /**
     * 备份用：读出**全部**已记录的折算日（symbol → yyyy-MM-dd），只返回格式合法的条目。
     *
     * 与 [splitDates] 的区别：这里不按入参筛选，而是按 `split_date_` 前缀扫整个 prefs——
     * 备份要的是「这台设备记过的所有折算日」，与当前库里还有哪些标的无关。
     */
    fun readAllSplitDates(): Map<String, String> {
        val all = runCatching { prefs.all }.getOrNull() ?: return emptyMap()
        val out = LinkedHashMap<String, String>()
        for ((key, value) in all) {
            if (!key.startsWith(SPLIT_DATE_KEY_PREFIX)) continue
            val symbol = key.removePrefix(SPLIT_DATE_KEY_PREFIX)
            val date = value as? String ?: continue
            if (symbol.isBlank() || !SPLIT_DATE_FORMAT.matches(date)) continue
            out[symbol] = date
        }
        return out
    }

    /**
     * 备份用：读出全部置为 true 的拆分/折算标记（symbol → true）。
     *
     * 注意前缀重叠：`split_date_<symbol>` 也以 `split_` 开头，必须排除，否则每只
     * 记过折算日的标的都会被误读成「标记 = 日期串」。只导出 true：false 与「没写过」
     * 对 [hasSplit] 完全等价，没有备份价值。
     */
    fun readAllSplitFlags(): Map<String, Boolean> {
        val all = runCatching { prefs.all }.getOrNull() ?: return emptyMap()
        val out = LinkedHashMap<String, Boolean>()
        for ((key, value) in all) {
            if (!key.startsWith(SPLIT_KEY_PREFIX) || key.startsWith(SPLIT_DATE_KEY_PREFIX)) continue
            if (value != true) continue
            val symbol = key.removePrefix(SPLIT_KEY_PREFIX)
            if (symbol.isBlank()) continue
            out[symbol] = true
        }
        return out
    }

    /**
     * 恢复备份后把折算日与拆分标记**直写**回 prefs（一次 edit 批量提交）。
     *
     * 刻意绕过 [markSplitDate]：它既受 [DataMaintenanceGate] 早退（而恢复流程正是在闸门
     * **开着**时调用本方法），又只前进不回退（而 [clear] 刚把 prefs 清空，无「既有值」可比）。
     * 入参来自本 store 自己导出的备份，格式不合法的条目直接跳过、不抛错。
     *
     * 同步 commit：调用点在恢复流程的 IO 协程里，且这是恢复后的最后一次簿记落盘，
     * 异步 apply 的排队窗口里进程被杀会让「已恢复」的折算日整段丢失。
     */
    fun restoreSplitDates(dates: Map<String, String>, flags: Map<String, Boolean>) {
        synchronized(lock) {
            runCatching {
                val editor = prefs.edit()
                var count = 0
                dates.forEach { (symbol, date) ->
                    if (symbol.isBlank() || !SPLIT_DATE_FORMAT.matches(date)) return@forEach
                    // 与 markSplitDate 同口径：记了折算日就同时置位拆分标记
                    editor.putString(SPLIT_DATE_KEY_PREFIX + symbol, date)
                    editor.putBoolean(SPLIT_KEY_PREFIX + symbol, true)
                    count++
                }
                flags.forEach { (symbol, flagged) ->
                    if (symbol.isBlank() || !flagged) return@forEach
                    editor.putBoolean(SPLIT_KEY_PREFIX + symbol, true)
                    count++
                }
                if (!editor.commit()) {
                    AppLogger.w("折算日回填落盘失败(commit=false)：共 $count 条，重启后会丢失", TAG)
                }
            }.onFailure { e ->
                AppLogger.w("折算日回填异常：共 ${dates.size} 个日期、${flags.size} 个标记未写入: ${e.message}", TAG)
            }
        }
    }

    private fun writeAuxTimestamp(symbol: String, prefix: String, pending: MutableMap<String, Long>) {
        if (DataMaintenanceGate.isActive()) return
        val now = clock()
        synchronized(lock) {
            if (batchDepth > 0) {
                pending[symbol] = now
                maybeCheckpointLocked()
                return
            }
        }
        runCatching { prefs.edit().putLong(prefix + symbol, now).apply() }
    }

    /**
     * 分段检查点：待落盘条目达到上限，或距上次落盘超过时间窗口，就提前落盘一次。
     *
     * 进程被杀是这台设备上的常态（日志里两次抓到一半就没结束行）。整轮只在轮末落盘，
     * 一旦被杀就是整轮重抓；检查点把丢失窗口压到一个区间（最多 N 条 / 30 秒）。
     *
     * ## 落盘口径按调用线程分流
     *
     * 持批次的不只有后台预取：详情页 `AssetDetailViewModel` 在 `Main.immediate` 上抓分红，
     * 抓成功即 [markFetched]，命中检查点时如果同步 `commit()`，就是**主线程一次 fsync**
     * （StrictMode DiskWriteViolation、慢 flash 掉帧），且主线程随后的读取还要排队等 [lock]。
     *
     * - **主线程**（[isMainThread] 为真）：`apply()`。`apply` 立即返回，写盘交给系统队列；
     *   代价是进程被 SIGKILL 时没有任何生命周期点兜底 —— 但这条路径只是「预取批次开着
     *   的同时用户在主线程看单只标的」的窄路径，丢失窗口是毫秒级排队，远小于整轮。
     * - **后台线程**（预取 Worker / IO，常态）：保持同步 `commit()`。绝大多数检查点都走这里，
     *   a9d804b「最多丢一个检查点区间」的持久性保证因此完全不变。
     */
    private fun maybeCheckpointLocked() {
        if (pendingEntryCountLocked() >= CHECKPOINT_MAX_PENDING ||
            clock() - lastFlushAtMs >= CHECKPOINT_MAX_INTERVAL_MS
        ) {
            flushLocked(synchronous = !isMainThread())
        }
    }

    /** 待落盘「条目」数：失败次数与失败时间按同一 symbol 计一条，不重复累加 */
    private fun pendingEntryCountLocked(): Int =
        pendingFetched.size + pendingFailureAt.size + pendingFailureCleared.size +
            pendingDataAt.size + pendingMissAt.size + pendingPrefetchAttemptAt.size

    /**
     * 某标的分红数据的新鲜度（只供 UI 提示，不参与抓取 / 缓存 / 退避）。
     *
     * 老用户第一次命中「空结果保留旧值」时 `lastDataAt` 还是 null，
     * 此时提示退化为不带天数的文案，不会编造天数。
     */
    fun freshness(symbol: String): DividendDataFreshness {
        val normalized = StockCodeManager.normalizeSymbol(symbol)
        fun readPending(pending: Map<String, Long>): Long? =
            pending[normalized]?.takeIf { it > 0L }
        fun readPersisted(prefix: String): Long? = runCatching {
            prefs.getLong(prefix + normalized, 0L)
        }.getOrDefault(0L).takeIf { it > 0L }

        synchronized(lock) {
            return DividendDataFreshness(
                lastDataAt = readPending(pendingDataAt) ?: readPersisted(DATA_AT_PREFIX),
                lastMissedAt = readPending(pendingMissAt) ?: readPersisted(MISS_AT_PREFIX)
            )
        }
    }

// ==========================================================================
// 侧车溯源（不改 DB）：记录每条分红数据来自哪个页面的哪次抓取
// ==========================================================================

    /**
     * 记录一次分红抓取的溯源信息（source / 时间 / 页面指纹 / 观测代码 / 当次记录）。
     *
     * 只做**旁路诊断**，不参与缓存 / 退避 / 清库判定；写入失败只留日志，绝不影响抓取主流程。
     * 同一 symbol 后写覆盖先写：它描述的是「当前库里这批自动记录最近来自哪一页」。
     */
    fun recordProvenance(provenance: DividendProvenance) {
        if (DataMaintenanceGate.isActive()) return
        val key = PROVENANCE_KEY_PREFIX + StockCodeManager.normalizeSymbol(provenance.symbol)
        runCatching {
            prefs.edit().putString(key, encodeProvenance(provenance)).apply()
        }.onFailure {
            AppLogger.w("分红溯源写入失败[${provenance.symbol}]: ${it.message}", TAG)
        }
    }

    /** 读取某标的最近的抓取溯源；没有记录返回 null。 */
    fun provenance(symbol: String): DividendProvenance? {
        val normalized = StockCodeManager.normalizeSymbol(symbol)
        val raw = runCatching { prefs.getString(PROVENANCE_KEY_PREFIX + normalized, null) }
            .getOrNull() ?: return null
        return decodeProvenance(normalized, raw)
    }

    /** 读出全部抓取溯源（批量诊断 / 纠错用）。 */
    fun allProvenance(): List<DividendProvenance> {
        val all = runCatching { prefs.all }.getOrDefault(emptyMap())
        return all.keys
            .asSequence()
            .filter { it.startsWith(PROVENANCE_KEY_PREFIX) }
            .mapNotNull { key ->
                val raw = all[key] as? String ?: return@mapNotNull null
                decodeProvenance(key.removePrefix(PROVENANCE_KEY_PREFIX), raw)
            }
            .toList()
    }

    /**
     * 按页面指纹批量查溯源：同一个指纹意味着这些 symbol 的自动记录来自**同一张页面**。
     *
     * 这是串页纠错的核心入口——一旦确认某张页面属于别的基金，就能一次找出所有被它污染的
     * symbol，而不必逐个翻库。空指纹返回空列表（不能把「没有指纹」当成「同一页」）。
     */
    fun findByFingerprint(fingerprint: String): List<DividendProvenance> {
        if (fingerprint.isBlank()) return emptyList()
        return allProvenance().filter { it.pageFingerprint == fingerprint }
    }

    private fun encodeProvenance(provenance: DividendProvenance): String {
        val records = JSONArray()
        provenance.records.forEach { record ->
            records.put(JSONObject().apply {
                put("ex", record.exDividendDate)
                put("amount", record.dividendPerShare)
                put("reg", record.announceDate)
                put("year", record.fiscalYear)
                record.paymentDate?.let { put("pay", it) }
            })
        }
        return JSONObject().apply {
            put("source", provenance.source)
            put("fetchedAt", provenance.fetchedAt)
            provenance.pageFingerprint?.let { put("fingerprint", it) }
            provenance.observedCode?.let { put("observedCode", it) }
            put("records", records)
        }.toString()
    }

    private fun decodeProvenance(symbol: String, raw: String): DividendProvenance? = runCatching {
        val obj = JSONObject(raw)
        val array = obj.optJSONArray("records") ?: JSONArray()
        val records = (0 until array.length()).mapNotNull { index ->
            array.optJSONObject(index)?.let { record ->
                DividendRecord(
                    exDividendDate = record.optString("ex"),
                    dividendPerShare = record.optString("amount"),
                    announceDate = record.optString("reg"),
                    fiscalYear = record.optString("year"),
                    paymentDate = record.optString("pay").takeIf { it.isNotEmpty() }
                )
            }
        }
        DividendProvenance(
            symbol = symbol,
            source = obj.optString("source"),
            fetchedAt = obj.optLong("fetchedAt", 0L),
            pageFingerprint = obj.optString("fingerprint").takeIf { it.isNotEmpty() },
            observedCode = obj.optString("observedCode").takeIf { it.isNotEmpty() },
            records = records
        )
    }.getOrNull()

    /**
     * 一次读出所有 Long 值（批量缓存判定用），取代逐标的 N 次同步 SP 读。
     *
     * 批次内尚未落盘的抓取 / 失败 / 新鲜度时间戳会覆盖到结果上，
     * 保证同一轮里后续的批量读取也看到即时结论。失败次数是 Int，与原来一样不在此列。
     */
    fun allLongEntries(): Map<String, Long> {
        synchronized(lock) {
            val result = runCatching {
                prefs.all.mapNotNull { (key, value) ->
                    (value as? Long)?.takeIf { it > 0L }?.let { key to it }
                }.toMap().toMutableMap()
            }.getOrDefault(mutableMapOf())

            pendingFetched.forEach { (symbol, at) -> result[symbol] = at }
            pendingFailureAt.forEach { (symbol, at) -> result[FAILURE_KEY_PREFIX + symbol] = at }
            pendingDataAt.forEach { (symbol, at) -> result[DATA_AT_PREFIX + symbol] = at }
            pendingMissAt.forEach { (symbol, at) -> result[MISS_AT_PREFIX + symbol] = at }
            pendingPrefetchAttemptAt.forEach { (symbol, at) -> result[PREFETCH_AT_PREFIX + symbol] = at }
            pendingFailureCleared.forEach { symbol ->
                result.remove(FAILURE_KEY_PREFIX + symbol)
                result.remove(FAILURE_COUNT_PREFIX + symbol)
            }
            return result
        }
    }

    /**
     * 合并写出本轮全部待落盘值。
     *
     * @param synchronous true（轮末 [endBatch]，以及后台线程的检查点）：`commit()` 同步落盘，
     *   返回 false 说明没写进磁盘，必须 WARN 留痕，否则「以为记住了、重启全忘」无从排查。
     *   false（**主线程**上的检查点）：`apply()` 异步排队落盘。apply 没有返回值，
     *   **不能**谎报落盘结果，日志只说明「已排队」。这条路只为避免 UI 线程 fsync。
     *
     * 失败日志要能回答「丢了什么」：已抓只数 / 失败只数 / 辅助簿记条数。
     * 无论成功失败都清空待落盘表，避免跨轮无限累积；失败后下一轮冷启动重抓即可。
     *
     * 注意：待落盘表在 `finally` 里清空，与落盘是否真的完成无关——异步 apply 之后
     * 读取会直接命中 SharedPreferences 的内存副本（apply 同步改内存），所以清空是安全的。
     */
    private fun flushLocked(synchronous: Boolean) {
        // F-01：维护期不落盘（含检查点），待落盘表直接丢弃
        if (DataMaintenanceGate.isActive()) {
            if (pendingFetched.isNotEmpty() || pendingFailureAt.isNotEmpty() ||
                pendingFailureCount.isNotEmpty() || pendingFailureCleared.isNotEmpty() ||
                pendingDataAt.isNotEmpty() || pendingMissAt.isNotEmpty() ||
                pendingPrefetchAttemptAt.isNotEmpty()
            ) {
                AppLogger.i("数据维护中，丢弃分红抓取状态落盘（${pendingEntryCountLocked()} 条）", TAG)
                clearPendingLocked()
                lastFlushAtMs = clock()
            }
            return
        }
        val hasPending = pendingFetched.isNotEmpty() || pendingFailureAt.isNotEmpty() ||
            pendingFailureCount.isNotEmpty() || pendingFailureCleared.isNotEmpty() ||
            pendingDataAt.isNotEmpty() || pendingMissAt.isNotEmpty() ||
            pendingPrefetchAttemptAt.isNotEmpty()
        if (!hasPending) return

        val fetchedCount = pendingFetched.size
        val failedCount = pendingFailureAt.size
        val auxCount = pendingDataAt.size + pendingMissAt.size + pendingPrefetchAttemptAt.size
        try {
            val editor = prefs.edit()
            pendingFetched.forEach { (symbol, at) -> editor.putLong(symbol, at) }
            pendingFailureAt.forEach { (symbol, at) -> editor.putLong(FAILURE_KEY_PREFIX + symbol, at) }
            pendingFailureCount.forEach { (symbol, count) -> editor.putInt(FAILURE_COUNT_PREFIX + symbol, count) }
            pendingFailureCleared.forEach { symbol ->
                editor.remove(FAILURE_KEY_PREFIX + symbol)
                editor.remove(FAILURE_COUNT_PREFIX + symbol)
            }
            pendingDataAt.forEach { (symbol, at) -> editor.putLong(DATA_AT_PREFIX + symbol, at) }
            pendingMissAt.forEach { (symbol, at) -> editor.putLong(MISS_AT_PREFIX + symbol, at) }
            pendingPrefetchAttemptAt.forEach { (symbol, at) -> editor.putLong(PREFETCH_AT_PREFIX + symbol, at) }

            if (synchronous) {
                // 轮末 / 后台线程检查点：一次同步 commit。落盘失败必须留痕
                if (!editor.commit()) {
                    AppLogger.w(
                        "分红抓取状态批量落盘失败(commit=false)：已抓 $fetchedCount 只、失败 $failedCount 只、" +
                            "辅助簿记 $auxCount 条；本轮结论只在内存，重启后会重抓",
                        TAG
                    )
                }
            } else {
                // 主线程检查点：换成异步排队，免得 UI 线程 fsync。
                // apply 没有返回值，日志不能谎报落盘成功，只能说明「已排队」。
                editor.apply()
                AppLogger.i(
                    "分红抓取状态检查点已异步排队落盘（主线程调用），是否真正写盘由系统 flush 决定：" +
                        "已抓 $fetchedCount 只、失败 $failedCount 只、辅助簿记 $auxCount 条",
                    TAG
                )
            }
        } catch (e: Exception) {
            AppLogger.w(
                "分红抓取状态批量落盘异常：已抓 $fetchedCount 只、失败 $failedCount 只、" +
                    "辅助簿记 $auxCount 条；重启后会重抓: ${e.message}",
                TAG
            )
        } finally {
            clearPendingLocked()
            // 无论落盘成功与否都重置窗口：失败后不应每次写入都重试一次磁盘
            lastFlushAtMs = clock()
        }
    }

    private fun clearPendingLocked() {
        pendingFetched.clear()
        pendingFailureAt.clear()
        pendingFailureCount.clear()
        pendingFailureCleared.clear()
        pendingDataAt.clear()
        pendingMissAt.clear()
        pendingPrefetchAttemptAt.clear()
    }

    private companion object {
        /** 日志 tag：沿用原 `DividendRepository` 口径，既有日志过滤规则不用改 */
        const val TAG = "DividendRepository"

        /** 分段检查点：累计待落盘条目达到该数量就提前落盘一次（异步 apply） */
        const val CHECKPOINT_MAX_PENDING = 10

        /** 分段检查点：距上次落盘超过该时长也提前落盘，避免低频写入一直攒到轮末（异步 apply） */
        const val CHECKPOINT_MAX_INTERVAL_MS = 30_000L

        /** 「上次抓取时间」存放的 preferences 名 */
        const val FETCH_STATE_PREFS = "dividend_fetch_state"

        /** 失败时间戳与「抓过」时间戳共用一份 SP，靠前缀区分，避免多一个文件 */
        const val FAILURE_KEY_PREFIX = "failed_"
        const val FAILURE_COUNT_PREFIX = "failedcnt_"

        /**
         * 「最近一次真正抓到**非空**分红」的时间（UI 陈旧提示用）。
         * 与「抓过时间」刻意分开：后者空结果也会写，无法回答「当前展示的记录是哪天抓回来的」。
         */
        const val DATA_AT_PREFIX = "dataAt_"

        /** 「最近一次源返回空结果、沿用库内旧记录」的时间（UI 陈旧提示用） */
        const val MISS_AT_PREFIX = "missAt_"

        /** 预取轮次接续进度：symbol → 最近一次进入逐条抓取尝试的时间 */
        const val PREFETCH_AT_PREFIX = "prefetchAt_"

        /** shortfall 兜底穷尽防抖标记：symbol → 最近一次「兜底穷尽且合并仍少于库内」的时间 */
        const val SHORTFALL_EXHAUSTED_PREFIX = "shortfall_exhausted_"

        /** 侧车溯源键前缀：symbol → 抓取来源 / 页面指纹 / 当次记录（JSON） */
        const val PROVENANCE_KEY_PREFIX = "prov_"

        /** 拆分/份额折算标记：symbol → true（只写 true，永不回退） */
        const val SPLIT_KEY_PREFIX = "split_"

        /** 拆分/份额折算日：symbol → yyyy-MM-dd（只前进不回退） */
        const val SPLIT_DATE_KEY_PREFIX = "split_date_"

        /** 折算日格式（仅形状校验，与 [markSplitDate] / [splitDate] 同口径） */
        val SPLIT_DATE_FORMAT = Regex("\\d{4}-\\d{2}-\\d{2}")
    }
}

/**
 * 一条分红数据的抓取溯源（侧车，不落 Room）。
 *
 * @param symbol 规范化后的标的代码
 * @param source 数据源标识（如 `eastmoney_fhsp`）
 * @param fetchedAt 抓取时间（毫秒）
 * @param pageFingerprint 页面指纹（同一张页面共享同一个值，用于批量纠错）
 * @param observedCode 页面实际归属的基金代码（身份校验用）
 * @param records 当次抓取解析出的记录
 */
internal data class DividendProvenance(
    val symbol: String,
    val source: String,
    val fetchedAt: Long,
    val pageFingerprint: String?,
    val observedCode: String?,
    val records: List<DividendRecord>
)
