package com.example.stockdiary.data.sync

import android.content.Context
import android.content.SharedPreferences

/**
 * 自动价格同步偏好管理
 */
class PriceSyncPreferencesManager(context: Context) {

    private val prefs: SharedPreferences = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun isAutoSyncEnabled(): Boolean = prefs.getBoolean(KEY_ENABLED, false)

    fun setAutoSyncEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_ENABLED, enabled).apply()
    }

    /**
     * 盘中（9:30–15:00）是否也自动同步股票 / 场内基金。
     *
     * 默认 false：后台只在盘后 / 非交易时段刷股票，捕获收盘价即止，不在盘中反复刷
     * （用户不要盘中刷新）。true = 维持旧的「盘中 15 分钟」节奏。见 [com.example.stockdiary.data.sync.PriceSyncWorker]。
     */
    fun isStockIntradaySyncEnabled(): Boolean = prefs.getBoolean(KEY_STOCK_INTRADAY_SYNC, false)

    fun setStockIntradaySyncEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_STOCK_INTRADAY_SYNC, enabled).apply()
    }

    /**
     * 是否自动同步虚拟货币。默认 false：加密 24/7 交易、与 A 股时钟错拍，
     * 用户只想在点「刷新」时手动刷，故后台默认不碰。见 [com.example.stockdiary.data.sync.PriceSyncWorker]。
     */
    fun isCryptoAutoSyncEnabled(): Boolean = prefs.getBoolean(KEY_CRYPTO_AUTO_SYNC, false)

    fun setCryptoAutoSyncEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_CRYPTO_AUTO_SYNC, enabled).apply()
    }

    fun getLastSyncTimeMillis(): Long = prefs.getLong(KEY_LAST_SYNC_TIME, 0L)

    fun setLastSyncTimeMillis(timeMillis: Long) {
        prefs.edit().putLong(KEY_LAST_SYNC_TIME, timeMillis).apply()
    }

    /**
     * 最近一轮「全组合」同步的结果快照（截断 / 全跳过 / 失败率 / 基金净值是否仍 T-1）。
     *
     * 供三条**没有本轮 SyncResult** 的兜底落点复用 [snapshotSkipReason]：
     * 每日兜底快照 Worker、冷启动 LEGACY 落点、以及 21:30 补偿后的补位。
     * 只记录全组合场景（见 [PriceSyncCoordinator]），详情页/批量/导入这类局部同步
     * 不写这里，避免用 3 个标的失败率去否决整张快照。
     *
     * 返回 null 表示从未有过全量同步记录（老用户升级 / 纯手工导入），此时落点沿用旧口径。
     */
    fun getLastFullSyncResult(): SyncResult? {
        if (!prefs.contains(KEY_LAST_FULL_SYNC_SUCCESS)) return null
        val success = prefs.getInt(KEY_LAST_FULL_SYNC_SUCCESS, 0)
        val failed = prefs.getInt(KEY_LAST_FULL_SYNC_FAILED, 0)
        val skipped = prefs.getInt(KEY_LAST_FULL_SYNC_SKIPPED, 0)
        val staleFunds = prefs.getInt(KEY_LAST_FULL_SYNC_STALE_FUNDS, 0)
        val truncated = prefs.getBoolean(KEY_LAST_FULL_SYNC_TRUNCATED, false)
        val skippedByReason = mutableMapOf<String, Int>()
        if (staleFunds > 0) skippedByReason[SKIP_REASON_FUND_NAV_STALE] = staleFunds
        val otherSkipped = skipped - staleFunds
        if (otherSkipped > 0) skippedByReason["历史跳过"] = otherSkipped
        return SyncResult(
            successCount = success,
            failedCount = failed,
            truncatedByTimeLimit = truncated,
            skippedByReason = skippedByReason
        )
    }

    fun setLastFullSyncResult(result: SyncResult) {
        prefs.edit()
            .putInt(KEY_LAST_FULL_SYNC_SUCCESS, result.successCount)
            .putInt(KEY_LAST_FULL_SYNC_FAILED, result.failedCount)
            .putInt(KEY_LAST_FULL_SYNC_SKIPPED, result.skippedCount)
            .putInt(KEY_LAST_FULL_SYNC_STALE_FUNDS, result.staleFundNavCount)
            .putBoolean(KEY_LAST_FULL_SYNC_TRUNCATED, result.truncatedByTimeLimit)
            .apply()
    }

    fun getConsecutiveFailureCount(): Int = prefs.getInt(KEY_CONSECUTIVE_FAILURES, 0)

    fun setConsecutiveFailureCount(count: Int) {
        prefs.edit().putInt(KEY_CONSECUTIVE_FAILURES, count).apply()
    }

    fun getLastErrorType(): String? = prefs.getString(KEY_LAST_ERROR_TYPE, null)

    fun setLastErrorType(errorType: String?) {
        prefs.edit().putString(KEY_LAST_ERROR_TYPE, errorType).apply()
    }

    /** 上次弹「同步完成」通知的时间（用于给成功通知降频，见 PriceSyncWorker） */
    fun getLastSuccessNotifyTimeMillis(): Long = prefs.getLong(KEY_LAST_SUCCESS_NOTIFY_TIME, 0L)

    fun setLastSuccessNotifyTimeMillis(timeMillis: Long) {
        prefs.edit().putLong(KEY_LAST_SUCCESS_NOTIFY_TIME, timeMillis).apply()
    }

    fun getLastErrorTimeMillis(): Long = prefs.getLong(KEY_LAST_ERROR_TIME, 0L)

    fun setLastErrorTimeMillis(timeMillis: Long) {
        prefs.edit().putLong(KEY_LAST_ERROR_TIME, timeMillis).apply()
    }

    /**
     * 「今天收盘后补偿刷新成功」的时间戳（一个 long，默认 0）。
     *
     * [com.example.stockdiary.data.sync.PriceSyncWorker] 每轮只读它判断今天是否已补偿：
     * 零网络、零额外任务，比单独排一个 21:30 Worker 更抗后台压制。
     */
    fun getLastCloseRefreshTimeMillis(): Long = prefs.getLong(KEY_LAST_CLOSE_REFRESH_TIME, 0L)

    fun setLastCloseRefreshTimeMillis(timeMillis: Long) {
        prefs.edit().putLong(KEY_LAST_CLOSE_REFRESH_TIME, timeMillis).apply()
    }

    /** 补偿轮「今晚已尝试」的日期（yyyy-MM-dd，北京时间）；跨天自动归零计数 */
    fun getCloseRefreshAttemptDate(): String? = prefs.getString(KEY_CLOSE_REFRESH_ATTEMPT_DATE, null)

    /** 补偿轮今晚已尝试次数（与 [getCloseRefreshAttemptDate] 配套使用） */
    fun getCloseRefreshAttemptCount(): Int = prefs.getInt(KEY_CLOSE_REFRESH_ATTEMPT_COUNT, 0)

    /**
     * 记录一次补偿尝试。
     *
     * 日期变化时从 1 重新计数；同一晚累计，供
     * [com.example.stockdiary.data.sync.shouldAttemptCloseRefresh] 判断是否已达重试上限。
     */
    fun recordCloseRefreshAttempt(date: String) {
        val sameDay = prefs.getString(KEY_CLOSE_REFRESH_ATTEMPT_DATE, null) == date
        val next = if (sameDay) getCloseRefreshAttemptCount() + 1 else 1
        prefs.edit()
            .putString(KEY_CLOSE_REFRESH_ATTEMPT_DATE, date)
            .putInt(KEY_CLOSE_REFRESH_ATTEMPT_COUNT, next)
            .apply()
    }

    /** 补偿成功后清空重试计数（保留成功时间戳） */
    fun clearCloseRefreshAttempts() {
        prefs.edit()
            .remove(KEY_CLOSE_REFRESH_ATTEMPT_DATE)
            .remove(KEY_CLOSE_REFRESH_ATTEMPT_COUNT)
            .apply()
    }

    companion object {
        private const val PREFS_NAME = "price_sync_prefs"
        private const val KEY_ENABLED = "auto_price_sync_enabled"
        private const val KEY_STOCK_INTRADAY_SYNC = "stock_intraday_sync_enabled"
        private const val KEY_CRYPTO_AUTO_SYNC = "crypto_auto_sync_enabled"
        private const val KEY_LAST_SYNC_TIME = "last_price_sync_time"
        private const val KEY_LAST_FULL_SYNC_SUCCESS = "last_full_sync_success"
        private const val KEY_LAST_FULL_SYNC_FAILED = "last_full_sync_failed"
        private const val KEY_LAST_FULL_SYNC_SKIPPED = "last_full_sync_skipped"
        private const val KEY_LAST_FULL_SYNC_STALE_FUNDS = "last_full_sync_stale_funds"
        private const val KEY_LAST_FULL_SYNC_TRUNCATED = "last_full_sync_truncated"
        private const val KEY_CONSECUTIVE_FAILURES = "consecutive_sync_failures"
        private const val KEY_LAST_ERROR_TYPE = "last_sync_error_type"
        private const val KEY_LAST_ERROR_TIME = "last_sync_error_time"
        private const val KEY_LAST_SUCCESS_NOTIFY_TIME = "last_success_notify_time"
        private const val KEY_LAST_CLOSE_REFRESH_TIME = "last_close_refresh_time"
        private const val KEY_CLOSE_REFRESH_ATTEMPT_DATE = "close_refresh_attempt_date"
        private const val KEY_CLOSE_REFRESH_ATTEMPT_COUNT = "close_refresh_attempt_count"

        @Volatile
        private var instance: PriceSyncPreferencesManager? = null

        fun getInstance(context: Context): PriceSyncPreferencesManager {
            return instance ?: synchronized(this) {
                instance ?: PriceSyncPreferencesManager(context.applicationContext).also { instance = it }
            }
        }
    }
}
