package com.example.stockdiary.data.sync

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkRequest
import com.example.stockdiary.utils.AppLogger
import java.util.concurrent.TimeUnit

/**
 * 分红补齐的周期调度（[DividendPrefetchWorker]）。
 *
 * ## 周期与预算
 *
 * - 周期 **4 小时**（2027-01-02 耗电审查从 30 分钟拉长）：原先 30 分钟一轮 = 48 次/天，
 *   占全部周期唤醒约 85%；改为 4 小时一轮 = 6 次/天。分红数据按季/年变化，后台只需
 *   把「刷新后切后台」的尾巴慢慢补完，不需要半小时就叫醒一次设备。
 * - 单轮预算 **4 分钟**（见 [DividendPrefetchWorker.RUN_BUDGET_MS]），远低于
 *   系统约 10 分钟的单次执行上限；一轮跑不完就下一轮按「最久没抓过」续跑。
 * - 加网络约束：离线时不空转，联网后由系统补跑。
 * - 关闭「自动刷新价格与分红」总开关时由 [cancel] 一并取消（见 SettingsViewModel），
 *   冷启动调度入口也会跳过并清掉旧任务，关闭后不再有空转唤醒。
 *
 * ## 为什么用 UPDATE 而不是 KEEP
 *
 * 周期/预算这类参数将来调整时，UPDATE 会在下次冷启动替换旧任务；KEEP 会让
 * 老安装永远停留在旧参数上。调度本身幂等，每次冷启动调用没有副作用。
 *
 * 不设 `setForeground`、不建通知渠道：补齐是静默后台行为，用户明确不要提醒。
 */
object DividendPrefetchScheduler {

    /** 分红补齐周期（小时）：一天 6 次。改这里同时同步 KDoc 与唤醒次数表。 */
    internal const val PREFETCH_INTERVAL_HOURS = 4

    suspend fun schedule(context: Context) {
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()

        val request = PeriodicWorkRequestBuilder<DividendPrefetchWorker>(
            PREFETCH_INTERVAL_HOURS.toLong(),
            TimeUnit.HOURS
        )
            .setConstraints(constraints)
            .setInitialDelay(5, TimeUnit.MINUTES)
            .setBackoffCriteria(
                BackoffPolicy.EXPONENTIAL,
                WorkRequest.MIN_BACKOFF_MILLIS,
                TimeUnit.MILLISECONDS
            )
            .addTag(DividendPrefetchWorker.WORK_NAME)
            .build()

        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            DividendPrefetchWorker.WORK_NAME,
            ExistingPeriodicWorkPolicy.UPDATE,
            request
        )
        AppLogger.i(
            "分红补齐已调度：每 $PREFETCH_INTERVAL_HOURS 小时一轮（一天 6 次），单轮预算 4 分钟",
            "DividendPrefetchScheduler"
        )
        // 冷启动时记录一次系统限制与排期，用于区分「系统压住」和「排期算错」
        WorkDiagnostics.logSystemState(context, "启动调度")
        WorkDiagnostics.logWorkInfo(context, DividendPrefetchWorker.WORK_NAME, "启动调度")

        // 分红对账（每周 22:30，只告警不删数据）。挂在这里而不是 Application：
        // 本方法已是分红周期任务的统一启动点，避免再改 Application 的启动挂点。
        DividendAuditScheduler.schedule(context)
    }

    /** 关闭自动同步 /「清除所有数据」时取消周期任务：不取消会继续每 4 小时唤醒设备（Worker 空库即退）。 */
    fun cancel(context: Context) {
        WorkManager.getInstance(context).cancelUniqueWork(DividendPrefetchWorker.WORK_NAME)
    }
}
