package com.example.stockdiary.diagnostics

import android.os.Process
import android.os.SystemClock
import com.example.stockdiary.utils.AppLogger
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 启动耗时埋点（2027-01-02，启动性能审查）。
 *
 * 只落 INFO 日志（`AppLogger.i`，release 也会进 app.log），一行一个阶段，便于下次直接从
 * 真机日志拆解「进程启动 → Application.onCreate → 首帧 → 15 步修复序列每步耗时」：
 * - 进程启动基准：用 [Process.getStartElapsedRealtime]（API 24+）对齐真实进程 fork 时刻；
 * - 首帧：由 MainActivity 在 setContent 后挂 Choreographer 首帧回调上报（每进程只记一次）；
 * - 修复序列：由 [StartupSteps.runStartupPlan] 的计时回调逐步骤上报，并汇总一行。
 *
 * 不改变任何启动顺序或业务行为，只读时钟并写日志。
 */
object StartupTrace {
    private const val TAG = "StartupTrace"

    private val applicationCreateElapsedMs = SystemClock.elapsedRealtime()
    private val processStartElapsedMs: Long = runCatching {
        Process.getStartElapsedRealtime()
    }.getOrDefault(0L).takeIf { it in 1..applicationCreateElapsedMs }
        ?: applicationCreateElapsedMs

    private val firstFrameLogged = AtomicBoolean(false)

    /** 距真实进程启动（fork）的毫秒数；拿不到系统基准时退化为距本对象首次初始化的时长。 */
    fun elapsedSinceProcessStartMs(): Long =
        (SystemClock.elapsedRealtime() - processStartElapsedMs).coerceAtLeast(0L)

    /** 距 Application.onCreate 入口（本对象初始化）的毫秒数。 */
    fun elapsedSinceApplicationCreateMs(): Long =
        (SystemClock.elapsedRealtime() - applicationCreateElapsedMs).coerceAtLeast(0L)

    fun logProcessBaseline() {
        AppLogger.i(
            "启动基准 距进程启动 ${elapsedSinceProcessStartMs()}ms" +
                "（Application.onCreate 已运行 ${elapsedSinceApplicationCreateMs()}ms，pid=${Process.myPid()}）",
            TAG
        )
    }

    fun logFirstFrame() {
        if (!firstFrameLogged.compareAndSet(false, true)) return
        AppLogger.i(
            "启动首帧 距进程启动 ${elapsedSinceProcessStartMs()}ms" +
                "（距 Application.onCreate ${elapsedSinceApplicationCreateMs()}ms）",
            TAG
        )
    }

    fun logStep(stepId: String, durationMs: Long) {
        AppLogger.i("启动步骤 $stepId 耗时 ${durationMs}ms", TAG)
    }

    fun logPlanSummary(stage: String, stepCount: Int, totalMs: Long, breakdown: String) {
        AppLogger.i(
            "启动汇总[$stage] 共 ${stepCount} 步 总耗时 ${totalMs}ms | $breakdown",
            TAG
        )
    }
}
