package com.example.stockdiary.ui.viewmodels

import com.example.stockdiary.common.DateFormats
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.lifecycle.viewModelScope
import com.example.stockdiary.data.calculator.MonthlyReturn
import com.example.stockdiary.data.calculator.SnapshotAmountEditor
import com.example.stockdiary.data.calculator.SnapshotAmountInput
import com.example.stockdiary.data.calculator.SnapshotAnalyzer
import com.example.stockdiary.data.calculator.SnapshotStats
import com.example.stockdiary.data.prefs.DashboardPreferencesManager
import com.example.stockdiary.data.repository.AssetRepository
import com.example.stockdiary.data.repository.SnapshotRepository
import com.example.stockdiary.data.sync.shouldWarnIntradaySnapshot
import com.example.stockdiary.common.MarketClock
import com.example.stockdiary.database.Asset
import com.example.stockdiary.database.AssetSnapshot
import com.example.stockdiary.database.DatabaseAuditCache
import com.example.stockdiary.di.AppContainer
import com.example.stockdiary.utils.AppLogger
import com.example.stockdiary.utils.isDisplayEquivalentTo
import com.example.stockdiary.utils.toLocalDate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Duration
import java.time.LocalDate

@OptIn(ExperimentalCoroutinesApi::class)
class HistoryViewModel(
    private val assetRepository: AssetRepository,
    /** 快照读写全部走本仓库：不再经 [AssetRepository] 的一行转发（体检第 7 条） */
    private val snapshotRepository: SnapshotRepository,
    private val dashboardPreferencesManager: DashboardPreferencesManager,
    /**
     * 启动体检缓存的脏日期快照行数；为 0 时历史页跳过 `getInvalidDateSnapshots` 全表扫描。
     * 默认 null（未知）保持全量扫描，测试与未跑体检的场景行为不变。
     */
    private val cachedInvalidSnapshotDates: () -> Int? = { null }
) : ViewModel() {

    companion object {
        private val VALID_PERIODS = setOf("1W", "1M", "3M", "6M", "1Y", "ALL")

        /** 「全部」周期的分页大小：全量数据按此逐批读取/发出，避免首帧拉整表 */
        private const val ALL_PAGE_SIZE = 500

        /**
         * 工厂统一用 lifecycle 的 viewModelFactory DSL：initializer 按请求的 modelClass 自动匹配，
         * 免去手写 create(modelClass) 逐个 cast 的样板（原 9 个 VM 各一份，漏改一个就是运行期 ClassCastException）。
         */
        fun factory(container: AppContainer): ViewModelProvider.Factory = viewModelFactory {
            initializer {
                HistoryViewModel(
                    assetRepository = container.assetRepository,
                    snapshotRepository = container.snapshotRepository,
                    dashboardPreferencesManager = container.dashboardPreferencesManager,
                    cachedInvalidSnapshotDates = {
                        DatabaseAuditCache.getInstance(container.applicationContext)
                            .cachedInvalidSnapshotDates()
                    }
                )
            }
        }
    }

    data class UiState(
        val assets: List<Asset> = emptyList(),
        val snapshots: List<AssetSnapshot> = emptyList(),
        val filteredSnapshots: List<AssetSnapshot> = emptyList(),
        val monthlyReturns: List<MonthlyReturn> = emptyList(),
        val statistics: SnapshotStats? = null,
        val selectedPeriod: String = "1M",
        /** 自定义区间的起止日期（仅 [selectedPeriod] == "CUSTOM" 时用于查询；切走再切回保留上次选择） */
        val customStartDate: LocalDate? = null,
        val customEndDate: LocalDate? = null,
        val hasTodaySnapshot: Boolean = false,
        val isSaving: Boolean = false,
        val saveResult: Result<Unit>? = null,
        /** 保存/写操作的错误（Snackbar 用），与页面级 [loadError] 分开 */
        val errorMessage: String? = null,
        /** 首次读取（Room 首帧）是否已到；false 时页面显示加载态而不是「暂无历史数据」 */
        val snapshotsFrameReady: Boolean = false,
        /** 正在读取/重试；首次进页与点「重试」时为 true */
        val isLoading: Boolean = true,
        /** 读取流自身的异常（磁盘/Room）。与保存失败无关，页面级重试由 [refresh] 触发 */
        val loadError: String? = null,
        /**
         * 库里是否有**任何**快照（与当前周期无关）。
         *
         * 空态文案要区分「一条快照都没有」和「有快照但被当前周期滤掉了」。
         * [snapshots] 现在只装当前周期的行，用它判断会把「1周内没有」误报成「没有任何历史」，
         * 所以计数单独来自 DAO（见 [SnapshotWindow.totalCount]）。
         */
        val hasAnySnapshot: Boolean = false,
        /**
         * 「全部」周期分页是否已读完；其余周期始终为 true。
         *
         * 分页中间态（前 500 条旧快照）不能当成完整窗口：总览、期间增值、风险指标与
         * 「今日快照已保存」都会先按旧数据算一遍再跳变，页面在 false 时显示加载态。
         */
        val isSnapshotsPagedComplete: Boolean = true,
        /** 快照管理动作（删除/重存/编辑）正在执行，防重入与确认按钮禁用 */
        val isManagerOperating: Boolean = false,
        /** 快照管理弹窗内展示的错误（独立于页面级 Snackbar，避免被模态弹窗遮住） */
        val managerError: String? = null,
        /** 快照管理动作成功回执（弹窗内展示） */
        val managerNotice: String? = null
    )

    /** 周期选择：固定周期（1W/1M/…/ALL）或自定义起止日期 */
    private data class WindowSelection(
        val period: String,
        val customRange: CustomDateRange? = null
    )

    /** 当前周期查询结果 + 全库快照计数（计数只用于空态文案，不参与任何统计） */
    private data class SnapshotWindow(
        /** 当前周期**展示**行：只含窗口内的快照（不含窗口前基准点） */
        val rows: List<AssetSnapshot>,
        /**
         * 窗口前最近的一条基准点，**只参与区间计算**（目前是月度环比的首月基期），
         * 不进图表/列表/期间增值——否则「1周」会重新放出窗口外那一天的数据。
         */
        val base: AssetSnapshot?,
        val totalCount: Int,
        /** 分页是否已读到末尾；非分页周期直接为 true */
        val isComplete: Boolean = true
    )

    private val defaultPeriod = dashboardPreferencesManager.preferences.value.defaultPeriod
        .takeIf { it in VALID_PERIODS } ?: "1M"

    private val _uiState = MutableStateFlow(UiState())
    val uiState: StateFlow<UiState> = _uiState.asStateFlow()

    /**
     * 用户偏好（含 [com.example.stockdiary.data.prefs.DashboardPreferences.showHistoryMonthlyGrowth]
     * 等历史页相关开关）。直接复用 Manager 的全应用唯一偏好流，设置页改完开关立即推送过来，
     * 不再持有本地副本、也不需要 reload 补丁。
     */
    val preferences: StateFlow<com.example.stockdiary.data.prefs.DashboardPreferences> =
        dashboardPreferencesManager.preferences

    /**
     * 快照管理列表只在弹窗打开时订阅全表；关掉即停，不把「全量」带进日常历史页读取。
     */
    private val _snapshotManagerVisible = MutableStateFlow(false)

    val managerSnapshots: StateFlow<List<AssetSnapshot>> = _snapshotManagerVisible
        .flatMapLatest { visible ->
            if (!visible) {
                flowOf(emptyList())
            } else {
                snapshotRepository.getAllSnapshots().map { SnapshotAnalyzer.normalizeForManager(it) }
            }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    private val _selectedPeriod = MutableStateFlow(defaultPeriod)

    /**
     * 自定义区间（已应用值）。独立于 [_selectedPeriod]：切到固定周期时保留上次自定义区间，
     * 再切回「自定义」不必重新选日期。
     */
    private val _customRange = MutableStateFlow<CustomDateRange?>(null)

    /** 用户是否在本次会话内手动选过周期；选过就不再被「默认周期」覆盖（见 [reloadDefaultPeriod]） */
    private var periodChosenByUser = false

    private val dateFormatter = DateFormats.ISO_DATE_FORMATTER

    /**
     * 读取流的重试触发器。每次自增就取消旧订阅、重新订阅一次，
     * 用来把 [refresh]（重试按钮）接进读取链路，而不是只把旧状态重算一遍。
     */
    private val retryTrigger = MutableStateFlow(0)

    /** 最近一次构建窗口/「今日」标记时使用的北京日期；用于切回页面时判断是否跨天。 */
    @Volatile
    private var lastBuiltDay: LocalDate? = null

    init {
        // 资产、快照、周期合并成**一条**流：原来两个 collector 各自写 _uiState，
        // 周期变化与数据变化并发时会互相覆盖（后者拿到的 assets 可能还是旧值），
        // 且周期切换路径无法感知读取异常。合并后只有这一处写业务字段。
        viewModelScope.launch {
            retryTrigger.collectLatest {
                // 周期/自定义区间变化会取消旧查询、换一条新的 Room 查询，而不是继续把整表拉回来内存过滤
                combine(_selectedPeriod, _customRange) { period, range ->
                    WindowSelection(period, if (period == "CUSTOM") range else null)
                }
                    .distinctUntilChanged()
                    .collectLatest { selection ->
                        // 快照流已按 date 排序、同日去重并丢掉前导空快照（见 snapshotsFlowFor），
                        // 口径与历史页展示完全一致
                        combine(
                            assetRepository.getAllAssets(),
                            snapshotsFlowFor(selection)
                        ) { assets, window -> assets to window }
                            // 默认的 distinctUntilChanged 用全字段 equals，而 Asset 含
                            // lastSyncTime/lastUpdateTime——落价时它们必变，于是每次都判定"变了"并走一遍
                            // rebuildState（含月度/波动率/最大回撤等 O(n) 统计）。
                            // 改成按"界面真正依赖的字段"比较，只有内容真变了才重建。
                            .distinctUntilChanged { a, b ->
                                a.first.isDisplayEquivalentTo(b.first) && a.second == b.second
                            }
                            // 读取流异常不能把整页永远停在加载态：写页面级错误后结束本次订阅，
                            // 用户点「重试」由 retryTrigger 重新订阅
                            .catch { e ->
                                if (e is CancellationException) throw e
                                AppLogger.e("读取历史数据失败: ${e.message}", e, "HistoryVM")
                                _uiState.update {
                                    it.copy(
                                        isLoading = false,
                                        snapshotsFrameReady = true,
                                        // 读不出数据时上一次的「今日快照已保存」结论不再可信：
                                        // 顶栏同时靠 loadError 隐藏，这里清掉避免残留旧结论
                                        hasTodaySnapshot = false,
                                        loadError = "读取历史数据失败，请重试"
                                    )
                                }
                            }
                            .collect { (assets, window) ->
                                rebuildState(
                                    assets = assets,
                                    window = window,
                                    selection = selection
                                )
                            }
                    }
            }
        }

        // 跨午夜重算：hasTodaySnapshot（「今日已保存」）与周期窗口都以进程内的「今天」为准。
        // App 挂到零点后不重算的话，标记与窗口会停在昨天。
        viewModelScope.launch {
            while (isActive) {
                val now = MarketClock.now()
                val nextMidnight = now.toLocalDate().plusDays(1).atStartOfDay(MarketClock.zone)
                delay(Duration.between(now, nextMidnight).toMillis() + 1000)
                refreshForNewDay()
            }
        }
    }

    fun selectPeriod(period: String) {
        // 用户在本页手动选过周期后，本次会话内不再被「默认周期」覆盖
        periodChosenByUser = true
        if (period == "CUSTOM" && _customRange.value == null) {
            // 首次进入自定义：默认「本月 1 号 ~ 今天」，与常见账单 App 的默认区间一致
            val range = defaultCustomRange(MarketClock.today())
            _customRange.value = range
            _uiState.update {
                it.copy(customStartDate = range.start, customEndDate = range.end)
            }
        }
        _selectedPeriod.value = period
    }

    /**
     * 应用自定义日期区间（起止均含当天，上界不得晚于今天）。
     *
     * 校验不通过时只写页面 Snackbar 提示、不改已应用区间；通过后写入并切到「自定义」。
     */
    fun applyCustomRange(start: LocalDate, end: LocalDate) {
        val today = MarketClock.today()
        val error = when {
            start > end -> "开始日期不能晚于结束日期"
            end > today -> "结束日期不能晚于今天"
            else -> null
        }
        if (error != null) {
            _uiState.update { it.copy(errorMessage = error) }
            return
        }
        periodChosenByUser = true
        val range = CustomDateRange(start, end)
        _customRange.value = range
        _uiState.update {
            it.copy(customStartDate = range.start, customEndDate = range.end)
        }
        if (_selectedPeriod.value != "CUSTOM") _selectedPeriod.value = "CUSTOM"
    }

    /**
     * 应用设置页的「默认历史周期」。
     *
     * 本 VM 挂 Activity 作用域、默认周期只在构造时读一次；用户在设置里改了默认周期后，
     * 进历史页需要重新应用。偏好的唯一流在设置页写入时已同步更新，这里直接读内存即可，
     * 不需要再读磁盘。用户已经在本次会话内手动点过周期 chip 的，不覆盖他的选择。
     */
    fun reloadDefaultPeriod() {
        if (periodChosenByUser) return
        val period = dashboardPreferencesManager.preferences.value.defaultPeriod
            .takeIf { it in VALID_PERIODS } ?: "1M"
        if (!periodChosenByUser) _selectedPeriod.value = period
    }

    fun saveSnapshot() {
        // HST-04：重复触发/连点直接忽略（界面也会在加载未就绪时禁用入口）
        if (_uiState.value.isSaving) return
        viewModelScope.launch {
            _uiState.update { it.copy(isSaving = true, saveResult = null, errorMessage = null) }
            val result = runCatching {
                // 快照 date 是键型日期：按北京时间归属
                val today = MarketClock.today().format(dateFormatter)
                // createSnapshot 在「无持仓」时返回 null 表示**主动跳过**（不再删任何东西），
                // 文案要说出真实原因，而不是笼统的「创建快照失败」让用户以为系统出错、
                // 反复重试。真正的失败会抛异常（createSnapshot 已不再吞异常）。
                // 未知币种拒存也由 createSnapshot 统一校验，这里不重复实现。
                assetRepository.createSnapshot(today) ?: error("当天没有持仓，未保存快照")
            }.map { }
            // runCatching 会把协程取消也吞掉，必须重新抛出保证取消语义
            result.onFailure { if (it is CancellationException) throw it }
            result.onSuccess {
                AppLogger.i("Snapshot saved successfully", "HistoryVM")
            }.onFailure { e ->
                AppLogger.e("Failed to save snapshot: ${e.message}", e, "HistoryVM")
            }
            _uiState.update { current ->
                current.copy(
                    isSaving = false,
                    saveResult = result,
                    errorMessage = if (result.isFailure) {
                        result.exceptionOrNull()?.message ?: "保存失败"
                    } else null
                )
            }
        }
    }

    /**
     * 「盘中保存」提示判定：当前北京时间是否还在收盘前（15:00 前保存要提示价格可能非收盘价）。
     *
     * 原实现在 HistoryScreen 直接 import `data.sync` 的策略函数（P3-2：屏幕层不摸同步策略），
     * 现下沉到本 VM 转发，屏幕层只消费 VM。行为与旧实现逐字一致：提示只在用户点
     * 「保存」时计算一次（见 HistoryScreen 的 remember(showSaveDialog)），不生成常驻标签。
     */
    fun shouldWarnIntradayPrice(): Boolean = shouldWarnIntradaySnapshot()

    /**
     * 页面级「重试」：重新订阅读取流，而不是拿旧状态重算一遍。
     * 只重置加载态与页面错误，资产/快照数据本身由 Room 重新查询。
     */
    fun refresh() {
        _uiState.update { it.copy(isLoading = true, loadError = null) }
        retryTrigger.value++
        AppLogger.d("History data refresh requested", "HistoryVM")
    }

    /**
     * 回前台保鲜：跨天后「今日已保存」标记与周期窗口都要跟着新日期重算。
     * 进程被 Doze 冻结时午夜协程可能被推迟，回前台这一刻补查一次。
     */
    fun onScreenResumed() {
        reloadDefaultPeriod()
        refreshForNewDay()
    }

    /**
     * 每次进入历史页（Tab 切回 / 首次进入）调用。
     *
     * ON_RESUME 观察者只在「页面已经在组合里」时注册：跨天发生在别的 Tab 时，次回历史页
     * 不会触发 ON_RESUME（Activity 早已 resume）；这里按构建日判断是否跨天，跨了才重订阅，
     * 否则沿用已有窗口并只应用默认周期。
     */
    fun onScreenEntered() {
        reloadDefaultPeriod()
        if (lastBuiltDay != MarketClock.today()) refreshForNewDay()
    }

    /**
     * 跨天/回前台：重新订阅读取流，让「周期窗口起点」和「今天」按新日期重算。
     * 仅用内存旧列表重算不够——窗口下界仍是昨天的，Room 查询需要带上新的日期重新执行。
     * 不置 isLoading：已有数据时安静刷新，避免回前台闪一屏加载态。
     */
    private fun refreshForNewDay() {
        if (!_uiState.value.snapshotsFrameReady) return
        retryTrigger.value++
    }

    /**
     * 所选周期对应的快照流。
     *
     * - 非「全部」：**按周期查询**窗口内的行，并额外取窗口前最近的一条做基准点
     *   （用于期间增值/月度环比的基期，不把整表拉回内存再过滤）；
     * - 「全部」：全量 + 分批（分页读取，逐批发出，界面滚动前就能先看到前几批）。
     *
     * date 非法的历史脏数据仍按 timestamp 兜底纳入窗口，不静默丢弃。
     */
    private fun snapshotsFlowFor(selection: WindowSelection): Flow<SnapshotWindow> {
        val period = selection.period
        if (period == "CUSTOM") {
            // 自定义区间：起止都含当天；未设置时兜底默认本月（正常由 selectPeriod 初始化）
            val range = selection.customRange ?: defaultCustomRange(MarketClock.today())
            return customRangeFlow(range)
        }
        // 「今天」按北京时间取一次，窗口起点与上界同源，避免两次采样跨日
        val today = MarketClock.today()
        val startDate = periodWindowStart(period, today)
        if (startDate == null) return allSnapshotsPagedFlow()

        val start = startDate.toString()
        val todayText = today.toString()
        return combine(
            snapshotRepository.getSnapshotsInDateRange(start, todayText),
            dirtyDateSnapshotsFlow(),
            snapshotRepository.getSnapshotBeforeDate(start),
            snapshotRepository.getSnapshotCountFlow()
        ) { inRange, invalidDate, baseline, totalCount ->
            // SQL 只按 date 字符串做范围初筛：日历非法日期（2026-13-01 / 2026-02-30）的
            // 字符串可能落进范围，也可能在范围外但 timestamp 在窗口内。统一用同一口径复验
            // （HST-03），否则脏行会绕过 timestamp 兜底或漏掉。
            val checkedInRange = inRange.filter { isSnapshotInWindow(it, period, today) }
            val dirtyInWindow = invalidDate.filter { isSnapshotInWindow(it, period, today) }
            SnapshotWindow(
                // 只展示窗口内的行；基准点单独放 base，避免「1周」放出窗口外那一天
                rows = SnapshotAnalyzer.normalizeForDisplay(checkedInRange + dirtyInWindow),
                base = baseline,
                totalCount = totalCount
            )
        }
    }

    /**
     * 脏日期扫描短路：启动体检缓存明确为 0 行时，库里没有日历非法日期行，
     * 直接发空列表，不再订阅 `getInvalidDateSnapshots`（每次失效都会全表扫描）。
     * 缓存缺失（null）或 >0 时保持原全量扫描。
     */
    private fun dirtyDateSnapshotsFlow(): Flow<List<AssetSnapshot>> =
        if (cachedInvalidSnapshotDates() == 0) {
            flowOf(emptyList())
        } else {
            snapshotRepository.getInvalidDateSnapshots()
        }

    /** 自定义区间：按起止日期（含两端）查询，脏日期行按创建时刻兜底纳入 */
    private fun customRangeFlow(range: CustomDateRange): Flow<SnapshotWindow> {
        val startText = range.start.toString()
        val endText = range.end.toString()
        return combine(
            snapshotRepository.getSnapshotsInDateRange(startText, endText),
            dirtyDateSnapshotsFlow(),
            snapshotRepository.getSnapshotBeforeDate(startText),
            snapshotRepository.getSnapshotCountFlow()
        ) { inRange, invalidDate, baseline, totalCount ->
            // 同固定周期：SQL 结果按 date 口径复验，日历非法日期走 timestamp 兜底（HST-03）
            val checkedInRange = inRange.filter { isSnapshotInDateRange(it, range.start, range.end) }
            val dirtyInWindow = invalidDate.filter {
                isSnapshotInDateRange(it, range.start, range.end)
            }
            SnapshotWindow(
                rows = SnapshotAnalyzer.normalizeForDisplay(checkedInRange + dirtyInWindow),
                base = baseline,
                totalCount = totalCount
            )
        }
    }

    /**
     * 「全部」周期：全量读取但分批发出。
     *
     * Room 的 Flow 查询会把整表一次性送回来；历史数据多时首帧很重。这里用
     * COUNT/MAX(timestamp) 作失效信号，每次失效后按页（[ALL_PAGE_SIZE]）顺序读取并
     * 逐批 emit，界面可以先用前几批画图。快照写入仍会触发一次整体分页重读，
     * 但计算只在这条周期流上做，不再像旧实现那样对全表反复重算所有周期。
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    private fun allSnapshotsPagedFlow(): Flow<SnapshotWindow> =
        combine(
            snapshotRepository.getSnapshotCountFlow(),
            snapshotRepository.getSnapshotMaxTimestampFlow()
        ) { count, maxTimestamp -> count to maxTimestamp }
            .flatMapLatest { (count, _) ->
                flow {
                    val accumulated = mutableListOf<AssetSnapshot>()
                    var offset = 0
                    var emittedComplete = false
                    while (true) {
                        val page = snapshotRepository.getSnapshotsPage(ALL_PAGE_SIZE, offset)
                        if (page.isEmpty()) break
                        accumulated += page
                        val complete = page.size < ALL_PAGE_SIZE
                        val visible = accumulated.filter { isSnapshotInWindow(it, "ALL") }
                        emit(
                            SnapshotWindow(
                                rows = SnapshotAnalyzer.normalizeForDisplay(visible),
                                base = null,
                                totalCount = count,
                                isComplete = complete
                            )
                        )
                        emittedComplete = complete
                        if (complete) break
                        offset += ALL_PAGE_SIZE
                    }
                    // 行数正好是页大小整数倍时，最后一页之后的空页 break 不会再发一帧，
                    // 这里补一帧「已读完」，否则 UI 永远停在未完成态；空表也由这里补空完成帧。
                    if (!emittedComplete) {
                        val visible = accumulated.filter { isSnapshotInWindow(it, "ALL") }
                        emit(
                            SnapshotWindow(
                                rows = SnapshotAnalyzer.normalizeForDisplay(visible),
                                base = null,
                                totalCount = count,
                                isComplete = true
                            )
                        )
                    }
                }
            }

    private suspend fun rebuildState(
        assets: List<Asset>,
        window: SnapshotWindow,
        selection: WindowSelection
    ) {
        val period = selection.period
        if (!window.isComplete) {
            // 分页中间态（只读到前几批，按 timestamp 升序先出旧点）不能当完整窗口展示：
            // 不计算总览/统计/今日保存标记，仅标记未完成，页面据此继续显示加载态。
            _uiState.update { current ->
                current.copy(
                    assets = assets,
                    selectedPeriod = period,
                    customStartDate = selection.customRange?.start ?: current.customStartDate,
                    customEndDate = selection.customRange?.end ?: current.customEndDate,
                    hasAnySnapshot = window.totalCount > 0,
                    snapshotsFrameReady = true,
                    isLoading = false,
                    loadError = null,
                    isSnapshotsPagedComplete = false
                )
            }
            return
        }
        // 过滤 + 统计是 O(n) 计算（排序、波动率、最大回撤），挪到 Default 线程，
        // 不在主线程跑——历史页快照多时主线程会卡顿掉帧（#15）
        val (filtered, monthlyReturns, stats) = withContext(Dispatchers.Default) {
            // 数据流已按「周期查询 + 展示口径归一化」产出，这里不再重复过滤。
            // 唯一用到基准点的是月度环比：窗口首月若没有更早的月内快照，
            // 需要窗口前那一条做基期，否则首月那根柱子算不出来。
            val monthlyInput = window.base
                // 零资产基期没有参考意义（会把首月收益算成 0 → 涨幅），直接不参与
                ?.takeIf { it.totalAssets > 0.0 }
                ?.let { SnapshotAnalyzer.normalizeForDisplay(window.rows + it) }
                ?: window.rows
            val f = window.rows
            Triple(
                f,
                SnapshotAnalyzer.calculateMonthlyReturns(monthlyInput),
                SnapshotAnalyzer.analyze(f)
            )
        }
        // 「今日是否已保存」按北京时间判断，与快照写入的 date 同源
        val todayDate = MarketClock.today()
        lastBuiltDay = todayDate
        val today = todayDate.format(dateFormatter)
        // 今日快照是否已保存与所选窗口无关：自定义区间可能不含今天，此时不能看窗口内列表，
        // 要单独查一次今天的快照（固定周期窗口上界都是今天，沿用窗口内判断）。
        val hasToday = filtered.any { it.date == today } ||
            (period == "CUSTOM" && snapshotRepository.getSnapshotByDate(today) != null)
        _uiState.update { current ->
            current.copy(
                assets = assets,
                snapshots = filtered,
                filteredSnapshots = filtered,
                monthlyReturns = monthlyReturns,
                statistics = stats,
                selectedPeriod = period,
                customStartDate = selection.customRange?.start ?: current.customStartDate,
                customEndDate = selection.customRange?.end ?: current.customEndDate,
                hasTodaySnapshot = hasToday,
                hasAnySnapshot = window.totalCount > 0,
                snapshotsFrameReady = true,
                isLoading = false,
                loadError = null,
                isSnapshotsPagedComplete = true
            )
        }
    }

    fun clearSaveResult() {
        _uiState.update { it.copy(saveResult = null) }
    }

    fun clearError() {
        _uiState.update { it.copy(errorMessage = null) }
    }

    /** 打开/关闭快照管理列表（弹窗自身不做数据加载，交给 [managerSnapshots] 按需订阅） */
    fun setSnapshotManagerVisible(visible: Boolean) {
        _snapshotManagerVisible.value = visible
        // HST-02：打开与关闭都清一次。关闭后若在途操作才完成，旧回执可能晚到写回；
        // 下次打开必须从干净状态开始，不能把上一轮的「已删除/失败」带出来。
        clearManagerMessage()
    }

    /** 清掉快照管理弹窗内的错误/成功回执（用户关弹窗或开始下一个动作时） */
    fun clearManagerMessage() {
        _uiState.update { it.copy(managerError = null, managerNotice = null) }
    }

    /**
     * 快照管理三动作的统一入口守卫：同一时间只允许一个动作在途。
     * 结果写到弹窗内的 [UiState.managerError] / [UiState.managerNotice]——
     * 页面级 Snackbar 会被前台模态弹窗的遮罩盖住，管理操作必须在弹窗内给回执。
     */
    private fun startManagerOperation(): Boolean {
        if (_uiState.value.isManagerOperating) return false
        _uiState.update {
            it.copy(isManagerOperating = true, managerError = null, managerNotice = null)
        }
        return true
    }

    /** 快照管理：删除某一天（同日多行一并清掉），由 UI 二次确认后调用 */
    fun deleteManagedSnapshot(date: String) {
        if (!startManagerOperation()) return
        viewModelScope.launch {
            val result = runCatching { snapshotRepository.deleteSnapshotsByDate(date) }
            result.onFailure { e ->
                if (e is CancellationException) throw e
                AppLogger.e("删除快照失败: ${e.message}", e, "HistoryVM")
            }
            // 弹窗已关时不写回执：否则下次打开会看到上一轮的旧消息（HST-02）
            val visible = _snapshotManagerVisible.value
            _uiState.update { current ->
                current.copy(
                    isManagerOperating = false,
                    managerError = if (visible) {
                        result.exceptionOrNull()?.let { e -> "删除快照失败：${e.message}" }
                    } else null,
                    managerNotice = if (visible && result.isSuccess) "已删除 $date 的快照" else null
                )
            }
        }
    }

    /**
     * 快照管理：用当前持仓重存某一天。
     *
     * 与右上角「保存快照」走同一套 createSnapshot：汇率按重存时刻冻结、
     * 未知币种拒存、无持仓返回 null 不落库，保证历史点的口径与当日保存一致。
     */
    fun resaveManagedSnapshot(date: String) {
        if (!startManagerOperation()) return
        viewModelScope.launch {
            val result = runCatching {
                assetRepository.createSnapshot(date) ?: error("当天没有持仓，未保存快照")
            }
            result.onFailure { e ->
                if (e is CancellationException) throw e
                AppLogger.e("重存快照失败: ${e.message}", e, "HistoryVM")
            }
            val visible = _snapshotManagerVisible.value
            _uiState.update { current ->
                current.copy(
                    isManagerOperating = false,
                    managerError = if (visible) {
                        result.exceptionOrNull()?.let { e -> "重存快照失败：${e.message}" }
                    } else null,
                    managerNotice = if (visible && result.isSuccess) "已用当前持仓重存 $date 的快照" else null
                )
            }
        }
    }

    /**
     * 快照管理：手动修正某一天的五个分类金额（UI 已做二次确认，这里不再重复确认）。
     *
     * 五项资产全为 0 时拒绝保存：全 0 快照会被「丢弃前导空快照」规则从图表里隐藏，
     * 用户会以为保存丢了。与旧值一致时 repository 直接返回 false，不写库、不打标记；
     * 维护期/目标日期不存在同样返回 false——必须当失败回执，不能静默关闭像保存成功。
     */
    fun updateManagedSnapshot(date: String, input: SnapshotAmountInput) {
        if (!startManagerOperation()) return
        viewModelScope.launch {
            val result = runCatching {
                // 与 UI 同一句提示：UI 侧内联校验是第一道，这里是写入边界兜底
                require(SnapshotAmountEditor.isValid(input)) {
                    SnapshotAmountEditor.AT_LEAST_ONE_ASSET_MESSAGE
                }
                val written = assetRepository.updateSnapshotAmounts(date, input)
                if (!written) {
                    error("写入被拒绝（该日快照不存在、金额没有变化或当前处于数据维护期）")
                }
            }
            result.onFailure { e ->
                if (e is CancellationException) throw e
                AppLogger.e("编辑快照失败: ${e.message}", e, "HistoryVM")
            }
            val visible = _snapshotManagerVisible.value
            _uiState.update { current ->
                current.copy(
                    isManagerOperating = false,
                    managerError = if (visible) {
                        result.exceptionOrNull()?.let { e -> "编辑快照失败：${e.message}" }
                    } else null,
                    managerNotice = if (visible && result.isSuccess) "已保存 $date 的金额修改" else null
                )
            }
        }
    }
}

/**
 * 按周期过滤快照。窗口口径是 **date 字段**，不是创建时刻（timestamp）：
 * 用户看到的 X 轴刻度、期间增值起止、日历全是 date，过滤必须与它一致。
 * 按 timestamp 过滤会在两者错位时说谎——回填补出来的幽灵快照
 * （date 是被补的那天、timestamp 是补的时刻）会让「1周」放出 10 天数据
 * （2026-10-24 用户实测复现，快照 10/15、10/16 的 timestamp 晚到 10/17+）。
 *
 * date 解析不了的脏数据退回创建时刻比较，不静默丢弃。
 *
 * @param now 「今天」，可注入以便单测钉死窗口边界
 */
internal fun filterSnapshots(
    snapshots: List<AssetSnapshot>,
    period: String,
    now: LocalDate = MarketClock.today()
): List<AssetSnapshot> =
    SnapshotAnalyzer.normalizeForDisplay(
        snapshots.filter { isSnapshotInWindow(it, period, now) }
    )

/** 周期窗口起点；「全部」返回 null 表示不设下界 */
internal fun periodWindowStart(period: String, now: LocalDate = MarketClock.today()): LocalDate? =
    when (period) {
        "1W" -> now.minusDays(7)
        "1M" -> now.minusMonths(1)
        "3M" -> now.minusMonths(3)
        "6M" -> now.minusMonths(6)
        "1Y" -> now.minusYears(1)
        "ALL" -> null
        else -> now.minusMonths(1)
    }

/**
 * 快照是否落在周期窗口内。上界固定为「今天」（[now] 当天结束）：
 * 未来日期（设备时钟回拨、导入脏数据）不属于历史，不能进图表/统计。
 * date 是脏数据时退回创建时刻判断，不静默丢弃。
 */
internal fun isSnapshotInWindow(
    snapshot: AssetSnapshot,
    period: String,
    now: LocalDate = MarketClock.today()
): Boolean {
    val startDate = periodWindowStart(period, now)
    // 窗口边界的时间戳也按北京时间切分，和快照 date 的归属口径一致
    val zone = MarketClock.zone
    val startTime = startDate?.atStartOfDay(zone)?.toInstant()?.toEpochMilli() ?: Long.MIN_VALUE
    // 今天结束（明天 0 点，开区间）——未来日期快照一律不纳入
    val endTime = now.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
    val snapshotDate = snapshot.date.toLocalDate()
    return if (snapshotDate != null) {
        (startDate == null || !snapshotDate.isBefore(startDate)) && !snapshotDate.isAfter(now)
    } else {
        snapshot.timestamp in startTime until endTime
    }
}

/** 自定义区间（起止日期均含当天） */
internal data class CustomDateRange(val start: LocalDate, val end: LocalDate)

/** 首次进入自定义区间的默认范围：本月 1 号 ~ 今天（北京时间） */
internal fun defaultCustomRange(today: LocalDate = MarketClock.today()): CustomDateRange =
    CustomDateRange(start = today.withDayOfMonth(1), end = today)

/**
 * 快照是否落在自定义区间 [start]..[end]（含两端）。
 *
 * 与固定周期同一口径：按 date 字段比较；date 脏数据退回创建时刻（北京时间）判断，不静默丢弃。
 */
internal fun isSnapshotInDateRange(
    snapshot: AssetSnapshot,
    start: LocalDate,
    end: LocalDate
): Boolean {
    val zone = MarketClock.zone
    val startTime = start.atStartOfDay(zone).toInstant().toEpochMilli()
    val endTime = end.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
    val snapshotDate = snapshot.date.toLocalDate()
    return if (snapshotDate != null) {
        !snapshotDate.isBefore(start) && !snapshotDate.isAfter(end)
    } else {
        snapshot.timestamp in startTime until endTime
    }
}

/** 按自定义区间过滤快照（测试/复用入口，口径同 [customRangeFlow]） */
internal fun filterSnapshotsInRange(
    snapshots: List<AssetSnapshot>,
    start: LocalDate,
    end: LocalDate
): List<AssetSnapshot> =
    SnapshotAnalyzer.normalizeForDisplay(
        snapshots.filter { isSnapshotInDateRange(it, start, end) }
    )
