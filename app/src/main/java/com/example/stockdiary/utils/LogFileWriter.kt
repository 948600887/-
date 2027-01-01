package com.example.stockdiary.utils

import android.content.Context
import android.util.Log
import java.io.BufferedWriter
import java.io.File
import java.io.FileWriter
import java.io.IOException
import java.util.ArrayDeque
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException

/**
 * AppLogger 的**落盘引擎**（2027-01-01 P3-3 拆分，自 `utils/AppLogger.kt` 迁入）。
 *
 * 职责：内存队列（环形缓冲）+ 延迟 flush 调度 + 日志文件的写入 / 轮转 / 行数裁剪 /
 * 清空 / 删除。所有队列状态、两把锁（[queueLock] / [fileLock]、写盘线程与定时器
 * 都在这里），与拆分前全部住在 AppLogger object 里时完全同一套并发结构，行为零变化。
 *
 * 对外语义不变：`AppLogger` 仍是对外门面（约 103 处调用方零修改），原 public/internal
 * API 一一保留并委托到这里。文件名（`app.log` / `app.verbose.log`）、轮转规则
 * （8MB × 4/2 份、20 万行兜底）、格式（`[时间戳] [LEVEL/tag] message`）全部原样。
 *
 * 注意：落盘日志与 logcat 共用的 tag 仍是 `GoldVault`（与 `AppLogger.LOG_TAG`
 * 保持同一字面量；它是 AppLogger 的 private 常量，故此处按同值声明）。
 */
internal object LogFileWriter {

    /** 与 `AppLogger.LOG_TAG` 同值的 logcat tag（丢弃计数 WARN 也用它）。 */
    private const val LOG_TAG = "GoldVault"

    private var appContext: Context? = null

    /**
     * 由 `AppLogger.init` 注入 applicationContext。
     *
     * 与拆分前一致：不 init（或 [AppLogger.resetForTesting] 复位后）拿不到目录，
     * 所有落盘 / 枚举 / 清空路径都按「读不到」处理，不抛异常。
     */
    internal fun attachContext(context: Context) {
        appContext = context.applicationContext
    }

    // ---------------------------------------------------------------------------
    // 内存队列与 flush 调度
    // ---------------------------------------------------------------------------

    /**
     * 内存队列。
     *
     * 用 [ArrayDeque] + [queueLock] 而不是 ConcurrentLinkedQueue：失败回队需要
     * 「插回队首 + 保持顺序」，无锁队列没有 addFirst，靠 clear 重建会与并发 offer 竞争丢日志。
     * 锁内只有几十次内存操作、没有 IO，开销可忽略。
     */
    private val logQueue = ArrayDeque<AppLogger.LogRecord>()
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

    /** 延迟 flush 是否已排期（合并 [FLUSH_INTERVAL_MS] 窗口内的多次入队，避免每来一条日志就换一次线程） */
    private val flushScheduled = AtomicBoolean(false)

    /** 立即落盘是否已有任务在排队，避免队列高位期每条入队都往单线程执行器塞任务 */
    private val immediateFlushQueued = AtomicBoolean(false)

    /** 文件写入锁：后台 writer 与崩溃路径的 forceFlush / clearLog 必须串行，否则会写坏文件 */
    private val fileLock = Any()

    /**
     * 内存队列上限。
     *
     * 2027-01-02 诊断包：行情高峰 2 秒窗口内曾有 4 次队列溢出、共丢弃 26 行（2+12+10+2）。
     * 用户明确要求日志留全、不降级、不脱敏——1000 条上限在爆发期（一轮几百标的 ×
     * 多条日志）缓冲不够。提到 20000：每条几十~一百多字节，满队约几 MB，仍远低于
     * 触发 LMK 的内存水位，但足以扛住一次全量同步的峰值；同时把延迟窗口 2s 缩到
     * 500ms、并在队列到半满时立即异步落盘，让写盘在溢出前就跟上。
     * 仍保留「超上限丢最旧、保最新 + 补 `队列溢出丢弃 N 条` WARN」兜底（极端磁盘异常
     * 时不能无限吃内存），只是正常路径不应再触发。
     */
    internal const val MAX_QUEUE_SIZE = 20_000

    /** 延迟落盘间隔（2027-01-02 从 2000ms 缩短到 500ms，减少爆发期积压窗口）。 */
    internal const val FLUSH_INTERVAL_MS = 500L

    /** 队列半满即主动触发一次立即落盘，避免只在达到上限后才开始排空。 */
    internal const val QUEUE_HIGH_WATER_MARK = MAX_QUEUE_SIZE / 2

    /** 崩溃路径等待后台 flush 收尾的上限：够写完一两个批次，又不至于把闪退拖成 ANR */
    private const val FORCE_FLUSH_WAIT_MS = 500L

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

    /**
     * 入队一条待落盘日志（原 `AppLogger.queueLog`，签名与语义零变化）。
     *
     * ERROR 与爆队列立即落盘；其余走 2 秒延迟窗口（每条日志都排一次，合并成一次 flush）。
     */
    internal fun enqueue(level: String, tag: String, message: String, verbose: Boolean = false) {
        try {
            // 时间戳在构造 LogRecord 时取（毫秒）：交给写盘线程统一取会把整批压成同一时刻
            val record = AppLogger.LogRecord(level, tag, message, verbose = verbose)

            // 达到上限：丢弃最旧、保留最新（崩溃前后最新段最该保留），并立即落盘一次；
            // 队列到高位（半满）也立即落盘，正常爆发期在触及上限前就开始排空，不丢行。
            // 丢掉的条数累加，下一次 flush 补一条 WARN：**丢弃本身必须可见**，
            // 否则「日志里没有某行」与「那行被丢了」无从区分（2026-12-21）。
            val (reachedLimit, reachedHighWater) = synchronized(queueLock) {
                val full = logQueue.size >= MAX_QUEUE_SIZE
                if (full) {
                    logQueue.removeFirst()
                    droppedRecords.incrementAndGet()
                }
                logQueue.addLast(record)
                full to (logQueue.size >= QUEUE_HIGH_WATER_MARK)
            }

            // ERROR / 爆队列 / 达到高水位立即落盘；其余走 500ms 延迟窗口
            if (level == "ERROR" || reachedLimit || reachedHighWater) {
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
        if (!immediateFlushQueued.compareAndSet(false, true)) return
        try {
            logExecutor.execute {
                immediateFlushQueued.set(false)
                flushLogs()
            }
        } catch (e: Exception) {
            // 执行器被拒绝（极端情况）只丢这次落盘，不影响调用方
            immediateFlushQueued.set(false)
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
        val logsToWrite = ArrayList<AppLogger.LogRecord>()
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
                if (!appendRecords(mainRecords, logFileAt(dir, 0), AppLogger.KEEP_LOG_FILES)) {
                    requeue(mainRecords, 0)
                    failed = true
                } else {
                    // 主通道写成功才补「丢弃计数」那一行：写失败时先保留计数，下轮再说。
                    val dropped = droppedRecords.getAndSet(0)
                    if (dropped > 0) {
                        val notice = AppLogger.LogRecord(
                            level = "WARN",
                            tag = LOG_TAG,
                            message = "队列溢出丢弃 $dropped 条（保最新，旧行已被丢弃）"
                        )
                        if (!appendRecords(listOf(notice), logFileAt(dir, 0), AppLogger.KEEP_LOG_FILES)) {
                            // 补不上就把计数还回去，别让「丢了多少」凭空消失
                            droppedRecords.addAndGet(dropped)
                            failed = true
                        }
                    }
                }
                if (!appendRecords(verboseRecords, verboseLogFileAt(dir, 0), AppLogger.KEEP_VERBOSE_FILES)) {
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
    private fun appendRecords(records: List<AppLogger.LogRecord>, logFile: File, keepFiles: Int): Boolean {
        if (records.isEmpty()) return true
        prepareLogFile(logFile, keepFiles)
        return try {
            // 时间戳逐条取各自入队时刻（见 AppLogger.LogRecord）：同批 1000 行曾共用同一毫秒，
            // 同批内的先后与每步耗时全部失真。格式化仍在写盘线程做，不占调用方线程。
            val timestamps = AppLogger.allocateTimestamps(records)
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
    private fun requeue(logs: List<AppLogger.LogRecord>, written: Int) {
        val pending = logs.subList(written, logs.size)
        if (pending.isEmpty()) return
        synchronized(queueLock) {
            for (i in pending.indices.reversed()) {
                logQueue.addFirst(pending[i])
            }
            // 回队超限同样要「丢得可见」：与 enqueue 那条路径共用同一个计数。
            while (logQueue.size > MAX_QUEUE_SIZE) {
                logQueue.removeFirst()
                droppedRecords.incrementAndGet()
            }
        }
    }

    /** 内存队列里尚未落盘的最近 [limit] 条（原 `AppLogger.recentQueuedLines` 的取数半边；渲染仍留在门面）。 */
    internal fun recentQueuedRecords(limit: Int): List<AppLogger.LogRecord> {
        if (limit <= 0) return emptyList()
        return synchronized(queueLock) { logQueue.toList().takeLast(limit) }
    }

    /**
     * 同步强制落盘——崩溃路径专用（原 `AppLogger.forceFlush` 的实现体）。
     *
     * 与后台 writer 竞争时的正确处理：CAS 失败说明对方正在写，**等它写完再补一次**，
     * 而不是像从前那样直接 return。崩溃现场只有一次机会，最后几行丢了就永远没有。
     * 等待上限 [FORCE_FLUSH_WAIT_MS]：宁可少几行，也不能把闪退拖成 ANR。
     */
    internal fun forceFlush() {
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

    // ---------------------------------------------------------------------------
    // 日志文件：路径 / 轮转 / 裁剪
    // ---------------------------------------------------------------------------

    /** 活跃日志文件名（其余归档为 app.log.1 ... app.log.N） */
    private const val LOG_FILE_NAME = "app.log"

    /** VERBOSE 通道的活跃文件名（归档为 app.verbose.log.1）。 */
    private const val VERBOSE_LOG_FILE_NAME = "app.verbose.log"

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

    private fun trimLogFile(file: File, maxLines: Int = AppLogger.MAX_LOG_LINES, force: Boolean = false) {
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
     * 随后把归档的 `.1` 裁到最后 [AppLogger.MAX_LOG_LINES] 行（归档文件不再追加，裁一次即可）。
     * 轮转失败（例如文件被占用无法 rename）时就地裁剪活跃文件，保证不会无限增长。
     */
    internal fun prepareLogFile(logFile: File, keepFiles: Int = AppLogger.KEEP_LOG_FILES) {
        if (logFile.length() < AppLogger.MAX_FILE_BYTES) return
        if (rotateLogFiles(logFile, keepFiles)) return
        // 退化路径：轮转失败时就地保留尾部行数，至少不至于涨到磁盘满
        trimLogFile(logFile, AppLogger.MAX_LOG_LINES, force = true)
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
    internal fun rotateLogFiles(logFile: File, keepFiles: Int = AppLogger.KEEP_LOG_FILES): Boolean {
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
            val over = file.useLines { lines -> lines.take(AppLogger.MAX_LOG_LINES + 1).count() > AppLogger.MAX_LOG_LINES }
            if (!over) return
            val kept = file.useLines { trimToLastLines(it, AppLogger.MAX_LOG_LINES) }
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

    // ---------------------------------------------------------------------------
    // 日志文件：枚举 / 目录 / 删除 / 清空
    // ---------------------------------------------------------------------------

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
    internal fun getLogFiles(): List<File>? {
        val dir = getLogDirSafe() ?: return null
        // 一次目录枚举就能区分「列不出」与「确实没有」；逐份 exists() 只会得到 false，
        // 与「读不到」不可区分——那正是这条 bug 的成因。
        val present = dir.list()?.toSet() ?: return null
        return (0 until AppLogger.KEEP_LOG_FILES)
            .map { logFileAt(dir, it) }
            .filter { it.name in present }
    }

    /**
     * VERBOSE 通道的磁盘文件，**新的在前**（`app.verbose.log` → `.1`）。
     *
     * 与 [getLogFiles] 同一套 null 语义：null = 读不到目录，空列表 = 确实没有。
     * 诊断导出要把两份通道都带上——只导 app.log 会丢掉「逐请求 / 逐标的」那半边事实。
     */
    internal fun getVerboseLogFiles(): List<File>? {
        val dir = getLogDirSafe() ?: return null
        val present = dir.list()?.toSet() ?: return null
        return (0 until AppLogger.KEEP_VERBOSE_FILES)
            .map { verboseLogFileAt(dir, it) }
            .filter { it.name in present }
    }

    internal fun getLogFileSafe(): File? {
        val dir = getLogDirSafe() ?: return null
        return logFileAt(dir, 0)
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

    /**
     * 逐个删除 [files] 并如实汇报，**不中途 return**——一份删不掉也要把余下的删完。
     *
     * 通用「删一堆文件」动作，目前两个调用点：[clearLogNow] 删日志、
     * `LogDiagnostics.deleteCrashReports` 删崩溃报告（故不叫 deleteLogFiles）。
     *
     * @return true = **全部**删掉。任一 `delete()` 返回 false（被占用 / 只读 / 已被别人
     *         先删掉）或抛异常都记 false。从前这里丢弃了 `delete()` 的返回值，
     *         删失败时 Future 仍正常完成 → `AppLogger.clearLog` 返 true → UI 走 reload →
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
     * 提交清空任务到写盘线程（原 `AppLogger.clearLog` 的 submit 半边；
     * 等待与透传语义在 `AppLogger.clearLogAwaiting`，仍由门面持有）。
     */
    internal fun clearLogAsync(): Future<Boolean> =
        logExecutor.submit(Callable { clearLogNow() })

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
     * 避免「flush 的 append」与「这里 writeText("")」交错覆盖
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
     * 复位落盘引擎的进程内状态（**仅测试用**，由 `AppLogger.resetForTesting` 调用）。
     *
     * 清掉：注入的 context、丢弃计数、内存队列。与拆分前 AppLogger.resetForTesting
     * 的复位范围完全一致（那里原来就同时复位这两块 object 级状态）。
     */
    internal fun resetForTesting() {
        appContext = null
        droppedRecords.set(0)
        synchronized(queueLock) { logQueue.clear() }
    }
}
