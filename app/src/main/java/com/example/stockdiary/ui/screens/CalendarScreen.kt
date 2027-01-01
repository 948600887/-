package com.example.stockdiary.ui.screens

import com.example.stockdiary.data.dividend.DividendRecord
import com.example.stockdiary.data.dividend.titleWithEstimateDisclosure
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Calculate
import androidx.compose.material.icons.filled.CalendarMonth
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.compose.runtime.LaunchedEffect
import com.example.stockdiary.database.Asset
import com.example.stockdiary.database.AssetType
import com.example.stockdiary.di.LocalAppContainer
import com.example.stockdiary.ui.components.LocalAppSnackbar
import com.example.stockdiary.ui.screens.calendar.components.CalendarCard
import com.example.stockdiary.ui.components.FireCalculationDialog
import com.example.stockdiary.ui.screens.calendar.components.DividendDayDetail
import com.example.stockdiary.ui.screens.calendar.components.StatColumn
import com.example.stockdiary.ui.screens.calendar.components.TabButton
import com.example.stockdiary.ui.theme.AppTheme
import com.example.stockdiary.ui.viewmodels.CalendarViewModel
import com.example.stockdiary.ui.viewmodels.aggregateAssetsBySymbol
import com.example.stockdiary.common.MarketClock
import com.example.stockdiary.utils.format
import java.time.LocalDate
import java.time.format.TextStyle
import java.util.Locale

@Composable
fun CalendarScreen(
    modifier: Modifier = Modifier,
    onNavigateToAssets: () -> Unit = {}
) {
    val container = LocalAppContainer.current
    val viewModel: CalendarViewModel = viewModel(factory = CalendarViewModel.factory(container))
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()

    // 回前台保鲜检查：App 进程被 Doze 冻结时，VM 里的午夜重算协程会被推迟到解锁后才跑，
    // 这里在回前台的一刻补查「日历是否还是按昨天生成的」，过期立即重算。
    // 否则用户零点后切回日历页，25 号那格还是「暂无数据」、总览停在昨天的值。
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) viewModel.onScreenResumed()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val assets = uiState.assets
    val calendarData = uiState.calendarData
    val dividendDates = uiState.dividendDates
    val dividends = uiState.dividends
    val selectedDate = uiState.selectedDate
    val isLoading = uiState.isLoading
    val errorMessage = uiState.errorMessage
    val monthlyExpense = uiState.monthlyExpense
    val realAnnualIncome = uiState.realAnnualIncome
    // 「今天」只在页面层算一次（原来每个日历格子各调一次，一屏 42 次）；
    // 它也是「回到今天」的目标月份来源，避免在组合里反复 YearMonth.now()。
    // 日历的今天按北京时间，与快照 date 归属一致。
    val today = MarketClock.today()

    val dividendWarning by viewModel.dividendWarning.collectAsStateWithLifecycle()
    // 提示宿主在导航层（见 GoldVaultNavHost）：本页只发消息，不持有 SnackbarHostState
    val appSnackbar = LocalAppSnackbar.current

    // 进页补一次全量实时资产：FIRE 需要负债/加密货币（日历那份资产被裁过），
    // 「今天」格需要最新价（日历签名去重不含价格）。只查一次 Room，不触发分红抓取。
    // 进页/切回：跨天则重新生成（不只刷新今天格），同一天只补一次全量实时资产。
    LaunchedEffect(Unit) { viewModel.onScreenEntered() }

    // 天天基金限流提示：手动刷新撞 514 时，部分场外基金分红没抓全，给个非阻塞 Snackbar + 可稍后重试。
    // 与下面的 errorMessage（ErrorMessagCard，代表「同步失败」）分开，避免混淆。
    // 先清状态再展示：show 在应用级作用域上，不随本效应取消，回到日历不会重弹。
    LaunchedEffect(dividendWarning) {
        dividendWarning?.let {
            viewModel.clearDividendWarning()
            appSnackbar.show(it)
        }
    }

    var showFireDialog by remember { mutableStateOf(false) }

    // 空状态：无日历资产（日历只认股票/基金/存款；用户若只有加密货币或负债，不算"无资产"）
    if (!isLoading && assets.isEmpty()) {
        EmptyCalendarContent(
            modifier = modifier,
            hasOtherAssets = uiState.fireAssets.isNotEmpty(),
            onNavigateToAssets = onNavigateToAssets
        )
        return
    }

    // 首次加载：日历数据还没回来，先给进度条，别让用户对着一张全空的日历猜
    if (isLoading && calendarData.isEmpty()) {
        Box(modifier = modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            CircularProgressIndicator()
        }
        return
    }

    // Snackbar 由导航层统一托管（见 GoldVaultNavHost），这里只负责页面内容。
    Scaffold(
        contentWindowInsets = WindowInsets.statusBars,
        modifier = modifier.fillMaxSize(),
        containerColor = AppTheme.colors.background,
        contentColor = AppTheme.colors.onBackground
    ) { contentPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(contentPadding)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = androidx.compose.foundation.layout.Arrangement.Top
        ) {
            // 切月份/切 Tab 时的进度：数据要重新算，不给反馈会像卡住了
            if (isLoading) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }

            CalendarHeader(
                selectedTab = uiState.selectedTab,
                onTabSelected = { viewModel.selectTab(it) },
                // 生成中禁用 Tab 切换：旧任务会被取消、新任务重跑，连续点击只会让页面停在中途
                tabsEnabled = !isLoading,
                // 与资产页/持仓页同一套刷新交互：按钮置灰 + 转圈；切月/首载期间也禁用，
                // 避免手动刷新与自动重算并发跑两轮
                isRefreshing = uiState.isRefreshing,
                canRefresh = !isLoading,
                onRefresh = viewModel::refresh,
                // 打开计算器前再拉一次全量资产，保证按当前价/当前负债算
                onFireClick = {
                    viewModel.refreshLiveAssets()
                    showFireDialog = true
                }
            )

            CalendarCard(
                currentMonth = uiState.currentMonth,
                // 回调提到 remember(viewModel)：每次重组新建 lambda 会让 CalendarCard 参数变化，
                // 配合稳定 adapter 后，未变化的格子才能真正跳过重组。
                onMonthChange = remember(viewModel) { { month: java.time.YearMonth -> viewModel.selectMonth(month) } },
                calendarData = calendarData,
                dividendDates = dividendDates,
                selectedDate = selectedDate,
                onDateSelected = remember(viewModel) { { date: LocalDate? -> viewModel.selectDate(date) } },
                isAssetCalendar = uiState.selectedTab == "资产日历",
                today = today,
                monthNavEnabled = !isLoading
            )

            // 选中日期详情
            if (selectedDate != null) {
                SelectedDateDetail(
                    date = selectedDate,
                    value = calendarData[selectedDate] ?: 0.0,
                    // 不能用 containsKey：buildAssetCalendarMonth 把当月每天预填 0.0，
                    // containsKey 恒为 true，无快照的空白日也会显示「¥0.00」而不是「暂无数据」。
                    // 0.0 是「无数据」哨兵，负净资产是合法值（照常显示负号），故按非零判断。
                    hasData = hasCalendarValue(calendarData, selectedDate),
                    isAssetCalendar = uiState.selectedTab == "资产日历",
                    dividends = dividends,
                    assets = assets
                )
            }

            // 月度汇总：刷新时保持占位并置灰，避免每次切月都整块消失再出现（闪烁）
            MonthlySummary(
                isAssetCalendar = uiState.selectedTab == "资产日历",
                calendarData = calendarData,
                assetCount = assets.size,
                modifier = Modifier.alpha(if (isLoading) 0.5f else 1f)
            )

            if (errorMessage != null) {
                ErrorMessageCard(
                    message = errorMessage,
                    onDismiss = { viewModel.clearError() }
                )
            }

            // 分红覆盖不全（有标的「没问到」）时给一条非阻塞提示：
            // 那几格分红静默偏少是「没取到」，不是「这些票今年没分红」，两者不能混
            uiState.dividendCoverageHint?.let { hint ->
                DividendCoverageHint(text = hint)
            }
        }
    }

    if (showFireDialog) {
        val fireAssets = uiState.fireAssets
        // 未就绪占位不是 Dialog，系统返回键不会自动关它：补一个返回处理，避免把用户困在卡片上。
        BackHandler { showFireDialog = false }
        if (fireAssets.isNotEmpty()) {
            FireCalculationDialog(
                // FIRE 必须用全量资产（含负债与加密货币）
                assets = fireAssets,
                realAnnualIncome = realAnnualIncome,
                monthlyExpense = monthlyExpense,
                onDismiss = { showFireDialog = false },
                onExpenseChange = { viewModel.updateMonthlyExpense(it) }
            )
        } else {
            // 全量资产（含负债/加密）尚未加载完：宁显示加载占位，也不回退到不完整的日历资产
            // （日历 assets 缺负债/加密会让净资产口径变大、FIRE 目标被低估，C③）。
            // 加载可能因 Room 读取异常而一直为空：占位卡必须给「重试 / 取消」出口。
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center
            ) {
                Card(
                    shape = RoundedCornerShape(12.dp),
                    colors = CardDefaults.cardColors(containerColor = AppTheme.colors.surfaceContainer)
                ) {
                    Column(
                        modifier = Modifier.padding(20.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            CircularProgressIndicator(modifier = Modifier.size(20.dp))
                            Spacer(modifier = Modifier.width(10.dp))
                            Text("正在加载资产…", color = AppTheme.colors.onSurface)
                        }
                        Spacer(modifier = Modifier.height(12.dp))
                        Row {
                            TextButton(onClick = { showFireDialog = false }) { Text("取消") }
                            Spacer(modifier = Modifier.width(8.dp))
                            TextButton(onClick = { viewModel.refreshLiveAssets() }) { Text("重试") }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun EmptyCalendarContent(
    modifier: Modifier = Modifier,
    hasOtherAssets: Boolean = false,
    onNavigateToAssets: () -> Unit
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = androidx.compose.foundation.layout.Arrangement.Center
    ) {
        // 使用 Material 图标而非平台相关 emoji，保证不同设备上的视觉与无障碍语义一致。
        Icon(
            imageVector = Icons.Filled.CalendarMonth,
            contentDescription = null,
            tint = AppTheme.colors.primary,
            modifier = Modifier.size(48.dp)
        )
        Spacer(modifier = Modifier.height(16.dp))
        Text(
            if (hasOtherAssets) "暂无日历资产" else "暂无资产",
            fontSize = 18.sp,
            fontWeight = FontWeight.Bold,
            color = AppTheme.colors.onSurface
        )
        Spacer(modifier = Modifier.height(8.dp))
        Text(
            if (hasOtherAssets) {
                "日历仅展示股票、基金、银行存款的净值与分红；当前持仓为加密货币或负债，不在此页显示"
            } else {
                "请先在资产页面添加股票、基金或银行存款"
            },
            fontSize = 13.sp,
            color = AppTheme.colors.onSurfaceVariant
        )
        Spacer(modifier = Modifier.height(20.dp))
        Button(
            onClick = onNavigateToAssets,
            colors = ButtonDefaults.buttonColors(
                containerColor = AppTheme.colors.primary,
                contentColor = AppTheme.colors.onPrimary
            )
        ) {
            Text("去添加资产")
        }
    }
}

@Composable
private fun CalendarHeader(
    selectedTab: String,
    onTabSelected: (String) -> Unit,
    tabsEnabled: Boolean,
    isRefreshing: Boolean,
    canRefresh: Boolean,
    onRefresh: () -> Unit,
    onFireClick: () -> Unit
) {
    Column(
        modifier = Modifier.padding(16.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = androidx.compose.foundation.layout.Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "日历",
                fontSize = 24.sp,
                fontWeight = FontWeight.Bold,
                color = AppTheme.colors.onSurface
            )
            Surface(
                modifier = Modifier.clip(RoundedCornerShape(8.dp)),
                color = AppTheme.colors.surfaceContainer
            ) {
                Row {
                    TabButton(
                        text = "资产日历",
                        isSelected = selectedTab == "资产日历",
                        enabled = tabsEnabled,
                        onClick = { onTabSelected("资产日历") }
                    )
                    TabButton(
                        text = "收支日历",
                        isSelected = selectedTab == "收支日历",
                        enabled = tabsEnabled,
                        onClick = { onTabSelected("收支日历") }
                    )
                }
            }

            Row(verticalAlignment = Alignment.CenterVertically) {
                // 刷新：与资产页/持仓页同一个 IconButton + 转圈语义。
                // 该页的分红与「今天」一格的实时值都需要手动强制刷新，从前没有入口，
                // refresh() 与它下面的限流提示整条链路都是死代码。
                IconButton(onClick = onRefresh, enabled = !isRefreshing && canRefresh) {
                    if (isRefreshing) {
                        CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                    } else {
                        Icon(
                            imageVector = Icons.Filled.Refresh,
                            contentDescription = "刷新",
                            tint = AppTheme.colors.primary
                        )
                    }
                }
                IconButton(onClick = onFireClick) {
                    Icon(
                        imageVector = Icons.Filled.Calculate,
                        contentDescription = "FIRE 计算器",
                        tint = AppTheme.colors.primary
                    )
                }
            }
        }
    }
}

/**
 * 选中日期是否有真实日历数据（供 [SelectedDateDetail] 判断显示金额还是「暂无数据」）。
 *
 * `buildAssetCalendarMonth` 把当月每一天都预填成 0.0，`containsKey` 恒为 true 不能用来判
 * 有无数据；0.0 是「无数据」哨兵，负净资产（负债 > 资产）是合法值，所以判据是「非零」，
 * 与日历格子（[com.example.stockdiary.ui.screens.calendar.components.CalendarDayCell] 的
 * `day.value != 0.0`）和 [MonthlySummary] 的计数口径一致。
 */
internal fun hasCalendarValue(calendarData: Map<LocalDate, Double>, date: LocalDate): Boolean =
    (calendarData[date] ?: 0.0) != 0.0

private data class DividendAssetSignature(
    val symbol: String?,
    val name: String,
    val type: AssetType,
    val balance: Double,
    val currency: String
)

@Composable
private fun SelectedDateDetail(
    date: LocalDate,
    value: Double,
    hasData: Boolean,
    isAssetCalendar: Boolean,
    dividends: List<Pair<String, List<DividendRecord>>>,
    assets: List<Asset>
) {
    // Room 会因实时价变化频繁发出新 Asset 列表，但分红详情只依赖以下五个字段。
    // 先按 UI 字段生成签名，让价格/同步时间变化时沿用旧 Map，避免整表 associateBy。
    val assetSignature = remember(assets) {
        assets.map {
            DividendAssetSignature(
                symbol = it.symbol,
                name = it.name,
                type = it.type,
                balance = it.balance,
                currency = it.currency
            )
        }
    }
    // 按代码分组并合并数量：同一代码在多个账户各有一笔时，日历金额是两笔之和，
    // 明细也必须按「合计持仓」折算才与格子/月汇总一致（associateBy 只会留最后一条）
    val assetMap = remember(assetSignature) { aggregateAssetsBySymbol(assets) }

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(16.dp),
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = AppTheme.colors.primaryContainer)
    ) {
        Column(
            modifier = Modifier.padding(16.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = androidx.compose.foundation.layout.Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "${date.monthValue}月${date.dayOfMonth}日",
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold,
                    color = AppTheme.colors.onSurface
                )
                Text(
                    text = date.dayOfWeek.getDisplayName(TextStyle.FULL, Locale.CHINA),
                    fontSize = 14.sp,
                    color = AppTheme.colors.onSurfaceVariant
                )
            }

            Spacer(modifier = Modifier.height(12.dp))

            if (isAssetCalendar) {
                Text("当日净资产", fontSize = 13.sp, color = AppTheme.colors.onSurfaceVariant)
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = if (hasData) "¥${value.format(2)}" else "暂无数据",
                    fontSize = 24.sp,
                    fontWeight = FontWeight.Bold,
                    color = if (hasData) AppTheme.colors.onSurface else AppTheme.colors.onSurfaceVariant
                )
            }

            DividendDayDetail(
                date = date,
                dividends = dividends,
                assetMap = assetMap
            )
        }
    }
}

private data class MonthlyAggregates(
    val snapshotDays: Int,
    val noDataDays: Int,
    val latestValue: Double,
    /**
     * 月度分红总额——**仅收支日历**使用。资产日历下这一累计值无意义（净资产不能跨天相加），
     * 大字显示的是 [latestValue]，本字段不被消费，故命名改为 monthlyIncome 以免读代码误以为
     * 资产日历大字显示的是「月度净资产总和」。
     */
    val monthlyIncome: Double,
    val positiveDays: Int,
    val zeroDays: Int
)

@Composable
private fun MonthlySummary(
    isAssetCalendar: Boolean,
    calendarData: Map<LocalDate, Double>,
    assetCount: Int,
    modifier: Modifier = Modifier
) {
    // 同一份月数据一次遍历算齐所有指标，并缓存到数据真正变化时再更新。
    val aggregates = remember(calendarData) {
        var snapshotDays = 0
        var noDataDays = 0
        var latestDate: LocalDate? = null
        var latestValue = 0.0
        var monthlyIncome = 0.0
        var positiveDays = 0
        var zeroDays = 0

        calendarData.forEach { (date, value) ->
            when {
                value > 0.0 -> {
                    snapshotDays++
                    positiveDays++
                }
                value < 0.0 -> {
                    // 净资产为负（负债 > 资产）是合法状态：这天**确实有**快照，只是净值算出来是负的。
                    // 旧写法把它漏在两个分支之外 —— 既不计入「有数据天数」也不计入「无数据天数」，
                    // 且 latestValue 永远取不到它，于是有负债的用户会看到「本月资产总览 ¥0.00 /
                    // 有数据 0 天」，而日历格里明明有数（与 SelectedDateDetail 的 hasCalendarValue
                    // 同按「非零即有数据」口径）。这里按「有数据」计数。
                    snapshotDays++
                }
                else -> {
                    // 0.0 = 这天没有快照（无数据）
                    noDataDays++
                    zeroDays++
                }
            }
            // latestValue 取「最新那一天」的净值，负值天同样参与，否则总览恒为 0
            if (value != 0.0) {
                val previousLatestDate = latestDate
                if (previousLatestDate == null || date > previousLatestDate) {
                    latestDate = date
                    latestValue = value
                }
                // 仅收支日历消费此值；资产日历下不累加也无害（大字显示 latestValue）。
                monthlyIncome += value
            }
        }
        MonthlyAggregates(
            snapshotDays = snapshotDays,
            noDataDays = noDataDays,
            latestValue = latestValue,
            monthlyIncome = monthlyIncome,
            positiveDays = positiveDays,
            zeroDays = zeroDays
        )
    }
    val snapshotDays = aggregates.snapshotDays
    val noDataDays = aggregates.noDataDays
    val latestValue = aggregates.latestValue
    val monthlyIncome = aggregates.monthlyIncome
    val positiveDays = aggregates.positiveDays
    val zeroDays = aggregates.zeroDays

    Card(
        modifier = modifier
            .fillMaxWidth()
            .padding(16.dp),
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = AppTheme.colors.surfaceContainer)
    ) {
        Column(
            modifier = Modifier.padding(16.dp)
        ) {
            Text(
                text = if (isAssetCalendar) "本月资产总览" else titleWithEstimateDisclosure("本月分红汇总"),
                fontSize = 14.sp,
                fontWeight = FontWeight.Bold,
                color = AppTheme.colors.onSurface
            )
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = when {
                    // 资产日历只显示「最新一天的净值」，负值也带负号照常显示。
                    // 不能落到下面的 monthlyIncome 分支：那是当月每日净值累加，
                    // 跨天不可相加（5 天 × 50 万会显示成 250 万，比真实净值大一个数量级）。
                    isAssetCalendar -> if (snapshotDays > 0) "¥${latestValue.format(2)}" else "—"
                    monthlyIncome >= 0 -> "+¥${monthlyIncome.format(2)}"
                    else -> "-¥${(-monthlyIncome).format(2)}"
                },
                fontSize = 20.sp,
                fontWeight = FontWeight.Bold,
                color = if (isAssetCalendar) AppTheme.colors.onSurface
                else if (monthlyIncome >= 0) AppTheme.colors.lossRed else AppTheme.colors.profitGreen
            )

            Spacer(modifier = Modifier.height(12.dp))

            if (isAssetCalendar) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = androidx.compose.foundation.layout.Arrangement.SpaceEvenly
                ) {
                    StatColumn("有数据天数", snapshotDays.toString(), AppTheme.colors.primary)
                    StatColumn("无数据", noDataDays.toString(), AppTheme.colors.onSurfaceVariant)
                    StatColumn("持仓", assetCount.toString(), AppTheme.colors.primary)
                }
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = androidx.compose.foundation.layout.Arrangement.SpaceEvenly
                ) {
                    StatColumn("正收益天数", positiveDays.toString(), AppTheme.colors.lossRed)
                    StatColumn("无收益", zeroDays.toString(), AppTheme.colors.onSurfaceVariant)
                    StatColumn("持仓", assetCount.toString(), AppTheme.colors.primary)
                }
            }
        }
    }
}

@Composable
private fun ErrorMessageCard(
    message: String,
    onDismiss: () -> Unit
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)
    ) {
        Row(
            modifier = Modifier.padding(12.dp),
            horizontalArrangement = androidx.compose.foundation.layout.Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = message,
                fontSize = 13.sp,
                color = MaterialTheme.colorScheme.onErrorContainer
            )
            TextButton(onClick = onDismiss) {
                Text("关闭", color = MaterialTheme.colorScheme.onErrorContainer)
            }
        }
    }
}

/**
 * 分红覆盖不全的提示（「N 个标的未取到分红，日历按已有数据展示」）。
 *
 * 与 [ErrorMessageCard] 分开：那条是**失败**（要用户处理、可关闭），这条是**数据不全的
 * 说明**（不需要操作，数据本身是能用的）。样式对齐首页收息卡的 `StatusHint`。
 *
 * 文案由 `CalendarViewModel` 侧的 `dividendCoverageHint`（纯函数）生成，与首页
 * 「N 个标的未取到分红，收入按已有数据估算」同一套口径，这里只管显示。
 */
@Composable
private fun DividendCoverageHint(text: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp)
            .background(AppTheme.colors.warning.copy(alpha = 0.1f), RoundedCornerShape(8.dp))
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = Icons.Default.Info,
            contentDescription = null,
            tint = AppTheme.colors.warning,
            modifier = Modifier.size(14.dp)
        )
        Spacer(Modifier.width(6.dp))
        Text(
            text = text,
            fontSize = 11.sp,
            color = AppTheme.colors.onSurfaceVariant
        )
    }
}
