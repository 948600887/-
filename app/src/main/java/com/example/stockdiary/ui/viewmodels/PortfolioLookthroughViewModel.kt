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
import com.example.stockdiary.data.calculator.QdiiUnderlyingFundResolver
import com.example.stockdiary.data.calculator.Sp500ProxyTarget
import com.example.stockdiary.database.Asset
import com.example.stockdiary.database.AssetType
import com.example.stockdiary.di.AppContainer
import com.example.stockdiary.network.FundHoldingLoader
import com.example.stockdiary.network.FundHoldingParser
import com.example.stockdiary.network.QdiiFundHoldings
import com.example.stockdiary.network.QdiiFundHoldingsLoader
import com.example.stockdiary.data.price.Sp500ProxyOutcome
import com.example.stockdiary.data.price.Sp500ProxySnapshot
import com.example.stockdiary.data.price.Sp500ProxySource
import com.example.stockdiary.data.repository.AssetRepository
import com.example.stockdiary.utils.AppLogger
import com.example.stockdiary.utils.StockCodeManager
import com.example.stockdiary.utils.totalValueCny
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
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
    private val holdingLoader: FundHoldingLoader,
    /**
     * QDII 基金中基金的季报底层基金取数入口；null = 不启用该增强（旧测试 / 灰度）。
     * 生产由 `AppContainer.qdiiFundHoldingsLoader` 注入。
     */
    private val qdiiFundLoader: QdiiFundHoldingsLoader? = null,
    /**
     * 标普500 代理权重的取数端口（审计 P2-4）：UI 只依赖契约、不直接持有
     * network 层单例。默认实现委托 `Sp500ProxyApi`（缓存策略都在那边），
     * 旧测试按两参构造时走默认值，行为与改动前完全一致。
     */
    private val sp500ProxySource: Sp500ProxySource = Sp500ProxySource.Default,
    /**
     * 穿透纯计算（[PortfolioLookthroughCalculator.calculate]）的执行调度器。
     *
     * 生产默认 [Dispatchers.Default]，避免 600 行敞口聚合在主线程执行；
     * 单测注入测试调度器以便确定性推进并验证「计算不在主线程、写回仍在主线程」。
     */
    private val calculationDispatcher: CoroutineDispatcher = Dispatchers.Default
) : ViewModel() {

    data class UiState(
        val isLoading: Boolean = true,
        val result: PortfolioLookthroughCalculator.Result = PortfolioLookthroughCalculator.Result.EMPTY,
        /**
         * 首屏缓存已上屏、后台静默补抓仍在进行（2026-12-22）。
         *
         * [isLoading] 只覆盖首屏缓存读取；后台补抓期间它保持 false，顶栏不转圈、刷新按钮可用。
         * UI 用本字段 + [progress] 明确告诉用户「还在后台补」，避免误以为页面卡住。
         */
        val backgroundFetching: Boolean = false,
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
        val indexWeightChecks: List<IndexWeightReconciler.Check> = emptyList(),
        /**
         * 标普500 代理权重是否正在异步回填（首屏之后才发起，不阻塞首屏）。
         */
        val proxyLoading: Boolean = false,
        /** 代理权重取数失败 / 降级原因；null = 正常。失败时页面必须显示出来，不能当 0。 */
        val proxyFailure: String? = null
    )

    private val _progress = MutableStateFlow<FetchProgress?>(null)

    /**
     * 增量补抓进度（已补 / 共 / 待补），与 [uiState] **分离**的独立流。
     *
     * 抓取过程中每补完一只只更新本流，不触发整页 UiState 发射；页面只在进度行
     * 小 Composable 里收集它，避免整页（600+ 行敞口列表）随进度反复重组。
     * 首屏/收尾的整页状态仍由 [uiState] 发布。
     */
    val progress: StateFlow<FetchProgress?> = _progress.asStateFlow()

    /** 一轮增量补抓的进度快照。 */
    data class FetchProgress(
        /** 已有可用数据（缓存 + 本轮抓到）的基金数。**不含**「档案无数据」的那批。 */
        val filled: Int,
        /** 参与补抓的基金总数（代码形态合法的基金）。 */
        val total: Int,
        /** 本轮没轮到、下一轮继续的基金数。 */
        val pending: Int,
        /**
         * 档案回了空表、移动端也没有明细的基金数（2026-12-21）。
         *
         * 它们既没有明细、也不是「这次没抓到」，所以既不进 [filled] 也不进 [pending]；
         * UI 单列一句「其中 N 只档案无数据」，别让「已补 X/Y」把空档案算成补到了。
         */
        val noData: Int = 0,
        /**
         * 手动刷新本轮已处理 / 本轮批大小（强刷时单列「本轮强刷 k/15」）。
         *
         * 强刷时缓存快照仍在 [filled] 里，只盯「已补 N/N」会冻住不动；
         * 非强刷（进入态）这两个字段为 0/0。
         */
        val forceDone: Int = 0,
        val forceTotal: Int = 0
    )

    /**
     * 一轮增量补抓最多补多少只（2026-12-20）。
     *
     * 109 只整批回源在 1 次/秒的闸门下要近 2 分钟，首屏等不起。改成每轮只补一批，
     * 依靠落盘的 `fetchedAt` 断点续跑：下一轮（再次进页面 / 点刷新）先补最久没更新的，
     * 失败的下轮自然重试。15 只 ≈ 15~20 秒，不阻塞首屏。
     */
    private val roundBatchSize = 15

    /**
     * 进入页面的单次静默补抓上限（2026-12-22）。
     *
     * 进入态只补「缺失 / 过期」的基金，且一次最多补 5 只：缓存全新鲜时零请求，
     * 剩余的下次进入或手动刷新接着补。手动刷新仍按 [roundBatchSize] 15 只/轮。
     */
    private val enterBatchSize = 5

    /**
     * 进入态「刚回源失败、仍无缓存」基金的冷却窗（2027-01-02）。
     *
     * 失败结果不写持仓缓存，旧实现每次切回穿透页都会把同一批失败基金当「未命中」重新回源，
     * 真机表现为「明明刚抓过、每次进入又重抓」。最近 [enterRetryCooldownMs] 内已尝试过的
     * 缺失基金在进入态先跳过（仍在 pending 里，到期后或手动刷新会接着补），不再每次进入都打。
     */
    private val enterRetryCooldownMs = 5 * 60 * 1000L

    /** 补抓之间的固定间隔：与档案流量闸的 1 次/秒同量级，杜绝批脉冲。 */
    private val fetchIntervalMs = 900L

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

    /**
     * 标普500 代理权重（IVV）的独立回填任务。
     *
     * 与 [indexCheckJob] 同因：权重是 96KB 的外部文件，必须**首屏之后**再取；挂在
     * 刷新主任务上会把「刷新按钮可点但静默无效」的窗口拉长。新一轮刷新只取消
     * 「等待/回写」的 [proxyJob]，**不取消**真正的下载 [proxyLoadTask]——下载跨轮
     * 复用一个任务，避免每轮点刷新都取消重下 96KB。
     */
    private var proxyJob: Job? = null

    /** 代理权重真正的下载任务：跨轮复用，直到完成 / 无代理资产时才取消。 */
    private var proxyLoadTask: Deferred<Sp500ProxyOutcome>? = null

    /** 轮次号：只允许最新一轮的对账写回 UiState，避免旧轮结果覆盖新结果。 */
    private var round = 0

    /**
     * **上一次**取得的标普500 代理权重快照（2026-12-21）。
     *
     * 为什么必须留在 VM 上、而不是等本轮代理任务回来才有：
     * [publish] 里的纯计算用的是**本轮**参数，而代理任务是首屏之后才发起的独立协程
     * （96KB 外网文件，最坏要几十秒）。不保存上一份的话，每次进页面都有 20~40 秒
     * 处于「权重不可用 + 整笔代理市值未覆盖」——这条与网络无关，纯粹是重算时没传快照。
     * 现在首屏就用上一份先算，代理任务回来再覆盖一次。
     */
    private var lastProxySnapshot: Sp500ProxySnapshot? = null

    /** 与 [lastProxySnapshot] 配套的失败 / 降级原因；null = 无原因。 */
    private var lastProxyFailure: String? = null

    /**
     * **上一次**二次穿透的路径（2026-12-22）。
     *
     * 与 [lastProxySnapshot] 同构：首屏 [publish] 用的是**本轮**参数，而
     * [LookthroughEtfResolver] 要等本轮 15 只抓完（15 × 900ms ≈ 20~45 秒）才跑。不保存
     * 上一份的话，首屏这一帧联接基金全部退回「自己前十大」——`fund_007467` 的中国银行
     * 从 1.88%（经目标 ETF 缩放）/¥130.35 掉到 0.01%/¥0.69，整行差 ¥129.66，而且这个
     * 错帧要持续到本轮抓完才消失（上一版只给代理权重加了 `lastProxySnapshot`，
     * 穿透路径没有对应的「上一份」，属同类缺陷只修一半）。
     *
     * 只在 [lastPathsRound] 对得上「上一轮」时才复用（见 `refresh` 里的首屏那一段）：
     * 中途取消过一轮就是两轮之前的数据，宁可首屏先不穿透，也不能把旧路径错标到本轮。
     */
    private var lastPaths: Map<String, LookthroughEtfResolver.Path> = emptyMap()

    /** [lastPaths] 属于哪一轮；0 = 还没有任何一轮收尾过。 */
    private var lastPathsRound = 0

    /**
     * 与 [lastPaths] 配套的**缩放后快照**（= 目标 ETF 持仓 × 本基金持有目标 ETF 的比例）。
     *
     * 只接回路径是不够的：`LookthroughEtfResolver.scaleByEtfRatio` 的产物只活在当轮的
     * 局部变量里（落盘的永远是联接基金**自己**的前十大）。只接路径会得到一帧
     * 「标着经目标 ETF 穿透、金额却仍是自己前十大」的假数据——比不穿透更糟。
     */
    private var lastPenetratedSnapshots: Map<String, FundHoldingParser.Snapshot> = emptyMap()

    /**
     * 进入态补抓被刷新守卫挡下时的**续跑标记**（2026-12-21）。
     *
     * 第一次进入的增量补抓要跑 15~45 秒（15 只 × 900ms 间隔 + 单只 1~2s）。用户在这段时间
     * 退回再进时，[refresh] 的 `refreshJob.isActive` 守卫会把这次 [onEnter] 静默吞掉——
     * 线上表现就是「回来一看还是旧数据，也没补」。这里不再丢弃：记一笔，本轮收尾
     * （`publish` 之后）自动续跑一次。**不并发起两轮**（否则同一批基金会重复回源、
     * 两轮抢写同一份 UiState）。
     */
    private var pendingEnter = false

    private val exceptionHandler = CoroutineExceptionHandler { _, throwable ->
        AppLogger.e("持仓穿透加载失败: ${throwable.message}", throwable, "LookthroughVM")
        _uiState.update {
            it.copy(
                isLoading = false,
                backgroundFetching = false,
                proxyLoading = false,
                error = "穿透加载失败：${throwable.message ?: "未知错误"}"
            )
        }
    }

    private val _uiState = MutableStateFlow(UiState())
    val uiState: StateFlow<UiState> = _uiState.asStateFlow()

    /**
     * 页面**每次进入**都调一次：先摆缓存、再静默补一批（2026-12-21）。
     *
     * 不能靠 `init`：本页的手动导航用 `viewModel(key = "portfolio_lookthrough")` 取 VM，
     * 它挂在 Activity 的 ViewModelStore 上，返回再进入拿到的还是同一个实例，`init`
     * 只跑第一次——第二次进入会直接显示上次的旧结果且不补抓（线上现象）。
     *
     * 交给页面在 `LaunchedEffect(Unit)` 里调用：进入组合即触发，返回再进再触发。
     * 与手动刷新不打架：[refresh] 的 `isActive` 守卫保证不并发起两轮；这里走的是
     * `forceRefresh=false`，只补「没有有效快照」的基金（缓存全新鲜时零回源），
     * 不会打乱手动刷新那套「按 fetchedAt 轮转」的断点续跑语义。
     *
     * **被守卫挡住时不再静默丢弃**：上一轮还没收尾（第一次补抓要 15~45 秒）就退回再进，
     * 这次进入会记进 [pendingEnter]，等那一轮 `publish` 完自动续跑一次（2026-12-21）。
     */
    fun onEnter() {
        AppLogger.i(
            "进入穿透页：发起静默补抓（force=false，单次最多 $enterBatchSize 只）" +
                if (refreshJob?.isActive == true) "，上一轮未收尾" else "",
            "LookthroughVM"
        )
        if (refreshJob?.isActive == true) {
            // 不并发起第二轮；只记一笔，交给正在跑的那一轮收尾时补一小批。
            pendingEnter = true
            return
        }
        refresh(forceRefresh = false)
    }

    /**
     * 刷新：**先摆缓存、再按市值降序增量补一批**（2026-12-20；2026-12-22 收口转圈与补抓频次）。
     *
     * 1. `cacheOnly=true` 把仍有效的快照一次读回（磁盘 / 内存），立刻出首屏；
     *    **首屏 publish 后 `isLoading` 即为 false**，顶栏转圈解除、刷新按钮可用，后台补抓转为
     *    静默态（[UiState.backgroundFetching] + [progress] 提示仍在补）；
     * 2. 进入态（`forceRefresh=false`）**只补「缺失 / 过期」的基金**，单次最多 [enterBatchSize]
     *    只；缓存全新鲜时一个请求都不发。手动刷新仍按 [roundBatchSize] 15 只/轮，
     *    固定间隔 [fetchIntervalMs]，轮转顺序不变；
     * 3. 靠快照自己的 `fetchedAt` 断点续跑：手动刷新从最久没更新的开始，失败的下轮再来；
     * 4. 进度写进 [progress]，UI 显示「已补 X/Y，稍后继续」，不静默等待；
     * 5. 上一轮未收尾时再进入只记 [pendingEnter]，本轮收尾后按第 2 条规则再补一小批（同样
     *    受 [enterBatchSize] 约束），不再起完整一轮。
     */
    fun refresh(forceRefresh: Boolean = false) {
        // 非强刷的并发保护：进入态一次只跑一轮。手动刷新在后台静默补抓未收尾时允许接管
        // （否则首屏之后刷新按钮可点却静默无效）：取消旧轮再开新轮。
        if (refreshJob?.isActive == true && !forceRefresh) return
        // 新一轮开始：之前记下的续跑标记已被本次刷新覆盖，避免遗留到再下一轮。
        pendingEnter = false
        val currentRound = ++round
        refreshJob?.cancel()
        // 上一轮只剩「指数权重对账」在跑时不阻塞新刷新：取消它即可（首屏早已展示，
        // 对账只是提示性旁路）。不取消就会让刷新按钮在可点状态下静默无效。
        indexCheckJob?.cancel()
        // 只取消旧轮的回写协程；真正的代理下载任务 [proxyLoadTask] 保留给本轮复用。
        proxyJob?.cancel()
        // 旧轮回写协程被取消后不会走到它自己的收尾 update，
        // 不在这里清掉的话 proxyLoading 会残留为 true（2026-12-22）。
        _uiState.update { it.copy(proxyLoading = false) }
        // 手动刷新：**按轮**解除档案闸的熔断遮挡与负缓存一次。每只基金都调会把刚撞上的
        // 514 立刻抹掉，整批又会轮流撞墙；而完全不解除则刷新是死键。
        if (forceRefresh) holdingLoader.onManualRefresh()
        refreshJob = viewModelScope.launch(exceptionHandler) {
          try {
            val roundStartedAt = System.currentTimeMillis()
            _progress.value = null
            _uiState.update {
                it.copy(
                    isLoading = true,
                    backgroundFetching = false,
                    error = null
                )
            }
            val assets = assetRepository.getAllAssets().first()
            val funds = assets.filter { asset ->
                asset.type == AssetType.FUND && !asset.symbol.isNullOrBlank()
            }
            // LOF 场内外同码（`fund_501312` / `sh501312`）在穿透层合并成同一个键：
            // 同一只基金分两个账户 / 两种份额形态持有时只应抓一次、只出一条未穿透行。
            // 计算层用同一份映射，保证快照键能对上资产。
            val canonicalKeys = LookthroughSymbolNormalizer.canonicalFundKeys(
                funds.map { it.symbol }
            )
            val keyOf = funds.associateWith { asset ->
                val normalized = LookthroughSymbolNormalizer.normalizeFund(asset.symbol)
                canonicalKeys[normalized] ?: normalized
            }
            // 6 位请求码 → 归一键：用户自持目标 ETF（如 sh510300）时，二次穿透与页面主体
            // 共用同一个缓存键，避免 `510300` / `sh510300` 两份缓存、各发一次请求。
            val keyByRequestCode = HashMap<String, String>(funds.size)
            funds.forEach { asset ->
                StockCodeManager.fundRequestCode(asset.symbol)
                    .takeIf { it.isNotEmpty() }
                    ?.let { keyByRequestCode.putIfAbsent(it, keyOf.getValue(asset)) }
            }
            // 市值降序：增量补抓优先补「最影响结果」的那批。
            // 形态就不是 6 位基金代码的不参与补抓（接口对它们也是 Success=true + 全空），
            // 计算层照旧归「代码无效」，不进待补抓。
            val ordered = funds
                .filter { LookthroughSymbolNormalizer.isValidFundCode(it.symbol) }
                .sortedByDescending { it.totalValueCny }
                .distinctBy { asset -> keyOf.getValue(asset) }

            // 抓取结果用线程安全容器：二次穿透与索引对账会在后续协程里读。
            val snapshots = ConcurrentHashMap<String, FundHoldingParser.Snapshot>()
            // QDII 基金中基金的一层基金穿透（季报底层基金）与其境内 ETF 持仓快照。
            // key 分别是基金归一键 / 6 位 ETF 代码；与 snapshots 分开放，不改变现有
            // progress / TTL / 磁盘结构。
            val qdiiHoldings = ConcurrentHashMap<String, QdiiFundHoldings>()
            val qdiiUnderlyingSnapshots = ConcurrentHashMap<String, FundHoldingParser.Snapshot>()
            // 请求码（6 位）→ 本轮已抓到的快照：二次穿透时若目标 ETF 用户自己也持有，
            // 直接复用，不再回源（否则 fund_515080 与 515080 会各打一次）。
            val knownByRequestCode = ConcurrentHashMap<String, FundHoldingParser.Snapshot>()
            val nameByKey = HashMap<String, String>(ordered.size)
            funds.forEach { asset ->
                val key = keyOf.getValue(asset)
                if (!nameByKey.containsKey(key)) nameByKey[key] = asset.name
            }
            // key = 归一键，value = 失败原因：既给未穿透列表写清原因，也用于页面提示。
            val failures = ConcurrentHashMap<String, String>()
            // 真正没有快照、会进未穿透列表的那批。
            val failedNames = Collections.synchronizedList(ArrayList<String>())
            // 本有缓存、只是这次刷新失败仍沿用旧快照的那批（不进未穿透列表，文案要分开）。
            val staleRefreshNames = Collections.synchronizedList(ArrayList<String>())

            fun previewOf(names: List<String>): String {
                val preview = names.take(3).joinToString("、")
                val more = if (names.size > 3) " 等 ${names.size} 只" else ""
                return "$preview$more"
            }

            fun errorText(): String? {
                val parts = ArrayList<String>(2)
                if (failedNames.isNotEmpty()) {
                    parts += "${previewOf(failedNames)} 持仓抓取失败，已列入未穿透列表"
                }
                if (staleRefreshNames.isNotEmpty()) {
                    parts += "${previewOf(staleRefreshNames)} 刷新失败，本次沿用缓存数据"
                }
                return if (parts.isEmpty()) null else parts.joinToString("；")
            }

            /**
             * 游标：这只基金**上次真正尝试抓取**的时刻（跨进程，见
             * [FundHoldingLoader.lastAttemptAt]）。没有尝试记录时退回快照的 `fetchedAt`，
             * 再没有就是 0——从未抓过的排最前。
             *
             * 用它取代「只看 fetchedAt」：抓失败 / 限流回落的那批没有可落盘的快照，
             * 旧排序只能按市值降序，进程重启后每轮都从市值最大的 15 只重来
             * （2026-12-21 真机：140 次抓取只覆盖 110 只，19:28 那轮与 11:01 完全重合）。
             */
            fun cursorOf(fund: Asset): Long {
                val key = keyOf.getValue(fund)
                val attempt = holdingLoader.lastAttemptAt(key)
                if (attempt > 0L) return attempt
                return snapshots[key]?.fetchedAt ?: 0L
            }

            /** 需要补 QDII 底层基金列表的基金归一键（快照形态属于 QDII-FOF）。 */
            fun qdiiFofKeysOf(snaps: Map<String, FundHoldingParser.Snapshot>): List<String> {
                if (qdiiFundLoader == null) return emptyList()
                return ordered.map { keyOf.getValue(it) }.distinct().filter { key ->
                    val snap = snaps[key]
                    snap != null && PortfolioLookthroughCalculator.isQdiiFundOfFunds(snap)
                }
            }

            /** 首屏先读 QDII 缓存与境内 ETF 缓存（绝不出网），避免冷启动闪一屏「不支持穿透」。 */
            suspend fun preloadQdiiCache(snaps: Map<String, FundHoldingParser.Snapshot>) {
                val loader = qdiiFundLoader ?: return
                for (key in qdiiFofKeysOf(snaps)) {
                    val cached = loader.getHoldings(key, cacheOnly = true).getOrNull() ?: continue
                    qdiiHoldings[key] = cached
                    for (row in cached.funds) {
                        val code = QdiiUnderlyingFundResolver.domesticFundCode(row.name) ?: continue
                        val snap = holdingLoader.getHoldings(code, cacheOnly = true).getOrNull() ?: continue
                        qdiiUnderlyingSnapshots[code] = snap
                    }
                }
            }

            /**
             * 回源补 QDII 底层基金 + 境内 ETF 持仓（海外基金只到基金层，不发请求）。
             * 失败只记日志、不写页面 error，也不影响既有持仓快照；下次再补。
             */
            suspend fun loadQdiiFundHoldings(
                force: Boolean,
                snaps: Map<String, FundHoldingParser.Snapshot>
            ) {
                val loader = qdiiFundLoader ?: return
                for (key in qdiiFofKeysOf(snaps)) {
                    val outcome = try {
                        loader.getHoldings(key, forceRefresh = force)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        com.example.stockdiary.common.Result.failure<QdiiFundHoldings>(e)
                    }
                    val data = outcome.getOrNull()
                    if (data == null) {
                        AppLogger.w(
                            "QDII 底层基金取数失败: key=$key 原因=${outcome.exceptionOrNull()?.message}",
                            "LookthroughVM"
                        )
                        continue
                    }
                    qdiiHoldings[key] = data
                    var domesticOk = 0
                    val seenCodes = HashSet<String>()
                    for (row in data.funds) {
                        val code = QdiiUnderlyingFundResolver.domesticFundCode(row.name) ?: continue
                        if (!seenCodes.add(code)) continue
                        val existing = qdiiUnderlyingSnapshots[code]
                        val snapshot = if (!force && existing != null) {
                            existing
                        } else {
                            val known = if (!force) knownByRequestCode[code] else null
                            known ?: try {
                                val fetched = holdingLoader.getHoldings(code, forceRefresh = force)
                                val snap = fetched.getOrNull()
                                if (snap == null) {
                                    AppLogger.w(
                                        "QDII 境内底层 ETF 取数失败: $code（${row.name}）" +
                                            fetched.exceptionOrNull()?.message,
                                        "LookthroughVM"
                                    )
                                }
                                snap
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                AppLogger.w(
                                    "QDII 境内底层 ETF 取数异常: $code（${row.name}）${e.message}",
                                    "LookthroughVM"
                                )
                                null
                            }
                        }
                        if (snapshot != null) {
                            qdiiUnderlyingSnapshots[code] = snapshot
                            domesticOk++
                        }
                    }
                    AppLogger.i(
                        "QDII 底层基金: key=$key reportDate=${data.reportDate.ifEmpty { "-" }} " +
                            "底层基金 ${data.funds.size} 只 境内ETF已穿透 $domesticOk 只 " +
                            "cache=${data.isFromCache}",
                        "LookthroughVM"
                    )
                }
            }

            // 强刷本轮进度：首屏先 0/N，每补完一只 +1；非强刷保持 0/0。
            var forceRoundDone = 0
            var forceRoundTotal = 0

            fun progressOf(
                activeSnapshots: Map<String, FundHoldingParser.Snapshot>,
                pendingKeys: Set<String>
            ): FetchProgress {
                // 「档案无数据」不算补到：它既没有明细，也不是这次没抓到（2026-12-21）。
                // 但 QDII 基金中基金拿到季报底层基金后属于「已补到（基金层）」，不再计入无数据。
                val noData = activeSnapshots.count { (key, snapshot) ->
                    snapshot.isEmptyArchive && !qdiiHoldings.containsKey(key)
                }
                return FetchProgress(
                    filled = activeSnapshots.size - noData,
                    total = ordered.size,
                    pending = pendingKeys.size,
                    noData = noData,
                    forceDone = forceRoundDone,
                    forceTotal = forceRoundTotal
                )
            }

            suspend fun publish(
                activeSnapshots: Map<String, FundHoldingParser.Snapshot>,
                pendingKeys: Set<String>,
                paths: Map<String, LookthroughEtfResolver.Path>,
                background: Boolean,
                firstScreen: Boolean
            ) {
                // 纯计算（聚合 600+ 行敞口）放到后台调度器；withContext 结束后回到
                // viewModelScope 的主线程，下面的 StateFlow 写入仍发生在主线程。
                val result = withContext(calculationDispatcher) {
                    PortfolioLookthroughCalculator.calculate(
                        assets = assets,
                        snapshots = activeSnapshots,
                        failureReasons = failures,
                        penetrationPaths = paths,
                        pendingKeys = pendingKeys,
                        // 先带上一次代理快照：代理任务回来之前，页面也能按上一份权重折算，
                        // 不会每次进页面都先掉成「权重不可用 + 整笔未覆盖」（2026-12-21）。
                        proxySnapshot = lastProxySnapshot,
                        qdiiHoldings = HashMap(qdiiHoldings),
                        qdiiUnderlyingSnapshots = HashMap(qdiiUnderlyingSnapshots)
                    )
                }
                val progress = progressOf(activeSnapshots, pendingKeys)
                _progress.value = progress
                _uiState.update {
                    it.copy(
                        // 转圈只覆盖首屏缓存读取：首屏 publish 后立即解除 loading。
                        isLoading = false,
                        backgroundFetching = background,
                        result = result,
                        error = errorText(),
                        fetchedAt = activeSnapshots.values
                            .maxOfOrNull { snapshot -> snapshot.fetchedAt },
                        cachedFundCount = activeSnapshots.values
                            .count { snapshot -> snapshot.isFromCache },
                        // 不清 indexWeightChecks：保留上一份直到新对账结果到达，避免每轮闪烁。
                        // 原因必须与「实际用的那份快照」配套：有快照时它是「更新失败，
                        // 仍用旧数据」，没快照时才是「权重不可用」。
                        proxyFailure = lastProxyFailure
                    )
                }
                // 「已补 X/Y」每次变化都留一行（每轮只有首屏 / 收尾两次，不刷屏）。
                AppLogger.i(
                    "已补 ${progress.filled}/${progress.total}" +
                        "（待补 ${progress.pending}，档案无数据 ${progress.noData}）" +
                        if (firstScreen) " 首屏" else " 本轮收尾",
                    "LookthroughVM"
                )
            }

            // 1) 先读缓存（绝不出网）：有有效快照的基金立刻上屏，首屏不必等网络。
            val missing = ArrayList<Asset>()
            ordered.forEach { fund ->
                val key = keyOf.getValue(fund)
                val cached = holdingLoader.getHoldings(key, cacheOnly = true).getOrNull()
                if (cached != null) {
                    snapshots[key] = cached
                    StockCodeManager.fundRequestCode(fund.symbol)
                        .takeIf { it.isNotEmpty() }
                        ?.let { knownByRequestCode[it] = cached }
                } else {
                    missing += fund
                }
            }
            val missingKeys = missing.map { keyOf.getValue(it) }.toSet()
            AppLogger.i(
                "缓存命中 ${snapshots.size}/${ordered.size}，未命中 ${missing.size}" +
                    "（命中直接出、不回源；未命中的按游标补）",
                "LookthroughVM"
            )

            // 首屏接回上一轮的二次穿透产物：本轮 15 只抓完之前，联接基金不能退回「自己前十大」。
            // 复用要三条同时成立，缺一就当没有上一份（宁可不穿透，也不张冠李戴）：
            // 1. 轮次正好是上一轮——中途取消过一轮时旧路径属于两轮之前；
            // 2. 本轮缓存里这只基金还在，且它声明的目标 ETF 与旧路径一致（同一只联接、
            //    同一个目标才算同一条路径）；
            // 3. 成功路径必须配得上那份缩放后的快照——只有标签没有金额比不穿透更糟。
            val priorPaths = LinkedHashMap<String, LookthroughEtfResolver.Path>()
            val priorPenetrated = HashMap<String, FundHoldingParser.Snapshot>()
            if (lastPathsRound == currentRound - 1) {
                lastPaths.forEach { (key, path) ->
                    val cached = snapshots[key] ?: return@forEach
                    if (cached.etfCode.isBlank()) return@forEach
                    if (StockCodeManager.fundRequestCode(cached.etfCode) != path.etfCode) return@forEach
                    // 缓存快照本身必须仍满足联接判据（股票行占比 ≤20% 等），
                    // 且成功路径的持有比例要与缓存一致——否则上一轮缩放后的快照已不适用。
                    if (!LookthroughEtfResolver.isFeeder(cached)) return@forEach
                    val cachedRatio = cached.etfRatioPercent.takeIf {
                        it > 0.0 && it <= FundHoldingParser.MAX_RATIO_PERCENT
                    }
                    if (!path.isFallback) {
                        if (cachedRatio != path.etfRatioPercent) return@forEach
                        val scaled = lastPenetratedSnapshots[key] ?: return@forEach
                        priorPenetrated[key] = scaled
                    }
                    priorPaths[key] = path
                }
            }
            val firstFrame = HashMap<String, FundHoldingParser.Snapshot>(snapshots)
            priorPenetrated.forEach { (key, snapshot) -> firstFrame[key] = snapshot }
            // QDII 底层基金也有落盘缓存：首屏先读回，冷启动即可直接展示上一层基金列表。
            preloadQdiiCache(firstFrame)

            // 2) 增量补一批：
            // - 进入态（force=false）：只补「缺失 / 过期」的基金（cacheOnly 没命中的），按游标
            //   从旧到新最多补 [enterBatchSize] 只；缓存全新鲜时批次为空、一个请求都不发；
            // - 手动刷新（force=true）：所有基金参与，按「限流回落优先 + 游标从旧到新」轮转
            //   最多 [roundBatchSize] 只，15 只/轮与 [fetchIntervalMs] 间隔保持不变。
            val cursorOrder = compareBy<Asset> { fund -> cursorOf(fund) }
                .thenByDescending { it.totalValueCny }
            fun isRecentAttempt(fund: Asset): Boolean {
                val attemptAt = holdingLoader.lastAttemptAt(keyOf.getValue(fund))
                if (attemptAt <= 0L) return false
                return System.currentTimeMillis() - attemptAt in 0..enterRetryCooldownMs
            }
            fun enterCandidates(excluded: Set<String>): List<Asset> = ordered
                .filter { fund ->
                    val key = keyOf.getValue(fund)
                    !snapshots.containsKey(key) && key !in excluded && !isRecentAttempt(fund)
                }
                .sortedWith(cursorOrder)
                .take(enterBatchSize)
            val initialBatch = if (forceRefresh) {
                ordered.sortedWith(
                    // 限流回落的最优先重试（它们本来就是「本可以更全」的那批），
                    // 其余按游标从旧到新轮转，实现断点续跑。
                    compareBy<Asset> { fund ->
                        if (snapshots[keyOf.getValue(fund)]?.archiveThrottled == true) 0 else 1
                    }.then(cursorOrder)
                ).take(roundBatchSize)
            } else {
                val skippedRecent = ordered.filter { fund ->
                    val key = keyOf.getValue(fund)
                    !snapshots.containsKey(key) && isRecentAttempt(fund)
                }
                if (skippedRecent.isNotEmpty()) {
                    AppLogger.i(
                        "进入态跳过 ${skippedRecent.size} 只最近回源仍未缓存的基金" +
                            "（${enterRetryCooldownMs / 60_000} 分钟内不重复回源）：" +
                            skippedRecent.take(8).joinToString("、") { it.symbol.orEmpty() } +
                            if (skippedRecent.size > 8) " 等" else "",
                        "LookthroughVM"
                    )
                }
                enterCandidates(emptySet())
            }
            if (forceRefresh) forceRoundTotal = initialBatch.size

            // 首屏缓存立刻出屏，同时结束顶栏 loading；有后续补抓时用后台静默态提示进度。
            publish(
                firstFrame,
                missingKeys,
                priorPaths,
                background = initialBatch.isNotEmpty(),
                firstScreen = true
            )

            AppLogger.i(
                "第 $currentRound 轮开始 force=$forceRefresh 批量=${initialBatch.size} 只 " +
                    "候选=${ordered.size} 游标位次=" +
                    initialBatch.firstOrNull()?.let { fund ->
                        "${cursorOf(fund)}（${fund.symbol}）"
                    }.orEmpty().ifEmpty { "-" },
                "LookthroughVM"
            )

            val attempted = HashSet<String>(initialBatch.size)

            // 续跑小批量按「进入态」口径走 force=false：它们本来就是缺失/过期的基金，
            // 不强刷也能取到；若沿用本轮手动刷新的 force=true，会连带绕过 45 分钟熔断与
            // 限流保护，与「pendingEnter 只补一小批」的进入态语义不一致（2026-12-22）。
            suspend fun fetchBatch(roundBatch: List<Asset>, force: Boolean = forceRefresh) {
                roundBatch.forEachIndexed { index, fund ->
                    if (index > 0) delay(fetchIntervalMs)
                    val key = keyOf.getValue(fund)
                    attempted += key
                    try {
                        val startedAt = System.currentTimeMillis()
                        val outcome = holdingLoader.getHoldings(
                            fundCode = key,
                            forceRefresh = force
                        )
                        val snapshot = outcome.getOrNull()
                        if (snapshot != null) {
                            snapshots[key] = snapshot
                            // 同一 key 先失败后成功（续跑/自持目标 ETF 回填）时清掉旧失败痕迹：
                            // 否则 result 已按成功快照算，error 文案与「失败 N」仍把它报成失败。
                            // 同名多账户时，只有没有别的 key 仍失败才从名字列表移除。
                            if (failures.remove(key) != null) {
                                val stillFailedSameName = failures.keys.any { nameByKey[it] == fund.name }
                                if (!stillFailedSameName) {
                                    failedNames.remove(fund.name)
                                    staleRefreshNames.remove(fund.name)
                                }
                            }
                            StockCodeManager.fundRequestCode(fund.symbol)
                                .takeIf { it.isNotEmpty() }
                                ?.let { knownByRequestCode[it] = snapshot }
                            // 每只基金一条 INFO：release 包也落盘（AppLogger.i 不按 debug 过滤），
                            // 复盘中「这只为什么只有前十大 / 为什么慢」只看这一行。
                            AppLogger.i(
                                "持仓 ${fund.symbol} key=$key 来源=${if (snapshot.isFromCache) "缓存" else "回源"} " +
                                    "source=${snapshot.source} " +
                                    "reportDate=${snapshot.reportDate.ifEmpty { "-" }} " +
                                    "coverage=${String.format(Locale.US, "%.1f", snapshot.coveragePercent)}% " +
                                    "costMs=${System.currentTimeMillis() - startedAt} " +
                                    "fallback=${snapshot.archiveThrottled}",
                                "LookthroughVM"
                            )
                        } else {
                            val reason = outcome.exceptionOrNull()?.message ?: "未知错误"
                            failures[key] = reason
                            if (snapshots.containsKey(key)) {
                                staleRefreshNames += fund.name
                            } else {
                                failedNames += fund.name
                            }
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
                        if (snapshots.containsKey(key)) {
                            staleRefreshNames += fund.name
                        } else {
                            failedNames += fund.name
                        }
                        AppLogger.w("基金持仓抓取异常: $key ${e.message}", "LookthroughVM")
                    }
                    // 每补一只就推进度，不让用户盯着不动的进度条。
                    // 「档案无数据」不进 filled（它没有明细），单列在 noData 里。
                    // 强刷时缓存快照本来就在 filled 里，必须靠 forceDone/forceTotal 显示本轮推进。
                    if (force) forceRoundDone += 1
                    // 与 progressOf 同口径：QDII 基金中基金拿到季报底层基金后属「已补到（基金层）」，
                    // 不算档案无数据（此前这里漏扣 qdiiHoldings，抓取中进度会低报 filled / 高报 noData）
                    val noDataSoFar = snapshots.count { (key, snapshot) ->
                        snapshot.isEmptyArchive && !qdiiHoldings.containsKey(key)
                    }
                    _progress.value = FetchProgress(
                        filled = snapshots.size - noDataSoFar,
                        total = ordered.size,
                        pending = (ordered.size - snapshots.size).coerceAtLeast(0),
                        noData = noDataSoFar,
                        forceDone = forceRoundDone,
                        forceTotal = forceRoundTotal
                    )
                }
            }

            fetchBatch(initialBatch)
            AppLogger.i("第 $currentRound 轮抓取结束，进入二次穿透", "LookthroughVM")

            // 3) 二次穿透：ETF 联接基金换成目标 ETF 的持仓（只一层、按目标代码去重、失败回落）。
            // 目标 ETF 的失败不算「这只联接基金抓取失败」，只在来源行上标注回落原因。
            // 回落不是主链失败（页面只标注来源），但 release 日志里必须能复盘「为什么没换成目标 ETF」。
            fun logFallbacks(paths: Map<String, LookthroughEtfResolver.Path>) {
                paths.forEach { (key, path) ->
                    if (path.isFallback) {
                        AppLogger.w(
                            "二次穿透回落 $key → ${path.etfCode}(${path.etfName}) " +
                                "原因=${path.fallbackReason}",
                            "LookthroughVM"
                        )
                    }
                }
            }
            suspend fun resolveDirect(force: Boolean): LookthroughEtfResolver.Resolution =
                LookthroughEtfResolver.resolve(
                    direct = LinkedHashMap(snapshots),
                    known = knownByRequestCode,
                    fetch = { code ->
                        // 目标 ETF 若用户自持，走自持归一键（与页面主体共用缓存键）；
                        // 否则仍用 6 位请求码。结果顺手记进 known：续补批的第二次解析
                        // 与下一轮同请求码直接复用，不再 force 重打一遍。
                        val fetchKey = keyByRequestCode[code] ?: code
                        val outcome = holdingLoader.getHoldings(fetchKey, forceRefresh = force)
                        outcome.getOrNull()?.let { knownByRequestCode[code] = it }
                        outcome
                    }
                )

            // 二次穿透抓到的目标 ETF 若用户自己也持有，把它同步进 snapshots：
            // 否则这只自持 ETF 明明已经拿到快照，却仍按「没轮到」算进待补抓。
            fun absorbSelfHeldTargets(
                res: LookthroughEtfResolver.Resolution
            ): Map<String, FundHoldingParser.Snapshot> {
                val merged = LinkedHashMap(res.snapshots)
                knownByRequestCode.forEach { (requestCode, snap) ->
                    val heldKey = keyByRequestCode[requestCode] ?: return@forEach
                    if (snapshots.containsKey(heldKey)) return@forEach
                    snapshots[heldKey] = snap
                    merged[heldKey] = snap
                    if (failures.remove(heldKey) != null) {
                        nameByKey[heldKey]?.let { name ->
                            failedNames.remove(name)
                            staleRefreshNames.remove(name)
                        }
                    }
                }
                return merged
            }

            var resolution = resolveDirect(forceRefresh)
            logFallbacks(resolution.paths)
            var mergedSnapshots = absorbSelfHeldTargets(resolution)
            // QDII 基金中基金：本轮回源/刷新季报底层基金，境内 ETF 再走一次持仓源。
            loadQdiiFundHoldings(force = forceRefresh, snaps = mergedSnapshots)
            // 待补抓 = 没有快照、且本轮**没被尝试**的基金；尝试过但失败的进未穿透（带原因）。
            var pendingKeys = ordered.map { keyOf.getValue(it) }
                .filter { !snapshots.containsKey(it) && it !in attempted }
                .toSet()

            // 收尾续跑：本轮未收尾时又进入过页面，这里只按进入态规则再补一小批
            // （只补仍缺失/过期的，且受 [enterBatchSize] 上限约束），不再起完整一轮。
            val supplementBatch = if (pendingEnter) enterCandidates(attempted) else emptyList()
            pendingEnter = false

            publish(
                mergedSnapshots,
                pendingKeys,
                resolution.paths,
                background = supplementBatch.isNotEmpty(),
                firstScreen = false
            )
            // 收尾用本轮结果**覆盖**上一份：下一轮的首屏先拿它算。
            // 只存成功路径的缩放后快照：回落路径的金额本来就是本基金自己的前十大，
            // 首屏沿用缓存里那份即可，不必再存一份重复数据。
            lastPaths = resolution.paths
            lastPathsRound = currentRound
            lastPenetratedSnapshots = resolution.paths
                .filterValues { path -> !path.isFallback }
                .mapNotNull { (key, _) -> mergedSnapshots[key]?.let { key to it } }
                .toMap()

            if (supplementBatch.isNotEmpty()) {
                AppLogger.i(
                    "第 $currentRound 轮收尾续跑 force=false 批量=${supplementBatch.size} 只",
                    "LookthroughVM"
                )
                fetchBatch(supplementBatch, force = false)
                // 续补批同样属于进入态：目标 ETF 不得沿用外层 force=true 再强刷一轮
                // （第一次 resolveDirect 抓到的已记进 known，这里直接复用）。
                resolution = resolveDirect(force = false)
                logFallbacks(resolution.paths)
                mergedSnapshots = absorbSelfHeldTargets(resolution)
                loadQdiiFundHoldings(force = false, snaps = mergedSnapshots)
                pendingKeys = ordered.map { keyOf.getValue(it) }
                    .filter { !snapshots.containsKey(it) && it !in attempted }
                    .toSet()
                publish(
                    mergedSnapshots,
                    pendingKeys,
                    resolution.paths,
                    background = false,
                    firstScreen = false
                )
                lastPaths = resolution.paths
                lastPathsRound = currentRound
                lastPenetratedSnapshots = resolution.paths
                    .filterValues { path -> !path.isFallback }
                    .mapNotNull { (key, _) -> mergedSnapshots[key]?.let { key to it } }
                    .toMap()
            }
            // 续跑期间再次进入不链式叠加：一次收尾最多补这一小批。
            pendingEnter = false

            // 每轮结束一行：补了几只、成功 / 失败 / 无数据各多少、耗时、下一只该补谁。
            // 配「第 N 轮开始」那一行，release 日志里就能复盘轮转到底有没有推进。
            val noDataCount = mergedSnapshots.values.count { it.isEmptyArchive }
            val nextFund = ordered
                .filter { fund -> keyOf.getValue(fund) !in attempted }
                .minByOrNull { fund -> holdingLoader.lastAttemptAt(keyOf.getValue(fund)) }
            AppLogger.i(
                "第 $currentRound 轮结束 force=$forceRefresh 本轮补 ${attempted.size} 只 " +
                    "成功 ${attempted.size - failures.size} 失败 ${failures.size} " +
                    "无数据 $noDataCount 已补 ${mergedSnapshots.size - noDataCount}/${ordered.size} " +
                    "待补 ${pendingKeys.size} 耗时 ${System.currentTimeMillis() - roundStartedAt}ms " +
                    "下一只=${nextFund?.symbol ?: "-"} 游标位次=" +
                    (nextFund?.let { fund -> holdingLoader.lastAttemptAt(keyOf.getValue(fund)) } ?: 0L),
                "LookthroughVM"
            )

            // 同一归一键可能对应多个账户 / 场内外两份份额：市值必须相加，不能后者覆盖前者。
            val marketValueByKey = HashMap<String, Double>()
            funds.forEach { asset ->
                val key = keyOf.getValue(asset)
                marketValueByKey[key] = (marketValueByKey[key] ?: 0.0) + asset.totalValueCny
            }
            // 独立任务 + 轮次校验：新一轮刷新会 cancel 它并 ++round，旧轮结果不再回写。
            // 指数权重对账：只取「全量快照」的基金，最多 3 只，全链路失败静默跳过。
            // 用**未做联接替换/缩放**的 snapshots：对账比的是「基金披露的持仓 vs 指数权重」，
            // 联接基金被换成目标 ETF 后再按持有比例缩放，比出来的偏差没有意义；
            // 它自己的档案快照覆盖率只有 2%，本来就会被 coverage 门槛跳过。
            indexCheckJob?.cancel()
            indexCheckJob = viewModelScope.launch {
                val checks = IndexWeightCheckRunner.run(snapshots, marketValueByKey)
                if (currentRound == round) {
                    // 新旧结果替换一次；结果为空也写回，避免旧提示永久残留。
                    _uiState.update { it.copy(indexWeightChecks = checks) }
                }
            }

            // 标普500 代理权重：只有真的持有代币化 SPY / SPYB 才回源（没有就不白打 96KB）。
            // 首屏已经 publish 完，这里才发起；结果回来再跑一次纯计算回填。
            val hasProxy = assets.any { Sp500ProxyTarget.isProxyAsset(it) }
            if (hasProxy) {
                // 只置「获取中」，不清 proxyFailure：此刻页面用的还是上一份快照，
                // 它的降级原因要跟着一起留着，否则会闪一下「权重不可用」又变回来。
                _uiState.update { it.copy(proxyLoading = true) }
                // 上一轮下载还在途就直接复用，不取消重下（包括手动刷新：在途请求本身就是
                // 刚发出的网络数据）；已完成的任务 isActive=false，会按 forceRefresh 重新取数。
                val activeTask = proxyLoadTask?.takeIf { it.isActive }
                val task = activeTask ?: viewModelScope.async {
                    sp500ProxySource.load(forceRefresh)
                }.also { proxyLoadTask = it }
                proxyJob?.cancel()
                proxyJob = viewModelScope.launch {
                    try {
                        val outcome = task.await()
                        if (currentRound != round) return@launch
                        // 记住本次结果：下一轮首屏（publish）先用它算，不必等这次回源。
                        // 完全没有可用权重时置空，免得页面拿一份过期权重当「仍有数据」。
                        lastProxySnapshot = outcome.snapshot
                        lastProxyFailure = outcome.failureReason
                        val withProxy = withContext(calculationDispatcher) {
                            PortfolioLookthroughCalculator.calculate(
                                assets = assets,
                                snapshots = mergedSnapshots,
                                failureReasons = failures,
                                penetrationPaths = resolution.paths,
                                pendingKeys = pendingKeys,
                                proxySnapshot = outcome.snapshot,
                                qdiiHoldings = HashMap(qdiiHoldings),
                                qdiiUnderlyingSnapshots = HashMap(qdiiUnderlyingSnapshots)
                            )
                        }
                        _uiState.update {
                            it.copy(
                                result = withProxy,
                                proxyLoading = false,
                                proxyFailure = outcome.failureReason
                            )
                        }
                        // 代理权重的**并入计数**：几行标的被并进主列表、合计多少钱。
                        // 「下载结果」在 Sp500ProxyApi 里另有一行，这两行合起来才能回答
                        // 「代理权重到底生效了没有、生效了几行」。
                        val mergedRows = withProxy.exposures.count { it.proxyWeightPercent > 0.0 }
                        val mergedCny = withProxy.exposures.sumOf { it.proxyExposureCny }
                        AppLogger.i(
                            "标普500 代理权重并入主列表：${mergedRows} 行 / 合计 " +
                                "${String.format(Locale.US, "%.2f", mergedCny)} 元 " +
                                "（asOf=${outcome.snapshot?.asOfDate?.ifEmpty { "-" } ?: "-"}，" +
                                "失败原因=${outcome.failureReason ?: "无"}）",
                            "LookthroughVM"
                        )
                    } finally {
                        // 被取消（新一轮接管 / 主动取消）时也要复位，避免「代理权重获取中…」残留。
                        if (currentRound == round) {
                            _uiState.update { it.copy(proxyLoading = false) }
                        }
                    }
                }
            } else {
                // 没有代理资产：取消在途下载并清掉上一次的权重，避免把无关的旧快照带进下一次计算。
                proxyLoadTask?.cancel()
                proxyLoadTask = null
                lastProxySnapshot = null
                lastProxyFailure = null
                _uiState.update { it.copy(proxyLoading = false, proxyFailure = null) }
            }
          } finally {
            if (currentRound == round) {
                _uiState.update { it.copy(backgroundFetching = false) }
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
                PortfolioLookthroughViewModel(
                    container.assetRepository,
                    container.fundHoldingLoader,
                    container.qdiiFundHoldingsLoader,
                    container.sp500ProxySource
                )
            }
        }
    }
}
