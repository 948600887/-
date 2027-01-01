package com.example.stockdiary.database

import androidx.sqlite.db.SupportSQLiteDatabase

/**
 * 数据库只读体检报告（启动期一次性，**只统计不修复**）。
 *
 * 字段语义与 `tools/validate_sql_semantics.py` 对同一批 SQL 在 SQLite 上实际执行的结果一致；
 * 该脚本还从本文件抽取 [DatabaseIntegrityAudit] 的 SQL 常量，防止脚本与线上 SQL 漂移。
 */
internal data class DatabaseAuditReport(
    /** 快照 `date` 非合法 ISO 日历日的行数 */
    val invalidSnapshotDates: Int = 0,
    /** 同一 `date` 存在多行快照的日期组数 */
    val duplicateSnapshotGroups: Int = 0,
    /** `snapshotId` 指向不存在快照的明细行数 */
    val orphanSnapshotDetails: Int = 0,
    /** 分红 `date` 非合法 ISO 日历日的行数 */
    val invalidDividendDates: Int = 0,
    /** 分红 `payDate` 非空且非合法 ISO 日历日的行数 */
    val invalidDividendPayDates: Int = 0,
    /** 交易流水 `date` 非合法 ISO 日历日的行数 */
    val invalidTransactionDates: Int = 0,
    /** 同一 `symbol + account` 存在多行资产的组数（同标的多账户合法，同账户同代码异常） */
    val duplicateAssetGroups: Int = 0,
) {
    val isClean: Boolean
        get() = invalidSnapshotDates == 0 &&
            duplicateSnapshotGroups == 0 &&
            orphanSnapshotDetails == 0 &&
            invalidDividendDates == 0 &&
            invalidDividendPayDates == 0 &&
            invalidTransactionDates == 0 &&
            duplicateAssetGroups == 0

    /** 只列非零项，供日志一行可读；全 0 返回「未发现异常」。 */
    fun summary(): String {
        if (isClean) return "未发现异常（日期合法性、明细引用、同日快照、同账户同代码资产均正常）"
        val parts = ArrayList<String>(7)
        if (invalidSnapshotDates > 0) parts += "快照脏日期 $invalidSnapshotDates 行"
        if (duplicateSnapshotGroups > 0) parts += "同日重复快照 $duplicateSnapshotGroups 组"
        if (orphanSnapshotDetails > 0) parts += "孤儿快照明细 $orphanSnapshotDetails 行"
        if (invalidDividendDates > 0) parts += "分红脏日期 $invalidDividendDates 行"
        if (invalidDividendPayDates > 0) parts += "分红发放日非法 $invalidDividendPayDates 行"
        if (invalidTransactionDates > 0) parts += "流水脏日期 $invalidTransactionDates 行"
        if (duplicateAssetGroups > 0) parts += "同账户同代码重复资产 $duplicateAssetGroups 组"
        return parts.joinToString("、")
    }
}

/**
 * 数据库只读体检（2027-01-01 数据库质量优化 ②）。
 *
 * ## 为什么要有它
 *
 * 全库 7 张表**零外键 / 零 CHECK**，除 `dividend(symbol,date)` 外没有任何业务唯一约束
 * （v18 不升版本，A7 硬禁 v19）。不变量只能靠应用层守，但历史脏数据已经出现过：
 * 同日多快照（由一次性修复 `repairDuplicateSnapshots` 清存量）、快照表日历非法日期
 * （HST-03 已加 SQL 兜底）、孤儿明细（`decode_孤儿snapshotId不强制拒绝` 说明现网可能有）。
 * 启动时把这些**读出来记日志**，比事后靠现象反推便宜；只统计、不修改、不阻断后续步骤。
 *
 * ## 为什么用原始 SQL 而不放到各 DAO
 *
 * 这些查询是跨表 `GROUP BY` / `NOT EXISTS` / SQLite `date()` 函数，属于诊断语句而非业务读路径；
 * 放在 DAO 会给 Room 接口增加只启动一次的方法。直接用只读连接 `query()` 不改 schema、
 * 不升版本、不动任何 DAO 生成代码。调用方负责放到 IO 线程（Room 主线程查询会抛异常）。
 */
internal object DatabaseIntegrityAudit {

    // ---- SQL 常量（单行双引号字符串；tools/validate_sql_semantics.py 直接抽取执行，勿改格式）----

    // 与 SnapshotDao.getInvalidDateSnapshots 的 WHERE 条件保持同一口径（GLOB 形态 + date() 日历校验）
    internal const val SQL_INVALID_SNAPSHOT_DATES =
        "SELECT COUNT(*) FROM asset_snapshots WHERE date IS NULL OR date NOT GLOB '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]' OR date(date) IS NULL OR date(date) <> date"

    internal const val SQL_DUPLICATE_SNAPSHOT_GROUPS =
        "SELECT COUNT(*) FROM (SELECT date FROM asset_snapshots GROUP BY date HAVING COUNT(*) > 1)"

    internal const val SQL_ORPHAN_SNAPSHOT_DETAILS =
        "SELECT COUNT(*) FROM asset_snapshot_details d WHERE NOT EXISTS (SELECT 1 FROM asset_snapshots s WHERE s.id = d.snapshotId)"

    internal const val SQL_INVALID_DIVIDEND_DATES =
        "SELECT COUNT(*) FROM dividend WHERE date IS NULL OR date NOT GLOB '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]' OR date(date) IS NULL OR date(date) <> date"

    internal const val SQL_INVALID_DIVIDEND_PAY_DATES =
        "SELECT COUNT(*) FROM dividend WHERE payDate IS NOT NULL AND payDate <> '' AND (payDate NOT GLOB '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]' OR date(payDate) IS NULL OR date(payDate) <> payDate)"

    internal const val SQL_INVALID_TRANSACTION_DATES =
        "SELECT COUNT(*) FROM transactions WHERE date IS NULL OR date NOT GLOB '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]' OR date(date) IS NULL OR date(date) <> date"

    internal const val SQL_DUPLICATE_ASSET_GROUPS =
        "SELECT COUNT(*) FROM (SELECT symbol, account FROM assets WHERE symbol IS NOT NULL AND symbol <> '' GROUP BY symbol, account HAVING COUNT(*) > 1)"

    fun run(db: StockDatabase): DatabaseAuditReport = run(db.openHelper.readableDatabase)

    fun run(db: SupportSQLiteDatabase): DatabaseAuditReport = DatabaseAuditReport(
        invalidSnapshotDates = count(db, SQL_INVALID_SNAPSHOT_DATES),
        duplicateSnapshotGroups = count(db, SQL_DUPLICATE_SNAPSHOT_GROUPS),
        orphanSnapshotDetails = count(db, SQL_ORPHAN_SNAPSHOT_DETAILS),
        invalidDividendDates = count(db, SQL_INVALID_DIVIDEND_DATES),
        invalidDividendPayDates = count(db, SQL_INVALID_DIVIDEND_PAY_DATES),
        invalidTransactionDates = count(db, SQL_INVALID_TRANSACTION_DATES),
        duplicateAssetGroups = count(db, SQL_DUPLICATE_ASSET_GROUPS),
    )

    private fun count(db: SupportSQLiteDatabase, sql: String): Int =
        db.query(sql).use { cursor ->
            if (cursor.moveToFirst()) cursor.getInt(0) else 0
        }
}
