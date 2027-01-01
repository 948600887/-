package com.example.stockdiary.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.stockdiary.data.dividend.DividendProgressCalculator
import com.example.stockdiary.data.dividend.ESTIMATED_BY_CURRENT_HOLDINGS
import com.example.stockdiary.data.dividend.titleWithEstimateDisclosure
import com.example.stockdiary.ui.theme.AppTheme
import com.example.stockdiary.utils.format
import com.example.stockdiary.common.MarketClock

/**
 * 收息进度卡片底部状态文案（纯函数，供单测）。
 *
 * 三种状态按 **0.005 元**（金额展示两位小数的四舍五入阈值）分界：
 * - 还差 > 0.005：显示完成百分比与剩余金额；
 * - 已收 − 预计 > 0.005：真超额，才提示「请检查分红数据」；
 * - 其余（含已收比预计少不到半分、或完全相等）：显示「今年预计已全部到账」。
 *
 * 旧实现把「未还差半分」一律当成超额：已收 3882.577 / 预计 3882.580 时会显示
 * 「超额 ¥-0.00（请检查分红数据）」——负零与误报警同时出现；已验证齐的 500/500 也会
 * 显示「超额 ¥0.00（请检查分红数据）」。自然年口径下已收本就不超过预计，只有真超额
 * 才该打「请检查分红数据」。
 */
internal fun dividendProgressFooterText(progress: DividendProgressCalculator.Progress): String {
    val excess = progress.yearReceived - progress.yearProjected
    return when {
        progress.remaining > 0.005 ->
            "已完成 ${(progress.ratio * 100).format(1)}%，还剩 ¥${progress.remaining.format(2)}"
        excess > 0.005 ->
            "今年预计已全部到账，超额 ¥${excess.format(2)}（请检查分红数据）"
        else ->
            "今年预计已全部到账"
    }
}

/**
 * 今年收息进度：已收 / 今年预计。
 *
 * 这是同类股息 App 的头号卖点 —— 用户打开 App 第一个想知道的就是
 * 「今年已经到手多少、今年大概能有多少」。进度条给出「还差多少」的直观感受。
 * 分子（今年已收，按除息日累计，另含货基按日估算与存款按已过天数计提）与
 * 分母（今年预计，按除息日宣告/自然年口径）同为自然年口径，
 * 不会出现「永远填不满」或「已收大于预计」的错位。
 */
@Composable
fun DividendProgressCard(
    progress: DividendProgressCalculator.Progress,
    modifier: Modifier = Modifier
) {
    Card(
        modifier = modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = AppTheme.colors.surfaceContainer)
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(titleWithEstimateDisclosure("今年收息进度"), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                if (progress.receivedCount > 0) {
                    Text(
                        "已除息 ${progress.receivedCount} 笔",
                        style = MaterialTheme.typography.labelSmall,
                        color = AppTheme.colors.onSurfaceVariant
                    )
                }
            }
            Spacer(modifier = Modifier.height(12.dp))

            if (!progress.hasData) {
                Text(
                    "暂无分红数据，导入持仓并同步分红后可看到今年的收息进度",
                    style = MaterialTheme.typography.bodySmall,
                    color = AppTheme.colors.onSurfaceVariant
                )
                return@Column
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.Bottom
            ) {
                Column {
                    // 口径按除息日统计（PROJECT_MEMORY 已拍板），不写成「已收」以免被理解成钱已到账。
                    Text("今年已除息", style = MaterialTheme.typography.labelSmall, color = AppTheme.colors.onSurfaceVariant)
                    Text(
                        "¥${progress.yearReceived.format(2)}",
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold,
                        color = AppTheme.colors.primary
                    )
                }
                Column(horizontalAlignment = Alignment.End) {
                    Text("今年预计", style = MaterialTheme.typography.labelSmall, color = AppTheme.colors.onSurfaceVariant)
                    Text(
                        "¥${progress.yearProjected.format(2)}",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Medium,
                        color = AppTheme.colors.onSurface
                    )
                }
            }

            Spacer(modifier = Modifier.height(10.dp))
            if (progress.yearProjected > 0) {
                LinearProgressIndicator(
                    progress = { progress.ratio.toFloat() },
                    modifier = Modifier.fillMaxWidth().height(8.dp),
                    color = AppTheme.colors.primary,
                    trackColor = AppTheme.colors.outline.copy(alpha = 0.25f)
                )
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    dividendProgressFooterText(progress),
                    style = MaterialTheme.typography.bodySmall,
                    color = AppTheme.colors.onSurfaceVariant
                )
            } else {
                Text(
                    "预计数据暂缺，已收金额按实际到账记录统计；今年已宣告的分红按宣告金额计入预计，尚未宣告的按近 12 个月预估",
                    style = MaterialTheme.typography.bodySmall,
                    color = AppTheme.colors.onSurfaceVariant
                )
            }
        }
    }
}

/**
 * 下一笔分红倒计时。
 * 把分红说成「下一笔什么时候到」比年化数字更有体感。
 */
@Composable
fun NextPayoutCard(
    next: DividendProgressCalculator.NextPayout,
    modifier: Modifier = Modifier
) {
    Card(
        modifier = modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = AppTheme.colors.surfaceContainer)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(16.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("下一笔分红", style = MaterialTheme.typography.labelSmall, color = AppTheme.colors.onSurfaceVariant)
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    next.assetName,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1
                )
                Text(
                    "${next.displayDate}${if (next.isEstimated) "（按历史同期推算）" else ""}",
                    style = MaterialTheme.typography.bodySmall,
                    color = AppTheme.colors.onSurfaceVariant
                )
                // 收息进度一律按除息日：NextPayout.payDate 恒为 null（见 DividendProgressCalculator），
                // 这里不再按到账日分叉——口径统一到除息日，避免「钱还没到却显示成到账日」的误导。
                Text(
                    "除息日",
                    style = MaterialTheme.typography.labelSmall,
                    color = AppTheme.colors.onSurfaceVariant
                )
            }
            Column(horizontalAlignment = Alignment.End) {
                // 0 天读着别扭：当天除息时大字显示「今日」、标签显示「除息」，连读「今日除息」
                Text(
                    if (next.daysUntil == 0) "今日" else "${next.daysUntil}",
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Bold,
                    color = AppTheme.colors.primary
                )
                Text(
                    if (next.daysUntil == 0) "除息" else "天后除息",
                    style = MaterialTheme.typography.labelSmall,
                    color = AppTheme.colors.onSurfaceVariant
                )
                if (next.amount > 0) {
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        "约 ¥${next.amount.format(2)}",
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.Medium,
                        color = AppTheme.colors.onSurface
                    )
                }
            }
        }
    }
}

/**
 * 12 个月现金流柱图：看出一年里钱从哪几个月进来。
 * 深色 = 已到账，浅色 = 已排定未到账。没有记录的月份就是空着，不编造。
 */
@Composable
fun MonthlyCashFlowCard(
    progress: DividendProgressCalculator.Progress,
    modifier: Modifier = Modifier
) {
    // 选中的月份：默认当前月，点柱子可切换，用于下方明细行与柱图高亮。
    // 用 mutableIntStateOf 而非 mutableStateOf<Int>：后者每次读写都要装箱拆箱，
    // 点柱子时这块会连着下方明细一起重组， Int 态能省掉这笔无效分配（lint: AutoboxingStateCreation）。
    // R-05：默认月份按北京时间（与 progress.monthly 的年度口径一致），不用设备时区
    var selectedMonth by remember { mutableIntStateOf(MarketClock.today().monthValue) }

    Card(
        modifier = modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = AppTheme.colors.surfaceContainer)
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text("全年收息节奏", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
            Spacer(modifier = Modifier.height(4.dp))
            // 2027-01-01：月柱不再只画已宣告记录——未宣告的标的按近 12 个月同期月份预估、
            // 存款与货基按日计提也拆进各月，12 个月合计与「今年预计」对账；文案要跟上口径，
            // 否则用户会以为「已收/已到账」全是真金白银。
            Text(
                "$ESTIMATED_BY_CURRENT_HOLDINGS；已宣告的按除息日计入，未宣告的按近 12 个月同期月份预估，存款与货基按日计提；12 个月合计 = 今年预计",
                style = MaterialTheme.typography.labelSmall,
                color = AppTheme.colors.onSurfaceVariant
            )
            Spacer(modifier = Modifier.height(8.dp))

            // 选中月份的明细：醒目地展示「本月收了多少」
            val monthData = progress.monthly.firstOrNull { it.month == selectedMonth }
            if (monthData == null || (monthData.received <= 0 && monthData.scheduled <= 0)) {
                Text(
                    "${selectedMonth}月 暂无派息",
                    style = MaterialTheme.typography.titleSmall,
                    color = AppTheme.colors.onSurfaceVariant
                )
            } else {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "${selectedMonth}月",
                        style = MaterialTheme.typography.titleSmall,
                        color = AppTheme.colors.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        buildString {
                            append("已除息 ¥${monthData.received.format(2)}")
                            if (monthData.scheduled > 0) append(" · 待收 ¥${monthData.scheduled.format(2)}")
                        },
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = AppTheme.colors.onSurface
                    )
                }
            }

            Spacer(modifier = Modifier.height(12.dp))

            MonthlyCashFlowChart(
                monthly = progress.monthly,
                selectedMonth = selectedMonth,
                onMonthSelected = { selectedMonth = it },
                modifier = Modifier.fillMaxWidth().height(130.dp)
            )

            Spacer(modifier = Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                LegendItem(color = AppTheme.colors.primary, label = "已除息")
                LegendItem(color = AppTheme.colors.primary.copy(alpha = 0.35f), label = "待收（含预估）")
            }
        }
    }
}

/**
 * 柱子之间的间隙。
 *
 * **柱子（Canvas）和下方月份标签（Row）必须共用同一个值**，并且用同一套布局算法：
 * 每格宽度 =（总宽 − 间隙×11）÷ 12，文字在格内居中。
 * 之前标签用 `Arrangement.SpaceBetween`，它是「按文字实际宽度均分剩余空间」——
 * 而 "1"~"9" 与 "10"~"12" 字宽不同，格心就不等距，和柱子的等距格心对不上，
 * 看起来就是「柱子和月份没对齐」。
 */
private val CHART_BAR_GAP = 4.dp

@Composable
private fun LegendItem(color: Color, label: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Canvas(modifier = Modifier.width(10.dp).height(10.dp)) {
            drawRect(color = color, size = Size(size.width, size.height))
        }
        Spacer(modifier = Modifier.width(6.dp))
        Text(label, fontSize = 11.sp, color = AppTheme.colors.onSurfaceVariant)
    }
}

@Composable
private fun MonthlyCashFlowChart(
    monthly: List<DividendProgressCalculator.MonthCash>,
    selectedMonth: Int,
    onMonthSelected: (Int) -> Unit,
    modifier: Modifier = Modifier
) {
    val maxValue = monthly.maxOf { it.received + it.scheduled }

    // 设计规范 4.4：进入 Canvas/DrawScope 的颜色必须在 @Composable 组体内读出并捕获为局部 val
    val colors = AppTheme.colors
    val barScheduled = colors.primary.copy(alpha = 0.35f)
    val barReceived = colors.primary
    val selectionStroke = colors.onSurface

    Box(modifier = modifier) {
        if (maxValue <= 0) {
            Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                Text("今年还没有派息记录", fontSize = 12.sp, color = AppTheme.colors.onSurfaceVariant)
            }
            return@Box
        }

        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(96.dp)
                .pointerInput(monthly) {
                    detectTapGestures { tapOffset ->
                        val count = monthly.size
                        if (count > 0) {
                            // 与柱子分格算法一致：每格宽度 = 总宽 ÷ 数量
                            val cellWidth = size.width / count
                            val index = (tapOffset.x / cellWidth).toInt().coerceIn(0, count - 1)
                            onMonthSelected(monthly[index].month)
                        }
                    }
                }
        ) {
            val count = monthly.size
            // 与下方月份标签共用同一个间隙值、同一套分格算法，否则两者会错位
            val gap = CHART_BAR_GAP.toPx()
            val barWidth = (size.width - gap * (count - 1)) / count
            // 顶部留一点余量，柱子顶到边会显得挤
            val usableHeight = size.height - 14.dp.toPx()
            val scale = if (maxValue > 0) (usableHeight / maxValue.toFloat()) else 0f

            monthly.forEachIndexed { index, month ->
                val left = index * (barWidth + gap)
                val total = month.received + month.scheduled
                if (total <= 0) return@forEachIndexed

                val totalHeight = (total * scale).toFloat()
                val receivedHeight = (month.received * scale).toFloat()

                // 已排定未到账：整根浅色
                drawRect(
                    color = barScheduled,
                    topLeft = Offset(left, size.height - totalHeight),
                    size = Size(barWidth, totalHeight)
                )
                // 已到账：底部深色覆盖
                if (receivedHeight > 0) {
                    drawRect(
                        color = barReceived,
                        topLeft = Offset(left, size.height - receivedHeight),
                        size = Size(barWidth, receivedHeight)
                    )
                }
                // 选中月份：在整根柱外画一圈描边，与「当月加粗」区分，且暗色模式也清晰
                if (month.month == selectedMonth) {
                    drawRect(
                        color = selectionStroke,
                        topLeft = Offset(left, size.height - totalHeight),
                        size = Size(barWidth, totalHeight),
                        style = Stroke(width = 2.dp.toPx())
                    )
                }
            }
        }

        // 每格 weight(1f) + 固定 4.dp 间隙 = 与柱子完全相同的分格：
        // 格宽 (总宽 − 间隙×11) ÷ 12，文字在格内居中，格心与柱子中心重合。
        Row(
            modifier = Modifier.fillMaxWidth().align(Alignment.BottomCenter)
        ) {
            monthly.forEachIndexed { index, month ->
                if (index > 0) Spacer(modifier = Modifier.width(CHART_BAR_GAP))
                Box(
                    modifier = Modifier.weight(1f),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "${month.month}",
                        fontSize = 10.sp,
                        color = if (month.month == selectedMonth) AppTheme.colors.primary else AppTheme.colors.onSurfaceVariant,
                        fontWeight = if (month.month == selectedMonth) FontWeight.Bold else FontWeight.Normal
                    )
                }
            }
        }
    }
}
