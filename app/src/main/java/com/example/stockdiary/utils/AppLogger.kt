package com.example.stockdiary.utils

import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.util.Log
import com.example.stockdiary.common.DateFormats
import java.io.File
import java.io.FileWriter
import java.io.BufferedWriter
import java.io.IOException
import java.util.ArrayDeque
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException

object AppLogger {
    private var isDebug = true

    /**
     * **VERBOSE 级别是否落盘**（默认 true）。
     *
     * 2026-12-21 改口径：从前它是 `debug` 的镜像（release 一行 VERBOSE 都不写），
     * 于是 release 真机上「逐标的成功流水」这类**只在 VERBOSE 里**的上下文永远缺失。
     * 现在 release 也落盘，但写**独立文件** `app.verbose.log`（独立 8MB×2 配额）——
     * 高频流水不会再把 app.log 的排障主线挤出去。
     *
     * 设置页开关见 [setVerboseFileEnabled]（默认开，落 SharedPreferences）。
     * 与 [isDebug] 的分工保持不变：isDebug 只管「打不打 logcat」。
     */
    private var isVerboseFile = false

    /** 设置页「记录完整日志」开关的持久化位置。 */
    private const val PREFS_NAME = "app_logger_prefs"
    private const val KEY_VERBOSE_FILE = "verbose_file_enabled"


    private const val LOG_TAG = "GoldVault"

    /**
     * 一条待落盘日志（**未格式化**）。
     *
     * [epochMillis] 在**入队时**取一次 `System.currentTimeMillis()`，落盘时只做格式化。
     *
     * 为什么不能像从前那样「写盘线程统一取一次时间戳」：flush 是 2 秒合并批次，
     * 一批几百上千行会共用同一个时间戳。真机诊断里实测 **1000 行落在同一毫秒**
     * （51602 行日志只有 8168 个唯一时间戳），同批内的先后顺序、每步耗时全部失真，
     * 而 OkHttp 那行明明写着 `411ms`。入队取毫秒只是一次纳秒级读，代价可忽略。
     */
    internal data class LogRecord(
        val level: String,
        val tag: String,
        val message: String,
        val epochMillis: Long = System.currentTimeMillis(),
        /**
         * true = 落到**独立文件** `app.verbose.log`（VERBOSE 高频流水）。
         *
         * 两个通道共用一条内存队列（保持入队顺序、复用同一套 flush/回队/丢最旧逻辑），
         * 只在写盘时按这个标记分流：主线仍写 `app.log`，verbose 写自己的文件与配额。
         */
        val verbose: Boolean = false
    ) {
        fun render(timestamp: String): String = "[$timestamp] [$level/$tag] $message"
    }

    /**
     * 内存队列。
     *
     * 用 [ArrayDeque] + [queueLock] 而不是 ConcurrentLinkedQueue：失败回队需要
     * 「插回队首 + 保持顺序」，无锁队列没有 addFirst，靠 clear 重建会与并发 offer 竞争丢日志。
     * 锁内只有几十次内存操作、没有 IO，开销可忽略。
     */
    private val logQueue = ArrayDeque<LogRecord>()
    private val queueLock = Any()
    private val isWriting = AtomicBoolean(false)

    /**
     * 因队列 / 回队超限被丢弃的条数（2026-12-21）。
     *
     * 丢最旧是刻意的（保最新），但「丢了」必须可被看见：某个标的的日志查不到时，
     * 用户与排查者需要能区分「这条路径没跑」和「跑了但日志被丢」。下一次 flush
     * 成功写入后补一条 `WARN 队列溢出丢弃 N 条` 到 app.log，然后把计数清零。
     */
    private val droppedRecords = AtomicInteger(0)

    /** 延迟 flush 是否已排期（合并 2 秒窗口内的多次入队，避免每来一条日志就换一次线程） */
    private val flushScheduled = AtomicBoolean(false)

    /** 文件写入锁：后台 writer 与崩溃路径的 forceFlush / clearLog 必须串行，否则会写坏文件 */
    private val fileLock = Any()

    /**
     * 内存队列上限。
     *
     * 从前是 100：一次全量同步（几百个标的、每个标的一段 DEBUG/INFO 日志）在 2 秒
     * flush 窗口内可以轻松超过 100 条，于是队列持续满、最旧的日志被 poll 掉——
     * 排障最想看的「崩溃前那几百行」恰恰在同步爆发期被静默丢弃。
     * 提到 1000：把窗口内的丢失概率压到极低；每条日志几十~一百多字节，
     * 1000 条约百 KB，内存完全可接受。仍保留「超上限丢最旧、保最新」策略，
     * 因为崩溃前后最新那段日志才是定位问题的关键。
     */
    private const val MAX_QUEUE_SIZE = 1000
    private const val FLUSH_INTERVAL_MS = 2000L

    /** 崩溃路径等待后台 flush 收尾的上限：够写完一两个批次，又不至于把闪退拖成 ANR */
    private const val FORCE_FLUSH_WAIT_MS = 500L

    /**
     * 日志时间戳格式：`yyyy-MM-dd HH:mm:ss.SSS+08:00`（2026-12-21 起带时区偏移）。
     *
     * 为什么要带偏移：用户可能在境外 / 系统时区被改过，日志里只有本地时间时，
     * 与服务器时间、与另一份日志对齐全靠猜。带上偏移后一切可逆（`XXX` 输出 `+08:00`）。
     * **不在时间戳里加空格**：`[时间戳]` 是一整个 token，加空格会打断按空格分词的解析。
     *
     * 副作用：同一设备内偏移恒定（中国无夏令时），所以 `[时间戳]` 的**字典序仍等于时间序**；
     * `LogDiagnostics.LOG_TS_REGEX` 已同步接受偏移段。跨时区文件混在一起时字典序不再可比，
     * 这是刻意取舍（单机日志不会跨时区）。
     */
    private val logTimestampFormatter: DateTimeFormatter =
        DateFormats.ISO_DATETIME_MILLIS_OFFSET_FORMATTER

    /** epoch 毫秒 → 日志时间戳（`yyyy-MM-dd HH:mm:ss.SSS+08:00`），按设备本地时区 */
    internal fun formatEpochMillis(epochMillis: Long): String =
        // 必须用 OffsetDateTime 而不是 LocalDateTime：格式化模式里带 `XXX`（时区偏移），
        // LocalDateTime 没有 offset 字段，会抛 UnsupportedTemporalTypeException（OffsetSeconds）。
        OffsetDateTime.ofInstant(Instant.ofEpochMilli(epochMillis), ZoneId.systemDefault())
            .format(logTimestampFormatter)

    /**
     * 给一批记录分配时间戳，**逐条**对应各自入队时刻。
     *
     * 连续同毫秒的条目复用上一次的格式化结果（省掉重复 format），跨毫秒必重新格式化 ——
     * 这样既不会退化成「整批一个时间戳」，也不会为几百条同毫秒日志各做一次格式化。
     *
     * 抽成 internal 纯函数是为了能被单测钉住：同一批里不同毫秒必须得到不同时间戳、
     * 顺序必须与入队顺序一致。这条正是诊断里丢掉的属性。
     */
    internal fun allocateTimestamps(records: List<LogRecord>): List<String> {
        if (records.isEmpty()) return emptyList()
        val result = ArrayList<String>(records.size)
        var lastMillis = Long.MIN_VALUE
        var lastTimestamp = ""
        for (record in records) {
            if (record.epochMillis != lastMillis) {
                lastTimestamp = formatEpochMillis(record.epochMillis)
                lastMillis = record.epochMillis
            }
            result.add(lastTimestamp)
        }
        return result
    }

    private var appContext: Context? = null

    // 日志落盘专用后台线程：flush 含文件读写与截断，直接在主线程跑会掉帧
    private val logExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "AppLoggerWriter").apply { isDaemon = true }
    }

    /**
     * 延迟 flush 定时器。
     *
     * 旧实现只在「下一条日志到来且距上次 flush > 2s」时才调度：最后一条日志之后如果
     * 再没有日志，它就会一直躺在内存里，进程被杀时丢掉——而崩溃前最后几行恰恰最关键。
     * 这里在每条日志入队时排一个 2 秒后的 flush（[flushScheduled] 合并窗口内多次入队），
     * 保证不超过 2 秒必然落盘一次。
     */
    private val flushScheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "AppLoggerTimer").apply { isDaemon = true }
    }
    
    fun init(context: Context, debug: Boolean = true) {
        appContext = context.applicationContext
        isDebug = debug
        // 2026-12-21：VERBOSE 落盘**不再绑 debug**。release 也写，但进独立文件
        // `app.verbose.log`（独立 8MB×2 配额），不挤占 app.log 的排障主线。
        // 用户可在设置页关掉（默认开，值落 SharedPreferences）。
        isVerboseFile = readVerbosePreference()
        AppLogger.d("AppLogger initialized", "AppInit")
        // 会话头一行：log/v1 的键值格式 + 版本 + 时区。没有它，跨版本日志对不上「哪份是哪个包」。
        logSessionHeader()
    }

    /**
     * 会话头：`logfmt=v1 app=… build=… tz=…`。
     *
     * 为什么值里不能有空格：新日志统一 `key=value`，解析器按空格分词；版本名里出现空格
     * （极少数渠道包会带）会把一个键值对拆成两个，所以先把空格换成 `_`。
     * 值本身也不加引号——引号会让「按空格切」之外还得处理转义，得大于失。
     */
    private fun logSessionHeader() {
        val ctx = appContext ?: return
        val build = (try {
            readAppVersionLabel(ctx)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        })
            // PackageManager 拿到 null versionName 时会拼出 "null(0)"，那不是可用的版本信息
            ?.takeIf { !it.startsWith("null") }
            ?: "unknown"
        i(
            "logfmt=v1 app=${ctx.packageName} build=${build.replace(' ', '_')} " +
                "tz=${ZoneId.systemDefault().id}",
            "AppInit"
        )
    }

    /** 设置页开关的当前值（默认开）。 */
    fun isVerboseFileEnabled(): Boolean = isVerboseFile

    /**
     * 当前前台页面（供崩溃报告记录「崩在哪个页面」）。
     *
     * 由导航层在页面切换时写入；崩溃报告拿不到它就只能写「未知页面」，
     * 而『闪退发生在设置页还是穿透页』往往直接决定排查方向。
     */
    @Volatile
    private var currentPage: String = "unknown"

    fun setCurrentPage(page: String) {
        currentPage = page.ifBlank { "unknown" }
    }

    internal fun currentPageForDiagnostics(): String = currentPage

    /** 进程启动时刻（elapsedRealtime），用于崩溃报告里的「进程已运行 N 秒」。 */
    private val processStartElapsedMs = SystemClock.elapsedRealtime()

    internal fun processUptimeSeconds(): Long =
        ((SystemClock.elapsedRealtime() - processStartElapsedMs) / 1000).coerceAtLeast(0)

    /**
     * 内存队列里**尚未落盘**的最近 [limit] 条日志（崩溃报告用）。
     *
     * 为什么取队列而不是读文件：崩溃现场读 app.log 要多一次磁盘 IO 与一次全文扫描，
     * 在 OOM / 磁盘满时都是负收益；而「刚发生还没 flush 的行」恰恰是崩溃前最后一段上下文。
     * 队列为空时如实返回空列表，由调用方写明「已落盘的见 app.log 尾部」，不伪装成没有日志。
     */
    internal fun recentQueuedLines(limit: Int): List<String> {
        if (limit <= 0) return emptyList()
        val records = synchronized(queueLock) { logQueue.toList().takeLast(limit) }
        if (records.isEmpty()) return emptyList()
        val timestamps = allocateTimestamps(records)
        return records.mapIndexed { index, record -> record.render(timestamps[index]) }
    }

    /**
     * 设置页「记录完整日志」开关。
     *
     * 关闭后 `v()` 只打 logcat、不写 `app.verbose.log`；`d/i/w/e` 的落盘语义一个字节不变
     * （排障主线不能因为关掉高频流水而消失）。
     */
    fun setVerboseFileEnabled(enabled: Boolean) {
        isVerboseFile = enabled
        try {
            appContext?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                ?.edit()?.putBoolean(KEY_VERBOSE_FILE, enabled)?.apply()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(LOG_TAG, "保存 VERBOSE 落盘开关失败", e)
        }
    }

    private fun readVerbosePreference(): Boolean = try {
        appContext?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            ?.getBoolean(KEY_VERBOSE_FILE, true) ?: true
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        true
    }

    /**
     * **高频流水专用级别**——不是「比 DEBUG 更详细的调试」。
     *
     * 存在的意义只有一个：把「逐标的 / 逐请求的成功流水」从 app.log 里摘出去。
     * 典型调用点是 259 个标的 × 每一轮的「开始同步 X」「成功 X 12ms」，以及每个
     * HTTP 200 的 `<-- 200 GET …`——它们在真机日志里合计占 58%+，而信息量近乎为零。
     *
     * **语义分界（改这里之前先想清楚）**：
     * - `v` = 高频、成功路径、可重放、不承载判断信息 → **默认落到独立文件 `app.verbose.log`**（设置页可关）；
     * - `d/i/w/e` = 承载排障判断（失败原因、跳过原因、计数口径）→ 落盘行为**完全不变**。
     *
     * 所以降级到 `v` 的**只能是成功路径**。跳过（`跳过(缓存过期)` /
     * `跳过(基金净值未更新)`）与失败必须留在 `d()`：排障时「这个标的最后怎么了」
     * 全指望那一行；非 2xx 的 HTTP 行同理（514 排查完全依赖它们）。
     *
     * 落盘开关见 [isVerboseFile]（release 也写，但进独立文件 `app.verbose.log`）；
     * logcat 侧沿用 `d/i/w/e` 同一套写法（`if (isDebug)`），不为这一档另立风格。
     */
    fun v(message: String, tag: String = LOG_TAG) {
        if (isDebug) Log.v(tag, message)
        if (isVerboseFile) queueLog("VERBOSE", tag, message, verbose = true)
    }

    fun d(message: String, tag: String = LOG_TAG) {
        if (isDebug) Log.d(tag, message)
        queueLog("DEBUG", tag, message)
    }
    
    fun i(message: String, tag: String = LOG_TAG) {
        if (isDebug) Log.i(tag, message)
        queueLog("INFO", tag, message)
    }
    
    fun w(message: String, tag: String = LOG_TAG) {
        if (isDebug) Log.w(tag, message)
        queueLog("WARN", tag, message)
    }

    /**
     * 带异常栈的 WARN。
     *
     * 单次请求失败按语义是「已降级、可自愈」（W），但排查时仍然需要栈；
     * 从前只能降级成 e 才带栈，级别口径就被迫跑偏。
     */
    fun w(message: String, throwable: Throwable?, tag: String = LOG_TAG) {
        // 异常 message / 堆栈可能带完整 URL（含签名参数）：带堆栈的日志统一过凭据脱敏。
        val fullMessage = if (throwable != null) {
            sanitizeMessage("$message\n${throwable.stackTraceToString()}")
        } else {
            message
        }
        if (isDebug) Log.w(tag, fullMessage)
        queueLog("WARN", tag, fullMessage)
    }
    
    /**
     * 「同一原因连续跳过」的限流日志（2026-12-21）。
     *
     * 真机一轮同步里，`跳过(缓存过期)` / 停牌 / 不可交易 这类行会连着出现几十上百条，
     * 每条信息量近乎为零，却把真正要看的那几行淹掉。这里的口径：
     * - 同类原因**前 9 只**仍各留一行（每只都能对上号，方便挑单只复核）；
     * - 连续第 10 只起**折叠成一行**并保留首尾明细（`首=… 尾=…`），之后每满 10 只再补一行
     *   （`连续 N 只`），既不会刷屏，也不会把「到底跳了多少只」藏起来；
     * - 单行 ≤200B：明细按 [SKIP_DETAIL_MAX_CHARS] 截断。
     *
     * 只用于「已知原因、批量跳过」这种可折叠的场景；失败 / 异常不要走这里——
     * 那种必须每只一行，否则根因会被折叠掉。
     */
    fun skip(reason: String, detail: String, tag: String = LOG_TAG) {
        val emit: String?
        synchronized(skipFoldLock) {
            val shortDetail = truncateKeepingTail(detail, SKIP_DETAIL_MAX_CHARS)
            emit = if (reason != skipFoldReason) {
                skipFoldReason = reason
                skipFoldCount = 1
                skipFoldFirst = shortDetail
                skipFoldLast = shortDetail
                "跳过 reason=$reason $shortDetail"
            } else {
                skipFoldCount++
                skipFoldLast = shortDetail
                when {
                    // 前 9 只逐只留一行：挑单只复核时能对上号
                    skipFoldCount < SKIP_FOLD_THRESHOLD -> "跳过 reason=$reason $shortDetail"
                    // 第 10 只起折叠，之后每满 10 只补一行，不把「跳了多少」藏起来
                    skipFoldCount % SKIP_FOLD_THRESHOLD == 0 ->
                        "跳过折叠 reason=$reason 连续 ${skipFoldCount} 只 " +
                            "首=$skipFoldFirst 尾=$skipFoldLast"
                    else -> null
                }
            }
        }
        // 写入锁外：queueLog 自己会加队锁，别把两把锁套在一起
        emit?.let { i(it, tag) }
    }

    private val skipFoldLock = Any()
    private var skipFoldReason: String? = null
    private var skipFoldCount = 0
    private var skipFoldFirst = ""
    private var skipFoldLast = ""

    /** 折叠阈值：同一原因连续跳过第 10 只起折叠成一行。 */
    private const val SKIP_FOLD_THRESHOLD = 10

    /** 折叠行里单条明细的字符上限（整行 ≤200B 的约束下取 60）。 */
    private const val SKIP_DETAIL_MAX_CHARS = 60

    fun e(message: String, throwable: Throwable? = null, tag: String = LOG_TAG) {
        // 带堆栈的日志统一脱敏：异常文案里的签名 URL / token 凭据不能进落盘日志。
        val fullMessage = if (throwable != null) {
            sanitizeMessage("$message\n${throwable.stackTraceToString()}")
        } else {
            message
        }
        if (isDebug) Log.e(tag, fullMessage)
        queueLog("ERROR", tag, fullMessage)
    }
    
    /**
     * 记录 API 请求 URL，已做**按 key 脱敏**与截断。
     */
    fun apiUrl(method: String, url: String, tag: String = "API") {
        val safeUrl = sanitizeForLog(url)
        d("$method $safeUrl", tag)
    }

    /**
     * 通用脱敏（2026-12-21 改口径）：**只抹凭据类参数的值**，其余 query 原样保留。
     *
     * 为什么不再整段删 query：从前 `?…` 整段抹掉，于是「基金代码 / 日期 / 轮次」这些
     * 排查必需的参数也一起没了——一条 `GET https://…/jjcc` 既看不出查的是哪只基金、
     * 也看不出哪一期，等于白记。真实风险只在凭据：`signature` / `token` / `apiKey`
     * （以及 secret 家族）才需要遮蔽。
     *
     * 截断改为**保留尾部**：耗时 / 字节 / 状态码这些判断依据都在行尾，
     * 从前 `take(120)` 恰好把最有用的那段切掉。实现是「头留一小段 + 省略号 + 尾部」，
     * 头部那段只为辨认「这是哪个请求」，超长时优先保尾巴。
     */
    internal fun sanitizeForLog(message: String): String =
        truncateKeepingTail(maskCredentialParams(message))

    /**
     * 只抹凭据参数、**不截断**的脱敏版（崩溃报告这类需要保留完整异常文案的场景）。
     */
    internal fun sanitizeMessage(message: String): String = maskCredentialParams(message)

    /**
     * 凭据类 query 参数：`key=value` 整对替换成 `key=***`，其余参数一字不动。
     *
     * 覆盖 `signature` / `token` / `apiKey` / `api_key` / `secret` 家族与 `access_token`，
     * 大小写不敏感；值到 `&` / 空白 / `#` 为止（日志里后面常接空格再接其他字段）。
     */
    private fun maskCredentialParams(message: String): String =
        CREDENTIAL_PARAM_REGEX.replace(message) { match ->
            "${match.groupValues[1]}=***"
        }

    private val CREDENTIAL_PARAM_REGEX = Regex(
        "(?i)\\b(signature|sign|token|access_token|refresh_token|api_?key|secret|secretkey)=([^&\\s#]*)"
    )

    /**
     * 超长行截断：**优先保留尾部**（耗时 / 字节 / 状态都在末尾），
     * 头部只留 [TRUNCATE_HEAD_CHARS] 个字符用于辨认「这是哪个请求」。
     */
    private fun truncateKeepingTail(text: String, max: Int = MAX_LOG_URL_LENGTH): String {
        if (text.length <= max) return text
        val head = text.take(TRUNCATE_HEAD_CHARS)
        val tailLen = (max - TRUNCATE_HEAD_CHARS - 1).coerceAtLeast(0)
        return head + "…" + text.takeLast(tailLen)
    }

    private const val MAX_LOG_URL_LENGTH = 160
    private const val TRUNCATE_HEAD_CHARS = 40
    
    private fun queueLog(level: String, tag: String, message: String, verbose: Boolean = false) {
        try {
            // 时间戳在构造 LogRecord 时取（毫秒）：交给写盘线程统一取会把整批压成同一时刻
            val record = LogRecord(level, tag, message, verbose = verbose)

            // 达到上限：丢弃最旧、保留最新（崩溃前后最新段最该保留），并立即落盘一次，
            // 把「爆发期持续丢最早日志」的窗口压到最小——否则要等 2 秒窗口。
            // 丢掉的条数累加，下一次 flush 补一条 WARN：**丢弃本身必须可见**，
            // 否则「日志里没有某行」与「那行被丢了」无从区分（2026-12-21）。
            val reachedLimit = synchronized(queueLock) {
                val full = logQueue.size >= MAX_QUEUE_SIZE
                if (full) {
                    logQueue.removeFirst()
                    droppedRecords.incrementAndGet()
                }
                logQueue.addLast(record)
                full
            }

            // ERROR 与爆队列立即落盘；其余走 2 秒延迟窗口（每条日志都排一次，合并成一次 flush）
            if (level == "ERROR" || reachedLimit) {
                scheduleFlush()
            } else {
                scheduleFlushDelayed()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(LOG_TAG, "队列日志写入失败", e)
        }
    }

    /**
     * 把积压日志提交给专用后台线程立即落盘。
     * 执行器被拒绝（极端情况）只丢这次落盘，不影响调用方。
     */
    private fun scheduleFlush() {
        try {
            logExecutor.execute { flushLogs() }
        } catch (e: Exception) {
            // 执行器被拒绝（极端情况）只丢这次落盘，不影响调用方
        }
    }

    /**
     * 排一次 2 秒后的 flush。
     *
     * 用 [flushScheduled] 合并窗口：2 秒内来一万条日志也只排一次任务，不会把定时器打爆。
     */
    private fun scheduleFlushDelayed() {
        if (!flushScheduled.compareAndSet(false, true)) return
        try {
            flushScheduler.schedule(
                {
                    flushScheduled.set(false)
                    flushLogs()
                },
                FLUSH_INTERVAL_MS,
                TimeUnit.MILLISECONDS
            )
        } catch (e: Exception) {
            // 定时器被拒绝（进程正在退出）：放弃这次延迟落盘，不影响调用方
            flushScheduled.set(false)
        }
    }

    /**
     * 把队列里的日志写到 app.log。
     *
     * @return true = 抢到了写入资格（无论有没有内容可写）；false = 另一个线程正在写
     *   （崩溃路径的 [forceFlush] 据此等待并补一次，而不是直接放弃）
     *
     * 失败语义：写文件失败 / 文件不可用时，**把没写下去的行放回队首**，等下一次 flush；
     * 绝不静默丢弃（从前 `poll` 完就 return，一次磁盘异常等于整批日志蒸发）。
     */
    private fun flushLogs(): Boolean {
        if (!isWriting.compareAndSet(false, true)) {
            return false
        }

        // 必须在 try 之外声明：意外异常时要把「还没写下去的行」放回队列，
        // 否则一次非 IO 异常（如 OOM 之外的意外）就等于整批日志蒸发。
        val logsToWrite = ArrayList<LogRecord>()
        try {
            synchronized(queueLock) {
                while (logQueue.isNotEmpty()) {
                    logsToWrite.add(logQueue.removeFirst())
                }
            }

            if (logsToWrite.isEmpty()) {
                return true
            }

            val dir = getLogDirSafe()
            if (dir == null) {
                requeue(logsToWrite, 0)
                // 目录还没就绪（init 之前 / 外部存储暂不可用）：排一次重试，别等下一批日志
                scheduleFlushDelayed()
                return true
            }

            // 两条通道分开写：主线 app.log（保留 4 份），VERBOSE 高频流水写 app.verbose.log
            // （保留 2 份，独立 8MB 配额）。同一批若某条通道写失败，只回队该通道的行。
            val mainRecords = logsToWrite.filterNot { it.verbose }
            val verboseRecords = logsToWrite.filter { it.verbose }
            var failed = false
            synchronized(fileLock) {
                if (!appendRecords(mainRecords, logFileAt(dir, 0), KEEP_LOG_FILES)) {
                    requeue(mainRecords, 0)
                    failed = true
                } else {
                    // 主通道写成功才补「丢弃计数」那一行：写失败时先保留计数，下轮再说。
                    val dropped = droppedRecords.getAndSet(0)
                    if (dropped > 0) {
                        val notice = LogRecord(
                            level = "WARN",
                            tag = LOG_TAG,
                            message = "队列溢出丢弃 $dropped 条（保最新，旧行已被丢弃）"
                        )
                        if (!appendRecords(listOf(notice), logFileAt(dir, 0), KEEP_LOG_FILES)) {
                            // 补不上就把计数还回去，别让「丢了多少」凭空消失
                            droppedRecords.addAndGet(dropped)
                            failed = true
                        }
                    }
                }
                if (!appendRecords(verboseRecords, verboseLogFileAt(dir, 0), KEEP_VERBOSE_FILES)) {
                    requeue(verboseRecords, 0)
                    failed = true
                }
            }
            if (failed) {
                // 写失败（磁盘满/文件被占用）也排一次重试：否则回队的行要等下一条日志才再尝试
                scheduleFlushDelayed()
            }
            return true
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            // 必须是 Throwable 而不是 Exception：写盘线程上抛出的 OOM / StackOverflow
            // 不属于 Exception，会逃到 JVM 的默认未捕获处理器（= GlobalExceptionHandler），
            // 于是「记一条日志失败」被判成 App 崩溃并走完整个崩溃流程/终止进程 ——
            // 本该可存活的低内存状态变成闪退，且崩溃现场还会二次触发日志与落盘。
            // 日志绝不能成为崩溃源：Error 在这里就地吞掉，只把没写下去的回队。
            Log.w(LOG_TAG, "日志刷新失败", t)
            requeue(logsToWrite, 0)
            return true
        } finally {
            isWriting.set(false)
        }
    }

    /**
     * 把一批记录**追加**到指定文件，必要时先轮转。
     *
     * 全成功返回 true；IO 失败返回 false（由调用方决定回队还是丢弃），
     * 语义是「要么整批都写进去了，要么一条都没算数」——中途 flush 失败时
     * 缓冲区里落了几行无从得知，宁可下次重复几行（日志重复无害）也绝不丢行。
     */
    private fun appendRecords(records: List<LogRecord>, logFile: File, keepFiles: Int): Boolean {
        if (records.isEmpty()) return true
        prepareLogFile(logFile, keepFiles)
        return try {
            // 时间戳逐条取各自入队时刻（见 LogRecord）：同批 1000 行曾共用同一毫秒，
            // 同批内的先后与每步耗时全部失真。格式化仍在写盘线程做，不占调用方线程。
            val timestamps = allocateTimestamps(records)
            FileWriter(logFile, true).use { fileWriter ->
                BufferedWriter(fileWriter).use { writer ->
                    for (index in records.indices) {
                        writer.write(records[index].render(timestamps[index]))
                        writer.newLine()
                    }
                    // flush 之后才算写成功：默认 8KB 缓冲下，1000 行完全可能一行都还没真正落盘，
                    // 此时 flush() 抛 IOException —— 必须把「成功」定义在 flush 之后。
                    writer.flush()
                }
            }
            true
        } catch (e: IOException) {
            false
        }
    }

    /**
     * 把没写下去的行放回队首，保持原有顺序。
     *
     * 回队也受 [MAX_QUEUE_SIZE] 约束：超限时丢最旧的（即这批里最靠前的），
     * 与「保最新」策略一致，避免磁盘长期异常把内存撑爆。
     */
    private fun requeue(logs: List<LogRecord>, written: Int) {
        val pending = logs.subList(written, logs.size)
        if (pending.isEmpty()) return
        synchronized(queueLock) {
            for (i in pending.indices.reversed()) {
                logQueue.addFirst(pending[i])
            }
            // 回队超限同样要「丢得可见」：与 queueLog 那条路径共用同一个计数。
            while (logQueue.size > MAX_QUEUE_SIZE) {
                logQueue.removeFirst()
                droppedRecords.incrementAndGet()
            }
        }
    }
    
    private fun getLogFileSafe(): File? {
        val dir = getLogDirSafe() ?: return null
        return logFileAt(dir, 0)
    }
    
    /** 单份日志文件上限 8MB：超过即轮转，保证单个文件不会无限膨胀 */
    internal const val MAX_FILE_BYTES = 8L * 1024 * 1024

    /** 保留份数：app.log + app.log.1/.2/.3，合计磁盘占用上限 32MB */
    internal const val KEEP_LOG_FILES = 4

    /** VERBOSE 独立通道的保留份数：app.verbose.log + .1，配额 8MB×2（2026-12-21）。 */
    internal const val KEEP_VERBOSE_FILES = 2

    /**
     * 单份文件的行数兜底。
     *
     * 字节上限管不住「行很短」的日志（纯坐标/时间戳行可能只有十几字节，8MB 能装几十万行），
     * 界面过滤、导出、grep 都会被行数拖慢。轮转时把刚归档那份裁到最后 [MAX_LOG_LINES] 行：
     * 归档文件已不再追加，裁一次即可，不会造成持续写放大。
     *
     * 2026-12-21 从 80_000 提到 200_000：轮转阈值内的**短行请求流水**（`code=… http=200
     * bytes=… costMs=…` 这类）本来就没到 8MB，却先被行数上限裁掉——裁的方向是反的
     * （短行更该保留，它们才是请求流水）。200_000 行 × 约 40B ≈ 8MB，与字节上限同量级。
     */
    internal const val MAX_LOG_LINES = 200_000

    /** 活跃日志文件名（其余归档为 app.log.1 ... app.log.N） */
    private const val LOG_FILE_NAME = "app.log"

    /** VERBOSE 通道的活跃文件名（归档为 app.verbose.log.1）。 */
    private const val VERBOSE_LOG_FILE_NAME = "app.verbose.log"

    /**
     * [clearLog] 等待清理任务完成的超时（秒）。
     *
     * 正常清空只是清队列 + delete 几个小文件，毫秒级；给 2 秒是留足余量。
     * 之所以不无限等：调用方在界面线程上（清空日志 / 清除所有数据），
     * writer 正卡在大批量写盘时无限等会直接 ANR。
     */
    internal const val CLEAR_LOG_TIMEOUT_SECONDS = 2L

    /**
     * 截断预判的字节下限。
     *
     * **必须大于「轮转阈值内的常规体积」**。从前取 250KB：裁完仍是 400KB+、高于下限，于是
     * **每次** flush 都全量读 + 重写整个文件（约 800KB I/O / 2 秒），把「廉价预判」做成了写放大。
     * 现在行数兜底只在轮转时做（见 [prepareLogFile]），此下限只用于「轮转失败时就地裁剪」的
     * 退化路径，取一个远高于常规文件大小的值，避免退化路径上也反复重写。
     * file.length() 只是一次 stat，微秒级。
     */
    private const val TRIM_CHECK_FLOOR_BYTES = 1_000_000L

    /**
     * 从行序列里保留最后 [maxLines] 行（单遍，内存上限 [maxLines] 行）。
     *
     * 用定长 [ArrayDeque] 滑动窗口：每读一行 addLast，超过 [maxLines] 就 removeFirst。
     * 一次遍历完成，不需要先数总行数再读第二遍（旧实现最坏读两遍文件）。
     */
    internal fun trimToLastLines(lines: Sequence<String>, maxLines: Int): String {
        if (maxLines <= 0) return ""
        val window = ArrayDeque<String>(maxLines)
        for (line in lines) {
            window.addLast(line)
            if (window.size > maxLines) window.removeFirst()
        }
        // 末尾补一个换行：否则裁剪后文件最后一行缺 \n，下次追加的第一条日志会
        // 接在最后一行屁股后面造成粘连（日志持续超上限时每次 flush 都触发裁剪，累积成片）。
        // 空集合时 joinToString 仍会追加 postfix，需特判返回空串。
        return if (window.isEmpty()) "" else window.joinToString("\n", postfix = "\n")
    }

    private fun trimLogFile(file: File, maxLines: Int = MAX_LOG_LINES, force: Boolean = false) {
        try {
            // 廉价预判：没超字节下限直接返回，一次内容读都不做
            if (!force && file.length() < TRIM_CHECK_FLOOR_BYTES) return
            // 流式单遍截断：useLines 逐行喂给 trimToLastLines，只保留最后 maxLines 行，
            // 内存峰值=maxLines 行，避免先数行再整段读两遍。
            val kept = file.useLines { trimToLastLines(it, maxLines) }
            file.writeText(kept)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // 忽略
        }
    }

    /**
     * 写盘前检查活跃文件是否超出上限，超了就轮转。
     *
     * **必须在 [fileLock] 内调用**，且只能由后台 writer 或崩溃路径的同步 flush 触发。
     *
     * 轮转顺序：删除最旧的 `app.log.3` → `.2`→`.3` → `.1`→`.2` → `app.log`→`.1`，
     * 随后把归档的 `.1` 裁到最后 [MAX_LOG_LINES] 行（归档文件不再追加，裁一次即可）。
     * 轮转失败（例如文件被占用无法 rename）时就地裁剪活跃文件，保证不会无限增长。
     */
    internal fun prepareLogFile(logFile: File, keepFiles: Int = KEEP_LOG_FILES) {
        if (logFile.length() < MAX_FILE_BYTES) return
        if (rotateLogFiles(logFile, keepFiles)) return
        // 退化路径：轮转失败时就地保留尾部行数，至少不至于涨到磁盘满
        trimLogFile(logFile, MAX_LOG_LINES, force = true)
    }

    /**
     * 轮转日志文件：`app.log` → `app.log.1`，其余依次后移，最旧的丢弃。
     *
     * 刻意做成「入参只有 File」的纯磁盘操作，便于 JVM 单测（无需 Context）。
     *
     * @param keepFiles 该通道保留几份（含活跃文件）：主线 4 份、VERBOSE 2 份。
     *   归档名按**同一个活跃文件名**派生（`app.log` → `.1/.2/.3`、`app.verbose.log` → `.1`），
     *   所以两个通道的归档不会互相覆盖。
     * @return true = 至少完成了从活跃文件到 `.1` 的改名
     */
    internal fun rotateLogFiles(logFile: File, keepFiles: Int = KEEP_LOG_FILES): Boolean {
        val dir = logFile.parentFile ?: return false
        val base = logFile.name
        fun fileAt(index: Int) = File(dir, if (index == 0) base else "$base.$index")
        return try {
            // 先删最旧的一份（保留 keepFiles 份，含活跃文件）
            fileAt(keepFiles - 1).delete()
            // 由旧到新依次后移：.2→.3、.1→.2
            for (index in keepFiles - 2 downTo 1) {
                val from = fileAt(index)
                if (from.exists()) from.renameTo(fileAt(index + 1))
            }
            val rotated = logFile.renameTo(fileAt(1))
            if (rotated) {
                // 刚归档的这份裁到行数上限：归档后不再追加，不存在持续写放大
                trimArchivedLog(fileAt(1))
            }
            rotated
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            false
        }
    }

    /**
     * 归档文件的行数裁剪。
     *
     * 与 [trimLogFile] 的区别：归档文件已是「历史负担」，无论大小都按行数裁一次，
     * 否则行很短的日志会留下几十万行，拖慢诊断界面与导出。
     */
    private fun trimArchivedLog(file: File) {
        if (!file.exists()) return
        try {
            // 行数不超上限就完全不动：先读完再写会让 8MB 文件白白多一次 I/O。
            // 计数与写回必须在两次独立的读关闭之后（同一文件同时读+写，Windows 上会失败）
            val over = file.useLines { lines -> lines.take(MAX_LOG_LINES + 1).count() > MAX_LOG_LINES }
            if (!over) return
            val kept = file.useLines { trimToLastLines(it, MAX_LOG_LINES) }
            file.writeText(kept)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // 裁剪失败不影响归档文件本身可用
        }
    }

    /** `index=0` 是活跃文件 `app.log`，`index=1..3` 是归档文件 */
    internal fun logFileAt(dir: File, index: Int): File =
        File(dir, if (index == 0) LOG_FILE_NAME else "$LOG_FILE_NAME.$index")

    /** VERBOSE 通道：`index=0` 是 `app.verbose.log`，`index=1` 是它的归档。 */
    internal fun verboseLogFileAt(dir: File, index: Int): File =
        File(dir, if (index == 0) VERBOSE_LOG_FILE_NAME else "$VERBOSE_LOG_FILE_NAME.$index")

    /**
     * 磁盘上现有的全部日志文件，**新的在前**（活跃文件 → .1 → .2 → .3）。
     *
     * 诊断导出、界面浏览都要跨文件读：只读 app.log 会丢掉崩溃前刚轮转出去的那份。
     *
     * **不变式（null 语义）：null/空集合只有在「确认目录可读且确实无文件」时才代表空。**
     * 所以这里返 `List<File>?` 而不是恒返 List：`File.list()` 返 null 的契约是
     * 「**不是目录 或 I/O 错误**」，把它折成 `emptyList()` 会让
     * `deleteFiles(emptyList())` 的 forEach 空转返 true，[clearLogNow] 再据此把
     * 「读不到日志目录」谎报成「已确认清空」（用户看到提示后 reload，旧日志还在）。
     *
     * 调用方必须区分两者：
     * - `null` = **读不到**（外部存储不可用 / 中途卸载 / 路径被普通文件占 / FUSE EIO），
     *   任何「已清空」的结论都不成立；
     * - `emptyList()` = **目录列得出来、确实一个日志文件都没有**（从没写过日志），
     *   这才是真的空。
     *
     * 别把两者混为一谈的依据：「目录在但没文件」在 `File.listFiles()` 里返的本来就是
     * **空数组**，而 null 表示的根本不是「空目录」。
     */
    fun getLogFiles(): List<File>? {
        val dir = getLogDirSafe() ?: return null
        // 一次目录枚举就能区分「列不出」与「确实没有」；逐份 exists() 只会得到 false，
        // 与「读不到」不可区分——那正是这条 bug 的成因。
        val present = dir.list()?.toSet() ?: return null
        return (0 until KEEP_LOG_FILES)
            .map { logFileAt(dir, it) }
            .filter { it.name in present }
    }

    /**
     * VERBOSE 通道的磁盘文件，**新的在前**（`app.verbose.log` → `.1`）。
     *
     * 与 [getLogFiles] 同一套 null 语义：null = 读不到目录，空列表 = 确实没有。
     * 诊断导出要把两份通道都带上——只导 app.log 会丢掉「逐请求 / 逐标的」那半边事实。
     */
    fun getVerboseLogFiles(): List<File>? {
        val dir = getLogDirSafe() ?: return null
        val present = dir.list()?.toSet() ?: return null
        return (0 until KEEP_VERBOSE_FILES)
            .map { verboseLogFileAt(dir, it) }
            .filter { it.name in present }
    }

    /**
     * 可写的日志目录；拿不到、**或拿到的不是目录**，一律返 null。
     *
     * 只判 `exists()` 不够：同名**普通文件**同样 `exists() == true`，拿它当目录去
     * `list()` 会返 null（不是目录），于是「路径被普通文件占了」被当成可用目录一路放行，
     * 上层再把这个 null 折成空列表就成了「已清空」。故必须显式判 `isDirectory`。
     */
    private fun getLogDirSafe(): File? {
        return try {
            val context = appContext ?: return null
            val dir = context.getExternalFilesDir(null)?.let { File(it, "GoldVault") } ?: return null
            if (!dir.exists() && !dir.mkdirs()) return null
            if (!dir.isDirectory) return null
            dir
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
    }
    
    fun getLogFile(): File? {
        return getLogFileSafe()
    }
    
    /**
     * 清空日志（活跃文件 + 全部轮转归档 + 内存待写队列）。
     *
     * @param timeoutSeconds 等待清理任务完成的秒数，默认 [CLEAR_LOG_TIMEOUT_SECONDS]
     * @return **true = 已确认清空**（任务在等待期内跑完，且**每一个**日志文件都确实删掉了）；
     *         **false = 没清完**——超时（任务仍在后台排队）、被中断，或任务跑完了但有
     *         文件删不掉（被占用 / 只读）。调用方必须区分这两种结果：
     *         从前返回 Unit，超时静默返回后调用方立刻 reload，读到的是**旧日志**，
     *         用户以为没清掉、反复点；另一处则直接提示「清除成功」而日志其实还在。
     *         为了让 true 名副其实（UI 已经拿它决定 reload 还是提示「仍在清理」），
     *         [clearLogNow] 一旦有文件删失败就返 false —— 宁可多给一次「仍在清理」，
     *         也不谎称已清空。注意 false 不等于永久失败——任务已在单线程队列里排队，
     *         迟早会执行。
     */
    fun clearLog(timeoutSeconds: Long = CLEAR_LOG_TIMEOUT_SECONDS): Boolean =
        clearLogAwaiting(logExecutor.submit(Callable { clearLogNow() }), timeoutSeconds)

    /**
     * 复位进程内状态（**仅测试用**）。
     *
     * [init] 写的是 object 级的 [appContext]，用例之间不清就会串味：上一个用例把日志
     * 目录指到临时目录、用例结束又把目录删了，后续用例的 `clearLog` / `getLogFiles`
     * 看到的世界就全错（且错得静默）。AI_GUIDE §8 要求进程内 object 必须
     * `@Before`/`@After` 复位，这就是它的钩子。
     *
     * **[logQueue] 也要一并清空**：它同样是 object 级状态。只置 `appContext = null`
     * 会让上一个用例入队却没写盘的行静默留在队列里，下一个用例 flush 时把它们
     * （连着上一个用例那个已被删掉的临时目录上下文）写进自己的文件——断言条数/内容的
     * 用例会莫名飘红，而且红不红取决于用例的执行顺序。
     *
     * 命名与本仓库其余进程内 object 一致（`BinanceHostGate.resetForTesting`、
     * `PriceLineageRecorder.resetForTesting`、`StockDataManager.resetForTesting`）。
     */
    internal fun resetForTesting() {
        appContext = null
        // VERBOSE 落盘开关同样是 object 级状态：上一个用例改了不还原，下一个用例断言
        // 「v() 不落盘」就会飘红，而且红不红取决于执行顺序（与上面 logQueue 同一个坑）。
        // 复位到**出厂默认 = 开**（2026-12-21 起 release 也落盘）。
        isVerboseFile = true
        droppedRecords.set(0)
        synchronized(skipFoldLock) {
            skipFoldReason = null
            skipFoldCount = 0
            skipFoldFirst = ""
            skipFoldLast = ""
        }
        synchronized(queueLock) { logQueue.clear() }
    }

    /**
     * 测试/诊断专用：直接开合 [isVerboseFile]，不必经过 [init] 的 `debug` 参数。
     *
     * 为什么需要：`init(debug=…)` 把「logcat 开」与「VERBOSE 落盘开」绑在一起，
     * 而用例真正想钉住的是**落盘那一侧**的语义（开 = 写进 app.verbose.log、关 = 一行都不写）；
     * 绑在一起就得为了测落盘去打开 logcat 分支。
     *
     * 命名沿用本仓库既有接缝惯例（`BinanceHostGate.resetForTesting`、
     * `StockDataManager.failuresForTesting`）：`internal` + `ForTesting` 后缀，
     * 不进入公开 API，release 包外部不可见。
     */
    internal fun setVerboseFileForTesting(enabled: Boolean) {
        isVerboseFile = enabled
    }

    /** 测试专用：读回 [isVerboseFile] 当前值（验证 [init] 是否按 debug 置位） */
    internal fun isVerboseFileForTesting(): Boolean = isVerboseFile

    /**
     * 等待清理任务完成，超时只记日志、**绝不抛给调用方**（清空是尽力而为，
     * 抛异常会让「清除所有数据」整条流程失败）。
     *
     * 返回值直接透传 [Future.get] 的结果：任务**跑完且删干净**才 true；任务本身返
     * false（有文件删不掉）、超时、被中断、执行时抛异常，全部收敛成 false。
     *
     * 单独抽出来的唯一理由是**可测**：直接断言 `clearLog(0)` 的布尔值是竞态的
     * ——任务可能在 `get()` 之前就跑完，测试会偶发飘红。注入一个「必然未完成」的
     * [Future] 才能确定性覆盖「0 超时 → 返回 false 且不抛」这条语义。
     */
    internal fun clearLogAwaiting(task: Future<Boolean>, timeoutSeconds: Long): Boolean {
        return try {
            // 删除失败已在 clearLogNow 里折成 false，这里只负责「等待 + 透传」
            task.get(timeoutSeconds, TimeUnit.SECONDS)
        } catch (e: TimeoutException) {
            // 必须留痕——否则下次看到「日志没清掉」会以为是自己代码写错了
            Log.w(LOG_TAG, "清空日志超时(${timeoutSeconds}s)，清理任务仍在后台排队")
            false
        } catch (e: CancellationException) {
            throw e
        } catch (e: InterruptedException) {
            // 先恢复中断标志再返回：`get()` 抛出时会**清掉**线程的中断状态，吞掉它等于
            // 让调用方线程后续的阻塞点再也收不到「请收手」的信号（标准做法是补打标记，
            // 不重新抛——本方法的契约就是「绝不抛给调用方」）。
            Thread.currentThread().interrupt()
            Log.w(LOG_TAG, "等待清空日志时被中断，清理任务仍在后台排队")
            false
        } catch (e: Exception) {
            // ExecutionException：清理任务内部抛了没接住的异常
            Log.w(LOG_TAG, "清空日志失败", e)
            false
        }
    }

    /**
     * 真正的清理动作：清内存队列 + 删全部日志文件。
     *
     * @return true = 内存队列已清空**且**每个日志文件都删掉了；false = 有文件删不掉、
     *         清队列时抛异常、**取不到日志目录**（外部存储不可用 = 无法确认），或
     *         **列不出日志目录**（不是目录 / I/O 错误 = 同样无法确认）。
     *         **返回 false 时内存队列可能已被清空**（队列先清、文件后删）：走到
     *         「目录不可用」那几条分支时队列早就空了，所以 false **只表示文件侧
     *         无法确认**，不代表内存里还压着日志。
     *         **不中途 return**：一个文件删不掉也要把余下的尽力删完，
     *         否则「有一份被占用就整批留下」，下次未必还占用，用户却一直看到旧日志。
     *
     * 必须和 flushLogs 串行：二者都在 logExecutor 单线程上跑，submit 排队执行，
     * 避免「flush 的 append」与「这里 writeText(\"\")」交错覆盖
     * —— 否则可能把刚落盘的日志又清空，或清空后又被 append 覆盖成非空。
     */
    private fun clearLogNow(): Boolean {
        var queueCleared = true
        try {
            synchronized(queueLock) {
                logQueue.clear()
                // 旧日志已清，之前积压的「队列溢出丢弃 N 条」计数也一并归零：
                // 否则下一次 flush 会把一条讲旧内容的 WARN 写进刚清空的日志里。
                droppedRecords.set(0)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // 队列都没清掉就别谎称成功，但文件仍要尽量删
            queueCleared = false
            Log.w(LOG_TAG, "清空日志时清理内存队列失败", e)
        }

        // **先确认日志目录真的拿到了**，不能靠 getLogFiles() 的返回值反推：
        // 拿不到目录时它返 null（= 读不到），而从前那条路折叠成 emptyList()，
        // deleteFiles(emptyList()) 的 forEach 空转返回 true —— 空集合恒真，于是
        // 「外部存储不可用」被报成「已确认清空」，调用方（LogDiagnostics.clear）据此
        // 提示「已清空」并 reload，用户又看到旧日志。
        // 注意区分两种情况：getLogFiles() 返**空列表**才是「目录在、本来就没文件」
        // （真的空，继续走下面的删除、返 true）；返 **null** 是读不到，必须 false。
        if (getLogDirSafe() == null) {
            Log.w(LOG_TAG, "清空日志找不到日志目录（外部存储不可用？），无法确认已清空")
            return false
        }

        // 文件写入同样要拿 fileLock：崩溃路径的 forceFlush 不走这个执行器，
        // 两者若只靠单线程排队串行，forceFlush 会和这里的删除交错
        val filesDeleted = try {
            synchronized(fileLock) {
                val logFiles = getLogFiles()
                if (logFiles == null) {
                    // 目录在却列不出（不是目录 / I/O 错误）＝ 读不到，不等于已清空。
                    // 归档文件一并清掉：只清 app.log 会让用户以为「清空」了、
                    // 分享里却还带着旧轮次日志，故这里仍走同一批 deleteFiles。
                    Log.w(LOG_TAG, "列不出日志目录（不是目录或 I/O 错误），无法确认已清空")
                    false
                } else {
                    // VERBOSE 通道一起清：用户点的是「清空日志」，不能留下 app.verbose.log
                    // 里的旧流水（它同样含持仓代码与请求参数）。
                    // 与主线同一套 null 语义：列不出 verbose 文件同样是「无法确认」，不能
                    // 折成 emptyList() 后把「删了主线、verbose 原样留存」谎报成已清空。
                    val verboseFiles = getVerboseLogFiles()
                    if (verboseFiles == null) {
                        Log.w(LOG_TAG, "列不出 VERBOSE 日志文件（不是目录或 I/O 错误），无法确认已清空")
                        false
                    } else {
                        deleteFiles(logFiles + verboseFiles)
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(LOG_TAG, "清空日志时枚举日志文件失败", e)
            false
        }
        return queueCleared && filesDeleted
    }

    /**
     * 逐个删除 [files] 并如实汇报，**不中途 return**——一份删不掉也要把余下的删完。
     *
     * 通用「删一堆文件」动作，目前两个调用点：[clearLogNow] 删日志、
     * `LogDiagnostics.deleteCrashReports` 删崩溃报告（故不叫 deleteLogFiles）。
     *
     * @return true = **全部**删掉。任一 `delete()` 返回 false（被占用 / 只读 / 已被别人
     *         先删掉）或抛异常都记 false。从前这里丢弃了 `delete()` 的返回值，
     *         删失败时 Future 仍正常完成 → [clearLog] 返 true → UI 走 reload →
     *         用户又看到旧日志，提示变成谎话。
     *
     * 已知取舍：并发下「文件已被别人先删掉」也会记 false（`delete()` 对不存在的路径返
     * false）。这是有意偏保守：多给一次「仍在清理」的提示，好过谎称已清空。
     * 因此 false 只代表「没确认删干净」，**不代表**权限或路径有问题。
     *
     * 本函数自身不持锁。日志文件由 [clearLogNow] 在 [fileLock] 内调用；
     * 崩溃报告目录没有进程内并发写入（只在崩溃现场写，那时进程已在退出），直接调用即可。
     */
    internal fun deleteFiles(files: List<File>): Boolean {
        var allDeleted = true
        files.forEach { file ->
            try {
                if (!file.delete()) {
                    allDeleted = false
                    // 文案要涵盖所有已知原因：「已被别人先删掉」同样会返 false，
                    // 只说「占用/只读」会把看 logcat 的人引向权限问题这条错路
                    Log.w(LOG_TAG, "文件删除失败（已被占用、只读，或已被其他进程先删掉）: ${file.name}")
                }
            } catch (e: Exception) {
                allDeleted = false
                Log.w(LOG_TAG, "删除文件异常: ${file.name}", e)
            }
        }
        return allDeleted
    }
    
    /**
     * 同步强制落盘——崩溃路径专用。
     *
     * 与后台 writer 竞争时的正确处理：CAS 失败说明对方正在写，**等它写完再补一次**，
     * 而不是像从前那样直接 return。崩溃现场只有一次机会，最后几行丢了就永远没有。
     * 等待上限 [FORCE_FLUSH_WAIT_MS]：宁可少几行，也不能把闪退拖成 ANR。
     */
    fun forceFlush() {
        if (flushLogs()) return
        val deadline = System.currentTimeMillis() + FORCE_FLUSH_WAIT_MS
        while (isWriting.get() && System.currentTimeMillis() < deadline) {
            try {
                Thread.sleep(10)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                return
            }
        }
        // 后台那次 flush 已把队列抽干；这次补的是它写盘期间新入队的行
        flushLogs()
    }
}

/**
 * 读取 App 版本标签 "versionName(versionCode)"。
 *
 * 崩溃文件（`diagnostics/GlobalExceptionHandler` 的 buildCrashInfo）和诊断报告头部
 * （[LogDiagnostics.environmentInfo]）都要带它，统一走这一份，避免两处各自
 * 写一遍 PackageManager 取值逻辑——从前崩溃文件只记 versionCode，排查时
 * 看不到 versionName，反复来回问版本。取不到（或上下文为空）返回 null，
 * 由调用方决定兜底文案。
 */
internal fun readAppVersionLabel(context: Context?): String? {
    return try {
        val ctx = context ?: return null
        val packageInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ctx.packageManager.getPackageInfo(
                ctx.packageName,
                android.content.pm.PackageManager.PackageInfoFlags.of(0)
            )
        } else {
            @Suppress("DEPRECATION")
            ctx.packageManager.getPackageInfo(ctx.packageName, 0)
        }
        // minSdk = 29，longVersionCode（28+）恒可用，旧 versionCode 分支已删。
        val versionCode = packageInfo.longVersionCode.toInt()
        "${packageInfo.versionName}($versionCode)"
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }
}

