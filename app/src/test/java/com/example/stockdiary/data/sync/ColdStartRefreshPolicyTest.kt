package com.example.stockdiary.data.sync

import com.example.stockdiary.data.price.SKIP_REASON_FUND_NAV_STALE
import com.example.stockdiary.data.price.SyncResult
import com.example.stockdiary.data.price.isSyncResultCompleteForSnapshot
import com.example.stockdiary.database.Asset
import com.example.stockdiary.database.AssetType
import java.time.LocalDate
import java.time.LocalDateTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 冷启动补刷的过期判定：[shouldRefreshOnColdStart]。
 *
 * ## 为什么这条判定必须有单测
 *
 * 它是「数据过期就补一轮」的唯一开关，而补刷会真的发网络请求（一轮全量几十秒）。
 * 判错两个方向各有代价：
 * - 太激进（阈值形同虚设）→ 用户每次开 App 都跑一轮全量，在限流（514）面前主动制造风险；
 * - 太保守（永远不补）→ 21:30 被系统压掉的机型，晚上打开 App 只能看到昨天的净值
 *   （真机实测差 ¥382.66），而这个 bug 在代码里是**看不出来**的：后台调度日志一片正常。
 *
 * 判定本身是纯函数（时间戳由调用方注入），所以边界可以直接钉死。
 */
class ColdStartRefreshPolicyTest {

    private val threshold = STALE_ON_COLD_START_MS
    private val now = 1_800_000_000_000L

    private fun hoursAgo(h: Double): Long = now - (h * 60 * 60 * 1000).toLong()

    // ---------- 阈值两侧 ----------

    @Test
    fun `距上次同步2点5小时_该补`() {
        assertTrue(shouldRefreshOnColdStart(hoursAgo(2.5), now, threshold))
    }

    @Test
    fun `距上次同步0点5小时_不该补`() {
        assertFalse(shouldRefreshOnColdStart(hoursAgo(0.5), now, threshold))
    }

    @Test
    fun `刚好等于阈值_按大于等于触发`() {
        // 口径取 >=：边界上不抖动，也避免「差 1 毫秒就不补」这种要让用户重开 App 的坑
        assertTrue(shouldRefreshOnColdStart(now - threshold, now, threshold))
        // 差 1 毫秒即不补
        assertFalse(shouldRefreshOnColdStart(now - threshold + 1, now, threshold))
    }

    // ---------- 特殊值 ----------

    @Test
    fun `从未同步过_该补`() {
        // 0 = 没同步过（新装、或用户一直手动刷新）：没有任何可用新数据，打开就该补
        assertTrue(shouldRefreshOnColdStart(0L, now, threshold))
        assertTrue(shouldRefreshOnColdStart(-1L, now, threshold))
    }

    @Test
    fun `上次同步时间戳在未来_也补一轮`() {
        // 设备时钟被改过时新鲜度不可判。补一轮且至少一个标的成功，才会把时间戳写回当前时钟，
        // 下一次判定恢复正常；全失败时下次冷启动再来一次（等价于「从未同步过」）。
        assertTrue(shouldRefreshOnColdStart(now + 60_000, now, threshold))
    }

    /**
     * 钉住「未来时间戳」这个**非单调折点**。
     *
     * `now-1ms → false`、`now+1ms → true`：跨过「当前时刻」这一步，结论从「不补」跳回「补」。
     * 看着像 bug，其实是时钟回拨的唯一自愈入口——若把它改成单调（未来一律不补），
     * 用户把系统时间往前调过之后这个判定会永久 false，兜底彻底失效，而且**没有任何报错**。
     * 不要顺手把它「修」成单调。
     */
    @Test
    fun `未来时间戳是非单调折点_不要顺手改成单调`() {
        val thresholdLarger = threshold
        // 刚刚过去 / 刚刚未来：同一毫秒之差，结论相反
        assertFalse(
            "now-1ms 落在阈值内，不该补",
            shouldRefreshOnColdStart(now - 1, now, thresholdLarger)
        )
        assertTrue(
            "now+1ms 落在未来，必须补（时钟回拨自愈入口）",
            shouldRefreshOnColdStart(now + 1, now, thresholdLarger)
        )
    }

    @Test
    fun `阈值非法时不把用户卡死在永不补`() {
        // thresholdMs <= 0 是配置错误（例如 0 想表达「每次都补」）：按「补」处理，
        // 宁可多刷一次，也不要因为一个错常量让兜底彻底失效
        assertTrue(shouldRefreshOnColdStart(now - 1000, now, 0L))
        assertTrue(shouldRefreshOnColdStart(now - 1000, now, -1L))
    }

    // ---------- P2-3：20:00 后基金仍 T-1 时放宽 2 小时阈值 ----------

    private fun shanghaiMillis(date: String, hour: Int, minute: Int): Long =
        LocalDate.parse(date).atTime(hour, minute)
            .atZone(SHANGHAI_ZONE).toInstant().toEpochMilli()

    @Test
    fun `20点后上一轮基金仍T1_超过10分钟允许提前补刷`() {
        val nowAtNight = shanghaiMillis("2026-12-04", 20, 30)
        assertTrue(
            shouldRefreshOnColdStart(
                lastSyncMillis = nowAtNight - 11 * 60_000L,
                nowMillis = nowAtNight,
                thresholdMs = threshold,
                lastSyncFundNavStale = true
            )
        )
    }

    @Test
    fun `20点后上一轮基金仍T1_不足10分钟仍不补`() {
        // 保留 10 分钟下限：快速前后台切换不能变成请求风暴
        val nowAtNight = shanghaiMillis("2026-12-04", 20, 30)
        assertFalse(
            shouldRefreshOnColdStart(
                lastSyncMillis = nowAtNight - 9 * 60_000L,
                nowMillis = nowAtNight,
                thresholdMs = threshold,
                lastSyncFundNavStale = true
            )
        )
    }

    @Test
    fun `20点前基金T1_仍按2小时阈值`() {
        val nowBeforePublish = shanghaiMillis("2026-12-04", 19, 30)
        assertFalse(
            shouldRefreshOnColdStart(
                lastSyncMillis = nowBeforePublish - 60 * 60_000L,
                nowMillis = nowBeforePublish,
                thresholdMs = threshold,
                lastSyncFundNavStale = true
            )
        )
    }

    @Test
    fun `20点后基金已更新_仍按2小时阈值`() {
        val nowAtNight = shanghaiMillis("2026-12-04", 20, 30)
        assertFalse(
            shouldRefreshOnColdStart(
                lastSyncMillis = nowAtNight - 60 * 60_000L,
                nowMillis = nowAtNight,
                thresholdMs = threshold,
                lastSyncFundNavStale = false
            )
        )
    }

    @Test
    fun `周末20点后基金T1_不触发提前补刷`() {
        // 2026-11-28 是周六：没有「今天的净值」可等，stale 是正常状态。
        // 若也放开 10 分钟下限，周末晚间每次进程重启都会全量，纯浪费请求。
        val saturdayNight = shanghaiMillis("2026-11-28", 20, 30)
        assertFalse(
            shouldRefreshOnColdStart(
                lastSyncMillis = saturdayNight - 11 * 60_000L,
                nowMillis = saturdayNight,
                thresholdMs = threshold,
                lastSyncFundNavStale = true
            )
        )
    }

    // ---------- 阈值常量本身 ----------

    @Test
    fun `阈值取2小时`() {
        // 为什么是 2 而不是 4 或 0.5，见 ColdStartRefreshPolicy 的 KDoc：
        // 4 小时会漏掉「20:00 净值公布后打开 App」这个最常见的痛点；
        // 0.5 小时会让频繁开关 App 变成反复全量请求。
        org.junit.Assert.assertEquals(2 * 60 * 60 * 1000L, STALE_ON_COLD_START_MS)
    }

    // ---------- H1：补刷结果 → 能否补快照 ----------
    //
    // 价格是逐条增量落库的：补刷被取消 / 截断 / 部分失败时，库里是「部分新价 + 部分旧价」。
    // 此时写快照会把混合价固化成当日净值，且 timestamp ≥ 15:00 会被当成收盘点挡住后续修正。
    // 下面逐条钉住「什么时候不许写」。

    private fun completed(
        success: Int,
        failed: Int = 0,
        skipped: Int = 0,
        truncated: Boolean = false
    ) = ColdStartRefreshOutcome.Completed(
        SyncResult(
            successCount = success,
            failedCount = failed,
            truncatedByTimeLimit = truncated,
            skippedByReason = if (skipped > 0) mapOf("退市" to skipped) else emptyMap()
        )
    )

    @Test
    fun `补刷被取消_不补快照`() {
        assertFalse(shouldWriteSnapshotAfterColdStartRefresh(ColdStartRefreshOutcome.Cancelled))
    }

    @Test
    fun `补刷异常_不补快照`() {
        assertFalse(shouldWriteSnapshotAfterColdStartRefresh(ColdStartRefreshOutcome.Failed))
    }

    @Test
    fun `未触发补刷_沿用原口径`() {
        // 未到阈值 / 空库：与「本轮同步是否完整」无关，不能因为没补刷就吞掉原本的快照判定
        assertTrue(shouldWriteSnapshotAfterColdStartRefresh(ColdStartRefreshOutcome.NotAttempted))
    }

    @Test
    fun `补刷截断_不补快照`() {
        assertFalse(
            shouldWriteSnapshotAfterColdStartRefresh(
                completed(success = 20, truncated = true)
            )
        )
    }

    @Test
    fun `补刷全跳过_不补快照`() {
        assertFalse(
            shouldWriteSnapshotAfterColdStartRefresh(
                completed(success = 0, skipped = 5)
            )
        )
    }

    @Test
    fun `失败率过半_不补快照`() {
        assertFalse(
            shouldWriteSnapshotAfterColdStartRefresh(
                completed(success = 1, failed = 3)
            )
        )
    }

    @Test
    fun `失败率恰好一半_补快照`() {
        // 与 SyncSnapshotPolicy 同口径：1 成 1 败信息量够用，仍落点
        assertTrue(
            shouldWriteSnapshotAfterColdStartRefresh(
                completed(success = 1, failed = 1)
            )
        )
    }

    @Test
    fun `有成功_补快照`() {
        assertTrue(
            shouldWriteSnapshotAfterColdStartRefresh(
                completed(success = 5)
            )
        )
    }

    @Test
    fun `全0且无跳过_按既有口径补快照`() {
        assertTrue(
            shouldWriteSnapshotAfterColdStartRefresh(
                completed(success = 0)
            )
        )
    }

    // ---------- P1-3：NotAttempted（数据新鲜）也要复用上一轮全量结果 ----------

    @Test
    fun `未触发补刷但上一轮全量被截断_不补快照`() {
        // 截断轮仍会推进 lastSyncTime，冷启动因此误判「数据新鲜」走 LEGACY；
        // 若不看上一轮结果，就会把混合价写成当日收盘点。
        assertFalse(
            shouldWriteSnapshotAfterColdStartRefresh(
                ColdStartRefreshOutcome.NotAttempted,
                lastFullSyncResult = syncResult(success = 10, truncated = true),
                now = at("2026-12-04", 21, 0)
            )
        )
    }

    @Test
    fun `未触发补刷但上一轮失败率过半_不补快照`() {
        assertFalse(
            shouldWriteSnapshotAfterColdStartRefresh(
                ColdStartRefreshOutcome.NotAttempted,
                lastFullSyncResult = syncResult(success = 1, failed = 3),
                now = at("2026-12-04", 21, 0)
            )
        )
    }

    @Test
    fun `未触发补刷且上一轮完整_照旧补快照`() {
        assertTrue(
            shouldWriteSnapshotAfterColdStartRefresh(
                ColdStartRefreshOutcome.NotAttempted,
                lastFullSyncResult = syncResult(success = 10),
                now = at("2026-12-04", 21, 0)
            )
        )
    }

    @Test
    fun `补刷成功但20点后基金仍T1_12-16起仍补快照`() {
        // 反转用例（旧名 `补刷成功但20点后基金仍T1_不补快照`）：
        // 用户 12-16 拍板「只要刷新有变动就写快照，不管基金净值是不是 T-1」
        // （现场：20:00:59 轮次 #17993731 成功 239 / 21 只基金 T-1 被拦，历史页停在旧数）。
        // 这一轮 20 个标的拿到价、没截断、没过半失败 → 快照照落（混合日期点，已接受的代价）。
        assertTrue(
            shouldWriteSnapshotAfterColdStartRefresh(
                ColdStartRefreshOutcome.Completed(
                    syncResult(success = 10, staleFunds = 2)
                ),
                now = at("2026-12-04", 21, 0)
            )
        )
    }

    @Test
    fun `补刷成功且20点前基金T1_仍补快照`() {
        // 20:00 前基金 T-1 属正常：白天临时点仍允许落，否则用户白天看不到当日点。
        assertTrue(
            shouldWriteSnapshotAfterColdStartRefresh(
                ColdStartRefreshOutcome.Completed(
                    syncResult(success = 10, staleFunds = 2)
                ),
                now = at("2026-12-04", 16, 0)
            )
        )
    }

    @Test
    fun `周末20点后基金T1_是正常状态_仍补快照`() {
        // 周末手里就是最近交易日的净值：不能因为 stale 把周末点判成「不完整」。
        assertTrue(
            shouldWriteSnapshotAfterColdStartRefresh(
                ColdStartRefreshOutcome.Completed(
                    syncResult(success = 10, staleFunds = 2)
                ),
                now = at("2026-11-28", 21, 0)
            )
        )
    }

    @Test
    fun `未触发补刷且上一轮截断_即便as-of今天也不落点`() {
        assertEquals(
            ColdStartSnapshotRoute.SKIP,
            coldStartSnapshotRoute(
                outcome = ColdStartRefreshOutcome.NotAttempted,
                assets = listOf(asset(lastSyncTime = 1L)),
                closeSnapshotExistsToday = false,
                now = evening,
                quoteAsOfDates = todayAsOf,
                lastFullSyncResult = syncResult(success = 10, truncated = true)
            )
        )
    }

    // ---------- M3：lastSyncTime 推进判据 ----------

    private fun syncResult(
        success: Int = 0,
        failed: Int = 0,
        truncated: Boolean = false,
        staleFunds: Int = 0
    ) = SyncResult(
        successCount = success,
        failedCount = failed,
        truncatedByTimeLimit = truncated,
        skippedByReason = if (staleFunds > 0) mapOf(SKIP_REASON_FUND_NAV_STALE to staleFunds) else emptyMap()
    )

    private fun at(date: String, hour: Int, minute: Int): LocalDateTime =
        LocalDate.parse(date).atTime(hour, minute)

    @Test
    fun `20点后基金仍为T1且股票有成功_不推进时间戳`() {
        // 真机场景：21:33 打开，股票全成功、基金净值还是隔夜；推进时间戳会把 2 小时内的重试压掉
        assertFalse(
            shouldAdvanceLastSyncTimeAfterColdStart(
                syncResult(success = 10, staleFunds = 2),
                at("2026-12-04", 21, 33)
            )
        )
    }

    @Test
    fun `20点前基金为T1属正常_正常推进`() {
        // 白天基金本来就是 T-1；若据此拒绝推进，用户每次打开都会重复全量
        assertTrue(
            shouldAdvanceLastSyncTimeAfterColdStart(
                syncResult(success = 10, staleFunds = 2),
                at("2026-12-04", 19, 59)
            )
        )
    }

    @Test
    fun `20点后基金全部拿到当日净值_推进`() {
        assertTrue(
            shouldAdvanceLastSyncTimeAfterColdStart(
                syncResult(success = 10, staleFunds = 0),
                at("2026-12-04", 21, 33)
            )
        )
    }

    @Test
    fun `本轮被截断_不推进`() {
        assertFalse(
            shouldAdvanceLastSyncTimeAfterColdStart(
                syncResult(success = 10, truncated = true),
                at("2026-12-04", 21, 33)
            )
        )
    }

    @Test
    fun `全失败_不推进`() {
        assertFalse(
            shouldAdvanceLastSyncTimeAfterColdStart(
                syncResult(success = 0, failed = 10),
                at("2026-12-04", 21, 33)
            )
        )
    }

    // ---------- 体检第 1 条：本条曾漏掉交易日守卫（三份副本里唯一漏的那一份） ----------

    @Test
    fun `周末21点基金T1_是正常状态_允许推进时间戳`() {
        // 2026-11-28 是周六。周末场外基金本就是 T-1（没有当日净值可等），
        // 此时拒绝推进 lastSyncTimeMillis 会让下一个进程启动在 2 小时内又跑一轮全量，
        // 与 shouldRefreshOnColdStart 的 `:96-97` 自述取舍正好相反。
        // 守卫加回前的实现会在这里返回 false（红）。
        assertTrue(
            shouldAdvanceLastSyncTimeAfterColdStart(
                syncResult(success = 10, staleFunds = 2),
                at("2026-11-28", 21, 0)
            )
        )
    }

    @Test
    fun `交易日21点基金T1_拒绝推进时间戳`() {
        // 交易日 21:00 已过 20:00 净值公布时点，基金仍是 T-1 说明这一轮没拿到当日净值，
        // 必须保留重试机会（不推进 = 下次冷启动再补一轮）。加守卫不得把这条放宽。
        assertFalse(
            shouldAdvanceLastSyncTimeAfterColdStart(
                syncResult(success = 10, staleFunds = 2),
                at("2026-12-04", 21, 0)
            )
        )
    }

    @Test
    fun `周日21点基金T1_同样允许推进`() {
        // 2026-12-06 是周日：与周六同一口径，别只对周六特判。
        assertTrue(
            shouldAdvanceLastSyncTimeAfterColdStart(
                syncResult(success = 10, staleFunds = 2),
                at("2026-12-06", 21, 0)
            )
        )
    }

    @Test
    fun `国庆21点基金T1_法定假日同样允许推进`() {
        // 2026-10-01 国庆（TradingCalendar 内置休市表）：长假里基金净值停在节前属正常。
        assertTrue(
            shouldAdvanceLastSyncTimeAfterColdStart(
                syncResult(success = 10, staleFunds = 2),
                at("2026-10-01", 21, 0)
            )
        )
    }

    // ---------- 与快照判据「刻意不同义」的三处（不要合并） ----------
    //
    // QA 实测：把 shouldAdvanceLastSyncTimeAfterColdStart 整体改成
    // `return isSyncResultCompleteForSnapshot(result, now)`，sync 包 236 例**全绿、0 红**。
    // 也就是说「不合并」这个决定此前没有任何测试保护 —— 任何人按「消除重复」的直觉合并，
    // 都会静默改掉行为且无红灯。下面三例就是那个缺口的钉子：
    //   ① 失败率过半：advance=true 而 complete=false（合并会让 1 成 3 败永不推进时间戳
    //      → 变成「每次开 App 都全量」）；
    //   ② 全 0 空轮：advance=false 而 complete=true（合并会让空轮也推进时间戳
    //      → 当晚不再重试）；
    //   ③ 20:00 后基金 T-1：advance=false 而 complete=true（12-16 起快照侧放行、节流器仍拦；
    //      合并会让「21:33 补到隔夜净值」那一轮推进时间戳，把 2 小时内的重试压掉）。
    // 三处方向各不相同，所以「哪个更宽松」这种直觉在这里不成立，只能逐条钉住。

    @Test
    fun `失败率过半_推进时间戳但不算完整快照_两函数刻意不同义`() {
        // 1 成 3 败、交易日 21:30（已过 20:00 净值发布时点、无基金 stale）：
        // 拿到 1 份有效价，2 小时节流该推进；但不足一半，落快照会固化假尖峰。
        val oneOfFour = syncResult(success = 1, failed = 3)
        val tradingEvening = at("2026-12-04", 21, 30)

        assertTrue(
            "1 成 3 败必须推进时间戳：否则每次开 App 都全量",
            shouldAdvanceLastSyncTimeAfterColdStart(oneOfFour, tradingEvening)
        )
        assertFalse(
            "1 成 3 败不能落快照：少数新价 + 多数旧价会固化假尖峰",
            isSyncResultCompleteForSnapshot(oneOfFour, tradingEvening)
        )
    }

    @Test
    fun `全0空轮_不推进时间戳但算完整快照_两函数刻意不同义`() {
        // success=0 / failed=0 / skipped=0（全退市组合的极端，或资产被偏好全过滤）：
        // 一份价都没拿到 → 时间戳不能推进，否则空轮也把 2 小时节流推掉、当晚不再重试；
        // 但快照侧按既有「无害覆盖」语义放行（本来就是同一批价）。
        val emptyRound = syncResult(success = 0, failed = 0)
        val tradingEvening = at("2026-12-04", 21, 30)

        assertFalse(
            "全 0 空轮不得推进时间戳：空轮推掉 2 小时节流会让当晚不再重试",
            shouldAdvanceLastSyncTimeAfterColdStart(emptyRound, tradingEvening)
        )
        assertTrue(
            "全 0 空轮按既有口径仍可覆盖快照（无害覆盖）",
            isSyncResultCompleteForSnapshot(emptyRound, tradingEvening)
        )
    }

    @Test
    fun `20点后基金T1_不推进时间戳但照落快照_两函数刻意不同义`() {
        // 12-16 用户拍板后新增的第三处分叉：交易日 21:30、股票有成功但还有 2 只基金停在 T-1。
        // - 快照侧：照落（刷新有变动就落点，混合日期点是她接受的代价）；
        // - 节流器侧：不推进时间戳（当日净值还没抓到 → 留着重试机会，否则 2 小时内
        //   再打开 App 就被压掉，今晚的净值永远补不进来）。
        // 合并两函数会让 21:33 那轮补刷推进时间戳，把这个重试窗口关掉。
        val staleEvening = syncResult(success = 10, staleFunds = 2)
        val tradingEvening = at("2026-12-04", 21, 33)

        assertTrue(
            "12-16 起 20:00 后基金 T-1 仍要落快照",
            isSyncResultCompleteForSnapshot(staleEvening, tradingEvening)
        )
        assertFalse(
            "基金还停在 T-1 就不能推进 2 小时节流器：今晚还要再抓一次当日净值",
            shouldAdvanceLastSyncTimeAfterColdStart(staleEvening, tradingEvening)
        )
    }

    // ---------- M1：补刷成功时覆盖 15:10 兜底点 ----------

    private fun asset(
        type: AssetType = AssetType.STOCK,
        symbol: String = "sh600519",
        lastSyncTime: Long = 0L
    ) = Asset(
        name = "标的-${type.name}",
        type = type,
        symbol = symbol,
        account = "默认",
        balance = 100.0,
        lastSyncTime = lastSyncTime
    )

    private val evening = at("2026-12-04", 21, 0)
    private val todayAsOf = mapOf("sh600519" to "2026-12-04")

    @Test
    fun `补刷成功且今天已有15点后的点_仍走同步结果落点以覆盖它`() {
        // M1 的核心回归：15:10 兜底点可能混着前一日净值，晚间补刷成功必须能覆盖
        assertEquals(
            ColdStartSnapshotRoute.SYNC_RESULT,
            coldStartSnapshotRoute(
                outcome = completed(success = 5),
                assets = listOf(asset(lastSyncTime = 1L)),
                closeSnapshotExistsToday = true,
                now = evening,
                quoteAsOfDates = todayAsOf
            )
        )
    }

    @Test
    fun `补刷成功但as-of仍是昨天_不落点`() {
        assertEquals(
            ColdStartSnapshotRoute.SKIP,
            coldStartSnapshotRoute(
                outcome = completed(success = 5),
                assets = listOf(asset(lastSyncTime = 1L)),
                closeSnapshotExistsToday = false,
                now = evening,
                quoteAsOfDates = mapOf("sh600519" to "2026-12-03")
            )
        )
    }

    @Test
    fun `补刷被截断_即便已有收盘点也不落点`() {
        assertEquals(
            ColdStartSnapshotRoute.SKIP,
            coldStartSnapshotRoute(
                outcome = completed(success = 10, truncated = true),
                assets = listOf(asset(lastSyncTime = 1L)),
                closeSnapshotExistsToday = true,
                now = evening,
                quoteAsOfDates = todayAsOf
            )
        )
    }

    @Test
    fun `未触发补刷且今天已有收盘点_沿用旧口径跳过`() {
        assertEquals(
            ColdStartSnapshotRoute.SKIP,
            coldStartSnapshotRoute(
                outcome = ColdStartRefreshOutcome.NotAttempted,
                assets = listOf(asset(lastSyncTime = 1L)),
                closeSnapshotExistsToday = true,
                now = evening,
                quoteAsOfDates = todayAsOf
            )
        )
    }

    @Test
    fun `未触发补刷且无收盘点_也不再拿库内旧价落点`() {
        // 2026-12-22 真机：15:46 冷启动未触发补刷（距 13:50 同步不到 2h），
        // 旧 LEGACY 分支把库内 13:50 午间价写成当天收盘点，直到 15:47 手动刷新才纠正。
        // 落点必须来自刚刚完成的这次刷新；未补刷没有本轮新价 → 一律不写。
        assertEquals(
            ColdStartSnapshotRoute.SKIP,
            coldStartSnapshotRoute(
                outcome = ColdStartRefreshOutcome.NotAttempted,
                assets = listOf(asset(lastSyncTime = 1L)),
                closeSnapshotExistsToday = false,
                now = evening,
                quoteAsOfDates = todayAsOf
            )
        )
    }

    @Test
    fun `15点46冷启动未触发补刷_不得用13点50午间缓存价覆盖当天快照`() {
        // 复现真机日志：15:46:15 NotAttempted，as-of 仍是今天（股票 quoteDate 只到日），
        // 旧逻辑会判 shouldCreateColdStartSnapshot=true 并写快照。
        val at1546 = at("2026-12-22", 15, 46)
        assertEquals(
            ColdStartSnapshotRoute.SKIP,
            coldStartSnapshotRoute(
                outcome = ColdStartRefreshOutcome.NotAttempted,
                assets = listOf(asset(lastSyncTime = 1_795_198_000_000L)),
                closeSnapshotExistsToday = false,
                now = at1546,
                quoteAsOfDates = mapOf("sh600519" to "2026-12-22"),
                lastFullSyncResult = syncResult(success = 167)
            )
        )
    }

    @Test
    fun `补刷取消_不落点`() {
        assertEquals(
            ColdStartSnapshotRoute.SKIP,
            coldStartSnapshotRoute(
                outcome = ColdStartRefreshOutcome.Cancelled,
                assets = listOf(asset(lastSyncTime = 1L)),
                closeSnapshotExistsToday = false,
                now = evening,
                quoteAsOfDates = todayAsOf
            )
        )
    }

    @Test
    fun `14点补刷成功也落点_按用户口径价格变动就存`() {
        // 2026-12-22 口径反转（原用例名 `15点前补刷成功也不落点`）：14:00 打开 App
        // 冷启动补刷已经把价更新进库，历史页却仍显示「今日快照未保存」——闸门挡住了。
        // 现在 15:00 前也落点，落的是盘中点（timestamp < 15:00，不算收盘点）。
        assertEquals(
            ColdStartSnapshotRoute.SYNC_RESULT,
            coldStartSnapshotRoute(
                outcome = completed(success = 5),
                assets = listOf(asset(lastSyncTime = 1L)),
                closeSnapshotExistsToday = false,
                now = at("2026-12-04", 14, 0),
                quoteAsOfDates = todayAsOf
            )
        )
    }

    @Test
    fun `14点补刷成功但as_of还是昨天_仍落点`() {
        // 15:00 前不再要求「as-of 达到收盘口径」：那条在盘中必然否决，等于把 15:00
        // 闸门换个地方留住。安全前提是 timestamp < 15:00 → 不算收盘点，收盘刷新仍会覆盖。
        assertEquals(
            ColdStartSnapshotRoute.SYNC_RESULT,
            coldStartSnapshotRoute(
                outcome = completed(success = 5),
                assets = listOf(asset(lastSyncTime = 1L)),
                closeSnapshotExistsToday = false,
                now = at("2026-12-04", 14, 0),
                quoteAsOfDates = mapOf("sh600519" to "2026-12-03")
            )
        )
    }

    @Test
    fun `14点补刷零成功_不重写当日快照`() {
        // 纯缓存命中 / 全跳过：库里价格一个都没变，同值覆盖没有信息增量。
        assertEquals(
            ColdStartSnapshotRoute.SKIP,
            coldStartSnapshotRoute(
                outcome = completed(success = 0, skipped = 3),
                assets = listOf(asset(lastSyncTime = 1L)),
                closeSnapshotExistsToday = false,
                now = at("2026-12-04", 14, 0),
                quoteAsOfDates = todayAsOf
            )
        )
    }

    @Test
    fun `14点补刷成功但空组合_不落点`() {
        // 没有可计入的持仓：createSnapshot 会返回 null，入口干脆不进去。
        assertEquals(
            ColdStartSnapshotRoute.SKIP,
            coldStartSnapshotRoute(
                outcome = completed(success = 2),
                assets = listOf(asset(type = AssetType.CRYPTO).copy(balance = -1.0)),
                closeSnapshotExistsToday = false,
                now = at("2026-12-04", 14, 0),
                quoteAsOfDates = todayAsOf
            )
        )
    }

    @Test
    fun `纯存款组合零成功_不重复写`() {
        // 原用例名 `纯存款组合补刷成功_仍按同步结果落点`（`success = 0`）：
        // 存款没有行情价，「补刷成功」其实是零更新。12-22 起不写；纯存款组合的当日点
        // 仍由 21:40 兜底 Worker（直接 createSnapshot）与保底点负责，不会缺点。
        assertEquals(
            ColdStartSnapshotRoute.SKIP,
            coldStartSnapshotRoute(
                outcome = completed(success = 0),
                assets = listOf(asset(type = AssetType.BANK_DEPOSIT)),
                closeSnapshotExistsToday = false,
                now = evening
            )
        )
    }

    // ---------- 昨晚收盘补偿未完成 → 次日冷启动强制补昨日净值 ----------

    /**
     * 场景：21:30 补偿被 Doze 整段压掉，15 分钟重试链同样被压，当晚用户没再打开 App。
     * 次日打开时 2 小时阈值可能因昨晚推进过 lastSyncTime 而判「新鲜」，
     * 但 shouldAttemptCloseRefresh 是同日口径——昨晚的补偿跨天后**再也不会发生**。
     * 此时冷启动必须无视阈值强制补一轮。
     */

    /**
     * 「≥2 轮尝试且未成功」的残留状态：AttemptDate=昨晚，AttemptCount>=MAX，
     * 成功时间戳停在更早。
     * 措辞说明（与 shouldForceRefreshForYesterday 的 KDoc 同步）：MAX=2、一夜最多 3 轮，
     * count=MAX 既可能是「重试链按上限放弃」，也可能是「第 3 轮被 Doze 压掉」——
     * 本用例钉的是「达上限未成功就触发」，不承诺成因可区分。
     */
    private fun maxedOutYesterdayAttempt(lastCloseRefreshMillis: Long): Triple<String?, Int, Long> =
        Triple("2026-12-24", MAX_CLOSE_REFRESH_RETRIES, lastCloseRefreshMillis)

    @Test
    fun `昨日交易日补偿达上限未成功_次日任意时间打开返回强制补`() {
        // 2026-12-24（周四，交易日）补偿达上限且未成功，次日（12-25 周五）
        // 凌晨/早上/晚上打开都触发
        val (attemptDate, count, lastClose) =
            maxedOutYesterdayAttempt(shanghaiMillis("2026-12-23", 21, 35))
        for (now in listOf(
            at("2026-12-25", 2, 0),   // 凌晨：2 小时阈值放宽档（hour>=20）不满足，强制分支兜住
            at("2026-12-25", 8, 30),  // 早高峰
            at("2026-12-25", 21, 40)  // 当天晚上仍未打开过 App
        )) {
            assertTrue(
                "now=$now 应触发强制补",
                shouldForceRefreshForYesterday(now, attemptDate, count, lastClose)
            )
        }
    }

    @Test
    fun `强制标记_无视2小时阈值返回补`() {
        // 只豁免「要不要刷新」：昨晚 23:00 推进过 lastSyncTime，次日 8 点（距上次 9 小时
        // 不到阈值内更典型的是 30 分钟）打开，原判定 false，带强制标记必须 true
        val nowMillis = shanghaiMillis("2026-12-25", 8, 0)
        val lastSync = nowMillis - 30 * 60_000L
        assertFalse(
            shouldRefreshOnColdStart(lastSync, nowMillis, threshold)
        )
        assertTrue(
            shouldRefreshOnColdStart(
                lastSync, nowMillis, threshold,
                forceForYesterdayCloseCatchUp = true
            )
        )
    }

    @Test
    fun `昨日补偿成功完成_不触发强制补`() {
        // 成功时 applySyncRoundFinish(Completed) 清空 attempt 日期/计数并写成功时间戳
        val successAt = shanghaiMillis("2026-12-24", 21, 35)
        assertFalse(
            shouldForceRefreshForYesterday(
                at("2026-12-25", 8, 30), attemptDate = null, attemptCount = 0,
                lastCloseRefreshTimeMillis = successAt
            )
        )
        // 防御分支：attempt 残留未清（异常/旧版本数据）但成功时间戳已落在昨天 15:00 后
        // → 仍视为已完成，不强制
        assertFalse(
            shouldForceRefreshForYesterday(
                at("2026-12-25", 8, 30), attemptDate = "2026-12-24",
                attemptCount = MAX_CLOSE_REFRESH_RETRIES, lastCloseRefreshTimeMillis = successAt
            )
        )
    }

    @Test
    fun `昨日非交易日_不触发强制补`() {
        // 12-26 是周六：非交易日本来就没有 21:30 补偿，没有「未完成的补偿」可言。
        // 周日（12-27）打开时昨天的缺口已由周六的触发覆盖过（判自然日的昨天）。
        assertFalse(
            shouldForceRefreshForYesterday(
                at("2026-12-27", 9, 0), attemptDate = "2026-12-26",
                attemptCount = 3, lastCloseRefreshTimeMillis = 0L
            )
        )
    }

    @Test
    fun `尝试日期是今天_不触发_当晚重试链还在跑别抢跑`() {
        // AttemptDate==今天：今晚 21:30/15 分钟重试还在跑，冷启动强制补会与 Worker
        // 的补偿轮并发打全量（514 风险）
        assertFalse(
            shouldForceRefreshForYesterday(
                at("2026-12-25", 22, 0), attemptDate = "2026-12-25",
                attemptCount = MAX_CLOSE_REFRESH_RETRIES, lastCloseRefreshTimeMillis = 0L
            )
        )
    }

    @Test
    fun `昨晚只尝试一次_按口径不触发_口径局限钉住`() {
        // 口径是「≥2 轮尝试且未成功」（AttemptCount >= MAX=2）：count=1 落在口径外。
        // 无法区分「源限流按上限放弃」与「第一次就被 Doze 压掉」，取保守侧不强制
        // （避免把正常失败升级成次日强制全量）。这是有意的口径局限，
        // KDoc 有写；若要覆盖，需要新增显式「补偿完成日」字段。
        assertFalse(
            shouldForceRefreshForYesterday(
                at("2026-12-25", 8, 30), attemptDate = "2026-12-24",
                attemptCount = 1, lastCloseRefreshTimeMillis = 0L
            )
        )
    }
}
