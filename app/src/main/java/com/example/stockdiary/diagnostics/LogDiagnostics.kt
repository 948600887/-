package com.example.stockdiary.diagnostics

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.core.content.FileProvider
import com.example.stockdiary.data.export.DataExporter
import com.example.stockdiary.data.export.dedupedFileName
import com.example.stockdiary.data.export.diagnosticsFileName
import com.example.stockdiary.data.export.fileNameStamp
import com.example.stockdiary.data.export.writeAtomically
import com.example.stockdiary.data.price.PriceCacheManager
import com.example.stockdiary.network.BinanceHostGate
import com.example.stockdiary.data.sync.AssetSyncManager
import com.example.stockdiary.data.price.ExchangeRateManager
import com.example.stockdiary.data.price.DataSourceHealthChecker
import com.example.stockdiary.utils.AppLogger
import com.example.stockdiary.utils.readAppVersionLabel
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.time.ZoneId
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.CancellationException

/**
 * 把「崩溃报告 + 运行日志」从手机里取出来的能力。
 *
 * ## 为什么必须有这个
 *
 * 日志写在 `getExternalFilesDir()` 下：
 *
 * ```
 * Android/data/com.example.stockdiary/files/GoldVault/app.log
 * Android/data/com.example.stockdiary/files/crash_reports/crash_<ts>_<ms>[_n].log
 * ```
 *
 * 而**从 Android 11（API 30）起 `Android/data` 对用户不可见**：系统文件管理器进不去，
 * 第三方文件管理器进不去，USB 传文件时也不显示。于是「导出一份 app.log 给我」
 * 是一句用户根本执行不了的话——他不是没找到，是根本看不见。
 *
 * 但 App 自己读写这个目录是**完全正常**的。所以正确的做法不是教用户挖文件，
 * 而是 App 自己把内容读出来、显示出来、并通过系统分享送出去（微信/邮件/蓝牙都行）。
 *
 * ## 文本拼装刻意做成纯函数
 *
 * [composeReport] 不碰 Context、不碰文件，输入输出都是字符串，
 * 因此可以直接 JVM 单测——见 `LogDiagnosticsTest`。
 * 涉及磁盘的部分（[collect] / [export] / [clear]）保持薄，只做搬运。
 */
object LogDiagnostics {

    /**
     * 界面上一次最多显示多少行 app.log。
     *
     * 日志按轮转保留 4 份、单份 8MB，全塞进一个 `Text` 会明显卡顿；默认展示最近 5000 行
     * （约覆盖近几轮同步），再配合级别/关键词/轮次过滤定位。分享出去的是多份全文
     * （合计不超过 [EXPORT_MAX_BYTES]，整个导出文件不超过 [EXPORT_HARD_LIMIT_BYTES]）。
     */
    const val DISPLAY_TAIL_LINES = 5000

    /**
     * **文本导出文件的硬上限 24MB**（zip 诊断包不受此限，始终是完整日志出口）。
     *
     * 旧上限 10MB 在实际使用中把 14.5MB 旧日志直接截掉了，用户拿到报告时看不到历史轮次；
     * 提到 24MB 后 4×8MB 轮转日志的绝大多数场景都能完整带走，仍留出内存安全余量：
     * 一次读进内存再拼成字符串会在低端机上触发 OOM（读 + 拼接是两份），所以文本出口
     * 仍需截断；完整无省略的日志（含 app.verbose.log*）走流式写盘的 zip 诊断包。
     * 截断口径按「用户拿到的那个文本文件」算，报告头里还有设备状态、排障摘要、崩溃报告。
     */
    private const val EXPORT_HARD_LIMIT_BYTES = 24L * 1024 * 1024

    /**
     * 留给报告头部（环境信息 / 排障摘要 / 设备状态快照 / 崩溃报告）的余量 512KB。
     *
     * 头部不是常量大小：崩溃报告最多带 [MAX_CRASH_REPORTS] 份完整堆栈（每份通常几十 KB），
     * 排障摘要是对日志的二次解析（几十行）。512KB 是按「5 份 × 上百 KB」留的宽松余量。
     *
     * **已知局限**：如果 5 份崩溃报告的合计真的超过 512KB（异常堆栈记录了大量局部变量/
     * 超长 cause 链），导出文件仍可能略超 24MB。不为这个极端情形去截断堆栈——
     * 给排查者少一行都可能是少一条线索（见 [composeReport] 的硬性要求 1）。
     */
    private const val REPORT_HEADER_RESERVE_BYTES = 512L * 1024

    /**
     * 日志部分（轮转后的多份 app.log）的字节预算 = 硬上限 − 头部预留，即 **23.5MB**。
     *
     * 超预算时只导**最新的部分**，并在报告里明确写出省略了多少，绝不静默丢历史：
     * 静默截断会让「崩溃前那几行」看起来像真的没有。
     *
     * 注意提示文案不要拿本值做整数除法（23.5MB → 显示成「23MB」，与用户认知的 24MB 不符），
     * 用户看到的应是 [EXPORT_HARD_LIMIT_BYTES]。
     */
    const val EXPORT_MAX_BYTES = EXPORT_HARD_LIMIT_BYTES - REPORT_HEADER_RESERVE_BYTES

    /** 一份日志文件的内容，[omittedBytes] 为该文件因日志预算 [EXPORT_MAX_BYTES] 被截掉的字节数 */
    data class LogFile(
        val name: String,
        val content: String,
        val omittedBytes: Long = 0L
    )

    /**
     * 单份崩溃报告在**界面**上保留的堆栈行数。
     *
     * 一份完整堆栈几十 KB、几百~几千行，5 份全塞进 LazyColumn 会拖慢渲染；
     * 界面上只留尾部若干行并标注「分享的是完整版」，完整堆栈始终通过分享出口流出。
     */
    const val DISPLAY_CRASH_STACK_LINES = 300

    /**
     * 分享时带几份崩溃报告。
     *
     * 只带最近几份：一份完整堆栈就有几十 KB，50 份（[GlobalExceptionHandler] 的上限）
     * 拼起来会超过很多分享渠道的附件上限，而大多数时候只需要最近那一次。
     */
    const val MAX_CRASH_REPORTS = 5

    /** 一次收集到的全部日志内容 */
    data class Report(
        /** 崩溃报告（文件名 → 内容），**新的在前** */
        val crashes: List<Pair<String, String>>,
        /** app.log 全文。文件不存在时为 null（不是空字符串——两者含义不同） */
        val appLog: String?,
        /** app.log 的磁盘路径，给用户看；拿不到则 null */
        val appLogPath: String?,
        /** 磁盘上一共有几份崩溃报告（界面显示可能只列了最近几份） */
        val crashFileCount: Int,
        /**
         * 设备状态快照（数据源健康度 / 汇率 / 价格缓存 / 最近一轮同步汇总）。
         * 空串 = 没采集到，头部不显示该段。默认空串保既有调用方与单测不变。
         */
        val deviceState: String = "",
        /**
         * 轮转后的全部日志文件，**新的在前**；每份内容已按 [EXPORT_MAX_BYTES] 总预算裁剪。
         * 空 = 只有旧字段 [appLog]（兼容旧调用方与单测）。
         */
        val logFiles: List<LogFile> = emptyList(),
        /** 因 [EXPORT_MAX_BYTES] 预算被省略的总字节数；0 = 没有截断 */
        val omittedLogBytes: Long = 0L,
        /**
         * 磁盘上 VERBOSE 通道（`app.verbose.log*`）的文件份数。
         *
         * **文本导出刻意不含它的正文**：文本导出承诺「整份 ≤24MB」，
         * 再塞一份 8MB 高频流水就必然超限；完整流水走 zip 诊断包
         * （[exportZip]），报告头部写明这一点，避免用户以为「VERBOSE 没在记」。
         */
        val verboseLogFileCount: Int = 0,
        /**
         * 磁盘上 `app.verbose.log*` 的合计字节数。
         *
         * 文本导出不含这些正文，报告头需要如实写出「省略了多少字节」；
         * 只做文件长度求和，不读正文（低端机内存峰值与文本导出无关）。
         */
        val verboseLogBytes: Long = 0L
    )

    /**
     * 一行环境信息：App 版本 + 机型 + 系统。
     *
     * 诊断报告头部没有它，排障时连用户装的是哪个版本、什么机型系统都不知道，
     * 第一步就卡住（从前报告里只有生成时间和行数）。版本读取方式与
     * [GlobalExceptionHandler] 的 getAppVersion 一致（PackageManager，
     * 不用 BuildConfig——AGP 8 起不保证生成 VERSION_NAME）。
     *
     * 碰 Context / Build，**不能进 [composeReport]**（那个要保纯给单测用），
     * 由调用方取好转交。
     */
    fun environmentInfo(context: Context): String {
        // 复用 utils 包的 readAppVersionLabel：崩溃文件与诊断报告头部
        // 同源，避免两处各自写一遍 PackageManager 取值逻辑。
        val version = try {
            readAppVersionLabel(context) ?: "Unknown"
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            "Unknown"
        }
        return "金库 $version · ${Build.BRAND} ${Build.MODEL} · Android ${Build.VERSION.RELEASE}(API ${Build.VERSION.SDK_INT})"
    }

    /**
     * 把日志从磁盘读出来。**会做文件 IO，必须在 Dispatchers.IO 上调用。**
     */
    fun collect(context: Context): Report {
        // 2027-01-02 诊断包：报告头 verbose 字节数（2357700）比 zip 实际条目（2357863）少 163，
        // 因为生成头时队里还有未落盘记录、随后 zip 打包前才 flush。先强制落盘再取长度/读正文。
        // 准一致：flush 后采样，采样到打包之间新落盘的日志不保证纳入（不对齐到零偏差，
        // 只保证同一来源同一时刻，不引入新的时序假设）。
        AppLogger.forceFlush()
        // crashReportsDir 在外部存储不可用时返 null：此时「读不到崩溃报告」，
        // 与「真的没有崩溃报告」是两件事，但报告里都只能如实呈现为空列表
        val crashFiles = (GlobalExceptionHandler.crashReportsDir(context)
            ?.let { dir -> dir.listFiles()?.toList() } ?: emptyList<File>())
            // 文件名是 crash_<定长秒级时间戳>_<定长 3 位毫秒>[_序号].log：两段都定长，
            // 不同毫秒之间字典序严格等于时间序；同一毫秒的第 2 份是 crash_x_123_2.log，
            // 它在 crash_x_123 之后（'.'(0x2E) < '_'(0x5F)），倒序取到的仍是更新的那份。
            // 所以这里按文件名倒序取最近几份仍然成立。
            .sortedByDescending { it.name }

        val crashes = crashFiles.take(MAX_CRASH_REPORTS).mapNotNull { file ->
            runCatching { file.name to file.readText() }.getOrNull()
        }

        val (logFiles, omittedBytes) = collectLogFiles()
        // 只取份数与文件长度，不读正文：文本导出不背高频流水（见 Report.verboseLogFileCount）
        val verboseFiles = AppLogger.getVerboseLogFiles().orEmpty()

        return Report(
            crashes = crashes,
            appLog = logFiles.firstOrNull()?.content,
            appLogPath = AppLogger.getLogFiles()?.firstOrNull()?.absolutePath,
            crashFileCount = crashFiles.size,
            deviceState = collectDeviceState(context),
            logFiles = logFiles,
            omittedLogBytes = omittedBytes,
            verboseLogFileCount = verboseFiles.size,
            verboseLogBytes = verboseFiles.sumOf { runCatching { it.length() }.getOrDefault(0L) }
        )
    }

    /**
     * 读轮转后的全部日志，**新的在前**，总字节数不超过 [EXPORT_MAX_BYTES]。
     *
     * 超限时对边界文件只读尾部，并把被截掉的字节数带回去（报告里必须写明省略量，
     * 静默截断会让人误以为日志真的只有这些）。读文件有 IO，调用方在 IO 线程。
     *
     * @param files 轮转后的日志文件（新的在前）。默认取 [AppLogger.getLogFiles]，
     *        只为让 JVM 单测能拿临时文件验证「总字节不超预算」——那个预算算错
     *        （或文案把 9.5MB 显示成 9MB）是**用户可见**的错，不能只靠肉眼看常量。
     *        生产路径不传它，行为与从前一致。
     */
    internal fun collectLogFiles(files: List<File>? = AppLogger.getLogFiles()): Pair<List<LogFile>, Long> {
        // 这里只**读出来给用户看/分享**，不参与任何「是否已清空」的判定，所以 null
        // （外部存储不可用 / 列不出）退化成空列表是可接受的降级：报告里什么都读不到时
        // 只能如实呈现为空，同 [collect] 里崩溃报告那侧的处理。判定清空必须在
        // deleteCrashReports / clearLogNow 里显式区分 null 与空集合。
        val logFiles = files ?: emptyList()
        var budget = EXPORT_MAX_BYTES
        var omitted = 0L
        val result = ArrayList<LogFile>(logFiles.size)
        for (file in logFiles) {
            val length = runCatching { file.length() }.getOrDefault(0L)
            if (length <= 0L) continue
            if (budget <= 0L) {
                omitted += length
                continue
            }
            if (length <= budget) {
                val text = runCatching { file.readText() }.getOrNull() ?: continue
                result += LogFile(file.name, text)
                budget -= length
            } else {
                // 只读尾部 budget 字节：低端机上避免把 32MB 全读进内存再拼字符串
                val text = runCatching { readTailBytes(file, budget) }.getOrNull() ?: continue
                result += LogFile(file.name, text, omittedBytes = length - budget)
                omitted += length - budget
                budget = 0L
            }
        }
        return result to omitted
    }

    /** 读取文件尾部至多 [maxBytes] 字节（可能从半行开始，属刻意的「最新优先」） */
    private fun readTailBytes(file: File, maxBytes: Long): String {
        java.io.RandomAccessFile(file, "r").use { raf ->
            val skip = (raf.length() - maxBytes).coerceAtLeast(0L)
            raf.seek(skip)
            return raf.readUTF8(maxBytes)
        }
    }

    private fun java.io.RandomAccessFile.readUTF8(maxBytes: Long): String {
        val size = minOf(maxBytes, length() - filePointer).toInt().coerceAtLeast(0)
        val buffer = ByteArray(size)
        readFully(buffer)
        return String(buffer, Charsets.UTF_8)
    }

    /**
     * 采集一份设备状态快照，拼进诊断报告头部。
     *
     * 为什么放在报告里而不是只在线程日志里：用户分享一份报告过来，第一秒就能看到
     * 「哪个数据源是坏的、币安主机是否暂不可达（地区封锁/连不上）、汇率多久没刷新、
     * 价格缓存还有多少、最近一轮同步成了多少」——这几个问题覆盖了绝大多数"数据不对"
     * 的排查起点，不必先去几百行日志里 grep。币安那一行尤其关键：虚拟货币全空、全是
     * 跳过(币安熔断)时，它是「这用户被地区封锁了」的第一答案。
     *
     * 全部读进程内内存态（熔断器相位 / 汇率表 / 价格缓存 / 最近一轮汇总），
     * 不碰数据库不碰网络；[collect] 本就在 IO 线程上，成本可忽略。
     * **任何一项取不到都只跳过该项**，绝不因此让整份报告失败——快照是增强，不是关键路径。
     */
    private fun collectDeviceState(context: Context): String {
        val lines = mutableListOf<String>()

        runCatching {
            val status = com.example.stockdiary.data.price.StockDataManager.getInstance(context)
                .getDataSourceStatus()
            if (status.isNotEmpty()) {
                lines += "数据源: " + status.joinToString(" · ") { (name, ok) ->
                    "$name=${if (ok) "正常" else "熔断中"}"
                }
            }
        }

        // 币安主机级熔断状态：地区封锁 / 连不上的用户，这一行是「虚拟货币为啥全空」的第一答案。
        runCatching {
            lines += "币安主机: ${BinanceHostGate.statusText()}"
        }

        runCatching {
            val at = ExchangeRateManager.getLastRefreshTimeMillis()
            val atText = if (at > 0L) {
                java.time.Instant.ofEpochMilli(at)
                    .atZone(java.time.ZoneId.systemDefault())
                    .toLocalDateTime().toString().replace('T', ' ')
            } else {
                "从未刷新（用静态默认值）"
            }
            lines += "汇率: USD=${ExchangeRateManager.getRate("USD")} · 上次刷新=$atText"
        }

        runCatching {
            val stats = PriceCacheManager.getCacheStats()
            lines += "价格缓存: 共${stats.totalCount}条 / 有效${stats.validCount}条"
        }

        runCatching {
            // null 时补一行说明，而不是让整行静默消失：新装的包 / 刚重启还没跑过同步时，
            // 排查者看到「少了这一行」会以为是采集失败，其实只是本进程还没有这个内存态。
            lines += AssetSyncManager.lastRoundSummaryForDiagnostics()
                ?: "最近一轮同步: 本进程尚无同步记录（新启动或尚未刷新）"
        }

        // 最近一次体检的结论：用户说「数据源坏了」时，这一行能直接对上是他侧的封锁还是全局故障
        runCatching {
            lines += "健康检查(最近一次): " + (DataSourceHealthChecker.lastHealthSummaryForDiagnostics()
                ?: "本进程尚无体检记录（新启动或尚未体检）")
        }

        return lines.joinToString("\n")
    }

    /**
     * 拼出给人看的报告全文（**纯函数**，不碰磁盘）。
     *
     * 三条硬性要求，都是被现实教出来的：
     *
     * 1. **崩溃报告必须排在 app.log 前面**——用户打开它的目的九成是看崩溃，
     *    让他在几百行日志里翻找是纯粹的浪费。
     * 2. **app.log 只留尾部**，并且要**明确写出丢了多少行**。
     *    静默截断会让「崩溃前那几行」看起来像是真的没有。
     * 3. **什么都没有时不能给一个空页面**，要说清楚为什么没有——
     *    否则用户只会觉得这个功能也是坏的。
     *
     * @param envInfo 环境信息（版本/机型/系统），由调用方经 [environmentInfo] 取好转交；
     *   空串则头部不显示该行（纯函数不碰 BuildConfig/Build，这是保可测性的代价）
     * @param tailLines app.log 保留的行数；传 [Int.MAX_VALUE] 就是不截断（分享用）
     * @param crashMaxLines 单份崩溃报告在**界面**上保留的堆栈行数；
     *   传 [Int.MAX_VALUE] 就是不截断（分享用）。界面传一个较小值避免长堆栈
     *   拖垮 LazyColumn 渲染，分享出口始终传 [Int.MAX_VALUE] 保证完整。
     */
    internal fun composeReport(
        report: Report,
        envInfo: String = "",
        tailLines: Int = DISPLAY_TAIL_LINES,
        crashMaxLines: Int = Int.MAX_VALUE
    ): String {
        // 组件化拼装而不是一大段字符串模板：三段的存在与否相互独立，
        // 写成模板要处理 8 种组合，实际只有 3 段
        return buildList {
            add(headerOf(report, envInfo))
            crashesSectionOf(report, crashMaxLines)?.let { add(it) }
            add(appLogSectionOf(report, tailLines))
        }.joinToString("\n\n")
    }

    private fun headerOf(report: Report, envInfo: String): String = buildString {
        appendLine("=== 金库诊断报告 ===")
        appendLine("生成时间: ${java.time.LocalDateTime.now()}")
        // 环境信息：排障时第一件要确认的事就是「这是什么版本、什么机型」——
        // 从前报告里没有，每次都要来回问，现在报告自己说
        if (envInfo.isNotBlank()) appendLine("环境: $envInfo")
        appendLine("崩溃报告: ${report.crashFileCount} 份" + if (report.crashFileCount > 0) "（下面列出最近 ${report.crashes.size} 份）" else "")
        val files = report.logFiles.ifEmpty { report.appLog?.let { listOf(LogFile("app.log", it)) } ?: emptyList() }
        appendLine(
            "运行日志: " + if (files.isEmpty()) "无"
            else "${files.size} 份（新的在前），共 ${files.sumOf { it.content.lineCount }} 行"
        )
        val hardLimitMb = EXPORT_HARD_LIMIT_BYTES / 1024 / 1024
        if (report.omittedLogBytes > 0) {
            // 必须引用**硬上限**（24MB）而不是日志预算（23.5MB）：后者做整数除法会显示成
            // 「23MB」，与用户认知的 24MB 不符，看起来像又少给了 1MB
            appendLine(
                "注意: 超过 ${hardLimitMb}MB 文本导出上限，" +
                    "已省略更旧内容 ${report.omittedLogBytes} 字节"
            )
        }
        report.appLogPath?.let { appendLine("日志路径: $it") }
        // 两种出口的完整性必须写在头里：文本导出有 24MB 上限且不含 VERBOSE 正文；
        // zip 诊断包流式打包全部 app.log* 与 app.verbose.log* 全文、省略 0 字节。
        // 不写清楚的话，用户以为「旧日志/VERBOSE 根本没记」——那正是这次要解决的问题。
        val textOmitted = report.omittedLogBytes + report.verboseLogBytes
        appendLine(
            "详细流水: ${report.verboseLogFileCount} 份 app.verbose.log" +
                if (report.verboseLogFileCount > 0) "（共 ${report.verboseLogBytes} 字节）"
                else "（未记录；设置页可打开「记录完整日志」）"
        )
        appendLine(
            "日志出口: 文本导出（≤${hardLimitMb}MB）省略 ${textOmitted} 字节" +
                "（app.log ${report.omittedLogBytes} 字节 + app.verbose.log ${report.verboseLogBytes} 字节）；" +
                "zip 诊断包含全部 app.log* 与 app.verbose.log* 全文，省略 0 字节"
        )
        // 排障摘要放在设备状态快照之前：第一屏就给出「最近一轮发生了什么」，不必再从
        // 几 MB 日志里 grep + 手工算分类计数。界面展示与分享出口都走 composeReport，自动生效。
        val triageLog = report.logFiles.joinToString("\n") { it.content }
            .ifEmpty { report.appLog.orEmpty() }
        if (triageLog.isNotBlank()) {
            appendLine(buildTriageSummary(triageLog))
            appendLine()
        }
        // 设备状态快照：排障第一秒就能看到「哪个源坏了、汇率多久没刷、最近一轮成了多少」，
        // 不必先去几百行日志里 grep（见 [collectDeviceState]）
        if (report.deviceState.isNotBlank()) {
            appendLine("--- 设备状态快照 ---")
            appendLine(report.deviceState)
        }
    }

    private fun crashesSectionOf(report: Report, crashMaxLines: Int = Int.MAX_VALUE): String? {
        if (report.crashes.isEmpty()) return null
        return buildString {
            appendLine("--- 崩溃报告（新的在前）---")
            report.crashes.forEach { (name, content) ->
                appendLine()
                appendLine("########## $name ##########")
                append(truncateCrashForDisplay(content, crashMaxLines))
                appendLine()
            }
        }.trimEnd()
    }

    /**
     * 在**界面**上展示的单份崩溃报告：保留头部元数据（版本/机型/异常类，定位必看），
     * 只截断后面的堆栈为尾部 [crashMaxLines] 行，并明确标注「分享的是完整版」。
     *
     * 不截断（[crashMaxLines] = [Int.MAX_VALUE]）则原样返回——分享出口走这条路径。
     */
    private fun truncateCrashForDisplay(content: String, crashMaxLines: Int): String {
        if (crashMaxLines >= Int.MAX_VALUE) return content.trimEnd()
        val lines = content.split('\n')
        val sepIdx = lines.indexOfFirst { it.trim().startsWith("Stack Trace:") }
        // 没有 "Stack Trace:" 分隔（或本身就短）：原样返回，不做破坏性截断
        if (sepIdx < 0 || lines.size <= crashMaxLines) return content.trimEnd()

        val header = lines.take(sepIdx + 1) // 含 "Stack Trace:" 行
        val stack = lines.drop(sepIdx + 1).joinToString("\n")
        val (keptStack, dropped) = tail(stack, crashMaxLines)
        return buildString {
            append(header.joinToString("\n"))
            append('\n')
            append(keptStack.trimEnd())
            append("\n\n... 此崩溃报告的堆栈在界面上仅显示最后 $crashMaxLines 行（共省略 $dropped 行）；点「分享」出去的是完整堆栈 ...")
        }
    }

    private fun appLogSectionOf(report: Report, tailLines: Int): String = buildString {
        appendLine("--- 运行日志 ---")
        val files = report.logFiles.ifEmpty {
            report.appLog?.let { listOf(LogFile("app.log", it)) } ?: emptyList()
        }
        if (files.isEmpty()) {
            appendLine("（app.log 不存在）")
            appendLine()
            appendLine("可能的原因：")
            appendLine("1. 本次启动还没写够一批日志（AppLogger 每 2 秒 flush 一次，ERROR 级立即 flush）")
            appendLine("2. 上次崩溃后进程被立刻杀死，守护线程没来得及落盘")
            return@buildString
        }
        files.forEach { file ->
            appendLine()
            appendLine("########## ${file.name} ##########")
            if (file.omittedBytes > 0) {
                appendLine("（该文件超过导出上限，仅保留最新部分，省略 ${file.omittedBytes} 字节）")
            }
            val total = file.content.lineCount
            if (file.content.isBlank()) {
                appendLine("（该文件是空的）")
                return@forEach
            }
            val (shown, dropped) = tail(file.content, tailLines)
            if (dropped > 0) {
                appendLine(
                    "（全文 $total 行，这里只显示最后 $tailLines 行，前面 $dropped 行已省略；" +
                        "分享出去的是未按行截断的内容，但仍受 ${EXPORT_HARD_LIMIT_BYTES / 1024 / 1024}MB 文本上限；" +
                        "完整无省略日志请用「分享诊断包(zip)」）"
                )
            }
            append(shown.trimEnd())
            appendLine()
        }
    }

    /**
     * 一轮同步在日志里留下的痕迹。
     *
     * [lines] 该轮相关行数；[failures]/[skips] 其中「失败/跳过」行数。
     * 诊断界面先给出索引，用户点某一轮再过滤，比在几千行里翻找快得多。
     */
    data class RoundIndexEntry(
        val roundId: Int,
        val lines: Int,
        val failures: Int,
        val skips: Int
    )

    /**
     * 从日志文本构建轮次索引（**纯函数**）。按轮次号升序。
     *
     * 只认统一前缀 `[轮次#N]`；非同步路径的 `#0` 同样列出，便于确认「前台查价也在刷日志」。
     */
    fun buildRoundIndex(logText: String): List<RoundIndexEntry> {
        val counts = sortedMapOf<Int, IntArray>()
        logText.lineSequence().forEach { line ->
            val id = ROUND_ID_REGEX.find(line)?.groupValues?.get(1)?.toIntOrNull() ?: return@forEach
            val c = counts.getOrPut(id) { intArrayOf(0, 0, 0) }
            c[0]++
            if (line.contains("] 失败:")) c[1]++
            if (line.contains("] 跳过:")) c[2]++
        }
        return counts.map { (id, c) -> RoundIndexEntry(id, c[0], c[1], c[2]) }
    }

    /**
     * 诊断界面一次渲染要用到的两份派生数据：拼好的原始日志 + 基于它的轮次索引。
     *
     * 为什么要单独抽这一步（而不是在 Composable 里 `remember { ... }`）：
     * 两个步骤都是 O(字节数) 的活 —— `joinToString` 要复制最多 [EXPORT_MAX_BYTES]（9.5MB）
     * 的文本，[buildRoundIndex] 还要逐行跑正则。放在组合期（主线程）就是每次重组都重扫
     * 一遍，切个级别 chip 都会掉帧。抽成纯函数后，界面在 `Dispatchers.IO` 里调一次、
     * 结果存进 `mutableStateOf`，组合期只读状态。
     *
     * 两步**共用同一份文本**是刻意的：索引必须描述界面上显示的那份日志，
     * 否则「点某一轮过滤」会给出与索引不符的结果（见 `LogDiagnosticsTest` 的
     * `buildViewerSource_` 用例：多份轮转文件的同一轮次被合并计数）。
     *
     * @param report 为 null（还没加载完）时返回空文本与空索引，绝不返回 null 让界面判空
     */
    fun buildViewerSource(report: Report?): ViewerSource {
        if (report == null) return ViewerSource(rawLog = "", roundIndex = emptyList())
        val rawLog = if (report.logFiles.isNotEmpty()) {
            report.logFiles.joinToString("\n") { it.content }
        } else {
            report.appLog.orEmpty()
        }
        return ViewerSource(rawLog = rawLog, roundIndex = buildRoundIndex(rawLog))
    }

    /**
     * [buildViewerSource] 的产出。
     *
     * @param rawLog 多份轮转文件拼成的原始日志（没有轮转文件时退化成 [Report.appLog]）
     * @param roundIndex 基于 [rawLog] 算出的轮次索引，供界面「按轮次过滤」
     */
    data class ViewerSource(
        val rawLog: String,
        val roundIndex: List<RoundIndexEntry>
    )

    /**
     * 按级别 / 关键词 / 轮次过滤日志行（**纯函数**）。
     *
     * @param levels 级别集合（VERBOSE/DEBUG/INFO/WARN/ERROR/API/DB）；空集合 = 不按级别过滤
     * @param keyword 关键词（忽略大小写，子串匹配）；null/空白 = 不过滤
     * @param roundId 只看某一轮；null = 全部
     * @param maxLines 过滤后仍最多显示多少行（保留尾部，保最新）
     */
    fun filterLog(
        text: String,
        levels: Set<String> = emptySet(),
        keyword: String? = null,
        roundId: Int? = null,
        maxLines: Int = DISPLAY_TAIL_LINES
    ): List<String> {
        val kw = keyword?.trim()?.takeIf { it.isNotEmpty() }
        val filtered = text.lineSequence().filter { line ->
            (levels.isEmpty() || levels.any { lv -> line.contains("[$lv/") }) &&
                (kw == null || line.contains(kw, ignoreCase = true)) &&
                (roundId == null ||
                    ROUND_ID_REGEX.find(line)?.groupValues?.get(1)?.toIntOrNull() == roundId)
        }.toList()
        return if (maxLines <= 0 || filtered.size <= maxLines) filtered else filtered.takeLast(maxLines)
    }

    private val ROUND_ID_REGEX = Regex("\\[轮次#(\\d+)]")

    // ======================================================================
    // 排障摘要（2026-11-13）：把「每次都要 grep 几 MB 日志手工还原」的事实写进报告头部
    // ======================================================================

    /**
     * 为什么需要这一段：真机诊断动辄 3~4MB / 3 万行，而判断一次刷新是否健康所需的
     * 事实（真实 514 次数、未取到里混着退避短路/预算顺延、最近一次手动刷新时间、
     * 哪些链路根本没被测到）全埋在逐标的 WARN 里，且这些 WARN 会被 app.log 轮转冲掉。
     * 排查者只能靠正则捞 + 手工做加法还原（例如 6 次真 514 + 48 行退避短路 = 未取到 54），
     * 既慢又容易把「未取到」误读成「修复变差」。
     *
     * 设计三条硬原则：
     * 1. **准确值只取代码内计数**：分红预取/价格同步的汇总行是 Repository 用 AtomicInteger
     *    计出来的，可信；逐标的 WARN 行数只作为「整份日志可见下界」单独标注，不冒充精确值。
     * 2. **缺失 ≠ 0**：日志格式变更或本份日志不含刷新轮次时写「未解析到」，绝不写 0
     *    —— 0 会被误读成「514 已归零、修复成功」，那是最危险的误判。
     * 3. **纯函数**：不碰 Context / 磁盘 / 时钟，输入只有日志文本，可直接 JVM 单测。
     *
     * 报告头部已有 [environmentInfo] 给出版本/机型，这里补出「这轮数据来自哪次刷新」，
     * 两者合起来才能判断「这份诊断是不是装了新包之后刷出来的」。
     */
    /**
     * 日志行首时间戳：`yyyy-MM-dd HH:mm:ss.SSS` + **可选**的时区偏移 `+08:00`。
     *
     * 2026-12-21 起 AppLogger 写的是带偏移的形态（`...[2026-12-21 23:40:11.123+08:00]`），
     * 而旧文件里没有偏移段。正则把偏移做成**可选**：同一份包里混着新旧两代日志时，
     * 老文件仍能解析出时间，不会因为升级后第一次导出就「未解析到」。
     *
     * 字典序仍等于时间序的前提：同一设备偏移恒定（中国无夏令时）；
     * 跨时区混排时该前提不成立——单机日志不会跨时区，这是刻意取舍。
     */
    private val LOG_TS_REGEX =
        Regex("^\\[(\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}\\.\\d{3}(?:[+-]\\d{2}:\\d{2})?)]")
    private const val MARK_PRICE_SUMMARY = "=== 同步轮次 "
    private const val MARK_DIVIDEND_SUMMARY = "[分红预取轮次#"
    private const val MARK_MANUAL_REFRESH = "价格同步开始 [轮次#"

    /** 取一行日志的时间戳（ISO 形态，字典序即时间序）；非标准行返回 null。 */
    private fun tsOf(line: String): String? = LOG_TS_REGEX.find(line)?.groupValues?.get(1)

    /**
     * 取含 [mark] 的**时间最新**一行。
     *
     * 不能直接 `last{}`：轮转日志 `logFiles` 是「新的文件在前」，但每个文件内部是时间
     * 正序，简单拼接后「最后一行」未必最新。按时间戳比较才不受文件顺序影响。
     * 同一时间戳取后出现者（`>=`），让汇总行盖过同毫秒的开始/结束行。
     */
    private fun latestLine(lines: List<String>, mark: String, require: String? = null): Pair<String, String>? {
        var bestTs = ""
        var bestLine: String? = null
        for (line in lines) {
            if (!line.contains(mark)) continue
            if (require != null && !line.contains(require)) continue
            val ts = tsOf(line) ?: continue
            if (ts >= bestTs) {
                bestTs = ts
                bestLine = line
            }
        }
        return bestLine?.let { bestTs to it }
    }

    /** 取数字指标。解析不到必须写「未解析到」——写 0 会被误读成「修复成功」。 */
    private fun metric(line: String?, pattern: String, label: String): String {
        val value = line?.let { Regex(pattern).find(it)?.groupValues?.get(1) }
        return "$label=${value ?: "未解析到"}"
    }

    /**
     * 统计含任一 [marks] 的行数，可限定在 [since] 时间戳之后。
     *
     * 逐标的 WARN 若统计整份（可能跨 8 天、几百行）日志，会和「本轮真实 514 次数」
     * 并列显示成两个量级差很大的数字，反而看不懂。限定到最近一次刷新之后，才能与
     * 汇总行的「未取到」互相校验（真 514 + 退避短路 + 预算顺延 ≈ 未取到）。
     */
    private fun countLines(lines: List<String>, since: String?, vararg marks: String): Int =
        lines.count { line ->
            val t = tsOf(line)
            (since == null || (t != null && t >= since)) && marks.any { line.contains(it) }
        }

    /** 生成排障摘要（纯函数，见上方设计说明）。空日志也给出明确说明，不给空页面。 */
    internal fun buildTriageSummary(logText: String): String {
        val lines = if (logText.isBlank()) emptyList() else logText.lineSequence().toList()
        return buildString {
            appendLine("--- 排障摘要（自动解析，供排查用；「未解析到」≠ 0）---")
            if (lines.isEmpty()) {
                appendLine("（app.log 为空或不存在，无法解析）")
                return@buildString
            }
            val timestamps = lines.mapNotNull { tsOf(it) }
            appendLine(
                "日志覆盖: ${timestamps.minOrNull() ?: "未解析到"} ~ ${timestamps.maxOrNull() ?: "未解析到"}"
            )
            val refreshTs = latestLine(lines, MARK_MANUAL_REFRESH)?.first
            appendLine("最近一次手动刷新: ${refreshTs ?: "未解析到（本份日志可能不含手动刷新）"}")

            val price = latestLine(lines, MARK_PRICE_SUMMARY)
            appendLine(
                "最近一轮价格同步 [${price?.first ?: "未解析到"}]: " + listOf(
                    metric(price?.second, "资产 (\\d+)", "资产"),
                    metric(price?.second, "成功 (\\d+)", "成功"),
                    metric(price?.second, "失败 (\\d+)", "失败"),
                    metric(price?.second, "跳过 (\\d+)", "跳过"),
                    metric(price?.second, "总耗时 ([\\d.]+)s", "耗时_s")
                ).joinToString(" ")
            )

            val dividend = latestLine(lines, MARK_DIVIDEND_SUMMARY, require = "汇总")
            appendLine(
                "最近一轮分红预取 [${dividend?.first ?: "未解析到"}]: " + listOf(
                    metric(dividend?.second, "参与 (\\d+) 只", "参与"),
                    metric(dividend?.second, "本轮发起抓取 (\\d+) 只", "发起"),
                    metric(dividend?.second, "源应答并写下结论 (\\d+) 只", "源应答"),
                    metric(dividend?.second, "未取到 (\\d+) 只", "未取到"),
                    metric(dividend?.second, "缓存或TTL有效无需重抓 (\\d+) 只", "TTL豁免")
                ).joinToString(" ")
            )
            val realRateLimit = dividend?.second
                ?.let { Regex("本轮真实 514/429 响应 (\\d+) 次").find(it)?.groupValues?.get(1) }
            appendLine(
                "★ 本轮真实 514/429 响应: ${realRateLimit ?: "未解析到（不可当作 0）"} 次" +
                    "  ← 判定 514 修复是否生效只看这一项；「未取到」含退避短路/预算顺延，不代表变差"
            )
            appendLine("口径: 上面各项来自代码内计数（准确）；下面逐标的 WARN 行数因 app.log 轮转只是下界。")
            val windowNote = if (refreshTs != null) "自最近一次手动刷新起" else "未找到刷新起点，统计整份日志"
            appendLine(
                "本轮日志可见计数（$windowNote；逐标的 WARN 因 app.log 轮转属下界）: 限流退避短路=" +
                    countLines(lines, refreshTs, "天天基金限流退避中，跳过") +
                    " / 514请求失败=" + countLines(lines, refreshTs, "OkHttp HTTP 请求失败: 514") +
                    " / 预算顺延=" + countLines(lines, refreshTs, "分红预取达到时间预算")
            )
            // 链路覆盖看整份日志：几天前导入过也算「这份诊断里有迹可查」。
            // 注意措辞：0 行只说明「这份日志里没解析到相关痕迹」，可能是用户从没导入，
            // 也可能是导入日志早被 app.log 轮转冲掉——绝不能写成「本次导出未覆盖」，
            // 那会被读成「用户没导入过」，与「未解析到≠0」的口径自相矛盾。
            val brokerage = countLines(lines, null, "ImportBrokerage", "交割单")
            val binance = countLines(lines, null, "BinanceImport", "币安导入")
            appendLine(
                "链路覆盖: 交割单/ImportBrokerage=$brokerage 行" +
                    (if (brokerage == 0) "（本份日志未见记录，可能未导入或日志已轮转）" else "") +
                    " / 币安导入=$binance 行" +
                    (if (binance == 0) "（本份日志未见记录，可能未导入或日志已轮转）" else "")
            )
        }.trimEnd()
    }

    /**
     * 用 [String.lineCount] 先数再切：直接 `lines().takeLast` 会先把整段切成
     * 几千个字符串对象，而这里经常要处理 5000 行的日志。
     */
    internal fun tail(text: String, keep: Int): Pair<String, Int> {
        if (keep <= 0) return "" to text.lineCount
        val total = text.lineCount
        if (total <= keep) return text to 0

        // 要往前跳过几个 '\n'。**末尾那个换行符不能算作分隔符**：
        // "a\nb\nc\n" 的换行在行尾而不在行前，把它当成一行分隔符数进去，
        // 保留 2 行会只得到 "c\n"——每遇一次末尾换行就少一行，日志越长偏得越多。
        val needed = if (text.endsWith('\n')) keep + 1 else keep

        var index = text.length
        var found = 0
        while (index > 0 && found < needed) {
            index--
            if (text[index] == '\n') found++
        }
        // 停在第 needed 个 '\n' 之后，正好是保留部分的开头
        return text.substring(index + 1) to (total - keep)
    }

    /** 行数。末尾没有换行符时最后一行也要算进去。 */
    private val String.lineCount: Int
        get() {
            if (isEmpty()) return 0
            var count = 1
            for (ch in this) if (ch == '\n') count++
            return if (endsWith('\n')) count - 1 else count
        }

    /**
     * 把报告写成文件并返回一个可分享的 [Uri]。
     *
     * 落在 `cache/exports/` 是刻意的：`file_paths.xml` 只对外暴露了这一个目录，
     * 复用它就不用给 FileProvider 开新的路径（少一处"顺手把整个 files 目录共享出去"的风险）。
     */
    fun export(context: Context, report: Report): Uri? {
        return try {
            val dir = File(context.cacheDir, "exports").apply { mkdirs() }
            val file = writeTextReport(
                dir = dir,
                report = report,
                envInfo = environmentInfo(context),
                timestampMillis = System.currentTimeMillis()
            )
            // 诊断文件也写在 exports/ 里：分享诊断这条路径同样触发一次清理，
            // 否则只用诊断、不导出 CSV 的用户目录会一直涨。清理规则仍只由 DataExporter 定义。
            DataExporter.getInstance(context).pruneExports()
            FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.e("导出诊断报告失败: ${e.message}", e, "LogDiagnostics")
            null
        }
    }

    /**
     * **文本诊断导出**的唯一写入路径：拼正文 + 原子落盘，返回文件（不碰 Context，可单测）。
     *
     * 2026-12-22 真机反馈：用户从「分享给我排查」拿到一份 90 字节、只有一行
     * 「金库诊断报告（含个人资产数据与完整流水，请只发给可信任的人）」的 txt。
     * 那 30 字正是旧版 [share] 塞进 `EXTRA_TEXT` 的隐私提示（UTF-8 恰好 90 字节）；
     * 导出文件本身是完整正文，被「文本优先」的接收方用 EXTRA_TEXT 顶掉了附件
     * （见 [populateFileShareIntent]）。把「怎么写文件」从 `export(context, …)` 里抽出来
     * 成纯磁盘函数，就是为了能用临时目录直接断言「产物里有头部、设备状态、日志片段」，
     * 防止同类问题再以「导出是空文件」的形态溜到真机。
     *
     * 分享用**全文**，不截断：界面上截是为了不卡，给别人看时少一行都可能少一条线索。
     * 文件名走 [diagnosticsFileName]（秒 + 毫秒 + 撞名序号），**不在这里自己拼**：
     * 同一秒内连点两次曾算出同一路径，第二次覆盖第一次，而第一次分享出去的 URI
     * 指向的还是那条路径。原子落盘（tmp + rename）：中途被杀不会留下半截诊断。
     */
    internal fun writeTextReport(
        dir: File,
        report: Report,
        envInfo: String,
        timestampMillis: Long
    ): File {
        dir.mkdirs()
        val file = File(
            dir,
            diagnosticsFileName(timestampMillis) { name -> File(dir, name).exists() }
        )
        val content = composeReport(report, envInfo = envInfo, tailLines = Int.MAX_VALUE)
        writeAtomically(file, content)
        return file
    }

    /**
     * 文件分享的纯文案/类型参数（不依赖 Android 类型，可直接单测）。
     *
     * 隐私提示（「含个人资产数据与完整流水」）只放在 chooser 标题与 ClipData label：
     * 它们只影响系统分享面板上的显示，**不会被接收方当正文保存**。
     */
    internal data class FileShareSpec(
        val mimeType: String,
        val chooserTitle: String,
        val clipLabel: String
    )

    internal fun textShareSpec(): FileShareSpec = FileShareSpec(
        mimeType = "text/plain",
        chooserTitle = "分享诊断报告（含个人资产数据与完整流水，请谨慎）",
        clipLabel = "诊断报告（含个人资产数据与完整流水）"
    )

    internal fun zipShareSpec(): FileShareSpec = FileShareSpec(
        mimeType = "application/zip",
        chooserTitle = "分享诊断包（含个人资产数据与完整流水，请谨慎）",
        clipLabel = "诊断包（含个人资产数据与完整流水）"
    )

    /**
     * 填充分享**文件**的 Intent：只挂附件（`EXTRA_STREAM` + ClipData），**绝不写 `EXTRA_TEXT`**。
     *
     * 2026-12-22 真机事故根因：c9f84ab6 在 [share] / [shareZip] 里为了一句隐私提示加了
     * `EXTRA_TEXT`。带文件流的 `ACTION_SEND` 于是同时变成「一段文本 + 附件」，文本类接收方
     * （保存到文件 / 便签 / 部分聊天工具）优先取 `EXTRA_TEXT` 并把它存成 .txt，用户拿到
     * **90 字节**、只有那一行提示的文件，真正的诊断正文（状态头、triage、日志）一行都没出去。
     * 导出文件本身是好的——坏在分享这一步把附件顶掉了。
     *
     * 所以：文件分享只允许有附件。隐私提示放 chooser 标题（[FileShareSpec.chooserTitle]）
     * 与 ClipData label，既能让用户看到，又不会混进正文。
     */
    internal fun populateFileShareIntent(
        intent: Intent,
        context: Context,
        uri: Uri,
        spec: FileShareSpec
    ) {
        intent.apply {
            type = spec.mimeType
            putExtra(Intent.EXTRA_STREAM, uri)
            // 除了 EXTRA_STREAM 还要带 ClipData：部分接收端（旧版微信/邮件客户端）
            // 只读 ClipData，不设的话附件会静默丢失、只发出去一条空文本。
            // 导出 CSV 的分享同样踩过这个坑，两处口径保持一致。
            clipData = ClipData.newUri(context.contentResolver, spec.clipLabel, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    /** 系统分享。走 chooser，用户自己挑微信/邮件/蓝牙。 */
    fun share(context: Context, uri: Uri) {
        val spec = textShareSpec()
        val intent = Intent(Intent.ACTION_SEND)
        populateFileShareIntent(intent, context, uri, spec)
        context.startActivity(Intent.createChooser(intent, spec.chooserTitle))
    }

    /**
     * **zip 诊断包**（2026-12-21）：`app.log*` + `app.verbose.log*` + 整个 `crash_reports` 目录
     * + 设备状态头部，一次打包。
     *
     * 为什么要在文本导出之外再加一条：文本导出受 24MB 文本上限约束，装不下 8MB 的
     * VERBOSE 高频流水，而「逐请求 / 逐标的」那半边事实恰好只在那里。zip 直接
     * **流式拷贝磁盘文件**（不读进内存再拼字符串），既没有文本上限，也不会在
     * 低端机上因为「读 16MB + 拼 16MB」触发 OOM。UI 默认主按钮走 zip，文本导出保留为备选。
     *
     * 落在 `cache/exports/`：与文本导出同一个 FileProvider 目录，不新开共享路径。
     */
    fun exportZip(context: Context, report: Report): Uri? {
        var file: File? = null
        return try {
            val dir = File(context.cacheDir, "exports").apply { mkdirs() }
            val base = "diagnostics_${fileNameStamp(System.currentTimeMillis())}"
            val name = dedupedFileName(
                base = base,
                extension = "zip",
                exists = { candidate -> File(dir, candidate).exists() }
            ) ?: return null
            val target = File(dir, name)
            file = target
            // 先 flush 再取实际长度与文件列表：UI 的 collect() 与用户点「导出 zip」之间可能又
            // 落盘了日志；若沿用旧 report 的字节统计，头部「共 N 字节」会偏差。
            // 准一致：flush 后采样，采样到打包之间新落盘的日志不保证纳入（不对齐到零偏差，
            // 只保证字节统计与实际打包文件同源同刻，不引入新的时序假设）。
            AppLogger.forceFlush()
            // 两条日志通道只在这里枚举一次：zip 条目与报告头的 verbose 字节数/份数
            // 都来自这一份列表，保证同源同刻
            val mainFiles = AppLogger.getLogFiles().orEmpty()
            val verboseFiles = AppLogger.getVerboseLogFiles().orEmpty()
            val zipLogFiles = mainFiles + verboseFiles
            // flush 后从磁盘长度一次性重算全部字节统计（omitted 与 verbose 同源同刻），
            // 而不是只刷 verbose 两字段：omittedLogBytes 是 collect() 时按当时的文件长度
            // 模拟出来的，日志在 collect→export 之间增长后旧值已经过期。
            val freshReport = report.copy(
                omittedLogBytes = omittedBytesOf(mainFiles),
                verboseLogFileCount = verboseFiles.size,
                verboseLogBytes = verboseFiles.sumOf {
                    runCatching { it.length() }.getOrDefault(0L)
                }
            )
            // 一致性自检（不闭环重试）：打包前对同一份列表再 stat 一次，若 verbose 字节数
            // 与刚写入报告头的值已不一致，只记一条 WARN——说明采样到打包之间有新日志落盘，
            // 头部偏差在「准一致」承诺之内，观察用
            val preZipVerboseBytes = verboseFiles.sumOf {
                runCatching { it.length() }.getOrDefault(0L)
            }
            if (preZipVerboseBytes != freshReport.verboseLogBytes) {
                AppLogger.w(
                    "诊断包自检：打包前 verbose 字节已从 ${freshReport.verboseLogBytes} " +
                        "变为 $preZipVerboseBytes（采样到打包之间有新日志落盘）",
                    "LogDiagnostics"
                )
            }
            writeZipReport(
                target = target,
                header = buildZipHeader(
                    envInfo = environmentInfo(context),
                    report = freshReport
                ),
                logFiles = zipLogFiles,
                crashFiles = collectZipCrashFiles(context)
            )
            DataExporter.getInstance(context).pruneExports()
            FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", target)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // 半截 zip 不能留在 cache/exports：既占配额，分享出去还是一份打不开的附件。
            runCatching { file?.delete() }
            AppLogger.e("导出 zip 诊断包失败: ${e.message}", e, "LogDiagnostics")
            null
        }
    }

    /**
     * 按文本导出的同一口径，从磁盘文件长度实算「文本导出会省略的字节数」。
     *
     * 只 stat 长度、不读正文，预算逻辑与 [collectLogFiles] 一致（新的在前、
     * 超 [EXPORT_MAX_BYTES] 预算后整份计入省略）。与 [collectLogFiles] 的唯一偏差：
     * 后者对读正文失败的文件不计省略，这里按长度口径仍然计入——仅在 IO 异常时
     * 出现个位数差异，换来的是省略量可以不读文件就重算（exportZip 在 flush 后
     * 调用它，让报告头与磁盘现状同源同刻）。
     */
    private fun omittedBytesOf(files: List<File>): Long {
        var budget = EXPORT_MAX_BYTES
        var omitted = 0L
        for (file in files) {
            val length = runCatching { file.length() }.getOrDefault(0L)
            if (length <= 0L) continue
            if (budget <= 0L) {
                omitted += length
            } else if (length <= budget) {
                budget -= length
            } else {
                omitted += length - budget
                budget = 0L
            }
        }
        return omitted
    }

    /** zip 包要带的崩溃报告（磁盘上最多 50 份，由 pruneCrashFiles 控制，新的在前）。 */
    private fun collectZipCrashFiles(context: Context): List<File> {
        val crashDir = GlobalExceptionHandler.crashReportsDir(context)
        return runCatching { crashDir?.listFiles()?.toList() }
            .getOrNull().orEmpty()
            .sortedByDescending { it.name }
    }

    /**
     * 把诊断包内容写入 [target]（**纯磁盘操作，不碰 Context**，临时目录即可单测）。
     *
     * 条目：`device.txt`（头部 + 设备状态）、`logs/<文件名>`、`crash_reports/<文件名>`。
     * 两个文件通道都走「先开流再 putNextEntry」：枚举后文件被删/读不到就跳过这一份并记 WARN，
     * 别让整包因为一个文件失败（其余日志/崩溃报告还有线索要带走）。曾出现过
     * `putNextEntry` 之后用 runCatching 吞读失败，zip 停在「没有当前 entry」，
     * 下一份 putNextEntry 直接抛异常、一个坏文件拖垮整包。
     */
    internal fun writeZipReport(
        target: File,
        header: String,
        logFiles: List<File>,
        crashFiles: List<File>
    ) {
        ZipOutputStream(BufferedOutputStream(FileOutputStream(target))).use { zip ->
            // 头部：没有它，一周后收到包的人分不清「哪个版本、什么机型、哪一轮同步」
            zip.putNextEntry(ZipEntry("device.txt"))
            zip.write(header.toByteArray(Charsets.UTF_8))
            zip.closeEntry()
            appendZipFileEntries(zip, logFiles, "logs", "日志文件")
            appendZipFileEntries(zip, crashFiles, "crash_reports", "崩溃报告")
        }
    }

    private fun appendZipFileEntries(
        zip: ZipOutputStream,
        files: List<File>,
        entryDir: String,
        label: String
    ) {
        files.forEach { file ->
            val input = try {
                file.inputStream()
            } catch (e: Exception) {
                AppLogger.w("跳过读不到的${label}: ${file.name}（${e.message}）", "LogDiagnostics")
                return@forEach
            }
            input.use { stream ->
                zip.putNextEntry(ZipEntry("$entryDir/${file.name}"))
                stream.copyTo(zip)
                zip.closeEntry()
            }
        }
    }

    /**
     * zip 包里的设备状态头部（纯文本、几百字节，不做任何截断）。
     *
     * 不碰 Context（环境信息由调用方经 [environmentInfo] 取好传入），便于单测断言
     * 「包里的 device.txt 必须含状态头与设备状态」。
     */
    internal fun buildZipHeader(
        envInfo: String,
        report: Report,
        generatedAt: java.time.LocalDateTime = java.time.LocalDateTime.now(),
        zoneId: String = ZoneId.systemDefault().id
    ): String = buildString {
        appendLine("=== 金库诊断包 ===")
        appendLine("生成时间: $generatedAt ($zoneId)")
        appendLine("环境: $envInfo")
        appendLine("崩溃报告: ${report.crashFileCount} 份")
        appendLine("运行日志: ${report.logFiles.size} 份（logs/app.log*）")
        appendLine("详细流水: ${report.verboseLogFileCount} 份（logs/app.verbose.log*，共 ${report.verboseLogBytes} 字节）")
        appendLine(
            "日志出口: 本 zip 包含全部 app.log* 与 app.verbose.log* 全文（省略 0 字节）；" +
                "文本导出（≤${EXPORT_HARD_LIMIT_BYTES / 1024 / 1024}MB）省略 " +
                "${report.omittedLogBytes + report.verboseLogBytes} 字节"
        )
        appendLine("说明: 本包含个人资产数据与完整请求流水，请只发给可信任的人")
        if (report.deviceState.isNotBlank()) {
            appendLine()
            appendLine("--- 设备状态快照 ---")
            appendLine(report.deviceState)
        }
    }

    /** zip 包的分享出口：MIME 必须是 application/zip，否则接收端会当文本打开。 */
    fun shareZip(context: Context, uri: Uri) {
        val spec = zipShareSpec()
        val intent = Intent(Intent.ACTION_SEND)
        populateFileShareIntent(intent, context, uri, spec)
        context.startActivity(Intent.createChooser(intent, spec.chooserTitle))
    }

    /**
     * 清空日志与崩溃报告。
     *
     * 只清这两样，不动 SharedPreferences 里的崩溃状态——
     * 那个是下次启动要不要弹恢复框的依据，清了会让用户以为崩溃从没发生过。
     *
     * @return true = **已确认清空**（日志文件与崩溃报告都没留下）；false = 没清完
     *         （日志清理超时仍在后台排队，或崩溃报告删不掉）。调用方据此决定
     *         是「重读界面」还是「提示仍在清理」——从前返回 Unit，超时被静默吞掉，
     *         界面立刻 reload 会读到旧日志。
     *
     * **false 的正确读法**：只代表「没确认删干净」，**不等于**权限/路径有问题。
     * 崩溃报告那侧复用了 [AppLogger.deleteFiles] 的保守语义——并发下「文件已被
     * 别人先删掉」（`delete()` 对不存在的路径返 false）也记 false。要区分得逐份
     * stat 前后比对，为一次手动清理引入这种复杂度不划算：多给一次「仍在清理」的
     * 提示，好过谎称已清空（那会让用户又看到旧日志）。
     *
     * **取不到目录 = 无法确认 = false**（日志与崩溃报告两侧同一条规则）：外部存储
     * 不可用时 `getExternalFilesDir()` 返 null，日志目录与崩溃报告目录都拿不到；
     * 此时「一个文件都没删到」与「本来就空」在代码里长得一样（空集合恒真），
     * 必须显式判目录可用性，否则会把「读不到」谎报成「已清空」。
     * 反过来，「目录在、本来就没文件」仍算**真的空**、返 true。
     *
     * **统一的不变式**：null/空集合只有在「确认目录可读且确实无文件」时才代表空。
     * 同一条不变式的三个入口——`AppLogger.getLogDirSafe`（`isDirectory` 不过 = null）、
     * [AppLogger.getLogFiles]（返 null = 列不出）、[deleteCrashReports]（返 null = 列不出）
     * ——全部按这条判定：「目录/路径不存在」= 真的空；「目录在却列不出」= 读不到 = false。
     */
    fun clear(context: Context): Boolean {
        val logsCleared = AppLogger.clearLog()
        val reportsCleared = deleteCrashReports(context)
        return logsCleared && reportsCleared
    }

    /**
     * 删掉崩溃报告目录下的全部文件，如实汇报。
     *
     * 三种情况必须分开，它们的返回值**不一样**：
     * 1. 拿不到目录（`crashReportsDir` 返 null = 外部存储不可用）→ **false**。
     *    「无法枚举」不等于「已清空」；从前 `File(null, "crash_reports")` 退化成相对路径，
     *    `listFiles()` 返 null 而不是抛异常，被当成「目录不存在 = 空」报了「已清空」。
     * 2. 目录在、但一个文件都没有（从没崩过）→ **true**。目录只在首次崩溃时才
     *    `mkdirs()`，这就是真的空，不该把用户卡在「仍在清理」的提示里。
     * 3. 目录在、有文件 → 逐份删，全删掉才 true（`delete()` 返 false 或抛异常 = false）。
     *
     * 目录获取必须**包在 try 内**：`getExternalFilesDir` 可能抛 SecurityException /
     * IllegalStateException，而 `clear()` 由界面 `scope.launch` 直接调用、外面没有 try
     * —— 穿出去就是一次闪退。
     */
    private fun deleteCrashReports(context: Context): Boolean {
        val dir = try {
            GlobalExceptionHandler.crashReportsDir(context)
        } catch (e: Exception) {
            AppLogger.w("读取崩溃报告目录失败: ${e.message}", "LogDiagnostics")
            return false
        }
        if (dir == null) {
            // 外部存储未挂载 / 不可用：无法枚举 ≠ 已清空
            AppLogger.w("崩溃报告目录不可用（外部存储未就绪？），无法确认已清空", "LogDiagnostics")
            return false
        }

        val files = try {
            dir.listFiles()
        } catch (e: Exception) {
            // 目录在但读不了（权限 / 存储被卸载）：同样不能算清空
            AppLogger.w("枚举崩溃报告目录失败: ${e.message}", "LogDiagnostics")
            return false
        }
        // **列不出 ≠ 空**。`File.listFiles()` 返 null 的契约是「**不是目录 或 I/O 错误**」，
        // 而「目录在但没文件」返的是**空数组**（走下面 deleteFiles(emptyList()) 那条路）。
        // 所以只有「目录不存在」才算空——崩溃报告目录只在首次崩溃时才 mkdirs()，
        // 不存在即「从没崩过」；目录在却列不出（存储中途卸载 / 路径被普通文件占 /
        // FUSE EIO）是**读不到**，必须 false。
        if (files == null) return !dir.exists()
        return AppLogger.deleteFiles(files.toList())
    }
}
