package com.example.stockdiary.utils

import com.example.stockdiary.diagnostics.LogDiagnostics
import android.content.Context
import android.content.Intent
import android.net.Uri
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import java.io.File
import java.nio.file.Files
import java.time.LocalDateTime
import java.util.zip.ZipFile
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [LogDiagnostics] 里**纯文本**那部分的回归。
 *
 * 这些用例存在的理由不是凑数：这份报告是闪退排障的唯一线索来源，
 * 一旦它把崩溃埋在几百行日志后面、或者静默截断掉崩溃前那几行、
 * 或者干脆给个空页面，排障链路就断在最不该断的地方。
 */
class LogDiagnosticsTest {

    private fun report(
        crashes: List<Pair<String, String>> = emptyList(),
        appLog: String? = null,
        crashFileCount: Int = crashes.size,
        logFiles: List<LogDiagnostics.LogFile> = emptyList(),
        // 新增字段给「导出上限」那组用例用；默认值保持既有用例不变
        omittedLogBytes: Long = 0L,
        deviceState: String = "",
        verboseLogFileCount: Int = 0,
        verboseLogBytes: Long = 0L
    ) = LogDiagnostics.Report(
        crashes = crashes,
        appLog = appLog,
        appLogPath = "/sdcard/Android/data/com.example.stockdiary/files/GoldVault/app.log",
        crashFileCount = crashFileCount,
        logFiles = logFiles,
        omittedLogBytes = omittedLogBytes,
        deviceState = deviceState,
        verboseLogFileCount = verboseLogFileCount,
        verboseLogBytes = verboseLogBytes
    )

    /** 造一份足够长的日志，能触发截断 */
    private fun longLog(lines: Int = 1000, crashAt: Int = 1000): String =
        (1..lines).joinToString("\n") { i ->
            if (i == crashAt) "[10:00:00.000] [ERROR/CrashHandler] 炸了" else "[10:00:00.000] [INFO/Refresh] 第 $i 行"
        }

    // ---------- 顺序：崩溃必须在最前面 ----------

    @Test
    fun 崩溃报告排在app日志前面() {
        // 用户打开这份报告九成是为了看崩溃。埋在几百行日志后面 = 排障链路直接断掉
        val text = LogDiagnostics.composeReport(
            report(
                crashes = listOf("crash_001.log" to "java.lang.RuntimeException: 炸了\n\tat Foo.bar"),
                appLog = "一行日志"
            )
        )
        val crashAt = text.indexOf("java.lang.RuntimeException")
        val logAt = text.indexOf("一行日志")
        assertTrue("崩溃报告应该在 app.log 之前: $text", crashAt >= 0 && crashAt < logAt)
    }

    @Test
    fun 多份崩溃报告按新的在前() {
        val text = LogDiagnostics.composeReport(
            report(
                crashes = listOf(
                    "crash_200.log" to "新的崩溃",
                    "crash_100.log" to "旧的崩溃"
                )
            )
        )
        assertTrue(text.indexOf("新的崩溃") < text.indexOf("旧的崩溃"))
    }

    // ---------- 截断：必须留尾部，且必须说出来 ----------

    @Test
    fun 日志超长时保留尾部_崩溃前那几行不能丢() {
        // 界面默认展示最近 5000 行；这里显式用小上限，验证「截断永远保尾部」的规则本身
        val text = LogDiagnostics.composeReport(report(appLog = longLog()), tailLines = 400)
        assertTrue("崩溃那一行必须还在: $text", text.contains("炸了"))
        assertTrue("开头那些行该被截掉", !text.contains("第 1 行"))
    }

    @Test
    fun 截断必须明确写出丢了多少行_不能静默() {
        // 静默截断会让人以为"崩溃前就只有这几行"，是最误导的一种失败
        val text = LogDiagnostics.composeReport(report(appLog = longLog(1000)), tailLines = 400)
        assertTrue("要写明全文行数与省略行数: $text", text.contains("1000") && text.contains("600"))
    }

    @Test
    fun 没到上限时不做截断_也不报省略() {
        val text = LogDiagnostics.composeReport(report(appLog = "a\nb\nc"), tailLines = 400)
        assertTrue("不该出现省略说明: $text", !text.contains("已省略"))
        assertTrue(text.contains("a\nb\nc"))
    }

    // ---------- 空的情况必须能自解释 ----------

    @Test
    fun 什么都没有时给出可解释的文案_不是空白页() {
        // 空白页会让用户以为这个功能也是坏的，而实际上只是"这次还什么都没发生"
        val text = LogDiagnostics.composeReport(report())
        assertTrue("要说明为什么没有: $text", text.contains("app.log 不存在"))
        assertTrue("要给出可能的原因: $text", text.contains("可能的原因"))
    }

    @Test
    fun app日志为空字符串与为null要区分开() {
        // null = 文件都没有；空串 = 有文件但没内容。混为一谈就查不出"到底写没写过"
        assertTrue(LogDiagnostics.composeReport(report(appLog = null)).contains("不存在"))
        assertTrue(LogDiagnostics.composeReport(report(appLog = "")).contains("空的"))
    }

    @Test
    fun 有崩溃文件但内容读不出来时不假装没事() {
        val text = LogDiagnostics.composeReport(
            report(crashes = emptyList(), crashFileCount = 3)
        )
        assertTrue("磁盘上有 3 份要如实说出来: $text", text.contains("3 份"))
    }

    // ---------- 环境信息：版本/机型/系统 ----------

    @Test
    fun 传了环境信息时进头部_排障才知道跑在什么版本上() {
        // 从前报告只有生成时间和行数：用户导出一份日志，这边还要反问"你装的哪个版本、
        // 什么手机"——排障第一步就卡在沟通上。现在报告自己说
        val env = "金库 1.2.3(45) · Xiaomi 14 · Android 15(API 35)"
        val text = LogDiagnostics.composeReport(report(appLog = "一行"), envInfo = env)
        assertTrue("环境信息要出现在报告里: $text", text.contains(env))
        // 且要排在日志前面——头部就是给人第一眼看的
        assertTrue(text.indexOf(env) < text.indexOf("一行"))
    }

    @Test
    fun 没传环境信息时头部不留空行或占位() {
        // 旧调用方不传也不能坏，且不能出现一个孤零零的「环境:」标签
        val text = LogDiagnostics.composeReport(report(appLog = "一行"))
        assertTrue("不该出现环境占位: $text", !text.contains("环境"))
        assertTrue(text.contains("一行"))
    }

    // ---------- tail：纯函数的边界 ----------

    @Test
    fun tail_保留行数足够时原样返回() {
        val (kept, dropped) = LogDiagnostics.tail("a\nb\nc", 10)
        assertEquals("a\nb\nc", kept)
        assertEquals(0, dropped)
    }

    @Test
    fun tail_保留行数正好等于总行数时不算截断() {
        val (kept, dropped) = LogDiagnostics.tail("a\nb\nc", 3)
        assertEquals("a\nb\nc", kept)
        assertEquals(0, dropped)
    }

    @Test
    fun tail_只留最后两行() {
        val (kept, dropped) = LogDiagnostics.tail("a\nb\nc", 2)
        assertEquals("b\nc", kept)
        assertEquals(1, dropped)
    }

    @Test
    fun tail_保留零行时全丢但行数要对() {
        val (kept, dropped) = LogDiagnostics.tail("a\nb\nc", 0)
        assertEquals("", kept)
        assertEquals(3, dropped)
    }

    @Test
    fun tail_末尾带换行不多算一行() {
        // 日志最后一行通常带 '\n'，如果多算一行，截断位置会整体偏掉一行
        val (kept, dropped) = LogDiagnostics.tail("a\nb\nc\n", 2)
        assertEquals("b\nc\n", kept)
        assertEquals(1, dropped)
    }

    @Test
    fun tail_空文本不炸() {
        val (kept, dropped) = LogDiagnostics.tail("", 10)
        assertEquals("", kept)
        assertEquals(0, dropped)
    }

    // ---------- 崩溃段 UI 截断：长堆栈不能拖垮渲染 ----------

    private fun longCrash(stackLines: Int = 500): String {
        val stack = (1..stackLines).joinToString("\n") { "at pkg.Class.method(File.java:$it)" }
        return "=== Crash Report ===\nTime: t\nApp Version: 1.0.0(11)\nDevice: x\n\nException: X\n\nStack Trace:\n$stack"
    }

    @Test
    fun 崩溃段UI截断_保留头部元数据_只截堆栈尾部() {
        // 界面传较小 crashMaxLines，长堆栈只留尾部，但版本/机型等元数据必须还在
        val text = LogDiagnostics.composeReport(
            report(crashes = listOf("crash_001.log" to longCrash())),
            crashMaxLines = 300
        )
        assertTrue("头部元数据要保留: $text", text.contains("=== Crash Report ==="))
        assertTrue("版本信息要保留: $text", text.contains("App Version: 1.0.0(11)"))
        assertTrue("Stack Trace 分隔要保留: $text", text.contains("Stack Trace:"))
        // 堆栈头部（line1）被截掉，尾部（line500）保留
        assertTrue("堆栈头部该被截掉: $text", !text.contains("File.java:1)"))
        assertTrue("堆栈尾部要保留: $text", text.contains("File.java:500)"))
        // 必须明确标注「分享才是完整版、界面只显示尾部」：用稳定的「共省略」「完整堆栈」子串验证
        assertTrue("要标注截断+完整版: $text", text.contains("共省略") && text.contains("完整堆栈"))
    }

    @Test
    fun 崩溃段无StackTrace分隔时不截断() {
        // 没有 "Stack Trace:" 分隔（或本身就短）：原样返回，不做破坏性截断
        val crash = "=== Crash Report ===\nTime: t\nShort message"
        val text = LogDiagnostics.composeReport(
            report(crashes = listOf("crash_001.log" to crash)),
            crashMaxLines = 300
        )
        assertTrue(text.contains("Short message"))
        assertTrue("不该出现省略标注: $text", !text.contains("分享出去的是完整堆栈"))
    }

    @Test
    fun 分享出口不传crashMaxLines_完整保留() {
        // 不传 crashMaxLines → 默认 Int.MAX_VALUE，分享出去必须是完整堆栈
        val text = LogDiagnostics.composeReport(
            report(crashes = listOf("crash_001.log" to longCrash()))
        )
        assertTrue("堆栈头部要完整: $text", text.contains("File.java:1)"))
        assertTrue("堆栈尾部要完整: $text", text.contains("File.java:500)"))
        assertTrue("分享路径不该截断标注: $text", !text.contains("分享出去的是完整堆栈"))
    }

    // ---- 多份轮转日志与导出上限（Stage E）----

    @Test
    fun 报告含多份轮转日志且新的在前() {
        val text = LogDiagnostics.composeReport(
            LogDiagnostics.Report(
                crashes = emptyList(),
                appLog = "new",
                appLogPath = "/x/app.log",
                crashFileCount = 0,
                logFiles = listOf(
                    LogDiagnostics.LogFile("app.log", "new"),
                    LogDiagnostics.LogFile("app.log.1", "old")
                )
            )
        )
        val newIdx = text.indexOf("########## app.log ##########")
        val oldIdx = text.indexOf("########## app.log.1 ##########")
        assertTrue("两份文件都要出现", newIdx > 0 && oldIdx > 0)
        assertTrue("新的必须在前面", newIdx < oldIdx)
    }

    @Test
    fun 超出导出上限时明确标注省略量() {
        val text = LogDiagnostics.composeReport(
            LogDiagnostics.Report(
                crashes = emptyList(),
                appLog = "tail",
                appLogPath = null,
                crashFileCount = 0,
                logFiles = listOf(
                    LogDiagnostics.LogFile("app.log.1", "tail", omittedBytes = 12345L)
                ),
                omittedLogBytes = 12345L
            )
        )
        assertTrue("头部要说明省略字节数: $text", text.contains("已省略更旧内容 12345 字节"))
        assertTrue("文件段也要标注: $text", text.contains("省略 12345 字节"))
    }

    @Test
    fun 轮次索引按轮号统计失败与跳过() {
        val log = """
            [2026-11-07 10:00:00.000] [INFO/StockDataManager] [轮次#7][600519][新浪] 跳过: 停牌
            [2026-11-07 10:00:01.000] [WARN/StockDataManager] [轮次#7][600519][腾讯] 失败: HTTP 500
            [2026-11-07 10:00:02.000] [INFO/StockDataManager] 无轮次前缀的普通日志
            [2026-11-07 10:00:03.000] [INFO/StockDataManager] [轮次#8][000001][新浪] 跳过: 停牌
        """.trimIndent()
        val index = LogDiagnostics.buildRoundIndex(log)
        assertEquals(2, index.size)
        val r7 = index.first { it.roundId == 7 }
        assertEquals(2, r7.lines)
        assertEquals(1, r7.failures)
        assertEquals(1, r7.skips)
        val r8 = index.first { it.roundId == 8 }
        assertEquals(1, r8.lines)
        assertEquals(0, r8.failures)
    }

    @Test
    fun 过滤支持级别关键词与轮次() {
        val log = listOf(
            "[t] [DEBUG/X] [轮次#1][600519][新浪] 调试",
            "[t] [WARN/X] [轮次#1][600519][腾讯] 失败: HTTP 500",
            "[t] [INFO/X] [轮次#2][000001][新浪] 跳过: 停牌"
        ).joinToString("\n")

        assertEquals(1, LogDiagnostics.filterLog(log, levels = setOf("WARN")).size)
        assertEquals(2, LogDiagnostics.filterLog(log, keyword = "600519").size)
        assertEquals(1, LogDiagnostics.filterLog(log, roundId = 2).size)
        // 组合过滤：轮次 1 + WARN → 只剩腾讯那条失败
        val combined = LogDiagnostics.filterLog(log, levels = setOf("WARN"), roundId = 1)
        assertEquals(listOf("[t] [WARN/X] [轮次#1][600519][腾讯] 失败: HTTP 500"), combined)
    }

    @Test
    fun 过滤后超限只保留最新尾部() {
        val log = (1..10).joinToString("\n") { "[t] [INFO/X] [轮次#$it] 行" }
        val lines = LogDiagnostics.filterLog(log, roundId = null, maxLines = 3)
        assertEquals(3, lines.size)
        assertTrue(lines.last().contains("轮次#10"))
    }

    // ---- 导出上限 24MB：用户看到的那个文件，不是「日志部分的预算」 ----

    /** 1MB 的字节数。测试里所有上限断言都用它换算，免得各写一遍 1024 */
    private val mb = 1024L * 1024L

    /**
     * 造一个**刚好 [bytes] 字节**的假日志（纯 ASCII，1 字符 = 1 字节），
     * 结尾带上 [tailMark]，用来验证「超预算时留的是尾部」。
     */
    private fun sizedLogFile(dir: File, name: String, bytes: Int, tailMark: String = ""): File {
        val file = File(dir, name)
        val line = "x".repeat(1019) + "\n" // 1020 字节一行
        val bodyBytes = bytes - tailMark.length
        file.bufferedWriter().use { w ->
            var written = 0
            while (written + line.length <= bodyBytes) {
                w.write(line)
                written += line.length
            }
            if (written < bodyBytes) w.write("x".repeat(bodyBytes - written))
            if (tailMark.isNotEmpty()) w.write(tailMark)
        }
        return file
    }

    /**
     * **核心断言**：把 28MB 的真日志喂进生产路径，最终拼出来的导出文本必须 ≤ 24MB。
     *
     * 为什么不能只断言常量：要求是「用户拿到的那个文件 ≤ 24MB」，而那个文件 =
     * 报告头（设备状态/排障摘要/崩溃报告）+ 日志。只把日志预算设成 24MB 会在头部
     * 几百 KB 的余量上越界——这条用例连头部一起算。
     */
    @Test
    fun 导出文件总字节不超过24MB硬上限() {
        val dir = tempRoot()
        try {
            // 4 份 × 7MB = 28MB，超过 23.5MB 日志预算，必然触发边界文件截尾
            val files = (0 until 4).map { i ->
                sizedLogFile(dir, "app.log.$i", 7 * mb.toInt(), tailMark = "TAIL-$i")
            }

            val (logFiles, omitted) = LogDiagnostics.collectLogFiles(files)
            assertTrue("28MB 日志必须被截断，否则这条用例没测到预算", omitted > 0)
            assertTrue("至少要留下最新的那份", logFiles.isNotEmpty())

            val composed = LogDiagnostics.composeReport(
                report(
                    crashes = listOf("crash_001.log" to longCrash()),
                    appLog = logFiles.firstOrNull()?.content,
                    logFiles = logFiles,
                    omittedLogBytes = omitted,
                    // 头部真实会有的东西都塞进来，别只测「空头部」那种最省字节的情形
                    deviceState = "数据源: 新浪=正常 · 腾讯=正常\n币安主机: 可用\n" +
                        "汇率: USD=7.25 · 上次刷新=2026-12-04 09:00:00\n" +
                        "价格缓存: 共 259 条 / 有效 259 条\n最近一轮同步: 资产 259 / 成功 250"
                ),
                // 分享出口的真实参数：全文、不按行截断
                envInfo = "金库 1.0.0 · Test · Android 14(API 34)",
                tailLines = Int.MAX_VALUE
            )
            val totalBytes = composed.toByteArray(Charsets.UTF_8).size
            assertTrue(
                "导出文件 $totalBytes 字节超过了 24MB 硬上限（日志预算 + 报告头）",
                totalBytes <= 24 * mb
            )
            // 截断必须说出来，不能静默少内容
            assertTrue("头部要标注省略量", composed.contains("已省略更旧内容"))
            assertTrue("头部要指明 zip 诊断包含全文", composed.contains("zip 诊断包含全部"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun 超预算时边界文件只留尾部_省略量可解释() {
        val dir = tempRoot()
        try {
            // 14MB + 12MB：第一份放得下，第二份只剩 9.5MB 预算
            val newer = sizedLogFile(dir, "app.log", 14 * mb.toInt(), tailMark = "TAIL-NEW")
            val older = sizedLogFile(dir, "app.log.1", 12 * mb.toInt(), tailMark = "TAIL-OLD")

            val (logFiles, omitted) = LogDiagnostics.collectLogFiles(listOf(newer, older))

            assertEquals("新的在前，两份都要出现（第二份是截尾）", 2, logFiles.size)
            assertTrue("第一份放得下，不该有省略", logFiles[0].omittedBytes == 0L)
            assertTrue("边界（第二份）必须截尾", logFiles[1].omittedBytes > 0L)
            // 留的是**尾部**：最新那几行必须在，否则排障最关键的崩溃前日志会被丢掉
            assertTrue("边界文件要保留尾部", logFiles[1].content.contains("TAIL-OLD"))
            assertTrue("第一份完整保留", logFiles[0].content.contains("TAIL-NEW"))
            // 省略量 = 被丢掉的那部分，能在报告里对得上
            assertEquals(12 * mb - (LogDiagnostics.EXPORT_MAX_BYTES - 14 * mb), logFiles[1].omittedBytes)
            assertEquals(logFiles[1].omittedBytes, omitted)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun 上限提示写的是24MB而不是23MB() {
        // 日志预算 23.5MB，整数除法会显示成「23MB」，与用户认知的 24MB 不符。
        // 文案必须引用硬上限，否则用户以为又少给了 1MB。
        val text = LogDiagnostics.composeReport(
            LogDiagnostics.Report(
                crashes = emptyList(),
                appLog = "tail",
                appLogPath = null,
                crashFileCount = 0,
                logFiles = listOf(
                    LogDiagnostics.LogFile("app.log.1", "tail", omittedBytes = 999L)
                ),
                omittedLogBytes = 999L
            )
        )
        assertTrue("必须说 24MB: $text", text.contains("超过 24MB 文本导出上限"))
        assertFalse("不能出现 23MB（那是日志预算的整数除法结果）: $text", text.contains("23MB"))
    }

    @Test
    fun 报告头写清两种出口的完整性与各自省略量() {
        val text = LogDiagnostics.composeReport(
            report(
                appLog = "tail",
                omittedLogBytes = 123L,
                verboseLogFileCount = 2,
                verboseLogBytes = 4567L
            )
        )
        assertTrue("要写清文本导出省略总量: $text", text.contains("文本导出（≤24MB）省略 4690 字节"))
        assertTrue("要写清 app.log 与 verbose 各自省略: $text", text.contains("app.log 123 字节 + app.verbose.log 4567 字节"))
        assertTrue("要写清 zip 含全文且零省略: $text", text.contains("zip 诊断包含全部 app.log* 与 app.verbose.log* 全文，省略 0 字节"))
        assertTrue("详细流水要带字节数: $text", text.contains("2 份 app.verbose.log（共 4567 字节）"))
    }

    @Test
    fun 日志预算给报告头留出了余量() {
        // 硬上限 24MB；日志预算必须比它小，差额就是留给报告头（设备状态/排障摘要/崩溃报告）的余量。
        // 断言「至少 512KB」而不是精确值：允许日后调余量，但不允许把余量调没。
        assertTrue(
            "日志预算 ${LogDiagnostics.EXPORT_MAX_BYTES} 必须明显小于 24MB 硬上限",
            24 * mb - LogDiagnostics.EXPORT_MAX_BYTES >= 512 * 1024
        )
        // 也不能小得离谱（否则白白少导日志）
        assertTrue(
            "日志预算 ${LogDiagnostics.EXPORT_MAX_BYTES} 不该低于 23MB",
            LogDiagnostics.EXPORT_MAX_BYTES >= 23 * mb
        )
    }

    /**
     * 2027-01-02 诊断包：头部 verbose 字节数比 zip 实际条目少 163 字节——生成头时队列里还有
     * 未落盘记录。collect() 必须先 forceFlush 再取文件长度，报告里的字节数才等于磁盘实际长度。
     */
    @Test
    fun collect_先flush再取verbose实际长度_报告字节数与磁盘一致() {
        val root = tempRoot()
        try {
            val context = contextWithExternalDir(root)
            AppLogger.setVerboseFileForTesting(true)
            AppLogger.v("pending-verbose-line-2027-01-02", "DiagnosticsFlushTest")
            val report = LogDiagnostics.collect(context)
            val verboseFile = File(root, "GoldVault/app.verbose.log")
            assertTrue("verbose 文件应已落盘", verboseFile.exists() && verboseFile.length() > 0L)
            assertEquals(
                "报告头里的 verbose 字节数必须等于 flush 后磁盘实际长度",
                verboseFile.length(),
                report.verboseLogBytes
            )
            assertEquals(1, report.verboseLogFileCount)
        } finally {
            root.deleteRecursively()
        }
    }

    // ---- clear()：崩溃报告删不掉 / 拿不到目录时必须如实返 false ----

    /**
     * 造一个「getExternalFilesDir 指向临时目录」的 Context，并把 AppLogger 也指到它。
     *
     * 必须同时 init AppLogger：`clear()` = 日志清理 **且** 崩溃报告清理，日志那侧
     * 在拿不到日志目录时返 false（外部存储不可用 = 无法确认），若不 init 就会让每条
     * 崩溃报告用例都因为日志侧 false 而失败，测不到崩溃报告那条路径。
     */
    private fun contextWithExternalDir(root: File): Context {
        val context = mockk<Context>(relaxed = true)
        every { context.applicationContext } returns context
        every { context.getExternalFilesDir(null) } returns root
        AppLogger.init(context, debug = false)
        return context
    }

    private fun tempRoot(): File = Files.createTempDirectory("gv-clear").toFile()

    /** object 级 appContext 必须复位，否则会串到别的测试类（AI_GUIDE §8） */
    @After
    fun tearDown() {
        AppLogger.resetForTesting()
    }

    /**
     * 目录都不存在（从没崩过）→ 按「没有崩溃报告 = 已清空」返 true。
     *
     * 这个目录只在首次崩溃时才 `mkdirs()`，从没崩过的用户这里本来就是空的；
     * 若因为「目录不在」判失败，用户会被永久卡在「仍在清理」的提示里。
     */
    @Test
    fun clear_崩溃报告目录不存在时算已清空() {
        val root = tempRoot()
        try {
            assertTrue(LogDiagnostics.clear(contextWithExternalDir(root)))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun clear_崩溃报告文件删掉后返回true且文件消失() {
        val root = tempRoot()
        try {
            val dir = File(root, "crash_reports").apply { mkdirs() }
            val crash = File(dir, "crash_1.log").apply { writeText("x") }
            assertTrue(LogDiagnostics.clear(contextWithExternalDir(root)))
            assertFalse("崩溃报告应已被删掉", crash.exists())
        } finally {
            root.deleteRecursively()
        }
    }

    /**
     * 删不掉时必须返 false —— 这正是修掉的 bug。
     *
     * 从前是 `runCatching { listFiles()?.forEach { it.delete() } }.isSuccess`：
     * `delete()` 的返回值被丢弃，删不掉也报成功，而 KDoc 承诺的正是「崩溃报告删不掉
     * 时返 false」。UI 拿到这个 true 就会 reload 并把旧崩溃报告再显示一遍。
     *
     * 用**非空子目录**构造确定性失败：`File.delete()` 对非空目录在所有平台都返 false，
     * 不依赖「文件被占用」这种 OS 相关的行为。
     */
    @Test
    fun clear_崩溃报告删不掉时返回false() {
        val root = tempRoot()
        try {
            val dir = File(root, "crash_reports").apply { mkdirs() }
            val sub = File(dir, "sub").apply { mkdirs() }
            File(sub, "crash_1.log").writeText("x")
            assertFalse(LogDiagnostics.clear(contextWithExternalDir(root)))
        } finally {
            AppLogger.resetForTesting()
            root.deleteRecursively()
        }
    }

    /**
     * **目录存在但列不出 → false**：`listFiles()` 返 null 不等于「空目录」。
     *
     * `File.listFiles()` 的 null 契约是「**不是目录 或 I/O 错误**」；「目录在但没文件」
     * 返的是**空数组**（走 `deleteFiles(emptyList())` 那条路）。把 null 当「真的空」
     * 正是这条 bug：外部存储中途卸载、路径被普通文件占、FUSE EIO 都会走到这里，
     * 却被报成「已清空」。
     *
     * 造法取最简：把 `crash_reports` 建成**普通文件** —— `listFiles()` 对非目录固定返
     * null，而 `exists()` 为 true，于是「目录在却列不出」这条分支被确定性命中，
     * 不依赖文件锁 / 只读属性这类跨平台不一致的行为。
     */
    @Test
    fun clear_崩溃报告路径是普通文件时返回false() {
        val root = tempRoot()
        try {
            val blocker = File(root, "crash_reports").apply { writeText("x") }
            assertTrue("前置条件：普通文件 exists() 必须为 true", blocker.exists())
            assertFalse(
                "目录在却列不出 = 读不到，不能报「已清空」",
                LogDiagnostics.clear(contextWithExternalDir(root))
            )
        } finally {
            root.deleteRecursively()
        }
    }

    /**
     * **外部存储不可用（`getExternalFilesDir` 返 null）→ false**，不能报「已清空」。
     *
     * 从前 `File(null, "crash_reports")` 退化成相对路径，`listFiles()` 返 null 而不是
     * 抛异常，被「null = 目录不存在 = 空」的规则当成清空成功 —— 「读不到」被谎报成
     * 「确实没有」。日志那侧同一条规则（见 AppLoggerTest 的同名用例）。
     */
    @Test
    fun clear_取不到外部存储时返回false() {
        val context = mockk<Context>(relaxed = true)
        every { context.applicationContext } returns context
        every { context.getExternalFilesDir(null) } returns null
        AppLogger.init(context, debug = false)
        assertFalse(LogDiagnostics.clear(context))
    }

    // ---------- buildViewerSource：日志页的「原始文本 + 轮次索引」 ----------

    /**
     * 多份轮转文件必须**拼成一份**再算索引。
     *
     * 这是日志页那次改造（join + buildRoundIndex 从组合期搬进 IO）的等价性依据：
     * 改成调 [LogDiagnostics.buildViewerSource] 之后，同一轮次的日志分散在两份文件里
     * 仍然要合并计数 —— 若哪天有人改成「每份文件各算一次索引再拼」，轮次就会重复出现。
     */
    @Test
    fun buildViewerSource_多份轮转文件拼成一份再算索引() {
        val report = report(logFiles = listOf(
            LogDiagnostics.LogFile(
                name = "app.log",
                content = "[轮次#12] 开始\n[轮次#12] 失败: 3 条"
            ),
            LogDiagnostics.LogFile(
                name = "app.log.1",
                content = "[轮次#12] 跳过: 2 条\n[轮次#11] 失败: 1 条"
            )
        ))
        val source = LogDiagnostics.buildViewerSource(report)
        // 拼接口径：文件之间用单个换行连接，顺序即 report.logFiles 的顺序（新的在前）
        assertEquals(
            "[轮次#12] 开始\n[轮次#12] 失败: 3 条\n" +
                "[轮次#12] 跳过: 2 条\n[轮次#11] 失败: 1 条",
            source.rawLog
        )
        // 同一轮次跨文件合并：12 轮共 3 行（1 失败 + 1 跳过 + 1 普通），11 轮 1 行（1 失败）
        assertEquals(2, source.roundIndex.size)
        val r12 = source.roundIndex.first { it.roundId == 12 }
        assertEquals(3, r12.lines)
        assertEquals(1, r12.failures)
        assertEquals(1, r12.skips)
        val r11 = source.roundIndex.first { it.roundId == 11 }
        assertEquals(1, r11.lines)
        assertEquals(1, r11.failures)
        assertEquals(0, r11.skips)
    }

    @Test
    fun buildViewerSource_没有轮转文件时退化成appLog() {
        // 旧版 Report 只有 appLog（logFiles 默认空）：界面仍要能给出轮次索引
        val source = LogDiagnostics.buildViewerSource(report(appLog = "[轮次#7] 失败: 1 条"))
        assertEquals("[轮次#7] 失败: 1 条", source.rawLog)
        assertEquals(7, source.roundIndex.single().roundId)
        assertEquals(1, source.roundIndex.single().failures)
    }

    @Test
    fun buildViewerSource_report为null时返回空且不抛() {
        // 首次进入还没加载完：给空文本与空索引，界面按「无轮次」渲染（不显示轮次条），
        // 而不是让调用方去判空 report
        val source = LogDiagnostics.buildViewerSource(null)
        assertEquals("", source.rawLog)
        assertTrue(source.roundIndex.isEmpty())
    }

    @Test
    fun buildViewerSource_索引与原文一致_点某一轮过滤能对上() {
        // 索引必须描述「界面上显示的那份文本」：用 buildViewerSource 的 rawLog 反查
        // 索引里的轮次号，每一行的轮次必须真的出现在那份文本里
        val report = report(logFiles = listOf(
            LogDiagnostics.LogFile(name = "app.log", content = "[轮次#3] 失败: 1 条"),
            LogDiagnostics.LogFile(name = "app.log.1", content = "[轮次#9] 跳过: 1 条")
        ))
        val source = LogDiagnostics.buildViewerSource(report)
        source.roundIndex.forEach { entry ->
            assertTrue(
                "索引里的轮次 #${entry.roundId} 必须在 rawLog 里出现",
                source.rawLog.contains("[轮次#${entry.roundId}]")
            )
            assertEquals(
                "按该轮次过滤出的行数必须与索引里的 lines 一致",
                entry.lines,
                source.rawLog.lineSequence().count { it.contains("[轮次#${entry.roundId}]") }
            )
        }
    }

    // ---------- 导出产物：正文必须真的写进文件（2026-12-22 只有 90 字节提示语的事故） ----------

    /**
     * **文本导出产物**必须含：报告头 + 排障摘要 + 设备状态 + 日志正文。
     *
     * 事故回放：真机从「分享给我排查」拿到 90 字节 txt，只有旧版 share() 塞进 `EXTRA_TEXT`
     * 的那句隐私提示（30 个汉字 = UTF-8 90 字节），正文全没有。导出文件本身是完好的，
     * 是分享 Intent 同时带文本与附件、被文本类接收方当纯文本保存（见
     * [文件分享Intent只挂附件_不得带EXTRA_TEXT顶掉正文]）。这条用例从**磁盘读回导出文件**，
     * 钉住「产物里必须有头部、状态与日志片段」——只测 composeReport 不够，还要覆盖
     * 文件名生成、原子落盘与临时目录写入这一整段。
     */
    @Test
    fun 文本导出产物必须包含状态头_排障摘要_设备状态与日志片段() {
        val dir = tempRoot()
        try {
            val appLog = File(dir, "app.log").apply {
                writeText(
                    "[2026-12-22 10:00:00.000+08:00] [INFO/StockDataManager] 同步-正文标记-APP\n" +
                        "[2026-12-22 10:00:01.000+08:00] [ERROR/CrashHandler] 炸了-标记-CRASH\n"
                )
            }
            val (logFiles, omitted) = LogDiagnostics.collectLogFiles(listOf(appLog))
            val report = report(
                appLog = logFiles.first().content,
                logFiles = logFiles,
                omittedLogBytes = omitted,
                crashes = listOf("crash_001.log" to "java.lang.RuntimeException: 标记崩溃"),
                deviceState = "数据源: 新浪财经=正常 · 腾讯=熔断中\n币安主机: 可用",
                verboseLogFileCount = 1
            )
            val outDir = File(dir, "exports")
            val out = LogDiagnostics.writeTextReport(
                dir = outDir,
                report = report,
                envInfo = "金库 1.0.0(11) · Test · Android 15(API 35)",
                timestampMillis = 1_766_000_000_123L
            )

            val text = out.readText()
            assertTrue("导出文件必须落在指定目录: ${out.absolutePath}", out.parentFile == outDir && out.exists())
            assertTrue(
                "文件名应沿用 goldvault_diagnostics_ 前缀: ${out.name}",
                out.name.startsWith("goldvault_diagnostics_") && out.name.endsWith(".txt")
            )
            // 旧事故的产物是 90 字节的单行提示；完整报告至少有头部 + 状态 + 日志
            assertTrue("产物不能退化成一小段提示（实际 ${out.length()} 字节）", out.length() > 500)
            assertTrue("缺报告头: $text", text.contains("=== 金库诊断报告 ==="))
            assertTrue("缺环境信息: $text", text.contains("金库 1.0.0(11) · Test · Android 15(API 35)"))
            assertTrue("缺排障摘要头: $text", text.contains("--- 排障摘要"))
            assertTrue(
                "缺设备状态快照: $text",
                text.contains("--- 设备状态快照 ---") && text.contains("新浪财经=正常")
            )
            assertTrue("缺日志片段: $text", text.contains("同步-正文标记-APP"))
            assertTrue("缺崩溃前日志行: $text", text.contains("炸了-标记-CRASH"))
            assertTrue("缺日志文件分段头: $text", text.contains("########## app.log ##########"))
            assertTrue("缺崩溃报告正文: $text", text.contains("标记崩溃"))
            assertTrue("缺 VERBOSE 通道说明: $text", text.contains("详细流水: 1 份 app.verbose.log"))
            assertFalse(
                "不能只剩一句隐私提示（这正是 90 字节事故的产物形态）",
                text.trim() == "金库诊断报告（含个人资产数据与完整流水，请只发给可信任的人）"
            )
        } finally {
            dir.deleteRecursively()
        }
    }

    /**
     * **zip 诊断包**必须含：device.txt（状态头 + 环境 + 设备状态）、两个日志通道、崩溃报告。
     *
     * 用户可能点的是同一个分享流程里的 zip 入口；这里覆盖「文件收集 → 打包」这段纯磁盘逻辑，
     * 断言 zip 能正常打开且每个条目都有实际内容（不是空壳）。
     */
    @Test
    fun zip诊断包必须包含设备头_双通道日志与崩溃报告() {
        val dir = tempRoot()
        try {
            val appLog = File(dir, "app.log").apply { writeText("主线日志-标记-APP\n") }
            val verboseLog = File(dir, "app.verbose.log").apply { writeText("详细流水-标记-VERBOSE\n") }
            val crash = File(dir, "crash_20261222_100000_123.log")
                .apply { writeText("崩溃堆栈-标记-CRASH\n") }
            val target = File(dir, "diagnostics_test.zip")
            val report = report(
                appLog = appLog.readText(),
                logFiles = listOf(LogDiagnostics.LogFile("app.log", appLog.readText())),
                verboseLogFileCount = 1,
                deviceState = "币安主机: 可用"
            )
            val header = LogDiagnostics.buildZipHeader(
                envInfo = "金库 1.0.0(11)",
                report = report,
                generatedAt = LocalDateTime.of(2026, 12, 22, 10, 0, 0),
                zoneId = "Asia/Shanghai"
            )
            LogDiagnostics.writeZipReport(
                target = target,
                header = header,
                logFiles = listOf(appLog, verboseLog),
                crashFiles = listOf(crash)
            )

            assertTrue("zip 必须非空: ${target.length()}", target.length() > 200)
            ZipFile(target).use { zip ->
                val names = zip.entries().asSequence().map { it.name }.toSet()
                assertEquals(
                    "zip 条目集合必须完整（设备头 + 双通道日志 + 崩溃报告）",
                    setOf(
                        "device.txt",
                        "logs/app.log",
                        "logs/app.verbose.log",
                        "crash_reports/crash_20261222_100000_123.log"
                    ),
                    names
                )
                val deviceText = zip.readEntryText("device.txt")
                assertTrue("device.txt 缺状态头: $deviceText", deviceText.contains("=== 金库诊断包 ==="))
                assertTrue("device.txt 缺环境: $deviceText", deviceText.contains("金库 1.0.0(11)"))
                assertTrue("device.txt 缺设备状态: $deviceText", deviceText.contains("币安主机: 可用"))
                assertTrue(
                    "app.log 正文缺失",
                    zip.readEntryText("logs/app.log").contains("主线日志-标记-APP")
                )
                assertTrue(
                    "app.verbose.log 正文缺失",
                    zip.readEntryText("logs/app.verbose.log").contains("详细流水-标记-VERBOSE")
                )
                assertTrue(
                    "崩溃报告正文缺失",
                    zip.readEntryText("crash_reports/crash_20261222_100000_123.log")
                        .contains("崩溃堆栈-标记-CRASH")
                )
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun zip里读不到的文件只跳过_其余仍完整入包() {
        val dir = tempRoot()
        try {
            val appLog = File(dir, "app.log").apply { writeText("仍要在包里") }
            val missing = File(dir, "已删除.log")
            val target = File(dir, "partial.zip")
            LogDiagnostics.writeZipReport(
                target = target,
                header = "header",
                logFiles = listOf(missing, appLog),
                crashFiles = emptyList()
            )
            ZipFile(target).use { zip ->
                val names = zip.entries().asSequence().map { it.name }.toSet()
                assertEquals(setOf("device.txt", "logs/app.log"), names)
                assertTrue(zip.readEntryText("logs/app.log").contains("仍要在包里"))
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    /**
     * **分享 Intent 回归**：文件分享只挂附件（EXTRA_STREAM + ClipData），不得带 EXTRA_TEXT。
     *
     * 这就是 90 字节事故的直接根因：c9f84ab6 在 [share] / [shareZip] 里加了 EXTRA_TEXT 当
     * 隐私提示，文本类接收方把 EXTRA_TEXT 存成 .txt 并丢掉 EXTRA_STREAM 附件，用户拿到的
     * 文件里只有那句提示。隐私提示必须留在 chooser 标题 / ClipData label。
     */
    @Test
    fun 文件分享Intent只挂附件_不得带EXTRA_TEXT顶掉正文() {
        val context = mockk<Context>(relaxed = true)
        val uri = mockk<Uri>(relaxed = true)
        listOf(
            LogDiagnostics.textShareSpec(),
            LogDiagnostics.zipShareSpec()
        ).forEach { spec ->
            val intent = mockk<Intent>(relaxed = true)
            LogDiagnostics.populateFileShareIntent(intent, context, uri, spec)

            verify(exactly = 1) { intent.putExtra(Intent.EXTRA_STREAM, uri) }
            verify(exactly = 0) { intent.putExtra(Intent.EXTRA_TEXT, any<String>()) }
            assertTrue(
                "隐私提示要留在 chooser 标题: ${spec.chooserTitle}",
                spec.chooserTitle.contains("含个人资产数据与完整流水")
            )
            assertTrue(
                "隐私提示要留在 ClipData label: ${spec.clipLabel}",
                spec.clipLabel.contains("含个人资产数据与完整流水")
            )
        }
        assertEquals("text/plain", LogDiagnostics.textShareSpec().mimeType)
        assertEquals("application/zip", LogDiagnostics.zipShareSpec().mimeType)
    }

    private fun ZipFile.readEntryText(name: String): String {
        val entry = getEntry(name) ?: error("zip 里没有条目 $name")
        return getInputStream(entry).use { it.readBytes().toString(Charsets.UTF_8) }
    }
}
