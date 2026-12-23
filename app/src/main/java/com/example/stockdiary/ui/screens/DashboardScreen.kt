package com.example.stockdiary.ui.screens

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.example.stockdiary.data.calculator.AssetGrowthCalculator
import com.example.stockdiary.data.dividend.dividendInputFingerprint
import com.example.stockdiary.data.prefs.SortOrder
import com.example.stockdiary.database.AssetType
import com.example.stockdiary.ui.components.*
import com.example.stockdiary.ui.dialogs.AddAssetDialog
import com.example.stockdiary.ui.theme.*
import com.example.stockdiary.ui.viewmodels.DashboardViewModel
import com.example.stockdiary.common.MarketClock
import com.example.stockdiary.utils.AppLogger
import com.example.stockdiary.utils.PortfolioTotals
import com.example.stockdiary.utils.sumTotalValueCny
import com.example.stockdiary.utils.excludingDebts
import com.example.stockdiary.utils.totalValueCny
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DashboardScreen(
    viewModel: DashboardViewModel,
    modifier: Modifier = Modifier,
    onNavigateToPortfolio: () -> Unit = {}
) {
    // 刷新/收入计算整组状态合并进 uiState 一条流（见 DashboardViewModel.DashboardUiState）；
    // preferences / existingAccounts 与刷新状态机无关，保持独立流
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val assets = uiState.assets
    val isRefreshing = uiState.isRefreshing
    val syncProgress = uiState.syncProgress
    val dividendLoading = uiState.dividendLoading
    val realAnnualIncome = uiState.realAnnualIncome
    val incomeCalculationStatus = uiState.incomeCalculationStatus
    val dividendProgress = uiState.dividendProgress
    val errorMessage = uiState.errorMessage
    val dividendWarning = uiState.dividendWarning
    val preferences by viewModel.preferences.collectAsStateWithLifecycle()
    val existingAccounts by viewModel.existingAccounts.collectAsStateWithLifecycle()

    // 回首页补读一次账户列表：详情页改名 / 清空数据 / 恢复备份后，弹窗里的下拉不能停在旧集合。
    LaunchedEffect(Unit) { viewModel.refreshAccounts() }

    // rememberSaveable：旋屏/配置变更后对话框不会凭空消失
    var showAddDialog by rememberSaveable { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    // 提示宿主在导航层（见 GoldVaultNavHost）：本页只发消息，不持有 SnackbarHostState，
    // 否则切 Tab 时页面移出组合，刚弹出的提示会立刻被取消。
    val appSnackbar = LocalAppSnackbar.current

    // 首页列表只列「真正的持仓」：币安借币（负余额 crypto）不在这里出现，
    // 否则列表逐项加总对不上顶部「总资产」（借款已挪到负债端，见 [Asset.isDebt]）。
    val assetsOnly = remember(assets) { assets.excludingDebts() }

    val visibleAssetTypes = remember(preferences) {
        setOfNotNull(
            AssetType.BANK_DEPOSIT.takeIf { preferences.showBankDeposits },
            AssetType.STOCK.takeIf { preferences.showStocks },
            AssetType.FUND.takeIf { preferences.showFunds },
            AssetType.CRYPTO.takeIf { preferences.showCrypto }
        )
    }
    // 汇率版本：所有按人民币折算的聚合都要进 remember 的 key —— Asset.equals 不含汇率，
    // Room 重发同一批资产时 key 判等相等，汇率刷新后行内金额变了、合计与分布却停在旧值。
    // 冷启动那次汇率刷新与首帧竞速时没有任何状态变化逼它重算。
    val rateRevision = rememberExchangeRateRevision()
    val visibleAssetsOnly = remember(assetsOnly, visibleAssetTypes) {
        assetsOnly.filter { it.type in visibleAssetTypes }
    }

    // 总资产/总负债/净资产统一走 PortfolioTotals（与持仓页、导出、快照弹窗同一份口径）：
    // 借币不算资产（它被算进负债），否则同一笔钱两头扣。
    val totals = remember(assets, rateRevision) { PortfolioTotals.of(assets) }

    // 分布图必须用「可见资产」做分母：分子是过滤后的，若分母用未过滤的总资产，
    // 用户把某类资产藏起来后各分类百分比之和会小于 100%，看起来像账算错了。
    val visibleTotalAssets = remember(visibleAssetsOnly, rateRevision) { visibleAssetsOnly.sumTotalValueCny() }
    val hasHiddenAssets = remember(visibleAssetsOnly, assetsOnly) { visibleAssetsOnly.size < assetsOnly.size }

    val totalAssets = totals.totalAssets
    val totalLiabilities = totals.totalLiabilities
    val netAssets = totals.netAssets

    // R3：刷新期间冻结「年化收入率」用的分母。价格同步一轮 5~19s，Room 每批落价
    // 都会重发 assetsFlow（isDisplayEquivalentTo 含 currentPrice / millionCopiesIncome），
    // netAssets 被反复重算；而分子 realAnnualIncome 要等刷新 phase-2 才写入，
    // 两者不原子 → realYield 在同步过程中随进度条抖。冻结后刷新结束一次性更新。
    // 顶部「净资产」大数字仍走实时 netAssets，不受影响。
    // A2 修复（重要）：冻结值的宿主从 remember 改为 rememberSaveable —— remember 不随配置变更
    // （旋屏）存活，刷新途中旋屏会把冻结值重置为 null，分母瞬间从冻结值回退到实时 netAssets，
    // 「年化收入率」随之跳一下。rememberSaveable 随 Activity 重建恢复冻结值。
    // 注意：重建后 LaunchedEffect(isRefreshing) **会**重启（isRefreshing 仍为 true），所以
    // 推进逻辑必须自己判「已有冻结值就保持」，否则会立刻用当前（已被同步改掉一半的）netAssets
    // 覆盖恢复值（见 nextFrozenYieldNetAssets）。
    // 用 String 存值（Bundle 原生可序列化），Double 经字符串往返，避开各 Compose 版本 saver API 差异。
    var frozenYieldNetAssetsStr by rememberSaveable { mutableStateOf<String?>(null) }
    val frozenYieldNetAssets = frozenYieldNetAssetsStr?.toDoubleOrNull()
    LaunchedEffect(isRefreshing) {
        frozenYieldNetAssetsStr =
            nextFrozenYieldNetAssets(frozenYieldNetAssetsStr, isRefreshing, netAssets)
    }
    val yieldNetAssets = frozenYieldNetAssets ?: netAssets

    val snapshots = uiState.snapshots
    // 基准日 = 今天：跨零点/跨年后 today 变化，必须进 remember key 让增长重算，
    // 否则基准日滞留旧日期、跨天不更新（净值曲线/涨跌幅显示过期）。
    // 「今天」按北京时间，与快照 date 的归属一致。
    val today = MarketClock.today()
    val growth = remember(snapshots, netAssets, today) {
        AssetGrowthCalculator.fromSnapshots(snapshots = snapshots, currentNetAssets = netAssets)
    }

    // 原来是 remember{ derivedStateOf{...} }：lambda 里读的是普通 List 而不是 State，
    // derivedStateOf 根本不会自动失效，实际靠外层 remember 的 key 失效 ——
    // 等于白包一层 DerivedState 对象。直接 remember 返回 Map 即可。
    val assetsByType = remember(visibleAssetsOnly, preferences.sortOrder, rateRevision) {
        val sorted = when (preferences.sortOrder) {
            SortOrder.BY_TYPE -> visibleAssetsOnly.toList()
            // 按折算后的人民币排：原币金额跨币种没有可比性
            // （100 美元和 100 日元按数字一样大，实际差了 150 倍）
            SortOrder.BY_VALUE_DESC -> visibleAssetsOnly.sortedByDescending { it.totalValueCny }
            SortOrder.BY_VALUE_ASC -> visibleAssetsOnly.sortedBy { it.totalValueCny }
            SortOrder.BY_NAME -> visibleAssetsOnly.sortedBy { it.name }
        }
        sorted.groupBy { it.type }
    }

    // 抓分红的触发条件：代码 + 持仓数量 + 存款利率（见 dividendInputFingerprint），
    // 不是资产列表本身——用列表做 key 的话，任何一次价格刷新都会让列表内容变化、
    // 效应重启、分红重算一遍，而分红跟价格没关系。
    //
    // 但只用「代码集合」也不够：年化收入 = 数量 × 每股分红，加仓不改变代码集合；
    // 银行存款 symbol=null，改余额/利率同样不改集合。这两种情况都必须重算，
    // 所以 key 里带上数量与利率。数组内容相同则指纹相同，刷新价格不会误触发。
    val dividendInputKey = remember(assetsOnly) { dividendInputFingerprint(assetsOnly) }

    LaunchedEffect(dividendInputKey) {
        viewModel.loadDividendIncome(assetsOnly)
    }

    // 偏好已收口到 Manager 的唯一流（见 DashboardViewModel.preferences）：
    // 设置页改完开关会直接推送到这里，回前台 / 切 Tab 都不再需要手动重读磁盘。

    // 刷新结果放在 UiState 里：切走 Tab 不会丢（SharedFlow replay=0 会丢），
    // 消费后立刻清掉也不会在回到首页时重复弹（replay=1 会重复）。
    //
    // 用 snapshotFlow 而不是 LaunchedEffect(pendingSyncResult)：先清空再弹，
    // 清空会让 key 变成 null、把正在显示的 Snackbar 一起取消；snapshotFlow 不受
    // key 变化影响，清空只让下一次发射被 filterNotNull 过滤掉。
    // 立刻消费还有个好处：用户在 Snackbar 消失前切走，回来也不会再弹一遍。
    LaunchedEffect(Unit) {
        snapshotFlow { uiState.pendingSyncResult }
            .filterNotNull()
            .collect { result ->
                viewModel.clearPendingSyncResult()
                val msg = buildString {
                    // 统一结果反馈：成功/失败都报数，用户才知道这一轮到底刷到了什么
                    append("刷新完成：成功 ${result.successCount}")
                    if (result.failedCount > 0) append("，失败 ${result.failedCount}")
                    // 跳过必须报：只说「成功 107」的话，用户不知道还有上百个加密货币
                    // 因行情源不可达（熔断）压根没更新，会以为刷新没生效而反复去点
                    append(result.skippedHint)
                    // 源级故障（新浪超时/空返回等）也要让人看见：否则「成功 120」
                    // 会掩盖某个源整轮都在失败，用户只会觉得价格没更新却不知为何
                    append(result.sourceHealthHint)
                }
                appSnackbar.show(msg)
            }
    }

    // 刷新兜底：ViewModel 的 CoroutineExceptionHandler 把逃逸异常变成这条提示，
    // 进程不再被杀掉；用户至少知道「刷新没成功」，而不是界面莫名停止转动。
    //
    // 先清状态再展示：清空让 key 变成 null、本效应被取消，但 show 跑在应用级作用域上，
    // 提示不受影响；若反过来「等提示结束再清」，切页时 clear 永远执行不到，
    // 状态残留在 VM 里，回到首页会重新弹一遍（表现为停留时间被刷新）。
    errorMessage?.let { message ->
        LaunchedEffect(message) {
            viewModel.clearError()
            appSnackbar.show(message)
        }
    }

    // 天天基金限流提示：刷新撞 514 时，部分场外基金分红没抓全，给个非阻塞提示 + 可稍后重试。
    // 与上面的 errorMessage 分开（那是「同步失败」），避免混淆。
    dividendWarning?.let { warning ->
        LaunchedEffect(warning) {
            viewModel.clearDividendWarning()
            appSnackbar.show(warning)
        }
    }

    Scaffold(
        contentWindowInsets = WindowInsets.statusBars,
        topBar = {
            TopAppBar(
                title = {
                    // 刷新要跑完上百个标的，只显示转圈的话用户无从判断是在干活还是卡死。
                    // 把「已完成 / 总数」露出来，等待就有了预期（与持仓页同一套）
                    val progress = syncProgress
                    if (isRefreshing && progress != null && progress.total > 0) {
                        Column {
                            Text("我的资产", style = MaterialTheme.typography.titleMedium)
                            Text(
                                "${progress.current} / ${progress.total}  ${progress.message}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    } else {
                        Text("我的资产")
                    }
                },
                actions = {
                    if (assets.isNotEmpty()) {
                        // 只有一个「刷新」：原「同步」按钮与后台定时同步职责重复，
                        // 且走不走缓存的区别在界面上几乎不可感知，已合并
                        // （见 DashboardViewModel.refresh 的 KDoc）
                        IconButton(onClick = { viewModel.refresh() }, enabled = !isRefreshing) {
                            if (isRefreshing) {
                                CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                            } else {
                                Icon(Icons.Filled.Refresh, contentDescription = "刷新")
                            }
                        }
                    }
                }
            )
        },
        floatingActionButton = {
            FloatingActionButton(
                onClick = { showAddDialog = true },
                containerColor = AppTheme.colors.primary,
                contentColor = AppTheme.colors.onPrimary
            ) {
                Icon(Icons.Filled.Add, contentDescription = "添加资产")
            }
        },
        modifier = modifier
    ) { padding ->
        // Room 首帧到达前 assetsFlow 的初值是 emptyList；此时若渲染空态卡片，
        // 会让资产并不为空的老用户每次冷启动都闪一下「还没有添加任何资产」。
        // 首帧未到 → 占位；首帧到了 → 才按 assets.isEmpty() 判空。
        if (!uiState.assetsFrameReady && assets.isEmpty()) {
            Box(modifier = Modifier.fillMaxSize()) { /* 首帧占位：不做任何误导性渲染 */ }
        } else if (assets.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .padding(16.dp),
                contentAlignment = androidx.compose.ui.Alignment.Center
            ) {
                EmptyAssetCard(onAddAsset = { showAddDialog = true })
            }
        } else {
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding),
                // 与 PortfolioScreen 同因：加号(FAB)悬浮在列表之上，而 Scaffold 的 innerPadding
                // **不为 FAB 预留空间**，不手动留白滚到底时最后一项会被绿色加号压住。
                // 56dp(FAB 直径) + 16dp(Scaffold 给 FAB 的默认外边距) = 72dp。
                contentPadding = PaddingValues(
                    start = 16.dp,
                    top = 16.dp,
                    end = 16.dp,
                    bottom = 16.dp + 72.dp
                ),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                // 总资产卡片
                if (preferences.showTotalAssets || preferences.showNetAssets || preferences.showProfit) {
                    item {
                        TotalAssetCard(
                            showTotalAssets = preferences.showTotalAssets,
                            showNetAssets = preferences.showNetAssets,
                            showProfit = preferences.showProfit,
                            // 「显示负债」归「持仓页面」分组，只控制持仓列表；首页总负债列始终展示，
                            // 否则用户在持仓页关掉负债开关，首页指标栏会莫名少一列。
                            showLiabilities = true,
                            totalAssets = totalAssets,
                            totalLiabilities = totalLiabilities,
                            netAssets = netAssets,
                            yieldNetAssets = yieldNetAssets,
                            realAnnualIncome = realAnnualIncome,
                            estimatedDailyDividend = uiState.estimatedDailyDividend,
                            dividendLoading = dividendLoading,
                            incomeCalculationStatus = incomeCalculationStatus
                        )
                    }
                }

                // 资产增值：本月 / 今年净资产增加额
                if (preferences.showAssetGrowth) {
                    item {
                        AssetGrowthCard(growth = growth)
                    }
                }

                // 收息进度：今年已收 / 今年预计（收入这一半的主角，同为自然年口径）
                if (preferences.showDividendProgress) {
                    item {
                        DividendProgressCard(progress = dividendProgress)
                    }
                }

                if (preferences.showNextPayout) {
                    dividendProgress.nextPayout?.let { next ->
                        item {
                            NextPayoutCard(next = next)
                        }
                    }
                }

                if (preferences.showMonthlyCashFlow) {
                    item {
                        MonthlyCashFlowCard(progress = dividendProgress)
                    }
                }

                // 资产分布（分母用可见资产，保证百分比之和为 100%）
                if (preferences.showDistribution) {
                    item {
                        AssetDistributionCard(
                            assetsByType = assetsByType,
                            totalAssets = visibleTotalAssets
                        )
                    }
                    if (hasHiddenAssets) {
                        item {
                            Text(
                                "分布图仅统计当前显示的资产类别",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(bottom = 4.dp)
                            )
                        }
                    }
                }

                // 资产明细列表已并入「持仓」页，这里只留总览与收入视角。
                // 给一个能直接跳过去的按钮，不然用户得自己猜明细去哪了。
                item {
                    OutlinedButton(
                        onClick = onNavigateToPortfolio,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("去「持仓」看每个账户的明细")
                    }
                }
            }
        }
    }

    if (showAddDialog) {
        AddAssetDialog(
            onDismiss = { showAddDialog = false },
            existingAccounts = existingAccounts,
            existingAssets = assets,
            // 保存失败也必须关掉弹窗并告诉用户：异常会让下面那行关闭语句根本执行不到，
            // 而弹窗内的 isSaving 没有任何复位路径 —— "添加"按钮会变成永久转圈。
            onConfirm = { asset ->
                scope.launch {
                    runCatching { viewModel.addAsset(asset) }
                        .onFailure {
                            AppLogger.e("新增资产失败: ${it.message}", it, "DashboardScreen")
                            appSnackbar.show("保存失败：${it.message ?: "未知错误"}")
                        }
                    showAddDialog = false
                }
            }
        )
    }
}

/**
 * A2：刷新期间「年化收入率」分母冻结值的状态推进（纯函数，便于 JVM 单测）。
 *
 * - 刷新结束 → 释放冻结值（回到实时 netAssets）
 * - 刷新中且已有冻结值（含旋屏/Activity 重建后由 rememberSaveable 恢复的值）→ **保持原值**，
 *   不能被当前（已被同步改掉一半的）netAssets 顶掉
 * - 刷新中且尚未冻结（进入刷新的那一刻）→ 记录当前 netAssets
 */
internal fun nextFrozenYieldNetAssets(
    current: String?,
    isRefreshing: Boolean,
    netAssets: Double
): String? = when {
    !isRefreshing -> null
    current != null -> current
    else -> netAssets.toString()
}