package com.example.stockdiary.data.repository

import android.content.Context
import android.content.SharedPreferences
import com.example.stockdiary.common.MarketClock
import com.example.stockdiary.data.price.PriceRoundLineage
import com.example.stockdiary.data.price.SKIP_REASON_FUND_NAV_STALE
import com.example.stockdiary.data.price.SnapshotWriteLineage
import com.example.stockdiary.data.price.SyncResult
import com.example.stockdiary.common.isSameShanghaiDate
import java.time.LocalDate

/**
 * 自动价格同步偏好管理
 *
 * 2027-01-01 起从 data.sync 搬入 data.repository：它的主要消费方包括
 * SnapshotRepository（repository 层），留在 sync 包会造成 repository → sync 反向依赖。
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
     * 盘中（9:30–15:00）是否也自动同步虚拟货币（界面「盘中同步虚拟货币」）。
     *
     * 默认 false：与股票/基金同口径——非交易时段仍随自动同步刷新（4 小时档），
     * 只是交易时段不刷。true = 交易时段也按 15 分钟档刷虚拟货币。
     * 见 [com.example.stockdiary.data.sync.PriceSyncWorker] / SyncStrategy.shouldAutoSyncType。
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
     * 返回 null 表示从未有过全量同步记录（老用户升级 / 纯手工导入），**或那一轮不在
     * [today] 这一天**（跨日按无记录回落），此时落点沿用旧口径。
     *
     * ## P2-04（2026-12-31）：只认「当日」的全量同步结果
     *
     * 原先只存计数、不存日期，于是前一日那一轮的「不完整」会**永久生效**：
     * 次日用户改完持仓走 `SnapshotRepository.refreshTodayAfterAssetChange`，读到的还是
     * 昨天那条截断记录 → 直接 return，首页数字已变、历史页今日点却不动；纯加密 / 存款
     * 组合甚至能一直卡到手动刷新。
     * 现场语义是「兜底落点要不要复用**最近一轮**全量同步的可信度」，隔夜的那轮与今天的
     * 快照无关（今天的价根本不是它取回来的），所以判据加上日期：缺完成时间戳（老版本
     * 升级上来的残留）或不在 [today] 这一天 → 一律按「没有记录」回落。
     *
     * @param today 判定用的日期（北京时间语义），默认取 [MarketClock.today]
     */
    fun getLastFullSyncResult(today: LocalDate = MarketClock.today()): SyncResult? {
        if (!prefs.contains(KEY_LAST_FULL_SYNC_SUCCESS)) return null
        val recordedAt = prefs.getLong(KEY_LAST_FULL_SYNC_AT, 0L)
        if (recordedAt <= 0L || !isSameShanghaiDate(recordedAt, today)) return null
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

    /**
     * 记录一轮全组合同步的结果摘要。
     *
     * @param completedAtMillis 该轮完成时刻（毫秒时间戳），[getLastFullSyncResult] 用它判「当日」。
     *   调用方有本轮的 `roundCompletedAtMillis` 就传它（与日志里的轮次时间对齐），
     *   否则用默认的当前时刻。
     */
    fun setLastFullSyncResult(
        result: SyncResult,
        completedAtMillis: Long = System.currentTimeMillis()
    ) {
        prefs.edit()
            .putInt(KEY_LAST_FULL_SYNC_SUCCESS, result.successCount)
            .putInt(KEY_LAST_FULL_SYNC_FAILED, result.failedCount)
            .putInt(KEY_LAST_FULL_SYNC_SKIPPED, result.skippedCount)
            .putInt(KEY_LAST_FULL_SYNC_STALE_FUNDS, result.staleFundNavCount)
            .putBoolean(KEY_LAST_FULL_SYNC_TRUNCATED, result.truncatedByTimeLimit)
            .putLong(KEY_LAST_FULL_SYNC_AT, completedAtMillis)
            .apply()
    }

    /**
     * 记录最近一轮真正产出新价的同步轮次（快照 `priceRound` / `staleAssets` 血缘）。
     *
     * 不能复用 [setLastSyncTimeMillis]：它受冷启动 2 小时节流口径控制（截断/基金 T-1
     * 时故意不推进），而手动刷新、局部导入等场景从不写它，导致快照把 15:47 的轮次
     * 记成 13:50。这里只认「本轮确有价格写入」且完成时刻不倒退的轮次。
     */
    fun recordPriceRound(
        roundId: Int,
        completedAtMillis: Long,
        successCount: Int,
        updatedAssetIds: Set<Long>
    ) {
        if (successCount <= 0 || completedAtMillis <= 0L) return
        val existing = getLastPriceRound()
        if (existing != null && completedAtMillis < existing.completedAtMillis) return
        prefs.edit()
            .putInt(KEY_LAST_PRICE_ROUND_ID, roundId)
            .putLong(KEY_LAST_PRICE_ROUND_AT, completedAtMillis)
            .putInt(KEY_LAST_PRICE_ROUND_SUCCESS, successCount)
            .putStringSet(
                KEY_LAST_PRICE_ROUND_ASSET_IDS,
                updatedAssetIds.mapTo(HashSet()) { it.toString() }
            )
            .apply()
    }

    /** 最近一轮真正产出新价的同步轮次；null = 尚无血缘记录（升级老用户/从未成功同步） */
    fun getLastPriceRound(): PriceRoundLineage? {
        val at = prefs.getLong(KEY_LAST_PRICE_ROUND_AT, 0L)
        if (at <= 0L) return null
        val success = prefs.getInt(KEY_LAST_PRICE_ROUND_SUCCESS, 0)
        val ids = prefs.getStringSet(KEY_LAST_PRICE_ROUND_ASSET_IDS, null)
            ?.mapNotNull { it.toLongOrNull() }
            ?.toSet()
            .orEmpty()
        return PriceRoundLineage(
            roundId = prefs.getInt(KEY_LAST_PRICE_ROUND_ID, 0),
            completedAtMillis = at,
            successCount = success,
            updatedAssetIds = ids
        )
    }

    /** 记录某天最近一次快照写入的价格轮次，用于避免旧轮/同轮重复覆盖。 */
    fun recordSnapshotWriteLineage(date: String, roundId: Int, roundAtMillis: Long) {
        if (date.isBlank() || roundAtMillis <= 0L) return
        prefs.edit()
            .putString(KEY_LAST_SNAPSHOT_WRITE_DATE, date)
            .putInt(KEY_LAST_SNAPSHOT_WRITE_ROUND_ID, roundId)
            .putLong(KEY_LAST_SNAPSHOT_WRITE_ROUND_AT, roundAtMillis)
            .apply()
    }

    /** 某天最近一次快照写入的价格轮次；null = 没有可用的写入血缘 */
    fun getLastSnapshotWriteLineage(): SnapshotWriteLineage? {
        val date = prefs.getString(KEY_LAST_SNAPSHOT_WRITE_DATE, null) ?: return null
        val at = prefs.getLong(KEY_LAST_SNAPSHOT_WRITE_ROUND_AT, 0L)
        if (date.isBlank() || at <= 0L) return null
        return SnapshotWriteLineage(
            date = date,
            roundId = prefs.getInt(KEY_LAST_SNAPSHOT_WRITE_ROUND_ID, 0),
            roundAtMillis = at
        )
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

    /** 一轮价格同步收尾时补偿轮要写的偏好动作。 */
    sealed interface CloseRefreshPrefsUpdate {
        data class Completed(val completedAtMillis: Long) : CloseRefreshPrefsUpdate
        data class Attempt(val date: String) : CloseRefreshPrefsUpdate
    }

    /**
     * 一轮价格同步收尾的所有偏好键合并进**一次** `apply()`：
     * 成功通知时间、上次同步时间、清零连续失败/错误类型、补偿轮完成或尝试次数。
     *
     * 原先 Worker 收尾按条件逐键写入（一轮 4~7 次 apply），后台每 15 分钟一轮就是多次磁盘写。
     *
     * @return 若记录了补偿尝试，返回该日期累计尝试次数（供 Worker 判断重试上限）；否则 null
     */
    fun applySyncRoundFinish(
        successNotifyAtMillis: Long? = null,
        lastSyncAtMillis: Long? = null,
        clearConsecutiveFailures: Boolean = false,
        clearLastErrorType: Boolean = false,
        closeRefresh: CloseRefreshPrefsUpdate? = null
    ): Int? {
        val editor = prefs.edit()
        var dirty = false
        if (successNotifyAtMillis != null) {
            editor.putLong(KEY_LAST_SUCCESS_NOTIFY_TIME, successNotifyAtMillis)
            dirty = true
        }
        if (lastSyncAtMillis != null) {
            editor.putLong(KEY_LAST_SYNC_TIME, lastSyncAtMillis)
            dirty = true
        }
        if (clearConsecutiveFailures) {
            editor.putInt(KEY_CONSECUTIVE_FAILURES, 0)
            dirty = true
        }
        if (clearLastErrorType) {
            editor.putString(KEY_LAST_ERROR_TYPE, null)
            dirty = true
        }
        var attempts: Int? = null
        when (closeRefresh) {
            is CloseRefreshPrefsUpdate.Completed -> {
                editor.putLong(KEY_LAST_CLOSE_REFRESH_TIME, closeRefresh.completedAtMillis)
                editor.remove(KEY_CLOSE_REFRESH_ATTEMPT_DATE)
                editor.remove(KEY_CLOSE_REFRESH_ATTEMPT_COUNT)
                dirty = true
            }
            is CloseRefreshPrefsUpdate.Attempt -> {
                val sameDay = prefs.getString(KEY_CLOSE_REFRESH_ATTEMPT_DATE, null) == closeRefresh.date
                val next = if (sameDay) prefs.getInt(KEY_CLOSE_REFRESH_ATTEMPT_COUNT, 0) + 1 else 1
                editor.putString(KEY_CLOSE_REFRESH_ATTEMPT_DATE, closeRefresh.date)
                editor.putInt(KEY_CLOSE_REFRESH_ATTEMPT_COUNT, next)
                dirty = true
                attempts = next
            }
            null -> Unit
        }
        if (dirty) editor.apply()
        return attempts
    }

    /**
     * 失败收尾合并写盘：连续失败计数（可取 0 表示已清零）、错误类型、错误时间一次 apply。
     */
    fun recordSyncFailure(errorType: String, atMillis: Long, persistedFailureCount: Int) {
        prefs.edit()
            .putInt(KEY_CONSECUTIVE_FAILURES, persistedFailureCount)
            .putString(KEY_LAST_ERROR_TYPE, errorType)
            .putLong(KEY_LAST_ERROR_TIME, atMillis)
            .apply()
    }

    /**
     * 清掉与「上一份数据集」绑定的派生同步状态：恢复备份后下一轮判定不能沿用恢复前的
     * 价格轮次血缘 / 写入血缘 / 2 小时节流时间戳 / 上次全量结果（否则旧轮次会跳过当天首个落点，
     * 或旧 as-of 让备份里的旧价被当成今日收盘价）。
     *
     * 保留用户显式设置（自动同步三个开关）与通知降频时间戳。
     */
    fun clearDerivedSyncState() {
        prefs.edit()
            .remove(KEY_LAST_SYNC_TIME)
            .remove(KEY_LAST_FULL_SYNC_SUCCESS)
            .remove(KEY_LAST_FULL_SYNC_FAILED)
            .remove(KEY_LAST_FULL_SYNC_SKIPPED)
            .remove(KEY_LAST_FULL_SYNC_STALE_FUNDS)
            .remove(KEY_LAST_FULL_SYNC_TRUNCATED)
            .remove(KEY_LAST_FULL_SYNC_AT)
            .remove(KEY_CONSECUTIVE_FAILURES)
            .remove(KEY_LAST_ERROR_TYPE)
            .remove(KEY_LAST_ERROR_TIME)
            .remove(KEY_LAST_PRICE_ROUND_ID)
            .remove(KEY_LAST_PRICE_ROUND_AT)
            .remove(KEY_LAST_PRICE_ROUND_SUCCESS)
            .remove(KEY_LAST_PRICE_ROUND_ASSET_IDS)
            .remove(KEY_LAST_SNAPSHOT_WRITE_DATE)
            .remove(KEY_LAST_SNAPSHOT_WRITE_ROUND_ID)
            .remove(KEY_LAST_SNAPSHOT_WRITE_ROUND_AT)
            .remove(KEY_CLOSE_REFRESH_ATTEMPT_DATE)
            .remove(KEY_CLOSE_REFRESH_ATTEMPT_COUNT)
            .remove(KEY_LAST_CLOSE_REFRESH_TIME)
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
        /** 那一轮全量同步的完成时刻（[getLastFullSyncResult] 用它判「当日」，P2-04） */
        private const val KEY_LAST_FULL_SYNC_AT = "last_full_sync_at"
        private const val KEY_CONSECUTIVE_FAILURES = "consecutive_sync_failures"
        private const val KEY_LAST_ERROR_TYPE = "last_sync_error_type"
        private const val KEY_LAST_ERROR_TIME = "last_sync_error_time"
        private const val KEY_LAST_SUCCESS_NOTIFY_TIME = "last_success_notify_time"
        private const val KEY_LAST_CLOSE_REFRESH_TIME = "last_close_refresh_time"
        private const val KEY_CLOSE_REFRESH_ATTEMPT_DATE = "close_refresh_attempt_date"
        private const val KEY_CLOSE_REFRESH_ATTEMPT_COUNT = "close_refresh_attempt_count"
        private const val KEY_LAST_PRICE_ROUND_ID = "last_price_round_id"
        private const val KEY_LAST_PRICE_ROUND_AT = "last_price_round_at"
        private const val KEY_LAST_PRICE_ROUND_SUCCESS = "last_price_round_success"
        private const val KEY_LAST_PRICE_ROUND_ASSET_IDS = "last_price_round_asset_ids"
        private const val KEY_LAST_SNAPSHOT_WRITE_DATE = "last_snapshot_write_date"
        private const val KEY_LAST_SNAPSHOT_WRITE_ROUND_ID = "last_snapshot_write_round_id"
        private const val KEY_LAST_SNAPSHOT_WRITE_ROUND_AT = "last_snapshot_write_round_at"

        @Volatile
        private var instance: PriceSyncPreferencesManager? = null

        fun getInstance(context: Context): PriceSyncPreferencesManager {
            return instance ?: synchronized(this) {
                instance ?: PriceSyncPreferencesManager(context.applicationContext).also { instance = it }
            }
        }
    }
}
