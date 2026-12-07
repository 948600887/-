package com.example.stockdiary.data.dividend

import android.content.Context
import com.example.stockdiary.database.Dividend
import com.example.stockdiary.database.DividendDao
import com.example.stockdiary.database.StockDatabase
import com.example.stockdiary.data.repository.DividendRepository
import com.example.stockdiary.utils.AppLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 一次性清理 2026-12 诊断中确认的污染分红。
 *
 * 背景：sz161226 / sz160719 的分红记录实际来自 009451 / 007161 等其它基金，
 * 且当前空结果策略会永久保留。这里只在升级后执行一次：
 * 只删 isManual=0 的自动记录，删前把完整行写入 filesDir 的 JSON 备份；
 * 备份失败就中止删除，绝不“没备份先删”。
 *
 * 挂点放在 [com.example.stockdiary.data.sync.DividendPrefetchWorker] 开头，
 * 避免改另一个会话正在编辑的 StockDiaryApplication。
 */
internal interface DividendCleanupStore {
    suspend fun getBySymbol(symbol: String): List<Dividend>
    suspend fun deleteNonManualBySymbol(symbol: String)
}

internal class DividendCleanupRunner(
    private val store: DividendCleanupStore,
    private val backupDir: File,
    private val isDone: () -> Boolean,
    private val markDone: () -> Unit,
    private val onDeleted: () -> Unit = {},
    private val now: () -> Long = { System.currentTimeMillis() },
    private val writeBackup: (File, String) -> Boolean = { file, text ->
        file.parentFile?.mkdirs()
        file.writeText(text)
        file.length() > 0L
    },
    private val targets: List<String> = DEFAULT_TARGETS
) {

    suspend fun runIfNeeded() = withContext(Dispatchers.IO) {
        if (isDone()) return@withContext

        try {
            val rows = targets
                .flatMap { store.getBySymbol(it) }
                .filter { !it.isManual }

            if (rows.isEmpty()) {
                markDone()
                AppLogger.i("分红清理: 目标标的已无自动分红记录", TAG)
                return@withContext
            }

            val backupFile = File(backupDir, "dividend_cleanup_${now()}.json")
            val backupText = buildBackupJson(rows)
            if (!writeBackup(backupFile, backupText)) {
                AppLogger.e(
                    "分红清理: 备份写入失败，已中止删除（下次启动重试）: ${backupFile.absolutePath}",
                    null,
                    TAG
                )
                return@withContext
            }

            targets.forEach { store.deleteNonManualBySymbol(it) }
            onDeleted()
            markDone()
            AppLogger.i(
                "分红清理完成: 删除 ${rows.size} 条自动记录，手动记录保留；备份=${backupFile.absolutePath}",
                TAG
            )
        } catch (e: Exception) {
            AppLogger.e("分红清理失败，下次启动重试: ${e.message}", e, TAG)
        }
    }

    private fun buildBackupJson(rows: List<Dividend>): String {
        val array = JSONArray()
        rows.forEach { row ->
            array.put(
                JSONObject()
                    .put("id", row.id)
                    .put("symbol", row.symbol)
                    .put("name", row.name)
                    .put("amount", row.amount)
                    .put("date", row.date)
                    .put("payDate", row.payDate ?: JSONObject.NULL)
                    .put("isManual", row.isManual)
            )
        }
        return JSONObject()
            .put("createdAt", now())
            .put("reason", "161226/160719 contaminated dividend cleanup")
            .put("count", rows.size)
            .put("rows", array)
            .toString(2)
    }

    private class RoomCleanupStore(private val dao: DividendDao) : DividendCleanupStore {
        override suspend fun getBySymbol(symbol: String): List<Dividend> = dao.getBySymbol(symbol)
        override suspend fun deleteNonManualBySymbol(symbol: String) =
            dao.deleteNonManualBySymbol(symbol)
    }

    companion object {
        private const val TAG = "DividendCleanup"
        private const val PREFS = "dividend_cleanup_prefs"
        private const val KEY = "v1_sz161226_sz160719"

        internal val DEFAULT_TARGETS = listOf(
            "sz161226",
            "fund_161226",
            "sz160719",
            "fund_160719"
        )

        fun getInstance(context: Context): DividendCleanupRunner {
            val appContext = context.applicationContext
            val prefs = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val dao = StockDatabase.getInstance(appContext).dividendDao()
            return DividendCleanupRunner(
                store = RoomCleanupStore(dao),
                backupDir = appContext.filesDir,
                isDone = { prefs.getBoolean(KEY, false) },
                markDone = { prefs.edit().putBoolean(KEY, true).apply() },
                onDeleted = { DividendRepository.getInstance(appContext).clearCache() }
            )
        }
    }
}
