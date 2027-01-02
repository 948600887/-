package com.example.stockdiary.database

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import com.example.stockdiary.utils.AppLogger
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Room 打开数据库之前的版本守卫。
 *
 * 职责只有两件：
 * 1. **升级前备份**：库文件还是旧版本（< 当前支持版本）时，先 checkpoint WAL，再把
 *    `.db` / `.db-wal` / `.db-shm` 复制到应用私有目录 `filesDir/db_backup_pre_v19/`。
 *    已有完整备份则跳过（幂等，保留第一次升级前的原始副本）。
 * 2. **高版本检测**：库版本高于当前代码支持版本时，不直接让 Room 抛异常崩掉，而是给出
 *    明确提示「请恢复升级前的备份」，并让调用方退回内存库（不触碰磁盘上的新版本库）；
 *    同时置位 [isHighVersionBlocked]——应用界面据此显示阻断页、跳过启动修复与调度，
 *    避免把「内存库里的临时写入」当成保存成功。
 */
internal object DatabaseVersionGuard {

    const val DATABASE_NAME = "stock_diary_db"

    private const val TAG = "DatabaseVersionGuard"
    private const val BACKUP_DIR_NAME = "db_backup_pre_v19"
    private const val HIGH_VERSION_MESSAGE =
        "数据库版本高于当前应用支持的版本，请恢复升级前的备份"

    private val highVersionNotified = AtomicBoolean(false)

    /** 本进程是否已判定为「磁盘库版本过高」：界面用阻断页而不是空库假界面。 */
    @Volatile
    private var highVersionBlocked = false

    /** 同进程只做一次文件级检测（Application 先问、Room getInstance 再问，不重复打开）。 */
    @Volatile
    private var checkDone = false

    @Volatile
    private var diskOpenAllowed = true

    internal fun isHighVersionBlocked(): Boolean = highVersionBlocked

    /** 升级前备份文件名：按支持版本号命名，不再写死 v18。 */
    internal fun backupDbNameFor(supportedVersion: Int): String =
        "stock_diary_db.pre_v$supportedVersion.bak"

    /**
     * 在 Room 构建/打开数据库之前调用。
     *
     * @return true = 可以正常打开磁盘库；false = 磁盘库版本高于 [supportedVersion]，
     *         调用方应使用内存库兜底，避免直接崩溃或破坏高版本库文件。
     */
    fun prepareBeforeOpen(context: Context, supportedVersion: Int): Boolean {
        if (checkDone) return diskOpenAllowed
        synchronized(this) {
            if (checkDone) return diskOpenAllowed
            val allowed = runCatching { doPrepare(context.applicationContext, supportedVersion) }
                .getOrElse { e ->
                    AppLogger.w("数据库版本预检失败，交给 Room 原路径处理: ${e.message}", TAG)
                    true
                }
            diskOpenAllowed = allowed
            checkDone = true
            return allowed
        }
    }

    private fun doPrepare(appContext: Context, supportedVersion: Int): Boolean {
        val dbFile = appContext.getDatabasePath(DATABASE_NAME)
        if (dbFile == null || !dbFile.exists()) return true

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
            highVersionBlocked = true
            AppLogger.e(
                "数据库版本 $currentVersion 高于当前支持的 $supportedVersion，$HIGH_VERSION_MESSAGE",
                tag = TAG
            )
            notifyHighVersion(appContext)
            return false
        }

        if (currentVersion in 1 until supportedVersion) {
            backupFiles(appContext, dbFile, currentVersion, supportedVersion)
        }
        return true
    }

    /**
     * 升级前备份：先写 `.tmp` 再 rename，所有附属文件先就位、主库文件最后 rename 作为
     * 「提交标记」——半截文件不会被下一次启动误判成完整备份。
     */
    private fun backupFiles(
        context: Context,
        dbFile: File,
        fromVersion: Int,
        supportedVersion: Int
    ) {
        val dir = File(context.filesDir, BACKUP_DIR_NAME)
        val targetName = backupDbNameFor(supportedVersion)
        val targetDb = File(dir, targetName)
        val targetWal = File(dir, "$targetName-wal")
        val targetShm = File(dir, "$targetName-shm")
        val completeMarker = File(dir, "$targetName.complete")
        // 完成标记存在 + 主库非空才算「已有完整备份」；否则视为上次中断遗留，清掉重来
        if (completeMarker.exists() && targetDb.exists() && targetDb.length() > 0L) {
            AppLogger.i(
                "升级前备份已存在，跳过重复备份: ${targetDb.absolutePath}（${targetDb.length()} B）",
                TAG
            )
            return
        }
        runCatching { completeMarker.delete() }
        val tmpDb = File(dir, "$targetName.tmp")
        val tmpWal = File(dir, "$targetName-wal.tmp")
        val tmpShm = File(dir, "$targetName-shm.tmp")
        try {
            if (!dir.exists() && !dir.mkdirs()) {
                AppLogger.e("创建升级前备份目录失败: ${dir.absolutePath}", tag = TAG)
                return
            }
            // 上次中断遗留的半截目标/临时文件全部清掉重来（主库存在且 >0 才视为完整，已在上面早退）
            listOf(tmpDb, tmpWal, tmpShm, targetDb, targetWal, targetShm).forEach {
                runCatching { it.delete() }
            }

            copyFileSync(dbFile, tmpDb)
            if (tmpDb.length() != dbFile.length()) {
                throw IOException("升级前备份主库长度不一致: ${tmpDb.length()} != ${dbFile.length()}")
            }
            val walFile = File(dbFile.path + "-wal")
            val shmFile = File(dbFile.path + "-shm")
            if (walFile.exists()) copyFileSync(walFile, tmpWal)
            if (shmFile.exists()) copyFileSync(shmFile, tmpShm)

            // 附属文件先就位，主库最后 rename 当完成标记
            if (tmpWal.exists() && !tmpWal.renameTo(targetWal)) {
                throw IOException("升级前备份 WAL 落位失败: ${targetWal.absolutePath}")
            }
            if (tmpShm.exists() && !tmpShm.renameTo(targetShm)) {
                throw IOException("升级前备份 SHM 落位失败: ${targetShm.absolutePath}")
            }
            if (!tmpDb.renameTo(targetDb)) {
                throw IOException("升级前备份主库落位失败: ${targetDb.absolutePath}")
            }
            // 全部落位成功才写完成标记（与主库 rename 天序无关，标记最后写）
            if (!completeMarker.createNewFile()) {
                throw IOException("升级前备份完成标记创建失败: ${completeMarker.absolutePath}")
            }

            AppLogger.i(
                "v$fromVersion 升级前数据库已备份到 ${dir.absolutePath}：" +
                    "db=${targetDb.length()}B, " +
                    "wal=${if (targetWal.exists()) targetWal.length() else 0}B, " +
                    "shm=${if (targetShm.exists()) targetShm.length() else 0}B",
                TAG
            )
        } catch (e: Exception) {
            // 只清临时文件；已 rename 成功的主库文件是完整副本，保留
            listOf(tmpDb, tmpWal, tmpShm).forEach { runCatching { it.delete() } }
            AppLogger.e("升级前数据库备份失败: ${e.message}", e, TAG)
        }
    }

    /** 拷贝文件并 fsync：主库副本必须真正落盘后才算完成。 */
    private fun copyFileSync(source: File, target: File) {
        FileInputStream(source).use { input ->
            FileOutputStream(target).use { output ->
                input.copyTo(output, DEFAULT_BUFFER_SIZE)
                output.flush()
                runCatching { output.fd.sync() }
            }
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
