package com.example.stockdiary.data.backup

import androidx.room.withTransaction
import com.example.stockdiary.data.repository.AssetWriteSanitizer
import com.example.stockdiary.utils.AppLogger
import com.example.stockdiary.database.AssetDao
import com.example.stockdiary.database.DividendDao
import com.example.stockdiary.database.FundNavCacheDao
import com.example.stockdiary.database.SnapshotDao
import com.example.stockdiary.database.StockBasicDao
import com.example.stockdiary.database.StockDatabase
import com.example.stockdiary.database.TransactionDao

/**
 * 全量备份的 Room 侧执行器：只负责「读全表」与「在单事务内整表替换」。
 *
 * ## 为什么导出 JSON 而不是复制 .db 文件
 *
 * 本库是多处持有 `StockDatabase.getInstance(context)` 与 DAO 引用的长生命周期单例，
 * 运行时替换数据库文件要先 close 单例、处理 WAL / SHM，再重建 Room 实例，否则会出现
 * 「磁盘是新的、内存里还是旧 DAO / 旧连接」甚至崩溃。走现有 DAO 逐表读写则完全不碰
 * 数据库文件、不改 schema（不撞 A2/A7 锁 v18），且 JSON 可读、可校验、能写 JVM 往返单测。
 *
 * ## 事务边界
 *
 * [restore] 内**先清 7 张表、再逐表写回**，整体包在 [withTransaction] 里：任何一步抛错
 * 由 Room 整体回滚，绝不会留下「清了一半」的库。JSON 解析与格式校验由调用方
 * （[com.example.stockdiary.ui.viewmodels.SettingsViewModel]）在事务外完成，本类收到的
 * 已是合法的 [BackupPayload]；这里再对 formatVersion 做一次纵深防御校验，同样在事务外，
 * 校验失败时一个 DAO 都不会被调用。
 *
 * 恢复成功后需要复位进程内内存态（分红缓存 / 派生行情缓存 / 汇率 / 同步失败集合），
 * 该动作由 ViewModel 用已注入的依赖在事务成功后执行——本类只持有 [StockDatabase]，
 * 刻意不持有 Context 与一堆 UI 单例，以保持纯数据层、便于 JVM 单测只验证事务契约。
 * 恢复完成后不自动触发行情同步（沿用「导入快照 commit 不自动同步」的既有取舍）。
 */
class BackupManager(private val db: StockDatabase) {

    /**
     * 从 7 个 DAO 各读一次全表，组装成可读 JSON 的载荷。
     *
     * B5：7 次查询包在**只读事务**里。不加事务而后台恰好在导出期间写库，会读到
     * 「快照表是 T1 时刻、明细表是 T2 时刻」的撕裂快照 —— 新增明细对应的快照行还没读到、
     * 或删掉的快照其明细还在，恢复出孤儿明细。Room 的 [withTransaction] 对只读查询同样
     * 提供一致性快照，且不会阻塞写者（WAL 下读写并发）。
     */
    suspend fun buildPayload(): BackupPayload = db.withTransaction {
        val assetDao: AssetDao = db.assetDao()
        val snapshotDao: SnapshotDao = db.snapshotDao()
        val dividendDao: DividendDao = db.dividendDao()
        val transactionDao: TransactionDao = db.transactionDao()
        val stockBasicDao: StockBasicDao = db.stockBasicDao()
        val fundNavCacheDao: FundNavCacheDao = db.fundNavCacheDao()

        BackupPayload(
            formatVersion = BACKUP_FORMAT_VERSION,
            dbVersion = currentDbVersion(),
            exportedAt = System.currentTimeMillis(),
            assets = assetDao.getAllAssetsSync(),
            snapshots = snapshotDao.getAllSnapshotsSync(),
            snapshotDetails = snapshotDao.getAllSnapshotDetailsSync(),
            dividends = dividendDao.getAllSync(),
            transactions = transactionDao.getAllTransactionsSync(),
            stockBasics = stockBasicDao.getAll(),
            fundNavCaches = fundNavCacheDao.getAll()
        )
    }

    /**
     * 用 [payload] 整表替换当前账目。
     *
     * @throws UnsupportedBackupVersionException 载荷格式版本高于当前支持版本（事务外，不写库）
     * @throws InvalidBackupException 载荷格式版本非法（事务外，不写库）
     *
     * 事务内任何 DAO 异常都原样向外传递（不吞），由 Room 回滚全部清表与写入。
     */
    suspend fun restore(payload: BackupPayload) {
        // ---- 事务外校验：任何失败都不进入事务、不碰任何 DAO ----
        if (payload.formatVersion > BACKUP_FORMAT_VERSION) {
            throw UnsupportedBackupVersionException(payload.formatVersion, BACKUP_FORMAT_VERSION)
        }
        if (payload.formatVersion < 1) {
            throw InvalidBackupException("备份格式版本非法：${payload.formatVersion}")
        }
        // 存疑 7（2026-12-31）：备份 JSON 可被手工编辑/来自旧版本，恢复落库必须与所有写入
        // 入口同一道门——过一遍 [AssetWriteSanitizer]（空白 name 用 symbol 兜底、负/非有限
        // 参考价归零、异常现价与利率清为无、非加密负数量归零、符号归一）。对合法备份是无操作；
        // 脏资产若原样落库会绕过全部入口清洗，并让 totalValue 溢出、之后备份导出永久失败。
        // 放在事务外：清洗是纯内存映射，不碰 DAO；任何清洗异常也在清表前抛出。
        // 生产路径的 payload 列表是 decode 新建的 ArrayList：原地清洗/替换，避免
        // payload / cleaned / sanitizedAssets 三份列表同时驻留（内存翻倍）。
        val sanitizedAssets = sanitizeAssetsInPlace(payload.assets)
        // 2027-01-01：快照/明细/分红/流水与资产同口径在事务外清洗——日期非法、同日多快照、
        // 孤儿明细不写回（数据库层无外键/CHECK 且 v18 不升版本，脏行只能在落库前拦住）。
        // 只丢弃/置空个别行、不中止恢复（与 decode_孤儿snapshotId不强制拒绝 同一取舍）。
        val cleaned = BackupRestoreSanitizer.cleanInPlace(payload)
        if (cleaned.changed) {
            AppLogger.w("恢复备份时清洗无效记录：${cleaned.summary()}", "BackupManager")
        }

        val assetDao: AssetDao = db.assetDao()
        val snapshotDao: SnapshotDao = db.snapshotDao()
        val dividendDao: DividendDao = db.dividendDao()
        val transactionDao: TransactionDao = db.transactionDao()
        val stockBasicDao: StockBasicDao = db.stockBasicDao()
        val fundNavCacheDao: FundNavCacheDao = db.fundNavCacheDao()

        val startedAt = System.nanoTime()
        // ---- 单事务：先清 7 张表，再逐表写回 ----
        db.withTransaction {
            assetDao.deleteAllAssets()
            snapshotDao.deleteAllSnapshots()
            snapshotDao.deleteAllSnapshotDetails()
            dividendDao.deleteAll()
            transactionDao.deleteAllTransactions()
            stockBasicDao.clearAll()
            fundNavCacheDao.clear()

            assetDao.insertAssets(sanitizedAssets)
            snapshotDao.insertAllSnapshots(cleaned.snapshots)
            snapshotDao.insertAllSnapshotDetails(cleaned.snapshotDetails)
            dividendDao.insertAll(cleaned.dividends)
            transactionDao.insertAll(cleaned.transactions)
            stockBasicDao.insertAll(payload.stockBasics)
            fundNavCacheDao.upsertAll(payload.fundNavCaches)
        }
        val elapsedMs = (System.nanoTime() - startedAt) / 1_000_000
        AppLogger.i(
            "备份恢复写入完成：assets=${sanitizedAssets.size}, snapshots=${cleaned.snapshots.size}, " +
                "details=${cleaned.snapshotDetails.size}, dividends=${cleaned.dividends.size}, " +
                "transactions=${cleaned.transactions.size}, stockBasics=${payload.stockBasics.size}, " +
                "fundNavCaches=${payload.fundNavCaches.size}，耗时 ${elapsedMs}ms",
            "BackupManager"
        )
    }

    /**
     * 资产清洗尽量原地替换：decode 返回的是 ArrayList，直接按索引替换脏行，
     * 不新增整表列表；非可变列表（如单测的小载荷）回退到 map。
     */
    private fun sanitizeAssetsInPlace(assets: List<com.example.stockdiary.database.Asset>): List<com.example.stockdiary.database.Asset> {
        if (assets is ArrayList<*>) {
            @Suppress("UNCHECKED_CAST")
            val list = assets as ArrayList<com.example.stockdiary.database.Asset>
            for (i in list.indices) {
                val sanitized = AssetWriteSanitizer.sanitize(list[i])
                if (sanitized !== list[i]) list[i] = sanitized
            }
            return list
        }
        return assets.map { AssetWriteSanitizer.sanitize(it) }
    }

    /**
     * 备份时记录当时的 DB 版本，仅作排查元信息，恢复时不参与任何迁移决策。
     * 读不到（例如 JVM 单测的 relaxed mock）回退 0，绝不让元信息读取阻断备份。
     */
    private fun currentDbVersion(): Int = try {
        db.openHelper.readableDatabase.version
    } catch (e: Exception) {
        0
    }
}
