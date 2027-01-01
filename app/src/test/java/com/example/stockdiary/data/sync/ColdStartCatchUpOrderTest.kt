package com.example.stockdiary.data.sync

import com.example.stockdiary.common.nowShanghai
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「补快照必须先判完整性、判定不过就一次都不写库」——设计稿 §1.3.1 承诺的那条测试。
 *
 * ## 它守的是什么
 *
 * 价格是**逐条增量落库**的。冷启动补刷被取消 / 截断 / 部分失败时，库内是
 * 「部分新价 + 部分旧价」的混合状态；此时若落点，会把混合价固化成当日净值，
 * 而且写入后 `timestamp ≥ 15:00` 会被当成收盘点、挡住后续修正——历史曲线从此
 * 永久留下一个假点（用户实测差 ¥382 的那类事故）。
 *
 * ## 为什么现在才测
 *
 * 8b 之前，这条约束只是 `fillMissingSnapshots` 开头的 `if (!shouldWrite...) { log; return }`：
 * 判定和写库在同一条 140 行的直线代码里，删掉那个 `if` 或挪到写库之后，
 * **编译过、单测全绿**。抽成 [ColdStartSnapshotWriteGate] 之后，「写」变成了
 * 一个只在判定通过时才会被调用的参数，于是顺序与否决都成了可执行断言。
 *
 * 判据函数 [shouldWriteSnapshotAfterColdStartRefresh] 本身早已有单测
 * （`ColdStartRefreshPolicyTest`），这里测的是**它的调用时机与后果**，不是判据内容。
 */
class ColdStartCatchUpOrderTest {

    private val now = nowShanghai()

    @Test
    fun `先判完整性再落点`() = runTest {
        val calls = mutableListOf<String>()
        // judge 只做记录，然后**委派给真实判据**：这样测的是真实判据发生在写库之前，
        // 而不是"我另写了一个假的判断"。
        val gate = ColdStartSnapshotWriteGate(
            judge = { outcome, lastResult, at ->
                calls += "judge"
                shouldWriteSnapshotAfterColdStartRefresh(outcome, lastResult, at)
            }
        )

        val applied = gate.run(
            outcome = ColdStartRefreshOutcome.NotAttempted,
            lastFullSyncResult = null,
            now = now,
            write = { calls += "write" }
        )

        assertTrue("NotAttempted + 无上一轮全量结果 → 判据允许落点", applied)
        assertEquals(
            "必须先判完整性、再写库；顺序反了就是把混合价固化进当日净值",
            listOf("judge", "write"),
            calls
        )
    }

    @Test
    fun `完整性判定不过时写库调用数为零`() = runTest {
        var writes = 0
        val gate = ColdStartSnapshotWriteGate()

        val applied = gate.run(
            // 取消是「库内一定是混合价」的最典型情形（onStop 掐断增量落库）
            outcome = ColdStartRefreshOutcome.Cancelled,
            lastFullSyncResult = null,
            now = now,
            write = { writes++ }
        )

        assertFalse("取消一律不落点", applied)
        assertEquals(
            "判定不过时写库必须**一次都没发生**——这是这条链唯一的硬约束，" +
                "漏一次就是历史曲线上的一个假点",
            0,
            writes
        )
    }

    @Test
    fun `补刷异常时写库调用数为零`() = runTest {
        var writes = 0
        val gate = ColdStartSnapshotWriteGate()

        val applied = gate.run(
            outcome = ColdStartRefreshOutcome.Failed,
            lastFullSyncResult = null,
            now = now,
            write = { writes++ }
        )

        assertFalse("异常同样不落点", applied)
        assertEquals("异常时写库必须零次", 0, writes)
    }

    @Test
    fun `判定通过时写库恰好一次`() = runTest {
        var writes = 0
        val gate = ColdStartSnapshotWriteGate()

        val applied = gate.run(
            outcome = ColdStartRefreshOutcome.NotAttempted,
            lastFullSyncResult = null,
            now = now,
            write = { writes++ }
        )

        assertTrue(applied)
        assertEquals(
            "通过时恰好写一次：多写一次会覆盖掉用户手动修正的今日快照",
            1,
            writes
        )
    }
}
