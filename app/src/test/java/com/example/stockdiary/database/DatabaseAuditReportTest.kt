package com.example.stockdiary.database

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 数据库只读体检报告 [DatabaseAuditReport] 的纯函数契约（汇总与日志文案）。
 *
 * 实际 SQL 的语义由 `tools/validate_sql_semantics.py` 在 sqlite3 内存库上执行验证
 * （脚本直接读取 [DatabaseIntegrityAudit] 的 SQL 常量，防脚本与线上 SQL 漂移）。
 */
class DatabaseAuditReportTest {

    @Test
    fun `全零报告为干净且给出通过文案`() {
        val report = DatabaseAuditReport()
        assertTrue(report.isClean)
        assertTrue(report.summary().startsWith("未发现异常"))
    }

    @Test
    fun `任一计数非零即判定不干净并只列非零项`() {
        val report = DatabaseAuditReport(
            invalidSnapshotDates = 2,
            duplicateSnapshotGroups = 1,
            orphanSnapshotDetails = 3,
            invalidDividendDates = 0,
            invalidDividendPayDates = 1,
            invalidTransactionDates = 4,
            duplicateAssetGroups = 0
        )
        assertFalse(report.isClean)
        assertEquals(
            "快照脏日期 2 行、同日重复快照 1 组、孤儿快照明细 3 行、分红发放日非法 1 行、流水脏日期 4 行",
            report.summary()
        )
    }

    @Test
    fun `每个维度单独非零都会让报告不干净`() {
        assertFalse(DatabaseAuditReport(invalidSnapshotDates = 1).isClean)
        assertFalse(DatabaseAuditReport(duplicateSnapshotGroups = 1).isClean)
        assertFalse(DatabaseAuditReport(orphanSnapshotDetails = 1).isClean)
        assertFalse(DatabaseAuditReport(invalidDividendDates = 1).isClean)
        assertFalse(DatabaseAuditReport(invalidDividendPayDates = 1).isClean)
        assertFalse(DatabaseAuditReport(invalidTransactionDates = 1).isClean)
        assertFalse(DatabaseAuditReport(duplicateAssetGroups = 1).isClean)
    }
}
