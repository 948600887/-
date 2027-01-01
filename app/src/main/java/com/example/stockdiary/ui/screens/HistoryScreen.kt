package com.example.stockdiary.ui.screens

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.Save
import androidx.compose.material.icons.automirrored.filled.ShowChart
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.viewmodel.compose.viewModel
import com.example.stockdiary.data.sync.nowShanghai
import com.example.stockdiary.data.sync.shouldWarnIntradaySnapshot
import com.example.stockdiary.di.LocalAppContainer
import com.example.stockdiary.ui.components.LocalAppSnackbar
import com.example.stockdiary.ui.screens.history.components.HistoryCustomRangeBar
import com.example.stockdiary.ui.screens.history.components.HistorySaveSnapshotDialog
import com.example.stockdiary.ui.screens.history.components.HistoryPeriodSelector
import com.example.stockdiary.ui.screens.history.components.SnapshotManagerDialog
import com.example.stockdiary.ui.screens.history.components.historyAssetDistribution
import com.example.stockdiary.ui.screens.history.components.historyMonthlyReturnChart
import com.example.stockdiary.ui.screens.history.components.historyOverviewCard
import com.example.stockdiary.ui.screens.history.components.historyPeriodReturnCard
import com.example.stockdiary.ui.screens.history.components.historyRiskCard
import com.example.stockdiary.ui.screens.history.components.historyTrendChart
import com.example.stockdiary.ui.theme.AppTheme
import com.example.stockdiary.ui.viewmodels.HistoryViewModel

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HistoryScreen(
    modifier: Modifier = Modifier
) {
    val container = LocalAppContainer.current
    val viewModel: HistoryViewModel = viewModel(factory = HistoryViewModel.factory(container))
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val preferences by viewModel.preferences.collectAsStateWithLifecycle()

    // 提示宿主在导航层（见 GoldVaultNavHost）：本页只发消息，不持有 SnackbarHostState
    val appSnackbar = LocalAppSnackbar.current
    // HST-01：旋屏/配置变更后弹窗不丢（与设置页 P3-12 同口径）
    var showSaveDialog by rememberSaveable { mutableStateOf(false) }
    var showSnapshotManager by rememberSaveable { mutableStateOf(false) }
    val managerSnapshots by viewModel.managerSnapshots.collectAsStateWithLifecycle()

    // 快照管理列表只在其打开时订阅全表，关闭即停
    LaunchedEffect(showSnapshotManager) {
        viewModel.setSnapshotManagerVisible(showSnapshotManager)
    }

    // 每次进入历史页：应用默认周期；若构建日不是今天（跨天发生在别的 Tab，ON_RESUME
    // 观察者当时不在组合里）则重新订阅读取流，让窗口上界与「今日已保存」标记跟上新日期。
    LaunchedEffect(Unit) { viewModel.onScreenEntered() }

    // 回前台补一次「今天」重算：进程被冻结后午夜协程可能被推迟，
    // 否则零点后回到本页，「今日快照已保存」标记与周期窗口还停在昨天。
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) viewModel.onScreenResumed()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // 先清状态再展示（理由同 DashboardScreen）：切页时状态已清，回来不会重弹。
    LaunchedEffect(uiState.errorMessage) {
        uiState.errorMessage?.let { message ->
            viewModel.clearError()
            appSnackbar.show(message)
        }
    }

    val saveResult = uiState.saveResult
    LaunchedEffect(saveResult) {
        saveResult?.let { result ->
            viewModel.clearSaveResult()
            if (result.isSuccess) {
                appSnackbar.show("保存成功")
                showSaveDialog = false
            } else {
                // 失败时也要关闭对话框：失败原因写在 uiState.errorMessage 里、由上面的
                // errorMessage effect 弹 Snackbar；若对话框仍开着，它的模态遮罩会盖住
                // Snackbar，用户只看到「保存」按钮点了没反应、反复重试。关掉遮罩后
                // 真实原因（如「当天没有持仓，未保存快照」）才能正常显示。
                showSaveDialog = false
            }
        }
    }

    Scaffold(
        contentWindowInsets = WindowInsets.statusBars,
        modifier = modifier,
        topBar = {
            TopAppBar(
                // 与底部导航 Label「历史」保持一致（此前页内写「资产分析」，同一入口两个名字）
                title = { Text("历史", fontWeight = FontWeight.Bold) },
                actions = {
                    // 只客观陈述状态：已保存 / 未保存。首帧未到（snapshotsFrameReady=false）
                    // 不表态——UiState 初始 hasTodaySnapshot=false，否则会先闪一下「未保存」；
                    // 读取失败（loadError != null）或「全部」分页未读完时数据不完整，也不表态。
                    if (uiState.snapshotsFrameReady &&
                        uiState.loadError == null &&
                        uiState.isSnapshotsPagedComplete
                    ) {
                        Text(
                            text = if (uiState.hasTodaySnapshot) "今日快照已保存" else "今日快照未保存",
                            style = MaterialTheme.typography.labelSmall,
                            color = AppTheme.colors.onSurfaceVariant,
                            modifier = Modifier.padding(end = 8.dp)
                        )
                    }
                    // 快照管理入口：列表式按日期删除/重存，趋势图不承担编辑入口
                    IconButton(onClick = { showSnapshotManager = true }) {
                        Icon(
                            Icons.AutoMirrored.Filled.List,
                            contentDescription = "快照管理",
                            tint = AppTheme.colors.onSurfaceVariant
                        )
                    }
                    // HST-04：首帧未就绪/读取失败/正在保存时不给点——此时 uiState.assets 为空，
                    // 弹窗会显示「净资产 ¥0.00」且保存必报「当天没有持仓」，误导用户。
                    val canSaveSnapshot = !uiState.isSaving &&
                        uiState.snapshotsFrameReady &&
                        uiState.loadError == null &&
                        !uiState.isLoading
                    IconButton(
                        onClick = { showSaveDialog = true },
                        enabled = canSaveSnapshot
                    ) {
                        if (uiState.isSaving) {
                            CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                        } else {
                            Icon(
                                Icons.Default.Save,
                                contentDescription = "保存快照",
                                tint = when {
                                    !canSaveSnapshot -> AppTheme.colors.onSurfaceVariant.copy(alpha = 0.38f)
                                    uiState.hasTodaySnapshot -> AppTheme.colors.onSurfaceVariant
                                    else -> MaterialTheme.colorScheme.primary
                                }
                            )
                        }
                    }
                }
            )
        }
    ) { padding ->
        // 周期选择器放在两条分支的公共外层：否则一旦某周期窗口内没有快照，
        // 选择器随 LazyColumn 一起消失，用户再也切不回「全部」。
        Column(modifier = Modifier.fillMaxSize().padding(padding)) {
            HistoryPeriodSelector(
                selectedPeriod = uiState.selectedPeriod,
                onPeriodSelected = { viewModel.selectPeriod(it) }
            )
            if (uiState.selectedPeriod == "CUSTOM") {
                HistoryCustomRangeBar(
                    appliedStart = uiState.customStartDate,
                    appliedEnd = uiState.customEndDate,
                    onApply = viewModel::applyCustomRange
                )
            }
            val loadError = uiState.loadError
            when {
                // 冷启动 Room 首帧未到：显示加载态，别先闪一屏「暂无历史数据」
                uiState.isLoading || !uiState.snapshotsFrameReady -> HistoryLoadingContent(
                    modifier = Modifier.fillMaxSize()
                )
                // 读取流自身失败（磁盘/DB）：页面级错误 + 重试，不能一直空着
                loadError != null -> HistoryLoadErrorContent(
                    message = loadError,
                    onRetry = viewModel::refresh,
                    modifier = Modifier.fillMaxSize()
                )
                // 「全部」周期分页未读完：先读出的几批是旧快照，不能当完整窗口渲染
                // 总览/期间增值/风险指标，否则数字会先按旧数据跳变再稳定。
                !uiState.isSnapshotsPagedComplete -> HistoryLoadingContent(
                    modifier = Modifier.fillMaxSize()
                )
                uiState.filteredSnapshots.isEmpty() -> EmptyHistoryContent(
                    // 按全库计数判断，不能用当前周期的 filteredSnapshots：
                    // 「1周内没有」不等于「一条快照都没有」，否则会误报「暂无历史数据」
                    hasAnySnapshot = uiState.hasAnySnapshot,
                    isCustomRange = uiState.selectedPeriod == "CUSTOM",
                    modifier = Modifier.fillMaxSize()
                )
                else -> {
                    val latest = uiState.filteredSnapshots.last()
                    val earliest = uiState.filteredSnapshots.first()

                    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
                        val trendChartHeight = maxOf(maxHeight * 0.3f, 180.dp)
                        LazyColumn(
                            modifier = Modifier.fillMaxSize(),
                            contentPadding = PaddingValues(bottom = 24.dp)
                        ) {
                            historyOverviewCard(latest = latest)
                            historyTrendChart(
                                snapshots = uiState.filteredSnapshots,
                                selectedPeriod = uiState.selectedPeriod,
                                height = trendChartHeight
                            )
                            historyPeriodReturnCard(
                                earliest = earliest,
                                latest = latest,
                                snapshotCount = uiState.filteredSnapshots.size
                            )

                            // 快照不足（<2 份）时 statistics 为 null，风险卡片仍保留并提示「至少需要
                            // 2 份历史快照」而非整块消失——否则用户会以为功能丢了。
                            historyRiskCard(stats = uiState.statistics)

                            if (preferences.showHistoryMonthlyGrowth) {
                                historyMonthlyReturnChart(monthlyReturns = uiState.monthlyReturns)
                            }
                            historyAssetDistribution(latest = latest)
                        }
                    }
                }
            }
        }
    }

    if (showSaveDialog) {
        // 提示只在点保存时计算一次：不在页面放常驻标签，也不显示相对时间。
        val warnIntradayPrice = remember(showSaveDialog) {
            shouldWarnIntradaySnapshot(nowShanghai())
        }
        HistorySaveSnapshotDialog(
            assets = uiState.assets,
            isSaving = uiState.isSaving,
            warnIntradayPrice = warnIntradayPrice,
            onDismiss = { showSaveDialog = false },
            onConfirm = { viewModel.saveSnapshot() }
        )
    }

    if (showSnapshotManager) {
        SnapshotManagerDialog(
            snapshots = managerSnapshots,
            onDelete = viewModel::deleteManagedSnapshot,
            onResave = viewModel::resaveManagedSnapshot,
            onUpdate = viewModel::updateManagedSnapshot,
            onDismiss = { showSnapshotManager = false },
            isOperating = uiState.isManagerOperating,
            operationError = uiState.managerError,
            operationNotice = uiState.managerNotice
        )
    }
}

@Composable
private fun HistoryLoadingContent(modifier: Modifier = Modifier) {
    Box(modifier = modifier, contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            CircularProgressIndicator()
            Spacer(modifier = Modifier.height(12.dp))
            Text(
                "正在读取历史数据…",
                style = MaterialTheme.typography.bodyMedium,
                color = AppTheme.colors.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun HistoryLoadErrorContent(
    message: String,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier
) {
    Box(modifier = modifier, contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(message, style = MaterialTheme.typography.titleMedium)
            Spacer(modifier = Modifier.height(8.dp))
            TextButton(onClick = onRetry) { Text("重试") }
        }
    }
}

@Composable
private fun EmptyHistoryContent(
    hasAnySnapshot: Boolean,
    isCustomRange: Boolean = false,
    modifier: Modifier = Modifier
) {
    Box(
        modifier = modifier,
        contentAlignment = Alignment.Center
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(
                Icons.AutoMirrored.Filled.ShowChart, contentDescription = null,
                modifier = Modifier.size(64.dp), tint = AppTheme.colors.onSurfaceVariant
            )
            Spacer(modifier = Modifier.height(16.dp))
            if (hasAnySnapshot) {
                // 有快照但被当前周期滤掉了：提示切更长的周期，而不是让人以为没数据。
                Text("当前周期内暂无快照", style = MaterialTheme.typography.titleMedium)
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    if (isCustomRange) "试试调整自定义日期范围，或切换到更长的周期，或点右上角补一份快照"
                    else "试试切换到更长的周期，或点右上角补一份快照",
                    style = MaterialTheme.typography.bodyMedium,
                    color = AppTheme.colors.onSurfaceVariant
                )
            } else {
                Text("暂无历史数据", style = MaterialTheme.typography.titleMedium)
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    "点击右上角保存第一份快照",
                    style = MaterialTheme.typography.bodyMedium,
                    color = AppTheme.colors.onSurfaceVariant
                )
            }
        }
    }
}
