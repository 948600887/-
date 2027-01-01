package com.example.stockdiary.utils

import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.util.Log
import com.example.stockdiary.common.DateFormats
import java.io.File
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.Future
import kotlinx.coroutines.CancellationException

/**
 * 日志门面（2027-01-01 P3-3 拆分后）。
 *
 * 对外 API 与行为**零变化**（约 103 处调用方零修改）：level 判定、logcat 输出、
 * 格式化、脱敏入口、落盘/清空入口全部保留原签名。实现分两块同包 internal 委托：
 * - 落盘引擎（内存队列 / flush 调度 / 文件写入轮转裁剪清空）→ [LogFileWriter]；
 * - 凭证脱敏（凭据参数遮蔽 / 保尾截断）→ [LogScrubber]。
 * 本文件只保留：门面 API + 时间戳格式化（LogRecord / allocateTimestamps）+
 * 页面追踪 + VERBOSE 落盘开关 + skip 折叠 + 会话头。
 */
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

    fun init(context: Context, debug: Boolean = true) {
        appContext = context.applicationContext
        // 落盘引擎需要同一个 context 才能定位日志目录（拆分前它直接读本 object 的 appContext）
        LogFileWriter.attachContext(appContext!!)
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
     *
     * 拆分说明：取数在 [LogFileWriter.recentQueuedRecords]，渲染（时间戳 + render）留在门面。
     */
    internal fun recentQueuedLines(limit: Int): List<String> {
        val records = LogFileWriter.recentQueuedRecords(limit)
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
        if (isVerboseFile) LogFileWriter.enqueue("VERBOSE", tag, message, verbose = true)
    }

    fun d(message: String, tag: String = LOG_TAG) {
        if (isDebug) Log.d(tag, message)
        LogFileWriter.enqueue("DEBUG", tag, message)
    }

    fun i(message: String, tag: String = LOG_TAG) {
        if (isDebug) Log.i(tag, message)
        LogFileWriter.enqueue("INFO", tag, message)
    }

    fun w(message: String, tag: String = LOG_TAG) {
        if (isDebug) Log.w(tag, message)
        LogFileWriter.enqueue("WARN", tag, message)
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
        LogFileWriter.enqueue("WARN", tag, fullMessage)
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
            val shortDetail = LogScrubber.truncateKeepingTail(detail, SKIP_DETAIL_MAX_CHARS)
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
        // 写入锁外：LogFileWriter.enqueue 自己会加队锁，别把两把锁套在一起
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
        LogFileWriter.enqueue("ERROR", tag, fullMessage)
    }

    /**
     * 记录 API 请求 URL，已做**按 key 脱敏**与截断。
     */
    fun apiUrl(method: String, url: String, tag: String = "API") {
        val safeUrl = sanitizeForLog(url)
        d("$method $safeUrl", tag)
    }

    // ---------------------------------------------------------------------------
    // 脱敏入口（实现迁至 LogScrubber，签名与语义零变化）
    // ---------------------------------------------------------------------------

    /**
     * 通用脱敏：只抹凭据类参数的值、其余 query 原样保留，并做**保尾截断**。
     * 完整口径见 [LogScrubber.sanitizeForLog]（2027-01-01 P3-3 拆分去向）。
     */
    internal fun sanitizeForLog(message: String): String = LogScrubber.sanitizeForLog(message)

    /**
     * 只抹凭据参数、**不截断**的脱敏版（崩溃报告这类需要保留完整异常文案的场景）。
     * 完整口径见 [LogScrubber.sanitizeMessage]（2027-01-01 P3-3 拆分去向）。
     */
    internal fun sanitizeMessage(message: String): String = LogScrubber.sanitizeMessage(message)

    // ---------------------------------------------------------------------------
    // 落盘 / 文件管理入口（实现迁至 LogFileWriter，签名与语义零变化）
    // ---------------------------------------------------------------------------

    /**
     * 单份日志文件上限 8MB：超过即轮转，保证单个文件不会无限膨胀。
     * （阈值常量留在门面：LogDiagnostics / 单测引用 `AppLogger.MAX_FILE_BYTES`。）
     */
    internal const val MAX_FILE_BYTES = 8L * 1024 * 1024

    /** 保留份数：app.log + app.log.1/.2/.3，合计磁盘占用上限 32MB */
    internal const val KEEP_LOG_FILES = 4

    /** VERBOSE 独立通道的保留份数：app.verbose.log + .1，配额 8MB×2（2026-12-21）。 */
    internal const val KEEP_VERBOSE_FILES = 2

    /**
     * 单份文件的行数兜底（轮转时裁归档文件到最后 N 行）。
     * 2026-12-21 从 80_000 提到 200_000 的口径见 [LogFileWriter.trimToLastLines] 侧注释。
     */
    internal const val MAX_LOG_LINES = 200_000

    /**
     * [clearLog] 等待清理任务完成的超时（秒）。正常清空毫秒级，2 秒是留足余量；
     * 不无限等是因为调用方在界面线程上，writer 大批量写盘时无限等会直接 ANR。
     */
    internal const val CLEAR_LOG_TIMEOUT_SECONDS = 2L

    /** 写盘前检查活跃文件是否超出上限，超了就轮转（须在 LogFileWriter 的 fileLock 内；原实现随迁）。 */
    internal fun prepareLogFile(logFile: File, keepFiles: Int = KEEP_LOG_FILES) =
        LogFileWriter.prepareLogFile(logFile, keepFiles)

    /**
     * 轮转日志文件：`app.log` → `app.log.1`，其余依次后移，最旧的丢弃。
     * 纯磁盘操作（无需 Context，便于 JVM 单测）；实现见 [LogFileWriter.rotateLogFiles]。
     */
    internal fun rotateLogFiles(logFile: File, keepFiles: Int = KEEP_LOG_FILES): Boolean =
        LogFileWriter.rotateLogFiles(logFile, keepFiles)

    /** 从行序列里保留最后 [maxLines] 行（单遍滑动窗口）；实现见 [LogFileWriter.trimToLastLines]。 */
    internal fun trimToLastLines(lines: Sequence<String>, maxLines: Int): String =
        LogFileWriter.trimToLastLines(lines, maxLines)

    /** `index=0` 是活跃文件 `app.log`，`index=1..3` 是归档文件；实现见 [LogFileWriter.logFileAt]。 */
    internal fun logFileAt(dir: File, index: Int): File =
        LogFileWriter.logFileAt(dir, index)

    /** VERBOSE 通道：`index=0` 是 `app.verbose.log`，`index=1` 是它的归档；实现见 [LogFileWriter.verboseLogFileAt]。 */
    internal fun verboseLogFileAt(dir: File, index: Int): File =
        LogFileWriter.verboseLogFileAt(dir, index)

    /**
     * 磁盘上现有的全部日志文件，**新的在前**。
     * null/空列表语义（「读不到」≠「真的空」）见 [LogFileWriter.getLogFiles]，原样随迁。
     */
    fun getLogFiles(): List<File>? = LogFileWriter.getLogFiles()

    /** VERBOSE 通道的磁盘文件，新的在前；null 语义同 [getLogFiles]。 */
    fun getVerboseLogFiles(): List<File>? = LogFileWriter.getVerboseLogFiles()

    /** 当前活跃日志文件 `app.log`（目录不可用时 null）。 */
    fun getLogFile(): File? = LogFileWriter.getLogFileSafe()

    /**
     * 逐个删除 [files] 并如实汇报，**不中途 return**；实现与保守语义随迁
     * [LogFileWriter.deleteFiles]（LogDiagnostics 删崩溃报告也走这里）。
     */
    internal fun deleteFiles(files: List<File>): Boolean = LogFileWriter.deleteFiles(files)

    /**
     * 清空日志（活跃文件 + 全部轮转归档 + 内存待写队列）。
     *
     * @param timeoutSeconds 等待清理任务完成的秒数，默认 [CLEAR_LOG_TIMEOUT_SECONDS]
     * @return **true = 已确认清空**；**false = 没清完**（超时 / 被中断 / 有文件删不掉 /
     *         拿不到或列不出日志目录）。两种结果调用方必须区分——true 名副其实才能
     *         决定 reload，false 不等于永久失败（任务在单线程队列里迟早会执行）。
     *         详细口径见 [LogFileWriter.clearLogNow] / [LogFileWriter.clearLogAwaiting]。
     */
    fun clearLog(timeoutSeconds: Long = CLEAR_LOG_TIMEOUT_SECONDS): Boolean =
        clearLogAwaiting(LogFileWriter.clearLogAsync(), timeoutSeconds)

    /** 等待清理任务完成，超时只记日志、绝不抛给调用方；实现见 [LogFileWriter.clearLogAwaiting]。 */
    internal fun clearLogAwaiting(task: Future<Boolean>, timeoutSeconds: Long): Boolean =
        LogFileWriter.clearLogAwaiting(task, timeoutSeconds)

    /**
     * 同步强制落盘——崩溃路径专用。CAS 失败（对方正在写）时等它写完再补一次，
     * 等待上限 500ms；实现见 [LogFileWriter.forceFlush]。
     */
    fun forceFlush() {
        LogFileWriter.forceFlush()
    }

    /**
     * 复位进程内状态（**仅测试用**）。
     *
     * [init] 写的是 object 级的 [appContext]，用例之间不清就会串味：上一个用例把日志
     * 目录指到临时目录、用例结束又把目录删了，后续用例的 `clearLog` / `getLogFiles`
     * 看到的世界就全错（且错得静默）。AI_GUIDE §8 要求进程内 object 必须
     * `@Before`/`@After` 复位，这就是它的钩子。
     *
     * **内存队列也要一并清空**（2027-01-01 拆分后队列状态在 [LogFileWriter]，经
     * `LogFileWriter.resetForTesting` 复位）：只置 `appContext = null` 会让上一个用例
     * 入队却没写盘的行静默留在队列里，下一个用例 flush 时把它们写进自己的文件——
     * 断言条数/内容的用例会莫名飘红，而且红不红取决于用例的执行顺序。
     *
     * 命名与本仓库其余进程内 object 一致（`BinanceHostGate.resetForTesting`、
     * `PriceLineageRecorder.resetForTesting`、`StockDataManager.resetForTesting`）。
     */
    internal fun resetForTesting() {
        appContext = null
        // VERBOSE 落盘开关同样是 object 级状态：上一个用例改了不还原，下一个用例断言
        // 「v() 不落盘」就会飘红，而且红不红取决于执行顺序。
        // 复位到**出厂默认 = 开**（2026-12-21 起 release 也落盘）。
        isVerboseFile = true
        synchronized(skipFoldLock) {
            skipFoldReason = null
            skipFoldCount = 0
            skipFoldFirst = ""
            skipFoldLast = ""
        }
        // 落盘引擎侧：context / 丢弃计数 / 内存队列（原 resetForTesting 的复位范围，零增减）
        LogFileWriter.resetForTesting()
        // 版本标签缓存同样复位：用例换 mock context 时不应读到上一个用例的 PackageManager 结果。
        synchronized(versionLabelLock) {
            versionLabelResolved = false
            cachedVersionLabel = null
        }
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
}

private val versionLabelLock = Any()
@Volatile private var versionLabelResolved = false
@Volatile private var cachedVersionLabel: String? = null

/**
 * 读取 App 版本标签 "versionName(versionCode)"。
 *
 * 崩溃文件（`diagnostics/GlobalExceptionHandler` 的 buildCrashInfo）和诊断报告头部
 * （LogDiagnostics.environmentInfo）都要带它，统一走这一份，避免两处各自
 * 写一遍 PackageManager 取值逻辑——从前崩溃文件只记 versionCode，排查时
 * 看不到 versionName，反复来回问版本。取不到（或上下文为空）返回 null，
 * 由调用方决定兜底文案。
 *
 * 2027-01-02：进程内首次读取后缓存。Application.onCreate 里 AppLogger 会话头与
 * LogDiagnostics.environmentInfo 会连续取两次版本，而 PackageManager 跨进程调用在主线程
 * 上是可观的启动开销；版本名/版本码在进程生命周期内不会变，缓存不改变语义。
 */
internal fun readAppVersionLabel(context: Context?): String? {
    val ctx = context ?: return null
    if (versionLabelResolved) return cachedVersionLabel
    synchronized(versionLabelLock) {
        if (versionLabelResolved) return cachedVersionLabel
        val label = try {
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
        cachedVersionLabel = label
        versionLabelResolved = true
        return label
    }
}
