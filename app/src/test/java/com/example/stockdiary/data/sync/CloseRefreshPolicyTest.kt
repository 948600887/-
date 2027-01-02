package com.example.stockdiary.data.sync

import com.example.stockdiary.data.contract.SyncStrategy
import com.example.stockdiary.database.Asset
import com.example.stockdiary.database.AssetSnapshot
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
        balance: Double = 100.0,
        symbol: String = "sh600519"
    ) = Asset(
        name = "标的-${type.name}",
        type = type,
        symbol = symbol,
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

    // ---------- 调度器前置条件：intradaySyncActive 不该参与判定（21:30 补偿漏跑） ----------

    /**
     * 这是本组用例存在的唯一理由：`!intradaySyncActive` 曾是预排的前置条件，
     * 于是**开着盘中同步**的用户晚上不会把下一轮提前到 21:30。
     *
     * 真实后果（用户实测）：19:07 那轮拿的是昨天净值，之后直接跳到 23:07，
     * 20:00 后公布的基金当日净值整晚进不来；21:33 看到的净资产比 21:47 手动刷新少 ¥382.66。
     */
    @Test
    fun `盘中同步开着_15点30也必须预排到21点30`() {
        assertTrue(
            shouldPreScheduleForCompensation(
                now = at("2026-11-30", 15, 30),
                lastCloseRefreshMillis = 0L,
                intradaySyncActive = true,
                runImmediately = false
            )
        )
    }

    @Test
    fun `盘中同步关着_15点30同样预排_原有行为不回归`() {
        assertTrue(
            shouldPreScheduleForCompensation(
                now = at("2026-11-30", 15, 30),
                lastCloseRefreshMillis = 0L,
                intradaySyncActive = false,
                runImmediately = false
            )
        )
    }

    @Test
    fun `开关取值不影响结论_这就是本bug的不变式`() {
        // 逐时刻对比：开与不开的结论必须完全一致。将来谁把开关接回判定，这里立刻红
        listOf(
            at("2026-11-30", 14, 0),
            at("2026-11-30", 15, 0),
            at("2026-11-30", 15, 30),
            at("2026-11-30", 19, 7),
            at("2026-11-30", 21, 29),
            at("2026-11-30", 21, 31)
        ).forEach { now ->
            assertEquals(
                "intradaySyncActive 不得影响 ${now.toLocalTime()} 的预排结论",
                shouldPreScheduleForCompensation(now, 0L, intradaySyncActive = false, runImmediately = false),
                shouldPreScheduleForCompensation(now, 0L, intradaySyncActive = true, runImmediately = false)
            )
        }
    }

    @Test
    fun `19点07分开着盘中同步_下一轮应落在21点30而不是23点07`() {
        // 把「判定」与「初始延迟」一起算出来：这才是用户看到的那个时刻
        val now = at("2026-11-30", 19, 7)
        val interval = SyncStrategy.getCurrentSyncIntervalMillis(
            isInTradingHours = false,
            intradaySyncActive = true
        )
        assertEquals("非交易时段的间隔恒为 4 小时档，与盘中同步开关无关", 4 * 60 * 60 * 1000L, interval)

        assertTrue(
            shouldPreScheduleForCompensation(now, 0L, intradaySyncActive = true, runImmediately = false)
        )
        // 调度器就是这么算的：min(原间隔, 距 21:30 的时长)，下限 1 秒
        val delay = millisUntilCompensation(now).coerceIn(1_000L, interval)
        assertEquals(
            "下一轮必须落在 21:30（2 小时 23 分后），而不是 4 小时后（23:07）",
            2 * 60 * 60 * 1000L + 23 * 60 * 1000L,
            delay
        )
    }

    @Test
    fun `15点前不预排_盘中同步开着也一样`() {
        // 白天轮次必须按原周期跑（分红提醒等依赖这些轮次），去掉开关条件不能让白天误介入
        listOf(true, false).forEach { active ->
            assertFalse(
                shouldPreScheduleForCompensation(
                    now = at("2026-11-30", 14, 0),
                    lastCloseRefreshMillis = 0L,
                    intradaySyncActive = active,
                    runImmediately = false
                )
            )
        }
    }

    @Test
    fun `21点31已过补偿时刻_不再预排`() {
        listOf(true, false).forEach { active ->
            assertFalse(
                shouldPreScheduleForCompensation(
                    now = at("2026-11-30", 21, 31),
                    lastCloseRefreshMillis = 0L,
                    intradaySyncActive = active,
                    runImmediately = false
                )
            )
        }
    }

    @Test
    fun `今天已补偿过_不再预排`() {
        assertFalse(
            shouldPreScheduleForCompensation(
                now = at("2026-11-30", 20, 0),
                lastCloseRefreshMillis = millisAt("2026-11-30", 21, 40),
                intradaySyncActive = true,
                runImmediately = false
            )
        )
        // 昨天补偿成功不影响今晚
        assertTrue(
            shouldPreScheduleForCompensation(
                now = at("2026-11-30", 20, 0),
                lastCloseRefreshMillis = millisAt("2026-11-29", 21, 40),
                intradaySyncActive = true,
                runImmediately = false
            )
        )
    }

    @Test
    fun `非交易日不预排_含默认日历的周六`() {
        // 显式传 false：不依赖交易日历实现
        assertFalse(
            shouldPreScheduleForCompensation(
                now = at("2026-11-30", 20, 0),
                lastCloseRefreshMillis = 0L,
                intradaySyncActive = true,
                runImmediately = false,
                isTradingDay = false
            )
        )
        // 走真实日历：2026-11-28 是周六，周末不该为补偿白醒一轮
        assertFalse(
            shouldPreScheduleForCompensation(
                now = at("2026-11-28", 20, 0),
                lastCloseRefreshMillis = 0L,
                intradaySyncActive = true,
                runImmediately = false
            )
        )
    }

    @Test
    fun `立即先跑一次的调度不改初始延迟`() {
        // runImmediately=true 时 initialDelay 固定 0，预排没有意义，也不该覆盖它
        assertFalse(
            shouldPreScheduleForCompensation(
                now = at("2026-11-30", 20, 0),
                lastCloseRefreshMillis = 0L,
                intradaySyncActive = false,
                runImmediately = true
            )
        )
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

    @Test
    fun `跳过原因互斥_能和布尔判据一一对上`() {
        val closed = listOf(asset(lastSyncTime = millisAt("2026-11-30", 15, 1)))
        val lunch = listOf(asset(lastSyncTime = millisAt("2026-11-30", 14, 0)))

        assertEquals(
            ColdStartSnapshotSkipReason.BEFORE_CLOSE_GATE,
            coldStartSnapshotSkipReason(closed, false, at("2026-11-30", 14, 59))
        )
        assertEquals(
            ColdStartSnapshotSkipReason.CLOSE_SNAPSHOT_EXISTS,
            coldStartSnapshotSkipReason(closed, true, at("2026-11-30", 15, 10))
        )
        assertEquals(
            ColdStartSnapshotSkipReason.NO_HOLDINGS,
            coldStartSnapshotSkipReason(emptyList(), false, at("2026-11-30", 15, 10))
        )
        assertEquals(
            ColdStartSnapshotSkipReason.NO_QUOTE_AT_CLOSE,
            coldStartSnapshotSkipReason(lunch, false, at("2026-11-30", 15, 10))
        )
        assertEquals(
            ColdStartSnapshotSkipReason.NONE,
            coldStartSnapshotSkipReason(closed, false, at("2026-11-30", 15, 10))
        )
        // 纯存款没有行情价概念，仍允许落点
        assertEquals(
            ColdStartSnapshotSkipReason.NONE,
            coldStartSnapshotSkipReason(
                listOf(asset(AssetType.BANK_DEPOSIT)),
                false,
                at("2026-11-30", 15, 10)
            )
        )
        // 布尔判据与枚举同源
        assertTrue(
            shouldCreateColdStartSnapshot(closed, false, at("2026-11-30", 15, 10)) ==
                (coldStartSnapshotSkipReason(closed, false, at("2026-11-30", 15, 10)) ==
                    ColdStartSnapshotSkipReason.NONE)
        )
    }

    // ---------- 冷启动落点层：今日午间价快照能否被收盘价覆盖 ----------

    private val today = LocalDate.parse("2026-11-30")

    @Test
    fun `保底点不算今日收盘点_真收盘点仍可覆盖`() {
        // H2：保底点 timestamp 也在 15:00 后，但身份是「当天零点时强补」，
        // 若算成收盘点，21:40 之后真正的收盘数据就再也覆盖不进来。
        val day = LocalDate.of(2026, 12, 5)
        val closeTs = closeTimeMillis(day) + 60_000
        val row = AssetSnapshot(
            date = day.toString(),
            timestamp = closeTs,
            totalAssets = 100.0,
            totalLiabilities = 0.0,
            netAssets = 100.0
        )

        assertTrue(isClosePointSnapshot(row, day, emptySet()))
        assertFalse(
            "保底点必须被排除，否则真收盘点永远覆盖不进来",
            isClosePointSnapshot(row, day, setOf(day.toString()))
        )
        // 午间价点（15:00 前）仍不算收盘点
        assertFalse(
            isClosePointSnapshot(row.copy(timestamp = closeTs - 4 * 60 * 60_000), day, emptySet())
        )
        // 昨天的收盘点不算今天
        assertFalse(
            isClosePointSnapshot(row.copy(date = day.minusDays(1).toString()), day, emptySet())
        )
        assertFalse(isClosePointSnapshot(null, day, emptySet()))
    }

    @Test
    fun `保底点存在时_落点层仍判 REPLACE`() {
        // 上一条的「落点层」推论：isClosePointSnapshot=false → replaceReason=REPLACE
        // → 冷启动/兜底会继续写，而不是 KEEP_CLOSE_SNAPSHOT 把真收盘点挡在门外。
        val day = LocalDate.of(2026, 12, 5)
        val floorPointRow = AssetSnapshot(
            date = day.toString(),
            timestamp = closeTimeMillis(day) + 60_000,
            totalAssets = 100.0,
            totalLiabilities = 0.0,
            netAssets = 100.0
        )
        val closeExists = isClosePointSnapshot(
            snapshot = floorPointRow,
            today = day,
            floorPointDates = setOf(day.toString())
        )

        assertFalse(closeExists)
        assertEquals(
            TodaySnapshotReplaceReason.REPLACE,
            todaySnapshotReplaceReason(latestDate = day, today = day, closeSnapshotExistsToday = closeExists)
        )
    }

    private fun replaceReason(
        latest: String,
        closeSnapshotExistsToday: Boolean = false
    ): TodaySnapshotReplaceReason = todaySnapshotReplaceReason(
        latestDate = LocalDate.parse(latest),
        today = today,
        closeSnapshotExistsToday = closeSnapshotExistsToday
    )

    @Test
    fun `今日午间价快照_非手动_允许收盘后覆盖`() {
        // 准入层放行后落点层也必须覆盖，否则午间价点全天留在历史页。
        assertEquals(TodaySnapshotReplaceReason.REPLACE, replaceReason("2026-11-30"))
        assertTrue(
            shouldReplaceStaleTodaySnapshot(
                latestDate = today,
                today = today,
                closeSnapshotExistsToday = false
            )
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
                closeSnapshotExistsToday = true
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
                closeSnapshotExistsToday = false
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
                closeSnapshotExistsToday = false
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

    // ---------- M2：非交易日要求 as-of 不早于最近一个交易日 ----------

    @Test
    fun `周末as-of是最近交易日_允许落点`() {
        val saturday = at("2026-12-05", 18, 0)
        assertTrue(
            hasPriceAfterMarketClose(
                listOf(asset()),
                saturday,
                mapOf("sh600519" to "2026-12-04")
            )
        )
    }

    @Test
    fun `周末as-of早于最近交易日_不落点`() {
        // 关自动同步/长期不打开：库里可能是两周前的价，不能再按「刷过价」放行
        val saturday = at("2026-12-05", 18, 0)
        assertFalse(
            hasPriceAfterMarketClose(
                listOf(asset()),
                saturday,
                mapOf("sh600519" to "2026-11-20")
            )
        )
    }

    @Test
    fun `长假最后一天_只认节前最后一个交易日`() {
        // 2026-10-01 ~ 10-07 国庆休市；10-05 能看到的最新行情只能是 09-30
        val holiday = at("2026-10-05", 18, 0)
        assertTrue(
            hasPriceAfterMarketClose(
                listOf(asset()),
                holiday,
                mapOf("sh600519" to "2026-09-30")
            )
        )
        assertFalse(
            hasPriceAfterMarketClose(
                listOf(asset()),
                holiday,
                mapOf("sh600519" to "2026-09-29")
            )
        )
    }

    @Test
    fun `周末as-of缺失_回落最近交易日15点`() {
        val saturday = at("2026-12-05", 18, 0)
        assertTrue(
            hasPriceAfterMarketClose(
                listOf(asset(lastSyncTime = millisAt("2026-12-04", 16, 0))),
                saturday
            )
        )
        assertFalse(
            hasPriceAfterMarketClose(
                listOf(asset(lastSyncTime = millisAt("2026-12-03", 16, 0))),
                saturday
            )
        )
    }

    @Test
    fun `周末美股仍按lastSyncTime口径_不按北京日期字典序`() {
        val saturday = at("2026-12-05", 18, 0)
        assertTrue(
            hasPriceAfterMarketClose(
                listOf(asset(symbol = "usSPY", lastSyncTime = millisAt("2026-12-05", 6, 0))),
                saturday,
                // 美东报价日与北京日期不是同一口径，不能被字典序判死
                mapOf("usSPY" to "2026-12-03")
            )
        )
    }

    // ---------- 表过期（表外年份）保守兜底：宁可不出点 ----------

    @Test
    fun `表过期_as-of达到今天也不放行收盘点`() {
        // 2028-03-06 周一，表外年份：即使 as-of 是当天，也不得生成快照点
        val expiredNow = at("2028-03-06", 21, 30)
        assertFalse(
            hasPriceAfterMarketClose(
                listOf(asset(lastSyncTime = millisAt("2028-03-06", 15, 1))),
                expiredNow,
                mapOf("sh600519" to "2028-03-06")
            )
        )
        assertFalse(
            shouldCreateCloseFallbackSnapshot(
                listOf(asset(lastSyncTime = millisAt("2028-03-06", 15, 5))),
                closeSnapshotExistsToday = false,
                now = at("2028-03-06", 15, 10)
            )
        )
        assertFalse(
            shouldCreateColdStartSnapshot(
                listOf(asset(lastSyncTime = millisAt("2028-03-06", 15, 5))),
                closeSnapshotExistsToday = false,
                now = at("2028-03-06", 15, 10)
            )
        )
        // 纯存款组合同样保守不落点
        assertFalse(
            shouldCreateCloseFallbackSnapshot(
                listOf(asset(AssetType.BANK_DEPOSIT)),
                closeSnapshotExistsToday = false,
                now = at("2028-03-06", 15, 10)
            )
        )
    }

    @Test
    fun `表过期_冷启动跳过原因明确归因为CALENDAR_EXPIRED`() {
        val assets = listOf(asset(lastSyncTime = millisAt("2028-03-06", 15, 5)))
        assertEquals(
            ColdStartSnapshotSkipReason.CALENDAR_EXPIRED,
            coldStartSnapshotSkipReason(assets, false, at("2028-03-06", 21, 40))
        )
        assertFalse(shouldCreateColdStartSnapshot(assets, false, at("2028-03-06", 21, 40)))
    }

    @Test
    fun `表过期_不触发21点30收盘补偿`() {
        // 2028-03-06 周一（表外年份）：保守视为非交易日，不触发补偿也不预排
        val expiredEvening = at("2028-03-06", 21, 30)
        assertFalse(shouldAttemptCloseRefresh(expiredEvening, 0L, 0))
        assertFalse(
            shouldPreScheduleCloseCompensation(
                now = at("2028-03-06", 18, 0),
                lastSuccessMillis = 0L
            )
        )
    }

    // ---------- P2-03：调度器侧的「收盘补偿重试窗口」 ----------
    //
    // 现场：21:30 补偿失败 → scheduleCloseRefreshRetry 以同一个 unique name 排 15 分钟周期；
    // 21:33 冷启动 scheduleSmartSync(runImmediately=false) 已过 21:30 → 不预排 → 4 小时初始
    // 延迟，ExistingPeriodicWorkPolicy.UPDATE 把重试顶掉，当晚补偿就此结束（净值停在 T-1）。

    @Test
    fun `21点33分补偿已尝试1次未成功_重试窗口成立`() {
        assertTrue(
            "21:33 已过 21:30、今晚试过 1 次还没成功 → 必须继续排重试",
            shouldScheduleCloseRefreshRetry(
                now = at("2026-11-30", 21, 33),
                lastSuccessMillis = 0L,
                attemptsToday = 1
            )
        )
    }

    @Test
    fun `今晚尝试次数耗尽_不再排重试`() {
        val now = at("2026-11-30", 22, 30)
        assertTrue("第 2 次（重试 1）还要排", shouldScheduleCloseRefreshRetry(now, 0L, 1))
        assertTrue("第 3 次（重试 2）还要排", shouldScheduleCloseRefreshRetry(now, 0L, 2))
        assertFalse("第 4 次起放弃，不再排重试", shouldScheduleCloseRefreshRetry(now, 0L, 3))
    }

    @Test
    fun `今日已成功补偿_不再排重试`() {
        assertFalse(
            shouldScheduleCloseRefreshRetry(
                now = at("2026-11-30", 21, 33),
                lastSuccessMillis = millisAt("2026-11-30", 21, 31),
                attemptsToday = 1
            )
        )
    }

    @Test
    fun `非交易日不排重试`() {
        // 2026-12-05 是周六：周末 21:30 本来就不做补偿，排 15 分钟只会白醒
        assertFalse(
            shouldScheduleCloseRefreshRetry(
                now = at("2026-12-05", 21, 33),
                lastSuccessMillis = 0L,
                attemptsToday = 1
            )
        )
    }

    @Test
    fun `21点30前不排重试`() {
        assertFalse(
            shouldScheduleCloseRefreshRetry(
                now = at("2026-11-30", 21, 29),
                lastSuccessMillis = 0L,
                attemptsToday = 1
            )
        )
    }

    @Test
    fun `21点33分冷启动续期_保15分钟档_不被4小时周期顶掉`() {
        // 这一条是 P2-03 的核心回归：修之前 interval=240 分钟 / 首跑延迟 4 小时 → UPDATE 把重试顶掉。
        val decision = planPeriodicSyncSchedule(
            now = at("2026-11-30", 21, 33),
            runImmediately = false,
            inTrading = false,
            intradaySyncActive = false,
            lastCloseRefreshMillis = 0L,
            closeRefreshAttemptsToday = 1
        )

        assertTrue("必须识别为「收盘补偿重试窗口」", decision.retryWindow)
        assertFalse("21:33 已过 21:30，不再是「提前到 21:30 预排」档", decision.preScheduled)
        assertEquals(
            "间隔必须回到 15 分钟档（与 scheduleCloseRefreshRetry 同款）",
            15L,
            decision.intervalMinutes
        )
        assertEquals(
            "首跑延迟也必须是 15 分钟，而不是 4 小时",
            15 * 60_000L,
            decision.initialDelayMillis
        )
    }

    @Test
    fun `今晚补偿已完成_21点33分续期回到4小时档`() {
        val decision = planPeriodicSyncSchedule(
            now = at("2026-11-30", 21, 33),
            runImmediately = false,
            inTrading = false,
            intradaySyncActive = false,
            lastCloseRefreshMillis = millisAt("2026-11-30", 21, 31),
            closeRefreshAttemptsToday = 0
        )

        assertFalse(decision.retryWindow)
        assertEquals("非交易时段的常规档就是 4 小时", 240L, decision.intervalMinutes)
        assertEquals(4 * 60 * 60 * 1000L, decision.initialDelayMillis)
    }

    @Test
    fun `今晚尝试次数耗尽_21点33分续期也回到4小时档`() {
        val decision = planPeriodicSyncSchedule(
            now = at("2026-11-30", 22, 30),
            runImmediately = false,
            inTrading = false,
            intradaySyncActive = false,
            lastCloseRefreshMillis = 0L,
            closeRefreshAttemptsToday = 3
        )

        assertFalse("已放弃今晚，别再按 15 分钟空转", decision.retryWindow)
        assertEquals(240L, decision.intervalMinutes)
    }

    @Test
    fun `冷启动立即跑_不受重试窗口影响`() {
        // runImmediately=true 的调度初始延迟恒为 0（调度器里写死），档位仍按 4 小时；
        // 真正的补偿由随后那一轮 Worker 自己判（shouldAttemptCloseRefresh）。
        val decision = planPeriodicSyncSchedule(
            now = at("2026-11-30", 21, 33),
            runImmediately = true,
            inTrading = false,
            intradaySyncActive = false,
            lastCloseRefreshMillis = 0L,
            closeRefreshAttemptsToday = 1
        )

        assertFalse(decision.retryWindow)
        assertEquals(240L, decision.intervalMinutes)
    }

    @Test
    fun `19点07分未补偿_预排21点30仍优先于重试窗口`() {
        // 15:00~21:30 是「预排」窗口，不能同时被「重试窗口」接走（两档延迟语义不同）
        val decision = planPeriodicSyncSchedule(
            now = at("2026-11-30", 19, 7),
            runImmediately = false,
            inTrading = false,
            intradaySyncActive = false,
            lastCloseRefreshMillis = 0L,
            closeRefreshAttemptsToday = 1
        )

        assertTrue(decision.preScheduled)
        assertFalse(decision.retryWindow)
        assertEquals(
            "下一轮必须落在 21:30（2 小时 23 分后）",
            2 * 60 * 60 * 1000L + 23 * 60 * 1000L,
            decision.initialDelayMillis
        )
    }

    @Test
    fun `盘中交易时段续期_重试窗口不介入`() {
        // 10:30 交易时段、盘中同步开着：原样 15 分钟档，不能被「重试窗口」掺和
        val decision = planPeriodicSyncSchedule(
            now = at("2026-11-30", 10, 30),
            runImmediately = false,
            inTrading = true,
            intradaySyncActive = true,
            lastCloseRefreshMillis = 0L,
            closeRefreshAttemptsToday = 0
        )

        assertFalse(decision.retryWindow)
        assertEquals(15L, decision.intervalMinutes)
    }

    @Test
    fun `北京时间转毫秒时间戳_按上海时区`() {
        // P2-05 的基础件：Worker 写「今晚已完成」时用的是轮次开头那个 now 的毫秒值
        assertEquals(
            millisAt("2026-11-30", 23, 56),
            at("2026-11-30", 23, 56).toEpochMillis()
        )
    }
}
