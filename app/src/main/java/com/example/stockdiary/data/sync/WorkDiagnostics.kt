package com.example.stockdiary.data.sync

import android.app.ActivityManager
import android.content.Context
import android.os.PowerManager
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.await
import com.example.stockdiary.common.DateFormats
import com.example.stockdiary.utils.AppLogger
import java.time.Instant
import java.time.ZoneId

/**
 * 周期任务的「为什么没跑」诊断。
 *
 * 背景：真机上出现过 Worker 只在 App 回到前台时才执行的现象，而 app.log 里看不到
 * 任何系统侧线索。这里把能区分「系统压住」与「我方排期算错」的状态一次性打进日志：
 *
 * - 省电优化是否忽略、后台是否受限、Doze/省电模式、屏幕是否交互：判断系统限制；
 * - WorkInfo 的当前状态 + `nextScheduleTimeMillis`：判断排期是否真的到期。
 *
 * 只在启动调度时与 Worker 真正执行时各打一条，不轮询、不增加后台唤醒。
 * 仅用于诊断，不改变调度参数与约束。
 */
internal object WorkDiagnostics {

    /** 系统电源/后台限制快照 */
    fun logSystemState(context: Context, stage: String) {
        val powerManager = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val activityManager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        // minSdk = 29，isIgnoringBatteryOptimizations（23+）与 isBackgroundRestricted（28+）
        // 恒可用，不再保留低版本兜底分支。
        val ignoringOptimizations =
            powerManager?.isIgnoringBatteryOptimizations(context.packageName) ?: false
        val backgroundRestricted = activityManager?.isBackgroundRestricted ?: false
        AppLogger.i(
            "[分红补齐诊断][$stage] 忽略省电优化=$ignoringOptimizations" +
                " 后台受限=$backgroundRestricted" +
                " Doze空闲=${powerManager?.isDeviceIdleMode ?: false}" +
                " 省电模式=${powerManager?.isPowerSaveMode ?: false}" +
                " 屏幕交互=${powerManager?.isInteractive ?: false}",
            TAG
        )
    }

    /** 该唯一任务的当前状态与下次计划执行时间 */
    suspend fun logWorkInfo(context: Context, workName: String, stage: String) {
        try {
            val info = WorkManager.getInstance(context)
                .getWorkInfosForUniqueWork(workName)
                .await()
                .firstOrNull()
            if (info == null) {
                AppLogger.w("[分红补齐诊断][$stage] 未找到 WorkInfo（任务未入队？）", TAG)
                return
            }
            AppLogger.i(
                "[分红补齐诊断][$stage] WorkInfo 状态=${info.state}" +
                    " 尝试次数=${info.runAttemptCount}" +
                    " 下次计划=${formatNextSchedule(info.nextScheduleTimeMillis)}",
                TAG
            )
        } catch (e: Exception) {
            AppLogger.w("[分红补齐诊断][$stage] 读取 WorkInfo 失败: ${e.message}", TAG)
        }
    }

    /**
     * WorkManager 的「未排期」哨兵值是 [Long.MAX_VALUE]（不是 0 / -1）：
     * 直接 `Instant.ofEpochMilli(Long.MAX_VALUE)` 会得到 +292278994 年这种溢出展示。
     * 同样把 0、负数以及超出 9999 年的异常值都归为「未知/未排期」，只格式化合理区间。
     */
    private const val MAX_REASONABLE_EPOCH_MILLIS = 253_402_300_799_000L // 9999-12-31T23:59:59Z

    internal fun formatNextSchedule(next: Long, now: Long = System.currentTimeMillis()): String {
        if (next <= 0L || next == Long.MAX_VALUE || next > MAX_REASONABLE_EPOCH_MILLIS) {
            return "未知（未排期）"
        }
        val formatted = DateFormats.ISO_DATETIME_FORMATTER.format(
            Instant.ofEpochMilli(next).atZone(ZoneId.systemDefault())
        )
        val delayedMinutes = (next - now) / 60_000L
        return if (delayedMinutes >= 0L) {
            "$formatted（距现在 $delayedMinutes 分钟）"
        } else {
            "$formatted（已过 ${-delayedMinutes} 分钟，等待调度）"
        }
    }

    private const val TAG = "WorkDiagnostics"
}
