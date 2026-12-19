package com.example.stockdiary.ui.viewmodels

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.example.stockdiary.data.calculator.IndexWeightCheckRunner
import com.example.stockdiary.data.calculator.IndexWeightReconciler
import com.example.stockdiary.data.calculator.LookthroughEtfResolver
import com.example.stockdiary.data.calculator.LookthroughSymbolNormalizer
import com.example.stockdiary.data.calculator.PortfolioLookthroughCalculator
import com.example.stockdiary.database.AssetType
import com.example.stockdiary.di.AppContainer
import com.example.stockdiary.network.FundHoldingLoader
import com.example.stockdiary.network.FundHoldingParser
import com.example.stockdiary.data.repository.AssetRepository
import com.example.stockdiary.utils.AppLogger
import com.example.stockdiary.utils.StockCodeManager
import com.example.stockdiary.utils.totalValueCny
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.Collections
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * 持仓穿透页的状态机：读资产 → 逐只抓持仓快照 → 纯计算 → 展示。
 *
 * 抓取失败**不吞**：失败的基金进「未穿透列表」并在页面上给出一行错误提示，
 * 不把失败基金算成「已穿透、零持仓」。这是这页最容易静默出错的地方。
 */
class PortfolioLookthroughViewModel(
    private val assetRepository: AssetRepository,
    private val holdingLoader: FundHoldingLoader
) : ViewModel() {

    data class UiState(
        val isLoading: Boolean = true,
        val result: PortfolioLookthroughCalculator.Result = PortfolioLookthroughCalculator.Result.EMPTY,
        /** 部分失败提示（非阻塞）；成功抓取的基金照常展示。 */
        val error: String? = null,
        val expandedKeys: Set<String> = emptySet(),
        /** 本轮快照里最新的抓取时刻（epoch ms）；没有成功快照时为 null。 */
        val fetchedAt: Long? = null,
        /** 本轮命中内存缓存的基金数（0 表示全部回源）。 */
        val cachedFundCount: Int = 0,
        /**
         * 指数权重对账提示（阶段 3）：**只用于提示，不参与任何金额计算**。
         *
         * 最多 3 条（场内 ETF 优先 + 基金市值降序，见 [IndexWeightCheckRunner]），取不到就是空列表。
         */
        val indexWeightChecks: List<IndexWeightReconciler.Check> = emptyList()
    )

    /**
     * 穿透页并发上限：6 路。
     *
     * 单只响应大小随数据源变化很大——移动端前十大约 2KB，网页端半年报全量
     * 150~250KB（实测 510500 为 241KB）。6 路同时在途约 1.5MB，仍远低于单份
     * 响应的 16MB 上限，也不会像同步主链那样与其它任务抢信号量。
     */
    private val fetchConcurrency = 6

    /** 当前刷新任务：连点刷新时只允许一轮在跑。 */
    private var refreshJob: Job? = null

    /**
     * 指数权重对账（首屏之后才回填）的独立任务。
     *
     * 它必须与 [refreshJob] 分开：首屏一出 `isLoading=false`，刷新按钮就恢复可点，
     * 而对账还要跑好几秒（3 只 × 3~4 个阻塞请求）。若仍挂在同一个 job 上，
     * 这段时间的点击会被 `refreshJob.isActive` 静默忽略——按钮可点却什么也不发生。
     * 现在点刷新会作废这轮对账（[round] 同时前进），直接开新一轮。
     */
    private var indexCheckJob: Job? = null

    /** 轮次号：只允许最新一轮的对账写回 UiState，避免旧轮结果覆盖新结果。 */
    private var round = 0

    private val exceptionHandler = CoroutineExceptionHandler { _, throwable ->
        AppLogger.e("持仓穿透加载失败: ${throwable.message}", throwable, "LookthroughVM")
        _uiState.update {
            it.copy(isLoading = false, error = "穿透加载失败：${throwable.message ?: "未知错误"}")
        }
    }

    private val _uiState = MutableStateFlow(UiState())
    val uiState: StateFlow<UiState> = _uiState.asStateFlow()

    init {
        // 纯内存缓存随进程重启清空：进页面第一次抓是预期行为，不需要 UI 特别提示。
        refresh(forceRefresh = false)
    }

    /** 手动刷新按钮：绕过 TTL 重新回源。 */
    fun refresh(forceRefresh: Boolean = false) {
        // 连点/并发刷新保护：抓取阶段一次只跑一轮，避免两轮并发写同一份 UiState、
        // 也避免对同一批基金重复回源。
        if (refreshJob?.isActive == true) return
        // 上一轮只剩「指数权重对账」在跑时不阻塞新刷新：取消它即可（首屏早已展示，
        // 对账只是提示性旁路）。不取消就会让刷新按钮在可点状态下静默无效。
        indexCheckJob?.cancel()
        val currentRound = ++round
        refreshJob = viewModelScope.launch(exceptionHandler) {
            _uiState.update { it.copy(isLoading = true, error = null) }
            val assets = assetRepository.getAllAssets().first()
            val funds = assets.filter { asset ->
                asset.type == AssetType.FUND && !asset.symbol.isNullOrBlank()
            }
                // 同一只基金可能分散在多个账户：按归一键去重后再抓，否则会对同一只基金
                // 并发发两次请求（计算层本来就按归一键合并，抓取层没理由不去重）。
                .distinctBy { asset -> LookthroughSymbolNormalizer.normalizeFund(asset.symbol) }

            // 批内并发写：必须用线程安全容器，LinkedHashMap 在这里会丢条目。
            val snapshots = ConcurrentHashMap<String, FundHoldingParser.Snapshot>()
            // 请求码（6 位）→ 本轮已抓到的快照：二次穿透时若目标 ETF 用户自己也持有，
            // 直接复用，不再回源（否则 fund_515080 与 515080 会各打一次）。
            val knownByRequestCode = ConcurrentHashMap<String, FundHoldingParser.Snapshot>()
            // key = 归一键，value = 失败原因：既给未穿透列表写清原因，也用于页面提示。
            val failures = ConcurrentHashMap<String, String>()
            val failedNames = Collections.synchronizedList(ArrayList<String>())

            funds.chunked(fetchConcurrency).forEach { batch ->
                coroutineScope {
                    batch.map { fund ->
                        async(Dispatchers.IO) {
                            val key = LookthroughSymbolNormalizer.normalizeFund(fund.symbol)
                            // 形态就不是 6 位基金代码：不发请求，计算层归「代码无效」。
                            // 这类代码接口也会返回 Success=true + 全空，无法与未披露区分，
                            // 本地形态检查是唯一可靠的信号。
                            if (!LookthroughSymbolNormalizer.isValidFundCode(fund.symbol)) {
                                return@async
                            }
                            try {
                                val startedAt = System.currentTimeMillis()
                                val outcome = holdingLoader.getHoldings(key, forceRefresh)
                                val snapshot = outcome.getOrNull()
                                if (snapshot != null) {
                                    snapshots[key] = snapshot
                                    StockCodeManager.fundRequestCode(fund.symbol)
                                        .takeIf { it.isNotEmpty() }
                                        ?.let { knownByRequestCode[it] = snapshot }
                                    // 每只基金一条 INFO：release 包也落盘（AppLogger.i 不按 debug 过滤），
                                    // 复盘中「这只为什么只有前十大 / 为什么慢」只看这一行。
                                    AppLogger.i(
                                        "持仓 ${fund.symbol} key=$key source=${snapshot.source} " +
                                            "reportDate=${snapshot.reportDate.ifEmpty { "-" }} " +
                                            "coverage=${String.format(Locale.US, "%.1f", snapshot.coveragePercent)}% " +
                                            "costMs=${System.currentTimeMillis() - startedAt} " +
                                            "fallback=${snapshot.archiveThrottled}",
                                        "LookthroughVM"
                                    )
                                } else {
                                    val reason = outcome.exceptionOrNull()?.message ?: "未知错误"
                                    failures[key] = reason
                                    failedNames += fund.name
                                    AppLogger.w(
                                        "持仓失败 ${fund.symbol} key=$key " +
                                            "costMs=${System.currentTimeMillis() - startedAt} 原因=$reason",
                                        "LookthroughVM"
                                    )
                                }
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                failures[key] = e.message ?: "未知错误"
                                failedNames += fund.name
                                AppLogger.w("基金持仓抓取异常: $key ${e.message}", "LookthroughVM")
                            }
                        }
                    }.awaitAll()
                }
            }

            // 二次穿透：ETF 联接基金换成目标 ETF 的持仓（只一层、按目标代码去重、失败回落）。
            // 目标 ETF 的失败不算「这只联接基金抓取失败」，只在来源行上标注回落原因。
            val resolution = LookthroughEtfResolver.resolve(
                direct = LinkedHashMap(snapshots),
                known = knownByRequestCode,
                fetch = { code -> holdingLoader.getHoldings(code, forceRefresh) }
            )
            val mergedSnapshots = resolution.snapshots
            // 回落不是主链失败（页面只标注来源），但 release 日志里必须能复盘「为什么没换成目标 ETF」。
            resolution.paths.forEach { (key, path) ->
                if (path.isFallback) {
                    AppLogger.w(
                        "二次穿透回落 $key → ${path.etfCode}(${path.etfName}) " +
                            "原因=${path.fallbackReason}",
                        "LookthroughVM"
                    )
                }
            }

            val result = PortfolioLookthroughCalculator.calculate(
                assets = assets,
                snapshots = mergedSnapshots,
                failureReasons = failures,
                penetrationPaths = resolution.paths
            )
            val error = if (failedNames.isEmpty()) {
                null
            } else {
                val preview = failedNames.take(3).joinToString("、")
                val more = if (failedNames.size > 3) " 等 ${failedNames.size} 只" else ""
                "$preview$more 持仓抓取失败，已列入未穿透列表"
            }
            // 指数权重对账：只取「全量快照」的基金，最多 3 只，全链路失败静默跳过。
            // 它是提示性的旁路，不能因为对账失败影响主结果，也不该占首屏：
            // 先出结果（isLoading=false），再异步回填 checks（对账本身就是 3 只 × 3~4 个请求）。
            // 取数全是阻塞式 OkHttp，线程切换收口在 IndexWeightCheckRunner 入口（Dispatchers.IO）。
            _uiState.update {
                it.copy(
                    isLoading = false,
                    result = result,
                    error = error,
                    fetchedAt = mergedSnapshots.values.maxOfOrNull { snapshot -> snapshot.fetchedAt },
                    cachedFundCount = mergedSnapshots.values.count { snapshot -> snapshot.isFromCache },
                    indexWeightChecks = emptyList()
                )
            }
            val marketValueByKey = funds.associate {
                LookthroughSymbolNormalizer.normalizeFund(it.symbol) to it.totalValueCny
            }
            // 独立任务 + 轮次校验：新一轮刷新会 cancel 它并 ++round，旧轮结果不再回写。
            // 指数权重对账：只取「全量快照」的基金，最多 3 只，全链路失败静默跳过。
            // 用**未做联接替换/缩放**的 snapshots：对账比的是「基金披露的持仓 vs 指数权重」，
            // 联接基金被换成目标 ETF 后再按持有比例缩放，比出来的偏差没有意义；
            // 它自己的档案快照覆盖率只有 2%，本来就会被 coverage 门槛跳过。
            indexCheckJob?.cancel()
            indexCheckJob = viewModelScope.launch {
                val checks = IndexWeightCheckRunner.run(snapshots, marketValueByKey)
                if (checks.isNotEmpty() && currentRound == round) {
                    _uiState.update { it.copy(indexWeightChecks = checks) }
                }
            }
        }
    }

    /** 点开展开某标的的来源基金明细；再点收起。 */
    fun toggleExpanded(key: String) {
        _uiState.update { state ->
            val next = if (key in state.expandedKeys) {
                state.expandedKeys - key
            } else {
                state.expandedKeys + key
            }
            state.copy(expandedKeys = next)
        }
    }

    companion object {
        /** DI 工厂：依赖从容器取，不构造任何持久化 store（本功能是纯内存缓存）。 */
        fun factory(container: AppContainer): ViewModelProvider.Factory = viewModelFactory {
            initializer {
                PortfolioLookthroughViewModel(container.assetRepository, container.fundHoldingLoader)
            }
        }
    }
}
