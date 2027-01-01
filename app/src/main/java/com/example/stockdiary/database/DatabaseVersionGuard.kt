package com.example.stockdiary.database

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import com.example.stockdiary.utils.AppLogger
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Room 打开数据库之前的版本守卫。
 *
 * 职责只有两件：
 * 1. **升级前备份**：库文件还是旧版本（< 当前支持版本）时，先 checkpoint WAL，再把
 *    `.db` / `.db-wal` / `.db-shm` 复制到应用私有目录 `filesDir/db_backup_pre_v19/`。
 *    已有完整备份则跳过（幂等，保留第一次升级前的原始副本）。
 * 2. **高版本检测**：库版本高于当前代码支持版本时，不直接让 Room 抛异常崩掉，而是给出
 *    明确提示「请恢复升级前的备份」，并让调用方退回内存库（不触碰磁盘上的新版本库）。
 */
internal object DatabaseVersionGuard {

    const val DATABASE_NAME = "stock_diary_db"

    private const val TAG = "DatabaseVersionGuard"
    private const val BACKUP_DIR_NAME = "db_backup_pre_v19"
    private const val BACKUP_DB_NAME = "stock_diary_db.v18.bak"
    private const val HIGH_VERSION_MESSAGE =
        "数据库版本高于当前应用支持的版本，请恢复升级前的备份"

    private val highVersionNotified = AtomicBoolean(false)

    /**
     * 在 Room 构建/打开数据库之前调用。
     *
     * @return true = 可以正常打开磁盘库；false = 磁盘库版本高于 [supportedVersion]，
     *         调用方应使用内存库兜底，避免直接崩溃或破坏高版本库文件。
     */
    fun prepareBeforeOpen(context: Context, supportedVersion: Int): Boolean {
        val appContext = context.applicationContext
        val dbFile = appContext.getDatabasePath(DATABASE_NAME)
        if (!dbFile.exists()) return true

        val currentVersion: Int = try {
            // 不传 CREATE_IF_NECESSARY：只打开已存在的库，顺便读取 user_version。
            val sqlite = SQLiteDatabase.openDatabase(
                dbFile.path,
                null,
                SQLiteDatabase.OPEN_READWRITE
            )
            try {
                val version = sqlite.version
                if (version in 1 until supportedVersion) {
                    // 复制前先 checkpoint，把 WAL 里的页合并回主库，保证备份是完整快照。
                    runCatching {
                        sqlite.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use { cursor ->
                            cursor.moveToFirst()
                        }
                    }.onFailure {
                        AppLogger.w("升级前 checkpoint 失败: ${it.message}", TAG)
                    }
                }
                version
            } finally {
                sqlite.close()
            }
        } catch (e: Exception) {
            // 读不到版本（损坏/被占用等）交给 Room 原路径处理，不在这里吞掉升级。
            AppLogger.w("读取数据库版本失败: ${e.message}", TAG)
            return true
        }

        if (currentVersion > supportedVersion) {
            AppLogger.e(
                "数据库版本 $currentVersion 高于当前支持的 $supportedVersion，$HIGH_VERSION_MESSAGE",
                tag = TAG
            )
            notifyHighVersion(appContext)
            return false
        }

        if (currentVersion in 1 until supportedVersion) {
            backupFiles(appContext, dbFile, currentVersion)
        }
        return true
    }

    private fun backupFiles(context: Context, dbFile: File, fromVersion: Int) {
        val dir = File(context.filesDir, BACKUP_DIR_NAME)
        val targetDb = File(dir, BACKUP_DB_NAME)
        if (targetDb.exists() && targetDb.length() > 0L) {
            AppLogger.i(
                "升级前备份已存在，跳过重复备份: ${targetDb.absolutePath}（${targetDb.length()} B）",
                TAG
            )
            return
        }
        try {
            if (!dir.exists() && !dir.mkdirs()) {
                AppLogger.e("创建升级前备份目录失败: ${dir.absolutePath}", tag = TAG)
                return
            }
            val targetWal = File(dir, "$BACKUP_DB_NAME-wal")
            val targetShm = File(dir, "$BACKUP_DB_NAME-shm")
            targetDb.delete()
            targetWal.delete()
            targetShm.delete()

            dbFile.copyTo(targetDb, overwrite = true)
            val walFile = File(dbFile.path + "-wal")
            val shmFile = File(dbFile.path + "-shm")
            if (walFile.exists()) walFile.copyTo(targetWal, overwrite = true)
            if (shmFile.exists()) shmFile.copyTo(targetShm, overwrite = true)

            AppLogger.i(
                "v$fromVersion 升级前数据库已备份到 ${dir.absolutePath}：" +
                    "db=${targetDb.length()}B, " +
                    "wal=${if (targetWal.exists()) targetWal.length() else 0}B, " +
                    "shm=${if (targetShm.exists()) targetShm.length() else 0}B",
                TAG
            )
        } catch (e: Exception) {
            AppLogger.e("升级前数据库备份失败: ${e.message}", e, TAG)
        }
    }

    private fun notifyHighVersion(context: Context) {
        if (!highVersionNotified.compareAndSet(false, true)) return
        val message = HIGH_VERSION_MESSAGE
        val show = Runnable {
            runCatching {
                Toast.makeText(context.applicationContext, message, Toast.LENGTH_LONG).show()
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            show.run()
        } else {
            Handler(Looper.getMainLooper()).post(show)
        }
    }
}
