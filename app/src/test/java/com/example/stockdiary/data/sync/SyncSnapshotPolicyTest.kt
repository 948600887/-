package com.example.stockdiary.data.sync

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

    // ---------- 收盘闸门：15:00 前不落当日快照 ----------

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
    fun `午休轮次即便同步成功也不该落点`() {
        // 闸门判定与同步结果无关：11:40 这轮哪怕「成功 5 只、无失败」，
        // 也不允许覆盖当日快照（否则午间价伪装成收盘价）。
        val lunch = LocalDateTime.of(2026, 11, 30, 11, 40)
        assertFalse(isSnapshotGateOpen(lunch))
        assertTrue(shouldSaveSnapshotAfterSync(result(success = 5, failed = 0)))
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
}
