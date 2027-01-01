package com.example.stockdiary.data.sync

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 启动期一次性动作的抽象面。
 *
 * ## 存在的唯一理由
 *
 * 让「顺序」变成可断言的数据，而不是藏在 `Application.onCreate` 里的语句次序。
 *
 * 从前启动编排是 `StockDiaryApplication.onCreate` 里两段 `scope.launch` 外加十七个私有方法，
 * 顺序只能靠**读源码文本**验证（`ColdStartRefreshOrderTest` / `StartupRepairOrderTest`
 * 各有一半断言是 `indexOf` 比大小）。那种断言有两个致命弱点：
 * ① 注释里写一个字就能把下标挪位，删掉真正的调用只留注释照样绿；
 * ② 它只证明「写了这个顺序」，不证明「真的按这个顺序执行」。
 *
 * 抽成本接口后，测试注入一个手写的 [StartupSteps] 实现（往 `MutableList<String>` 里记名字），
 * 断言就变成「实际调用序列 == 声明序列」——顺序错了直接红，且不依赖任何文本匹配。
 *
 * ## 为什么接口里一个 Android 类型都没有
 *
 * 本文件零 Android import，所以是纯 JVM 可直测的。实现类（`StartupOrchestrator`）才碰
 * `SnapshotScheduler` / `WorkManager` / `Context`。把这两件事分在两个文件里是刻意的：
 * **顺序归顺序，实现归实现**，改实现不该动顺序表，改顺序不该动实现体。
 */
internal interface StartupSteps {

    // —— 调度注册（3）——
    suspend fun scheduleDailySnapshot()
    suspend fun scheduleAutoPriceSync()
    suspend fun scheduleDividendPrefetch()

    // —— 资产类一次性修复（7）——
    suspend fun repairLdDirtySymbols()
    suspend fun repairOtcSymbolForms()
    suspend fun repairConvertibleBondSymbolForms()
    suspend fun repairConvertibleBondTypeForms()
    suspend fun repairFundPrefixTypeForms()
    suspend fun repairSzPrefixedFundForms()
    suspend fun repairDelistedSymbolForms()

    // —— 非资产类收尾（5）——
    suspend fun repairDuplicateSnapshots()
    suspend fun auditDatabase()
    suspend fun warnIfTradingCalendarOutdated()
    suspend fun pruneCrashFiles()
    suspend fun cleanupStaleTempExports()

    // —— 第二阶段（1）——
    suspend fun probeAmbiguousSymbols()
}

/**
 * 一个具名步骤。
 *
 * @property id 测试断言的对象。**必须是稳定字符串**，改它等于改测试基线。
 * @property action 只允许调与 [id] 同名的那一个接口方法。偷换实现（把 `repair_otc` 的
 *   lambda 改成调 `repairConvertibleBondSymbolForms()`）会被
 *   `StartupPlanTest.id与实调方法一一对应` 当场抓住。
 */
internal class StartupStep(
    val id: String,
    val action: suspend StartupSteps.() -> Unit
)

/**
 * 修复序列：15 步，**声明顺序即执行顺序**。
 *
 * ## 顺序的理由（别顺手排整齐）
 *
 * - `otc` 必须先于两项 CB 修复：老库若存纯数字转债（127110 + FUND），先跑 CB 会跳过并
 *   置守卫，随后 otc 才写成 `fund_127110`，下一轮守卫已生效，永远修不回来。
 * - `cb_symbol` 必须先于 `cb_type`：先把 `fund_127110` 的 symbol 改回 `sz127110`，
 *   后面才按「symbol 是 sz/sh 转债、type 还是 FUND」把它改回 STOCK。
 * - `cb_type` 必须先于 `fund_prefix_type`：否则 `fund_127110` 会被按前缀一律纠成 FUND。
 * - `sz_prefixed_fund` / `delisted` 是追加项，允许排在七个修复之后，但不得插队。
 * - `duplicate_snapshots` 是唯一非资产类修复，压在全部资产类之后。
 * - `audit_database` 只读体检排在 `duplicate_snapshots` 之后：此时存量重复快照已被清理，
 *   它看到的是修复后的库；只统计写日志，不修复、不阻断后续步骤（实现内 try/catch）。
 * - 三个调度在最前：它们是幂等注册，早挂早生效，与修复结果无关。
 *
 * 改动本表的规矩：先把 [STARTUP_PLAN_REVISION] +1，再在提交正文里写清为什么改顺序。
 */
internal fun startupRepairPlan(): List<StartupStep> = listOf(
    StartupStep("schedule_daily_snapshot") { scheduleDailySnapshot() },
    StartupStep("schedule_auto_price_sync") { scheduleAutoPriceSync() },
    StartupStep("schedule_dividend_prefetch") { scheduleDividendPrefetch() },
    StartupStep("repair_ld_dirty_symbols") { repairLdDirtySymbols() },
    StartupStep("repair_otc_symbol_forms") { repairOtcSymbolForms() },
    StartupStep("repair_convertible_bond_symbol_forms") { repairConvertibleBondSymbolForms() },
    StartupStep("repair_convertible_bond_type_forms") { repairConvertibleBondTypeForms() },
    StartupStep("repair_fund_prefix_type_forms") { repairFundPrefixTypeForms() },
    StartupStep("repair_sz_prefixed_fund_forms") { repairSzPrefixedFundForms() },
    StartupStep("repair_delisted_symbol_forms") { repairDelistedSymbolForms() },
    StartupStep("repair_duplicate_snapshots") { repairDuplicateSnapshots() },
    StartupStep("audit_database") { auditDatabase() },
    StartupStep("warn_if_trading_calendar_outdated") { warnIfTradingCalendarOutdated() },
    StartupStep("prune_crash_files") { pruneCrashFiles() },
    StartupStep("cleanup_stale_temp_exports") { cleanupStaleTempExports() }
)

/**
 * 第二阶段：必须等修复序列**全部完成**（`join()` 语义）后才能跑。
 *
 * 目前只有歧义符号探测一步，但它**不能**并进 [startupRepairPlan]：探读取的是修复之后的
 * symbol/type，判「分红会不会撞唯一索引」又依赖已经迁移好的分红行。并进去就等于
 * 「另起一步排在后面」，与「真的等它跑完」是两件事——两个 launch 并发跑在 IO 上时，
 * 探测完全可能在修复还没写完时就读完资产表。串起这两段的是
 * [launchStartupPlans] 里的 `repairJob.join()`。
 */
internal fun startupAfterRepairsPlan(): List<StartupStep> = listOf(
    StartupStep("probe_ambiguous_symbols") { probeAmbiguousSymbols() }
)

/**
 * 按声明顺序执行；**不做任何异常隔离**（见 KDoc 结尾的 R1 说明）。
 *
 * [onStepTimed] 仅做耗时上报（生产接 [StartupTrace.logStep]，测试可空）：计时放在
 * `finally` 里，步骤抛异常/被取消也先回报已耗时再原样抛出，不改变异常传播语义。
 */
internal suspend fun runStartupPlan(
    steps: StartupSteps,
    plan: List<StartupStep>,
    onStepTimed: (stepId: String, durationMs: Long) -> Unit = { _, _ -> }
) {
    for (step in plan) {
        val startedNs = System.nanoTime()
        try {
            step.action(steps)
        } finally {
            val durationMs = ((System.nanoTime() - startedNs) / 1_000_000).coerceAtLeast(0)
            onStepTimed(step.id, durationMs)
        }
    }
}

/**
 * 启动两段序列：先修复（15 步），`join()` 之后才跑第二阶段（探测）。
 *
 * @return `repairJob`，供测试等待；生产不 await（首屏不等待这条链）。
 *
 * ## 为什么 join 写在这里而不是调用方
 *
 * `join()` 是这条链**唯一的时序保证**，它必须在「看得见、测得着」的地方。写在这个
 * 顶层函数里，`StartupPlanTest.第二阶段必须等第一阶段全部完成` 才能用一个
 * `CompletableDeferred` 卡住第一阶段、断死「没 join 时探测会不会早跑」。
 * 放在 `Application.onCreate` 里时，这条只能靠 A10 读源码文本证明。
 *
 * ## 失败如何传播
 *
 * 与抽取前完全一致，**不新增任何 catch**：
 * - 每步自己的 try/catch 留在实现里（`CancellationException` 原样重抛的规矩也留着）；
 * - `warnIfTradingCalendarOutdated` / `pruneCrashFiles` / `cleanupStaleTempExports`
 *   历史上就**没有** try/catch，搬走时也**不许加**——加了会把「中断后续步骤」变成
 *   「静默跳过」，是一次没有任何测试会红的静默行为变更；
 * - 修复序列里未捕获的异常只会废掉 `repairJob` 这一个子协程，`join()` 正常返回，
 *   探测照跑（SupervisorJob 语义，现状如此）。
 */
internal fun launchStartupPlans(
    scope: CoroutineScope,
    steps: StartupSteps,
    onStepTimed: (stepId: String, durationMs: Long) -> Unit = { _, _ -> }
): Job {
    val repairJob = scope.launch {
        runStartupPlan(steps, startupRepairPlan(), onStepTimed)
    }
    scope.launch {
        repairJob.join()
        runStartupPlan(steps, startupAfterRepairsPlan())
    }
    return repairJob
}

/**
 * 启动序列的版本号。
 *
 * **任何一次顺序变更必须 +1，并在提交正文写明理由。**
 *
 * 它不承担「防重排」职责（顺序测试本身防重排），它防的是「改了顺序却没人注意到」：
 * 改动顺序的人必须同时面对这个常量，以及 `StartupPlanTest.启动序列版本号必须与顺序变更同步`。
 */
internal const val STARTUP_PLAN_REVISION = 4

/**
 * 冷启动补刷的一次性闸门（每进程只触发一次，被取消时回滚）。
 *
 * ## 为什么单独抽出来
 *
 * 从前它是 `StockDiaryApplication` 里的一个 `AtomicBoolean` 加 `invokeOnCompletion` 里
 * 一段 `if (cause is CancellationException) { set(false); log(...) }`。这段逻辑是 P2-4 的
 * 全部内容——「打开就切走」会让本进程此后再也不补刷——但它**一行测试都没有**，
 * 唯一证据是 `ColdStartRefreshOrderTest` 断言源码里出现 `compareAndSet(false, true)`。
 *
 * 抽成纯类之后（无 Android 依赖，日志走回调），三条语义都能在 JVM 里直接验：
 * ① 连调三次只放行一次；② 被取消后回滚，下一次能重试；③ 正常完成不回滚。
 *
 * @param onRollback 回滚时调用（生产实现传「打一条 INFO 日志」；测试传「记数」）。
 *   刻意不做成直接调 `AppLogger`：那会把 Android 依赖带进本文件，本文件必须零 Android import。
 */
internal class ColdStartCatchUpGate(
    private val onRollback: () -> Unit = {}
) {

    private val started = AtomicBoolean(false)

    /**
     * 尝试占用本进程的唯一一次补刷机会。
     *
     * @return true = 本次真的该跑；false = 已跑过（或正在跑），本次忽略。
     */
    fun tryStart(): Boolean = started.compareAndSet(false, true)

    /**
     * 补刷 Job 结束时回调。
     *
     * 只有**取消**才回滚：正常完成与普通异常都保持占用，避免 App 内前后台切换反复跑全量。
     *
     * @param cause [Job.invokeOnCompletion] 给的结束原因；null 表示正常完成。
     */
    fun onJobCompleted(cause: Throwable?) {
        if (cause !is CancellationException) return
        started.set(false)
        onRollback()
    }

    /** 当前是否已被占用（仅供测试断言守卫状态用，main 侧无调用）。 */
    fun isStarted(): Boolean = started.get()
}

/**
 * 冷启动兜底链：**先补刷价格，再据此判要不要补今日快照**。
 *
 * ## 为什么抽成「两个函数 + 一个 launch」
 *
 * 原来它是 `StockDiaryApplication.startColdStartCatchUp()` 里一段 26 行代码，包含四件
 * 必须同时成立的事，而这四件**没有一件有测试**（`ColdStartRefreshOrderTest` 只能断言源码
 * 里出现了 `finally` / `withContext(NonCancellable)` 这些字面量）：
 *
 * ① 顺序：补刷在前、补快照在后（反了会把隔夜净值固化成当日点，用户实测差 ¥382 那类错）；
 * ② 取消安全：`finally` + `NonCancellable` —— 已判定可写的本地收尾要跑完；
 * ③ 取消不写**收盘点**：`CancellationException` 时 outcome 保持
 *    [ColdStartRefreshOutcome.Cancelled]，完整性判定据此拒绝写入（价格逐条增量落库，
 *    取消时库里是「部分新价 + 部分旧价」）。
 *    **但保底点例外（2026-12-19 用户口径）**：`fillMissingSnapshots` 在 `NonCancellable`
 *    里补一个带 `SnapshotFloorPointStore` 标记的保底点——宁可有点、误差可被时间抹平；
 *    它不会冒充收盘点（收盘判据 `isClosePointSnapshot` 会排除保底点），后续真收盘点可覆盖。
 *    这是刻意取舍，不要把「取消不落点」理解成「取消一个字节都不写」；
 * ④ 守卫回滚：被取消时把一次性闸门放开，下次进前台还能重试（P2-4）。
 *
 * 现在 refresh / fill 都是构造参数，测试可以注入两个「只记名字 + 可抛指定异常」的 lambda，
 * 把 ①②③ 变成可执行断言；④ 在 [ColdStartCatchUpGate] 那一侧独立成测。
 *
 * ## 语义必须逐字保留（改这里等于改线上行为）
 *
 * - `outcome` **默认值即 Cancelled**：refresh 抛任何异常时它保持未赋值，`finally` 里据此
 *   拒绝写**收盘点**（保底点另行按用户口径补，见 ③）；
 * - `finally` 里用 `withContext(NonCancellable)`：Job 已取消时会立刻再抛，不加就写不完收尾；
 * - **不在这里加 catch**：取消要原样向上传播（项目铁律），普通异常同理由调用方/日志承担。
 *
 * @param refresh 补刷本体（生产 = `refreshPricesIfStale`）。
 * @param fill 补快照本体（生产 = `fillMissingSnapshots`），收到的永远是本轮真实结局。
 */
internal class ColdStartCatchUpChain(
    private val refresh: suspend () -> ColdStartRefreshOutcome,
    private val fill: suspend (ColdStartRefreshOutcome) -> Unit
) {

    /**
     * 起一条协程跑完整链，并把结束原因转给 [gate]（取消才回滚）。
     *
     * @return 本条链的 Job（**不是** refresh 那一步的 Job）；调用方一般不 await。
     */
    fun launch(scope: CoroutineScope, gate: ColdStartCatchUpGate): Job {
        val job = scope.launch {
            // 默认值即取消：refresh 抛 CancellationException 时保持「未完成」，
            // 取消照旧向上传播（不吞），finally 里据此不写快照。
            var outcome: ColdStartRefreshOutcome = ColdStartRefreshOutcome.Cancelled
            try {
                outcome = refresh()
            } finally {
                // NonCancellable：即便上面的 Job 已被 onStop 取消，这一步也要跑完。
                // 边界：进程被系统杀掉时当然会断，那时下次冷启动会重新判断，可接受。
                withContext(NonCancellable) {
                    fill(outcome)
                }
            }
        }
        job.invokeOnCompletion { cause -> gate.onJobCompleted(cause) }
        return job
    }
}
