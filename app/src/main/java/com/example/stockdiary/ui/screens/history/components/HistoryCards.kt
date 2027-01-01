package com.example.stockdiary.ui.screens.history.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.stockdiary.common.MarketClock
import com.example.stockdiary.data.calculator.MonthlyReturn
import com.example.stockdiary.data.calculator.SnapshotStats
import com.example.stockdiary.database.AssetSnapshot
import com.example.stockdiary.ui.theme.AppTheme
import com.example.stockdiary.utils.format
import com.example.stockdiary.utils.formatDateLabel
import com.example.stockdiary.utils.formatMoney
import com.example.stockdiary.ui.theme.profitColor
import com.example.stockdiary.utils.toProfitDisplay
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

private val periodOptions = listOf(
    "1W" to "1周", "1M" to "1月", "3M" to "3月",
    "6M" to "6月", "1Y" to "1年", "ALL" to "全部", "CUSTOM" to "自定义"
)

/**
 * 周期选择器。
 *
 * 必须是普通 @Composable 而非 LazyListScope 扩展：历史页在「当前周期内没有快照」时走空态分支，
 * 选择器若只挂在 LazyColumn 里就会被一起隐藏，导致用户无法切回「全部」——形成死路。
 */
@Composable
fun HistoryPeriodSelector(
    selectedPeriod: String,
    onPeriodSelected: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    // 7 个 chip 按权重等宽铺满整行（3 字的「自定义」略宽），不再用横向滚动：
    // 之前 horizontalScroll 下 Row 拿不到视口宽度约束，chips 只按内容宽度靠左排，
    // 屏宽足够（如 412dp）时整行最右侧会空出一截，看起来像少了一个按钮。
    //
    // HST-06：小屏（<320dp 可用宽）或系统大字体时按可用宽/字体缩放降一档字号与内边距，
    // 并加 Ellipsis 兜底（极端缩放宁可省略号也不切掉半个字）；chip 用 selectable + Role.Tab，
    // 读屏能播报当前选中周期。
    BoxWithConstraints(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 8.dp)
    ) {
        val fontScale = LocalDensity.current.fontScale
        val compact = maxWidth < 320.dp || fontScale > 1.15f
        val fontSize = when {
            !compact -> 13.sp
            fontScale >= 1.4f || maxWidth < 300.dp -> 10.sp
            else -> 11.sp
        }
        val horizontalPadding = if (compact) 1.dp else 2.dp
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(if (compact) 4.dp else 5.dp)
        ) {
            periodOptions.forEach { (key, label) ->
                val isSelected = selectedPeriod == key
                Surface(
                    modifier = Modifier
                        .weight(if (label.length >= 3) 1.35f else 1f)
                        .selectable(
                            selected = isSelected,
                            role = Role.Tab,
                            onClick = { onPeriodSelected(key) }
                        ),
                    shape = RoundedCornerShape(8.dp),
                    color = if (isSelected) AppTheme.colors.primary else AppTheme.colors.surfaceContainerLow,
                    contentColor = if (isSelected) AppTheme.colors.onPrimary else AppTheme.colors.onSurfaceVariant
                ) {
                    Text(
                        text = label, fontSize = fontSize,
                        fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                        textAlign = TextAlign.Center,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = horizontalPadding, vertical = 6.dp)
                    )
                }
            }
        }
    }
}

/**
 * 自定义日期区间条：「开始日期 至 结束日期 确定」。
 *
 * 日期先在本地草稿里改，点「确定」才回调 [onApply]（与常见行情 App 的区间查询一致，
 * 避免每拨一次日期就发一轮 Room 查询）；校验（开始不晚于结束、结束不晚于今天）由
 * ViewModel 统一做，失败走页面 Snackbar。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HistoryCustomRangeBar(
    appliedStart: LocalDate?,
    appliedEnd: LocalDate?,
    onApply: (LocalDate, LocalDate) -> Unit,
    modifier: Modifier = Modifier
) {
    // HST-01：草稿与日期选择器开关用 rememberSaveable（以 epochDay Long 保存，避免依赖
    // LocalDate 的序列化），旋屏/配置变更后未点「确定」的草稿与打开的日期选择器都不丢。
    // 不监听 appliedStart/End 回写草稿：应用成功时草稿本就等于应用值；切走周期再回来时
    // 组件重新进入组合，会按最新 applied 值初始化。
    val today = MarketClock.today()
    var draftStartEpoch by rememberSaveable {
        mutableStateOf((appliedStart ?: today.withDayOfMonth(1)).toEpochDay())
    }
    var draftEndEpoch by rememberSaveable {
        mutableStateOf((appliedEnd ?: today).toEpochDay())
    }
    val draftStart = LocalDate.ofEpochDay(draftStartEpoch)
    val draftEnd = LocalDate.ofEpochDay(draftEndEpoch)
    var showStartPicker by rememberSaveable { mutableStateOf(false) }
    var showEndPicker by rememberSaveable { mutableStateOf(false) }

    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 16.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        RangeDateField(
            date = draftStart,
            label = "开始日期",
            onClick = { showStartPicker = true },
            modifier = Modifier.weight(1f)
        )
        Text("至", fontSize = 13.sp, color = AppTheme.colors.onSurfaceVariant)
        RangeDateField(
            date = draftEnd,
            label = "结束日期",
            onClick = { showEndPicker = true },
            modifier = Modifier.weight(1f)
        )
        Button(
            onClick = { onApply(draftStart, draftEnd) },
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp),
            modifier = Modifier.height(36.dp)
        ) {
            Text("确定", fontSize = 13.sp)
        }
    }

    if (showStartPicker) {
        HistoryDatePickerDialog(
            initialDate = draftStart,
            onConfirm = {
                draftStartEpoch = it.toEpochDay()
                showStartPicker = false
            },
            onDismiss = { showStartPicker = false }
        )
    }
    if (showEndPicker) {
        HistoryDatePickerDialog(
            initialDate = draftEnd,
            onConfirm = {
                draftEndEpoch = it.toEpochDay()
                showEndPicker = false
            },
            onDismiss = { showEndPicker = false }
        )
    }
}

@Composable
private fun RangeDateField(
    date: LocalDate,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        // HST-06：两个日期框读屏要能区分「开始日期/结束日期」
        modifier = modifier
            .clickable(onClick = onClick)
            .semantics { contentDescription = "$label $date" },
        shape = RoundedCornerShape(8.dp),
        color = AppTheme.colors.surfaceContainerLow,
        contentColor = AppTheme.colors.onSurface
    ) {
        Text(
            text = date.toString(),
            fontSize = 13.sp,
            maxLines = 1,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 9.dp)
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun HistoryDatePickerDialog(
    initialDate: LocalDate,
    onConfirm: (LocalDate) -> Unit,
    onDismiss: () -> Unit
) {
    val pickerState = rememberDatePickerState(
        initialSelectedDateMillis = initialDate.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
    )
    DatePickerDialog(
        onDismissRequest = onDismiss,
        confirmButton = {
            TextButton(
                onClick = {
                    // DatePicker 的 selectedDateMillis 是 UTC 零点毫秒；按 UTC 还原日期，
                    // 避免 UTC+8 下被时区挪动一天
                    pickerState.selectedDateMillis
                        ?.let { Instant.ofEpochMilli(it).atZone(ZoneOffset.UTC).toLocalDate() }
                        ?.let(onConfirm)
                }
            ) { Text("确定") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        }
    ) {
        DatePicker(state = pickerState)
    }
}

/**
 * 历史页小节卡片的统一骨架。
 *
 * 原先「资产总览 / 期间增值 / 风险指标 / 月度增值 / 资产分布」5 张卡各抄一遍
 * Card + SurfaceContainerLow + 12.dp 圆角 + 16.dp 内边距，改成一处定义后，
 * 以后调卡片样式只动这里。
 *
 * @param titleGap 标题与内容之间的间距：大数字卡片用 4.dp，图表/指标网格用 12.dp
 * @param spacerBefore 小节之间的 12.dp 留白；列表第一张卡不需要
 */
@Composable
private fun SectionCard(
    title: String,
    titleGap: Dp = 12.dp,
    spacerBefore: Boolean = true,
    content: @Composable ColumnScope.() -> Unit
) {
    if (spacerBefore) {
        Spacer(modifier = Modifier.height(12.dp))
    }
    Card(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
        colors = CardDefaults.cardColors(containerColor = AppTheme.colors.surfaceContainerLow),
        shape = RoundedCornerShape(12.dp)
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(title, fontSize = 12.sp, color = AppTheme.colors.onSurfaceVariant)
            Spacer(modifier = Modifier.height(titleGap))
            content()
        }
    }
}

fun LazyListScope.historyOverviewCard(
    latest: AssetSnapshot
) {
    // 只摆净资产总额。原先这里还挂了「本月新增 / 今年新增」两个指标，与下方
    // 「期间增值」卡片（净资产增加 + 增幅 + 起止日期）语义重复 —— 而且下方那张是
    // 跟着所选周期（1周/1月/3月…）变的，信息更完整，上面这行固定口径反而容易让人
    // 以为是两个不同的数。按需求去掉，增值一律看下方的「期间增值」。
    item {
        SectionCard(title = "资产总览", titleGap = 4.dp, spacerBefore = false) {
            Text(
                text = "¥${latest.netAssets.format(2)}",
                fontSize = 28.sp, fontWeight = FontWeight.Bold, color = AppTheme.colors.onSurface
            )
        }
    }
}

fun LazyListScope.historyTrendChart(
    snapshots: List<AssetSnapshot>,
    selectedPeriod: String,
    height: Dp
) {
    item {
        Spacer(modifier = Modifier.height(12.dp))
        // 周期切换直接静态重建一次；Crossfade 会在动画每帧同时维护两棵重图表树，造成卡顿。
        key(selectedPeriod) {
            AssetTrendChart(
                snapshots = snapshots,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(height)
                    .padding(horizontal = 16.dp)
            )
        }
    }
}

fun LazyListScope.historyPeriodReturnCard(
    earliest: AssetSnapshot,
    latest: AssetSnapshot,
    snapshotCount: Int
) {
    // 只有一份快照时没有「期间」可言：显示 ¥0.00 / +0.00% 会被读成「这段时间没涨」，
    // 与「数据不足」的真实情况矛盾，统一显示「—」
    val hasPeriod = snapshotCount >= 2
    val periodChange = latest.netAssets - earliest.netAssets
    // 基期净资产 ≤ 0（期间从「一无所有」或脏数据开始）时增幅数学上无定义：
    // 显示 "+0.00%" 会误导——看着像零增长，实际可能是一整段新增。与本月/今年
    // 新增的「—」口径保持一致
    val periodYield = if (hasPeriod && earliest.netAssets > 0) {
        (periodChange / earliest.netAssets) * 100
    } else {
        null
    }

    item {
        // LazyListScope 构建期只登记 item；日期格式化在真正组合该 item 时执行并缓存。
        val periodLabel = remember(earliest.date, latest.date) {
            val firstLabel = earliest.date.formatDateLabel()
            val lastLabel = latest.date.formatDateLabel()
            if (firstLabel == lastLabel) firstLabel else "$firstLabel ~ $lastLabel"
        }
        SectionCard(title = "期间增值", titleGap = 4.dp) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.Bottom
            ) {
                Column {
                    Text(
                        text = if (hasPeriod) periodChange.toProfitDisplay("¥") else "—",
                        fontSize = 24.sp, fontWeight = FontWeight.Bold,
                        color = if (hasPeriod) periodChange.profitColor() else AppTheme.colors.onSurfaceVariant
                    )
                    Text("净资产增加", fontSize = 11.sp, color = AppTheme.colors.onSurfaceVariant)
                }
                Column(horizontalAlignment = Alignment.End) {
                    Text(
                        text = periodYield?.let { "${if (it >= 0) "+" else ""}${it.format(2)}%" } ?: "—",
                        fontSize = 24.sp, fontWeight = FontWeight.Bold,
                        color = periodYield?.profitColor() ?: AppTheme.colors.onSurfaceVariant
                    )
                    Text("增幅", fontSize = 11.sp, color = AppTheme.colors.onSurfaceVariant)
                }
            }
            Spacer(modifier = Modifier.height(4.dp))
            // 起止区间已由 periodLabel 给出（11-01 ~ 11-15）；不再单列「截至」行
            Text(periodLabel, fontSize = 11.sp, color = AppTheme.colors.onSurfaceVariant)
        }
    }
}

fun LazyListScope.historyRiskCard(stats: SnapshotStats?) {
    item {
        SectionCard(title = "风险指标") {
            val s = stats
            if (s == null) {
                // 快照不足（少于 2 份）时 SnapshotAnalyzer 返回 null。与其整块卡片消失让用户
                // 误以为「没这个功能」，不如保留卡片、指标统一显示「—」并点明原因——
                // 否则用户会以为数据丢了或 App 出 bug。
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(
                        text = "—",
                        fontSize = 28.sp,
                        fontWeight = FontWeight.Bold,
                        color = AppTheme.colors.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "至少需要 2 份历史快照才能计算风险指标",
                        fontSize = 12.sp,
                        color = AppTheme.colors.onSurfaceVariant
                    )
                }
                return@SectionCard
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceEvenly
            ) {
                // 最大回撤是「下跌」的度量，按国内惯例绿=跌，用 profitGreen 语义正确，勿改
                RiskMetric(Modifier.weight(1f), "最大回撤", "${s.maxDrawdown.format(2)}%", AppTheme.colors.profitGreen)
                RiskMetric(
                    Modifier.weight(1f),
                    "年化波动率",
                    s.volatility?.let { "${it.format(2)}%" } ?: "—",
                    AppTheme.colors.onSurface
                )
                // 首期净资产 ≤0 时增长率为 null，显示「—」：0.00% 会被读成零增长，
                // 与旁边的正日均增值额自相矛盾（与期间增值卡同一处理）
                RiskMetric(
                    Modifier.weight(1f),
                    "日均复合增长",
                    s.avgDailyReturnPercent?.let { "${it.format(2)}%" } ?: "—",
                    s.avgDailyReturnPercent?.profitColor() ?: AppTheme.colors.onSurfaceVariant
                )
            }
            Spacer(modifier = Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceEvenly
            ) {
                RiskMetric(Modifier.weight(1f), "日均增值额", s.avgDailyReturnAmount.toProfitDisplay("¥"), s.avgDailyReturnAmount.profitColor())
                RiskMetric(Modifier.weight(1f), "最高净资产", s.maxValue.formatMoney(), AppTheme.colors.onSurface)
                RiskMetric(Modifier.weight(1f), "最低净资产", s.minValue.formatMoney(), AppTheme.colors.onSurface)
            }
            Spacer(modifier = Modifier.height(8.dp))
            // 快照有缺口时，日均/年化指标的分母是覆盖天数而非快照份数；
            // 这行小字让缺口自己说话，用户能判断数字可不可信
            Text(
                text = "覆盖 ${s.coveredDays} 天 · ${s.totalSnapshots} 份快照",
                style = MaterialTheme.typography.labelSmall,
                color = AppTheme.colors.onSurfaceVariant
            )
        }
    }
}

fun LazyListScope.historyMonthlyReturnChart(monthlyReturns: List<MonthlyReturn>) {
    item {
        SectionCard(title = "月度增值") {
            if (monthlyReturns.isEmpty()) {
                // 不足两个月不是「没有这个功能」：保留卡片并说明还差多少数据，
                // 否则用户会以为月度收益丢了。与风险卡的「数据不足」处理一致。
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(
                        text = "—",
                        fontSize = 28.sp,
                        fontWeight = FontWeight.Bold,
                        color = AppTheme.colors.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "数据不足，需至少两个月",
                        fontSize = 12.sp,
                        color = AppTheme.colors.onSurfaceVariant
                    )
                }
            } else {
                MonthlyReturnChart(
                    monthlyReturns = monthlyReturns,
                    modifier = Modifier.fillMaxWidth().height(160.dp)
                )
            }
        }
    }
}

fun LazyListScope.historyAssetDistribution(latest: AssetSnapshot) {
    if (latest.totalAssets <= 0) return
    val totalForShare = if (latest.totalAssets > 0) latest.totalAssets else 1.0
    item {
        SectionCard(title = "资产分布") {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                AssetDonutChart(
                    latest = latest,
                    modifier = Modifier.size(120.dp)
                )
                Spacer(modifier = Modifier.width(20.dp))
                Column(modifier = Modifier.weight(1f)) {
                    if (latest.stockValue > 0) {
                        DistributionLegend("股票", latest.stockValue, latest.stockValue / totalForShare * 100, AppTheme.colors.lossRed)
                    }
                    if (latest.fundValue > 0) {
                        DistributionLegend("基金", latest.fundValue, latest.fundValue / totalForShare * 100, AppTheme.colors.accentOrange)
                    }
                    if (latest.cryptoValue > 0) {
                        DistributionLegend("加密货币", latest.cryptoValue, latest.cryptoValue / totalForShare * 100, AppTheme.colors.accentBlue)
                    }
                    if (latest.bankDepositValue > 0) {
                        DistributionLegend("银行存款", latest.bankDepositValue, latest.bankDepositValue / totalForShare * 100, AppTheme.colors.primaryGreen)
                    }
                }
            }
        }
    }
}
