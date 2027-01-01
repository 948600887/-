package com.example.stockdiary.ui.viewmodels

import android.content.Context
import com.example.stockdiary.data.repository.DividendIncomeLoader
import com.example.stockdiary.data.repository.DividendIncomeUseCase
import com.example.stockdiary.data.prefs.DashboardPreferencesManager
import com.example.stockdiary.data.repository.AssetRepository
import com.example.stockdiary.data.repository.DividendRepository
import com.example.stockdiary.data.sync.PriceSyncCoordinator
import com.example.stockdiary.data.sync.PriceSyncRequest
import com.example.stockdiary.data.price.SyncProgress
import com.example.stockdiary.data.price.SyncResult
import com.example.stockdiary.data.sync.SyncScenario
import com.example.stockdiary.data.sync.SnapshotWriteOrigin
import com.example.stockdiary.data.sync.saveTodaySnapshotIfEligible
import com.example.stockdiary.database.Asset
import com.example.stockdiary.utils.AppLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch

/**
 * 首页与持仓页共用的两段式刷新执行器。
 *
 * 两个页面的刷新控制流此前是两份近似复制：置刷新态 → 空资产守卫 → 拆同步/收入两个范围 →
 * phase-1 强制同步 + 当日快照 → phase-2 抓分红 + 落缓存 → 统一收尾（错误映射、限流提示、
 * 完成事件）。任何一边改了收尾时序，另一边就漂移（例如「同步超时」文案只在一页出现）。
 *
 * 这里只收敛**控制流**，页面状态字段的映射留在各自 ViewModel 的 [IncomeRefreshUi] 实现里：
 * 两个 UiState 的字段名与文案本来就不同（`realAnnualIncome` vs `estimatedAnnualDividend`），
 * 硬套一个数据类反而更难读。
 *
 * 首页独有的「收入写入 epoch / 30s 合并窗口」通过 [IncomeWritePolicy] 注入，不是两套骨架。
 */
internal class TwoPhaseRefreshRunner(
    private val scope: CoroutineScope,
    private val context: Context,
    private val repository: AssetRepository,
    private val incomeUseCase: DividendIncomeUseCase,
    private val preferencesManager: DashboardPreferencesManager,
    private val dividendRepository: DividendRepository,
    private val exceptionHandler: CoroutineExceptionHandler
) {

    /**
     * 执行一次「同步 → 快照 → 重算收入」。
     *
     * @param tag 日志标签（DashboardVM / PortfolioVM）
     * @param scenario 同步场景，决定 forceRefresh 等策略
     * @param currentAssets 当前全部资产
     * @param assetsFrameReady Room 首帧是否已到（区分「加载中」与「真的没资产」）
     */
    fun refresh(
        tag: String,
        scenario: SyncScenario,
        currentAssets: List<Asset>,
        assetsFrameReady: Boolean,
        ui: IncomeRefreshUi,
        incomePolicy: IncomeWritePolicy = IncomeWritePolicy()
    ) {
        synchronized(refreshLock) {
            val current = activeRefreshJob
            val currentOutcome = activeRefreshOutcome
            if (current != null && current.isActive && currentOutcome != null) {
                if (activeRefreshTag == tag) {
                    // 同一页自己那一轮还在途：本页 runRefresh 会自己写进度/结果，不再起等待者，
                    // 避免连点刷新产生多个等待协程重复回放、互相把 isRefreshing 提前收掉。
                    AppLogger.i("本页($tag)刷新已在进行，忽略重复触发", tag)
                    return
                }
                // 连点刷新 / 同步进行中再次触发：合并到在途轮次。
                // 不能再起一条协程——否则两条 phase-2 会并发重算并互相把 isRefreshing 置 false。
                // F-06：单飞是进程级的（首页与持仓页各自 new 一个 Runner，却共享同一套
                // PriceSyncCoordinator / 快照 / 偏好写入）；被别的页面占用时同样合并等待。
                val holder = activeRefreshTag
                // P3-04：同一页已经在等这一轮（连点两次），第二次不再追加等待者/重复回放。
                if (!waitingTags.add(tag)) {
                    AppLogger.i("本次($tag)已在等待在途轮次，忽略重复合并请求", tag)
                    return
                }
                AppLogger.i(
                    "已有刷新($holder)在进行，本次($tag)刷新合并到在途轮次（不重复发起）",
                    tag
                )
                // R-03：被合并的页面也要有可感知反馈——先置本页刷新态，等**这一轮**自己的
                // 结果对象（CompletableDeferred）完成后回放本轮的 syncResult/error，再收起刷新态；
                // 本页 scope 已取消则安静退出（finally 仍会清掉等待登记与刷新态）。
                //
                // P3-04（2026-12-31）：原先用「等 job.join() 后再读 lastCompletedResult/Error」，
                // 有三个洞：①早退轮（空资产）与取消轮不写完成态，合并页回放不到东西或回放到
                // 上一轮的旧结果；②join 返回到读字段之间若新轮已开始清空字段，会读到 null；
                // ③同一页重入会嵌套多个 join 并重复回放。改为每轮一个结果对象（本轮结束即
                // complete：正常轮带结果/错误，早退轮带早退文案，取消轮带空），等待方只认
                // 启动时捕获的那一个对象，与后续新轮完全隔离。
                ui.setRefreshing(true)
                val waiter = scope.launch {
                    try {
                        val outcome = currentOutcome.await()
                        outcome.syncResult?.let { ui.setPendingSyncResult(it) }
                        outcome.errorMessage?.let { ui.setErrorIfAbsent(it) }
                    } finally {
                        waitingTags.remove(tag)
                        ui.setRefreshing(false)
                    }
                }
                // 等待协程可能因 scope 已取消而根本没启动（finally 不执行），这里兜底清登记：
                // 否则该 tag 会永远留在 waitingTags 里，同标签的下一次合并会被误判成重复而忽略。
                waiter.invokeOnCompletion { waitingTags.remove(tag) }
                return
            }
            // 新一轮：每轮独立的结果对象。先 complete 再清空引用（见 job 的 finally），
            // 等待方持有的引用永远能拿到本轮结果。
            val roundOutcome = CompletableDeferred<RefreshOutcome>()
            activeRefreshOutcome = roundOutcome
            val job = scope.launch(exceptionHandler) {
                val self = currentCoroutineContext()[Job]
                try {
                    val outcome = runRefresh(tag, scenario, currentAssets, assetsFrameReady, ui, incomePolicy)
                    roundOutcome.complete(outcome)
                } catch (e: CancellationException) {
                    // P3-04：取消轮同样要收口——合并等待的页面不能永远挂着转圈，
                    // 也不能回放到上一轮的旧结果。
                    roundOutcome.complete(RefreshOutcome(syncResult = null, errorMessage = null))
                    throw e
                } catch (e: Throwable) {
                    // 兜底异常（exceptionHandler 会记日志）：合并页至少收起刷新态并拿到失败文案
                    roundOutcome.complete(
                        RefreshOutcome(
                            syncResult = null,
                            errorMessage = "刷新没能完成：${e.message ?: "未知错误"}"
                        )
                    )
                    throw e
                } finally {
                    synchronized(refreshLock) {
                        if (activeRefreshJob === self) {
                            activeRefreshJob = null
                            activeRefreshTag = null
                            activeRefreshOutcome = null
                        }
                    }
                }
            }
            activeRefreshJob = job
            activeRefreshTag = tag
        }
    }

    private suspend fun runRefresh(
        tag: String,
        scenario: SyncScenario,
        currentAssets: List<Asset>,
        assetsFrameReady: Boolean,
        ui: IncomeRefreshUi,
        incomePolicy: IncomeWritePolicy
    ): RefreshOutcome {
            ui.setRefreshing(true)
            ui.setError(null)

            // 首帧 Room 尚未发射、或确实没有任何资产时禁止继续：
            // - 空 priceAssets 会让 syncAllAssets 返回 SyncResult(0,0)；
            // - SyncSnapshotPolicy 把 0/0 判成可写快照，会用库里的旧价覆盖当日快照；
            // - 紧接着的 incomeUseCase.load(空) 会把 annualDividendCache 写成 0。
            if (currentAssets.isEmpty()) {
                ui.setRefreshing(false)
                val message = if (assetsFrameReady) "暂无资产可同步" else "资产数据加载中，请稍后再试"
                ui.setError(message)
                // P3-04：早退轮也返回结果对象——合并等待的页面回放同一句早退提示并收起刷新态
                return RefreshOutcome(syncResult = null, errorMessage = message)
            }

            // 两个范围，别混：
            // - priceAssets 用于同步，只含有行情的类型（存款/负债没有行情，传进去白占分母）；
            // - assetsOnly 用于收入计算，必须含银行存款，否则漏掉利息收入。
            val priceAssets = currentAssets.filter { it.type.isPriceSynced }
            val assetsOnly = currentAssets.filter { !it.type.isLiability }

            var syncResult: SyncResult? = null
            var syncError: String? = null
            try {
                syncResult = PriceSyncCoordinator.sync(
                    context = context,
                    repository = repository,
                    request = PriceSyncRequest(
                        scenario = scenario,
                        assets = priceAssets,
                        // 实时进度：刷新要跑完上百个标的，只转圈用户无从判断是在干活还是卡死
                        onProgress = { progress -> ui.setSyncProgress(progress) }
                    )
                )
                AppLogger.i(
                    "价格同步完成（成功 ${syncResult.successCount}，失败 ${syncResult.failedCount}）",
                    tag
                )
                // 全量手动刷新成功 → 覆盖当日快照（补齐手动路径，后台 Worker 早已这么做）：
                // ① 只挂全量手动刷新——batchSync/导入后同步/详情页单标的刷新都是子集刷新，
                //    全量快照会混入大量旧价；后台 Worker 有自己的存快照，不重复；
                // ② 完整性判定整体放行（仅手动刷新）：截断 / 全跳过 / 失败率过半都不拦——
                //    用户 2026-12-19 口径是「每天不能缺点」，同一天里混了新旧价的微小误差可接受，
                //    长期记录里会被时间抹平；
                //    （同日另拍板取消「手动修正优先」：刷新只改价格，份额是用户自己记的，手改点照样覆盖）
                // ③ 自动链路（Worker / 冷启动 / 21:30 / 21:40）不传这个来源，仍按原完整性门槛，
                //    周末等值点不会因为手动刷新这条放行被自动造出来；收盘点的兜底另由
                //    saveFloorSnapshotIfDayEmpty 在「当天完全没点」时补一个可区分的保底点；
                // ④ 放 phase-2（分红计算）前——快照只取决于价格（sync 内已逐标的落库），
                //    sync 一返回就能存、不必等分红；且避开「phase-2 中途协程被取消时，finally 里的
                //    suspend 调用立刻抛 CancellationException」的坑。
                saveTodaySnapshotIfEligible(
                    repository = repository,
                    result = syncResult,
                    tag = tag,
                    origin = SnapshotWriteOrigin.MANUAL_REFRESH
                )
            } catch (e: CancellationException) {
                // 取消（退后台 onStop / VM 销毁）时 rethrow 会跳过下面第二阶段的 finally，
                // isRefreshing 会永远停在 true、后续刷新全被挡死、界面一直转圈——
                // 这里补一次复位，保证取消路径刷新态也能收起（铁律：取消照旧重抛，不做吞）
                ui.setRefreshing(false)
                throw e
            } catch (e: Exception) {
                // 不捕获的话 isRefreshing 永远停在 true，后续刷新全被挡死、界面一直转圈
                AppLogger.w("同步失败: ${e.message}", tag)
                // 静默是最糟的反馈：用户点了刷新，转圈停下，什么也没发生
                syncError = e.message ?: "未知错误"
            } finally {
                // 价格同步这一段结束就把进度清掉：后面的收入计算是另一件事。
                // 不清的话标题会一直挂着「10 / 10」而转圈还在继续，看着像卡死
                ui.setSyncProgress(null)
            }

            // R-03：本页 phase-2 的失败文案（供合并页回放，随返回值交给本轮的结果对象）
            var incomeErrorMessage: String? = null
            try {
                // 这条是「同步完成后再算一次收入」，**不能** cacheOnly：
                // 用户刚刷新过行情，需要的是最新分红，不是缓存里的旧值。
                // 传 assetsOnly（含银行存款）而不是 priceAssets，否则漏掉利息收入。
                val result = incomeUseCase.load(assetsOnly, forceRefresh = false, tag = tag)
                incomePolicy.beforeApply?.invoke(result, assetsOnly, currentAssets)
                ui.applyIncome(result, assetsOnly)
                // 抓到就存缓存：下次进场同一批持仓直接命中。
                // A1 统一收口：经 persistAnnualDividendIncome 唯一写入点，两页共用同一口径。
                preferencesManager.persistAnnualDividendIncome(
                    assetsOnly,
                    result.recordsBySymbol,
                    result.totalAnnualIncome
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                incomeErrorMessage = e.localizedMessage ?: e.message ?: "未知错误"
                AppLogger.e("加载分红收入失败: ${e.message}", e, tag)
                ui.onIncomeFailed(incomeErrorMessage)
            } finally {
                // 结果反馈统一放到最后：转圈停下与提示出现应当同时发生。
                // 原先同步一结束就置完成结果，Snackbar 弹「刷新完成」时转圈还在为收入计算而转，
                // 用户会看到「已完成」的提示和一个仍在转的按钮，自相矛盾。
                // 只在没有更具体的错误时补通用错误，避免覆盖 phase-2 的失败文案。
                ui.setErrorIfAbsent(
                    when {
                        syncError != null -> "刷新失败：$syncError"
                        // 时间预算兜底：超时不抛错，但要让用户知道「这次没跑完」，
                        // 看到的是保留的上次数据，而不是转圈到天荒地老
                        syncResult?.truncatedByTimeLimit == true -> "同步超时，已保留上次数据"
                        else -> null
                    }
                )
                // 手动刷新撞过天天基金限流（514/429）→ 提示「部分场外基金分红没抓全」（非阻塞）
                if (dividendRepository.consumeOtcRateLimitWarning()) {
                    ui.setDividendWarning("今日部分场外基金分红因天天基金限流未能抓取完整，可稍后手动重试")
                }
                ui.setRefreshing(false)
                // 刷新成功才发完成事件（syncResult 为 null 表示同步阶段已抛异常，
                // 已走 error 反馈，不再弹「完成」以免与失败提示打架）
                syncResult?.let { ui.setPendingSyncResult(it) }
            }
            // P3-04：本轮结果对象（取消轮由调用方的 catch 收口，正常/phase-2 失败都走到这里）
            return RefreshOutcome(
                syncResult = syncResult,
                errorMessage = when {
                    incomeErrorMessage != null -> "加载分红收入失败：$incomeErrorMessage"
                    syncError != null -> "刷新失败：$syncError"
                    syncResult?.truncatedByTimeLimit == true -> "同步超时，已保留上次数据"
                    else -> null
                }
            )
        }

    companion object {
        /**
         * F-06：刷新单飞提升为**进程级**。
         *
         * 首页（DashboardViewModel）与持仓页（PortfolioViewModel）各自持有自己的 Runner 实例，
         * 原先锁与在途 job 是实例字段——两个页面同时刷新时两道 phase-2 会并发跑：
         * 同时写当日快照（同日先删后插互相顶掉）、同时重算并回写收入缓存与偏好。
         * 锁与在途句柄上收到进程级后，任一页面在刷时另一页直接合并等待。
         */
        private val refreshLock = Any()

        @Volatile
        private var activeRefreshJob: Job? = null

        /** 在途刷新所属日志标签（只用于合并日志，区分是哪一页占着单飞） */
        @Volatile
        private var activeRefreshTag: String? = null

        /**
         * P3-04：在途轮次的结果对象（每轮新建一个，轮次结束时 complete 后清引用）。
         * 合并等待方只 await 自己启动时捕获的那一个，不再共享「最近完成」字段——
         * 避免 join 后读字段时被新轮清零/覆盖。
         */
        @Volatile
        private var activeRefreshOutcome: CompletableDeferred<RefreshOutcome>? = null

        /** P3-04：已在等待当前在途轮次的页面标签，防止同一页连点产生多个等待者重复回放 */
        private val waitingTags: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

        /** P3-05：是否有刷新在途（持仓页批量同步据此接入同一互斥/合并） */
        internal fun isRefreshInProgress(): Boolean = synchronized(refreshLock) {
            activeRefreshJob?.isActive == true
        }

        /**
         * P3-05：等待在途刷新轮次完成并拿到本轮结果；没有在途轮次返回 null。
         *
         * 只 await 捕获到的那个结果对象（不会跨轮吃到新轮结果）；调用方协程被取消时
         * 原样抛出 CancellationException。
         */
        internal suspend fun awaitActiveRefreshOutcome(): RefreshOutcome? {
            val outcome = synchronized(refreshLock) { activeRefreshOutcome } ?: return null
            return outcome.await()
        }

        /** 测试专用复位：object 状态跨用例残留，@Before/@After 清掉在途句柄 */
        internal fun resetSingleFlightForTesting() {
            synchronized(refreshLock) {
                activeRefreshJob = null
                activeRefreshTag = null
                activeRefreshOutcome = null
                waitingTags.clear()
            }
        }
    }
}

/**
 * P3-04：一轮刷新结束后的可回放结果。
 *
 * [syncResult] 为 null 表示本轮没拿到同步结果（早退/取消/同步抛错）；
 * [errorMessage] 是给合并页回放的失败/早退文案（与页面自己收到的 error 同口径）。
 */
internal data class RefreshOutcome(
    val syncResult: SyncResult?,
    val errorMessage: String?
)

/**
 * 页面状态映射：执行器只负责「什么时候做什么」，具体写到哪个字段由各 ViewModel 决定。
 */
internal interface IncomeRefreshUi {
    fun setRefreshing(refreshing: Boolean)
    fun setError(message: String?)
    /** 仅在当前没有更具体的错误时写入（保留 phase-2 的失败文案）。 */
    fun setErrorIfAbsent(message: String?)
    fun setSyncProgress(progress: SyncProgress?)
    fun setPendingSyncResult(result: SyncResult)
    fun setDividendWarning(message: String)
    /** phase-2 成功：写入收入数字、每日预估、收息进度与状态文案。 */
    suspend fun applyIncome(result: DividendIncomeLoader.IncomeResult, assetsOnly: List<Asset>)
    /** phase-2 失败：写入页面各自的失败文案（状态行或 errorMessage）。 */
    fun onIncomeFailed(message: String)
}

/**
 * 首页独有的收入写入策略（可选注入）。
 *
 * 首页的进场重算与刷新 phase-2 会竞争 realAnnualIncome：刷新写完后，迟到的进场结果
 * 不能覆盖它。因此首页在写入前自增 epoch、记录写入时刻；持仓页不需要，用默认空策略。
 */
internal class IncomeWritePolicy(
    /** 写入收入前调用（首页：epoch 自增 + 记录 lastIncomeWriteAt + R6 日志）。 */
    val beforeApply: (suspend (
        result: DividendIncomeLoader.IncomeResult,
        assetsOnly: List<Asset>,
        allAssets: List<Asset>
    ) -> Unit)? = null
)
