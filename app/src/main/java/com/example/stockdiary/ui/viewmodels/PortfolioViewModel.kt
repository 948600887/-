package com.example.stockdiary.ui.viewmodels

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.lifecycle.viewModelScope
import com.example.stockdiary.data.sync.PriceSyncCoordinator
import com.example.stockdiary.data.sync.PriceSyncRequest
import com.example.stockdiary.data.sync.SyncScenario
import com.example.stockdiary.data.prefs.DashboardPreferences
import com.example.stockdiary.data.prefs.DashboardPreferencesManager
import com.example.stockdiary.data.repository.AssetRepository
import com.example.stockdiary.data.repository.DividendIncomeLoader
import com.example.stockdiary.data.repository.DividendIncomeUseCase
import com.example.stockdiary.data.repository.DividendRepository
import com.example.stockdiary.data.dividend.dividendInputFingerprint
import com.example.stockdiary.data.prefs.SortOrder
import com.example.stockdiary.data.price.SyncProgress
import com.example.stockdiary.data.price.SyncResult
import com.example.stockdiary.database.Asset
import com.example.stockdiary.database.AssetType
import com.example.stockdiary.di.AppContainer
import com.example.stockdiary.utils.AppLogger
import com.example.stockdiary.utils.excludingDebts
import com.example.stockdiary.utils.isDisplayEquivalentTo
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler

/**
 * 归一化「移动到账户」弹窗里输入的新账户名；返回 null 表示不可提交。
 *
 * 账户名尾随空格会让 (symbol + account) 精确匹配失效、同一个账户在持仓分组里分家
 * （与 EditAssetDialog.kt 的账户 trim 约定一致），所以必须先 trim 再判空。
 * UI 的确认按钮启用态和 ViewModel 的写入都调用本函数，避免两处各写一份口径。
 */
internal fun normalizeNewAccountName(raw: String): String? = raw.trim().takeIf { it.isNotEmpty() }

/**
 * 持仓页 ViewModel。显式窄依赖（P2-3）：不再持有整个 [AppContainer]，
 * 只声明本页真正用到的仓库 / 用例 / 偏好管理与 Context，
 * 由 [factory] 从容器解包注入，便于单测逐项伪造。
 */
class PortfolioViewModel(
    private val assetRepository: AssetRepository,
    private val dividendIncomeUseCase: DividendIncomeUseCase,
    private val dividendRepository: DividendRepository,
    private val dashboardPreferencesManager: DashboardPreferencesManager,
    private val applicationContext: Context
) : ViewModel() {

    /**
     * 刷新路径的兜底异常处理。
     *
     * `viewModelScope` 用的是 SupervisorJob：子协程失败不会牵连兄弟，
     * 但失败本身仍会向上抛。没有 handler 的话，它会一路抛到线程默认的
     * UncaughtExceptionHandler —— 也就是用户看到的「闪退」。
     *
     * 刷新的失败原因千奇百怪（网络、解析、某个标的的数据特别），
     * 任何一个都不值得让整个 App 死掉：记录日志、提示用户、保持界面可用。
     *
     * 这是**兜底**不是修因。真因仍要靠日志定位，所以这里必须把堆栈打全。
     */
    private val refreshExceptionHandler = CoroutineExceptionHandler { _, throwable ->
        AppLogger.e(
            "刷新过程发生未捕获异常: ${throwable.message}",
            throwable,
            "PortfolioVM"
        )
        _uiState.update {
            it.copy(
                errorMessage = "刷新没能完成：${throwable.message ?: "未知错误"}",
                isRefreshing = false
            )
        }
    }

    /** 两段式刷新执行器：控制流与首页共用；本页没有额外的收入写入策略。 */
    private val refreshRunner by lazy {
        TwoPhaseRefreshRunner(
            scope = viewModelScope,
            context = applicationContext,
            repository = assetRepository,
            incomeUseCase = dividendIncomeUseCase,
            preferencesManager = dashboardPreferencesManager,
            dividendRepository = dividendRepository,
            exceptionHandler = refreshExceptionHandler
        )
    }

    /** 持仓页的状态映射：执行器只推进流程，字段写在这里。 */
    private val refreshUi = object : IncomeRefreshUi {
        override fun setRefreshing(refreshing: Boolean) {
            _uiState.update { it.copy(isRefreshing = refreshing) }
        }

        override fun setError(message: String?) {
            _uiState.update { it.copy(errorMessage = message) }
        }

        override fun setErrorIfAbsent(message: String?) {
            _uiState.update { if (it.errorMessage == null) it.copy(errorMessage = message) else it }
        }

        override fun setSyncProgress(progress: SyncProgress?) {
            _uiState.update { it.copy(syncProgress = progress) }
        }

        override fun setPendingSyncResult(result: SyncResult) {
            _uiState.update { it.copy(pendingSyncResult = result) }
        }

        override fun setDividendWarning(message: String) {
            _uiState.update { it.copy(dividendWarning = message) }
        }

        override suspend fun applyIncome(
            result: DividendIncomeLoader.IncomeResult,
            assetsOnly: List<Asset>
        ) {
            _uiState.update {
                it.copy(
                    estimatedAnnualDividend = result.totalAnnualIncome,
                    incomeCalculationStatus = null
                )
            }
            AppLogger.i("刷新完成：年度分红 ${result.totalAnnualIncome}", "PortfolioVM")
        }

        override fun onIncomeFailed(message: String) {
            _uiState.update { it.copy(errorMessage = "加载分红收入失败：$message") }
        }
    }

    /**
     * 持仓页状态机：一次「刷新 / 分红加载」会先后推进哪些字段，全在这里。
     *
     * 此前是 9 个各自为政的 MutableStateFlow（刷新态、进度、结果、分红汇总、
     * 分红 loading、状态文案、错误、限流提示），写入点散落在 refresh /
     * batchSync / loadDividendIncome / 异常 handler 里，「刷新到底改了什么」
     * 要翻遍半个文件才能答上；且 UI 同层 collect 九个流，任一个发射都整体重组，
     * 合并不损失重组粒度，只是少九次订阅。
     *
     * 不并进来的三个：[existingAccounts]（增删资产时才动，与刷新无关）、
     * [preferences]（回前台 reload 语义独立）、[expandedGroups]（纯 UI 交互态）。
     */
    data class PortfolioUiState(
        val assets: List<Asset> = emptyList(),
        val isRefreshing: Boolean = false,
        val syncProgress: SyncProgress? = null,
        val estimatedAnnualDividend: Double = 0.0,
        val dividendLoading: Boolean = false,
        val incomeCalculationStatus: String? = null,
        val errorMessage: String? = null,
        val dividendWarning: String? = null,
        /** 批量删除结果（成功/失败），用于删除后清理选择态或提示重试（#12） */
        val deleteResult: Result<Unit>? = null,
        /**
         * 批量移动账户结果（成功/失败）。P3-14：与 [deleteResult] 同口径——
         * 成功才清选择态，失败保留选择并给可重试的提示（原先点击即关窗清选择，失败只能重选）。
         */
        val moveResult: Result<Unit>? = null,
        /** Room 首帧是否已到：false 时 assets 的空只是初值，不能据此提示「暂无资产」 */
        val assetsFrameReady: Boolean = false,
        /** 未被界面消费的刷新结果；消费后由 clearPendingSyncResult 清掉，避免丢/重复弹 */
        val pendingSyncResult: SyncResult? = null,
    )

    private val _uiState = MutableStateFlow(PortfolioUiState())

    /**
     * assets 由 Room Flow 驱动、其余字段由刷新动作驱动，用 combine 汇成一条流。
     *
     * 去重口径与原来单独一条时完全相同（[Asset.isDisplayEquivalentTo]：
     * 按界面真正依赖的字段去重，避免落价只改时间戳也整屏重组）。
     */
    val uiState: StateFlow<PortfolioUiState> = assetRepository.getAllAssets()
        .distinctUntilChanged { a, b -> a.isDisplayEquivalentTo(b) }
        // assets 真正发射过（哪怕为空）才算首帧已到；空初值不能当「没有资产」
        .combine(_uiState) { assets, state ->
            state.copy(assets = assets, assetsFrameReady = true)
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), PortfolioUiState())

    fun clearDividendWarning() {
        _uiState.update { it.copy(dividendWarning = null) }
    }

    /** 界面弹完「刷新完成」后清掉，避免下次回到持仓页重复提示 */
    fun clearPendingSyncResult() {
        _uiState.update { it.copy(pendingSyncResult = null) }
    }

    private val _existingAccounts = MutableStateFlow<List<String>>(emptyList())

    val existingAccounts: StateFlow<List<String>> = _existingAccounts.asStateFlow()

    /**
     * 从仓库重读一次账户列表。只负责读和排序，异常交给各调用方按自己的语义处理：
     * 初始化/后台刷新只想记日志，批量删除则要把刷新失败算进整体结果。
     */
    private suspend fun loadExistingAccounts() {
        _existingAccounts.value = assetRepository.getAllAccounts().sorted()
    }

    /**
     * 回到持仓页时重读账户列表。
     *
     * 详情页的 AssetDetailViewModel 与本页面不是同一个实例，它在编辑保存后改不了本 VM 的
     * 账户列表；而 PortfolioViewModel 挂在导航层（GoldVaultNavHost）跨页面存活，从详情页
     * 返回时不会重建，init 里那次读取也就不会重跑。页面进入组合时调一次本方法兜住
     * 「详情页改名 → 返回持仓页 → 移动账户弹窗看不到新名字」的路径。
     */
    fun refreshAccounts() {
        viewModelScope.launch {
            try {
                loadExistingAccounts()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLogger.w("刷新账户列表失败: ${e.message}", "PortfolioVM")
            }
        }
    }

    // 资产列表已从资产页并入这里，显示开关与排序偏好随之接管。
    // 直接复用 Manager 的全应用唯一偏好流：设置页写入立即推送过来，
    // 不再持有本地副本、也不需要回前台 reload。
    val preferences: StateFlow<DashboardPreferences> = dashboardPreferencesManager.preferences

    /**
     * 持仓页各分组的展开/收起状态。
     *
     * 提升到 ViewModel 而非 composable 的 remember：后者只活在这个页面的组合期，
     * 用户切到别的标签页 → 页面退出组合 → remember 记忆被清；再回来时「首屏全展开」
     * 逻辑会把用户手动收起的分组重新展开（梦瑶反馈"折叠了退出再进又展开"）。
     * VM 挂在 Activity 作用域、跨标签页存活，收起状态因此留得住。
     */
    private val _expandedGroups = MutableStateFlow<Set<String>>(emptySet())
    val expandedGroups: StateFlow<Set<String>> = _expandedGroups.asStateFlow()

    /** 已见过的分组 key，用于「只自动展开新出现的分组」 */
    private var knownGroups: Set<String> = emptySet()
    private var groupsInitialized = false

    /**
     * 页面带入当前分组 key 时调用。
     *
     * @param marketKeys 一级（市场大区）分组的 key。**这些永远不自动展开**：
     *        首屏组合时 `assets` 往往还是空的（Room 的 Flow 要等查询才吐数据），
     *        市场头是数据到位那一帧才出现的。若照常规「补新」逻辑处理，
     *        它们会被当成新分组**全部自动展开**，「默认折叠到一级」当场失效
     *        （实测首次进去仍全展开，根因就是这个）。
     *
     * 首次进场：只展开一级以下的（账户头），一级头全收起
     *          → 只看到 场内 / 场外 / 加密货币 / 其他 四个概览头（各带合计）。
     * 之后：只补"新出现"的分组，不动用户已收起的
     *       （梦瑶反馈过"折叠了退出再进又展开"，手动状态必须留得住）。
     *
     * 连带效果：展开某个市场后它下面的账户头是新出现的 key，会被自动补成展开，
     * 所以点一级标题会一路展开到资产，不用再逐个点账户。
     */
    fun syncGroups(currentKeys: Set<String>, marketKeys: Set<String> = emptySet()) {
        // 分组 key 集合内容没变就直接返回：列表每轮刷新都会重算 groupKeys 并重新调用本方法，
        // 内容相等时不做无意义的空转，保证用户手动收起的组不被清掉。
        if (groupsInitialized && currentKeys == knownGroups) return
        if (!groupsInitialized) {
            _expandedGroups.value = currentKeys - marketKeys
            groupsInitialized = true
        } else {
            // 一级头必须排除在「补新」之外，理由见 KDoc：否则数据到位那帧会把它们全展开
            val added = (currentKeys - knownGroups) - marketKeys
            if (added.isNotEmpty()) _expandedGroups.update { it + added }
        }
        // 只增不减：收起市场时它的账户 key 会从 currentKeys 里消失，若 knownGroups 跟着缩小，
        // 再次展开市场时这些账户会被当成「新分组」自动展开，用户手动收起的状态就丢了
        // （收起账户 → 收起市场 → 展开市场 的经典路径）。保留历史 key 即可。
        knownGroups = knownGroups + currentKeys
    }

    fun toggleGroup(key: String) {
        _expandedGroups.update { if (key in it) it - key else it + key }
    }

    private var hasLoadedDividend = false

    init {
        viewModelScope.launch {
            try {
                loadExistingAccounts()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLogger.w("加载账户列表失败: ${e.message}", "PortfolioVM")
            }
        }
    }

    /**
     * 加载年度分红。
     *
     * ## 为什么进场不重算
     *
     * ViewModel 每次进入持仓页都会重建，旧做法是进来就重抓一遍分红，
     * 于是用户每次打开 App 都要看一次「年度分红：计算中」——数据根本没变。
     *
     * 现在按「持仓代码集合」比对持久化的缓存：集合一致就直接用旧值，
     * 一次网络请求都不发；持仓变了（导入、增删）才重新抓。
     * 抓取期间也照常显示旧值，不用「计算中」把屏幕占住。
     */
    /**
     * 手动新增 / 编辑 / 删除分红后调用：作废「年度分红」的缓存指纹并重算。
     *
     * [loadDividendIncome] 的缓存命中判据是 [dividendInputFingerprint]，它只含
     * 代码 / 持仓数量 / 存款利率 / 万份收益 / 币种 / 年份，**不含分红记录本身**。
     * 所以在持仓页手动改了一条分红后指纹不变 → 直接命中旧缓存返回旧值 → 顶部
     * 「年度分红」一直停在旧数字，直到用户手动全量刷新才纠正。
     * 先清指纹再重载即可让用户改完立刻看到新数字。
     */
    fun refreshDividendIncomeAfterManualEdit(stockAssets: List<Asset>) {
        if (stockAssets.isEmpty()) return
        // A1 / A4：手动增删改分红后，主动作废年度分红缓存（指纹 + 记录版本一并清掉），
        // 让下方进场判据失效、立刻重算并看到新数字（旧实现只清指纹、漏记录版本，仍会 stale）。
        dashboardPreferencesManager.invalidateAnnualDividendIncome()
        loadDividendIncome(stockAssets)
    }

    fun loadDividendIncome(stockAssets: List<Asset>) {
        // 空组合必须显式清零：概览卡在「只剩负债」时仍会渲染（displayAssets 含负债），
        // 直接 return 会让删干净之前的年度分红一直挂在中资产 ¥0 的卡片下面，
        // 与首页同场景（DashboardViewModel 已清零）互相矛盾。
        if (stockAssets.isEmpty()) {
            _uiState.update {
                it.copy(
                    estimatedAnnualDividend = 0.0,
                    incomeCalculationStatus = "暂无分红数据",
                    dividendLoading = false
                )
            }
            hasLoadedDividend = false
            return
        }

        val symbols = stockAssets.mapNotNull { it.symbol }.toSet()
        val fingerprint = dividendInputFingerprint(stockAssets)
        val cached = preferences.value

        // 缓存命中：直接用旧值，不抓。
        // 判据是指纹而不是代码集合：加仓 / 改存款利率时代码集合不变，但收入已变，
        // 只看集合会让界面一直显示旧收入。
        // A1 / A4：命中还要求记录版本非空——手动改分红后记录摘要变化或已被 invalidate，
        // 命中即失效、必须重算（A1b：改完立刻看到新数字，而非停在旧值）。
        if (fingerprint == cached.annualDividendFingerprint && fingerprint.isNotEmpty() &&
            cached.annualDividendRecordsVersion.isNotEmpty()
        ) {
            _uiState.update {
                it.copy(
                    estimatedAnnualDividend = cached.annualDividendCache,
                    incomeCalculationStatus = if (cached.annualDividendCache == 0.0) "暂无分红数据" else null,
                    dividendLoading = false
                )
            }
            hasLoadedDividend = true
            return
        }

        viewModelScope.launch(refreshExceptionHandler) {
            if (!hasLoadedDividend) _uiState.update { it.copy(dividendLoading = true) }
            try {
                // cacheOnly：冷启动只读缓存，不为了「预计分红」去敲几十个接口。
                // 下面的批量同步 / 下拉刷新路径不带这个参数，走的是最新数据
                val result = dividendIncomeUseCase.load(
                    stockAssets,
                    forceRefresh = false,
                    tag = "PortfolioVM",
                    cacheOnly = true
                )
                _uiState.update {
                    it.copy(
                        estimatedAnnualDividend = result.totalAnnualIncome,
                        incomeCalculationStatus = if (result.totalAnnualIncome == 0.0 && !result.hasDividendData) {
                            "暂无分红数据"
                        } else null
                    )
                }
                hasLoadedDividend = true

                // 抓到手就存缓存：下次进场同一批持仓直接命中。
                // A1 统一收口：经 [DashboardPreferencesManager.persistAnnualDividendIncome] 唯一写入点，
                // 与首页共用同一口径、同一组字段（含记录版本摘要），关闭跨页两个数。
                dashboardPreferencesManager.persistAnnualDividendIncome(
                    stockAssets,
                    result.recordsBySymbol,
                    result.totalAnnualIncome
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLogger.e("计算分红失败: ${e.message}", e, "PortfolioVM")
                // 与首页同款（P2-7）：算失败不能静默——界面摆的可能是旧缓存值，
                // 用户看不出「这一次其实没算成」。走已有的 incomeCalculationStatus
                // 非阻塞通道上屏，不打断正常数据展示。
                _uiState.update {
                    it.copy(
                        incomeCalculationStatus = if (it.estimatedAnnualDividend != 0.0) {
                            "本次计算失败，显示的是上次结果"
                        } else {
                            "计算失败"
                        }
                    )
                }
            } finally {
                _uiState.update { it.copy(dividendLoading = false) }
            }
        }
    }

    fun refresh() {
        refreshRunner.refresh(
            tag = "PortfolioVM",
            scenario = SyncScenario.PORTFOLIO_FULL_REFRESH,
            currentAssets = uiState.value.assets,
            assetsFrameReady = uiState.value.assetsFrameReady,
            ui = refreshUi
        )
    }
    suspend fun addAsset(asset: Asset) {
        if ((asset.type == AssetType.STOCK || asset.type == AssetType.FUND) && asset.symbol != null) {
            assetRepository.addOrUpdateStockAsset(
                symbol = asset.symbol,
                name = asset.name,
                balance = asset.balance,
                price = asset.purchasePrice,
                account = asset.account,
                assetType = asset.type,
                currency = asset.currency,
                dueDate = asset.dueDate,
                notes = asset.notes,
                interestRate = asset.interestRate,
                currentPrice = asset.currentPrice,
                // 与首页一致：手动「添加资产」是补录历史持仓，不能记成今日市价买入
                recordTransaction = false
            )
        } else if (asset.type == AssetType.CRYPTO && asset.symbol != null) {
            // 与首页一致：加密货币按 (symbol, account) 去重，避免手动重复添加出现两条
            assetRepository.upsertCryptoAsset(asset)
        } else {
            assetRepository.insertAsset(asset)
        }
        // 三个写入分支都成功后才刷新：只在库里真正存在的账户才该出现在「移动账户」弹窗。
        // 取消照旧重抛；读账户失败只记日志，不把已经成功的保存变成一次失败反馈。
        try {
            loadExistingAccounts()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.w("刷新账户列表失败: ${e.message}", "PortfolioVM")
        }
    }

    fun clearError() {
        _uiState.update { it.copy(errorMessage = null) }
    }

    // 「设置 → 仪表盘显示」里把某类资产全关掉后，这里会整片空白，
    // 而开关只在设置页 —— 必须给一个就地恢复的出口。
    fun showAllAssetTypes() {
        // 先拉磁盘最新偏好再合并，避免用陈旧副本整体回写（见 persistPreferences 说明）。
        // 除了打开类别开关，一并清掉「隐藏低价值/无价加密货币」——否则当所有持仓都被
        // 低价值过滤藏起来时（空态按钮的典型成因），只开类别开关仍是一片空白，按钮像没反应。
        persistPreferences { state -> state.copy(
            showBankDeposits = true,
            showStocks = true,
            showFunds = true,
            showCrypto = true,
            showLiabilities = true,
            hideLowValueCrypto = false,
            hideUnknownPriceCrypto = false
        ) }
    }

    fun updateSortOrder(sortOrder: SortOrder) {
        persistPreferences { state -> state.copy(sortOrder = sortOrder) }
    }

    /**
     * 持久化偏好：统一走 [com.example.stockdiary.data.prefs.DashboardPreferencesManager.updatePreferences]，
     * 即「先拉磁盘最新值 → 只合并要改的字段 → 整体回写」，由 Manager 同步更新全应用唯一偏好流。
     *
     * 必须的修复点：原先直接把**构造期一次性加载、
     * 可能已过期**的内存副本整体回写，会覆盖别的页面刚写盘的值——最典型的就是
     * 日历页 FIRE 计算里改的 [DashboardPreferences.monthlyExpense]：用户在日历改了月度生活费，
     * 一旦持仓页（或任何持有一份陈旧偏好的页面）因为刷新/排序/恢复显示等无关操作触发保存，
     * 就会把 monthlyExpense 冲回旧值，表现为「改了但不保存」。
     *
     * 各页面共享同一块 DashboardPreferences，任一页面用陈旧副本整体回写都会踩掉别的页面刚改的字段。
     * 现在统一收敛到 Manager 的原子「读-改-写」入口（Calendar / Dashboard 同样走这里），
     * 从根上保证「只动我改的字段」，杜绝互相踩踏。
     */
    private fun persistPreferences(mutate: (DashboardPreferences) -> DashboardPreferences) {
        dashboardPreferencesManager.updatePreferences(mutate)
    }

    fun batchDelete(assetIds: Set<Long>) {
        viewModelScope.launch {
            val result = runCatching {
                assetRepository.deleteAssetsByIds(assetIds)
                loadExistingAccounts()
            }.onFailure { e ->
                // runCatching 会把协程取消也吞掉，必须重新抛出保证取消语义
                if (e is CancellationException) throw e
                AppLogger.e("批量删除失败: ${e.message}", e, "PortfolioVM")
            }
            // 成功/失败都写进 deleteResult：UI 据此决定「清选择态」还是「提示重试」，
            // 不再靠关闭对话框时一刀切清掉选择（那样失败了也清，用户只能重选重删，没有重试入口）（#12）
            _uiState.update { it.copy(deleteResult = result) }
        }
    }

    fun clearDeleteResult() {
        _uiState.update { it.copy(deleteResult = null) }
    }

    fun batchMoveToAccount(assetIds: Set<Long>, targetAccount: String) {
        // 统一口径：弹窗按钮已按归一化结果禁用，这里再兜一次，杜绝空白账户名落库
        // 产生 (symbol + account) 对不上的脏数据。
        val account = normalizeNewAccountName(targetAccount) ?: return
        viewModelScope.launch {
            val result = runCatching {
                assetRepository.updateAccountForAssets(assetIds, account)
                loadExistingAccounts()
            }.onFailure { e ->
                // runCatching 会把协程取消也吞掉，必须重新抛出保证取消语义
                if (e is CancellationException) throw e
                AppLogger.e("批量移动账户失败: ${e.message}", e, "PortfolioVM")
            }
            // P3-14：成功/失败都写进 moveResult，由页面决定「清选择态」还是「保留选择 + 重试提示」。
            // 失败不再写 errorMessage（那会再弹一条无重试按钮的普通提示，与可重试提示重复）。
            _uiState.update { it.copy(moveResult = result) }
        }
    }

    fun clearMoveResult() {
        _uiState.update { it.copy(moveResult = null) }
    }

    fun batchSync(assets: List<Asset>) {
        // P3-05（2026-12-31）：批量同步接入进程级刷新单飞，不再与整页刷新并发（原先两路各自
        // 打源/写快照，结果互相矛盾；同一 VM 并发时 finally 还会把在途进度抹掉）。
        // 同步段先占位 isRefreshing：连点/整页刷新在途时后续调用直接忽略，不会出现两条协程
        // 共用同一份 isRefreshing、先结束的那条把转圈提前收掉。
        if (_uiState.value.isRefreshing) {
            AppLogger.i("刷新进行中，忽略重复的批量同步", "PortfolioVM")
            return
        }
        _uiState.update { it.copy(isRefreshing = true) }
        viewModelScope.launch(refreshExceptionHandler) {
            try {
                // 已有整页刷新在途（进程级单飞：可能是首页/持仓页的整页刷新）：
                // 合并等待它完成并回放其结果/错误，而不是在同一次同步之上并发再起一轮子集同步。
                if (TwoPhaseRefreshRunner.isRefreshInProgress()) {
                    val outcome = TwoPhaseRefreshRunner.awaitActiveRefreshOutcome()
                    if (outcome != null) {
                        outcome.syncResult?.let { syncResult ->
                            if (syncResult.truncatedByTimeLimit) {
                                _uiState.update { it.copy(errorMessage = "同步超时，已保留上次数据") }
                            }
                            // 与整页刷新同一套反馈：把本轮结果交给页面弹「刷新完成：成功 N…」。
                            _uiState.update { it.copy(pendingSyncResult = syncResult) }
                        }
                        outcome.errorMessage?.let { message ->
                            _uiState.update { it.copy(errorMessage = message) }
                        }
                        if (dividendRepository.consumeOtcRateLimitWarning()) {
                            _uiState.update {
                                it.copy(dividendWarning = "今日部分场外基金分红因天天基金限流未能抓取完整，可稍后手动重试")
                            }
                        }
                        return@launch
                    }
                    // 在途轮次恰好在「判定在途」与「取结果对象」之间收尾：继续走下面的正常批量同步
                }
                AppLogger.i("批量同步开始：${assets.size} 项", "PortfolioVM")
                // 统一入口：PORTFOLIO_BATCH_REFRESH → 场景推导出 forceRefresh=true。
                val result = PriceSyncCoordinator.sync(
                    context = applicationContext,
                    repository = assetRepository,
                    request = PriceSyncRequest(
                        scenario = SyncScenario.PORTFOLIO_BATCH_REFRESH,
                        assets = assets,
                        onProgress = { progress ->
                            _uiState.update { it.copy(syncProgress = progress) }
                        }
                    )
                )
                // 批量同步同样可能被时间预算截断：勾选的标的只同步了一部分，
                // 不提示的话用户会以为整批都更新了
                if (result.truncatedByTimeLimit) {
                    _uiState.update { it.copy(errorMessage = "同步超时，已保留上次数据") }
                }
                // 同步完刷新年度分红——但必须按**全量**持仓算，不能用本次勾选的子集。
                // 原来这里直接 dividendIncomeUseCase.load(assets /* 仅勾选项 */) 并把子集合计赋给
                // _estimatedAnnualDividend，而这个值平时是全量口径（loadDividendIncome/refresh
                // 都用 assetsOnly）。于是勾选 2~3 只点「同步」后，顶部年度分红变成了这几只的合计；
                // 更糟的是 dividendSymbolsKey 没变、LaunchedEffect 不会重跑，错值会一直挂着，
                // 直到全量刷新或持仓集合变化才恢复。
                // 注意：本函数入参也叫 assets（勾选项），会遮蔽同名的全量 StateFlow，
                // 故这里必须写 this.assets 显式取全量
                // P3-13：与主路径（loadDividendIncome / 首页）同口径，走 excludingDebts()——
                // 币安借币的负余额持仓也算欠款，不能混进「非负债资产」参与分红合计。
                val allAssets = uiState.value.assets.excludingDebts()
                if (allAssets.isNotEmpty()) {
                    val income = dividendIncomeUseCase.load(allAssets, forceRefresh = false, tag = "PortfolioVM")
                    _uiState.update { it.copy(estimatedAnnualDividend = income.totalAnnualIncome) }
                }
                // 与整页刷新同一套反馈：把本轮结果交给页面弹「刷新完成：成功 N…」。
                // 原先只写 isRefreshing，成功时用户只看到转圈闪停，无从得知刷成几个。
                _uiState.update { it.copy(pendingSyncResult = result) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLogger.w("批量同步失败: ${e.message}", "PortfolioVM")
                _uiState.update { it.copy(errorMessage = "批量同步失败") }
            } finally {
                // 批量同步同样可能撞天天基金限流：收尾消费一次提示（与 refresh 同一套）
                if (dividendRepository.consumeOtcRateLimitWarning()) {
                    _uiState.update {
                        it.copy(dividendWarning = "今日部分场外基金分红因天天基金限流未能抓取完整，可稍后手动重试")
                    }
                }
                _uiState.update { it.copy(isRefreshing = false, syncProgress = null) }
            }
        }
    }

    companion object {
        /**
         * 工厂统一用 lifecycle 的 viewModelFactory DSL：initializer 按请求的 modelClass 自动匹配，
         * 免去手写 create(modelClass) 逐个 cast 的样板（原 9 个 VM 各一份，漏改一个就是运行期 ClassCastException）。
         */
        fun factory(container: AppContainer): ViewModelProvider.Factory = viewModelFactory {
            initializer {
                PortfolioViewModel(
                    assetRepository = container.assetRepository,
                    dividendIncomeUseCase = container.dividendIncomeUseCase,
                    dividendRepository = container.dividendRepository,
                    dashboardPreferencesManager = container.dashboardPreferencesManager,
                    applicationContext = container.applicationContext
                )
            }
        }
    }
}