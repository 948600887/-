package com.example.stockdiary.ui.screens

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.stockdiary.database.AssetType
import com.example.stockdiary.data.dividend.DividendYieldCalculator
import com.example.stockdiary.data.dividend.estimateDisclosureNote
import com.example.stockdiary.data.dividend.DividendIncomeCalculator
import com.example.stockdiary.ui.components.LocalAppSnackbar
import com.example.stockdiary.ui.components.SingleLineText
import com.example.stockdiary.ui.components.rememberExchangeRateRevision
import com.example.stockdiary.data.importer.stripLoanSuffix
import com.example.stockdiary.ui.dialogs.AdjustPositionDialog
import com.example.stockdiary.ui.dialogs.EditAssetDialog
import com.example.stockdiary.ui.theme.*
import com.example.stockdiary.ui.viewmodels.AssetDetailViewModel
import com.example.stockdiary.utils.AppLogger
import com.example.stockdiary.data.price.ExchangeRateManager
import com.example.stockdiary.utils.StockCodeManager
import com.example.stockdiary.utils.format
import com.example.stockdiary.utils.formatMoney
import com.example.stockdiary.utils.CRYPTO_DECIMALS
import com.example.stockdiary.utils.formatQuantityFor
import com.example.stockdiary.utils.formatTrim
import com.example.stockdiary.utils.currencySymbol
import com.example.stockdiary.common.isPriceStale
import com.example.stockdiary.common.priceAgeStamp
import com.example.stockdiary.utils.pricePrecisionFor
import com.example.stockdiary.utils.shareUnitWord
import com.example.stockdiary.utils.totalValueCny
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AssetDetailScreen(
    @Suppress("UNUSED_PARAMETER") assetId: Long,
    viewModel: AssetDetailViewModel,
    modifier: Modifier = Modifier,
    onNavigateBack: () -> Unit = {}
) {
    // 六条流已合流为 AssetDetailViewModel.AssetDetailUiState（同 Dashboard/Portfolio 模式）：
    // 一次加载/刷新改哪几个字段集中在一处，UI 只保留一条订阅。
    // 下面按原变量名取别名，页面主体逻辑不动。
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val asset = uiState.asset
    val dividends = uiState.dividends
    val splitDate = uiState.splitDate
    val isLoading = uiState.isLoading
    val isDividendLoading = uiState.isDividendLoading
    val errorMessage = uiState.errorMessage
    val refreshError = uiState.refreshError
    val isRefreshing = uiState.isRefreshing
    val dividendStaleHint = uiState.dividendStaleHint
    val ambiguousSymbolHint = uiState.ambiguousSymbolHint
    // 订阅汇率版本：详情页的「¥ 当前价」在汇率刷新后立即更新（读普通字段不会触发重组）
    rememberExchangeRateRevision()

    // 每次进入都重读一次本地库。
    // 详情页 VM 挂在 Activity 级 ViewModelStore 上（key = "detail_$id"），返回后实例不销毁，
    // 而它的 init 只加载一次 —— 不重读的话，用户刷新行情/改账户后再进同一资产，
    // 看到的是上次打开时的旧价与旧分红，并且会据此编辑或删除。
    // loadAssetData 只读库、不打网络（forceRefreshDividend 默认 false）。
    // P3-13（2026-12-31）：VM 的 init 已不再加载，这里是**唯一**加载入口（首次进组合即首屏加载）。
    LaunchedEffect(viewModel) { viewModel.loadAssetData() }

    var showEditDialog by remember { mutableStateOf(false) }
    var showAdjustDialog by remember { mutableStateOf(false) }
    var showDeleteDialog by remember { mutableStateOf(false) }
    var isDeleting by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    // 提示宿主在导航层（见 GoldVaultNavHost）：本页只发消息，不持有 SnackbarHostState
    val appSnackbar = LocalAppSnackbar.current
    // R-02：刷新（价格同步）失败改用 Snackbar 提示：不再占用整页错误页，也不会被加载流程清掉
    LaunchedEffect(refreshError) {
        refreshError?.let { message ->
            viewModel.clearRefreshError()
            appSnackbar.show(message)
        }
    }

    val shareBonus = remember(asset, dividends, splitDate) {
        val assetVal = asset ?: return@remember null
        val symbol = StockCodeManager.normalizeSymbol(assetVal.symbol ?: "")
        if (symbol.isBlank()) return@remember null
        // 与首页收息进度同源：「今年已宣告优先、无则 TTM」（见 DividendYieldCalculator.getDeclaredOrTTMPerTenShares）
        DividendYieldCalculator.getDeclaredOrTTMPerTenShares(dividends, splitDate = splitDate)
    }

    Scaffold(
        contentWindowInsets = WindowInsets.statusBars,
        topBar = {
            TopAppBar(
                title = {
                    val currentAsset = asset
                    if (currentAsset != null) {
                        // 资产名加省略号：标题栏右侧还挂着编辑/删除/刷新三个按钮，
                        // 基金名动辄二十几个字，不省略的话会一路顶到图标上。
                        // 这里不需要 weight —— TopAppBar 的 title 槽本身就被限制在
                        // 返回键与操作按钮之间的剩余宽度里，Text 拿到的是有界宽度，
                        // maxLines + Ellipsis 就能生效（title 槽不是 RowScope，写 weight 编译不过）。
                        Column {
                            SingleLineText(
                                text = currentAsset.name,
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold
                            )
                            currentAsset.symbol?.let {
                                // 抵押/借币行 symbol 带 #collateral / #loan 后缀（库内唯一键），
                                // 详情页副标题只展示交易对，避免把英文后缀裸给用户看
                                Text(text = stripLoanSuffix(it), style = MaterialTheme.typography.labelSmall, color = AppTheme.colors.onSurfaceVariant)
                            }
                        }
                    } else {
                        Text("资产详情")
                    }
                },
                navigationIcon = {
                    IconButton(onClick = onNavigateBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                    }
                },
                actions = {
                    val currentAsset = asset
                    if (currentAsset != null) {
                        IconButton(onClick = { showEditDialog = true }) {
                            Icon(Icons.Filled.Edit, contentDescription = "编辑")
                        }
                        IconButton(onClick = { showDeleteDialog = true }) {
                            Icon(Icons.Filled.Delete, contentDescription = "删除", tint = AppTheme.colors.error)
                        }
                    }
                    // STOCK/FUND/CRYPTO 都有实时行情，都该能单独刷新。
                    // 加密货币不是被刻意排除：AssetSyncManager.syncSingleAsset 有完整的
                    // CRYPTO 分支（币安取价 + 主机熔断 + LD 按底层 1:1 计价）。
                    // 银行存款没有实时行情，不加刷新按钮（正确）
                    if (currentAsset != null && (currentAsset.type == AssetType.STOCK || currentAsset.type == AssetType.FUND || currentAsset.type == AssetType.CRYPTO)) {
                        IconButton(
                            onClick = { viewModel.refreshData() },
                            enabled = !isRefreshing
                        ) {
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
        modifier = modifier
    ) { padding ->
        if (isLoading) {
            Box(
                modifier = Modifier.fillMaxSize().padding(padding),
                contentAlignment = Alignment.Center
            ) {
                CircularProgressIndicator()
            }
        } else if (errorMessage != null) {
            Box(
                modifier = Modifier.fillMaxSize().padding(padding),
                contentAlignment = Alignment.Center
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(
                        Icons.Filled.Error,
                        contentDescription = null,
                        modifier = Modifier.size(64.dp),
                        tint = AppTheme.colors.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.height(16.dp))
                    Text(errorMessage ?: "", style = MaterialTheme.typography.bodyLarge)
                    Spacer(modifier = Modifier.height(16.dp))
                    Button(onClick = { viewModel.loadAssetData() }) {
                        Text("重试")
                    }
                }
            }
        } else {
            val a = asset ?: return@Scaffold
            LazyColumn(
                modifier = Modifier.fillMaxSize().padding(padding),
                contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                // 基本信息卡片
                item {
                    Card(
                        shape = RoundedCornerShape(12.dp),
                        colors = CardDefaults.cardColors(containerColor = AppTheme.colors.surfaceContainer)
                    ) {
                        Column(modifier = Modifier.padding(16.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text("基本信息", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                                AssistChip(
                                    onClick = { },
                                    enabled = false,
                                    label = { Text(a.type.displayName, fontSize = 11.sp) }
                                )
                            }
                            Spacer(modifier = Modifier.height(12.dp))
                            DetailRow("账户", a.account)
                            // 单位必须按「这条记录的 balance 到底是什么」来选，不能一律挂「份」：
                            // - 银行存款：balance 是本金（元）→「¥金额」，行标签「余额」；
                            // - 负债类（贷款/信用卡/房贷/车贷/其他负债）：balance 是欠款金额（元）
                            //   →「¥金额」，行标签「欠款」。原先它掉进 else 分支，30 万房贷被显示成
                            //   「300000.00 份」，用户以为自己在还某个「份额」，也会怀疑利息算错；
                            // - 股票/基金/加密：balance 是真的持仓数量 →「股」/「份」。
                            //
                            // 判定用 `type.isLiability` 而**不是** `asset.isDebt`：isDebt 里还包含
                            // 「余额为负的加密借币」（见 Asset.isDebt），可那笔标的的 balance 是
                            // **数量**（负数份），单位仍该是「份」——把它显示成「¥-5.00」等于把
                            // 数量和金额两种量纲混成一个数字，比原来的「-5.00 份」更误导。
                            val isMoneyAmount = a.type.isLiability || a.type == AssetType.BANK_DEPOSIT
                            val holdingRowLabel = when {
                                a.type.isLiability -> "欠款"
                                a.type == AssetType.BANK_DEPOSIT -> "余额"
                                else -> "持仓"
                            }
                            DetailRow(
                                holdingRowLabel,
                                if (isMoneyAmount) {
                                    // 金额**不取绝对值**：负债余额本该是正数（欠多少写多少），
                                    // 历史上也确实存在负值脏行（Asset.init 已不做校验，理由见 Asset.kt），
                                    // 负号本身就是「这行数据有问题」的信号，藏起来只会更难排查。
                                    a.balance.formatMoney()
                                } else {
                                    // 数量格式统一走 formatQuantityFor：股票整数、场内基金整数份
                                    // （存量小数份额按实显示）、场外基金 2 位、加密货币固定 8 位。
                                    val quantityText = a.balance.formatQuantityFor(a.type, a.symbol)
                                    "$quantityText${if (a.type == AssetType.STOCK) "股" else "份"}"
                                }
                            )
                            // 价格/市值都带 ¥ 符号，那就必须是人民币口径：
                            // 原币价格要按资产币种折算，不能直接套 ¥
                            a.currentPrice?.let { price ->
                                // 精度与持仓页、加减仓弹窗共用同一套判定（utils.pricePrecisionFor），
                                // 以前这里内联写了一遍，三处各写一份必然漂移
                                DetailRow(
                                    "当前价",
                                    (if (a.type == AssetType.CRYPTO)
                                        "¥" + ExchangeRateManager.toCny(price, a.currency).formatTrim(CRYPTO_DECIMALS)
                                    else
                                        ExchangeRateManager.toCny(price, a.currency)
                                            .formatMoney(digits = pricePrecisionFor(a.type, a.symbol))) +
                                        syncStamp(a.lastSyncTime),
                                    // 详情页保留「价格有多旧」的口径（>24h 用主题 error 色）；
                                    // 首页/持仓卡片已改为只看「这次刷新是否失败」，两者语义不同
                                    valueColor = if (isPriceStale(a.lastSyncTime))
                                        MaterialTheme.colorScheme.error else AppTheme.colors.onSurface
                                )
                            }
                            DetailRow("当前市值", a.totalValueCny.formatMoney())
                            a.interestRate?.let { rate ->
                                if (rate > 0) DetailRow("年利率", "${rate.format(2)}%")
                            }
                            // 到期日：存款/贷款/信用卡等固定期限资产才有，有值就显示
                            a.dueDate?.let { due ->
                                DetailRow("到期日", due)
                            }
                            // 歧义符号探测已落定的结论（双命中 / 双查无）：这两类刻意不改库，
                            // 从前只有 WARN 日志。放在基本信息卡内、不新建页面 —— 用户看
                            // 「价格一直不更新」时，就地能看到「为什么没修」。
                            ambiguousSymbolHint?.let { hint ->
                                Spacer(modifier = Modifier.height(8.dp))
                                Text(
                                    text = hint,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = AppTheme.colors.error
                                )
                            }
                        }
                    }
                }

                // 分红信息（仅股票/基金）
                if (a.type == AssetType.STOCK || a.type == AssetType.FUND) {
                    item {
                        Card(
                            shape = RoundedCornerShape(12.dp),
                            colors = CardDefaults.cardColors(containerColor = AppTheme.colors.surfaceContainer)
                        ) {
                            Column(modifier = Modifier.padding(16.dp)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Text("分红信息", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                                }
                                Spacer(modifier = Modifier.height(12.dp))

                                // 陈旧提示放在数据之前：空结果保留旧值是刻意的（不清库），
                                // 但用户必须知道「这次没取到、年化用的是 N 天前的记录」。
                                if (dividendStaleHint != null) {
                                    Text(
                                        text = dividendStaleHint,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = AppTheme.colors.error
                                    )
                                    Spacer(modifier = Modifier.height(8.dp))
                                }

                                if (isDividendLoading) {
                                    CircularProgressIndicator(modifier = Modifier.size(24.dp))
                                } else if (dividends.isEmpty()) {
                                    Text("暂无分红数据", style = MaterialTheme.typography.bodyMedium, color = AppTheme.colors.onSurfaceVariant)
                                    // 货基通常没有现金分红记录，但首页「今年预计」按每万份收益计入了它
                                    // （见 DividendProgressCalculator 的货基分支）：详情页不补一行来源说明，
                                    // 用户就对不上首页那个数（P3-15）。口径与本卡「年化收益」行同源
                                    // （DividendIncomeCalculator.calculateAnnualIncome 的货基分支）。
                                    val mci = a.millionCopiesIncome
                                    if (a.type == AssetType.FUND && mci != null && mci > 0.0) {
                                        Spacer(modifier = Modifier.height(8.dp))
                                        DetailRow(
                                            "按万份收益估算年化",
                                            DividendIncomeCalculator.calculateAnnualIncome(a).formatMoney()
                                        )
                                    }
                                } else {
                                    val ttm = shareBonus
                                    if (ttm != null) {
                                        // 口径与首页「今年预计」同源：今年已宣告优先、无则 TTM。
                                        // 这是原币金额（外币持仓的分红不是人民币），不能套 ¥ 符号。
                                        DetailRow(
                                            "预计每十${a.shareUnitWord}分红",
                                            ttm.formatMoney(symbol = currencySymbol(a.currency))
                                        )
                                        // 股息率与上面展示的每十股分红同源：用同一个 per-ten-shares 口径算，
                                        // 不再单独走 TTM 窗口，否则「每十股分红」与「股息率」两套尺子对不上
                                        val price = a.currentPrice ?: a.purchasePrice
                                        DetailRow(
                                            "股息率",
                                            if (price > 0) "${((ttm / 10.0 / price) * 100).format(2)}%" else "—"
                                        )
                                        val annualIncome = DividendIncomeCalculator.calculateAnnualIncome(a, ttm)
                                        DetailRow("年化收益", annualIncome.formatMoney())
                                    }
                                    DetailRow("分红次数", "${dividends.size}次")
                                }
                                // 年化收益（含万份收益分支）都是按当前持仓回算的估算值，整卡只标一次
                                if (!isDividendLoading &&
                                    (dividends.isNotEmpty() || (a.millionCopiesIncome ?: 0.0) > 0.0)
                                ) {
                                    Spacer(modifier = Modifier.height(8.dp))
                                    Text(
                                        text = estimateDisclosureNote("年化收益"),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = AppTheme.colors.onSurfaceVariant
                                    )
                                }
                            }
                        }
                    }
                }

                // 操作按钮。
                // 放开 CRYPTO：以前只对 STOCK/FUND 显示，想改加密货币持仓只能进「编辑资产」
                // 手改总数——那样既不会生成交易流水，参考单价也不会按余额加权摊薄，
                // 等于绕开了整条加减仓链路。AssetSyncManager.syncSingleAsset 本来就有完整的
                // CRYPTO 分支（见上方刷新按钮的注释），这里没理由再拦一道。
                // 银行存款确实没有"加仓/减仓"语义（本金直接改），继续不显示。
                if (a.type == AssetType.STOCK || a.type == AssetType.FUND || a.type == AssetType.CRYPTO) {
                    item {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Button(
                                onClick = { showEditDialog = true },
                                modifier = Modifier.weight(1f),
                                colors = ButtonDefaults.buttonColors(containerColor = AppTheme.colors.primary)
                            ) {
                                Text("编辑资产")
                            }
                            Button(
                                // 加仓减仓此前只有弹窗没有入口，整条链路（含参考价摊薄与流水记录）
                                // 一直处于「写好了但谁也点不到」的状态。
                                onClick = { showAdjustDialog = true },
                                modifier = Modifier.weight(1f)
                            ) {
                                Text("加仓 / 减仓")
                            }
                        }
                    }
                }
            }
        }
    }

    // 编辑弹窗
    val currentAsset = asset
    if (showEditDialog && currentAsset != null) {
        EditAssetDialog(
            asset = currentAsset,
            onDismiss = { showEditDialog = false },
            onConfirm = { updatedAsset ->
                // 同 Dashboard/Portfolio：保存失败也要关闭弹窗并提示，
                // 不能把用户留在一个按钮永久转圈、又没有其它出口的对话框里
                scope.launch {
                    runCatching { viewModel.updateAsset(updatedAsset) }
                        .onFailure {
                            AppLogger.e("更新资产失败: ${it.message}", it, "AssetDetailScreen")
                            appSnackbar.show("保存失败：${it.message ?: "未知错误"}")
                        }
                    showEditDialog = false
                }
            }
        )
    }

    // 加仓 / 减仓：只改份额，不询问成交价，不写成本/流水
    if (showAdjustDialog && currentAsset != null) {
        AdjustPositionDialog(
            asset = currentAsset,
            onDismiss = { showAdjustDialog = false },
            onConfirm = { updatedAsset ->
                scope.launch {
                    val failure = runCatching {
                        viewModel.adjustPosition(updatedAsset)
                    }.exceptionOrNull()
                    if (failure == null) {
                        appSnackbar.show("已记录")
                    } else {
                        AppLogger.e("调整持仓失败: ${failure.message}", failure, "AssetDetailScreen")
                        appSnackbar.show("调整失败：${failure.message ?: "未知错误"}")
                    }
                    // 成败都要关：否则按钮永久转圈且没有出口
                    showAdjustDialog = false
                }
            }
        )
    }

    // 删除确认
    if (showDeleteDialog) {
        AlertDialog(
            onDismissRequest = { showDeleteDialog = false },
            title = { Text("确认删除") },
            text = { Text("确定要删除「${asset?.name ?: ""}」吗？此操作不可撤销。") },
            confirmButton = {
                Button(
                    onClick = {
                        if (isDeleting) return@Button
                        isDeleting = true
                        scope.launch {
                            val failure = runCatching { viewModel.deleteAsset() }.exceptionOrNull()
                            // 无论成败都要收尾：失败时留在原页面并提示，不能卡在转圈 + 对话框不关
                            isDeleting = false
                            showDeleteDialog = false
                            if (failure == null) {
                                onNavigateBack()
                            } else {
                                AppLogger.e("删除资产失败: ${failure.message}", failure, "AssetDetailScreen")
                                appSnackbar.show("删除失败：${failure.message ?: "未知错误"}")
                            }
                        }
                    },
                    enabled = !isDeleting,
                    colors = ButtonDefaults.buttonColors(containerColor = AppTheme.colors.error)
                ) {
                    if (isDeleting) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                            color = AppTheme.colors.onError
                        )
                    } else {
                        Text("删除")
                    }
                }
            },
            dismissButton = { TextButton(onClick = { showDeleteDialog = false }) { Text("取消") } }
        )
    }
}

/**
 * 行情新鲜度后缀，形如 " · 2小时前更新"。
 *
 * 用户看到「¥12.34」时无从判断这个价是刚抓的还是三天前的——尤其页面已经给出
 * 「价格待更新 / 币安暂不可达」这类状态时，一个"多久之前"比状态词更有用。
 *
 * 判定/格式/阈值全部委托给 [com.example.stockdiary.utils.priceAgeStamp]，
 * 这里只保留给**资产详情页**用（首页/持仓卡片已改为只看「这次刷新是否失败」）：
 * - `lastSyncTime == 0`（从未同步）→ 空串（toRelativeTime(0) 会算成"几十年前"）；
 * - 1 小时内 → 空串（足够新鲜，不占篇幅）；
 * - 超过 1 小时 → " · N小时前更新" / " · N天前更新"；
 * - 超过 24 小时 → 同一文案 + 主题 error 色警示（见上面的 valueColor）。
 */
private fun syncStamp(lastSyncTime: Long): String = priceAgeStamp(lastSyncTime)

@Composable
private fun DetailRow(label: String, value: String, valueColor: androidx.compose.ui.graphics.Color = AppTheme.colors.onSurface) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(label, style = MaterialTheme.typography.bodyMedium, color = AppTheme.colors.onSurfaceVariant)
        Text(value, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium, color = valueColor)
    }
}