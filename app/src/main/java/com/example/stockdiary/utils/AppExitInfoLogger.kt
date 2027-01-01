package com.example.stockdiary.utils

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import com.example.stockdiary.common.DateFormats
import java.time.Instant
import java.time.ZoneId

/**
 * 启动时读取系统记录的「上一次进程退出原因」，补上崩溃处理器覆盖不到的盲区。
 *
 * [com.example.stockdiary.diagnostics.GlobalExceptionHandler] 只能记录 Java 未捕获异常；native 崩溃、LMK 杀进程、ANR 被系统
 * 直接回收时根本不会走到它，表现为「导出里 0 份崩溃报告、无 FATAL EXCEPTION、进程突然消失」。
 * Android 11（API 30）起 [ActivityManager.getHistoricalProcessExitReasons] 会保留最近的退出
 * 记录（原因码、时间戳、状态/描述、RSS/PSS），下次启动打一行摘要即可区分
 * ANR / low memory / native crash / 用户划掉 / 系统更新。
 *
 * 只读、无新依赖、失败静默（绝不能因为读历史退出信息影响启动）。
 */
object AppExitInfoLogger {

    private const val TAG = "AppExitInfo"
    private const val MAX_RECORDS = 5

    /** 供诊断报告/测试读取的最近一次启动摘要（进程内单份）。 */
    @Volatile
    var lastSummary: String? = null
        private set

    @SuppressLint("NewApi")
    fun logPreviousExitSummary(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            lastSummary = "API ${Build.VERSION.SDK_INT} 不支持 ApplicationExitInfo，跳过"
            return
        }
        try {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            if (am == null) {
                lastSummary = "读取 ApplicationExitInfo 失败：ActivityManager 不可用"
                AppLogger.w(lastSummary!!, TAG)
                return
            }
            val infos = am.getHistoricalProcessExitReasons(context.packageName, 0, MAX_RECORDS)
            if (infos.isEmpty()) {
                lastSummary = "系统未返回历史退出记录（首次启动或记录已轮转）"
                AppLogger.i(lastSummary!!, TAG)
                return
            }
            val lines = infos.mapIndexed { index, info ->
                formatExitInfo(
                    index = index,
                    processName = info.processName,
                    timestampMillis = info.timestamp,
                    reason = info.reason,
                    status = info.status,
                    description = info.description,
                    importance = info.importance,
                    rssKb = info.rss,
                    pssKb = info.pss
                )
            }
            lastSummary = lines.first()
            lines.forEach { AppLogger.i(it, TAG) }
        } catch (t: Throwable) {
            val message = "读取 ApplicationExitInfo 失败: ${t::class.java.simpleName}: ${t.message}"
            lastSummary = message
            AppLogger.w(message, TAG)
        }
    }

    /** 退出原因码 → 可读名称（纯函数，单测可直接钉死）。 */
    internal fun exitReasonName(reason: Int): String = when (reason) {
        ApplicationExitInfo.REASON_EXIT_SELF -> "EXIT_SELF(主动退出)"
        ApplicationExitInfo.REASON_SIGNALED -> "SIGNALED(被信号杀死)"
        ApplicationExitInfo.REASON_LOW_MEMORY -> "LOW_MEMORY(LMK/内存不足)"
        ApplicationExitInfo.REASON_CRASH -> "CRASH(Java 未捕获异常)"
        ApplicationExitInfo.REASON_CRASH_NATIVE -> "CRASH_NATIVE(native 崩溃)"
        ApplicationExitInfo.REASON_ANR -> "ANR(应用无响应)"
        ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "INITIALIZATION_FAILURE"
        ApplicationExitInfo.REASON_PERMISSION_CHANGE -> "PERMISSION_CHANGE"
        ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "EXCESSIVE_RESOURCE_USAGE"
        ApplicationExitInfo.REASON_USER_REQUESTED -> "USER_REQUESTED(用户主动结束)"
        ApplicationExitInfo.REASON_USER_STOPPED -> "USER_STOPPED(用户强行停止)"
        ApplicationExitInfo.REASON_DEPENDENCY_DIED -> "DEPENDENCY_DIED"
        ApplicationExitInfo.REASON_OTHER -> "OTHER"
        ApplicationExitInfo.REASON_FREEZER -> "FREEZER"
        ApplicationExitInfo.REASON_PACKAGE_STATE_CHANGE -> "PACKAGE_STATE_CHANGE"
        ApplicationExitInfo.REASON_PACKAGE_UPDATED -> "PACKAGE_UPDATED"
        ApplicationExitInfo.REASON_UNKNOWN -> "UNKNOWN"
        else -> "UNKNOWN($reason)"
    }

    /** 格式化一条退出摘要：必须同时带退出原因与时间戳。 */
    internal fun formatExitInfo(
        index: Int,
        processName: String?,
        timestampMillis: Long,
        reason: Int,
        status: Int,
        description: String?,
        importance: Int,
        rssKb: Long,
        pssKb: Long
    ): String {
        val timeText = try {
            DateFormats.ISO_DATETIME_MILLIS_FORMATTER.format(
                Instant.ofEpochMilli(timestampMillis).atZone(ZoneId.systemDefault())
            )
        } catch (t: Throwable) {
            timestampMillis.toString()
        }
        val desc = description
            ?.replace('\n', ' ')
            ?.take(160)
            ?.takeIf { it.isNotBlank() }
        return buildString {
            append("历史退出[$index] 原因=${exitReasonName(reason)}")
            append(" 时间=$timeText($timestampMillis)")
            append(" status=$status importance=$importance")
            append(" rss=${rssKb}KB pss=${pssKb}KB")
            if (!processName.isNullOrBlank()) append(" process=$processName")
            if (desc != null) append(" desc=$desc")
        }
    }
}
