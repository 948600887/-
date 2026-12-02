package com.example.stockdiary.data.sync

import android.app.ActivityManager
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.res.Configuration
import com.example.stockdiary.utils.AppLogger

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

    /**
     * 进程级内存回收回调（整个进程只注册一次）。
     *
     * LMK 杀进程前系统一定会先发 [ComponentCallbacks2.onTrimMemory]，
     * 等级到 [ComponentCallbacks2.TRIM_MEMORY_COMPLETE]（80）基本就是临死前的最后通牒。
     */
    @Volatile
    private var memoryTrimCallback: ComponentCallbacks2? = null

    fun ensureTrimLogging(context: Context) {
        if (memoryTrimCallback != null) return
        synchronized(this) {
            if (memoryTrimCallback != null) return
            val cb = object : ComponentCallbacks2 {
                override fun onTrimMemory(level: Int) {
                    // 不同 level 含义差很多，措辞必须分级，不能把所有回调都叫「临死前通牒」——
                    // 那样低级别（切后台、进程入后台 LRU）会被误判成快被杀，反而误导排查。
                    // 常量定义见 android.content.ComponentCallbacks2（数值是 API 定死的）：
                    //   5  RUNNING_MODERATE      运行中内存偏低，系统建议释放
                    //   10 RUNNING_LOW           运行中内存较低
                    //   15 RUNNING_CRITICAL      运行中内存吃紧，随时可能杀 ← 这才是真压力
                    //   20 UI_HIDDEN             切后台（最频繁，纯正常事件）
                    //   40 BACKGROUND            进程进入后台 LRU 列表（正常事件，不是压力）
                    //   60 MODERATE_BACKGROUND   后台且内存较紧
                    //   80 COMPLETE              进程即将被回收——最后通牒
                    //
                    // ⚠️ 这里曾写成 `in TRIM_MEMORY_BACKGROUND..TRIM_MEMORY_RUNNING_CRITICAL`
                    // （即 40..15）——**上界小于下界的 IntRange 是空区间**，恒为 false，
                    // 于是 level=40 掉到 else 被叫成「内存压力通知」，把切后台误报成压力。
                    // 现已改为逐个常量显式匹配，不再用区间。
                    val desc = when (level) {
                        ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN ->
                            "UI 不可见（切后台），正常事件"
                        ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE ->
                            "运行中内存偏低，系统建议释放资源"
                        ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW ->
                            "运行中内存较低，系统建议释放资源"
                        ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL ->
                            "运行中内存吃紧，随时可能被杀——真压力"
                        ComponentCallbacks2.TRIM_MEMORY_BACKGROUND ->
                            "进程进入后台 LRU 列表，正常事件（非内存压力）"
                        // 60 = TRIM_MEMORY_MODERATE_BACKGROUND（API 34 才引入该常量，
                        // 但编译环境的 android.jar 里取不到，故用数值 + 注释）
                        60 -> "后台且内存较紧，可能被回收"
                        ComponentCallbacks2.TRIM_MEMORY_COMPLETE ->
                            "进程即将被回收——最后通牒"
                        else -> "onTrimMemory(level=$level)"
                    }
                    AppLogger.w("onTrimMemory — $desc", TAG)
                }

                override fun onConfigurationChanged(newConfig: Configuration) = Unit

                override fun onLowMemory() {
                    AppLogger.w("onLowMemory — 系统全局内存紧张", TAG)
                }
            }
            // 挂在 Application 上，避免持有 Activity 造成泄漏
            context.applicationContext.registerComponentCallbacks(cb)
            memoryTrimCallback = cb
        }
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
}
