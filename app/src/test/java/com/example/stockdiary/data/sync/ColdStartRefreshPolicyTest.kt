package com.example.stockdiary.data.sync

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
}
