package com.example.stockdiary.data.sync

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 启动序列的**顺序**与 [launchStartupPlans] 的 `join()` 语义。
 *
 * ## 为什么是手写 recorder 而不是 mockk
 *
 * 本仓库的既有做法里有 201 处 `relaxed = true` 的 mock。`relaxed` 的问题是方向性的：
 * 「忘了 stub 的协作者」返回默认值而不是报错，于是**顺序断了测试也照样绿**。
 * 这里要验的恰恰是「谁先谁后、谁没被调」，用 `coVerifyOrder` 只比相对次序，
 * 多调一步或少调一步都不会红。
 *
 * 所以用一个 17 个方法各一行的假实现，把「调用名」按发生顺序记进 list，
 * 断言「实际序列 == 声明序列」——这是**全等**断言，多调/少调/换调都红。
 *
 * ## 这一批测试换掉了什么
 *
 * `ColdStartRefreshOrderTest` 与 `StartupRepairOrderTest` 里的顺序断言是
 * `File(...).readText() + indexOf` 比字符偏移：注释里多写一句就能挪位，
 * 删掉真正的调用只留注释照样绿（A10 那条不变量的 KDoc 记着 QA 实测过这件事）。
 * 现在顺序是数据（[startupRepairPlan] 的 id 列表）＋ 真执行（recorder 的 calls），
 * 不再依赖源码文本。
 */
class StartupPlanTest {

    /** 修复序列的期望 id，**顺序敏感**。改这里必须同时改 [STARTUP_PLAN_REVISION]。 */
    private val expectedRepairIds = listOf(
        "schedule_daily_snapshot",
        "schedule_auto_price_sync",
        "schedule_dividend_prefetch",
        "repair_ld_dirty_symbols",
        "repair_otc_symbol_forms",
        "repair_convertible_bond_symbol_forms",
        "repair_convertible_bond_type_forms",
        "repair_fund_prefix_type_forms",
        "repair_sz_prefixed_fund_forms",
        "repair_delisted_symbol_forms",
        "repair_duplicate_snapshots",
        "audit_database",
        "warn_if_trading_calendar_outdated",
        "prune_crash_files",
        "cleanup_stale_temp_exports"
    )

    // ---------- ① 声明顺序 ----------

    @Test
    fun `修复序列的声明顺序`() {
        assertEquals(
            "修复序列的声明顺序变了。15 步里有 6 处是硬约束（见 startupRepairPlan 的 KDoc），" +
                "改顺序必须先把 STARTUP_PLAN_REVISION +1 并在提交正文写明理由",
            expectedRepairIds,
            startupRepairPlan().map { it.id }
        )
    }

    @Test
    fun `启动序列版本号必须与顺序变更同步`() {
        assertEquals(
            "顺序表与版本号必须一起改：这条断言存在的意义就是让改顺序的人" +
                "必须同时面对这个常量，而不是悄悄重排",
            4,
            STARTUP_PLAN_REVISION
        )
    }

    // ---------- ② id 与实调方法一一对应 ----------

    @Test
    fun `id与实调方法一一对应`() = runTest {
        val recorder = RecordingSteps()
        runStartupPlan(recorder, startupRepairPlan())
        assertEquals(
            "某个 StartupStep 的 lambda 调了别的接口方法（偷换实现），" +
                "或者 id 与实现不同步",
            expectedRepairIds,
            recorder.calls
        )
    }

    // ---------- ③ 第二阶段必须等第一阶段全部完成 ----------

    /**
     * 这条是**本轮净增的能力**。
     *
     * 删掉 `repairJob.join()` 是 B2/A10 要防的真事故：两个 launch 并发跑在 IO 上时，
     * 探测完全可能在修复还没写完时就读完资产表，于是按旧形态判定、按旧 symbol 查分红。
     * 现有 A10 只能证明「源码里写了 join」，这一条能证明「没 join 时探测真的会早跑」：
     * 用 [CompletableDeferred] 把修复序列卡在中途，此时若探测出现，就是并发跑起来了。
     */
    @Test
    fun `第二阶段必须等第一阶段全部完成`() = runTest {
        val recorder = RecordingSteps().apply { holdAt = "repair_ld_dirty_symbols" }
        // 与生产同形：SupervisorJob + 测试调度器。不用 runTest 自带的 backgroundScope ——
        // 实测它的子协程在这个版本的 advanceUntilIdle 下不会被执行，会让断言变成恒真。
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        launchStartupPlans(scope, recorder)
        advanceUntilIdle()

        assertTrue(
            "修复序列没跑起来（连被卡住的那一步都没记录到）；实际 calls=${recorder.calls}",
            recorder.calls.contains("repair_ld_dirty_symbols")
        )
        assertFalse(
            "修复还卡在中途，探测就已经跑了 —— repairJob.join() 被删了？" +
                "探测会读到修复前的形态，按旧 symbol 查分红",
            recorder.calls.contains("probe_ambiguous_symbols")
        )

        recorder.holdGate.complete(Unit)
        advanceUntilIdle()

        assertEquals(
            "修复序列跑完后，探测必须是最后一个动作",
            "probe_ambiguous_symbols",
            recorder.calls.last()
        )
        assertEquals(
            "探测只允许跑一次",
            1,
            recorder.calls.count { it == "probe_ambiguous_symbols" }
        )
    }

    @Test
    fun `第二阶段的步骤不得混进修复序列`() {
        val repairIds = startupRepairPlan().map { it.id }
        val afterIds = startupAfterRepairsPlan().map { it.id }
        assertFalse(
            "probe_ambiguous_symbols 混进 repairPlan 就等于「另起一步排在后面」，" +
                "而不是「真的等它跑完」——这正是注释比实现强的那种写法",
            repairIds.contains("probe_ambiguous_symbols")
        )
        assertEquals(listOf("probe_ambiguous_symbols"), afterIds)
    }

    @Test
    fun `每步耗时回调覆盖全部15步且异常步骤也回报`() = runTest {
        val timed = mutableListOf<String>()
        runStartupPlan(RecordingSteps(), startupRepairPlan()) { id, durationMs ->
            assertTrue("耗时不得为负", durationMs >= 0)
            timed += id
        }
        assertEquals("15 步修复序列每步都要有耗时上报", expectedRepairIds, timed)

        val failedTimed = mutableListOf<String>()
        runCatching {
            runStartupPlan(
                RecordingSteps().apply { failAt = "repair_duplicate_snapshots" },
                startupRepairPlan()
            ) { id, _ -> failedTimed += id }
        }
        assertEquals(
            "异常步骤也应在 finally 里回报耗时，然后异常继续向上抛",
            expectedRepairIds.takeWhile { it != "audit_database" },
            failedTimed
        )
    }

    // ---------- ④ 现状记录：未捕获异常会中断后续步骤 ----------

    /**
     * **记录现状，不是设计意图。**
     *
     * `warnIfTradingCalendarOutdated` / `pruneCrashFiles` / `cleanupStaleTempExports`
     * 三个步骤历史上**没有** try/catch。搬代码时「顺手加个 try/catch 更稳妥」会把
     * 「异常中断后续步骤」变成「静默跳过」——一次没有任何测试会红的行为变更。
     * 要改请单独一笔，并写进 HANDOFF。
     */
    @Test
    fun `某一步未捕获异常会中断后续步骤`() = runTest {
        val recorder = RecordingSteps().apply { failAt = "repair_duplicate_snapshots" }
        val failure = runCatching { runStartupPlan(recorder, startupRepairPlan()) }

        assertTrue(
            "未捕获异常必须原样抛出（不加 catch、不吞成日志）",
            failure.exceptionOrNull() is IllegalStateException
        )
        assertTrue(
            "异常发生的那一步本身要被执行到",
            recorder.calls.contains("repair_duplicate_snapshots")
        )
        assertFalse(
            "audit_database 排在异常步骤之后，不该被执行（它自己 catch 异常，但不该被调用到）",
            recorder.calls.contains("audit_database")
        )
        assertFalse(
            "warn_if_trading_calendar_outdated 排在异常步骤之后，不该被执行；" +
                "如果它跑了，说明有人加了 try/catch",
            recorder.calls.contains("warn_if_trading_calendar_outdated")
        )
        assertFalse(
            "prune_crash_files 不该被执行（同上）",
            recorder.calls.contains("prune_crash_files")
        )
        assertFalse(
            "cleanup_stale_temp_exports 不该被执行（同上）",
            recorder.calls.contains("cleanup_stale_temp_exports")
        )
        assertFalse(
            "第二阶段更不该跑",
            recorder.calls.contains("probe_ambiguous_symbols")
        )
    }
}

/**
 * 手写的启动步骤假件：**记录调用名、可按名字卡住、可按名字炸**。
 *
 * 三个可调状态都刻意做成「按名字触发」，因为本类要验的就是「跑到第几步时发生了什么」。
 * 不用 mockk：`relaxed` 会让忘 stub 的方法返回默认值，顺序断了也不红。
 */
internal class RecordingSteps : StartupSteps {

    /** 按发生顺序记录的调用名（与 [StartupStep.id] 同一套字符串）。 */
    val calls = mutableListOf<String>()

    /** 非空时，该步骤记录完名字后会挂起，直到 [holdGate] 被完成。 */
    var holdAt: String? = null

    /** [holdAt] 的闸门。测试自己决定何时放行。 */
    val holdGate = CompletableDeferred<Unit>()

    /** 非空时，该步骤记录完名字后抛 [IllegalStateException]。 */
    var failAt: String? = null

    private suspend fun rec(name: String) {
        calls += name
        if (name == failAt) throw IllegalStateException("boom@$name")
        if (name == holdAt) holdGate.await()
    }

    override suspend fun scheduleDailySnapshot() = rec("schedule_daily_snapshot")
    override suspend fun scheduleAutoPriceSync() = rec("schedule_auto_price_sync")
    override suspend fun scheduleDividendPrefetch() = rec("schedule_dividend_prefetch")
    override suspend fun repairLdDirtySymbols() = rec("repair_ld_dirty_symbols")
    override suspend fun repairOtcSymbolForms() = rec("repair_otc_symbol_forms")
    override suspend fun repairConvertibleBondSymbolForms() = rec("repair_convertible_bond_symbol_forms")
    override suspend fun repairConvertibleBondTypeForms() = rec("repair_convertible_bond_type_forms")
    override suspend fun repairFundPrefixTypeForms() = rec("repair_fund_prefix_type_forms")
    override suspend fun repairSzPrefixedFundForms() = rec("repair_sz_prefixed_fund_forms")
    override suspend fun repairDelistedSymbolForms() = rec("repair_delisted_symbol_forms")
    override suspend fun repairDuplicateSnapshots() = rec("repair_duplicate_snapshots")
    override suspend fun auditDatabase() = rec("audit_database")
    override suspend fun warnIfTradingCalendarOutdated() = rec("warn_if_trading_calendar_outdated")
    override suspend fun pruneCrashFiles() = rec("prune_crash_files")
    override suspend fun cleanupStaleTempExports() = rec("cleanup_stale_temp_exports")
    override suspend fun probeAmbiguousSymbols() = rec("probe_ambiguous_symbols")
}
