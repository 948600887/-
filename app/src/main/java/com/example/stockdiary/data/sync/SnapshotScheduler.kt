package com.example.stockdiary.data.sync

import android.content.Context
import androidx.work.*
import com.example.stockdiary.common.MarketClock
import com.example.stockdiary.utils.AppLogger
import java.util.concurrent.TimeUnit
import kotlin.random.Random

object SnapshotScheduler {

    // 最大退避 5 小时，失败时指数增长并加抖动。
    // 下限直接用 WorkRequest.MIN_BACKOFF_MILLIS：写死更小的值会被 WorkManager 静默夹取，
    // 看起来配了 10 秒，实际还是 10 分钟。
    private val MIN_BACKOFF_MILLIS = WorkRequest.MIN_BACKOFF_MILLIS
    private const val MAX_BACKOFF_MILLIS = 5 * 60 * 60_000L

    fun scheduleDailySnapshot(context: Context) {
        val constraints = Constraints.Builder()
            .setRequiresCharging(false)
            .setRequiredNetworkType(NetworkType.NOT_REQUIRED)
            .build()

        val jitter = Random.nextLong(0, MIN_BACKOFF_MILLIS / 2)
        val backoffDelay = (MIN_BACKOFF_MILLIS + jitter).coerceAtMost(MAX_BACKOFF_MILLIS)

        val request = PeriodicWorkRequestBuilder<SnapshotWorker>(1, TimeUnit.DAYS)
            .setConstraints(constraints)
            .setInitialDelay(calculateInitialDelay(), TimeUnit.MILLISECONDS)
            .setBackoffCriteria(
                BackoffPolicy.EXPONENTIAL,
                backoffDelay,
                TimeUnit.MILLISECONDS
            )
            .addTag(SnapshotWorker.WORK_NAME)
            .build()

        // L1：原来用 UPDATE —— 每次进前台/改设置都会重排任务，把当晚 21:40 失败后的
        // `Result.retry()` 一起取消掉，下一次机会直接跳到明天，保底点也就无从补起。
        // 改用 KEEP：已排队的任务（含处于 backoff 的 retry）原样保留，只有当前没有
        // 该 unique work 时才新建。
        // 取舍：时间参数只有 21:40 一个常量，改排程需要随版本升级——升级后旧任务仍是
        // 旧的 initialDelay，直到它跑完一次再按新版本重建；换来的是「当晚重试不被静默吃掉」。
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            SnapshotWorker.WORK_NAME,
            ExistingPeriodicWorkPolicy.KEEP,
            request
        )

        AppLogger.i("每日自动快照已调度，首次执行: ${calculateInitialDelay() / 60000} 分钟后", "SnapshotScheduler")
    }

    fun cancelDailySnapshot(context: Context) {
        WorkManager.getInstance(context).cancelUniqueWork(SnapshotWorker.WORK_NAME)
        AppLogger.i("每日自动快照已取消", "SnapshotScheduler")
    }

    private fun calculateInitialDelay(): Long {
        // 统一北京时间：设备时区变化（出国）不能让兜底快照错拍。
        // 21:40 而非 15:10（P2-1）：20:00 后基金才公布当日净值；15:10 落点注定是
        // 「股票收盘价 + T-1 净值」的混合点。挪到 21:40 并让 Worker 自己补一次
        // 股票/基金同步，才能保证关闭自动同步的用户每天仍有一个准确收盘点。
        // 与 21:30 补偿错开 10 分钟，避免同一时刻两轮网络请求叠加。
        val now = MarketClock.now()
        val nowMillis = now.atZone(SHANGHAI_ZONE).toInstant().toEpochMilli()
        val targetHour = 21
        val targetMinute = 40

        val todayTarget = now
            .withHour(targetHour)
            .withMinute(targetMinute)
            .withSecond(0)
            .withNano(0)
            .atZone(SHANGHAI_ZONE)
            .toInstant()
            .toEpochMilli()

        return if (nowMillis < todayTarget) {
            todayTarget - nowMillis
        } else {
            todayTarget + 24 * 60 * 60 * 1000 - nowMillis
        }
    }
}