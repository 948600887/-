package com.example.stockdiary.data.sync

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkRequest
import com.example.stockdiary.common.MarketClock
import com.example.stockdiary.data.repository.PriceSyncPreferencesManager
import com.example.stockdiary.utils.AppLogger
import java.time.Duration
import java.time.LocalTime
import java.util.concurrent.TimeUnit

/**
 * 分红对账的每周调度（[DividendAuditWorker]）。
 *
 * 每周 **22:30**（A 股收盘、基金净值基本更新完之后）跑一次，只告警不删数据。
 * 2027-01-02 耗电审查从每日一次降到每周一次：对账是离线诊断性检查，不参与任何实时口径。
 *
 * ## 为什么用 KEEP
 *
 * 周期任务由 WorkManager 持久化，首次排期算好「到下一个 22:30 的延迟」即可。
 * 若用 UPDATE，每次冷启动都会按当前时间重算初始延迟——用户每周 22:30 前开一次 App
 * 就把执行时间往后推一次，可能长期不触发。这里用 KEEP，只在首次（或工作被系统清掉后）
 * 建立排期，之后由系统按 7 天周期推进。
 *
 * 不设前台服务、不发通知：对账结果只写诊断日志，符合「后台静默」的既有约定。
 * 该任务**不受「自动刷新价格与分红」总开关取消**（只按该开关跳过联网，见 HANDOFF 不受控任务表）。
 */
object DividendAuditScheduler {

    private const val TAG = "DividendAuditScheduler"

    /** 对账周期（天）：每周一次。改这里同时同步 KDoc 与唤醒次数表。 */
    internal const val AUDIT_INTERVAL_DAYS = 7

    /** 每周对账时刻（北京时间）。 */
    private val AUDIT_TIME: LocalTime = LocalTime.of(22, 30)

    /** 补跑的一次性工作名：与每周周期任务分开，避免 KEEP 把补跑当成重复周期。 */
    internal const val CATCH_UP_WORK_NAME = "com.example.stockdiary.DividendAuditWorker.catchUp"

    internal const val PREFS = "dividend_audit_state"
    internal const val LAST_SUCCESS_DATE = "last_success_date"

    suspend fun schedule(context: Context) {
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()

        val request = PeriodicWorkRequestBuilder<DividendAuditWorker>(
            AUDIT_INTERVAL_DAYS.toLong(),
            TimeUnit.DAYS
        )
            .setConstraints(constraints)
            .setInitialDelay(initialDelayMillis(), TimeUnit.MILLISECONDS)
            .setBackoffCriteria(
                BackoffPolicy.EXPONENTIAL,
                WorkRequest.MIN_BACKOFF_MILLIS,
                TimeUnit.MILLISECONDS
            )
            .addTag(DividendAuditWorker.WORK_NAME)
            .build()

        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            DividendAuditWorker.WORK_NAME,
            ExistingPeriodicWorkPolicy.KEEP,
            request
        )
        AppLogger.i(
            "分红对账已调度：每 $AUDIT_INTERVAL_DAYS 天一次（22:30，首次延迟 ${initialDelayMillis() / 60_000} 分钟）",
            TAG
        )

        catchUpIfMissed(context)
    }

    /** 「清除所有数据」时取消每周任务与补跑任务（两者是不同的 unique work）。 */
    fun cancel(context: Context) {
        val workManager = WorkManager.getInstance(context)
        workManager.cancelUniqueWork(DividendAuditWorker.WORK_NAME)
        workManager.cancelUniqueWork(CATCH_UP_WORK_NAME)
    }

    /**
     * 启动追赶：本周的 22:30 已经过了、但对账还没成功跑过，就补一个一次性任务。
     *
     * 为什么需要：WorkManager 的周期任务在 Doze / App Standby / 网络约束不满足时会被系统
     * **整体推迟**，周期还会按实际执行时刻重新锚定。真机限制无法消除，只能在下次启动时
     * 主动追赶，避免拖到下一周。
     *
     * 每周口径（2027-01-02）：上次成功日 + [AUDIT_INTERVAL_DAYS] 天的 22:30 才算下一个到期
     * 窗口，未到点不补；成功日期由 Worker 落盘，同一周期内不会重复补。
     * 仍然要求联网约束，且不设前台服务/通知。
     */
    private fun catchUpIfMissed(context: Context) {
        // 用户关掉「自动刷新价格与分红」时，对账本来就不该联网；不为它排队补跑。
        if (!PriceSyncPreferencesManager.getInstance(context).isAutoSyncEnabled()) return
        val now = MarketClock.now()
        val lastSuccess = lastSuccessDate(context)
        if (!shouldCatchUpAudit(now, lastSuccess)) return

        val request = OneTimeWorkRequestBuilder<DividendAuditWorker>()
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build()
            )
            .addTag(DividendAuditWorker.WORK_NAME)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(
            CATCH_UP_WORK_NAME,
            ExistingWorkPolicy.KEEP,
            request
        )
        AppLogger.i("本周 22:30 的对账尚未成功执行，启动时补跑一次（上次成功=$lastSuccess）", TAG)
    }

    /**
     * 是否需要启动追赶。纯函数，便于 JVM 单测钉死跨周边界：
     *
     * 每周一次（[AUDIT_INTERVAL_DAYS] 天）：上次成功日 + 7 天的 22:30 为下一个到期窗口，
     * 未到点不补（避免每日启动时把每周任务补成每天一次）；已到点仍未成功才补一次；
     * 从未成功过（lastSuccessDate 为 null）时保持原口径：首次启动立即补一次。
     */
    internal fun shouldCatchUpAudit(
        now: java.time.LocalDateTime,
        lastSuccessDate: String?
    ): Boolean {
        val lastSuccess = lastSuccessDate
            ?.let { runCatching { java.time.LocalDate.parse(it) }.getOrNull() }
            ?: return true
        val nextDue = lastSuccess.plusDays(AUDIT_INTERVAL_DAYS.toLong()).atTime(AUDIT_TIME)
        return !now.isBefore(nextDue)
    }

    internal fun lastSuccessDate(context: Context): String? =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(LAST_SUCCESS_DATE, null)

    /** 对账完整跑完（或确认无数据可对）后落盘，供下一次启动判断是否要追赶。 */
    internal fun markSucceeded(context: Context, now: java.time.LocalDateTime = MarketClock.now()) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(LAST_SUCCESS_DATE, now.toLocalDate().toString())
            .apply()
    }

    /** 距下一个 22:30 的毫秒数；用业务时区（Asia/Shanghai）计算。 */
    internal fun initialDelayMillis(
        now: java.time.LocalDateTime = MarketClock.now()
    ): Long {
        var next = now.toLocalDate().atTime(AUDIT_TIME)
        if (!now.isBefore(next)) next = next.plusDays(1)
        return Duration.between(now, next).toMillis().coerceAtLeast(0L)
    }
}
