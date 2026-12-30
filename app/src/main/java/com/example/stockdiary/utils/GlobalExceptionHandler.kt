package com.example.stockdiary.utils

import com.example.stockdiary.common.DateFormats
import com.example.stockdiary.data.export.dedupedFileName
import com.example.stockdiary.data.export.fileNameStamp
import android.app.Application
import android.content.Context
import android.os.Build
import java.io.File
import java.io.FileOutputStream
import java.io.PrintWriter
import java.io.StringWriter
import java.time.LocalDateTime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler

object GlobalExceptionHandler {
    
    private var isInitialized = false
    private var defaultUncaughtExceptionHandler: Thread.UncaughtExceptionHandler? = null
    private var appContext: Context? = null
    private var onCrashListener: (() -> Unit)? = null
    
    /** 磁盘上最多保留这么多份崩溃报告（超出的在启动时由 [pruneCrashFiles] 删掉） */
    private const val MAX_CRASH_LOGS = 50
    
    fun initialize(application: Application, onCrash: (() -> Unit)? = null) {
        if (isInitialized) return
        
        appContext = application.applicationContext
        onCrashListener = onCrash
        
        defaultUncaughtExceptionHandler = Thread.getDefaultUncaughtExceptionHandler()
        
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            handleUncaughtException(thread, throwable)
        }
        
        isInitialized = true
        AppLogger.i("GlobalExceptionHandler 已初始化", "CrashHandler")
    }
    
    private fun handleUncaughtException(thread: Thread?, throwable: Throwable?) {
        if (throwable == null) {
            invokeDefaultHandler(thread, null)
            return
        }

        // 拼报告本身也要兜底：现场可能是 OOM / StackOverflow，构造字符串时再抛一次
        // 会直接冲出 handler、连 invokeDefaultHandler 都执行不到（表现为 ANR/黑屏）。
        val crashInfo = try {
            buildCrashInfo(thread, throwable)
        } catch (t: Throwable) {
            "=== Crash Report ===\nException: ${throwable::class.java.name}\n" +
                "(report build failed: ${t::class.java.name})"
        }
        saveCrashLog(crashInfo)

        // 把完整堆栈写入崩溃恢复状态，下次启动的恢复弹窗直接展示（listener 只记录一句概述，定位不了问题）
        try {
            CrashRecoveryManager.getInstance().recordCrash(crashInfo)
        } catch (t: Throwable) {
            AppLogger.e("记录崩溃详情失败", t, "CrashHandler")
        }

        AppLogger.e("未捕获异常: ${throwable.message}", throwable, "CrashHandler")

        // 崩溃堆栈必须**同步**落盘，再交给系统默认处理器。
        //
        // AppLogger.e 只是把这一行放进队列，由后台守护线程异步 flush；而
        // invokeDefaultHandler 紧接着就终止进程——那个线程几乎赢不了这场竞态，
        // 结果是「app.log 里永远看不到崩溃」，而用户拿到的日志恰恰主要是想看崩溃。
        //
        // 同一个竞态 CrashRecoveryManager.recordCrash 已经处理过（用 commit() 而非 apply()，
        // 注释里写了理由），这里补上 AppLogger 这一半。
        try {
            AppLogger.forceFlush()
        } catch (t: Throwable) {
            // 崩溃现场可能是 OOM / StackOverflow：落盘失败也绝不能卡住终止流程，
            // 否则表现会从「闪退」变成「ANR / 黑屏卡死」
        }

        // 交给系统默认处理器，让应用按正常流程终止，不掩盖崩溃信号
        invokeDefaultHandler(thread, throwable)
    }
    
    private fun buildCrashInfo(thread: Thread?, throwable: Throwable): String {
        val timestamp = LocalDateTime.now().format(DateFormats.ISO_DATETIME_MILLIS_FORMATTER)
        val writer = StringWriter()
        throwable.printStackTrace(PrintWriter(writer))

        return buildString {
            appendLine("=== Crash Report ===")
            appendLine("Time: $timestamp")
            appendLine("Thread: ${thread?.name ?: "Unknown"}")
            appendLine("App Version: ${getAppVersion()}")
            appendLine("Android Version: ${Build.VERSION.RELEASE}")
            appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL}")
            // 现场水位（2026-12-21）：崩在「内存不足」与崩在「空指针」的排查方向完全不同，
            // 而从前报告里连一行内存信息都没有，只能靠猜。下列取值本身要兜底——
            // ActivityManager 在 OOM 现场也可能抛（DeathObject 等），绝不能让它把报告打断。
            appendLine("Process Uptime: ${AppLogger.processUptimeSeconds()}s")
            appendLine("Current Page: ${AppLogger.currentPageForDiagnostics()}")
            appendMemoryWatermark()
            appendLine()
            appendLine("Exception: ${throwable::class.java.name}")
            // 崩溃报告会被用户主动分享：异常文案里的请求 URL 可能带 signature/token，先去 query 再落盘
            appendLine("Message: ${throwable.message?.let { AppLogger.sanitizeMessage(it) } ?: "null"}")
            appendLine()
            appendLine("Stack Trace:")
            appendLine(writer.toString())
            
            throwable.cause?.let { cause ->
                appendLine()
                appendLine("Caused by: ${cause::class.java.name}")
                appendLine("Message: ${cause.message?.let { AppLogger.sanitizeMessage(it) } ?: "null"}")
                val causeWriter = StringWriter()
                cause.printStackTrace(PrintWriter(causeWriter))
                appendLine(causeWriter.toString())
            }

            // 最近 50 行日志快照：崩溃前最后一段上下文（多半还没 async flush 到 app.log）
            appendLine()
            appendLine("Recent Log Tail:")
            val tail = try {
                AppLogger.recentQueuedLines(RECENT_LOG_TAIL_LINES)
            } catch (t: Throwable) {
                emptyList()
            }
            if (tail.isEmpty()) {
                appendLine("(内存队列已空：最近日志请见日志目录下 app.log 尾部)")
            } else {
                tail.forEach { appendLine(it) }
            }
            appendLine()
            // 说清边界：开发与用户都会以为「进了崩溃报告 = 所有异常都记了」，
            // 而 ANR（主线程阻塞）根本不抛未捕获异常，这份报告里永远不会有它。
            appendLine("Note: ANR 不经过本 handler（主线程阻塞不会抛未捕获异常），")
            appendLine("      需另看 /data/anr 或系统「应用无响应」记录。")
        }
    }

    /** 当前进程内存水位（崩溃报告头部用）：可用 / 低内存标志 / 系统阈值。 */
    private fun StringBuilder.appendMemoryWatermark() {
        // Runtime 口径兜底（无 Context 也能给个可用堆数字），ActivityManager 的
        // availMem/lowMemory/threshold 更贴近「系统会不会杀我」，优先用它。
        try {
            val runtime = Runtime.getRuntime()
            appendLine(
                "Heap: used=${(runtime.totalMemory() - runtime.freeMemory()) / MB}MB " +
                    "max=${runtime.maxMemory() / MB}MB"
            )
        } catch (t: Throwable) {
            // 现场取不到就不写，绝不让报告构建失败
        }
        try {
            val ctx = appContext ?: return
            val am = ctx.getSystemService(Context.ACTIVITY_SERVICE)
                as? android.app.ActivityManager ?: return
            val info = android.app.ActivityManager.MemoryInfo()
            am.getMemoryInfo(info)
            appendLine(
                "Memory: availMem=${info.availMem / MB}MB " +
                    "threshold=${info.threshold / MB}MB lowMemory=${info.lowMemory}"
            )
        } catch (t: Throwable) {
            // 同上：这是「补充证据」，不是必须项
        }
    }

    private const val MB = 1024L * 1024L

    /** 崩溃报告里附带的内存队列日志行数上限。 */
    private const val RECENT_LOG_TAIL_LINES = 50
    
    private fun saveCrashLog(crashInfo: String) {
        // 崩溃现场随时可能是 OOM / StackOverflow：这里 catch 的是 Throwable。
        // 只 catch Exception 的话，Error 会穿透到 handleUncaughtException，
        // 连 invokeDefaultHandler 都执行不到 —— 表现为 ANR/黑屏卡死而不是重启。
        try {
            val context = appContext ?: return
            // 外部存储不可用时退回应用内部 filesDir：外部目录不可见/未挂载时
            // 宁可落到用户暂时看不到的内部目录，也不能一份报告都不留。
            val crashFile = crashReportsDir(context)
                ?: File(context.filesDir, "crash_reports")
            if (!crashFile.exists()) crashFile.mkdirs()

            // 文件名必须**不覆盖已有报告**：旧命名只到秒，而「启动即崩」的循环里
            // App 崩 → 系统拉起 → 又崩，两次崩溃很容易落在同一秒，后一次会把前一次
            // 的报告覆盖掉 —— 排障时最需要恰恰是「第一次崩在哪」。
            // 探测失败（1000 个候选名全被占）就放弃本次落盘并记一条日志：
            // 宁可少一份，也不能在崩溃现场为了写日志死循环／把更早的报告覆盖掉。
            val name = crashFileName(System.currentTimeMillis()) { candidate ->
                File(crashFile, candidate).exists()
            }
            if (name == null) {
                AppLogger.w(
                    "崩溃报告文件名探测 $MAX_CRASH_NAME_ATTEMPTS 次全部撞名，放弃本次落盘",
                    "CrashHandler"
                )
                return
            }
            writeTextSync(File(crashFile, name), crashInfo)

        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            // 记不下就不记了，绝不能因为写日志把进程卡死在这里
            AppLogger.e("保存崩溃日志失败", t, "CrashHandler")
        }
    }

    /**
     * 同步写文件并 fsync：进程紧接着会被系统终止，只 write 不 sync 时数据可能还在页缓存里。
     * 崩溃现场文件很小，一次 fd.sync 的代价可以接受。
     */
    private fun writeTextSync(file: File, content: String) {
        FileOutputStream(file).use { out ->
            out.write(content.toByteArray(Charsets.UTF_8))
            out.flush()
            runCatching { out.fd.sync() }
        }
    }

    /**
     * 非主线程未捕获异常的兜底记录入口（协程作用域显式挂 [CoroutineExceptionHandler] 时用）。
     *
     * 与 [handleUncaughtException] 的区别：只做「构建报告 → 同步落盘 → 写入崩溃恢复状态 →
     * 同步 flush 日志」，**不调用**系统默认处理器，避免把已经由业务 catch 住的
     * 后台任务异常升级成整进程崩溃；但会保证报告和日志在返回前已经落盘。
     */
    fun recordCoroutineCrash(source: String, throwable: Throwable) {
        if (throwable is CancellationException) return
        try {
            val crashInfo = try {
                buildCrashInfo(Thread.currentThread(), throwable)
            } catch (t: Throwable) {
                "=== Crash Report ===\nSource: $source\n" +
                    "Exception: ${throwable::class.java.name}\n" +
                    "(report build failed: ${t::class.java.name})"
            }
            saveCrashLog(crashInfo)
            try {
                CrashRecoveryManager.getInstance().recordCrash(crashInfo)
            } catch (t: Throwable) {
                AppLogger.e("记录协程崩溃详情失败", t, "CrashHandler")
            }
            AppLogger.e("协程未捕获异常[$source]: ${throwable.message}", throwable, "CrashHandler")
            try {
                AppLogger.forceFlush()
            } catch (t: Throwable) {
                // 崩溃现场落盘失败不能反过来卡住调用方
            }
        } catch (t: Throwable) {
            // 兜底记录器本身绝不能再抛异常
        }
    }

    /** 给独立 CoroutineScope 用的兜底处理器（含 Dispatchers.IO/Default 上的 Error）。 */
    fun coroutineExceptionHandler(source: String): CoroutineExceptionHandler =
        CoroutineExceptionHandler { _, throwable -> recordCoroutineCrash(source, throwable) }

    /**
     * 崩溃报告目录；**外部存储不可用时返 null**（而不是一个假的路径）。
     *
     * 对外暴露是因为界面要把它列出来给用户看、给用户分享——
     * 光有文件没有入口等于没有：Android 11 起 `Android/data` 对用户和大多数
     * 文件管理器都不可见，用户根本拿不到，只能靠 App 自己把内容送出去。
     *
     * 为什么必须返 null 而不是 `File(null, "crash_reports")`：`File(File?, String)`
     * 接受 null parent，于是退化成**相对路径** `crash_reports`（解析到进程 CWD），
     * `listFiles()` 对不存在的相对路径返 null（不是抛异常），调用方再用
     * 「null = 目录不存在 = 空」的规则就会把「外部存储没挂载」报成「已清空」。
     * 那是**两个完全不同的事实**：前者是「读不到」，后者是「确实没有」。
     */
    fun crashReportsDir(context: Context): File? =
        context.getExternalFilesDir(null)?.let { File(it, "crash_reports") }

    /**
     * 只保留最近 [MAX_CRASH_LOGS] 份崩溃日志。
     *
     * 放在启动阶段做，不在崩溃现场做：磁盘上的崩溃报告没人裁剪，反复崩溃会把外部
     * 存储悄悄写满。而崩溃现场多一次 listFiles + 排序的分配，在 OOM 时是纯负收益。
     */
    fun pruneCrashFiles() {
        try {
            val dir = crashReportsDir(appContext ?: return) ?: return
            val files = dir.listFiles() ?: return
            if (files.size <= MAX_CRASH_LOGS) return
            // 文件名是 "crash_<定长秒级时间戳>_<定长 3 位毫秒>[_序号].log"：
            // 秒级段与毫秒段都定长 → **不同毫秒**之间字典序严格等于时间序。
            // 同一毫秒的第 2 份是 `crash_x_123_2.log`：比较走到 `crash_x_123` 之后的
            // '.'(0x2E) 与 '_'(0x5F) 就分出胜负，'.' < '_'，所以它排在 `crash_x_123.log`
            // 之后 —— 倒序时仍排在更前（= 更新），第一次崩溃不会被当成最新那份裁掉。
            // 已知取舍：同一毫秒的第 10 份（`_10`）与第 2 份（`_2`）之间字典序不严格等于
            // 序号序（'1' < '2'）。这要求**同一毫秒内崩 10 次以上**，而一次崩溃即进程终止、
            // 系统重启必然跨毫秒，现实里不可能发生；真要收紧就得把序号补零，
            // 但那样又会让文件名长度反向约束命名，不值得。
            files.sortByDescending { it.name }
            for (i in MAX_CRASH_LOGS until files.size) {
                // delete() 只在抛 SecurityException 时才走异常路径，
                // 返回 false 表示没删掉 —— 必须自己判断，否则删不掉也毫无察觉。
                if (!files[i].delete()) {
                    AppLogger.w("删除旧崩溃日志失败: ${files[i].name}", "CrashHandler")
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            AppLogger.e("裁剪崩溃日志失败", t, "CrashHandler")
        }
    }
    
    private fun invokeDefaultHandler(thread: Thread?, throwable: Throwable?) {
        try {
            onCrashListener?.invoke()
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            AppLogger.e("Crash listener failed", t, "CrashHandler")
        }

        if (thread != null && throwable != null) {
            defaultUncaughtExceptionHandler?.uncaughtException(thread, throwable)
        }
    }
    
    private fun getAppVersion(): String {
        // 复用 readAppVersionLabel：崩溃文件从前只记 versionCode，排查时看不到
        // versionName；现在统一带 "versionName(versionCode)"，并和诊断报告头部同源。
        return readAppVersionLabel(appContext) ?: "Unknown"
    }
    
    fun logSafe(tag: String, message: String) {
        try {
            AppLogger.d(message, tag)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            // 静默处理，避免日志写入失败
        }
    }
}

data class CrashRecoveryState(
    val hasCrash: Boolean = false,
    val lastCrashTime: Long = 0,
    val crashCount: Int = 0,
    val lastCrashInfo: String? = null
)

class CrashRecoveryManager private constructor() {
    
    private var prefs = appContext?.getSharedPreferences("crash_recovery", Context.MODE_PRIVATE)
    private var crashState = CrashRecoveryState()
    
    companion object {
        @Volatile
        private var instance: CrashRecoveryManager? = null
        
        fun getInstance(): CrashRecoveryManager {
            return instance ?: synchronized(this) {
                instance ?: CrashRecoveryManager().also { instance = it }
            }
        }
        
        private var appContext: Context? = null
        
        fun init(context: Context) {
            appContext = context.applicationContext
        }
    }
    
    fun init(context: Context) {
        prefs = context.getSharedPreferences("crash_recovery", Context.MODE_PRIVATE)
        loadCrashState()
        // 不再在启动时增加 crash_count，避免正常启动被误判为连续崩溃
    }
    
    private fun loadCrashState() {
        val prefs = this.prefs ?: return
        
        crashState = CrashRecoveryState(
            hasCrash = prefs.getBoolean("has_crash", false),
            lastCrashTime = prefs.getLong("last_crash_time", 0),
            crashCount = prefs.getInt("crash_count", 0),
            lastCrashInfo = prefs.getString("last_crash_info", null)
        )
    }
    
    fun recordCrash(crashInfo: String) {
        try {
            val prefs = this.prefs ?: return
            val currentTime = System.currentTimeMillis()
            
            prefs.edit().apply {
                putBoolean("has_crash", true)
                putLong("last_crash_time", currentTime)
                putInt("crash_count", crashState.crashCount + 1)
                // 堆栈较长，截断太少会丢掉关键帧，4K 足够覆盖常见堆栈
                putString("last_crash_info", crashInfo.take(4000))
                // 必须是 commit() 而不是 apply()：写完后紧接着就会 invokeDefaultHandler 终止进程，
                // apply() 的异步落盘与 kill 存在竞态，崩溃堆栈经常还没落地进程就没了
                // —— 表现为"下次启动有时弹、有时不弹"。
                // 一次崩溃只写一次，同步写几十 KB 完全可接受。
                commit()
            }

            crashState = crashState.copy(
                hasCrash = true,
                lastCrashTime = currentTime,
                crashCount = crashState.crashCount + 1,
                lastCrashInfo = crashInfo.take(4000)
            )
            
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            GlobalExceptionHandler.logSafe("CrashRecovery", "记录崩溃失败: ${t.message}")
        }
    }
    
    fun clearCrashState() {
        try {
            val prefs = this.prefs ?: return
            
            prefs.edit().apply {
                putBoolean("has_crash", false)
                putLong("last_crash_time", 0)
                remove("last_crash_info")
                apply()
            }
            
            crashState = CrashRecoveryState()
            
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            GlobalExceptionHandler.logSafe("CrashRecovery", "清除崩溃状态失败: ${e.message}")
        }
    }
    
    fun incrementCrashCount() {
        try {
            val prefs = this.prefs ?: return
            val count = prefs.getInt("crash_count", 0)
            prefs.edit().putInt("crash_count", count + 1).apply()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // 忽略
        }
    }
    
    fun getCrashState(): CrashRecoveryState = crashState
    
    fun shouldShowRecoveryDialog(): Boolean {
        return crashState.hasCrash && 
               System.currentTimeMillis() - crashState.lastCrashTime < 60000
    }
    
    fun getRecoveryAction(): RecoveryAction {
        val state = crashState
        
        return when {
            state.crashCount > 10 -> RecoveryAction.REQUIRE_CLEAN_START
            state.crashCount > 5 -> RecoveryAction.SHOW_RECOVERY_OPTIONS
            state.hasCrash -> RecoveryAction.AUTO_RECOVER
            else -> RecoveryAction.NONE
        }
    }
    
    enum class RecoveryAction {
        NONE,
        AUTO_RECOVER,
        SHOW_RECOVERY_OPTIONS,
        REQUIRE_CLEAN_START
    }
}

/**
 * 读取 App 版本标签 "versionName(versionCode)"。
 *
 * 崩溃文件（[GlobalExceptionHandler] 的 buildCrashInfo）和诊断报告头部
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

/**
 * 崩溃报告的文件名前缀：`<前缀><秒级时间戳>_<3 位毫秒>[_序号].log`。
 *
 * [LogDiagnostics.collect] 枚举整个 `crash_reports` 目录（不按前缀过滤），
 * `pruneCrashFiles` 也只看文件名排序，所以改命名格式**不会**打断任何引用点；
 * 但命名里的时间戳段必须定长，否则「字典序 = 时间序」这条依赖会失效。
 */
internal const val CRASH_FILE_PREFIX = "crash_"

/**
 * 崩溃报告文件名最多探测多少个候选名。
 *
 * 这不是性能调优，而是**防死循环的硬上限**：[crashFileName] 跑在
 * `catch (Throwable)` 的崩溃现场，任何「理论上可能不结束」的循环都不能留在这里。
 * 1000 已经远超现实（同一毫秒内崩 1000 次进程早就不在了），够用且确定有界。
 */
private const val MAX_CRASH_NAME_ATTEMPTS = 1000

/**
 * 生成**不会覆盖已有报告**的崩溃报告文件名（纯函数，不含目录，可直接单测）。
 *
 * 旧命名只到秒（`crash_<yyyyMMdd_HHmmss>.log`）。而最需要崩溃报告的场合恰恰是
 * 「启动即崩」的循环：App 崩 → 系统拉起 → 又崩，两次崩溃很可能落在同一秒，
 * 后一次把前一次的**文件覆盖**掉 —— 排障时最想知道的「第一次崩在哪」就此消失。
 * 现在秒级时间戳后追加 3 位毫秒，同毫秒再撞名时递增 `_2`/`_3`…，
 * 序号探测走与导出共用的 [dedupedFileName]（命名规则只有一份实现）。
 *
 * 与导出路径的不同点只有一处：探测有硬上限 [MAX_CRASH_NAME_ATTEMPTS]，
 * 用尽返回 null 表示「这次别写了」。调用方据此放弃落盘并记日志 ——
 * 崩溃现场宁可少一份报告，也不能死循环，更不能退回一个会覆盖旧报告的名字。
 *
 * 已知取舍：`exists` 判空与真正 writeText 之间不是原子的，多进程同时崩理论上
 * 仍可能撞名；本 App 单进程，不为它引入锁或文件锁（崩溃现场加锁风险更大）。
 *
 * @param timestampMillis 崩溃时刻，注入以便单测
 * @param exists 判断同目录下该文件名是否已存在
 * @return 可用文件名（如 `crash_20261123_101500_123.log`）；候选名探测耗尽返 null
 */
internal fun crashFileName(
    timestampMillis: Long,
    exists: (String) -> Boolean = { false }
): String? = dedupedFileName(
    base = "$CRASH_FILE_PREFIX${fileNameStamp(timestampMillis)}",
    extension = "log",
    exists = exists,
    maxAttempts = MAX_CRASH_NAME_ATTEMPTS
)
