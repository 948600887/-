package com.example.stockdiary.ui.viewmodels

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.lifecycle.viewModelScope
import com.example.stockdiary.data.repository.AssetRepository
import com.example.stockdiary.data.repository.AssetWriteSanitizer
import com.example.stockdiary.data.prefs.DashboardPreferencesManager
import com.example.stockdiary.data.prefs.DEFAULT_MONTHLY_EXPENSE
import com.example.stockdiary.data.repository.DividendIncomeUseCase
import com.example.stockdiary.data.dividend.DividendRecord
import com.example.stockdiary.data.dividend.cashDateOrNull
import com.example.stockdiary.data.repository.DividendRepository
import com.example.stockdiary.data.repository.SnapshotRepository
import com.example.stockdiary.data.repository.batchFailedSymbols
import com.example.stockdiary.data.repository.dividendCoverageHint
import com.example.stockdiary.common.MarketClock
import com.example.stockdiary.data.sync.SyncBudget
import com.example.stockdiary.database.Asset
import com.example.stockdiary.database.AssetType
import com.example.stockdiary.database.perTenSharesToAmount
import com.example.stockdiary.di.AppContainer
import com.example.stockdiary.utils.AppLogger
import com.example.stockdiary.data.price.ExchangeRateManager
import com.example.stockdiary.utils.PortfolioTotals
import com.example.stockdiary.utils.StockCodeManager
import com.example.stockdiary.utils.totalValueCny
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.time.Duration
import java.time.LocalDate
import java.time.YearMonth
import java.util.concurrent.atomic.AtomicLong

class CalendarViewModel(
    private val assetRepository: AssetRepository,
    /** 快照读写的真实入口（体检第 7 条：不再绕 AssetRepository 的一行转发） */
    private val snapshotRepository: SnapshotRepository,
    private val dividendRepository: DividendRepository,
    private val dashboardPreferencesManager: DashboardPreferencesManager,
    private val dividendIncomeUseCase: DividendIncomeUseCase
) : ViewModel() {

    data class UiState(
        val selectedTab: String = "资产日历",
        // 初值与全页「今天」同源：北京时间（MarketClock），不是设备时区。
        // 原先用 YearMonth.now()，非东八区设备跨月窗口内首屏会停在设备时区的上个月。
        val currentMonth: YearMonth = YearMonth.from(MarketClock.today()),
        val selectedDate: LocalDate? = null,
        val calendarData: Map<LocalDate, Double> = emptyMap(),
        val dividendDates: Set<LocalDate> = emptySet(),
        val dividends: List<Pair<String, List<DividendRecord>>> = emptyList(),
        /** 日历/分红用的资产（只含股票、基金、存款——它们才可能有分红/利息） */
        val assets: List<Asset> = emptyList(),
        /**
         * FIRE 计算器用的**全量资产**（含加密货币与负债）。
         *
         * 不能复用 [assets]：那份被裁成 STOCK/FUND/BANK_DEPOSIT，传给 FIRE 会漏掉负债
         * （负债恒 0）和加密货币，净资产、收入率、目标全错。按需加载（进页/打开计算器时），
         * 不参与日历签名去重，避免每次价格跳动都重组整页。
         */
        val fireAssets: List<Asset> = emptyList(),
        val isLoading: Boolean = true,
        /**
         * 手动刷新中（顶栏刷新按钮转圈、按钮置灰）。
         *
         * 与 [isLoading] 分开：isLoading 也覆盖首次加载/切月/切 Tab，那些场景下按钮该禁用但
         * **不该转圈**——转圈是「我按了刷新正在跑」的反馈，与资产页/持仓页同一套语义。
         */
        val isRefreshing: Boolean = false,
        val errorMessage: String? = null,
        /**
         * 「本轮有几个标的的分红没问到」的提示文案；null = 全部问到，不显示。
         *
         * 存在理由：批量读分红时单只失败（限流 / 退避中）返回的是空列表，与「确实没分红」
         * 完全同形，日历上那几格就静默少了一笔钱。文案与首页
         * 「N 个标的未取到分红，收入按已有数据估算」同一套口径
         * （由 [com.example.stockdiary.data.repository.dividendCoverageHint] 生成），
         * 不另造第二套说法。
         */
        val dividendCoverageHint: String? = null,
        val monthlyExpense: String = DEFAULT_MONTHLY_EXPENSE,
        val realAnnualIncome: Double = 0.0
    )

    private val _uiState = MutableStateFlow(UiState())
    val uiState: StateFlow<UiState> = _uiState.asStateFlow()

    /**
     * 日历数据最近一次成功生成时所处的「今天」。
     *
     * 日历的「今天」格是**生成那一刻**固化的（[buildAssetCalendarMonth] 只在生成时把
     * 实时净值写进 today 格），进程跨天存活时它就过期了：昨天的格挂着旧实时值、
     * 今天这格永远是 0（「暂无数据」），本月总览也停在昨天的值。午夜翻日协程与
     * [onScreenResumed] 都靠它判断要不要重算。
     */
    private var generatedOnDate: LocalDate? = null

    /**
     * 已生成的日历结果缓存，按 (Tab, 月份, 资产签名) 分片，避免切月/切 Tab 时重复重算（B④）。
     *
     * 必须声明在 init 之前：init 里启动的协程在单元测试用的 UnconfinedTestDispatcher 下会
     * **同步跑到构造期内**，若放在 init 之后，属性初始化顺序还没轮到它就被访问 → 拿到 null →
     * 首调 generateCalendarData 直接 NPE，init 协程被炸死（连锁：loadDividendIncome 永远不执行、
     * calendarData 恒为空）。生产环境用真实 Main 调度器会延后到构造完成后才跑，所以不暴露，但仍是
     * 一颗雷。这里把声明前移彻底排掉。
     *
     * 失效时机：forceRefresh / invalidateCache 时整体清空；资产签名变化（init 流）、回前台、午夜都会
     * 触发失效，保证数据新鲜。今天实时净值等动态字段的保鲜仍由既有重算触发（refresh/资产变更/午夜/回前台）保证。
     */
    private val calendarCache = mutableMapOf<String, CalendarResult>()

    /**
     * 当前日历生成任务。切月/切 Tab/刷新前先取消上一个：
     * - 旧任务在 withContext(IO) 里的大查询/分红预取不再白跑（取消会随协程树传播到预取子协程）；
     * - 取消的协程不会走到结果写回，过期结果不可能覆盖新状态；
     * - CancellationException 已在生成函数里单独重抛，取消不会变成「加载失败」的误报。
     */
    private var generationJob: Job? = null

    /**
     * 年度收入（喂给 FIRE）重算任务，**独立于** [generationJob]。
     *
     * 资产变更触发的收入重算是「数据变更的产物」，不是「当前 Tab/月份视图的产物」：
     * 挂在生成任务的 then 上会被 selectTab/selectMonth 的 cancel 一并取消，导致切页后
     * [UiState.realAnnualIncome] 永久停在旧口径（直到下一次资产变更）。这里用独立 Job，
     * 只在新一轮收入重算开始时取消上一轮，保证最新一次计算一定落地。
     */
    private var incomeJob: Job? = null

    /**
     * 收入重算失败时走 [UiState.dividendCoverageHint] 上屏的提示文案（P2-7，与首页一致）。
     *
     * 首页失败时会上屏「本次计算失败，显示的是上次结果」，日历页原先只记日志：
     * FIRE 用的年度收入停在旧值，用户完全看不出「这一次其实没算成」。
     * 复用同一个非阻塞提示通道，不让失败打断正常数据展示。
     */
    private val incomeFailureHint = "本次计算失败，显示的是上次结果"

    /**
     * 最近一次实时净资产快照（日期 + 值 + 单调序号）。
     *
     * 用途是「落库前校验新鲜度」：日历生成在 IO 线程里读到的价格可能早于
     * [refreshLiveAssets] 刚读到的实时值，若直接整体写回，今天格会被旧价覆盖。
     * 序号单调递增，生成开始时记下当时序号，提交时只有**更新的**快照才允许覆盖。
     */
    private data class LiveSnapshot(val date: LocalDate, val netAssets: Double, val seq: Long)

    @Volatile
    private var liveSnapshot: LiveSnapshot? = null
    private val liveSnapshotSeq = AtomicLong()

    /**
     * 分红预取单飞：同一时刻只允许一轮 prime+prefetch 在跑。
     *
     * 旧生成任务被取消时，[withLock] 会随协程取消一起释放锁，新任务立刻接手；
     * 新任务再执行 primeDividendCache 时缓存已被上一轮填好（或确实没填好），
     * 不会重复打同一批接口。预取本身在 [generationJob] 内，切月/切 Tab 取消任务即取消预取。
     */
    private val prefetchMutex = Mutex()

    private fun calendarCacheKey(tab: String, month: YearMonth, signature: String): String = "$tab|$month|$signature"

    /**
     * 天天基金限流提示（非阻塞）：本轮手动刷新撞过 514/429 时置位，
     * 由界面对应的 LaunchedEffect 弹 Snackbar 后调 [clearDividendWarning] 清空。
     * 与 uiState.errorMessage 分开，避免和「同步失败」混淆——限流只是「部分分红没抓全」。
     */
    private val _dividendWarning = MutableStateFlow<String?>(null)
    val dividendWarning: StateFlow<String?> = _dividendWarning.asStateFlow()

    fun clearDividendWarning() {
        _dividendWarning.value = null
    }

    private val supportedTypes = listOf(AssetType.STOCK, AssetType.FUND, AssetType.BANK_DEPOSIT)

    init {
        // 月度生活费唯一来源是 Manager 的偏好 Flow。这里先用当前副本填初值（volatile 读，
        // 不碰磁盘），随后订阅同一条流：别的页面（设置 → 自定义仪表盘 / 持仓页）改了月度支出，
        // 日历页的 FIRE 计算立即跟随，不再等重进页面才刷新。
        _uiState.update { state ->
            state.copy(monthlyExpense = dashboardPreferencesManager.preferences.value.monthlyExpense)
        }
        viewModelScope.launch {
            dashboardPreferencesManager.preferences
                .map { it.monthlyExpense }
                .distinctUntilChanged()
                .collect { expense ->
                    _uiState.update { state -> state.copy(monthlyExpense = expense) }
                }
        }

        viewModelScope.launch {
            // 类型过滤下推到 SQL（getAssetsByTypesFlow 的 WHERE type IN）：不再全表拉取后内存 filter，
            // 同步时 crypto/负债类资产的价格更新不会让这条流重发无关数据，配合下方签名去重，
            // 价格抖动不再触发「生成资产日历」白跑。首值直接放行、零延迟，不影响冷启动加载。
            assetRepository.getAssetsByTypesFlow(supportedTypes)
                .distinctUntilChanged { old, new -> calendarSignature(old) == calendarSignature(new) }
                .collect { assets ->
                    _uiState.update { state -> state.copy(assets = assets) }
                    launchGeneration(invalidateCache = true)
                    launchDividendIncome(assets)
                }
        }

        // 汇率版本变化（App 启动刷新 / 币安导入前刷新 / 设置页手动刷新 / 清库复位）后，
        // 重算当前 Tab 与月：收支日历的每日分红、资产日历「今天」格的净资产都按实时汇率折算，
        // 不重算的话格子/月汇总停在旧汇率，而 DividendDayDetail 已按 rateRevisionFlow 用新汇率
        // 重算明细 —— 同一笔分红在两处会显示不同金额。drop(1) 跳过订阅时的当前值，避免与
        // init 首轮生成重复；invalidateCache=true 强制重算（分红命中缓存，不额外回源）。
        viewModelScope.launch {
            ExchangeRateManager.rateRevisionFlow
                .drop(1)
                .distinctUntilChanged()
                .collect {
                    launchGeneration(forceRefresh = false, invalidateCache = true)
                    launchDividendIncome(_uiState.value.assets, forceRefresh = false)
                }
        }

        // 跨午夜自动重算。日历的「今天」格与本月总览都以生成那一刻为准，而资产签名去重
        // （上方 distinctUntilChanged）保证纯价格变动不触发重算——于是 App 进程跨天存活时
        // （用户晚上挂着 App 到零点后）没有任何东西会重画日历：新的一天那格永远是 0
        // 「暂无数据」、总览停在昨天的值（2026-10-25 零点后用户实测：25 号无金额、
        // 总览 ¥197773.49 比首页 ¥197827.41 少 53.92，根因即此）。每晚零点过 1 秒重算一次，
        // 代价可忽略（一次本地查询 + 一次实时净资产求和，无网络）。
        viewModelScope.launch {
            while (isActive) {
                // 「现在」只采一次：跨过零点后 delay 再采，否则两个 now() 之间跨日会把等待时长算错。
                // 日历的「今天」是业务日期，统一按北京时间（出国/跨零点也不跟随设备）。
                val now = MarketClock.now()
                val today = now.toLocalDate()
                val nextMidnight = today.plusDays(1).atStartOfDay(MarketClock.zone)
                delay(Duration.between(now, nextMidnight).toMillis() + 1000)
                val afterMidnight = MarketClock.today()
                if (generatedOnDate == afterMidnight) continue
                rollMonthIfFollowingToday(afterMidnight)
                launchGeneration(invalidateCache = true, today = afterMidnight)
                // C2：跨零点后一并重算「年度收入 / FIRE」。DividendIncomeCache 以 date 跨日为重算门控，
                // 这里走 forceRefresh=false：底层 records 未变就零网络复用，跨日则重算，避免 FIRE 停在旧值。
                // 收入计算不随生成任务取消（见 incomeJob 注释），跨零点被切页打断也不会丢。
                launchDividendIncome(_uiState.value.assets, forceRefresh = false)
            }
        }
    }

    /**
     * 界面回到前台时的保鲜检查：进程在后台被冻结（Doze）时，上面的午夜协程可能被推迟
     * 到解锁后才跑。回前台这一刻补查「生成日是否还是今天」，过期就立即重算，
     * 保证用户切回日历页看到的第一眼就是新一天的数。
     */
    /**
     * 每次进入日历页（Tab 切回）调用：与 ON_RESUME 同口径判断是否跨天。
     *
     * 跨天发生在别的 Tab 时，本页观察者尚未注册，切回来不会触发 ON_RESUME；
     * 这里按 generatedOnDate 判断：跨天则整体失效重算，同一天只刷新今天格实时值。
     */
    fun onScreenEntered(today: LocalDate = MarketClock.today()) {
        val generated = generatedOnDate
        if (generated != null && generated != today) {
            onScreenResumed(today)
        } else {
            refreshLiveAssets(today)
        }
    }

    fun onScreenResumed(today: LocalDate = MarketClock.today()) {
        val generated = generatedOnDate
        if (generated != null && generated != today) {
            // 跨天：缓存里今天格还是「0 / 昨天实时值」，必须整体失效重算，不能走缓存命中
            // （缓存命中不计为「已生成」，见 generateCalendarData）。
            rollMonthIfFollowingToday(today)
            refreshLiveAssets(today)
            launchGeneration(invalidateCache = true, today = today)
            launchDividendIncome(_uiState.value.assets, forceRefresh = false)
        } else {
            // 同一天：先把「今天」格刷成当前实时值。日历数据是按实时价生成后被签名去重冻结的，
            // 别页刷新落了新价，回前台/回 Tab 时这里必须跟上，否则今天格与首页差一截。
            refreshLiveAssets(today)
        }
    }

    /**
     * 跨月午夜：如果用户看的就是「生成那天所在的月份」，自动翻到新的当月。
     *
     * 否则 10/31 挂机到 11/1，页面还停在 10 月，11/1 那格永远是「暂无数据」；
     * 用户手动翻去看历史月份时不能动他的视图，所以只在「当前月 = 旧今天所在月」时翻。
     */
    private fun rollMonthIfFollowingToday(today: LocalDate) {
        val generated = generatedOnDate ?: return
        val nowMonth = YearMonth.from(today)
        val state = _uiState.value
        if (state.currentMonth == YearMonth.from(generated) && state.currentMonth != nowMonth) {
            _uiState.update { it.clearedForViewSwitch().copy(currentMonth = nowMonth) }
        }
    }

    /**
     * 切 Tab / 换月份 / 午夜翻月时先清掉上一视图的日历结果。
     *
     * 不清的后果：加载期间页面仍按新 Tab/新月份渲染旧 `calendarData` —— 切到收支日历时会把
     * 上一 Tab 的每日净资产按「收入」格式显示成「+273651」，翻月时「本月总览」仍汇总上个月的
     * 数据；生成失败（[generateCalendarData] 只写 errorMessage）时错数据还会长期残留。
     * 清空后加载期显示空网格/整屏进度（与首次加载一致），失败时也不再挂着别的视图的数字。
     */
    private fun UiState.clearedForViewSwitch(): UiState = copy(
        selectedDate = null,
        calendarData = emptyMap(),
        dividendDates = emptySet(),
        dividends = emptyList(),
        dividendCoverageHint = null,
        errorMessage = null
    )

    /**
     * 拉一次**全量资产**（含加密货币与负债），供 FIRE 与「今天」格使用。
     *
     * 两件事：
     * 1. 填 [UiState.fireAssets]——FIRE 不能拿裁剪后的日历资产，否则负债恒 0、加密不计；
     * 2. 用实时净资产覆盖当前月的「今天」格——日历签名去重不含价格，别页同步落价后，
     *    本页常驻进程里今天格不会自己更新（切 Tab 也只是重跑生成，价格仍是签名外的旧值）。
     *
     * 只查一次 Room、只改今天一个格子，不触发分红抓取，开销可以忽略。
     */
    fun refreshLiveAssets(today: LocalDate = MarketClock.today()) {
        viewModelScope.launch {
            try {
                val all = withContext(Dispatchers.IO) { assetRepository.getAllAssets().first() }
                val liveNetAssets = computeLiveNetAssets(all)
                // 先登记快照再写状态：生成任务提交时会用 seq 判断谁的读数更新，
                // 晚于生成开始的实时读数才允许覆盖「今天」格。
                liveSnapshot = LiveSnapshot(today, liveNetAssets, liveSnapshotSeq.incrementAndGet())
                _uiState.update { state ->
                    val todayInView = today.year == state.currentMonth.year &&
                        today.monthValue == state.currentMonth.monthValue
                    val data = if (state.selectedTab == "资产日历" &&
                        todayInView &&
                        state.calendarData.isNotEmpty()
                    ) {
                        state.calendarData + (today to liveNetAssets)
                    } else {
                        state.calendarData
                    }
                    // 简身：值没变就原样返回同一个 UiState 实例。StateFlow 用实例相等判断，
                    // 不 new 对象就不会发新状态，整页（尤其日历格子）不会被无意义的「回前台/
                    // 打开 FIRE」白白重组一次。注意 data 用 Map 内容相等比较，映射新建也无妨。
                    if (state.fireAssets == all && data == state.calendarData) {
                        state
                    } else {
                        state.copy(fireAssets = all, calendarData = data)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLogger.e("刷新日历实时资产失败: ${e.message}", e, "CalendarVM")
            }
        }
    }

    /**
     * 实时净资产：直接复用全 App 唯一口径 [PortfolioTotals.of]（负债按 [Asset.isDebt]、
     * 取绝对值求和），不再另写 `isLiability` 相减公式，避免与资产页/首页漂移。
     * 日历「今天」格与 FIRE 都依赖它。
     */
    private fun computeLiveNetAssets(assets: List<Asset>): Double =
        PortfolioTotals.of(assets).netAssets

    /**
     * 日历输出真正依赖的资产字段签名：symbol（取哪些分红）、**name**（详情卡/当日分红展示的
     * 资产名）、type、balance（收支日历折算金额）、currency（外币换算）、
     * interestRate / millionCopiesIncome（FIRE 的年化收入来自这里）。
     *
     * **不含 currentPrice/lastSyncTime 等实时字段**——它们变了不触发整轮重算
     * （见 init 里的 distinctUntilChanged）：一次全量刷新会让 Room 流重发 20+ 次，每轮重算都要
     * 预热分红缓存，纯属浪费。今天那格的实时价改由 [refreshLiveAssets] 单独补，开销只有一次
     * Room 查询。
     *
     * name 必须在签名里：`collect` 里的 `UiState.assets = assets` 也被同一条去重挡住，
     * 若签名不含 name，仅改名时详情卡会一直显示旧名称（直到其它字段变化或重建页面）。
     */
    private fun calendarSignature(assets: List<Asset>): String =
        assets.sortedBy { it.id }.joinToString(";") { asset ->
            "${asset.symbol}|${asset.name}|${asset.type}|${asset.balance}|${asset.currency}|" +
                "${asset.interestRate}|${asset.millionCopiesIncome}"
        }

    private suspend fun loadDividendIncome(assets: List<Asset>, forceRefresh: Boolean = false) {
        if (assets.isEmpty()) return
        try {
            // 非强制刷新（进页/切月/切 Tab）走 cacheOnly=true：只读缓存、不为了「预计收入」
            // 去敲几十个接口；连过期数据都没有（首次安装）时内部会自己走抓取流程。
            // 手动刷新（forceRefresh=true）则 cacheOnly=false，按刚抓回的最新分红重算年度收入，
            // 否则网格更新了、喂给 FIRE 的年度收入却停在旧缓存值（优化①）。
            val result = dividendIncomeUseCase.load(
                assets,
                forceRefresh = forceRefresh,
                tag = "CalendarVM",
                cacheOnly = !forceRefresh
            )
            _uiState.update { state ->
                state.copy(
                    realAnnualIncome = result.totalAnnualIncome,
                    // 上一轮失败留的提示在重算成功后清掉；生成阶段写的覆盖率提示
                    // （N 个标的未取到分红…）不是失败文案，不能误清。
                    dividendCoverageHint = state.dividendCoverageHint?.takeIf { it != incomeFailureHint }
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.e("计算分红收入失败: ${e.message}", e, "CalendarVM")
            _uiState.update { state ->
                state.copy(dividendCoverageHint = incomeFailureHint)
            }
        }
    }

    fun updateMonthlyExpense(expense: String) {
        _uiState.update { state -> state.copy(monthlyExpense = expense) }
        viewModelScope.launch {
            try {
                // 走 Manager 的原子「读-改-写」，只改月度生活费、其余字段原样保留，
                // 避免用陈旧副本整体回写覆盖别的页面刚改的偏好。
                dashboardPreferencesManager.updatePreferences { it.copy(monthlyExpense = expense) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLogger.e("保存月度生活费失败: ${e.message}", e, "CalendarVM")
            }
        }
    }

    /**
     * 取消上一轮生成并启动新一轮。
     *
     * 所有会改变「生成输入」（资产、Tab、月份、强制刷新）的入口都必须走这里：
     * 旧任务被取消后不会再写回结果，新任务的结果永远对应最新的 Tab/月份。
     *
     * ⚠️ 年度收入重算**不**挂在这里的 then 上：它由 [launchDividendIncome] 独立调度，
     * 否则会被切 Tab/切月一起取消，导致 FIRE 收入停在旧口径。
     */
    private fun launchGeneration(
        forceRefresh: Boolean = false,
        invalidateCache: Boolean = false,
        today: LocalDate = MarketClock.today()
    ) {
        generationJob?.cancel()
        generationJob = viewModelScope.launch {
            // 「今天」由调用方只采一次并向下传递：生成方与缓存保鲜日期必须基于同一个日期，
            // 否则跨零点瞬间可能生成 A 日的数据、却记成 B 日的保鲜标记。
            generateCalendarData(_uiState.value.assets, forceRefresh, invalidateCache, today)
        }
    }

    /**
     * 重算年度收入（喂给 FIRE）。独立 Job：只被「新一轮收入计算」取消，
     * 不随切 Tab/切月取消，保证资产变更/跨天/回前台触发的重算一定落地。
     */
    private fun launchDividendIncome(assets: List<Asset>, forceRefresh: Boolean = false) {
        incomeJob?.cancel()
        incomeJob = viewModelScope.launch {
            loadDividendIncome(assets, forceRefresh)
        }
    }

    fun selectTab(tab: String) {
        if (_uiState.value.selectedTab == tab) return
        // 与 selectMonth 一致：清掉选中日期与上一 Tab 的日历结果（旧 calendarData 是另一套
        // 口径——资产日历是每日净资产、收支日历是每日分红，混用会把净资产当收入显示；
        // 清空后加载期不再渲染旧数字，生成失败也不会残留到新 Tab）。
        _uiState.update { it.clearedForViewSwitch().copy(selectedTab = tab) }
        launchGeneration()
    }

    fun selectMonth(month: YearMonth) {
        if (_uiState.value.currentMonth == month) return
        // 清掉选中日期与上一月份的日历结果：详情卡否则会显示一个当前月不存在的日期，
        // 月汇总也会在加载期/生成失败时继续汇总上个月的数字。
        _uiState.update { it.clearedForViewSwitch().copy(currentMonth = month) }
        launchGeneration()
    }

    fun selectDate(date: LocalDate?) {
        _uiState.update { state -> state.copy(selectedDate = date) }
    }

    /**
     * 顶栏刷新：强制重抓分红 + 按最新实时价重算「今天」那格。
     *
     * 与资产页/持仓页同一套交互（按钮置灰 + 转圈），也是本页唯一能主动触发
     * `forceRefresh=true` 的入口——没有它，分红缓存过期后只能靠切 Tab / 切月，
     * 今天那格也只能等跨天才会跟上最新价。
     */
    fun refresh() {
        if (_uiState.value.isRefreshing) return
        _uiState.update { it.copy(isRefreshing = true) }
        // 刷新同样替换掉上一轮生成：否则切月后立刻点刷新，两轮生成会并发跑，
        // 后完成的那轮可能把先完成的（更新的）结果覆盖掉。
        generationJob?.cancel()
        generationJob = viewModelScope.launch {
            val today = MarketClock.today()
            try {
                generateCalendarData(_uiState.value.assets, forceRefresh = true, today = today)
                // 优化①：强制重抓分红后，年度收入（喂给 FIRE 计算器）必须按最新数据重算，
                // 否则日历分红网格刷新了、FIRE 的年度收入却停在旧缓存值。
                // 走独立 Job：刷新即使随后被切页取消，收入重算也不会凭空消失。
                launchDividendIncome(_uiState.value.assets, forceRefresh = true)
                // P3-17（2026-12-31）：等年度收入重算落地再收转圈。原先发起后立刻进 finally
                // 把 isRefreshing 置 false，用户看到的「刷新完成」与 FIRE 年度收入更新不是同一刻：
                // 收入重算还在跑时 FIRE 仍显示旧值。收入 job 本身仍独立（切月/切 Tab 取消刷新时
                // 它不会被连带取消，见 launchDividendIncome 的说明）。
                incomeJob?.join()
                // 手动刷新撞过天天基金限流（514/429）→ 提示「部分场外基金分红没抓全」（非阻塞）
                if (dividendRepository.consumeOtcRateLimitWarning()) {
                    _dividendWarning.value = "今日部分场外基金分红因天天基金限流未能抓取完整，可稍后手动重试"
                }
            } catch (e: CancellationException) {
                // 切月/切 Tab 打断刷新属于正常取消：不清错误态、不弹「刷新失败」
                throw e
            } finally {
                // 取消也会走到这里：转圈必须停，否则界面会一直转。
                _uiState.update { it.copy(isRefreshing = false) }
            }
        }
    }

    fun clearError() {
        _uiState.update { state -> state.copy(errorMessage = null) }
    }

    private suspend fun generateCalendarData(
        assets: List<Asset>,
        forceRefresh: Boolean = false,
        invalidateCache: Boolean = false,
        today: LocalDate = MarketClock.today()
    ) {
        if (forceRefresh || invalidateCache) calendarCache.clear()
        if (assets.isEmpty()) {
            _uiState.update { state -> state.copy(
                isLoading = false,
                calendarData = emptyMap(),
                dividendDates = emptySet(),
                dividends = emptyList(),
                // 没有标的就没有「没问到」的问题：提示必须跟着一起清掉，
                // 否则删光持仓后旧提示会一直挂在页面上
                dividendCoverageHint = null,
                errorMessage = null
            ) }
            return
        }
        val requestState = _uiState.value
        val cacheKey = calendarCacheKey(requestState.selectedTab, requestState.currentMonth, calendarSignature(assets))
        // 生成开始这一刻的实时快照序号：提交时只有序号更大的快照（= 生成期间/之后新读的实时价）
        // 才允许覆盖「今天」格，避免用生成开始前读到的旧价整体写回。
        val liveSeqAtStart = liveSnapshotSeq.get()
        // 缓存命中（非强制刷新、未要求失效、且同 (Tab, 月) 已算过）：直接复用，避免切月/切 Tab 反复重算
        if (!forceRefresh && !invalidateCache && calendarCache.containsKey(cacheKey)) {
            val cached = calendarCache[cacheKey]!!
            // 缓存命中不是「生成」：不更新 generatedOnDate，否则跨天回前台会把「昨天的缓存」
            // 误记成今天已生成，新的一天那格永远是 0。
            _uiState.update { state -> state.copy(
                isLoading = false,
                // 缓存里的今天格是生成当时的实时值；若之后 refreshLiveAssets 读了更新的实时价，
                // 这里必须保留实时值，不能被旧缓存整体覆盖。
                calendarData = overlayNewerLiveToday(
                    cached.calendarData,
                    state.selectedTab,
                    state.currentMonth,
                    today,
                    cached.generatedLiveSeq
                ),
                dividendDates = cached.dividendDates,
                dividends = cached.dividends,
                // 缓存里也带着这一轮的失败标的：命中缓存不是「这次都问到了」，
                // 提示必须跟着缓存一起还原，否则切月/切 Tab 回来后提示会莫名消失
                dividendCoverageHint = dividendCoverageHint(cached.failedSymbols.size),
                errorMessage = null
            ) }
            return
        }
        _uiState.update { state -> state.copy(isLoading = true, errorMessage = null) }
        // 顶层兜底：内部虽返回 Result，但 withContext 链路上的意外异常不能让 viewModelScope 崩溃
        val result = try {
            withContext(Dispatchers.IO) {
                // 资产日历「今天」格的实时净资产需要全量资产（含负债/加密）。
                // 普通切月/切 Tab 复用 fireAssets（进页已由 refreshLiveAssets 加载，省一次 Room）；
                // 手动刷新（forceRefresh）必须重新读库：fireAssets 不随价格/汇率/后台同步更新，
                // 页面停留期间变化后若复用它，「今天」格会停在进页时的旧价（与刷新按钮 KDoc
                // 「按最新实时价重算今天那格」矛盾）。新读数同时登记 liveSnapshot 与 fireAssets，
                // 供缓存命中路径与 FIRE 复用。
                val allAssets = if (forceRefresh) {
                    assetRepository.getAllAssets().first().also { fresh ->
                        liveSnapshot = LiveSnapshot(today, computeLiveNetAssets(fresh), liveSnapshotSeq.incrementAndGet())
                        _uiState.update { state -> state.copy(fireAssets = fresh) }
                    }
                } else {
                    _uiState.value.fireAssets.ifEmpty { assetRepository.getAllAssets().first() }
                }
                if (requestState.selectedTab == "资产日历") {
                    generateAssetCalendarData(requestState.currentMonth, assets, forceRefresh, allAssets, today)
                } else {
                    generateIncomeCalendarData(requestState.currentMonth, assets, forceRefresh, today)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.e("生成日历数据异常: ${e.message}", e, "CalendarVM")
            _uiState.update { state -> state.copy(isLoading = false, errorMessage = "日历数据加载失败，请重试") }
            return
        }
        val currentState = _uiState.value
        if (currentState.selectedTab != requestState.selectedTab || currentState.currentMonth != requestState.currentMonth) {
            return
        }
        result.onSuccess { calendarResult ->
            // 生成成功才更新「保鲜日期」：失败的生成不算数，下次回前台还要重试
            generatedOnDate = today
            // 缓存本次结果，供后续切回同 (Tab, 月) 时直接复用（B④）。同时记下生成起始的
            // 实时快照序号：缓存命中时据此判断实时值是否比缓存里的今天格更新。
            calendarCache[cacheKey] = calendarResult.copy(generatedLiveSeq = liveSeqAtStart)
            // 用 update{} 原子读-改-写：不能直接拿上面读到的 currentState 去 copy，
            // 期间 loadDividendIncome 等协程可能已经写过 uiState，那会把它们的更新整体冲掉。
            // 「今天」格在落库前再校验一次新鲜度：生成期间 refreshLiveAssets 可能已读了更新的
            // 实时净资产，用序号判断，更新的才覆盖，避免旧价写回。
            _uiState.update { state -> state.copy(
                isLoading = false,
                calendarData = overlayNewerLiveToday(
                    calendarResult.calendarData,
                    state.selectedTab,
                    state.currentMonth,
                    today,
                    liveSeqAtStart
                ),
                dividendDates = calendarResult.dividendDates,
                dividends = calendarResult.dividends,
                // 分红覆盖不全时给一条非阻塞提示：这几格的金额可能偏低，但**不是**数据错了
                dividendCoverageHint = dividendCoverageHint(calendarResult.failedSymbols.size),
                errorMessage = null
            ) }
        }.onFailure { e ->
            _uiState.update { state -> state.copy(
                isLoading = false,
                errorMessage = "日历数据生成失败"
            ) }
            AppLogger.e("生成日历数据失败: ${e.message}", e, "CalendarViewModel")
        }
    }

    /**
     * 用**更新的**实时快照覆盖「资产日历」当前月的今天格。
     *
     * @param newerThanSeq 生成/缓存对应的快照序号；快照序号必须严格更大才算更新，
     *   否则可能把生成开始前读到的旧价写回。
     */
    private fun overlayNewerLiveToday(
        data: Map<LocalDate, Double>,
        tab: String,
        month: YearMonth,
        today: LocalDate,
        newerThanSeq: Long
    ): Map<LocalDate, Double> {
        if (tab != "资产日历") return data
        if (month.year != today.year || month.monthValue != today.monthValue) return data
        val snapshot = liveSnapshot ?: return data
        if (snapshot.date != today || snapshot.seq <= newerThanSeq) return data
        return data + (today to snapshot.netAssets)
    }

    private data class CalendarResult(
        val calendarData: Map<LocalDate, Double>,
        val dividendDates: Set<LocalDate>,
        val dividends: List<Pair<String, List<DividendRecord>>>,
        /**
         * 本轮「分红没问到」的标的（判据见 [batchFailedSymbols]）。
         *
         * 与 [dividends] 里「有空列表的标的」是两件事：这里的是**未知**，不是「确定没有」。
         * 界面据此提示「N 个标的未取到分红」，避免把一次限流说成「这些票今年没分红」。
         */
        val failedSymbols: Set<String> = emptySet(),
        /** 生成/缓存时对应的实时快照序号，缓存命中时用于判断实时值是否更新 */
        val generatedLiveSeq: Long = 0L
    )

    /**
     * 合并同代码多账户资产，并预热/补抓分红缓存。被 [generateAssetCalendarData] 与
     * [generateIncomeCalendarData] 共用——两者前段「合并资产 + primeDividendCache + prefetchDividends」
     * 完全一致，抽出避免逐字重复（B③）。
     *
     * @return 合并后的资产列表（按 symbol 聚合 balance），供后续逐标的取分红。
     */
    private suspend fun prepareMergedAssets(assets: List<Asset>, forceRefresh: Boolean): List<Asset> {
        // 同代码多账户：按 symbol 合并 balance 后再遍历，避免详情卡分红金额 N 倍放大
        // （见 [aggregateAssetsBySymbol] 的 KDoc）。
        val mergedAssets = aggregateAssetsBySymbol(assets).values.toList()
        val symbols = mergedAssets.mapNotNull { it.symbol }
        // 冷启动不强制重抓：先宽口径批量读把库里有记录的标的预热进内存缓存（零网络、2 次 IO），
        // 只让「连过期数据都没有」的标的去联网。forceRefresh=true（用户主动刷新）时
        // primeDividendCache 直接放行全部，走原来的全量重抓路径。
        // 整段放在单飞锁里：并发生成（例如刷新与切月擦肩而过）不会各跑一遍预取。
        prefetchMutex.withLock {
            val needFetch = dividendRepository.primeDividendCache(symbols, forceRefresh)
            if (needFetch.isNotEmpty()) {
                dividendRepository.prefetchDividends(
                    symbols = needFetch,
                    forceRefresh = forceRefresh,
                    // 日历预取只能吃自己的独立子预算（总预算的 2/5，封顶 30s），
                    // 不能拿整轮 70s——否则分红阶段会把价格同步的预算一起吃光。
                    timeBudgetMs = SyncBudget.prefetchPhaseBudget(SyncBudget.MANUAL_SYNC_TIME_LIMIT_MS)
                )
            }
        }
        return mergedAssets
    }

    private suspend fun generateAssetCalendarData(
        month: YearMonth,
        assets: List<Asset>,
        forceRefresh: Boolean,
        allAssets: List<Asset>,
        today: LocalDate
    ): Result<CalendarResult> = try {
        Result.success(withContext(Dispatchers.IO) {
            if (assets.isEmpty()) {
                return@withContext CalendarResult(
                    buildAssetCalendarMonth(month, emptyMap(), liveNetAssetsToday = 0.0, today = today),
                    emptySet(),
                    emptyList()
                )
            }

            val viewingCurrentMonth = today.year == month.year && today.monthValue == month.monthValue

            // 只查"显示月 1 号 00:00（北京时间）"起的快照，而不是把整张 asset_snapshots
            // 表都 load 进内存再按月筛：老用户积攒几百天每日快照时整表读取纯属浪费 IO，
            // 且月与月之间互不影响。下方仍按 date 精确归到当月，多查到的"当月之后"的行会被丢弃。
            // 用北京时间把"当月 1 号 00:00"换算成 epoch millis（与快照 date 的归属同一口径）。
            val monthStartMillis = month.atDay(1)
                .atStartOfDay(MarketClock.zone)
                .toInstant()
                .toEpochMilli()
            val monthSnapshots = snapshotRepository.getSnapshotsSinceSync(monthStartMillis).mapNotNull { snapshot ->
                val date = try {
                    LocalDate.parse(snapshot.date)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    null
                }
                if (date != null && date.year == month.year && date.monthValue == month.monthValue) {
                    date to snapshot.netAssets
                } else {
                    null
                }
            }

            // 「今天」这一格不读快照，按当前持仓实时算——与资产页/首页完全同口径
            // （全部非负债资产 totalValueCny 合计 − 负债合计，正是两页「净资产」的算法）。
            // 当日快照是过去某时刻按当时价格/汇率固化的值：存下之后汇率（6h TTL 回源）或
            // 加密货币价（默认不自动同步）再动、或同步被时间预算截断而不存快照，资产页早已
            // 换成新值，日历还挂着旧快照——用户实测同一天两页差 0.01 元，根因就在这里。
            // 过去的日子仍用快照：历史记录的本职就是定格那一天。只看当月才算，翻旧月不白查全表。
            // 直接复用传入的 allAssets（含负债/加密），不再重复查 Room——从前这里每次切月/
            // 切 Tab 都发一次全表查询，纯属浪费 IO；算法与 [computeLiveNetAssets] 共用，防漂移。
            val liveNetAssetsToday = if (viewingCurrentMonth) {
                computeLiveNetAssets(allAssets)
            } else {
                0.0
            }
            val data = buildAssetCalendarMonth(
                month = month,
                snapshotNetAssets = monthSnapshots.toMap(),
                liveNetAssetsToday = liveNetAssetsToday,
                today = today
            )

            // 合并同代码多账户 + 预热/补抓分红缓存（与收支日历共用，见 prepareMergedAssets，B③）
            val mergedAssets = prepareMergedAssets(assets, forceRefresh)
            // 一次批量读取代逐 symbol 查询：缓存命中的标的一次拿齐，只有确实没数据的才在
            // 批量方法里回落到逐符号抓取（与原来的取数语义完全一致）。
            val symbols = mergedAssets.mapNotNull { it.symbol }
            val recordsBySymbol = dividendRepository.getDividendRecordsBatch(symbols)
            // 「没问到」的标的：不能当成「它没有分红」按 0 条渲染（见 batchFailedSymbols 的 KDoc）。
            // 判据就在这里定，界面只负责把数量显示出来
            val failedSymbols = batchFailedSymbols(
                symbols,
                recordsBySymbol,
                dividendRepository::wasLastFetchFailed
            )

            val dividendDates = mutableSetOf<LocalDate>()
            val dividends = mutableListOf<Pair<String, List<DividendRecord>>>()

            for (asset in mergedAssets) {
                val symbol = asset.symbol ?: continue
                try {
                val records = recordsBySymbol[symbol].orEmpty()
                // 照样只算一次日期：筛当月、记分红日、判是否已到账用的是同一个 LocalDate。
                // 按**到账日**（派息日，拿不到才除息日）而不是除息日：除息日只决定资格，
                // 钱 1~4 周后才到账——按除息日打标记会让钱还没到就显示「分」。
                // 并且只记已到账的（到账日不晚于今天）：日历上的「分」表示钱确实到了；
                // 还没到账的待收金额在 Dashboard 收息进度卡的「待收」行和下一笔倒计时里看
                val monthEntries = records.mapNotNull { record ->
                    val date = record.cashDateOrNull()
                    if (date == null) {
                        AppLogger.w("解析分红日期失败: ${record.exDividendDate}", "CalendarViewModel")
                        return@mapNotNull null
                    }
                    if (date.year == month.year && date.monthValue == month.monthValue && !date.isAfter(today)) {
                        date to record
                    } else {
                        null
                    }
                }
                if (monthEntries.isNotEmpty()) {
                    dividends.add(
                        calendarAssetKey(symbol, asset.currency) to monthEntries.map { it.second }
                    )
                    monthEntries.forEach { (date, _) -> dividendDates.add(date) }
                }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    AppLogger.w("获取 ${asset.name} 分红记录失败: ${e.message}", "CalendarViewModel")
                }
            }

            AppLogger.d(
                "生成资产日历: ${month.year}年${month.monthValue}月, 快照${monthSnapshots.size}天, 分红日${dividendDates.size}个",
                "CalendarViewModel"
            )

            CalendarResult(data, dividendDates, dividends, failedSymbols = failedSymbols)
        })
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Result.failure(e)
    }

    private suspend fun generateIncomeCalendarData(
        month: YearMonth,
        assets: List<Asset>,
        forceRefresh: Boolean,
        today: LocalDate
    ): Result<CalendarResult> = try {
        Result.success(withContext(Dispatchers.IO) {
            val data = mutableMapOf<LocalDate, Double>()
            for (day in 1..month.lengthOfMonth()) {
                data[month.atDay(day)] = 0.0
            }

            // 合并同代码多账户 + 预热/补抓分红缓存（与资产日历共用，见 prepareMergedAssets，B③）
            val mergedAssets = prepareMergedAssets(assets, forceRefresh)
            // 同资产日历：一次批量读取代逐 symbol 查询（语义一致，见 getDividendRecordsBatch）
            val symbols = mergedAssets.mapNotNull { it.symbol }
            val recordsBySymbol = dividendRepository.getDividendRecordsBatch(symbols)
            // 与资产日历同口径：没问到的标的单独记下来，不能按「没有分红」算 0
            val failedSymbols = batchFailedSymbols(
                symbols,
                recordsBySymbol,
                dividendRepository::wasLastFetchFailed
            )

            val dividendDates = mutableSetOf<LocalDate>()
            val dividends = mutableListOf<Pair<String, List<DividendRecord>>>()

            for (asset in mergedAssets) {
                val symbol = asset.symbol ?: continue
                try {
                    val records = recordsBySymbol[symbol].orEmpty()
                    // 同资产日历：按到账日归日、只算已到账的（到账日不晚于今天）。
                    // 原先按除息日归日，钱还没到就把金额计到了除息日那天
                    val monthEntries = records.mapNotNull { record ->
                        val date = record.cashDateOrNull() ?: return@mapNotNull null
                        if (date.year == month.year && date.monthValue == month.monthValue && !date.isAfter(today)) {
                            date to record
                        } else {
                            null
                        }
                    }

                    if (monthEntries.isNotEmpty()) {
                        dividends.add(
                            calendarAssetKey(symbol, asset.currency) to monthEntries.map { it.second }
                        )

                        monthEntries.groupBy { it.first }.forEach { (date, dayRecords) ->
                            dividendDates.add(date)
                            // 折算成人民币：同一天可能有多只外币基金派息，各自换汇后再累加，
                            // 否则美元/港币金额会按人民币数值直接相加，钱数被严重低估。
                            val totalAmount = ExchangeRateManager.toCny(
                                perTenSharesToAmount(
                                    dayRecords.sumOf { it.second.dividendPerShare.toDoubleOrNull() ?: 0.0 },
                                    asset.balance
                                ),
                                asset.currency
                            )
                            if (totalAmount > 0) {
                                data[date] = (data[date] ?: 0.0) + totalAmount
                            }
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    AppLogger.w("获取 ${asset.name} 分红记录失败: ${e.message}", "CalendarViewModel")
                }
            }

            AppLogger.d(
                "生成收支日历: ${month.year}年${month.monthValue}月, 分红记录${dividends.sumOf { it.second.size }}条",
                "CalendarViewModel"
            )

            CalendarResult(data, dividendDates, dividends, failedSymbols = failedSymbols)
        })
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Result.failure(e)
    }

    companion object {
        /**
         * 工厂统一用 lifecycle 的 viewModelFactory DSL：initializer 按请求的 modelClass 自动匹配，
         * 免去手写 create(modelClass) 逐个 cast 的样板（原 9 个 VM 各一份，漏改一个就是运行期 ClassCastException）。
         */
        fun factory(container: AppContainer): ViewModelProvider.Factory = viewModelFactory {
            initializer {
                CalendarViewModel(
                    assetRepository = container.assetRepository,
                    snapshotRepository = container.snapshotRepository,
                    dividendRepository = container.dividendRepository,
                    dashboardPreferencesManager = container.dashboardPreferencesManager,
                    dividendIncomeUseCase = container.dividendIncomeUseCase
                )
            }
        }
    }
}

/**
 * 资产日历单月格子数据：日期 → 当日净资产。纯函数，无 IO、无时钟（[today] 由调用方注入）。
 *
 * 口径：
 * - **过去的日子**取当日快照——历史记录的本职就是定格那一天的值；
 * - **今天**取 [liveNetAssetsToday]（实时净资产，与资产页/首页同公式：全部非负债资产
 *   `totalValueCny` 合计 − 负债合计）。当日快照是过去某时刻按当时价格/汇率固化的值，
 *   之后汇率（6h TTL 回源）或加密货币价（默认不自动同步）再动、或同步被时间预算截断
 *   而不存快照，日历这天就会与资产页对不上——用户实测同一天两页差 0.01 元，根因就是
 *   日历这天读的是旧快照而不是实时值。今天跟资产页保持一致，故实时值优先。
 *
 * [today] 不在 [month] 内（翻旧月/看未来月）时不发生覆盖，整月都是快照与 0；
 * 无快照的日子保持 0.0（界面显示「暂无数据」）。
 */
internal fun buildAssetCalendarMonth(
    month: YearMonth,
    snapshotNetAssets: Map<LocalDate, Double>,
    liveNetAssetsToday: Double,
    today: LocalDate
): Map<LocalDate, Double> {
    val data = mutableMapOf<LocalDate, Double>()
    for (day in 1..month.lengthOfMonth()) {
        data[month.atDay(day)] = 0.0
    }
    snapshotNetAssets.forEach { (date, value) ->
        if (date.year == month.year && date.monthValue == month.monthValue) {
            data[date] = value
        }
    }
    if (today.year == month.year && today.monthValue == month.monthValue) {
        data[today] = liveNetAssetsToday
    }
    return data
}

/** 多账户合并键：规范化代码 + 币种（不同币种不能合并，也不能沿用第一条的币种）。 */
internal fun calendarAssetKey(normalizedSymbol: String, currency: String): String =
    "$normalizedSymbol|${currency.uppercase()}"

/**
 * 分红明细用的「代码 + 币种 → 资产」索引：**同代码同币种多账户先把数量合并**。
 *
 * 日历金额是逐条资产累加的（同一只股票在两个账户各有一笔，两笔都该计入），
 * 而详情卡要靠持仓数量反查金额。若直接 `associateBy`，只会留下最后一条，
 * 明细金额就会比格子/月汇总少一个账户。这里按 (规范代码, 币种) 分组、balance 求和；
 * 同代码但币种不同的账户各自保留独立分组，不沿用第一条的币种。
 */
internal fun aggregateAssetsBySymbol(assets: List<Asset>): Map<String, Asset> =
    assets.mapNotNull { asset ->
        // 读侧聚合按**归一键**分组：库里的存量符号可能还有 fund_/纯数字、大小写等旧形态，
        // 直接按原始 symbol 分组会把同一只基金算成两笔、日历金额翻倍。
        asset.symbol?.let {
            val normalized = AssetWriteSanitizer.normalizeStoredSymbol(asset.type, it)
            calendarAssetKey(normalized, asset.currency) to asset
        }
    }
        .groupBy({ it.first }, { it.second })
        .mapValues { (key, group) ->
            val first = group.first()
            // 合并后的资产也统一带归一代码：下游按 asset.symbol 去查分红缓存/聚合金额，
            // 单账户未合并时若保留旧写法（600900），就会与归一键（sh600900）对不上而查空。
            first.copy(
                symbol = key.substringBefore('|'),
                balance = group.sumOf { it.balance }
            )
        }
