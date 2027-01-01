package com.example.stockdiary.database

import androidx.room.RoomDatabase
import androidx.sqlite.db.SupportSQLiteDatabase
import com.example.stockdiary.utils.AppLogger
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * 数据库维护工具：空闲页比例触发的 VACUUM、连接打开时的 PRAGMA optimize，
 * 以及启动体检用的数据库规模统计。
 *
 * 为什么 VACUUM 要按阈值决定而不是每次清库/恢复都做：
 * VACUUM 会重建整库文件（临时空间 ≈ 库大小、耗时随库体积线性增长）。清库/恢复后
 * 空闲页占比高才值得做；阈值以下直接跳过，避免小删除也全库重写。
 */
internal object DatabaseMaintenance {

    /** 空闲页占比达到该阈值才执行 VACUUM（20%） */
    internal const val VACUUM_FREE_RATIO_THRESHOLD = 0.20

    /** 启动体检日志里固定统计的 7 张业务表 */
    internal val REPORTED_TABLES = listOf(
        "assets",
        "asset_snapshots",
        "asset_snapshot_details",
        "dividend",
        "transactions",
        "stock_basic",
        "fund_nav_cache"
    )

    internal data class DatabaseSizeInfo(
        val pageCount: Long,
        val pageSize: Long,
        val freelistCount: Long,
        val walBytes: Long,
        val shmBytes: Long,
        val tableRowCounts: Map<String, Long>
    ) {
        val databaseBytes: Long get() = pageCount * pageSize

        /** 一行可读摘要：page_count*page_size、wal/shm 字节数、7 表行数。 */
        fun summary(): String {
            val rows = REPORTED_TABLES.joinToString(" ") { table ->
                "$table=${tableRowCounts[table] ?: 0}"
            }
            return "dbBytes=$databaseBytes（page_count=$pageCount×page_size=$pageSize）, " +
                "walBytes=$walBytes, shmBytes=$shmBytes, rows: $rows"
        }
    }

    /**
     * 空闲页比例是否达到 VACUUM 阈值。
     * 纯函数，供单测钉住「只有阈值以上才执行」。
     */
    internal fun shouldVacuum(
        freelistCount: Long,
        pageCount: Long,
        threshold: Double = VACUUM_FREE_RATIO_THRESHOLD
    ): Boolean {
        if (pageCount <= 0 || freelistCount <= 0) return false
        return freelistCount.toDouble() / pageCount.toDouble() >= threshold
    }

    /**
     * 连接打开时执行 `PRAGMA optimize`：让 SQLite 按历史查询分布维护 planner 统计，
     * 轻量、无 schema 变更；失败只记日志，不阻断打开。
     */
    internal fun optimizeOnOpen(db: SupportSQLiteDatabase) {
        runCatching { db.execSQL("PRAGMA optimize") }
            .onFailure { AppLogger.w("PRAGMA optimize 失败: ${it.message}", "DatabaseMaintenance") }
    }

    internal fun roomCallback(): RoomDatabase.Callback = object : RoomDatabase.Callback() {
        override fun onOpen(db: SupportSQLiteDatabase) {
            super.onOpen(db)
            optimizeOnOpen(db)
        }
    }

    /**
     * 清库 / 恢复后调用：**调用方必须在事务外、维护闸内**。
     *
     * @return true = 实际执行了 VACUUM；false = 未达阈值或库为空而跳过
     */
    internal fun vacuumIfNeeded(
        db: StockDatabase,
        threshold: Double = VACUUM_FREE_RATIO_THRESHOLD
    ): Boolean {
        val sqlite = db.openHelper.writableDatabase
        val pageCount = queryLong(sqlite, "PRAGMA page_count")
        val freelistCount = queryLong(sqlite, "PRAGMA freelist_count")
        if (!shouldVacuum(freelistCount, pageCount, threshold)) {
            AppLogger.i(
                "跳过 VACUUM：freelist=$freelistCount/$pageCount（阈值 $threshold）",
                "DatabaseMaintenance"
            )
            return false
        }
        val startedAt = System.nanoTime()
        sqlite.execSQL("VACUUM")
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt)
        AppLogger.i(
            "VACUUM 完成：freelist $freelistCount/$pageCount，耗时 ${elapsedMs}ms",
            "DatabaseMaintenance"
        )
        return true
    }

    /** 启动体检的数据库规模统计（page_count*page_size、wal/shm 大小、7 表行数）。 */
    internal fun collectSizeInfo(db: SupportSQLiteDatabase, dbFile: File): DatabaseSizeInfo {
        val pageCount = queryLong(db, "PRAGMA page_count")
        val pageSize = queryLong(db, "PRAGMA page_size")
        val freelistCount = queryLong(db, "PRAGMA freelist_count")
        val rowCounts = LinkedHashMap<String, Long>(REPORTED_TABLES.size)
        for (table in REPORTED_TABLES) {
            rowCounts[table] = queryLong(db, "SELECT COUNT(*) FROM $table")
        }
        return DatabaseSizeInfo(
            pageCount = pageCount,
            pageSize = pageSize,
            freelistCount = freelistCount,
            walBytes = File(dbFile.path + "-wal").length(),
            shmBytes = File(dbFile.path + "-shm").length(),
            tableRowCounts = rowCounts
        )
    }

    private fun queryLong(db: SupportSQLiteDatabase, sql: String): Long =
        db.query(sql).use { cursor ->
            if (cursor.moveToFirst()) cursor.getLong(0) else 0L
        }
}
