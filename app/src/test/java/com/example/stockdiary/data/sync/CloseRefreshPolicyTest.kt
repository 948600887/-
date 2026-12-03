package com.example.stockdiary.data.sync

import com.example.stockdiary.database.Asset
import com.example.stockdiary.database.AssetType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * 收盘后刷新 / 15:10 兜底快照的纯策略单测。
 *
 * 钉死三类边界：
 * 1. 补偿只在 21:30 后触发，且同一晚首次 + 2 次重试（共 3 轮）后必须放弃；
 * 2. 「价格时间晚于当日 15:00」才允许 15:10 兜底落点，午间价/隔夜价一律不建；
 * 3. 时间戳统一按 Asia/Shanghai 解释，设备时区不影响判定。
 */
class CloseRefreshPolicyTest {

    private val zone = ZoneId.of("Asia/Shanghai")

    private fun at(date: String, hour: Int, minute: Int): LocalDateTime =
        LocalDate.parse(date).atTime(hour, minute)

    private fun millisAt(date: String, hour: Int, minute: Int): Long =
        at(date, hour, minute).atZone(zone).toInstant().toEpochMilli()

    private fun asset(
        type: AssetType = AssetType.STOCK,
        lastSyncTime: Long = 0L,
        balance: Double = 100.0
    ) = Asset(
        name = "标的-${type.name}",
        type = type,
        symbol = "sh600519",
        account = "默认",
        balance = balance,
        lastSyncTime = lastSyncTime
    )

    // ---------- 15:00 收盘边界 ----------

    @Test
    fun `14点59不算收盘_15点整算收盘`() {
        assertFalse(isAfterMarketClose(at("2026-11-30", 14, 59)))
        assertTrue(isAfterMarketClose(at("2026-11-30", 15, 0)))
        assertTrue(isAfterMarketClose(at("2026-11-30", 21, 30)))
    }

    // ---------- 21:30 补偿触发 ----------

    @Test
    fun `21点29不补偿_21点30补偿`() {
        assertFalse(shouldAttemptCloseRefresh(at("2026-11-30", 21, 29), 0L, 0))
        assertTrue(shouldAttemptCloseRefresh(at("2026-11-30", 21, 30), 0L, 0))
    }

    @Test
    fun `今晚已成功补偿过则不再重复`() {
        val success = millisAt("2026-11-30", 21, 40)
        assertFalse(shouldAttemptCloseRefresh(at("2026-11-30", 22, 30), success, 0))
    }

    @Test
    fun `昨天的成功标记不影响今晚补偿`() {
        val success = millisAt("2026-11-29", 21, 40)
        assertTrue(shouldAttemptCloseRefresh(at("2026-11-30", 21, 40), success, 0))
    }

    @Test
    fun `今晚最多首次加两次重试_第三次后放弃`() {
        val now = at("2026-11-30", 22, 0)
        assertTrue("第 1 轮（首次）", shouldAttemptCloseRefresh(now, 0L, 0))
        assertTrue("第 2 轮（重试 1）", shouldAttemptCloseRefresh(now, 0L, 1))
        assertTrue("第 3 轮（重试 2）", shouldAttemptCloseRefresh(now, 0L, 2))
        assertFalse("第 4 轮应放弃", shouldAttemptCloseRefresh(now, 0L, 3))
    }

    // ---------- 普通轮续期：是否提前到 21:30 ----------

    @Test
    fun `15点前不预排补偿_白天轮次按原周期`() {
        assertFalse(
            shouldPreScheduleCloseCompensation(
                at("2026-11-30", 14, 59),
                lastSuccessMillis = 0L
            )
        )
    }

    @Test
    fun `15点到21点29之间未补偿_下一轮提前到21点30`() {
        assertTrue(
            shouldPreScheduleCloseCompensation(
                at("2026-11-30", 15, 0),
                lastSuccessMillis = 0L
            )
        )
        assertTrue(
            shouldPreScheduleCloseCompensation(
                at("2026-11-30", 20, 0),
                lastSuccessMillis = 0L
            )
        )
        assertTrue(
            shouldPreScheduleCloseCompensation(
                at("2026-11-30", 21, 29),
                lastSuccessMillis = 0L
            )
        )
    }

    @Test
    fun `21点30后不再预排_本轮已进入补偿判断`() {
        assertFalse(
            shouldPreScheduleCloseCompensation(
                at("2026-11-30", 21, 30),
                lastSuccessMillis = 0L
            )
        )
    }

    @Test
    fun `今晚已补偿成功_不再预排`() {
        assertFalse(
            shouldPreScheduleCloseCompensation(
                at("2026-11-30", 20, 0),
                lastSuccessMillis = millisAt("2026-11-30", 21, 40)
            )
        )
        // 昨天的成功标记不影响今晚
        assertTrue(
            shouldPreScheduleCloseCompensation(
                at("2026-11-30", 20, 0),
                lastSuccessMillis = millisAt("2026-11-29", 21, 40)
            )
        )
    }

    @Test
    fun `距21点30的毫秒数正确且已过为零`() {
        val tenMinutes = 10 * 60 * 1000L
        assertEquals(
            tenMinutes,
            millisUntilCompensation(at("2026-11-30", 21, 20))
        )
        assertEquals(0L, millisUntilCompensation(at("2026-11-30", 21, 30)))
        assertEquals(0L, millisUntilCompensation(at("2026-11-30", 22, 0)))
    }

    // ---------- 价格时间是否在收盘后 ----------

    @Test
    fun `今天15点后同步过价格算收盘价`() {
        val assets = listOf(asset(lastSyncTime = millisAt("2026-11-30", 15, 1)))
        assertTrue(hasPriceAfterMarketClose(assets, at("2026-11-30", 21, 30)))
    }

    @Test
    fun `今天14点59或昨天收盘后同步都不算今日收盘价`() {
        val todayLunch = listOf(asset(lastSyncTime = millisAt("2026-11-30", 14, 59)))
        assertFalse(hasPriceAfterMarketClose(todayLunch, at("2026-11-30", 21, 30)))
        val yesterday = listOf(asset(lastSyncTime = millisAt("2026-11-29", 15, 30)))
        assertFalse(hasPriceAfterMarketClose(yesterday, at("2026-11-30", 21, 30)))
    }

    @Test
    fun `as-of是今天才算今天的收盘价_旧报价日即使刚刷新也不算`() {
        val refreshedNow = listOf(asset(lastSyncTime = millisAt("2026-12-03", 18, 0)))
        // 抓取时刻是今天 18:00，但行情 as-of 是昨天（周末/节假日复用的旧价）
        assertFalse(
            hasPriceAfterMarketClose(
                refreshedNow,
                at("2026-12-03", 21, 30),
                mapOf("sh600519" to "2026-12-02")
            )
        )
        assertTrue(
            hasPriceAfterMarketClose(
                refreshedNow,
                at("2026-12-03", 21, 30),
                mapOf("sh600519" to "2026-12-03")
            )
        )
    }

    @Test
    fun `as-of缺失时回落lastSyncTime口径`() {
        val closed = listOf(asset(lastSyncTime = millisAt("2026-12-03", 15, 1)))
        assertTrue(hasPriceAfterMarketClose(closed, at("2026-12-03", 21, 30)))
        assertFalse(
            hasPriceAfterMarketClose(closed, at("2026-12-03", 21, 30), mapOf("sh600519" to "2026-12-02"))
        )
    }

    @Test
    fun `美股报价日按美东交易日_不按北京时间的今天等值判断`() {
        val us = Asset(
            name = "SPY",
            type = AssetType.STOCK,
            symbol = "usSPY",
            account = "默认",
            balance = 1.0,
            lastSyncTime = millisAt("2026-12-03", 16, 0)
        )
        // 报价日 2026-12-02 是美东日期，不能因此判成「今天没有收盘价」
        assertTrue(
            hasPriceAfterMarketClose(
                listOf(us),
                at("2026-12-03", 21, 30),
                mapOf("usSPY" to "2026-12-02")
            )
        )
    }

    @Test
    fun `纯存款没有价格时间_不算收盘价`() {
        val assets = listOf(asset(AssetType.BANK_DEPOSIT, lastSyncTime = 0L))
        assertFalse(hasPriceAfterMarketClose(assets, at("2026-11-30", 21, 30)))
    }

    // ---------- 15:10 兜底快照准入 ----------

    @Test
    fun `今天已有收盘点不重复建`() {
        val assets = listOf(asset(lastSyncTime = millisAt("2026-11-30", 15, 5)))
        assertFalse(
            shouldCreateCloseFallbackSnapshot(
                assets,
                closeSnapshotExistsToday = true,
                now = at("2026-11-30", 15, 10)
            )
        )
    }

    @Test
    fun `今天15点后刷过价且无收盘点_建兜底快照`() {
        val assets = listOf(asset(lastSyncTime = millisAt("2026-11-30", 15, 5)))
        assertTrue(
            shouldCreateCloseFallbackSnapshot(
                assets,
                closeSnapshotExistsToday = false,
                now = at("2026-11-30", 15, 10)
            )
        )
    }

    @Test
    fun `只有午间价或隔夜价_不建兜底快照`() {
        val lunch = listOf(asset(lastSyncTime = millisAt("2026-11-30", 12, 0)))
        assertFalse(
            shouldCreateCloseFallbackSnapshot(lunch, false, at("2026-11-30", 15, 10))
        )
        val overnight = listOf(asset(lastSyncTime = millisAt("2026-11-29", 15, 30)))
        assertFalse(
            shouldCreateCloseFallbackSnapshot(overnight, false, at("2026-11-30", 15, 10))
        )
    }

    @Test
    fun `纯存款组合仍可建兜底快照`() {
        val deposits = listOf(
            asset(AssetType.BANK_DEPOSIT),
            asset(AssetType.BANK_DEPOSIT)
        )
        assertTrue(shouldCreateCloseFallbackSnapshot(deposits, false, at("2026-11-30", 15, 10)))
    }

    @Test
    fun `只有负余额借币不建兜底快照`() {
        val debtOnly = listOf(asset(AssetType.CRYPTO, lastSyncTime = 0L, balance = -0.5))
        assertFalse(shouldCreateCloseFallbackSnapshot(debtOnly, false, at("2026-11-30", 15, 10)))
    }

    // ---------- 冷启动补快照：与 15:10 Worker 同一口径 ----------

    @Test
    fun `午间价加15点后冷启动_不建今日快照`() {
        // 回归：旧口径只问「24h 内同步过」，14:00 刷的午间价在 15:00 后冷启动会被
        // 写成当日净值；关闭自动同步的用户没有 21:30 补偿链路，全天都不会被纠正。
        val lunch = listOf(asset(lastSyncTime = millisAt("2026-11-30", 14, 0)))
        assertTrue("15:10 闸门已开，问题出在新鲜度口径", isSnapshotGateOpen(at("2026-11-30", 15, 10)))
        assertFalse(shouldCreateColdStartSnapshot(lunch, false, at("2026-11-30", 15, 10)))
    }

    @Test
    fun `15点后刷过价的冷启动_建今日快照`() {
        val closed = listOf(asset(lastSyncTime = millisAt("2026-11-30", 15, 1)))
        assertTrue(shouldCreateColdStartSnapshot(closed, false, at("2026-11-30", 15, 10)))
    }

    @Test
    fun `今天已有收盘点的冷启动_不重复建`() {
        val closed = listOf(asset(lastSyncTime = millisAt("2026-11-30", 15, 1)))
        assertFalse(shouldCreateColdStartSnapshot(closed, true, at("2026-11-30", 15, 10)))
    }

    // ---------- 冷启动落点层：今日午间价快照能否被收盘价覆盖 ----------

    private val today = LocalDate.parse("2026-11-30")

    private fun replaceReason(
        latest: String,
        closeSnapshotExistsToday: Boolean = false,
        isManualAdjusted: Boolean = false
    ): TodaySnapshotReplaceReason = todaySnapshotReplaceReason(
        latestDate = LocalDate.parse(latest),
        today = today,
        closeSnapshotExistsToday = closeSnapshotExistsToday,
        isManualAdjusted = isManualAdjusted
    )

    @Test
    fun `今日午间价快照_非手动_允许收盘后覆盖`() {
        // 准入层放行后落点层也必须覆盖，否则午间价点全天留在历史页。
        assertEquals(TodaySnapshotReplaceReason.REPLACE, replaceReason("2026-11-30"))
        assertTrue(
            shouldReplaceStaleTodaySnapshot(
                latestDate = today,
                today = today,
                closeSnapshotExistsToday = false,
                isManualAdjusted = false
            )
        )
    }

    @Test
    fun `今日午间价快照_手动修正过_不覆盖`() {
        // createSnapshot 会清掉该日手动修正标记，用户改过的金额会被机器重算值顶掉。
        assertEquals(
            TodaySnapshotReplaceReason.KEEP_MANUAL_ADJUSTMENT,
            replaceReason("2026-11-30", isManualAdjusted = true)
        )
        assertFalse(
            shouldReplaceStaleTodaySnapshot(
                latestDate = today,
                today = today,
                closeSnapshotExistsToday = false,
                isManualAdjusted = true
            )
        )
        // 手动修正优先级高于收盘点：即便该点已是收盘点也不能动
        assertEquals(
            TodaySnapshotReplaceReason.KEEP_MANUAL_ADJUSTMENT,
            replaceReason("2026-11-30", closeSnapshotExistsToday = true, isManualAdjusted = true)
        )
    }

    @Test
    fun `今日收盘点_不覆盖`() {
        assertEquals(
            TodaySnapshotReplaceReason.KEEP_CLOSE_SNAPSHOT,
            replaceReason("2026-11-30", closeSnapshotExistsToday = true)
        )
        assertFalse(
            shouldReplaceStaleTodaySnapshot(
                latestDate = today,
                today = today,
                closeSnapshotExistsToday = true,
                isManualAdjusted = false
            )
        )
    }

    @Test
    fun `昨日点_保持原有只补今天语义`() {
        assertEquals(TodaySnapshotReplaceReason.REPLACE, replaceReason("2026-11-29"))
        assertTrue(
            shouldReplaceStaleTodaySnapshot(
                latestDate = today.minusDays(1),
                today = today,
                closeSnapshotExistsToday = false,
                isManualAdjusted = false
            )
        )
    }

    @Test
    fun `未来日期点_不覆盖`() {
        assertEquals(TodaySnapshotReplaceReason.KEEP_FUTURE_DATE, replaceReason("2026-12-01"))
        assertFalse(
            shouldReplaceStaleTodaySnapshot(
                latestDate = today.plusDays(1),
                today = today,
                closeSnapshotExistsToday = false,
                isManualAdjusted = false
            )
        )
    }

    @Test
    fun `周末21点半不补偿也不预排_交易日恢复`() {
        val saturday2130 = LocalDateTime.of(2026, 12, 5, 21, 30) // 周六
        val monday2130 = LocalDateTime.of(2026, 12, 7, 21, 30)   // 周一
        val saturday1800 = LocalDateTime.of(2026, 12, 5, 18, 0)
        val monday1800 = LocalDateTime.of(2026, 12, 7, 18, 0)
        val lastNight = LocalDateTime.of(2026, 12, 4, 21, 30)
            .atZone(java.time.ZoneId.of("Asia/Shanghai")).toInstant().toEpochMilli()

        assertFalse(shouldAttemptCloseRefresh(saturday2130, lastNight, 0))
        assertTrue(shouldAttemptCloseRefresh(monday2130, lastNight, 0))
        assertFalse(shouldPreScheduleCloseCompensation(saturday1800, lastNight))
        assertTrue(shouldPreScheduleCloseCompensation(monday1800, lastNight))
    }
}
