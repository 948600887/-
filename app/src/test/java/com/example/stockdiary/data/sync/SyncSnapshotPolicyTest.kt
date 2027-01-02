package com.example.stockdiary.data.sync

import com.example.stockdiary.data.price.SKIP_REASON_FUND_NAV_STALE
import com.example.stockdiary.data.price.SnapshotSkipReason
import com.example.stockdiary.data.price.SyncResult
import com.example.stockdiary.data.price.isSyncResultCompleteForSnapshot
import com.example.stockdiary.data.price.snapshotSkipReason
import com.example.stockdiary.data.repository.AssetRepository
import com.example.stockdiary.database.AssetSnapshot
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime

/**
 * [shouldSaveSnapshotAfterSync] 纯判定回归。
 *
 * 这条门槛决定「全量手动刷新成功后到底覆不覆盖当日快照」，是边界型判断，
 * 且直接关系到历史净值曲线会不会被「部分新价 + 部分旧价」污染：
 * - 截断（truncatedByTimeLimit）绝不能存——那一轮只同步了一部分标的；
 * - 整轮全失败没什么可存；
 * - 有成功 / 无失败才存；全 0（全退市组合的极端）无害覆盖也放行。
 *
 * 纯函数不碰 Context / 数据库 / 时钟，直接 JVM 单测钉死每条边界。
 */
class SyncSnapshotPolicyTest {

    private fun result(success: Int, failed: Int, truncated: Boolean = false) =
        SyncResult(successCount = success, failedCount = failed, truncatedByTimeLimit = truncated)

    private fun resultWithSkips(
        success: Int,
        failed: Int,
        skipped: Map<String, Int>,
        truncated: Boolean = false
    ) = SyncResult(
        successCount = success,
        failedCount = failed,
        truncatedByTimeLimit = truncated,
        skippedByReason = skipped
    )

    @Test
    fun `截断不存_优先级最高`() {
        // 即便有成功、无失败，只要被时间预算截断就不存：那一轮只更新了一部分标的
        assertFalse(shouldSaveSnapshotAfterSync(result(success = 5, failed = 0, truncated = true)))
    }

    @Test
    fun `截断且全0也不存`() {
        // 截断 + 全 0（极端）：仍然不存，截断一票否决
        assertFalse(shouldSaveSnapshotAfterSync(result(success = 0, failed = 0, truncated = true)))
    }

    @Test
    fun `整轮全失败不存`() {
        // successCount=0 且 failedCount>0：没什么可存
        assertFalse(shouldSaveSnapshotAfterSync(result(success = 0, failed = 3)))
    }

    @Test
    fun `有成功即存_即便伴随失败`() {
        // 有标的更新成功，值得固化成当日快照
        assertTrue(shouldSaveSnapshotAfterSync(result(success = 5, failed = 2)))
    }

    @Test
    fun `大面积失败时即便有少数成功也不落点`() {
        // 真实场景：300 只里只成功 3 只（网络抖动/源熔断）。把「3 个新价 + 27 个旧价」
        // 固化成当日净值，会让净值曲线出现一个用户无法解释的假尖峰/凹陷，
        // 而他只会以为当天真的这样，无从发现是同步失败。
        assertFalse(shouldSaveSnapshotAfterSync(result(success = 3, failed = 27)))
    }

    @Test
    fun `成功过半仍落点_门槛看比例不看绝对数`() {
        // 小组合 3 成 2 败（60%）信息量够用，不该被拦
        assertTrue(shouldSaveSnapshotAfterSync(result(success = 3, failed = 2)))
    }

    @Test
    fun `无失败即存_含部分成功`() {
        // failedCount=0（有成功、无失败）
        assertTrue(shouldSaveSnapshotAfterSync(result(success = 5, failed = 0)))
    }

    @Test
    fun `全0极端也存_无害覆盖`() {
        // successCount=0 且 failedCount=0（skipped 也为空）：全退市组合一个都没同步、
        // 但也没失败，覆盖一次同日快照无害（本来就是同一批价）——与后台 Worker 门槛一致。
        // 阶段 0 新增「全跳过不存」时特意只拦 skipped>0，本用例必须继续通过。
        assertTrue(shouldSaveSnapshotAfterSync(result(success = 0, failed = 0)))
    }

    // ---------- 阶段 0：全跳过（success=0 && skipped>0）不得固化当日快照 ----------

    @Test
    fun `全跳过不存快照_币安熔断130加退市1`() {
        // 本轮一个价格都没更新，覆盖快照只是把旧价再固化一次、还会让人以为今天刷新过
        assertFalse(shouldSaveSnapshotAfterSync(resultWithSkips(0, 0, mapOf("币安熔断" to 130, "退市" to 1))))
    }

    @Test
    fun `全跳过的判定只看skipped总量_单一原因也拦`() {
        assertFalse(shouldSaveSnapshotAfterSync(resultWithSkips(0, 0, mapOf("停牌" to 1))))
    }

    @Test
    fun `截断且全跳过也不存_截断优先级最高`() {
        assertFalse(shouldSaveSnapshotAfterSync(resultWithSkips(0, 0, mapOf("退市" to 2), truncated = true)))
    }

    @Test
    fun `有成功且伴随跳过仍存_跳过不连坐成功标的`() {
        assertTrue(shouldSaveSnapshotAfterSync(resultWithSkips(5, 0, mapOf("币安熔断" to 130))))
        assertTrue(shouldSaveSnapshotAfterSync(resultWithSkips(5, 2, mapOf("退市" to 1))))
    }

    @Test
    fun `全失败且带跳过不存`() {
        assertFalse(shouldSaveSnapshotAfterSync(resultWithSkips(0, 3, mapOf("停牌" to 1))))
    }

    // ---------- 失败率过半分支：WARN 的触发依赖这里的分支归因 ----------

    @Test
    fun `失败率过半归因为FAILURE_RATE_只有它补WARN`() {
        // 3 成 27 败：落点是这个分支，日志必须能说清「成功/失败/跳过各多少」
        assertEquals(SnapshotSkipReason.FAILURE_RATE, snapshotSkipReason(result(success = 3, failed = 27)))
    }

    @Test
    fun `全跳过与截断各自归因_不抢失败率的WARN`() {
        assertEquals(
            SnapshotSkipReason.NO_EFFECTIVE_UPDATE,
            snapshotSkipReason(resultWithSkips(0, 3, mapOf("停牌" to 1)))
        )
        assertEquals(
            SnapshotSkipReason.TRUNCATED,
            snapshotSkipReason(resultWithSkips(3, 27, mapOf("退市" to 1), truncated = true))
        )
        assertEquals(SnapshotSkipReason.NONE, snapshotSkipReason(result(success = 3, failed = 2)))
    }

    // ---------- 收盘闸门函数：12-18 起只服务冷启动 / 15:10 兜底，刷新入口已不看它 ----------

    @Test
    fun `14点59快照闸门关闭_15点整打开`() {
        assertFalse(isSnapshotGateOpen(LocalDateTime.of(2026, 11, 30, 14, 59)))
        assertTrue(isSnapshotGateOpen(LocalDateTime.of(2026, 11, 30, 15, 0)))
        assertTrue(isSnapshotGateOpen(LocalDateTime.of(2026, 11, 30, 21, 30)))
    }

    @Test
    fun `周末与节假日15点后闸门同样打开_15点前仍关闭`() {
        // 用户 2026-12-04 拍板覆盖旧口径：周末进入/刷新与工作日同一保存规则。
        assertTrue(isSnapshotGateOpen(LocalDateTime.of(2026, 12, 5, 21, 30))) // 周六
        assertTrue(isSnapshotGateOpen(LocalDateTime.of(2026, 12, 6, 15, 10))) // 周日
        assertTrue(isSnapshotGateOpen(LocalDateTime.of(2026, 10, 1, 21, 30))) // 国庆
        assertTrue(isSnapshotGateOpen(LocalDateTime.of(2025, 1, 26, 21, 30))) // 调休上班的周日
        assertFalse(isSnapshotGateOpen(LocalDateTime.of(2026, 12, 5, 14, 59))) // 周六15点前仍不落
        assertTrue(isSnapshotGateOpen(LocalDateTime.of(2026, 10, 8, 15, 0))) // 节后首日
    }

    @Test
    fun `午休轮次_闸门函数仍关闭_但刷新入口已不看它_同步成功照落点`() {
        // 12-18 前：午休 11:40 这轮哪怕「成功 5 只、无失败」也不准覆盖当日快照。
        // 12-18 起刷新入口拆掉闸门：isSnapshotGateOpen(午休) 仍 false（冷启动 / 兜底用），
        // 但 saveTodaySnapshotIfEligible 不再看它 → 落盘入口判 true。
        val lunch = LocalDateTime.of(2026, 11, 30, 11, 40)
        assertFalse(isSnapshotGateOpen(lunch))
        assertTrue(shouldSaveSnapshotAfterSync(result(success = 5, failed = 0)))
        assertTrue(entryVerdict(result(success = 5, failed = 0), lunch))
    }

    @Test
    fun `12-18_上午10点刷新照落点_完整性门槛仍拦`() {
        // 同一天 10:00 走刷新入口（A 链路）：不再因 15:00 闸门跳过；
        // 但截断 / 失败率过半 / 全跳过三条完整性门槛照旧拦（本轮数据不可信）。
        val morning = LocalDateTime.of(2026, 11, 30, 10, 0)
        assertTrue(entryVerdict(result(success = 5, failed = 0), morning))
        assertFalse(entryVerdict(result(success = 2, failed = 0, truncated = true), morning))
        assertFalse(entryVerdict(result(success = 1, failed = 3), morning))
        assertFalse(entryVerdict(resultWithSkips(0, 0, mapOf("停牌" to 1)), morning))
    }

    @Test
    fun `表过期_刷新落点入口保守不写快照`() {
        // 2028-03-06 周一，表外年份：即便本轮 sync 有更新，也不落点（宁可不出点）
        val expiredEvening = LocalDateTime.of(2028, 3, 6, 21, 30)
        assertFalse(entryVerdict(result(success = 5, failed = 0), expiredEvening))
    }

    @Test
    fun `历史页手动保存提示_15点前一律出现_周末也一样`() {
        assertTrue(shouldWarnIntradaySnapshot(LocalDateTime.of(2026, 12, 3, 10, 12))) // 周四盘中
        assertTrue(shouldWarnIntradaySnapshot(LocalDateTime.of(2026, 12, 3, 9, 30)))
        assertFalse(shouldWarnIntradaySnapshot(LocalDateTime.of(2026, 12, 3, 15, 0)))
        assertTrue(shouldWarnIntradaySnapshot(LocalDateTime.of(2026, 12, 5, 10, 12))) // 周六：上一交易日价
        assertTrue(shouldWarnIntradaySnapshot(LocalDateTime.of(2026, 10, 1, 10, 12))) // 国庆
        assertFalse(shouldWarnIntradaySnapshot(LocalDateTime.of(2026, 12, 5, 15, 0))) // 周六15点后
    }

    // ---------- 体检第 1 条：完整性判据收口成唯一入口 ----------
    //
    // 改动前 `saveTodaySnapshotIfEligible` 自己重写了一遍「截断 / 失败率过半 / 20:00 后基金
    // 仍是 T-1」，谁也没调 `isSyncResultCompleteForSnapshot`。两份实现各自被自己的用例钉住，
    // 所以**改任一份都不会有测试红**——这正是三份副本能分叉出去的原因。
    //
    // 下面把「共享函数的判定」与「落盘入口的实际结果」逐条对齐：只要有人再把条件抄回去
    // 并改歪（少一条、加一条、偷偷加回基金时效），两组断言立刻不一致。

    /** 落盘入口的真实结果：仓库用 relaxed mock，前置闸门全部放行，只隔离完整性判据本身。 */
    private fun entryVerdict(result: SyncResult, now: LocalDateTime): Boolean {
        val repository = mockk<AssetRepository>(relaxed = true)
        coEvery { repository.replaceSnapshotForDate(any()) } returns AssetSnapshot(
            date = now.toLocalDate().toString(),
            totalAssets = 100.0,
            totalLiabilities = 0.0,
            netAssets = 100.0
        )
        return runBlocking {
            saveTodaySnapshotIfEligible(
                repository = repository,
                result = result,
                tag = "test",
                now = now
            )
        }
    }

    @Test
    fun `完整性判据三条件_共享函数与落盘入口逐条一致`() {
        // 周五 21:30：过 15:00 闸门、过 20:00 净值发布时点，只隔离完整性判据。
        val tradingEvening = LocalDateTime.of(2026, 12, 4, 21, 30)
        val cases = listOf(
            Triple(
                "截断轮",
                SyncResult(successCount = 10, failedCount = 0, truncatedByTimeLimit = true),
                false
            ),
            Triple(
                "失败率过半",
                SyncResult(successCount = 1, failedCount = 3),
                false
            ),
            Triple(
                "全跳过",
                SyncResult(successCount = 0, failedCount = 0, skippedByReason = mapOf("退市" to 1)),
                false
            ),
            // 12-16 反转：20:00 后基金仍是 T-1 曾经判 false（「不写混合日期点」），
            // 用户拍板的现场就是这条 —— 12-16 20:00:59 轮次 #17993731 成功 239 / 跳过 23
            // （21 只基金 T-1），旧判据把它拦在快照之外，历史页停在 20:00:45 的旧数。
            Triple(
                "20点后基金仍T-1_12-16起照落点",
                SyncResult(
                    successCount = 10,
                    failedCount = 0,
                    skippedByReason = mapOf(SKIP_REASON_FUND_NAV_STALE to 2)
                ),
                true
            ),
            Triple("完整轮", SyncResult(successCount = 10, failedCount = 0), true)
        )
        for ((label, r, expected) in cases) {
            assertEquals(
                "$label：共享判据本身",
                expected,
                isSyncResultCompleteForSnapshot(r, tradingEvening)
            )
            assertEquals(
                "$label：落盘入口必须与共享判据同结论（判据分叉会在这里露出来）",
                expected,
                entryVerdict(r, tradingEvening)
            )
        }
    }

    @Test
    fun `20点后基金T1_交易日与周末都放行_时间已不参与快照判定`() {
        // 12-16 起这条子判据退出快照链路：交易日 21:30 与周六 21:30 同一结果（都落点）。
        // 此前「交易日 false / 周末 true」的差别来自 isFundNavStaleForSnapshot 的
        // TradingCalendar.isTradingDay 守卫；现在两格都是 true，守卫只影响冷启动节流器。
        val staleEvening = SyncResult(
            successCount = 10,
            failedCount = 0,
            skippedByReason = mapOf(SKIP_REASON_FUND_NAV_STALE to 2)
        )
        val saturdayEvening = LocalDateTime.of(2026, 12, 5, 21, 30)
        val tradingEvening = LocalDateTime.of(2026, 12, 4, 21, 30)
        assertTrue(isSyncResultCompleteForSnapshot(staleEvening, saturdayEvening))
        assertTrue(entryVerdict(staleEvening, saturdayEvening))
        assertTrue(isSyncResultCompleteForSnapshot(staleEvening, tradingEvening))
        assertTrue(entryVerdict(staleEvening, tradingEvening))
    }

    @Test
    fun `20点前基金T1_两条路径照旧不受基金时效影响`() {
        // 20:00 前基金 T-1 是常态（当日净值本来就没出）。12-16 前这条钉的是
        // 「isFundNavStaleForSnapshot 的 hour 守卫别把白天的点也否决」；守卫仍在，
        // 但只喂冷启动节流器，快照侧已与它无关——两格仍都是 true。
        val tradingAfternoon = LocalDateTime.of(2026, 12, 4, 16, 0)
        val staleBeforePublish = SyncResult(
            successCount = 10,
            failedCount = 0,
            skippedByReason = mapOf(SKIP_REASON_FUND_NAV_STALE to 2)
        )
        assertTrue(isSyncResultCompleteForSnapshot(staleBeforePublish, tradingAfternoon))
        assertTrue(entryVerdict(staleBeforePublish, tradingAfternoon))
    }

    @Test
    fun `基金时效子判据单独可见_12-16起只供冷启动推进判据共用`() {
        // isFundNavStaleForSnapshot 是三份副本收口后的唯一定义：交易日 + 20:00 后 +
        // stale > 0 才算「不完整」，三个条件缺一不可。12-16 起快照链路退出，
        // 它只被 ColdStartRefreshPolicy.shouldAdvanceLastSyncTimeAfterColdStart 消费
        // （20:00 后基金还没拿到当日净值 → 不推进 2 小时节流器，今晚还要再试）。
        // 别因为「快照侧不用了」把它删掉，这三行边界就是它没死透的证据。
        val stale = SyncResult(
            successCount = 10,
            failedCount = 0,
            skippedByReason = mapOf(SKIP_REASON_FUND_NAV_STALE to 2)
        )
        assertTrue(isFundNavStaleForSnapshot(stale, LocalDateTime.of(2026, 12, 4, 20, 0)))
        assertFalse(isFundNavStaleForSnapshot(stale, LocalDateTime.of(2026, 12, 4, 19, 59)))
        assertFalse(isFundNavStaleForSnapshot(stale, LocalDateTime.of(2026, 12, 5, 21, 0))) // 周六
        assertFalse(
            isFundNavStaleForSnapshot(
                SyncResult(successCount = 10, failedCount = 0),
                LocalDateTime.of(2026, 12, 4, 21, 0)
            )
        )
    }
}
