package com.example.stockdiary.data.sync

import android.app.Activity
import android.app.ActivityManager
import android.app.Application
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.res.Configuration
import android.os.Bundle
import com.example.stockdiary.utils.AppLogger
import java.util.concurrent.atomic.AtomicInteger

/**
 * 同步链路的内存取证（LMK 归因物证）。
 *
 * 从 [AssetSyncManager] 外提：只读进程/系统内存水位、挂一次 `onTrimMemory` 日志，
 * 不参与任何同步决策。日志 TAG 保持 "AssetSyncManager"，既有日志检索方式不变。
 *
 * 为什么需要它：万一仍出现「点刷新闪退、零崩溃报告」，log 末的 onTrimMemory /
 * 内存水位就能坐实是 LMK 而非逻辑 bug，省去又一轮瞎猜。
 */
internal object SyncMemoryDiagnostics {

    private const val TAG = "AssetSyncManager"

    /** 当前处于 resumed 状态的 Activity 数；只用于判定「前台/后台」，不参与业务调度 */
    private val resumedActivities = AtomicInteger(0)

    /**
     * 进程级内存回收回调（整个进程只注册一次）。
     *
     * LMK 杀进程前系统一定会先发 [ComponentCallbacks2.onTrimMemory]，
     * 等级到 [ComponentCallbacks2.TRIM_MEMORY_COMPLETE]（80）基本就是临死前的最后通牒。
     */
    @Volatile
    private var memoryTrimCallback: ComponentCallbacks2? = null

    @Volatile
    private var lifecycleCallbacks: Application.ActivityLifecycleCallbacks? = null

    fun ensureTrimLogging(context: Context) {
        if (memoryTrimCallback != null) return
        synchronized(this) {
            if (memoryTrimCallback != null) return
            val appContext = context.applicationContext
            registerLifecycleTracker(appContext)
            val cb = object : ComponentCallbacks2 {
                override fun onTrimMemory(level: Int) {
                    val inForeground = isProcessForeground(appContext)
                    val classification = classifyTrimMemory(level, inForeground)
                    val line = "onTrimMemory — ${classification.categoryTag} ${classification.message}" +
                        "（进程前台=$inForeground）"
                    when {
                        classification.memoryPressure -> AppLogger.w(line, TAG)
                        else -> AppLogger.i(line, TAG)
                    }
                }

                override fun onConfigurationChanged(newConfig: Configuration) = Unit

                override fun onLowMemory() {
                    AppLogger.w("onLowMemory — [内存压力] 系统全局内存紧张", TAG)
                }
            }
            // 挂在 Application 上，避免持有 Activity 造成泄漏
            appContext.registerComponentCallbacks(cb)
            memoryTrimCallback = cb
        }
    }

    /**
     * 跟踪 Activity resumed 数作为前后台判定的一部分。
     *
     * 单靠 trim level 无法区分「真正进入后台」与「系统延迟/异常投递的后台等级回调」
     * （真机出现过前台 onResume 后 68ms 就收到 level=40 的日志）；结合 resumed 状态
     * 与系统进程 importance 才能把前台误报拦下来。
     */
    private fun registerLifecycleTracker(appContext: Context) {
        val app = appContext as? Application ?: return
        if (lifecycleCallbacks != null) return
        val tracker = object : Application.ActivityLifecycleCallbacks {
            override fun onActivityResumed(activity: Activity) {
                resumedActivities.incrementAndGet()
            }

            override fun onActivityPaused(activity: Activity) {
                // 用 updateAndGet 避免减到负数（重复 pause / 初始化时序）
                resumedActivities.updateAndGet { current -> (current - 1).coerceAtLeast(0) }
            }

            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
            override fun onActivityStarted(activity: Activity) = Unit
            override fun onActivityStopped(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        }
        app.registerActivityLifecycleCallbacks(tracker)
        lifecycleCallbacks = tracker
    }

    /**
     * 进程是否处于前台：resumed Activity 存在，或系统进程 importance 仍属可见级。
     *
     * 只用于给 trim 回调分类；取不到 ActivityManager 时保守按后台处理（不影响任何调度）。
     */
    private fun isProcessForeground(context: Context): Boolean {
        if (resumedActivities.get() > 0) return true
        return runCatching {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
                ?: return@runCatching false
            val info = ActivityManager.RunningAppProcessInfo()
            ActivityManager.getMyMemoryState(info)
            info.importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_VISIBLE
        }.getOrDefault(false)
    }

    /** 回调归类：生命周期事件（进入后台）与内存压力必须分开，前台误投的后台等级也要显式降级。 */
    internal enum class TrimCategory { ENTER_BACKGROUND, MEMORY_PRESSURE, IGNORED_BACKGROUND_SIGNAL, UNKNOWN }

    internal data class TrimClassification(
        val category: TrimCategory,
        val categoryTag: String,
        val message: String,
        val memoryPressure: Boolean
    )

    /**
     * 把 [ComponentCallbacks2.onTrimMemory] 的 level + 当前前后台状态翻成可读结论（纯函数）。
     *
     * 常量定义见 android.content.ComponentCallbacks2（数值是 API 定死的）：
     *   5  RUNNING_MODERATE      运行中内存偏低
     *   10 RUNNING_LOW           运行中内存较低
     *   15 RUNNING_CRITICAL      运行中内存吃紧，随时可能杀
     *   20 UI_HIDDEN             切后台（纯生命周期事件，非压力）
     *   40 BACKGROUND            进程进入后台 LRU 列表（仅后台时成立）
     *   60 MODERATE_BACKGROUND   后台且内存较紧（内存压力）
     *   80 COMPLETE              进程即将被回收（内存压力）
     *
     * 前台收到 40（或前台收到 UI_HIDDEN 延迟回调）时不再报「进程进入后台 LRU」：
     * 真机日志出现过 onResume 后 68ms 就打「进程进入后台 LRU」，把生命周期误报成
     * 后台/压力会误导刷新调度排查。
     */
    internal fun classifyTrimMemory(level: Int, inForeground: Boolean): TrimClassification = when (level) {
        ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN -> if (inForeground) {
            TrimClassification(
                TrimCategory.IGNORED_BACKGROUND_SIGNAL,
                "[忽略后台判定]",
                "UI_HIDDEN(20) 延迟回调，但进程已在前台（不当作进入后台）",
                memoryPressure = false
            )
        } else {
            TrimClassification(
                TrimCategory.ENTER_BACKGROUND,
                "[进入后台]",
                "UI 不可见（UI_HIDDEN/20），正常生命周期事件，非内存压力",
                memoryPressure = false
            )
        }

        ComponentCallbacks2.TRIM_MEMORY_BACKGROUND -> if (inForeground) {
            TrimClassification(
                TrimCategory.IGNORED_BACKGROUND_SIGNAL,
                "[忽略后台判定]",
                "前台收到 BACKGROUND(40)，忽略后台 LRU 判定（不当作进入后台/内存压力）",
                memoryPressure = false
            )
        } else {
            TrimClassification(
                TrimCategory.ENTER_BACKGROUND,
                "[进入后台]",
                "进程进入后台 LRU 列表（BACKGROUND/40），非内存压力",
                memoryPressure = false
            )
        }

        ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE -> TrimClassification(
            TrimCategory.MEMORY_PRESSURE,
            "[内存压力]",
            "前台运行中内存偏低（RUNNING_MODERATE/5），系统建议释放资源",
            memoryPressure = true
        )

        ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW -> TrimClassification(
            TrimCategory.MEMORY_PRESSURE,
            "[内存压力]",
            "前台运行中内存较低（RUNNING_LOW/10），系统建议释放资源",
            memoryPressure = true
        )

        ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL -> TrimClassification(
            TrimCategory.MEMORY_PRESSURE,
            "[内存压力]",
            "前台运行中内存吃紧（RUNNING_CRITICAL/15），随时可能被杀",
            memoryPressure = true
        )

        // 60 = TRIM_MEMORY_MODERATE_BACKGROUND（API 34 才引入该常量，
        // 但编译环境的 android.jar 里取不到，故用数值 + 注释）
        60 -> if (inForeground) {
            TrimClassification(
                TrimCategory.IGNORED_BACKGROUND_SIGNAL,
                "[忽略后台判定]",
                "前台收到 MODERATE_BACKGROUND(60)，忽略后台等级（不当作内存压力）",
                memoryPressure = false
            )
        } else {
            TrimClassification(
                TrimCategory.MEMORY_PRESSURE,
                "[内存压力]",
                "后台且内存较紧（MODERATE_BACKGROUND/60），可能被回收",
                memoryPressure = true
            )
        }

        ComponentCallbacks2.TRIM_MEMORY_COMPLETE -> TrimClassification(
            TrimCategory.MEMORY_PRESSURE,
            "[内存压力]",
            "进程即将被回收（COMPLETE/80），最后通牒",
            memoryPressure = true
        )

        else -> TrimClassification(
            TrimCategory.UNKNOWN,
            "[未知等级]",
            "onTrimMemory(level=$level)",
            memoryPressure = false
        )
    }

    /**
     * 在关键时机（刷新起点）打一帧内存水位，作为 LMK 归因的物证。
     * 读数来自两部分：本进程堆（[Runtime]）与系统全局（[ActivityManager.MemoryInfo]）。
     */
    fun logMemoryState(context: Context, phase: String) {
        val rt = Runtime.getRuntime()
        val maxHeapMb = rt.maxMemory() / (1024 * 1024)
        val usedHeapMb = (rt.totalMemory() - rt.freeMemory()) / (1024 * 1024)
        val am = context.applicationContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val mi = ActivityManager.MemoryInfo()
        am?.getMemoryInfo(mi)
        val availSysMb = mi.availMem / (1024 * 1024)
        val thresholdMb = mi.threshold / (1024 * 1024)
        AppLogger.i(
            "内存水位[$phase]：堆 已用=${usedHeapMb}MB/上限=${maxHeapMb}MB，" +
                "系统 availMem=${availSysMb}MB/回收阈值=${thresholdMb}MB lowMemory=${mi.lowMemory}",
            TAG
        )
    }

    /**
     * 堆水位摘要（供同步进度心跳行附带）。
     *
     * 2026-12-31 22:35 LMK 事故里，同步起点只打了 10MB，直到被系统杀都没有第二帧堆读数；
     * 挂到每 5 秒一次的心跳上后，下次再出现内存爬升能直接从日志看出增长曲线。
     */
    fun heapSummary(): String {
        val rt = Runtime.getRuntime()
        val maxHeapMb = rt.maxMemory() / (1024 * 1024)
        val usedHeapMb = (rt.totalMemory() - rt.freeMemory()) / (1024 * 1024)
        return "堆 ${usedHeapMb}MB/${maxHeapMb}MB"
    }
}
