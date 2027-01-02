package com.example.stockdiary.data.backup

import com.example.stockdiary.database.AssetSnapshot
import com.example.stockdiary.database.AssetSnapshotDetail
import com.example.stockdiary.database.AssetType
import com.example.stockdiary.database.Dividend
import com.example.stockdiary.database.Transaction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 备份恢复事务外清洗 [BackupRestoreSanitizer] 的纯函数契约。
 *
 * 覆盖 2027-01-01 数据库质量优化第 ① 条：日期合法性（严格 ISO + 真实日历）、
 * 同日快照保留最新、明细引用一致性、分红发放日非法只置空、流水不按 findDuplicate
 * 五字段去重。数据库层无外键/CHECK 且 v18 不升版本，这里是落库前唯一的拦截点。
 */
class BackupRestoreSanitizerTest {

    private fun snap(id: Long, date: String, timestamp: Long = 1_000L) = AssetSnapshot(
        id = id,
        timestamp = timestamp,
        date = date,
        totalAssets = 100.0,
        totalLiabilities = 0.0,
        netAssets = 100.0
    )

    private fun detail(id: Long, snapshotId: Long) = AssetSnapshotDetail(
        id = id,
        snapshotId = snapshotId,
        assetId = 1L,
        assetName = "贵州茅台",
        assetType = AssetType.STOCK,
        balance = 1.0,
        price = 10.0,
        totalValue = 10.0,
        cost = 0.0,
        profit = 0.0,
        yieldRate = 0.0
    )

    private fun dividend(id: Int, date: String, payDate: String? = null) = Dividend(
        id = id,
        symbol = "sh600519",
        name = "贵州茅台",
        amount = 1.0,
        date = date,
        payDate = payDate
    )

    private fun tx(id: Long, date: String, fee: Double = 0.0) = Transaction(
        id = id,
        symbol = "sh600519",
        name = "贵州茅台",
        type = "BUY",
        quantity = 100.0,
        price = 10.0,
        date = date,
        fee = fee
    )

    // ---------- 日期严格校验 ----------

    @Test
    fun `isValidIsoDate 只接受真实日历日的 yyyy-MM-dd`() {
        assertTrue(BackupRestoreSanitizer.isValidIsoDate("2026-10-08"))
        assertTrue("闰年 2 月 29 日合法", BackupRestoreSanitizer.isValidIsoDate("2024-02-29"))
        assertFalse("平年 2 月 29 日非法", BackupRestoreSanitizer.isValidIsoDate("2025-02-29"))
        assertFalse("2 月 30 日非法（不得 SMART 归一到 2/28）", BackupRestoreSanitizer.isValidIsoDate("2026-02-30"))
        assertFalse(BackupRestoreSanitizer.isValidIsoDate("2026-13-01"))
        assertFalse(BackupRestoreSanitizer.isValidIsoDate("2026-00-15"))
        assertFalse("不补零的月日不接受", BackupRestoreSanitizer.isValidIsoDate("2026-1-5"))
        assertFalse("带时间部分不接受", BackupRestoreSanitizer.isValidIsoDate("2026-10-08 12:00:00"))
        assertFalse(BackupRestoreSanitizer.isValidIsoDate(""))
        assertFalse(BackupRestoreSanitizer.isValidIsoDate("坏数据"))
    }

    // ---------- 合法输入无操作 ----------

    @Test
    fun `合法数据原样保留_unchanged且各类计数为0`() {
        val cleaned = BackupRestoreSanitizer.clean(
            snapshots = listOf(snap(1, "2026-10-08"), snap(2, "2026-10-09")),
            snapshotDetails = listOf(detail(1, 1), detail(2, 2)),
            dividends = listOf(dividend(1, "2026-06-01", "2026-06-20"), dividend(2, "2025-09-01")),
            transactions = listOf(tx(1, "2026-10-08"))
        )

        assertEquals(listOf(1L, 2L), cleaned.snapshots.map { it.id })
        assertEquals(listOf(1L, 2L), cleaned.snapshotDetails.map { it.id })
        assertEquals(listOf(1, 2), cleaned.dividends.map { it.id })
        assertEquals(listOf(1L), cleaned.transactions.map { it.id })
        assertEquals(0, cleaned.totalDropped)
        assertFalse(cleaned.changed)
        assertEquals("无", cleaned.summary())
    }

    // ---------- 快照：脏日期与同日去重 ----------

    @Test
    fun `快照日期非法丢弃_格式非法与日历非法都算`() {
        val cleaned = BackupRestoreSanitizer.clean(
            snapshots = listOf(
                snap(1, "2026-10-08"),
                snap(2, "2026-13-01"),
                snap(3, "2026-02-30"),
                snap(4, "2026-1-5"),
                snap(5, "")
            ),
            snapshotDetails = emptyList(),
            dividends = emptyList(),
            transactions = emptyList()
        )

        assertEquals(listOf(1L), cleaned.snapshots.map { it.id })
        assertEquals(4, cleaned.droppedInvalidSnapshotDates)
        assertTrue(cleaned.changed)
    }

    @Test
    fun `同日多快照保留timestamp最大_并列取id最大`() {
        val cleaned = BackupRestoreSanitizer.clean(
            snapshots = listOf(
                snap(1, "2026-10-08", timestamp = 100L),
                snap(2, "2026-10-08", timestamp = 300L),
                snap(3, "2026-10-08", timestamp = 200L),
                snap(4, "2026-10-09", timestamp = 100L),
                snap(5, "2026-10-09", timestamp = 100L)
            ),
            snapshotDetails = listOf(detail(10, 1), detail(11, 2), detail(12, 4), detail(13, 5)),
            dividends = emptyList(),
            transactions = emptyList()
        )

        // 10-08 保留 timestamp 最大的 id=2；10-09 timestamp 并列保留 id 更大的 id=5
        assertEquals(listOf(2L, 5L), cleaned.snapshots.map { it.id })
        assertEquals(3, cleaned.droppedDuplicateSnapshots)
        // 挂在被去重快照（1/4）上的明细丢弃，保留的（2/5）留下
        assertEquals(listOf(11L, 13L), cleaned.snapshotDetails.map { it.id })
        assertEquals(2, cleaned.droppedDetailsOfDiscardedSnapshots)
        assertEquals(0, cleaned.droppedOrphanDetails)
    }

    // ---------- 明细：孤儿与随被丢弃快照 ----------

    @Test
    fun `明细孤儿与挂在被丢弃快照上的分别计数`() {
        val cleaned = BackupRestoreSanitizer.clean(
            snapshots = listOf(
                snap(1, "2026-10-08", timestamp = 200L),
                snap(2, "2026-10-08", timestamp = 100L),
                snap(3, "2026-13-01")
            ),
            snapshotDetails = listOf(
                detail(10, 1),   // 挂在保留快照：留下
                detail(11, 2),   // 挂在同日被去重快照：随快照丢弃
                detail(12, 3),   // 挂在日期非法快照：随快照丢弃
                detail(13, 999), // 原库就悬空：孤儿
                detail(14, 999)  // 孤儿
            ),
            dividends = emptyList(),
            transactions = emptyList()
        )

        assertEquals(listOf(1L), cleaned.snapshots.map { it.id })
        assertEquals(listOf(10L), cleaned.snapshotDetails.map { it.id })
        assertEquals(2, cleaned.droppedOrphanDetails)
        assertEquals(2, cleaned.droppedDetailsOfDiscardedSnapshots)
        assertEquals(1, cleaned.droppedDuplicateSnapshots)
        assertEquals(1, cleaned.droppedInvalidSnapshotDates)
    }

    // ---------- 分红 ----------

    @Test
    fun `分红日期非法整行丢弃_发放日非法只置空`() {
        val cleaned = BackupRestoreSanitizer.clean(
            snapshots = emptyList(),
            snapshotDetails = emptyList(),
            dividends = listOf(
                dividend(1, "2026-06-01", "2026-06-20"),
                dividend(2, "2026-02-30", "2026-03-10"),
                dividend(3, "2026-07-01", "2026-13-99"),
                dividend(4, "2026-08-01", "2026-1-5"),
                dividend(5, "2026-09-01", null),
                dividend(6, "2026-10-01", "")
            ),
            transactions = emptyList()
        )

        assertEquals(listOf(1, 3, 4, 5, 6), cleaned.dividends.map { it.id })
        assertEquals(1, cleaned.droppedInvalidDividendDates)
        assertEquals("发放日非法的两行只清空 payDate", 2, cleaned.clearedInvalidPayDates)
        assertNull(cleaned.dividends.first { it.id == 3 }.payDate)
        assertNull(cleaned.dividends.first { it.id == 4 }.payDate)
        assertEquals("2026-06-20", cleaned.dividends.first { it.id == 1 }.payDate)
        assertEquals("空串原样保留，不算非法日期", "", cleaned.dividends.first { it.id == 6 }.payDate)
        // 整行丢弃 1 + 置空 2：changed 为真
        assertEquals(1, cleaned.totalDropped)
        assertTrue(cleaned.changed)
        assertTrue(cleaned.summary().contains("分红日期非法 1 行"))
        assertTrue(cleaned.summary().contains("分红发放日非法已置空 2 行"))
    }

    // ---------- 流水：不按 findDuplicate 五字段去重 ----------

    @Test
    fun `流水日期非法丢弃_同findDuplicate五字段的两笔都保留`() {
        val cleaned = BackupRestoreSanitizer.clean(
            snapshots = emptyList(),
            snapshotDetails = emptyList(),
            dividends = emptyList(),
            transactions = listOf(
                // 同 symbol/type/quantity/price/date，仅 id、fee 不同：真实分批成交，必须都保留
                tx(1, "2026-06-01", fee = 5.0),
                tx(2, "2026-06-01", fee = 8.0),
                tx(3, "2026-13-01", fee = 1.0),
                tx(4, "2026-02-30"),
                tx(5, "2026-7-1")
            )
        )

        assertEquals(
            "备份恢复不按 findDuplicate 五字段去重（那是导入期规则），两笔同键流水都要留下",
            listOf(1L, 2L),
            cleaned.transactions.map { it.id }
        )
        assertEquals(3, cleaned.droppedInvalidTransactionDates)
        assertEquals(3, cleaned.totalDropped)
        assertTrue(cleaned.summary().contains("流水日期非法 3 行"))
    }

    // ---------- summary ----------

    @Test
    fun `summary 只列非零项且用顿号连接`() {
        val cleaned = BackupRestoreSanitizer.clean(
            snapshots = listOf(snap(1, "2026-13-01")),
            snapshotDetails = emptyList(),
            dividends = listOf(dividend(1, "2026-06-01", "2026-13-01")),
            transactions = emptyList()
        )

        assertEquals(
            "快照日期非法 1 行、分红发放日非法已置空 1 行",
            cleaned.summary()
        )
    }

    // ---------- v3 折算日节 ----------

    @Test
    fun `cleanSplitDates_日期非法条目丢弃并计数_合法条目原样保留`() {
        val cleaned = BackupRestoreSanitizer.cleanSplitDates(
            mapOf(
                "sz161226" to "2025-05-13",
                "bad_calender" to "2026-02-30",
                "bad_shape" to "2025/05/13",
                "blank" to "",
                "" to "2025-05-13"
            )
        )

        assertEquals(mapOf("sz161226" to "2025-05-13"), cleaned.splitDates)
        assertEquals(4, cleaned.droppedInvalidSplitDates)
    }

    @Test
    fun `cleanSplitDates_空入参返回空结果且零丢弃`() {
        val cleaned = BackupRestoreSanitizer.cleanSplitDates(emptyMap())
        assertTrue(cleaned.splitDates.isEmpty())
        assertEquals(0, cleaned.droppedInvalidSplitDates)
    }

    @Test
    fun `cleanSplitDates_全部合法时零丢弃`() {
        val input = mapOf("sz161226" to "2025-05-13", "fund_160719" to "2024-01-31")
        val cleaned = BackupRestoreSanitizer.cleanSplitDates(input)
        assertEquals(input, cleaned.splitDates)
        assertEquals(0, cleaned.droppedInvalidSplitDates)
    }
}
