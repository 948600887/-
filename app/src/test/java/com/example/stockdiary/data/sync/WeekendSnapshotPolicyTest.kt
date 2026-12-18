package com.example.stockdiary.data.sync

import com.example.stockdiary.database.Asset
import com.example.stockdiary.database.AssetType
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * 周末与工作日「同一套保存规则」的参数化回归（2026-12-04 用户拍板）。
 *
 * 用户原话：「周末进入也要保存一次，点刷新也要保存，就是保存的规则跟工作日的一样就行」。
 * 2026-12-18 用户再拍板「只要资产或价格变动或点击刷新就保存快照」后：
 * - 刷新 / 同步链路：**不再有 15:00 闸门**（`saveTodaySnapshotIfEligible` 已拆），
 *   只剩「本轮同步质量 + 手动修正优先」（15:00 前含 10:00 刷新也落点）；
 * - 进入/冷启动与 15:10 兜底链路：仍守 `isSnapshotGateOpen`（15:00 前不落点），
 *   外加 `shouldCreateColdStartSnapshot` + 手动修正/收盘点保护；
 * - 历史页手动保存提示：`shouldWarnIntradaySnapshot`（15:00 前一律提示，含周末）。
 *
 * 这些辅助函数只是把生产函数按调用点顺序组合起来；每条判定本身都是生产代码里的纯函数，
 * 这里不复制任何业务条件。纯 JVM 测试，不依赖设备时区/时钟。
 */
@RunWith(Parameterized::class)
class WeekendSnapshotPolicyTest(
    private val caseName: String,
    private val now: LocalDateTime,
    private val result: SyncResult,
    private val assets: List<Asset>,
    private val quoteAsOfDates: Map<String, String>,
    private val closeSnapshotExistsToday: Boolean,
    private val isManualAdjusted: Boolean,
    private val expectedRefreshSave: Boolean,
    private val expectedEntrySave: Boolean,
    private val expectedWarn: Boolean
) {

    @Test
    fun `周末和工作日共用同一套落点判定`() {
        // 刷新链路：本轮同步质量 + 用户手动修正优先（仓库层判定用布尔注入）。
        // 12-18 起不再叠 isSnapshotGateOpen：15:00 前刷新也落点。
        val refreshSave = !isManualAdjusted &&
            shouldSaveSnapshotAfterSync(result)
        assertEquals("刷新链路: $caseName", expectedRefreshSave, refreshSave)

        // 进入/15:10 链路：准入层（15:00 闸门 + 有价 + 无当日收盘点）+ 落点层保护
        val entrySave = shouldCreateColdStartSnapshot(
            assets,
            closeSnapshotExistsToday,
            now,
            quoteAsOfDates
        ) && todaySnapshotReplaceReason(
            latestDate = now.toLocalDate(),
            today = now.toLocalDate(),
            closeSnapshotExistsToday = closeSnapshotExistsToday,
            isManualAdjusted = isManualAdjusted
        ) == TodaySnapshotReplaceReason.REPLACE
        assertEquals("进入/兜底链路: $caseName", expectedEntrySave, entrySave)

        assertEquals("手动保存提示: $caseName", expectedWarn, shouldWarnIntradaySnapshot(now))
    }

    companion object {
        private val zone: ZoneId = ZoneId.of("Asia/Shanghai")

        private fun millis(date: String, hour: Int, minute: Int): Long =
            LocalDate.parse(date).atTime(hour, minute).atZone(zone).toInstant().toEpochMilli()

        private fun stock(lastSyncTime: Long = millis("2026-12-04", 15, 5)) = Asset(
            name = "贵州茅台",
            type = AssetType.STOCK,
            symbol = "sh600519",
            account = "默认",
            balance = 100.0,
            lastSyncTime = lastSyncTime
        )

        private fun deposit() = Asset(
            name = "活期存款",
            type = AssetType.BANK_DEPOSIT,
            symbol = null,
            account = "默认",
            balance = 100.0,
            lastSyncTime = 0L
        )

        private fun ok() = SyncResult(successCount = 3, failedCount = 0)

        private fun truncated() = SyncResult(
            successCount = 5,
            failedCount = 0,
            truncatedByTimeLimit = true
        )

        private fun allSkipped() = SyncResult(
            successCount = 0,
            failedCount = 0,
            skippedByReason = mapOf("停牌" to 2)
        )

        private fun mostlyFailed() = SyncResult(successCount = 3, failedCount = 27)

        @JvmStatic
        @Parameterized.Parameters(name = "{0}")
        fun cases(): List<Array<Any>> = listOf(
            // ---- 核心：周六 15:00 后、as-of 是周五，两条链路都要落点 ----
            arrayOf<Any>(
                "周六15点01_asOf周五_刷新与进入都落点",
                LocalDateTime.of(2026, 12, 5, 15, 1), ok(),
                listOf(stock()), mapOf("sh600519" to "2026-12-04"),
                false, false,
                true, true, false
            ),
            arrayOf<Any>(
                "周六15点整_闸门边界打开",
                LocalDateTime.of(2026, 12, 5, 15, 0), ok(),
                listOf(stock()), mapOf("sh600519" to "2026-12-04"),
                false, false,
                true, true, false
            ),
            arrayOf<Any>(
                "周六14点59_刷新照落点_进入兜底仍守15点闸门",
                LocalDateTime.of(2026, 12, 5, 14, 59), ok(),
                listOf(stock()), mapOf("sh600519" to "2026-12-04"),
                false, false,
                true, false, true
            ),
            arrayOf<Any>(
                "周六10点_刷新照落点_进入兜底不落点_仍提示隔夜价",
                LocalDateTime.of(2026, 12, 5, 10, 0), ok(),
                listOf(stock()), mapOf("sh600519" to "2026-12-04"),
                false, false,
                true, false, true
            ),
            arrayOf<Any>(
                "周日21点30_asOf周五_都落点",
                LocalDateTime.of(2026, 12, 6, 21, 30), ok(),
                listOf(stock()), mapOf("sh600519" to "2026-12-04"),
                false, false,
                true, true, false
            ),
            // ---- 工作日不回归 ----
            arrayOf<Any>(
                "工作日15点01_asOf今天_都落点",
                LocalDateTime.of(2026, 12, 3, 15, 1), ok(),
                listOf(stock(millis("2026-12-03", 15, 1))), mapOf("sh600519" to "2026-12-03"),
                false, false,
                true, true, false
            ),
            arrayOf<Any>(
                "工作日14点59_刷新照落点_进入兜底不落点",
                LocalDateTime.of(2026, 12, 3, 14, 59), ok(),
                listOf(stock(millis("2026-12-02", 15, 5))), mapOf("sh600519" to "2026-12-02"),
                false, false,
                true, false, true
            ),
            // ---- 原有保护条件周末同样保留 ----
            arrayOf<Any>(
                "周六21点_手动修正今日快照_不覆盖",
                LocalDateTime.of(2026, 12, 5, 21, 0), ok(),
                listOf(stock()), mapOf("sh600519" to "2026-12-04"),
                false, true,
                false, false, false
            ),
            arrayOf<Any>(
                "周六21点_本轮截断_不存",
                LocalDateTime.of(2026, 12, 5, 21, 0), truncated(),
                listOf(stock()), mapOf("sh600519" to "2026-12-04"),
                false, false,
                false, true, false
            ),
            arrayOf<Any>(
                "周六21点_全跳过_不存",
                LocalDateTime.of(2026, 12, 5, 21, 0), allSkipped(),
                listOf(stock()), mapOf("sh600519" to "2026-12-04"),
                false, false,
                false, true, false
            ),
            arrayOf<Any>(
                "周六21点_失败率过半_不存",
                LocalDateTime.of(2026, 12, 5, 21, 0), mostlyFailed(),
                listOf(stock()), mapOf("sh600519" to "2026-12-04"),
                false, false,
                false, true, false
            ),
            arrayOf<Any>(
                "周六21点_今天已有收盘点_进入链路不重复建",
                LocalDateTime.of(2026, 12, 5, 21, 0), ok(),
                listOf(stock()), mapOf("sh600519" to "2026-12-04"),
                true, false,
                true, false, false
            ),
            arrayOf<Any>(
                "周六21点_从未刷过价且本轮全跳过_都不落",
                LocalDateTime.of(2026, 12, 5, 21, 0), allSkipped(),
                listOf(stock(0L)), emptyMap<String, String>(),
                false, false,
                false, false, false
            ),
            // ---- 其它非交易日与静态资产 ----
            arrayOf<Any>(
                "国庆21点30_asOf节前_都落点",
                LocalDateTime.of(2026, 10, 1, 21, 30), ok(),
                listOf(stock(millis("2026-09-30", 15, 5))), mapOf("sh600519" to "2026-09-30"),
                false, false,
                true, true, false
            ),
            arrayOf<Any>(
                "调休上班周日15点10_按非交易日规则也落点",
                LocalDateTime.of(2025, 1, 26, 15, 10), ok(),
                listOf(stock(millis("2025-01-24", 15, 5))), mapOf("sh600519" to "2025-01-24"),
                false, false,
                true, true, false
            ),
            arrayOf<Any>(
                "周六15点10_纯存款组合_都落点",
                LocalDateTime.of(2026, 12, 5, 15, 10), ok(),
                listOf(deposit()), emptyMap<String, String>(),
                false, false,
                true, true, false
            )
        )
    }
}
