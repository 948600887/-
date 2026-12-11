package com.example.stockdiary.data.sync

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 冷启动兜底链的四条契约 —— 从前它们**全部只写在注释里**。
 *
 * `ColdStartRefreshOrderTest` 能做的只有「源码里出现了 `finally` / `withContext(NonCancellable)`
 * 这些字面量」，证明不了「取消时真的进了 finally」「取消时真的不落点」。搬进普通类之后
 * refresh / fill 变成构造参数，四件事逐条可执行断言：
 *
 * ① 顺序：补刷在前、补快照在后；
 * ② 取消安全：`finally` + `NonCancellable`，取消也走完整性判定；
 * ③ 取消不落点：传给 fill 的 outcome 是 [ColdStartRefreshOutcome.Cancelled]，
 *    而完整性判定对 Cancelled 返回 false；
 * ④ 一次性闸门：只有取消才回滚（P2-4），正常完成 / 普通异常都不回滚。
 */
class ColdStartCatchUpChainTest {

    /**
     * 与生产同形的作用域：`SupervisorJob`（一个子协程失败不影响别的）＋ 测试调度器。
     *
     * 额外装一个吞掉异常的 handler：本类有两条用例故意让 refresh 抛异常，而链里**故意没有**
     * catch（那是项目铁律：取消原样重抛、普通异常不吞成日志）。在 JUnit 线程里不装 handler
     * 的话异常会打到 `Thread.uncaughtExceptionHandler`，把测试进程搞红——那不是被测行为。
     */
    private fun TestScope.chainScope(): CoroutineScope = CoroutineScope(
        SupervisorJob() +
            StandardTestDispatcher(testScheduler) +
            CoroutineExceptionHandler { _, _ -> }
    )

    // ---------- ① 顺序 + 恰好一次 ----------

    @Test
    fun `补刷先于补快照`() = runTest {
        val calls = mutableListOf<String>()
        val chain = ColdStartCatchUpChain(
            refresh = {
                calls += "refresh"
                ColdStartRefreshOutcome.NotAttempted
            },
            fill = { calls += "fill" }
        )
        val gate = ColdStartCatchUpGate()
        assertTrue("首次调用必须放行", gate.tryStart())

        chain.launch(chainScope(), gate)
        advanceUntilIdle()

        assertEquals(
            "补刷必须在前、补快照在后：反了就会用 19:10 那轮的隔夜净值落点，" +
                "补刷拿回当日净值后 closeSnapshotExistsToday 已是 true，当天永久固化旧值",
            listOf("refresh", "fill"),
            calls
        )
    }

    @Test
    fun `补快照每次补刷恰好一次`() = runTest {
        var fillCount = 0
        val chain = ColdStartCatchUpChain(
            refresh = { ColdStartRefreshOutcome.NotAttempted },
            fill = { fillCount++ }
        )
        val gate = ColdStartCatchUpGate()
        gate.tryStart()

        chain.launch(chainScope(), gate)
        advanceUntilIdle()

        assertEquals("fill 只允许被调用一次（两处都调会重演旧价落点后无法覆盖的竞态）", 1, fillCount)
    }

    // ---------- ② + ③ 取消：仍走判定，且不落点 ----------

    /**
     * 退后台会取消这整条链（`AssetSyncManager` 把手动同步的调用方 Job 登记进
     * `manualSyncJobs`，`MainActivity.onStop` 一并取消）。
     */
    @Test
    fun `补刷被取消时仍走完整性判定且不落点`() = runTest {
        var received: ColdStartRefreshOutcome? = null
        var fillCount = 0
        val chain = ColdStartCatchUpChain(
            refresh = { throw CancellationException("onStop 取消") },
            fill = { outcome ->
                fillCount++
                received = outcome
            }
        )
        val gate = ColdStartCatchUpGate()
        gate.tryStart()

        chain.launch(chainScope(), gate)
        advanceUntilIdle()

        assertEquals(
            "取消时 fill 仍必须被调用一次 —— 证明 finally 真的走了" +
                "（没有 finally 的话这一步完全不会发生）",
            1,
            fillCount
        )
        assertEquals(
            "取消时 outcome 必须保持默认值 Cancelled（refresh 没返回，不能被赋成别的）",
            ColdStartRefreshOutcome.Cancelled,
            received
        )
        assertFalse(
            "完整性判定必须拒绝 Cancelled：库内是「部分新价 + 部分旧价」，" +
                "写下去会把混合价固化成当日净值，且 timestamp ≥ 15:00 会挡住后续修正",
            shouldWriteSnapshotAfterColdStartRefresh(received!!)
        )
    }

    @Test
    fun `补刷普通异常时同样不落点`() = runTest {
        var received: ColdStartRefreshOutcome? = null
        var fillCount = 0
        val chain = ColdStartCatchUpChain(
            refresh = { throw IllegalStateException("网络层炸了") },
            fill = { outcome ->
                fillCount++
                received = outcome
            }
        )
        val gate = ColdStartCatchUpGate()
        gate.tryStart()

        val job = chain.launch(chainScope(), gate)
        advanceUntilIdle()

        assertTrue("Job 必须因异常而结束", job.isCompleted)
        assertEquals("异常路径同样要进 finally 走判定", 1, fillCount)
        assertEquals(
            "refresh 抛异常时 outcome 不赋值，保持 Cancelled（与抽取前逐字一致：异常不落点）",
            ColdStartRefreshOutcome.Cancelled,
            received
        )
        assertFalse(
            "异常同样不落点",
            shouldWriteSnapshotAfterColdStartRefresh(received!!)
        )
    }

    // ---------- ④ 一次性闸门（P2-4） ----------

    @Test
    fun `连续三次进入前台只放行一次`() {
        val gate = ColdStartCatchUpGate()
        assertTrue("首次必须放行", gate.tryStart())
        assertFalse("第二次必须被挡：每进程只补刷一次，避免前后台切换反复跑全量", gate.tryStart())
        assertFalse("第三次同理", gate.tryStart())
        assertTrue(gate.isStarted())
    }

    @Test
    fun `正常完成不回滚闸门`() {
        val gate = ColdStartCatchUpGate()
        gate.tryStart()
        gate.onJobCompleted(null)
        assertTrue("正常完成后守卫保持占用：同进程内仍只跑一次", gate.isStarted())
    }

    @Test
    fun `普通异常不回滚闸门`() {
        val gate = ColdStartCatchUpGate()
        gate.tryStart()
        gate.onJobCompleted(IllegalStateException("boom"))
        assertTrue(
            "普通异常也不回滚：否则一次网络异常会让 App 内每次前后台切换都重跑全量",
            gate.isStarted()
        )
    }

    @Test
    fun `被取消时回滚闸门并通知`() {
        var rollbacks = 0
        val gate = ColdStartCatchUpGate(onRollback = { rollbacks++ })
        gate.tryStart()
        gate.onJobCompleted(CancellationException("onStop"))
        assertFalse(
            "被取消（用户打开就切走）必须回滚守卫，否则本进程此后再也不补刷",
            gate.isStarted()
        )
        assertEquals("回滚必须通知一次（生产实现据此打诊断日志）", 1, rollbacks)
        assertTrue("回滚后下一次进入前台必须能重新放行", gate.tryStart())
    }

    /**
     * 端到端：第一轮被取消 → 闸门自己回滚 → 下一次进入前台能重新放行。
     *
     * P2-4 的全部内容就是这条。抽取前它零测试，唯一"证据"是源码里有 `compareAndSet`。
     */
    @Test
    fun `端到端_取消一次后下次进入前台仍能补刷`() = runTest {
        var attempts = 0
        val chain = ColdStartCatchUpChain(
            refresh = {
                attempts++
                throw CancellationException("第一次被 onStop 取消")
            },
            fill = { }
        )
        val gate = ColdStartCatchUpGate()
        val scope = chainScope()

        if (gate.tryStart()) chain.launch(scope, gate)
        advanceUntilIdle()
        assertEquals("第一轮跑了", 1, attempts)
        assertFalse("第一轮被取消后守卫已回滚", gate.isStarted())
        assertTrue("第二轮必须能重新进入", gate.tryStart())
    }

    // ---------- 负向：证明上面的 assertFalse 不是恒真 ----------

    @Test
    fun `完整性判定对NotAttempted可写_反证上面的false不是恒真`() {
        // 同一个函数在 NotAttempted 且无历史全量结果时返回 true。
        // 若它恒返回 false，上面两条 assertFalse 就是假绿。
        assertTrue(shouldWriteSnapshotAfterColdStartRefresh(ColdStartRefreshOutcome.NotAttempted))
    }
}
