package com.example.stockdiary.data.sync

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkRequest
import com.example.stockdiary.common.MarketClock
import com.example.stockdiary.utils.AppLogger
import java.time.Duration
import java.time.LocalTime
import java.util.concurrent.TimeUnit

/**
 * 分红对账的每日调度（[DividendAuditWorker]）。
 *
 * 每天 **22:30**（A 股收盘、基金净值基本更新完之后）跑一次，只告警不删数据。
 *
 * ## 为什么用 KEEP
 *
 * 周期任务由 WorkManager 持久化，首次排期算好「到下一个 22:30 的延迟」即可。
 * 若用 UPDATE，每次冷启动都会按当前时间重算初始延迟——用户每天 22:30 前开一次 App
 * 就把执行时间往后推一次，可能长期不触发。这里用 KEEP，只在首次（或工作被系统清掉后）
 * 建立排期，之后由系统按 24 小时周期推进。
 *
 * 不设前台服务、不发通知：对账结果只写诊断日志，符合「后台静默」的既有约定。
 */
object DividendAuditScheduler {

    private const val TAG = "DividendAuditScheduler"

    /** 每天对账时刻（北京时间）。 */
    private val AUDIT_TIME: LocalTime = LocalTime.of(22, 30)

    suspend fun schedule(context: Context) {
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()

        val request = PeriodicWorkRequestBuilder<DividendAuditWorker>(1, TimeUnit.DAYS)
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
        AppLogger.i("分红对账已调度：每日 22:30（首次延迟 ${initialDelayMillis() / 60_000} 分钟）", TAG)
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
