package com.example.stockdiary

import android.content.Context
import com.example.stockdiary.common.TradingCalendar
import com.example.stockdiary.data.export.DataExporter
import com.example.stockdiary.data.prefs.SnapshotFloorPointStore
import com.example.stockdiary.data.sync.ColdStartCatchUpChain
import com.example.stockdiary.data.sync.ColdStartCatchUpGate
import com.example.stockdiary.data.sync.ColdStartRefreshOutcome
import com.example.stockdiary.data.sync.ColdStartSnapshotRoute
import com.example.stockdiary.data.sync.ColdStartSnapshotWriteGate
import com.example.stockdiary.data.sync.DividendPrefetchScheduler
import com.example.stockdiary.data.sync.FloorSnapshotTrigger
import com.example.stockdiary.data.sync.PriceSyncCoordinator
import com.example.stockdiary.data.sync.PriceSyncRequest
import com.example.stockdiary.data.sync.PriceSyncScheduler
import com.example.stockdiary.data.sync.STALE_ON_COLD_START_MS
import com.example.stockdiary.data.sync.STALE_FUND_NAV_RETRY_MS
import com.example.stockdiary.data.sync.FUND_NAV_PUBLISH_HOUR
import com.example.stockdiary.data.sync.SnapshotScheduler
import com.example.stockdiary.data.sync.StartupSteps
import com.example.stockdiary.data.sync.SyncScenario
import com.example.stockdiary.data.sync.SyncResult
import com.example.stockdiary.data.sync.TodaySnapshotReplaceReason
import com.example.stockdiary.data.sync.closeTimeMillis
import com.example.stockdiary.data.sync.coldStartSnapshotRoute
import com.example.stockdiary.data.sync.isClosePointSnapshot
import com.example.stockdiary.data.sync.isSnapshotGateOpen
import com.example.stockdiary.data.sync.launchStartupPlans
import com.example.stockdiary.data.sync.nowShanghai
import com.example.stockdiary.data.sync.saveFloorSnapshotIfDayEmpty
import com.example.stockdiary.data.sync.saveTodaySnapshotIfEligible
import com.example.stockdiary.data.sync.shouldAdvanceLastSyncTimeAfterColdStart
import com.example.stockdiary.data.sync.shouldRefreshOnColdStart
import com.example.stockdiary.data.sync.snapshotSkipReason
import com.example.stockdiary.data.sync.todaySnapshotReplaceReason
import com.example.stockdiary.di.AppContainer
import com.example.stockdiary.utils.AppLogger
import com.example.stockdiary.utils.ExchangeRateManager
import com.example.stockdiary.utils.GlobalExceptionHandler
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.temporal.ChronoUnit

/**
 * 启动编排器：`Application.onCreate` 里原来那 17 个私有方法的**实现体**，
 * 外加两段 `scope.launch` 编排。
 *
 * ## 为什么放在根包而不是 `data/sync`
 *
 * 构造参数是 [AppContainer]（`di` 包）。把它放进 `data/sync` 会新增一条
 * `data.sync → di` 的反向边——`di` 本来就 import `data.sync`，于是形成一个环。
 * 这正是体检第 4 条在治的那类问题，在「第 3 条」里制造一个新的、不合适。
 * 根包是**组装处（composition root）**：`StockDiaryApplication` 本来就同时 import
 * `di` 与 `data/sync`，编排器与它同包最自然。
 *
 * 顺序本身不在这里——顺序在 `data/sync/StartupSteps.kt` 的 [startupRepairPlan] 里，
 * 那一部分是零 Android 依赖、JVM 可直测的。**顺序归顺序，实现归实现**：
 * 改实现不该动顺序表，改顺序不该动实现体。
 *
 * ## 三条不许动的规矩
 *
 * ① **搬进来的方法体逐字照抄**，唯一例外是 [refreshPricesIfStale] 里的
 *    `context = this` → `context = appContext`（`this` 在成员函数里是 Application，
 *    搬进普通类后不再是 Context）；
 * ② **不新增任何 try/catch**：`warnIfTradingCalendarOutdated` / [pruneCrashFiles] /
 *    [cleanupStaleTempExports] 历史上就没有，加了会把「中断后续步骤」变成「静默跳过」；
 * ③ **日志 tag 一律仍是 `"StockDiaryApplication"`**：诊断报告的 grep 口径是用户可见资产，
 *    改 tag 等于改可观测契约。要改单独一笔，并在 HANDOFF 写「诊断 grep 口径变更」。
 *
 * @param container DI 容器（[AppContainer] 由 Application 创建一次）。
 * @param appContext **必须是 Application context**，不是 Activity。传给
 *   [PriceSyncCoordinator.sync] 与各 Scheduler；传 Activity 会泄漏。
 * @param scope 必须与 Application **复用同一个** `applicationScope` 实例：
 *   `onTerminate` 取消它、`MainActivity.onStop` 靠它取消上一轮补刷。
 */
class StartupOrchestrator(
    private val container: AppContainer,
    private val appContext: Context,
    private val scope: CoroutineScope
) : StartupSteps {

    /**
     * 冷启动补刷的一次性闸门（每进程一次，被取消时回滚）。
     *
     * 语义与日志逐字保留原实现：正常完成 / 普通异常保持占用（同进程内仍只跑一次，
     * 避免前后台切换反复跑全量）；**被 onStop 取消时回滚**（P2-4），否则「打开就切走」
     * 会让本进程此后再也不补刷。
     */
    private val coldStartCatchUpStarted = ColdStartCatchUpGate(
        onRollback = {
            AppLogger.i(
                "冷启动补刷被取消，已回滚一次性守卫；下次进入前台可重试",
                "StockDiaryApplication"
            )
        }
    )

    /**
     * 补快照的「先判完整性、再写库」闸门。
     *
     * 判定不过时 [ColdStartSnapshotWriteGate.run] 根本不会调用 `write` ——
     * 这条约束因此是结构性质，而不是"记得在每处写库前面加 if"。
     */
    private val snapshotWriteGate = ColdStartSnapshotWriteGate()

    /** 冷启动兜底链（补刷 → finally → 补快照）。两条腿都是下面两个私有方法。 */
    private val coldStartCatchUpChain = ColdStartCatchUpChain(
        refresh = { refreshPricesIfStale() },
        fill = { outcome -> fillMissingSnapshots(outcome) }
    )

    /**
     * 启动后台工作：汇率刷新（独立协程）→ 修复序列 14 步 → `join()` → 歧义探测。
     *
     * @return `repairJob` 供测试等待；生产不 await（首屏不等待这条链）。
     *
     * 汇率刷新单独一条协程是刻意的：最坏要等完整网络超时（10s 连接 / 15s 读），
     * 不能排在快照补全与同步调度前面拖慢启动。失败静默降级——刷新不成功就继续用当前汇率，
     * TTL（6 小时）兜底不会重复打接口。
     */
    fun launchBackgroundWork(): Job {
        scope.launch {
            ExchangeRateManager.refresh()
        }
        return launchStartupPlans(scope, this)
    }

    /**
     * 首个 Activity 进入前台时调用（每进程一次）。
     *
     * 触发点必须是 **Activity onStart**，不能是 `Application.onCreate`：后者在
     * WorkManager 拉起后台进程时同样会执行，会和 Worker 自己的同步并发跑两轮全量（514 风险）。
     *
     * @return true = 本次真的触发了补刷；false = 守卫已置位，本次忽略。
     */
    fun onFirstForeground(): Boolean {
        if (!coldStartCatchUpStarted.tryStart()) return false
        startColdStartCatchUp()
        return true
    }

    // ================= 以下方法体逐字搬自 StockDiaryApplication =================

    /**
     * 冷启动兜底链：数据过期就先补刷价格，**再**判断要不要补今日快照。
     *
     * 由首个 `Activity.onStart` 触发（每进程一次），**不在** `Application.onCreate` 里直接跑：
     * 后者在 WorkManager 拉起后台进程时同样会执行，会和 Worker 自己的同步并发跑两轮全量。
     *
     * 为什么补刷与补快照在同一个 launch 块、且补刷在前：
     * ① 顺序硬约束——快照落点取的是「当前价格」。若先用 19:10 那轮的隔夜净值落点，
     *    补刷拿回当日净值后，`closeSnapshotExistsToday` 已经是 true，第二次判断会跳过，
     *    当天就永久固化了一个旧净值点（正是这次用户少 ¥382 的那类错）。
     * ② 它不能拖慢一次性修复：补刷是网络任务（最坏 70 秒），塞进 repairJob 会把
     *    符号修复、快照去重、崩溃日志裁剪全部往后推。
     *
     * **补刷结果必须传进快照判定**：价格是逐条增量落库的，补刷被取消 / 截断 / 部分失败时
     * 库内是「部分新价 + 部分旧价」，此时写快照会把混合价固化成当日净值，而且写入后
     * timestamp ≥ 15:00 会被当成收盘点、挡住后续修正。所以 fillMissingSnapshots 接收
     * ColdStartRefreshOutcome，复用 SyncSnapshotPolicy 的 snapshotSkipReason 判据；
     * 取消 / 异常一律不写。
     *
     * **finally + NonCancellable 仍然保留**（实现见 [ColdStartCatchUpChain]）：非取消路径上，
     * Job 可能在补刷返回后、本地落库前被 onStop 取消；本地 DB 收尾要跑完。NonCancellable
     * 只保证「已判定可写」的收尾不被取消打断，**不**用来绕过完整性判定（取消时判定结果是不写）。
     */
    private fun startColdStartCatchUp() {
        coldStartCatchUpChain.launch(scope, coldStartCatchUpStarted)
    }

    /**
     * 冷启动兜底补刷：手上数据过期就趁前台补一轮（见 [shouldRefreshOnColdStart]）。
     *
     * ## 为什么必须有这条
     *
     * 主路径是 21:30 的 WorkManager 补偿轮，但部分机型（实测 OPPO）会把它整段压掉；
     * 用户 21:33 打开 App 时数据还停在 19:10 那轮的隔夜净值上（差 ¥382），
     * 只有手动刷新才拿得到当日净值。冷启动补刷把「打开 App」当成一次补救机会。
     *
     * ## 关键取舍（都有理由，别顺手改）
     *
     * - **`startTime = 0L`（走手动刷新那条路）**：这样会拿 `AssetSyncManager` 的进程内互斥
     *   与 70 秒预算。互斥是必要的——与用户紧接着点的手动刷新串行，避免两轮全量请求同时
     *   打向天天基金（本仓库为 514 限流返工过多次）；代价是那一轮最坏让用户的刷新排队 70 秒。
     *   顺带的好处是退后台（`MainActivity.onStop`）会随手动同步一起取消，不在后台白烧流量，
     *   下次冷启动仍会重试（同步成功才写 lastSyncTime）。
     * - **`forceRefresh` 由场景推导为 `true`**（[SyncScenario.COLD_START_STALE_REFRESH]）：
     *   非 force 时基金取价会因净值 TTL 未过期被判「跳过(基金净值未更新)」——这正是
     *   19:10 那轮没拿到当日净值的原因，用非 force 补刷等于没补。
     * - **不动 WorkManager 周期**：21:30 预排仍是主路径，这里只是兜底。
     * - **`onProgress` 留空**：冷启动不能弹「正在刷新」的转圈，用户只是打开 App。
     * - **节流不另加内存标记**：补成功后写回 `lastSyncTimeMillis`，天然就是节流器；
     *   加内存标记反而会在进程重启后失效（而冷启动每次都可能是新进程）。
     * - **只在用户真的进入前台时触发**：调用方是首个 Activity 的 onStart
     *   （见 [startColdStartCatchUp]），后台进程（Worker 拉起）没有 Activity，不会触发；
     *   否则 Worker 自己一轮 + 冷启动一轮就是双份全量请求（514 风险）。
     *
     * 失败一律静默 + 日志：兜底任务绝不能把冷启动搞崩。
     *
     * @return 本轮结束状态，供 `fillMissingSnapshots` 判定能否补快照（取消时由调用方保持
     *         [ColdStartRefreshOutcome.Cancelled]，本函数原样重抛异常、不返回）。
     */
    private suspend fun refreshPricesIfStale(): ColdStartRefreshOutcome {
        try {
            val prefs = container.priceSyncPreferencesManager
            val lastSyncMillis = prefs.getLastSyncTimeMillis()
            val lastFundNavStale = (prefs.getLastFullSyncResult()?.staleFundNavCount ?: 0) > 0
            val nowMillis = System.currentTimeMillis()
            if (!shouldRefreshOnColdStart(
                    lastSyncMillis,
                    nowMillis,
                    lastSyncFundNavStale = lastFundNavStale
                )
            ) {
                AppLogger.i(
                    "距上次同步 ${(nowMillis - lastSyncMillis) / 60_000} 分钟" +
                        "（阈值 ${STALE_ON_COLD_START_MS / 60_000} 分钟" +
                        // 小时 / 分钟一律从常量插值（2026-12-21）：写死「20:00 后 10 分钟」
                        // 会在改 NAV_PUBLISH_HOUR 或重试窗口后变成假话，日志与判据必须同源。
                        (if (lastFundNavStale) {
                            "；上一轮基金仍为 T-1，${FUND_NAV_PUBLISH_HOUR}:00 后 " +
                                "${STALE_FUND_NAV_RETRY_MS / 60_000} 分钟即可重试"
                        } else {
                            ""
                        }) +
                        "），跳过冷启动补刷",
                    "StockDiaryApplication"
                )
                return ColdStartRefreshOutcome.NotAttempted
            }
            val repository = container.assetRepository
            val assets = repository.getAllAssets().first()
            if (assets.isEmpty()) {
                AppLogger.i("资产为空，跳过冷启动补刷", "StockDiaryApplication")
                return ColdStartRefreshOutcome.NotAttempted
            }
            AppLogger.i(
                "数据已过期（上次同步 ${if (lastSyncMillis <= 0L) "从未" else "${(nowMillis - lastSyncMillis) / 60_000} 分钟前"}），" +
                    "冷启动补刷 ${assets.size} 个标的",
                "StockDiaryApplication"
            )
            val result = PriceSyncCoordinator.sync(
                // 唯一一处实现体改动：原来是 `this`（成员函数里解析成 Application = Context）。
                // 搬进普通类后 `this` 是 StartupOrchestrator，必须用构造注入的 appContext。
                context = appContext,
                repository = repository,
                request = PriceSyncRequest(
                    scenario = SyncScenario.COLD_START_STALE_REFRESH,
                    assets = assets,
                    // 空回调：不弹任何 UI
                    onProgress = {},
                    // 0 = UI 手动刷新口径（互斥 + 默认预算），见方法 KDoc
                    startTime = 0L,
                    // 冷启动不纠正用户自己改过的名称（那是持仓导入那条路的职责）
                    correctNames = false
                )
            )
            AppLogger.i(
                "冷启动补刷完成：成功 ${result.successCount}，失败 ${result.failedCount}" +
                    if (result.truncatedByTimeLimit) "（已到时间上限，剩下的交给后台轮次）" else "",
                "StockDiaryApplication"
            )
            // M3：不是「有成功就推进」。股票成功、20:00 后基金仍停在 T-1 净值时，
            // 这一轮并没有解决用户最关心的当日净值；推进时间戳会把 2 小时内的再次补刷
            // 直接压掉。判据见 shouldAdvanceLastSyncTimeAfterColdStart（含重复请求边界）。
            if (shouldAdvanceLastSyncTimeAfterColdStart(result, nowShanghai())) {
                prefs.setLastSyncTimeMillis(System.currentTimeMillis())
            } else {
                AppLogger.i(
                    "本轮补刷未完整（基金仍为 T-1 / 被截断），不推进 lastSyncTime，下次冷启动再补",
                    "StockDiaryApplication"
                )
            }
            return ColdStartRefreshOutcome.Completed(result)
        } catch (e: CancellationException) {
            // 退后台取消（onStop 会取消手动同步）：照项目铁律原样重抛，不吞。
            // 调用方把未赋值的 outcome 保持为 Cancelled，据此不写快照。
            throw e
        } catch (e: Exception) {
            AppLogger.e("冷启动补刷失败: ${e.message}", e, "StockDiaryApplication")
            return ColdStartRefreshOutcome.Failed
        }
    }

    /**
     * 补今日快照。
     *
     * @param outcome 本轮冷启动补刷的结束状态：取消 / 异常 / 截断 / 全跳过 / 失败率过半时
     *        不写，避免把「部分新价 + 部分旧价」固化成当日净值。
     */
    private suspend fun fillMissingSnapshots(outcome: ColdStartRefreshOutcome) {
        try {
            // 升级残留清理（M2）：旧版「手动修正」偏好文件已无人读取，每次冷启动顺手删掉。
            // 幂等、失败只记日志，不参与下面的任何判定。
            SnapshotFloorPointStore.purgeLegacyManualAdjustmentPrefs(appContext)
            // 冷启动 / 兜底链路自己的 15:00 收盘闸门（刷新 / 导入入口 12-18 起已全时段
            // 落点，不再共用这道闸门）：15:00 之前不补今日点。否则早上打开 App 就会把
            // 隔夜价 / 午间价固化成当日净值，历史页一整天都是假点。
            val now = nowShanghai()
            if (!isSnapshotGateOpen(now)) {
                AppLogger.i(
                    "未到 15:00（北京时间），跳过冷启动补今日快照，避免午间/隔夜价落点",
                    "StockDiaryApplication"
                )
                return
            }
            // H1：补刷不完整就不落点。复用 SyncSnapshotPolicy 的同一套判据（截断 / 全跳过 /
            // 失败率过半 / 20:00 后基金仍 T-1），并额外拒绝取消、异常——这些情况下库内可能是
            // 混合价，且写入后 timestamp ≥ 15:00 会被当成收盘点，挡住后续修正。
            // NotAttempted（数据新鲜）也要复用上一轮全量结果：截断轮同样会推进 lastSyncTime，
            // 「新鲜」不等于「完整」——这是 P1-3 的收敛点。
            val lastFullSyncResult = runCatching {
                container.priceSyncPreferencesManager.getLastFullSyncResult()
            }.getOrNull()
            // H1：判定必须早于任何写库动作。这一点由 [ColdStartSnapshotWriteGate] **结构上**保证：
            // 判定不过，下面那个 lambda 根本不会被调用——不是"靠下一个改代码的人记得先写 if"。
            // 本方法里所有 createSnapshot 都在 lambda 里，所以"判定不过 → 写库 0 次"是可断言的契约，
            // 不是注释里的承诺。
            val applied = snapshotWriteGate.run(
                outcome = outcome,
                lastFullSyncResult = lastFullSyncResult,
                now = now,
                write = { fillGuardedSnapshot(outcome, lastFullSyncResult, now) }
            )
            if (!applied) {
                AppLogger.w(
                    "跳过补今日快照（${describeColdStartOutcome(outcome)}；" +
                        "上一轮${lastFullSyncResult?.let { " success=${it.successCount}, " +
                            "failed=${it.failedCount}, skipped=${it.skippedCount}, " +
                            "truncated=${it.truncatedByTimeLimit}, staleFundNav=${it.staleFundNavCount}" } ?: "无全量记录"}），" +
                        "避免把不完整的行情固化成当日净值",
                    "StockDiaryApplication"
                )
            }
            // 兜底时刻（21:40）过后当天仍一个点都没有 → 补一个可区分的保底点（一天最多一次）。
            // 放在所有分支之后：门禁没过 / LEGACY 判定不写 / 已经写了点，都由
            // saveFloorSnapshotIfDayEmpty 自己按「当天有没有点 + 是否已过 21:40」再判一次，
            // 因此不会覆盖收盘点，也不会在非交易日无节制造等值点。
            // H1：Failed 也显式走这条（不能靠「恰好没提前 return」偶然成立）。
            saveFloorSnapshotIfDayEmpty(
                context = appContext,
                repository = container.assetRepository,
                snapshotRepository = container.snapshotRepository,
                tag = "StockDiaryApplication",
                trigger = if (outcome is ColdStartRefreshOutcome.Failed) {
                    FloorSnapshotTrigger.COLD_START_CANCELLED
                } else {
                    FloorSnapshotTrigger.COLD_START_NO_WRITE
                }
            )
        } catch (e: CancellationException) {
            // H1：补刷被取消也要补保底点（用户口径：宁可有点，误差可被时间抹平）。
            // 这里的协程已取消，普通 suspend 调用会立刻抛 CancellationException，
            // 所以必须放在 NonCancellable 里，且只以保底点身份落（store 会打标记）。
            withContext(NonCancellable) {
                saveFloorSnapshotIfDayEmpty(
                    context = appContext,
                    repository = container.assetRepository,
                    snapshotRepository = container.snapshotRepository,
                    tag = "StockDiaryApplication",
                    trigger = FloorSnapshotTrigger.COLD_START_CANCELLED
                )
            }
            throw e
        } catch (e: Exception) {
            AppLogger.e("补全快照失败: ${e.message}", e, "StockDiaryApplication")
        }
    }

    /**
     * 判定通过后的落点流程（原 `fillMissingSnapshots` 的第二段，逐字搬）。
     *
     * **只允许由 [ColdStartSnapshotWriteGate.run] 的 `write` 参数调用**：那样才保证「判定不过 →
     * 一次都不写库」。直接调它等于绕过完整性判定，会把「部分新价 + 部分旧价」固化成当日净值，
     * 而写入后 timestamp ≥ 15:00 会被当成收盘点挡住后续修正（¥382 那类事故）。
     */
    private suspend fun fillGuardedSnapshot(
        outcome: ColdStartRefreshOutcome,
        lastFullSyncResult: SyncResult?,
        now: LocalDateTime
    ) {
        val repository = container.assetRepository
        // 快照读走快照仓库本身（体检第 7 条：不再经 AssetRepository 的一行转发）
        val snapshotRepository = container.snapshotRepository
        val assets = repository.getAllAssets().first()
        // 与 AssetRepository 同口径：用 isDebt（含负余额加密借币），不能用 type.isLiability
        if (assets.none { !it.isDebt }) {
            AppLogger.i("无持仓，跳过补快照", "StockDiaryApplication")
            return
        }
        // 只读最新一条快照（按 timestamp DESC LIMIT 1），而不是把整张快照表都 load 进内存
        // —— 冷启动时这张表可能已有数百行，只为拿「最后一条日期」而全表读取纯属浪费。
        val latestSnapshot = snapshotRepository.getLatestSnapshot()
        // 与 SnapshotWorker 完全同一口径（H2 收口）：只有「今天 15:00 之后落下的点」才算
        // 今日已有收盘点，且**保底点不算**——它 timestamp 也在 15:00 后，但身份是强补点，
        // 真正的收盘数据必须还能覆盖它。午休价落下的旧点同样不算。
        val today = now.toLocalDate()
        val closeSnapshotExistsToday = isClosePointSnapshot(
            snapshot = latestSnapshot,
            today = today,
            floorPointDates = SnapshotFloorPointStore.getInstance(appContext).dates.value
        )
        // 落点路由（M1）：本轮补刷完成时交给 saveTodaySnapshotIfEligible，
        // 它没有 close-exists 拦截，能用今晚的新净值覆盖 15:10 兜底点；
        // 未补刷时仍走原「收盘点/未来日期」判定。
        val route = coldStartSnapshotRoute(
            outcome = outcome,
            assets = assets,
            closeSnapshotExistsToday = closeSnapshotExistsToday,
            now = now,
            quoteAsOfDates = repository.getQuoteAsOfDates(),
            lastFullSyncResult = lastFullSyncResult
        )
        if (route == ColdStartSnapshotRoute.SKIP) {
            AppLogger.i(
                "组合里没有达到收盘口径的行情价，跳过冷启动补今日快照" +
                    "（${describeColdStartOutcome(outcome)}）",
                "StockDiaryApplication"
            )
            return
        }
        if (route == ColdStartSnapshotRoute.SYNC_RESULT) {
            val completed = outcome as? ColdStartRefreshOutcome.Completed ?: return
            if (saveTodaySnapshotIfEligible(
                    repository = repository,
                    result = completed.result,
                    tag = "StockDiaryApplication",
                    now = now
                )
            ) {
                AppLogger.i(
                    "冷启动补刷成功，已用本轮价格刷新今日快照（可覆盖 15:10 兜底点）",
                    "StockDiaryApplication"
                )
            }
            return
        }

        if (latestSnapshot == null) {
            AppLogger.i("无历史快照，创建今日快照", "StockDiaryApplication")
            // LocalDate.toString() 本身就是 yyyy-MM-dd，不必再走 DateTimeFormatter
            repository.createSnapshot(now.toLocalDate().toString())
            return
        }

        // 脏日期（非 yyyy-MM-dd）不能让整条「冷启动补今日快照」永久失效：
        // 从前这里直接 parse，一抛就被外层 catch 吞成一行日志，每次启动都失败、
        // 要等 Worker 跑一轮才自愈，期间当天净值为空。按「没有可用历史快照」处理。
        val latestDate = runCatching { LocalDate.parse(latestSnapshot.date) }.getOrNull()

        if (latestDate == null) {
            val todayKey = today.toString()
            // 今日已有快照就绝不动它：createSnapshot 是「同日覆盖」语义，会删掉当日旧行。
            // 脏日期只影响「最后一条是哪天」的判断，不该成为覆盖今天的理由。
            if (snapshotRepository.getSnapshotByDate(todayKey) != null) {
                AppLogger.w(
                    "最新快照日期不可解析（${latestSnapshot.date}），但今日已有快照，跳过重建",
                    "StockDiaryApplication"
                )
                return
            }
            AppLogger.w(
                "最新快照日期不可解析（${latestSnapshot.date}），按无历史快照处理",
                "StockDiaryApplication"
            )
            repository.createSnapshot(todayKey)
            return
        }

        // 落点层与准入层共用一套口径：今日午间价点允许被今天的收盘价覆盖。
        // 2026-12-19 起手改点也不再豁免（刷新只改价格，份额由用户自己记）。
        val todayKey = today.toString()
        val replaceReason = todaySnapshotReplaceReason(
            latestDate = latestDate,
            today = today,
            closeSnapshotExistsToday = closeSnapshotExistsToday
        )
        if (replaceReason != TodaySnapshotReplaceReason.REPLACE) {
            when (replaceReason) {
                TodaySnapshotReplaceReason.KEEP_CLOSE_SNAPSHOT -> AppLogger.i(
                    "今日已有 15:00 后的收盘点，跳过冷启动覆盖",
                    "StockDiaryApplication"
                )
                TodaySnapshotReplaceReason.KEEP_FUTURE_DATE -> AppLogger.i(
                    "最新快照日期（$latestDate）晚于今天，跳过冷启动补点",
                    "StockDiaryApplication"
                )
                TodaySnapshotReplaceReason.REPLACE -> Unit
            }
            return
        }
        // 只补今天一条，绝不逐日回填缺口。
        //
        // 为什么不能逐日补：repository.createSnapshot(date) 内部取的是
        // 「当前资产」（assetDao.getAllAssets().first()），并不按 date
        // 回放历史价格。缺快照的日子如果也补，每天都会拿到同一个
        // 「今天」的净资产——历史净值曲线在缺口段变成一条直线
        // （诊断日志里连续四天 netAssets 一模一样即此症状），
        // 比缺口本身更有害：用户会误以为那几天真的没波动。
        if (latestDate.isBefore(today)) {
            val gapDays = ChronoUnit.DAYS.between(latestDate, today)
            AppLogger.i(
                "跳过历史快照回填：最新为 $latestDate，距今 $gapDays 天（无历史价格，不伪造净值）；已创建今日快照",
                "StockDiaryApplication"
            )
        } else {
            // latestDate == today 且不是收盘点：今日午间价点，收盘后用当前价格覆盖
            AppLogger.i(
                "今日已有午间价快照，收盘后用当前价格覆盖",
                "StockDiaryApplication"
            )
        }
        try {
            // LocalDate.toString() 本身就是 yyyy-MM-dd，不必再走 DateTimeFormatter
            repository.createSnapshot(todayKey)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.e("补全今日快照失败: ${e.message}", e, "StockDiaryApplication")
        }
    }

    /** 把补刷结果渲染成一句日志归因（与快照判定的分支保持一一对应） */
    private fun describeColdStartOutcome(outcome: ColdStartRefreshOutcome): String =
        when (outcome) {
            ColdStartRefreshOutcome.NotAttempted -> "未触发补刷"
            ColdStartRefreshOutcome.Cancelled -> "补刷被取消，本轮未完成"
            ColdStartRefreshOutcome.Failed -> "补刷异常，本轮未完成"
            is ColdStartRefreshOutcome.Completed -> {
                val result = outcome.result
                "成功 ${result.successCount} / 失败 ${result.failedCount} / " +
                    "跳过 ${result.skippedCount}，判定 ${snapshotSkipReason(result).name}"
            }
        }

    // ---------------------------- StartupSteps 实现 ----------------------------

    override suspend fun scheduleDailySnapshot() {
        try {
            // 空库不排每日快照：Worker 侧虽有同样的空组合守卫，但没必要为一个
            // 空组合每天唤醒设备跑一轮库查询。用户导入资产后的下一次冷启动
            // 会自然补上调度（hasAnyAsset 变 true），不需要 SharedPreferences 标记。
            if (!container.assetRepository.hasAnyAsset()) {
                AppLogger.i("资产为空，跳过每日快照调度", "StockDiaryApplication")
                return
            }
            SnapshotScheduler.scheduleDailySnapshot(appContext)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.e("调度快照失败: ${e.message}", e, "StockDiaryApplication")
        }
    }

    override suspend fun scheduleAutoPriceSync() {
        try {
            if (container.priceSyncPreferencesManager.isAutoSyncEnabled()) {
                // runImmediately=false：只把周期任务挂上，**不在冷启动时立刻跑一轮**。
                //
                // 原先走 scheduleDailySync()（默认 runImmediately=true → initialDelay=0），
                // 于是每次打开 App 都立刻跑一轮全量同步。组合一大（实测 240 个标的，一轮
                // 38~61 秒），这一轮正好压在用户刚进 App 的时刻——界面上的数字在几十秒里
                // 陆续跳变，主观感受就是「每次进来都要重新加载一遍，还很慢」。
                // 周期任务本来就会按 15 分钟（盘中）/4 小时续期，不必抢在启动这一刻。
                //
                // 用户在设置里**打开开关**的那一下仍然立即执行（SettingsScreen 走
                // scheduleDailySync()），那才是「我刚开，想马上看到效果」的时机。
                PriceSyncScheduler.scheduleSmartSync(appContext, runImmediately = false)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.e("调度自动价格同步失败: ${e.message}", e, "StockDiaryApplication")
        }
    }

    /**
     * 分红补齐的周期任务（[DividendPrefetchScheduler]）。
     *
     * 与每日快照同样的空库守卫：没有股票/基金时不唤醒设备；导入资产后的下一次
     * 冷启动会自然补上调度。调度频次与单轮预算见 Scheduler/Worker 的 KDoc。
     */
    override suspend fun scheduleDividendPrefetch() {
        try {
            if (!container.assetRepository.hasAnyAsset()) {
                AppLogger.i("资产为空，跳过分红补齐调度", "StockDiaryApplication")
                return
            }
            DividendPrefetchScheduler.schedule(appContext)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.e("调度分红补齐失败: ${e.message}", e, "StockDiaryApplication")
        }
    }

    /**
     * 一次性修复已存的 LD 锁仓脏符号（旧版币安导入落库的 LDBCHUSDT 等）。
     *
     * 见 [com.example.stockdiary.data.repository.AssetRepository.repairLdDirtySymbols]：
     * 用 SharedPreferences 守卫保证每个安装只跑一次，失败静默降级（下次启动可重试），
     * 绝不因为修复失败而拖垮启动。
     */
    override suspend fun repairLdDirtySymbols() {
        try {
            container.assetRepository.repairLdDirtySymbols()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.e("修复 LD 脏符号失败: ${e.message}", e, "StockDiaryApplication")
        }
    }

    /**
     * 一次性把「symbol 已是带市场前缀的可转债、type 仍是 FUND」的资产改回 STOCK。
     *
     * 见 [com.example.stockdiary.data.repository.AssetRepository.repairConvertibleBondTypeForms]：
     * 独立守卫键 + 只改 type + 失败可重试，不拖垮启动。
     */
    override suspend fun repairConvertibleBondTypeForms() {
        try {
            container.assetRepository.repairConvertibleBondTypeForms()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.e("修复可转债类型错配失败: ${e.message}", e, "StockDiaryApplication")
        }
    }

    /**
     * 一次性把「symbol 已是 `fund_` 前缀、type 却不是 FUND」的存量资产纠回 FUND。
     *
     * 见 [com.example.stockdiary.data.repository.AssetRepository.repairFundPrefixTypeForms]：
     * 独立守卫键（旧场外归一守卫已置位也能跑）+ 只改 type，失败可重试，不拖垮启动。
     */
    override suspend fun repairFundPrefixTypeForms() {
        try {
            container.assetRepository.repairFundPrefixTypeForms()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.e("修复 fund_ 前缀类型错配失败: ${e.message}", e, "StockDiaryApplication")
        }
    }

    /**
     * 内置节假日表覆盖到 2027 年底；表外的年份会静默退化成「只判断周末」，
     * 节假日会被当成交易日。启动时打一条明确 WARN，避免无声失效。
     *
     * 2026-12-10 起告警提前：原来只在「当年未被覆盖」时才会报，等于 12-31 装旧包、1-2 才更新时
     * 用户要先过一个错的元旦才知道。现在**每次冷启动**都检查，距表尾不足
     * [TradingCalendar.RENEWAL_LEAD_DAYS] 天就报——元旦前任意一次打开都会在诊断日志里留痕。
     * 判据是纯函数 [TradingCalendar.needsRenewalNotice]，这里只负责写日志（含怎么补）。
     */
    override suspend fun warnIfTradingCalendarOutdated() {
        val today = nowShanghai().toLocalDate()
        // 单一判据：阈值（45 天/未覆盖当年）只在 TradingCalendar.needsRenewalNotice 里定义一次，
        // 这里不重新比较日期，避免「告警阈值」在这两处各说一套。
        if (!TradingCalendar.needsRenewalNotice(today)) return
        val latest = TradingCalendar.latestCoveredYear
        if (!TradingCalendar.coversYear(today.year)) {
            AppLogger.w(
                "交易日历内置节假日表未覆盖 ${today.year} 年（最新 $latest），" +
                    "当前只会按周末判断，节假日可能被误当交易日；" +
                    "请到 common/TradingCalendar.kt 的 CLOSED_RANGES 补 ${today.year} 年上交所休市公告",
                "TradingCalendar"
            )
            return
        }
        AppLogger.w(
            "交易日历内置节假日表仅剩 ${TradingCalendar.daysUntilCoverageEnd(today)} 天" +
                "（覆盖到 ${TradingCalendar.coverageEndDate}，最新 $latest 年）；" +
                "过期后 $latest 年之后的节假日会被误当交易日，" +
                "请提前到 common/TradingCalendar.kt 的 CLOSED_RANGES 补 ${latest + 1} 年上交所休市公告",
            "TradingCalendar"
        )
    }

    /**
     * 一次性把「6 位场外基金代码被写成 sz 前缀」的存量资产改回 `fund_` 形态。
     */
    override suspend fun repairSzPrefixedFundForms() {
        try {
            container.assetRepository.repairSzPrefixedFundForms()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.e("修复 sz 前缀基金 symbol 形态失败: ${e.message}", e, "StockDiaryApplication")
        }
    }

    /**
     * 一次性把纯数字形态的场外基金 symbol 归一成 `fund_` 形态。
     *
     * 见 [com.example.stockdiary.data.repository.AssetRepository.repairOtcSymbolForms]：
     * 同样的 SharedPreferences 守卫 + 碰撞跳过 + 失败可重试的降级策略，
     * 绝不因为修复失败而拖垮启动。
     */
    override suspend fun repairOtcSymbolForms() {
        try {
            container.assetRepository.repairOtcSymbolForms()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.e("修复场外基金 symbol 形态失败: ${e.message}", e, "StockDiaryApplication")
        }
    }

    /**
     * 一次性把被误写成场外形态的可转债 symbol 改回 `sz/sh` 前缀、类型改回 STOCK。
     *
     * 见 [com.example.stockdiary.data.repository.AssetRepository.repairConvertibleBondSymbolForms]：
     * 独立守卫键 + 证据判定 + 碰撞跳过 + 失败可重试，不拖垮启动。
     */
    override suspend fun repairConvertibleBondSymbolForms() {
        try {
            container.assetRepository.repairConvertibleBondSymbolForms()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.e("修复可转债 symbol 形态失败: ${e.message}", e, "StockDiaryApplication")
        }
    }

    /**
     * 一次性把历史里形态不规范的老三板 symbol 归一成 `bj400xxx`。
     *
     * 见 [com.example.stockdiary.data.repository.AssetRepository.repairDelistedSymbolForms]：
     * 同样的 SharedPreferences 守卫 + 碰撞跳过 + 失败可重试的降级策略，
     * 绝不因为修复失败而拖垮启动。
     */
    override suspend fun repairDelistedSymbolForms() {
        try {
            container.assetRepository.repairDelistedSymbolForms()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.e("修复老三板 symbol 形态失败: ${e.message}", e, "StockDiaryApplication")
        }
    }

    /**
     * 歧义符号双源探测（启动期后台任务，**不**走 `runAssetRepair` 脚手架）。
     *
     * 见 [com.example.stockdiary.data.repository.AssetRepository.probeAmbiguousSymbols]：
     * 内部已有候选上限、单候选超时与整轮预算，异常一律不外抛；这里的 try/catch 只是
     * 「后台任务失败绝不拖垮启动」的最后一道保险（例如 DB 打不开）。
     */
    override suspend fun probeAmbiguousSymbols() {
        try {
            container.assetRepository.probeAmbiguousSymbols()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.e("歧义符号探测失败: ${e.message}", e, "StockDiaryApplication")
        }
    }

    /**
     * 一次性清理快照表同日多行（保留 timestamp 最大的一条）。
     *
     * 见 [com.example.stockdiary.data.repository.AssetRepository.repairDuplicateSnapshots]：
     * SharedPreferences 守卫保证每个安装只跑一次，失败静默降级（下次启动可重试），
     * 绝不因为修复失败而拖垮启动。
     */
    override suspend fun repairDuplicateSnapshots() {
        try {
            val deleted = container.assetRepository.repairDuplicateSnapshots()
            if (deleted > 0) {
                AppLogger.i("清理同日重复快照 $deleted 行", "StockDiaryApplication")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.e("清理同日重复快照失败: ${e.message}", e, "StockDiaryApplication")
        }
    }

    /**
     * 崩溃日志的磁盘裁剪（原来在启动块的末尾裸调用）。
     *
     * **不加 try/catch**：原来就没有，加了会把「中断后续步骤」变成「静默跳过」。
     */
    override suspend fun pruneCrashFiles() {
        GlobalExceptionHandler.pruneCrashFiles()
    }

    /**
     * 上次导出写到一半被杀的 `.tmp` 残件清理（原来在启动块的末尾裸调用）。
     *
     * **不加 try/catch**：同 [pruneCrashFiles]。
     */
    override suspend fun cleanupStaleTempExports() {
        DataExporter.getInstance(appContext).cleanupStaleTempExports()
    }
}
