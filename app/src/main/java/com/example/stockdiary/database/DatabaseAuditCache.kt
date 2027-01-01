package com.example.stockdiary.database

import android.content.Context
import android.content.SharedPreferences
import com.example.stockdiary.common.MarketClock
import java.time.LocalDate

/**
 * 启动数据库体检的「每天最多一次」门控 + 体检结果缓存。
 *
 * - 门控：当天已成功体检过则跳过；`runIfDue` 里体检抛异常时不写日期，下次启动重试。
 * - 缓存：把 `invalidSnapshotDates` 写入 prefs，历史页在缓存为 0 时短路整表脏日期扫描。
 */
internal class DatabaseAuditCache(
    private val prefs: SharedPreferences,
    private val today: () -> LocalDate = { MarketClock.today() }
) {

    fun shouldRunToday(): Boolean =
        prefs.getString(KEY_LAST_AUDIT_DATE, null) != today().toString()

    /**
     * 当天尚未体检时执行 [run]，**成功返回后才记录日期与缓存**。
     * 体检抛异常时日期不置位（下次启动仍会重试）。
     */
    fun runIfDue(run: () -> DatabaseAuditReport): DatabaseAuditReport? {
        if (!shouldRunToday()) return null
        val report = run()
        recordSuccess(report)
        return report
    }

    private fun recordSuccess(report: DatabaseAuditReport) {
        prefs.edit()
            .putString(KEY_LAST_AUDIT_DATE, today().toString())
            .putInt(KEY_INVALID_SNAPSHOT_DATES, report.invalidSnapshotDates)
            .apply()
    }

    /** 最近一次成功体检缓存的脏日期快照行数；从未体检过返回 null（调用方按「未知」走全量扫描）。 */
    fun cachedInvalidSnapshotDates(): Int? =
        if (prefs.contains(KEY_INVALID_SNAPSHOT_DATES)) {
            prefs.getInt(KEY_INVALID_SNAPSHOT_DATES, 0)
        } else {
            null
        }

    companion object {
        const val PREFS_NAME = "database_audit_cache"
        private const val KEY_LAST_AUDIT_DATE = "last_audit_date"
        private const val KEY_INVALID_SNAPSHOT_DATES = "invalid_snapshot_dates"

        fun getInstance(context: Context): DatabaseAuditCache {
            val prefs = context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            return DatabaseAuditCache(prefs)
        }
    }
}
