package com.example.stockdiary.data.sync

import com.example.stockdiary.common.nowShanghai
import com.example.stockdiary.data.contract.SyncStrategy

import android.content.Context
import androidx.work.*
import com.example.stockdiary.data.repository.PriceSyncPreferencesManager
import com.example.stockdiary.utils.AppLogger
import java.util.concurrent.TimeUnit
import kotlin.random.Random

/**
 * 自动价格同步调度器
 *
 * 间隔取决于「这一轮是否真有资产要在盘中自动刷」：
 * - 交易时段（**交易日** 9:30-11:30、13:00-15:00；周末与法定节假日不算）且打开了
 *   盘中同步股票 / 盘中同步虚拟货币 → 每 15 分钟同步一次（WorkManager 周期下限）
 * - 其余情况（含默认不刷盘中的组合）→ 每 4 小时同步一次
 *
 * 默认两个开关都关时，盘中把 STOCK/FUND/CRYPTO 全过滤掉，按 15 分钟唤醒只是空转，
 * 所以盘中同样走 4 小时档（见 [SyncStrategy.getCurrentSyncIntervalMillis]）。
 * 非交易时段三类资产都随 4 小时档自动同步。
 */
object PriceSyncScheduler {

    // WorkManager 的退避下限是 WorkRequest.MIN_BACKOFF_MILLIS（10 分钟），低于它的值会被
    // 静默夹取。原先写死 10 秒，实际一律按 10 分钟走，还让人误以为失败后很快能重试。
    private val MIN_BACKOFF_MILLIS = WorkRequest.MIN_BACKOFF_MILLIS
    private const val MAX_BACKOFF_MILLIS = 5 * 60 * 60_000L

    fun scheduleDailySync(context: Context) {
        scheduleSmartSync(context)
    }

    /**
     * 根据当前是否处于交易时段，选择同步间隔并调度后台任务。
     *
     * @param runImmediately true=立即先跑一次（App 冷启动/用户开启开关时）；
     *   false=间隔到期后再跑（Worker 跑完一轮后自我续期时必须用 false，
     *   否则 UPDATE 替换后 initialDelay=0 会立刻又跑一次，形成无限紧循环）。
     */
    fun scheduleSmartSync(context: Context, runImmediately: Boolean = true) {
        val now = nowShanghai()
        val inTrading = SyncStrategy.isInTradingHours(now)
        // 盘中是否有资产真的要刷：任一子开关打开即成立。两个都关时盘中只唤醒不刷价，
        // 没必要按 15 分钟空转（见 SyncStrategy.getCurrentSyncIntervalMillis 的说明）。
        val prefs = PriceSyncPreferencesManager.getInstance(context)
        val intradaySyncActive =
            prefs.isStockIntradaySyncEnabled() || prefs.isCryptoAutoSyncEnabled()
        // 4 小时档下，20:00 那轮之后的下一轮会落到次日 00:00，把 21:30 补偿整个跳过。
        // 这时把下一轮提前到 21:30；仍取 min(原间隔, 距 21:30 的时长)，白天轮次不受影响。
        //
        // **这里曾经多一个 `!intradaySyncActive` 前置条件，是错的（已删）**：
        // 非交易时段的间隔恒为 4 小时（15 分钟档要求「交易时段 且 盘中同步开着」），
        // 与这个开关无关。于是被排除掉的恰恰是**开着盘中同步**的用户——他们 19:07 那轮
        // 之后直接跳到 23:07，21:30 的补偿窗口被整段跳过，当晚 20:00 后公布的基金净值
        // 永远进不来（用户实测：21:33 看到的净资产比手动刷新少 ¥382.66）。
        // 15:00 前的白天轮次由判定内部挡住，删掉这个条件不会让白天误介入。
        //
        // P2-03（2026-12-31）：再加一档「收盘补偿重试窗口」。21:30 补偿失败后排的 15 分钟重试
        // 用的是同一个 unique name；21:33 冷启动走 runImmediately=false 续期时，已过 21:30
        // → 上面那条预排不成立 → 之前会按 4 小时档 UPDATE 把重试顶掉（当晚补偿就此结束）。
        // 现在交给纯函数 [planPeriodicSyncSchedule] 统一算：已过 21:30 且今晚补偿未完成、
        // 尝试次数未耗尽 → 间隔与首跑延迟都取 15 分钟档（与 scheduleCloseRefreshRetry 一致）。
        val todayKey = now.toLocalDate().toString()
        val attemptsToday = if (prefs.getCloseRefreshAttemptDate() == todayKey) {
            prefs.getCloseRefreshAttemptCount()
        } else {
            0
        }
        val schedule = planPeriodicSyncSchedule(
            now = now,
            runImmediately = runImmediately,
            inTrading = inTrading,
            intradaySyncActive = intradaySyncActive,
            lastCloseRefreshMillis = prefs.getLastCloseRefreshTimeMillis(),
            closeRefreshAttemptsToday = attemptsToday
        )
        val intervalMinutes = schedule.intervalMinutes
        val initialDelayMillis = schedule.initialDelayMillis

        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .setRequiresCharging(false)
            .setRequiresBatteryNotLow(true)
            .build()

        // 加一点抖动，避免所有设备在整点同时重试把接口打挂
        val jitter = Random.nextLong(0, MIN_BACKOFF_MILLIS / 2)
        val backoffDelay = (MIN_BACKOFF_MILLIS + jitter).coerceAtMost(MAX_BACKOFF_MILLIS)

        val request = PeriodicWorkRequestBuilder<PriceSyncWorker>(intervalMinutes, TimeUnit.MINUTES)
            .setConstraints(constraints)
            .setInitialDelay(if (runImmediately) 0L else initialDelayMillis, TimeUnit.MILLISECONDS)
            .setBackoffCriteria(
                BackoffPolicy.EXPONENTIAL,
                backoffDelay,
                TimeUnit.MILLISECONDS
            )
            .addTag(PriceSyncWorker.WORK_NAME)
            .build()

        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            PriceSyncWorker.WORK_NAME,
            ExistingPeriodicWorkPolicy.UPDATE,
            request
        )

        AppLogger.i(
            "智能价格同步已调度，当前${if (inTrading) "交易时段" else "非交易时段"}，" +
                "间隔: ${intervalMinutes}分钟" +
                when {
                    schedule.preScheduled ->
                        "，下一轮提前到 21:30 收盘补偿（约 ${initialDelayMillis / 60_000} 分钟后）"
                    schedule.retryWindow ->
                        "，收盘补偿重试窗口（今晚已尝试 ${attemptsToday} 次，" +
                            "约 ${initialDelayMillis / 60_000} 分钟后重试，仍按 $intervalMinutes 分钟周期续期）"
                    runImmediately -> "，立即执行一次"
                    else -> ""
                },
            "PriceSyncScheduler"
        )
    }

    fun cancelDailySync(context: Context) {
        WorkManager.getInstance(context).cancelUniqueWork(PriceSyncWorker.WORK_NAME)
        AppLogger.i("自动价格同步已取消", "PriceSyncScheduler")
    }

    /**
     * 收盘后补偿失败时的短间隔重试调度。
     *
     * 普通周期在非交易时段是 4 小时，21:31 失败后下一轮会拖到凌晨，重试上限就形同虚设。
     * 这里改排 15 分钟周期、15 分钟后首跑，让同一晚还能再补 1~2 次（上限见
     * [MAX_CLOSE_REFRESH_RETRIES]）；补偿成功或放弃后，Worker 会调用
     * [scheduleSmartSync] 把间隔恢复成 15 分钟/4 小时自适应。
     *
     * P2-03（2026-12-31）：这条重试档曾会被 21:33 冷启动的 [scheduleSmartSync]
     * （`runImmediately=false`，4 小时周期 + UPDATE）当场顶掉。现在
     * [shouldScheduleCloseRefreshRetry] 为真时 [scheduleSmartSync] 走同一档（15 分钟周期 +
     * 15 分钟首跑），两处口径一致，谁后调度都不会把当晚的重试取消。
     */
    fun scheduleCloseRefreshRetry(context: Context) {
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .setRequiresCharging(false)
            .setRequiresBatteryNotLow(true)
            .build()

        val jitter = Random.nextLong(0, MIN_BACKOFF_MILLIS / 2)
        val backoffDelay = (MIN_BACKOFF_MILLIS + jitter).coerceAtMost(MAX_BACKOFF_MILLIS)
        val intervalMinutes = SyncStrategy.MIN_SYNC_INTERVAL_MINUTES.toLong()

        val request = PeriodicWorkRequestBuilder<PriceSyncWorker>(intervalMinutes, TimeUnit.MINUTES)
            .setConstraints(constraints)
            .setInitialDelay(intervalMinutes, TimeUnit.MINUTES)
            .setBackoffCriteria(
                BackoffPolicy.EXPONENTIAL,
                backoffDelay,
                TimeUnit.MILLISECONDS
            )
            .addTag(PriceSyncWorker.WORK_NAME)
            .build()

        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            PriceSyncWorker.WORK_NAME,
            ExistingPeriodicWorkPolicy.UPDATE,
            request
        )

        AppLogger.i("收盘后补偿未完成，${intervalMinutes} 分钟后重试（同一晚最多重试 $MAX_CLOSE_REFRESH_RETRIES 次）", "PriceSyncScheduler")
    }
}
