package com.example.stockdiary.utils

import android.content.Context
import android.content.SharedPreferences
import com.example.stockdiary.network.awaitResponse
import io.mockk.every
import io.mockk.mockk
import java.io.File
import java.net.SocketTimeoutException
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Request
import okhttp3.Response
import okio.Timeout
import java.util.concurrent.Callable
import java.util.concurrent.FutureTask
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [AppLogger.trimToLastLines] 的回归。
 *
 * 它是把日志文件截到「最后 N 行」的核心（[AppLogger.trimLogFile] 流式单遍调用它）。
 * 一个定长滑动窗口，保证只保留尾部、内存上限 N 行。截断错了会直接丢排障线索。
 */
class AppLoggerTest {

    /** object 级 appContext 必须复位，否则会串到别的测试类（AI_GUIDE §8） */
    @After
    fun tearDown() {
        AppLogger.resetForTesting()
    }

    @Test
    fun trimToLastLines_低于上限原样返回且补末尾换行() {
        val r = AppLogger.trimToLastLines(listOf("a", "b", "c").asSequence(), 10)
        assertEquals("a\nb\nc\n", r)
    }

    @Test
    fun trimToLastLines_正好等于上限() {
        val r = AppLogger.trimToLastLines(listOf("a", "b", "c").asSequence(), 3)
        assertEquals("a\nb\nc\n", r)
    }

    @Test
    fun trimToLastLines_超过上限只保留尾部() {
        val r = AppLogger.trimToLastLines(listOf("a", "b", "c", "d", "e").asSequence(), 2)
        assertEquals("d\ne\n", r)
    }

    @Test
    fun trimToLastLines_空序列返回空串() {
        val r = AppLogger.trimToLastLines(emptyList<String>().asSequence(), 5)
        assertEquals("", r)
    }

    @Test
    fun trimToLastLines_上限为0返回空串() {
        val r = AppLogger.trimToLastLines(listOf("a", "b").asSequence(), 0)
        assertEquals("", r)
    }

    @Test
    fun trimToLastLines_大量只保留尾部不爆内存() {
        // 10000 行只保留最后 3 行：验证滑动窗口不会把全部行都留在内存里
        val n = 10000
        val seq = (1..n).map { "line$it" }.asSequence()
        val r = AppLogger.trimToLastLines(seq, 3)
        assertEquals("line9998\nline9999\nline10000\n", r)
    }

    // ---- 轮转与保留窗口（Stage A）----

    private fun tempDir(): File = Files.createTempDirectory("applog-test").toFile()

    @Test
    fun prepareLogFile_未超上限不轮转() {
        val dir = tempDir()
        val log = File(dir, "app.log").apply { writeText("x".repeat(100)) }

        AppLogger.prepareLogFile(log)

        assertTrue(log.exists())
        assertFalse(File(dir, "app.log.1").exists())
    }

    @Test
    fun prepareLogFile_超过8MB轮转为app_log_1() {
        val dir = tempDir()
        val log = File(dir, "app.log").apply { writeText("x".repeat(AppLogger.MAX_FILE_BYTES.toInt())) }

        AppLogger.prepareLogFile(log)

        // 活跃文件被改名归档，原路径不再存在（下次追加会重新创建）
        assertFalse(log.exists())
        assertTrue(File(dir, "app.log.1").exists())
    }

    @Test
    fun rotateLogFiles_保留四份并丢弃最旧() {
        val dir = tempDir()
        // 预置 .1/.2/.3，各自内容标记，便于验证后移顺序
        listOf(1, 2, 3).forEach { i -> File(dir, "app.log.$i").writeText("old$i") }
        val log = File(dir, "app.log").apply { writeText("newest") }

        assertTrue(AppLogger.rotateLogFiles(log))

        // 最新的落到 .1，原来的 .1→.2、.2→.3，原来的 .3 被删除（总保留 4 份）
        assertEquals("newest", File(dir, "app.log.1").readText())
        assertEquals("old1", File(dir, "app.log.2").readText())
        assertEquals("old2", File(dir, "app.log.3").readText())
        assertFalse(File(dir, "app.log.4").exists())
    }

    @Test
    fun rotateLogFiles_归档文件按行数兜底裁剪() {
        val dir = tempDir()
        val over = AppLogger.MAX_LOG_LINES + 5
        val log = File(dir, "app.log").apply {
            writeText((1..over).joinToString("\n", postfix = "\n") { "line$it" })
        }

        assertTrue(AppLogger.rotateLogFiles(log))

        val archived = File(dir, "app.log.1")
        val lines = archived.readLines()
        assertEquals(AppLogger.MAX_LOG_LINES, lines.size)
        // 保留的是尾部：最早的行被裁掉、最后一行仍在
        assertEquals("line6", lines.first())
        assertEquals("line$over", lines.last())
    }

    @Test
    fun rotateLogFiles_行数未超上限时原样归档() {
        val dir = tempDir()
        val log = File(dir, "app.log").apply { writeText("a\nb\n") }

        assertTrue(AppLogger.rotateLogFiles(log))

        assertEquals("a\nb\n", File(dir, "app.log.1").readText())
    }

    // ---- 时间戳必须逐条对应入队时刻 ----
    //
    // 回归背景：真机诊断 51602 行日志只有 8168 个唯一时间戳，最夸张一次 1000 行
    // 共用同一毫秒 —— 因为旧实现是「写盘线程给整批取一次时间」。同批内的先后顺序、
    // 每步耗时全部失真，而 OkHttp 行本身写着 411ms。

    private fun record(level: String, message: String, epochMillis: Long): AppLogger.LogRecord =
        AppLogger.LogRecord(level = level, tag = "Test", message = message, epochMillis = epochMillis)

    @Test
    fun allocateTimestamps_跨毫秒逐条递增且与入队顺序一致() {
        val base = 1_763_000_000_000L
        val records = listOf(
            record("DEBUG", "a", base),
            record("DEBUG", "b", base + 1),
            record("DEBUG", "c", base + 2),
        )

        val timestamps = AppLogger.allocateTimestamps(records)

        assertEquals(3, timestamps.size)
        assertEquals("三条不同毫秒必须得到三个不同时间戳", 3, timestamps.toSet().size)
        // 固定格式 `yyyy-MM-dd HH:mm:ss.SSS` 的字典序即时间序
        assertTrue(timestamps[0] < timestamps[1])
        assertTrue(timestamps[1] < timestamps[2])
    }

    @Test
    fun allocateTimestamps_同一毫秒复用_但顺序仍与记录一一对应() {
        val base = 1_763_000_000_000L
        // 故意乱序：第二条比第一条早 500ms，证明不是「整批取一个值」
        val records = listOf(
            record("DEBUG", "later", base + 500),
            record("DEBUG", "earlier", base),
            record("DEBUG", "same-as-later", base + 500),
        )

        val timestamps = AppLogger.allocateTimestamps(records)

        assertEquals(3, timestamps.size)
        assertEquals(timestamps[0], timestamps[2])
        assertTrue("第 2 条记录更早，其时间戳必须更小", timestamps[1] < timestamps[0])
    }

    @Test
    fun allocateTimestamps_一千条不退化成一整批同一时间戳() {
        // 旧实现下这里只会有 1 个唯一值
        val base = 1_763_000_000_000L
        val records = (1..1000).map { record("DEBUG", "line$it", base + it) }

        val timestamps = AppLogger.allocateTimestamps(records)

        assertEquals(1000, timestamps.size)
        assertEquals("1000 条各差 1ms 必须有 1000 个唯一时间戳", 1000, timestamps.toSet().size)
    }

    @Test
    fun allocateTimestamps_空列表返回空() {
        assertTrue(AppLogger.allocateTimestamps(emptyList()).isEmpty())
    }

    @Test
    fun formatEpochMillis_格式为yyyy_MM_dd_HH_mm_ss_SSS_带时区偏移() {
        val formatted = AppLogger.formatEpochMillis(1_763_000_000_123L)
        // 2026-12-21 起带 `+08:00` 这样的时区偏移：日志里只有本地时间时，
        // 与服务器时间/另一份日志对齐全靠猜，偏移让一切可逆。
        assertTrue(
            "实际输出: $formatted",
            Regex("""^\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}\.\d{3}[+-]\d{2}:\d{2}$""").matches(formatted)
        )
    }

    // ---- clearLog 的「已清空 vs 仍在排队」语义 ----

    /**
     * 超时必须返回 false 且**不抛**。
     *
     * 用未启动的 [FutureTask] 构造「必然未完成」的任务：直接断言 `clearLog(0)` 的布尔值是
     * 竞态的（清理任务可能在 `get()` 之前就跑完，测试会偶发飘红），所以确定性覆盖
     * 放在这个注入了 Future 的入口上。
     */
    @Test
    fun clearLogAwaiting_超时返回false且不抛异常() {
        val notStarted = FutureTask(Callable { true })   // 只构造不 run：state 恒为 NEW
        assertFalse(AppLogger.clearLogAwaiting(notStarted, 0))
    }

    /** 任务在等待期内跑完、且删干净，才算「已确认清空」 */
    @Test
    fun clearLogAwaiting_任务完成返回true() {
        val done = FutureTask(Callable { true }).apply { run() }
        assertTrue(AppLogger.clearLogAwaiting(done, 1))
    }

    /**
     * 任务跑完但自我汇报「没删净」时必须透传 false。
     *
     * 这正是修掉的那个 bug：从前 `clearLogAwaiting` 只等 `get()` 返回就无条件写 true，
     * 于是 `delete()` 失败也会被当成「已确认清空」，UI 走 reload 又给用户看一遍旧日志。
     */
    @Test
    fun clearLogAwaiting_任务完成但删除失败返回false() {
        val done = FutureTask(Callable { false }).apply { run() }
        assertFalse(AppLogger.clearLogAwaiting(done, 1))
    }

    // ---- deleteFiles：删失败必须如实汇报 ----

    @Test
    fun deleteFiles_全部删掉返回true且文件消失() {
        val dir = Files.createTempDirectory("goldvault-del").toFile()
        try {
            val files = (0..2).map { File(dir, "app.log.$it").apply { writeText("x") } }
            assertTrue(AppLogger.deleteFiles(files))
            files.forEach { assertFalse("应已删除: ${it.name}", it.exists()) }
        } finally {
            dir.deleteRecursively()
        }
    }

    /**
     * `delete()` 返回 false 必须记 false（修前的实现把返回值丢了，永远报成功）。
     *
     * 用「不存在的路径」构造确定性失败：`File.delete()` 对不存在的路径固定返回 false，
     * 不依赖文件锁/只读属性这类跨平台不一致的行为。
     */
    @Test
    fun deleteFiles_删除失败返回false() {
        val dir = Files.createTempDirectory("goldvault-del-fail").toFile()
        try {
            val ghost = File(dir, "gone.log")   // 从未创建 → delete() 必返 false
            assertFalse(AppLogger.deleteFiles(listOf(ghost)))
        } finally {
            dir.deleteRecursively()
        }
    }

    /** 一个删不掉不能拖累其余：成功的照样删掉，整体仍报 false */
    @Test
    fun deleteFiles_部分失败仍尽力删完其余() {
        val dir = Files.createTempDirectory("goldvault-del-mixed").toFile()
        try {
            val real = File(dir, "app.log").apply { writeText("x") }
            val ghost = File(dir, "gone.log")
            assertFalse(AppLogger.deleteFiles(listOf(ghost, real)))
            assertFalse("能删的仍要删掉，不能中途 return", real.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    /**
     * 端到端冒烟：日志目录可用、目录里没有残留文件 → 真跑一次清空必须收敛到 true
     * （2 秒远远够），且**任何情况下都不抛**。
     *
     * 必须显式 init 一个指向临时目录的 Context：从前这条用例靠的是「appContext 为
     * null → 没文件可删 → 空集合恒真 → true」，而那恰恰是修掉的 bug（拿不到目录被
     * 报成已确认清空）。现在「目录在、没文件」才是真的空，「拿不到目录」见下一条。
     */
    @Test
    fun clearLog_目录可用且为空时返回true_零超时也不抛() {
        val root = Files.createTempDirectory("goldvault-clear-ok").toFile()
        try {
            AppLogger.init(contextWithFilesDir(root), debug = false)
            assertTrue(AppLogger.clearLog())
            // 零超时只验证「不抛」：是否已完成取决于线程调度，断言布尔会引入 flaky
            AppLogger.clearLog(0)
        } finally {
            AppLogger.resetForTesting()
            root.deleteRecursively()
        }
    }

    /**
     * **拿不到日志目录 = 无法确认 = false**（外部存储未挂载时 `getExternalFilesDir` 返 null）。
     *
     * 这条钉住的正是「空集合恒真」：拿不到目录时 `getLogFiles()` 返 null（读不到），
     * 从前它折成 emptyList()，`deleteFiles(emptyList())` 空转返 true，于是 clearLog
     * 报「已确认清空」，调用方提示清空成功、reload 又把旧日志显示一遍。
     */
    @Test
    fun clearLog_取不到日志目录时返回false() {
        try {
            AppLogger.init(contextWithFilesDir(null), debug = false)
            assertFalse(AppLogger.clearLog())
        } finally {
            AppLogger.resetForTesting()
        }
    }

    /** `getExternalFilesDir` 指向一个「无法在其下建目录」的路径（父级是文件）→ 同样算拿不到目录 */
    @Test
    fun clearLog_日志目录无法创建时返回false() {
        val root = Files.createTempDirectory("goldvault-clear-nodir").toFile()
        try {
            // parent 是个普通文件 → File(parent, "GoldVault").mkdirs() 必失败
            val blocker = File(root, "not-a-dir").apply { writeText("x") }
            AppLogger.init(contextWithFilesDir(blocker), debug = false)
            assertFalse(AppLogger.clearLog())
        } finally {
            AppLogger.resetForTesting()
            root.deleteRecursively()
        }
    }

    /**
     * **日志目录被同名普通文件占住 → false**（`exists()` 为 true 但不是目录）。
     *
     * 只判 `exists()` 的实现会放行：文件存在 → 不 `mkdirs()` → 把普通文件当目录返回，
     * 随后 `list()` 对非目录返 null，null 再被折成空列表就成了「已确认清空」。
     * 这与上一条不同：上一条是 `mkdirs()` 直接失败，这一条路径**能通过 `exists()` 检查**。
     */
    @Test
    fun clearLog_日志目录被普通文件占住时返回false() {
        val root = Files.createTempDirectory("goldvault-clear-isdir").toFile()
        try {
            // GoldVault 建成普通文件：exists() = true、isDirectory = false
            File(root, "GoldVault").writeText("x")
            AppLogger.init(contextWithFilesDir(root), debug = false)
            assertFalse("exists() 为 true 但不是目录，必须算拿不到目录", AppLogger.clearLog())
        } finally {
            AppLogger.resetForTesting()
            root.deleteRecursively()
        }
    }

    /**
     * `getLogFiles()` 的 null 语义：「读不到」不能折成「空列表」。
     *
     * 目录可用且没文件 → **空列表**（真的空，`clearLog` 据此返 true）；
     * 目录列不出（不是目录）→ **null**（读不到，调用方不得据此断言「已清空」）。
     */
    @Test
    fun getLogFiles_真的空返空列表_读不到返null() {
        val root = Files.createTempDirectory("goldvault-listfiles").toFile()
        try {
            AppLogger.init(contextWithFilesDir(root), debug = false)
            val empty = AppLogger.getLogFiles()
            assertNotNull("目录可用、确实没文件时应返空列表而不是 null", empty)
            assertTrue("确实没文件 = 真的空", empty!!.isEmpty())

            // 把目录换成同名普通文件 → list() 返 null = 读不到
            File(root, "GoldVault").deleteRecursively()
            File(root, "GoldVault").writeText("x")
            assertNull("列不出 = 读不到，必须返 null", AppLogger.getLogFiles())
        } finally {
            AppLogger.resetForTesting()
            root.deleteRecursively()
        }
    }

    /** 造一个 `getExternalFilesDir` 返 [dir] 的 Context；`applicationContext` 也要指回自己 */
    private fun contextWithFilesDir(dir: File?): Context {
        val context = mockk<Context>(relaxed = true)
        every { context.applicationContext } returns context
        every { context.getExternalFilesDir(null) } returns dir
        // VERBOSE 落盘开关落在 SharedPreferences（默认 true）。relaxed mock 的
        // getBoolean 恒返 false，不显式桩的话「默认开」这条语义在测试里会被悄悄反转。
        val prefs = mockk<SharedPreferences>(relaxed = true)
        every { prefs.getBoolean(any(), true) } returns true
        every { context.getSharedPreferences(any(), any()) } returns prefs
        return context
    }

    // ---- VERBOSE 的落盘开关 ----
    //
    // 回归背景（2026-12-21）：从前 isVerboseFile 是 debug 的镜像，release 一行 VERBOSE 都不写，
    // 于是真机上「逐请求 / 逐标的」的上下文永远缺失。现在 release 也落盘，但写**独立文件**
    // app.verbose.log（独立 8MB×2 配额）；d/i/w/e 的落盘语义与写向 app.log 一个字都不能变。

    /** 跑完 init + [block] 后读回 (app.log, app.verbose.log)；目录临时、用例结束即删 */
    private fun withLogFile(debug: Boolean, block: () -> Unit): Pair<String, String> {
        val root = Files.createTempDirectory("applog-verbose").toFile()
        return try {
            AppLogger.init(contextWithFilesDir(root), debug = debug)
            block()
            AppLogger.forceFlush()
            val dir = File(root, "GoldVault")
            fun read(name: String) = File(dir, name).let { if (it.exists()) it.readText() else "" }
            read("app.log") to read("app.verbose.log")
        } finally {
            AppLogger.resetForTesting()
            root.deleteRecursively()
        }
    }

    @Test
    fun v_开关关闭时一行都不落盘() {
        val (main, verbose) = withLogFile(debug = false) {
            AppLogger.setVerboseFileForTesting(false)
            AppLogger.v("逐标的成功流水 line", "VerboseTag")
        }
        // 两个通道都要干净：VERBOSE 行只能进 app.verbose.log，绝不能漏进主线
        assertFalse("VERBOSE 关闭时不得写进 app.log，实际内容:\n$main", main.contains("逐标的成功流水 line"))
        assertFalse("VERBOSE 关闭时不得写进 app.verbose.log", verbose.contains("逐标的成功流水 line"))
        assertFalse("不得以 DEBUG 身份落盘", main.contains("[DEBUG/VerboseTag]"))
    }

    @Test
    fun v_开关打开时写进独立的verbose文件而不是app_log() {
        val (main, verbose) = withLogFile(debug = false) {
            // debug=false（release 口径）也必须落盘：这正是 2026-12-21 改的那条
            AppLogger.v("逐标的成功流水 line", "VerboseTag")
        }
        assertTrue(
            "VERBOSE 必须落进 app.verbose.log，实际内容:\n$verbose",
            verbose.contains("[VERBOSE/VerboseTag] 逐标的成功流水 line")
        )
        assertFalse(
            "VERBOSE 不得再挤占 app.log 的主线，实际内容:\n$main",
            main.contains("[VERBOSE/VerboseTag]")
        )
    }

    /**
     * 降噪的底线：**d() 的落盘行为不受 VERBOSE 开关影响**。
     *
     * 用户排查分红问题全靠 FundAPI / FundDividendApi 的 DEBUG，一旦 v() 的实现
     * 顺手给 d() 加了过滤，那些日志会静默消失，而且没有任何报错。
     */
    @Test
    fun d_落盘行为不受verbose开关影响() {
        val (main, _) = withLogFile(debug = true) {
            AppLogger.setVerboseFileForTesting(false)   // 即使 VERBOSE 关着
            AppLogger.d("DEBUG 仍须落盘", "DebugTag")
        }
        assertTrue("VERBOSE 关闭不得牵连 DEBUG，实际内容:\n$main", main.contains("[DEBUG/DebugTag] DEBUG 仍须落盘"))
    }

    /** `init(debug=…)` **不再**决定 VERBOSE 落盘：release 也写，默认开（2026-12-21） */
    @Test
    fun init_不再把verbose落盘绑到debug上() {
        val root = Files.createTempDirectory("applog-verbose-init").toFile()
        try {
            AppLogger.init(contextWithFilesDir(root), debug = true)
            assertTrue("debug=true 默认开启 VERBOSE 落盘", AppLogger.isVerboseFileForTesting())

            AppLogger.init(contextWithFilesDir(root), debug = false)
            assertTrue("debug=false（release）也必须默认开启", AppLogger.isVerboseFileForTesting())
        } finally {
            AppLogger.resetForTesting()
            root.deleteRecursively()
        }
    }

    /** [AppLogger.resetForTesting] 必须把开关也复位，否则用例互相串味且取决于执行顺序 */
    @Test
    fun resetForTesting_复位verbose落盘开关() {
        AppLogger.setVerboseFileForTesting(false)
        AppLogger.resetForTesting()
        assertTrue("出厂默认 = 开", AppLogger.isVerboseFileForTesting())
    }

    /**
     * 2027-01-02 诊断包：行情高峰 4 次队列溢出共丢 26 行。
     * 旧上限 1000 + 2s flush 窗口下，短时间 1500 条必然丢最旧；新口径必须全部落盘且不出现溢出 WARN。
     */
    @Test
    fun 爆发入队超过旧上限一千条_全部落盘且无溢出告警() {
        val total = 1500
        val (main, _) = withLogFile(debug = false) {
            repeat(total) { index -> AppLogger.i("burst-line-$index", "BurstTag") }
        }
        val written = main.lineSequence().count { it.contains("burst-line-") }
        assertEquals("1500 条爆发日志必须一行不少", total, written)
        assertTrue("第一条也不能被丢", main.contains("burst-line-0"))
        assertTrue("最后一条必须在", main.contains("burst-line-${total - 1}"))
        assertFalse("正常爆发不应触发队列溢出告警:\n$main", main.contains("队列溢出丢弃"))
    }

    /** 硬截止触发时必须在 app.log 留下带「硬截止触发」与 URL 的 WARN，便于真机核验。 */
    @Test
    fun 硬截止触发时落盘明确的硬截止日志与URL() {
        val root = Files.createTempDirectory("applog-hard-deadline").toFile()
        try {
            AppLogger.init(contextWithFilesDir(root), debug = false)
            val call = object : Call {
                @Volatile private var canceled = false
                private val release = CountDownLatch(1)
                private val request = Request.Builder()
                    .url("https://fundf10.eastmoney.com/FundArchivesDatas.aspx?type=jjcc&code=007014")
                    .build()
                override fun request(): Request = request
                override fun execute(): Response {
                    release.await(5, TimeUnit.SECONDS)
                    throw java.io.IOException("Canceled")
                }
                override fun enqueue(responseCallback: Callback) = Unit
                override fun cancel() {
                    canceled = true
                    release.countDown()
                }
                override fun isCanceled(): Boolean = canceled
                override fun isExecuted(): Boolean = false
                override fun timeout(): Timeout = Timeout()
                override fun clone(): Call = this
            }
            val error = runBlocking { runCatching { call.awaitResponse(120L) }.exceptionOrNull() }
            AppLogger.forceFlush()
            val log = File(root, "GoldVault/app.log").let {
                if (it.exists()) it.readText() else ""
            }
            assertTrue("超时应转成 SocketTimeoutException", error is SocketTimeoutException)
            assertTrue("日志必须出现「硬截止触发」:\n$log", log.contains("硬截止触发"))
            assertTrue("日志必须带上触发硬截止的 URL:\n$log", log.contains("FundArchivesDatas"))
        } finally {
            AppLogger.resetForTesting()
            root.deleteRecursively()
        }
    }

    /** 队列容量与落盘节奏的口径护栏：容量必须远高于旧 1000，窗口必须短于旧 2s。 */
    @Test
    fun 日志队列容量与落盘窗口已调大调快() {
        assertTrue(
            "队列上限应至少 20000（旧 1000）",
            LogFileWriter.MAX_QUEUE_SIZE >= 20_000
        )
        assertTrue(
            "高水位应低于上限，提前触发落盘",
            LogFileWriter.QUEUE_HIGH_WATER_MARK in 1 until LogFileWriter.MAX_QUEUE_SIZE
        )
        assertTrue(
            "延迟落盘窗口应不超过 500ms（旧 2000ms）",
            LogFileWriter.FLUSH_INTERVAL_MS <= 500L
        )
    }

    /** 同一原因连续跳过 ≥10 只折叠成一行，并保留首尾明细（2026-12-21） */
    @Test
    fun skip_同原因连续跳过十只起折叠且保留首尾() {
        val (main, _) = withLogFile(debug = true) {
            repeat(12) { AppLogger.skip("停牌", "标的$it", "SkipTag") }
        }
        // 前 9 只仍各留一行，单只复核时能对上号
        assertTrue("第 1 只需单独成行:\n$main", main.contains("跳过 reason=停牌 标的0"))
        assertTrue("第 9 只仍需单独成行:\n$main", main.contains("跳过 reason=停牌 标的8"))
        // 第 10 只起折叠：不再逐只输出，折叠行保留首尾
        assertFalse("第 10 只应被折叠:\n$main", main.contains("跳过 reason=停牌 标的9"))
        assertTrue(
            "第 10 只应产出折叠行（首尾明细）:\n$main",
            main.contains("跳过折叠 reason=停牌 连续 10 只 首=标的0 尾=标的9")
        )
    }
}
