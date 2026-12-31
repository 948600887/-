package com.example.stockdiary.ui.screens.history.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.stockdiary.database.AssetSnapshot
import com.example.stockdiary.ui.theme.AppTheme
import com.example.stockdiary.utils.format
import com.example.stockdiary.utils.formatDateLabel
import com.example.stockdiary.utils.formatYAxisLabel
import com.example.stockdiary.ui.theme.profitColor
import com.example.stockdiary.utils.toLocalDate
import com.example.stockdiary.utils.toProfitDisplay
import java.time.temporal.ChronoUnit
import kotlin.math.abs
import kotlin.math.ceil

/**
 * 折线图绘图区内边距（px）。手势映射与绘制必须共用，否则点按位置和画出来的点对不上。
 * 左侧 88px：Y 轴标签在数据范围极窄时会退到原值显示（最长 7 位数字约 84px），
 * 按最宽情况留，避免标签压到绘图区
 */
private const val TREND_PADDING_LEFT = 88f
private const val TREND_PADDING_RIGHT = 20f
private const val TREND_PADDING_TOP = 20f
private const val TREND_PADDING_BOTTOM = 64f
/** X 轴日期标签之间的最小间距（px），放不下就省略中间标签 */
private const val TREND_LABEL_GAP = 8f
/**
 * X 轴日期标签之间的额外留白（px，除标签自身宽度外）。
 * 只参与「最多能放几个」的容量估算；实际数量按同花顺式自然步长选，不会排满。
 */
private const val TREND_LABEL_SPACING = 16f
/** X 轴标签预算上限：同花顺的资产曲线通常只画 3～5 个刻度 */
internal const val MAX_X_LABELS = 5
/** 自然步长选档时希望落到的刻度数（同花顺最常见 4 个） */
private const val TARGET_X_LABELS = 4
/**
 * X 轴刻度保底下限：同花顺资产曲线无论周期长短都至少画 4 个刻度。
 * 之前 maxTicks 直接等于屏宽容量（窄屏手机绘图区 ~250px 只够 2~3 个），
 * 导致跨度 >7 天的周期退化成 2 个刻度；这里给保底下限，重叠兜底的
 * filterWithOverlapGuard 仍会在物理真的放不下时砍到不叠字为止。
 */
private const val MIN_X_LABELS = 4

/**
 * 按时间戳等距排布折线点的 x 坐标。
 *
 * 为什么不能按下标等距：快照有缺口时（fillMissingSnapshots 只补今天一条，不逐日回填），
 * 缺 20 天和连续 20 天按下标画出来一样宽，用户会误以为期间一直有数据。
 * 这里把 [最早时刻, 最晚时刻] 线性映射到 [left, left + width]。
 *
 * 所有快照同一时刻（同一天多份）时时间跨度为 0，退化为按下标等距，避免除零。
 */
internal fun trendXPositions(timestamps: List<Long>, left: Float, width: Float): List<Float> {
    if (timestamps.isEmpty()) return emptyList()
    if (timestamps.size == 1) return listOf(left)
    val minTs = timestamps.min()
    val maxTs = timestamps.max()
    val span = (maxTs - minTs).toFloat()
    if (span <= 0f) {
        return List(timestamps.size) { index -> left + width * index / (timestamps.size - 1) }
    }
    return timestamps.map { ts -> left + width * ((ts - minTs).toFloat() / span) }
}

/**
 * 给定 x 坐标返回最近的数据点下标；[positions] 为空时返回 -1（调用方需判）。
 * 两个点距离相等时取下标较小者（先到先得）。
 */
internal fun nearestPointIndex(x: Float, positions: List<Float>): Int {
    if (positions.isEmpty()) return -1
    var bestIndex = 0
    var bestDistance = abs(x - positions[0])
    for (index in 1 until positions.size) {
        val distance = abs(x - positions[index])
        if (distance < bestDistance) {
            bestDistance = distance
            bestIndex = index
        }
    }
    return bestIndex
}

/**
 * 拖动选点：把拖动起点 x 与从起点累计的位移换算成最近数据点下标。
 *
 * `detectHorizontalDragGestures` 的 `dragAmount` 是**相对上一事件**的增量，必须累计后再吸附；
 * 旧实现每帧把单帧增量直接加在当前吸附点坐标上重新取最近点，慢拖时单帧位移不足相邻点间距
 * 一半，下标纹丝不动（只有单帧快滑跨过半格才跳一格）。改用「起点 + 累计位移」即手指绝对位置。
 */
internal fun dragSelectionIndex(
    startX: Float,
    accumulatedDragX: Float,
    positions: List<Float>
): Int = nearestPointIndex(startX + accumulatedDragX, positions)

/**
 * 为 X 轴日期标签挑选该画哪些快照的下标。**同花顺规则：先按跨度选自然日历步长，
 * 再把刻度控制在 3～5 个**——不是「能塞下多少就塞多少」。
 *
 * 三张同花顺截图的共同点：
 * - 本月（26 天）：10-05 / 10-12 / 10-19 / 10-26，周级步长锚定周一；
 * - 近三月（87 天）：08-01 / 09-01 / 10-01，月级步长锚定每月 1 号；
 * - 全部（多年）：01-01 / 07-01 / 01-01 / 07-01，半年级步长锚定 1/1、7/1。
 *
 * 因此这里不是抄固定刻度数，而是：
 * 1. 候选步长按「日 → 周 → 月 → 季 → 半年 → 年」排列，取刻度数最接近
 *    [TARGET_X_LABELS]、且不超过屏宽容量的那一档；
 * 2. 日/周档以最后一个快照为锚点（周档对齐周一），月及以上锚定自然日历边界；
 * 3. 刻度只映射到真实存在的快照日期上，缺口不会被凭空补一个日期；
 * 4. 最后按**标签实际绘制矩形**做像素级防重叠（首标签左对齐、末标签右对齐），
 *    中间放不下就跳过，绝不叠字。
 */
internal fun trendXLabelIndices(
    dates: List<java.time.LocalDate?>,
    positions: List<Float>,
    labelWidths: List<Float>,
    minGap: Float
): List<Int> {
    if (positions.isEmpty()) return emptyList()
    if (positions.size == 1) return listOf(0)
    val n = positions.size

    val widest = labelWidths.maxOrNull() ?: 0f
    val availableWidth = (positions.last() - positions.first()).coerceAtLeast(0f)
    // 屏宽只决定「最多能放几个」；刻度数仍按自然步长选，宽屏不会因此排满。
    // maxTicks 给保底下限 MIN_X_LABELS（4）：窄屏手机绘图区 ~250px 容量算出来只有
    // 2~3，若直接用它当上限，跨度 >7 天的周期会被 selectTrendTickDates 逼到 dayStep=7
    // 只出 2 个刻度；保底 4 才能让同花顺「4~5 个」规则在所有周期都落地。
    // 数据点不足 4 个时直接全画（n 个），不强行补到 4。
    val capacity = ((availableWidth + minGap) / (widest + TREND_LABEL_SPACING)).toInt()
    val maxTicks = if (n < MIN_X_LABELS) n else capacity.coerceIn(MIN_X_LABELS, MAX_X_LABELS)

    val first = dates.firstOrNull { it != null }
    val last = dates.lastOrNull { it != null }
    if (first == null || last == null) {
        // 日期全是脏数据：退化成等距稀疏，保住「有刻度、不叠字」
        return thinEvenly(n, maxTicks)
    }

    val ticks = selectTrendTickDates(first, last, maxTicks)
    val kept = sortedSetOf<Int>()
    var cursor = 0
    for (tick in ticks) {
        // 每个 tick 取「日期不早于它的第一个快照」；tick 递增，cursor 单调前进即可
        while (cursor < n && dates[cursor]?.isBefore(tick) == true) cursor++
        if (cursor < n) kept.add(cursor)
    }
    if (kept.isEmpty()) return thinEvenly(n, maxTicks)
    val natural = kept.sorted().filterWithOverlapGuard(positions, labelWidths, minGap)
    // 重叠保护在「窄屏 + 宽标签」下可能把自然刻度砍到 < MIN_X_LABELS（用户真机看到「只 2 个」）。
    // 同花顺资产曲线「4~5 个刻度」优先于绝对不叠字：保底回退到自然档已产出的等距 tick 映射
    // （keep 来自 selectTrendTickDates，本身是等日期步长），绝不按 index 抽稀（那会前疏后密）。
    // 常规设备 natural 已 >=4，走前面分支不影响。
    if (natural.size >= MIN_X_LABELS) return natural
    if (kept.size >= MIN_X_LABELS) return kept.sorted()
    return thinEvenly(n, maxTicks)
}

/**
 * 月/季/半年/年档锚定的自然日历边界。日/周档改由 [selectTrendTickDates] 按理想步长
 * 正向等距生成（首端对齐），不再依赖固定步长投票表，保证刻度均匀、不出现「前疏后密」。
 */
private enum class TrendMonthAnchor { MONTH_START, QUARTER_START, HALF_YEAR_START, YEAR_START }

/**
 * 选出刻度数最接近 [TARGET_X_LABELS]、且不超过 [maxTicks] 的等距刻度序列。
 * - 跨度较长（> ~2 个月）走月/季/半年/年自然档（每月 1 号、1/1、7/1 这类等距节点）；
 * - 短数据走日/周档：按理想步长从首日起**正向等距**生成（首端对齐，末节点常不=今天）。
 *
 * 关键点：刻度必须**等距**。旧实现锚定「最后一天」倒推、再在末尾把「今天」硬塞进去，
 * 导致末段间隔忽然变短（用户看到「前疏后密」）。正向等距生成从根上规避这个问题，
 * 与同花顺「横轴标签等距、3~5 个」的观感一致。
 */
private fun selectTrendTickDates(
    first: java.time.LocalDate,
    last: java.time.LocalDate,
    maxTicks: Int
): List<java.time.LocalDate> {
    val target = minOf(TARGET_X_LABELS, maxTicks)
    val spanDays = java.time.temporal.ChronoUnit.DAYS.between(first, last).toInt()
    if (spanDays <= 0) return listOf(first)

    // 长数据：月/季/半年/年自然档，本身等距（每月 1 号、每半年 1/1·7/1）
    if (spanDays >= 60) {
        val monthCandidates = listOf(
            generateMonthTicks(first, last, 1, TrendMonthAnchor.MONTH_START),
            generateMonthTicks(first, last, 2, TrendMonthAnchor.MONTH_START),
            generateMonthTicks(first, last, 3, TrendMonthAnchor.QUARTER_START),
            generateMonthTicks(first, last, 6, TrendMonthAnchor.HALF_YEAR_START),
            generateMonthTicks(first, last, 12, TrendMonthAnchor.YEAR_START)
        ).filter { it.size in 2..maxTicks }
        if (monthCandidates.isNotEmpty()) {
            return monthCandidates.minByOrNull { abs(it.size - target) } ?: monthCandidates.first()
        }
    }

    // 短数据：理想步长使刻度数接近 target，在附近 ±2 内选「size 正好落进预算」的最密档，
    // 保证等距（首端起正向生成，不在末尾硬塞今天，避免前疏后密）。
    val idealStep = kotlin.math.round(spanDays.toDouble() / (target - 1)).toLong().coerceAtLeast(1L)
    val steps = buildList {
        add(idealStep)
        for (delta in 1..2) {
            add(idealStep - delta)
            add(idealStep + delta)
        }
    }.filter { it >= 1L }
    val dayCandidates = steps.mapNotNull { step ->
        val ticks = generateDayTicksForward(first, last, step, alignToWeekStart = step % 7L == 0L)
        if (ticks.size in 2..maxTicks) ticks else null
    }
    if (dayCandidates.isNotEmpty()) {
        return dayCandidates.minByOrNull { abs(it.size - target) } ?: dayCandidates.first()
    }

    // 兜底：直接等距抽稀到 maxTicks（极端稀疏数据）
    return resampleEvenlyByDate(listOf(first, last), maxTicks)
}

/**
 * 把 tick 列表按日期等距缩到 [maxTicks] 个：保留首末、中间按等日步长取点。
 * 用于「自然档产出的 tick 数略超预算」时——抽稀后仍是等日期步长，
 * 不会像按 index 抽稀那样出现「前疏后密」（末段间隔忽然变短）。
 */
private fun resampleEvenlyByDate(
    ticks: List<java.time.LocalDate>,
    maxTicks: Int
): List<java.time.LocalDate> {
    if (ticks.size <= maxTicks) return ticks
    val span = java.time.temporal.ChronoUnit.DAYS.between(ticks.first(), ticks.last())
    val stepDays = kotlin.math.round(span.toDouble() / (maxTicks - 1)).toLong().coerceAtLeast(1L)
    val out = mutableListOf<java.time.LocalDate>()
    var d = ticks.first()
    while (!d.isAfter(ticks.last())) {
        out.add(d)
        d = d.plusDays(stepDays)
    }
    // 收尾：若最后没正好停在末 tick，补上末 tick，保证右端有标签且间隔不过突兀
    if (out.isEmpty() || out.last() != ticks.last()) out.add(ticks.last())
    // 防御：极端情况下仍可能 > maxTicks
    while (out.size > maxTicks) out.removeAt(1)
    return out
}

/** 日/周档从首日起正向等距生成直到超过末日；周档首端对齐到不早于首日的周一 */
private fun generateDayTicksForward(
    first: java.time.LocalDate,
    last: java.time.LocalDate,
    dayStep: Long,
    alignToWeekStart: Boolean
): List<java.time.LocalDate> {
    val start = if (alignToWeekStart) {
        val monday = first.minusDays((first.dayOfWeek.value - 1).toLong())
        if (monday.isBefore(first)) monday.plusDays(7) else monday
    } else first
    val ticks = mutableListOf<java.time.LocalDate>()
    var d = start
    while (!d.isAfter(last)) {
        ticks.add(d)
        d = d.plusDays(dayStep)
    }
    return ticks
}

/** 月及以上档锚定自然日历边界（1 号 / 季初 / 1 月与 7 月 / 1 月 1 日） */
private fun generateMonthTicks(
    first: java.time.LocalDate,
    last: java.time.LocalDate,
    monthStep: Int,
    anchor: TrendMonthAnchor
): List<java.time.LocalDate> {
    val startMonth = when (anchor) {
        TrendMonthAnchor.MONTH_START -> last.monthValue
        TrendMonthAnchor.QUARTER_START -> ((last.monthValue - 1) / 3) * 3 + 1
        TrendMonthAnchor.HALF_YEAR_START -> if (last.monthValue >= 7) 7 else 1
        TrendMonthAnchor.YEAR_START -> 1
    }
    var tick = java.time.LocalDate.of(last.year, startMonth, 1)
    val ticks = mutableListOf<java.time.LocalDate>()
    while (!tick.isBefore(first)) {
        ticks.add(tick)
        tick = tick.minusMonths(monthStep.toLong())
    }
    return ticks.asReversed()
}

/** 日期全脏时的退化稀疏：按预算等距挑，首末保留 */
private fun thinEvenly(count: Int, maxTicks: Int): List<Int> {
    if (count <= 1) return (0 until count).toList()
    val target = minOf(TARGET_X_LABELS, maxTicks).coerceAtLeast(1)
    if (count <= target) return (0 until count).toList()
    if (target == 1) return listOf(count - 1)
    val step = ceil(count / (target - 1).toDouble()).toInt().coerceAtLeast(1)
    return (0 until count).filter { it % step == 0 || it == count - 1 }
}

/**
 * 标签实际绘制矩形的左边（px）。首标签贴绘图区左边缘，末标签贴右边缘，
 * 中间居中。**绘制和防重叠必须共用它**，否则首尾标签会按居中框量出多余的间隙。
 */
internal fun trendXLabelLeft(
    index: Int,
    positions: List<Float>,
    labelWidths: List<Float>
): Float = when (index) {
    0 -> positions[0]
    positions.lastIndex -> positions[positions.lastIndex] - labelWidths[index]
    else -> positions[index] - labelWidths[index] / 2f
}

/**
 * 像素级防重叠兜底：按实际绘制矩形，与上一个已画标签间隔不足 [minGap] 就跳过。
 * 不再无条件保留首末——放不下时宁可少一个标签，也不让两组日期叠在一起。
 */
internal fun List<Int>.filterWithOverlapGuard(
    positions: List<Float>,
    labelWidths: List<Float>,
    minGap: Float
): List<Int> {
    val kept = mutableListOf<Int>()
    var lastEnd = Float.NEGATIVE_INFINITY
    for (index in this) {
        if (index !in positions.indices) continue
        val left = trendXLabelLeft(index, positions, labelWidths)
        val end = left + labelWidths[index]
        if (left - lastEnd >= minGap) {
            kept.add(index)
            lastEnd = end
        }
    }
    return kept
}

/**
 * 快照的「日期时刻」：date 字段当天的纪元日 × 86400000ms（无时区、无 DST、无时刻抖动）。
 *
 * X 轴必须按它排布，不能按创建时刻（timestamp）：用户看到的刻度是**日期**，间距就得与
 * **日期差**成正比。用创建时刻的话，「15 号 23:50 打开 App 建的快照」和「19 号 09:00
 * 建的」之间只隔 3.4 天而不是 4 天——同样差 1 天的两段（如 17→18 与 18→19）会画出
 * 不同宽度，用户直接读成「比例不对」。同一天多份快照已在 ViewModel 按日期去重，
 * 不会塌到同一个 x；日期脏数据退回创建时刻。
 */
internal fun List<AssetSnapshot>.dayTimestamps(): List<Long> =
    map { snapshot ->
        snapshot.date.toLocalDate()?.toEpochDay()?.times(86_400_000L) ?: snapshot.timestamp
    }

private data class TrendLabelCache(
    val texts: List<String>,
    val widths: List<Float>
)

private data class TrendGridLine(
    val y: Float,
    val label: String
)

/** 纵轴网格线的相对规格：relativeY 0 = 绘图区顶部，1 = 底部。 */
internal data class TrendGridSpec(
    val relativeY: Float,
    val label: String
)

/** 折线图纵轴标尺：绘图范围（用于把净值映射到 y）与网格刻度标签。 */
internal data class TrendYAxisSpec(
    val plotMin: Double,
    val plotMax: Double,
    val gridLines: List<TrendGridSpec>
) {
    val range: Double get() = plotMax - plotMin
    val isFlat: Boolean get() = range <= 0.0
}

/**
 * 构造折线图纵轴标尺。
 *
 * 全平序列（窗口内所有快照净资产相同，常见于周末复用上一交易日价或只调了金额没变的日子）
 * 不能像旧实现那样把跨度兜底成 1 元：折线贴底，且网格标签按 `maxValue - index*0.25` 取整
 * 后底刻度比真实值少 1（100 标成 99、189630.50 标成 189629），与资产总览差 1 元，对账时
 * 像图表算错。这里全平时不伪造跨度：绘图范围收成平面值、折线画在中线，只标一条
 * `maxValue.format(2)` 的真实刻度；非全平沿用原有网格口径不动。
 */
internal fun buildTrendYAxis(
    minValue: Double,
    maxValue: Double,
    gridCount: Int = 4
): TrendYAxisSpec {
    val rawRange = maxValue - minValue
    if (!(rawRange > 0.0)) {
        return TrendYAxisSpec(
            plotMin = maxValue,
            plotMax = maxValue,
            gridLines = listOf(TrendGridSpec(relativeY = 0.5f, label = maxValue.format(2)))
        )
    }
    val step = rawRange / gridCount
    return TrendYAxisSpec(
        plotMin = minValue,
        plotMax = maxValue,
        gridLines = (0..gridCount).map { index ->
            TrendGridSpec(
                relativeY = index.toFloat() / gridCount,
                label = (maxValue - index * rawRange / gridCount).formatYAxisLabel(step = step)
            )
        }
    )
}

private data class TrendSegment(
    val path: Path,
    val crossesMissingDays: Boolean
)

private data class TrendChartGeometry(
    val width: Float,
    val paddingTop: Float,
    val paddingBottomY: Float,
    val paddingLeft: Float,
    val paddingRightX: Float,
    val positions: List<Float>,
    val points: List<Offset>,
    val dates: List<java.time.LocalDate?>,
    val gridLines: List<TrendGridLine>,
    val labelY: Float,
    val labelIndices: List<Int>,
    val fillPath: Path?,
    val segments: List<TrendSegment>
)

/**
 * 把只随快照和画布尺寸变化的计算集中到 draw 之外。
 * 拖动选中点时这份几何不会重建，主图层只执行 drawLine/drawPath/drawText。
 */
private fun buildTrendChartGeometry(
    snapshots: List<AssetSnapshot>,
    canvasSize: IntSize,
    labelWidths: List<Float>
): TrendChartGeometry? {
    val width = canvasSize.width.toFloat()
    val height = canvasSize.height.toFloat()
    val chartWidth = width - TREND_PADDING_LEFT - TREND_PADDING_RIGHT
    val chartHeight = height - TREND_PADDING_TOP - TREND_PADDING_BOTTOM
    if (snapshots.isEmpty() || chartWidth <= 0f || chartHeight <= 0f) return null

    val minValue = snapshots.minOf { it.netAssets }
    val maxValue = snapshots.maxOf { it.netAssets }
    val yAxis = buildTrendYAxis(minValue, maxValue)
    val dates = snapshots.map { it.date.toLocalDate() }
    val dayTimestamps = snapshots.mapIndexed { index, snapshot ->
        dates[index]?.toEpochDay()?.times(86_400_000L) ?: snapshot.timestamp
    }
    val positions = trendXPositions(
        timestamps = dayTimestamps,
        left = TREND_PADDING_LEFT,
        width = chartWidth
    )
    val points = snapshots.mapIndexed { index, snapshot ->
        val ratio = if (yAxis.range > 0.0) {
            ((snapshot.netAssets - yAxis.plotMin) / yAxis.range).toFloat()
        } else {
            // 全平序列：折线居中（不贴底），与唯一的真实值刻度重合
            0.5f
        }
        val y = TREND_PADDING_TOP + chartHeight - (ratio * chartHeight)
        Offset(positions[index], y)
    }

    val gridLines = yAxis.gridLines.map { grid ->
        TrendGridLine(
            y = TREND_PADDING_TOP + grid.relativeY * chartHeight,
            label = grid.label
        )
    }
    val labelIndices = trendXLabelIndices(
        dates = dates,
        positions = positions,
        labelWidths = labelWidths,
        minGap = TREND_LABEL_GAP
    )

    val fillPath = if (points.size >= 2) {
        Path().apply {
            moveTo(points.first().x, TREND_PADDING_TOP + chartHeight)
            points.forEach { lineTo(it.x, it.y) }
            lineTo(points.last().x, TREND_PADDING_TOP + chartHeight)
            close()
        }
    } else null
    val segments = if (points.size >= 2) {
        (1 until points.size).map { index ->
            val previousDate = dates[index - 1]
            val currentDate = dates[index]
            val gapDays = if (previousDate != null && currentDate != null) {
                ChronoUnit.DAYS.between(previousDate, currentDate)
            } else 1L
            TrendSegment(
                path = Path().apply {
                    moveTo(points[index - 1].x, points[index - 1].y)
                    lineTo(points[index].x, points[index].y)
                },
                crossesMissingDays = gapDays > 1L
            )
        }
    } else emptyList()

    return TrendChartGeometry(
        width = width,
        paddingTop = TREND_PADDING_TOP,
        paddingBottomY = TREND_PADDING_TOP + chartHeight,
        paddingLeft = TREND_PADDING_LEFT,
        paddingRightX = width - TREND_PADDING_RIGHT,
        positions = positions,
        points = points,
        dates = dates,
        gridLines = gridLines,
        labelY = TREND_PADDING_TOP + chartHeight + 24f,
        labelIndices = labelIndices,
        fillPath = fillPath,
        segments = segments
    )
}

@Composable
fun AssetTrendChart(
    snapshots: List<AssetSnapshot>,
    modifier: Modifier = Modifier
) {
    // 数据列表变化（保存/删除/重存快照、跨天窗口滑动）后选中下标作废：
    // 列表增删会让同一下标漂到另一天，越界则只剩空高亮。按 snapshots 作 key 重置。
    val selectedPointIndex = remember(snapshots) { mutableStateOf<Int?>(null) }
    var canvasSize by remember { mutableStateOf(IntSize.Zero) }

    // 设计规范 4.4：颜色在 @Composable 组体内读出并捕获为局部 val 后再进 draw lambda
    val colors = AppTheme.colors
    val lineColor = colors.primary
    val gridColor = colors.outline.copy(alpha = 0.2f)
    val areaColor = colors.primary.copy(alpha = 0.12f)
    val pointFill = colors.chartPointFill
    val crosshairColor = colors.onSurfaceVariant.copy(alpha = 0.4f)
    val axisText = colors.chartAxisText.toArgb()

    if (snapshots.isEmpty()) return

    // Paint 和日期格式化/测量都不应在 draw 或循环中反复分配；文本只在快照变化时重算。
    val axisPaint = remember(axisText) {
        android.graphics.Paint().apply {
            color = axisText
            textSize = 22f
            isAntiAlias = true
        }
    }
    val labelCache = remember(snapshots) {
        val texts = snapshots.map { it.date.formatDateLabel() }
        TrendLabelCache(texts = texts, widths = texts.map(axisPaint::measureText))
    }
    val geometry = remember(snapshots, canvasSize, labelCache.widths) {
        buildTrendChartGeometry(snapshots, canvasSize, labelCache.widths)
    }
    val areaBrush = remember(areaColor, lineColor, geometry) {
        geometry?.let {
            Brush.verticalGradient(
                colors = listOf(areaColor, lineColor.copy(alpha = 0f)),
                startY = it.paddingTop,
                endY = it.paddingBottomY
            )
        }
    }
    val solidStroke = remember { Stroke(width = 2.5f) }
    val dashedStroke = remember {
        Stroke(width = 2.5f, pathEffect = PathEffect.dashPathEffect(floatArrayOf(14f, 8f), 0f))
    }

    Box(modifier = modifier) {
        // 主图层不读取 selectedPointIndex：拖动时只重绘下面的选中态图层，避免整图重跑。
        Canvas(
            modifier = Modifier
                .fillMaxSize()
                .onSizeChanged { canvasSize = it }
        ) {
            val chart = geometry ?: return@Canvas

            chart.gridLines.forEach { gridLine ->
                drawLine(
                    gridColor,
                    Offset(chart.paddingLeft, gridLine.y),
                    Offset(chart.paddingRightX, gridLine.y),
                    1f
                )
                drawContext.canvas.nativeCanvas.drawText(
                    gridLine.label,
                    2f,
                    gridLine.y + 4f,
                    axisPaint
                )
            }

            // 标签文本、宽度和需要显示的下标均已缓存，draw 期不再整表 format/measure。
            // 左边界与防重叠共用 trendXLabelLeft：首尾贴边、中间居中，量出来的框就是画出来的框。
            chart.labelIndices.forEach { index ->
                drawContext.canvas.nativeCanvas.drawText(
                    labelCache.texts[index],
                    trendXLabelLeft(index, chart.positions, labelCache.widths),
                    chart.labelY,
                    axisPaint
                )
            }

            chart.fillPath?.let { path ->
                areaBrush?.let { brush -> drawPath(path = path, brush = brush) }
            }
            // 日期解析、缺口判断和 Path 构建都在 geometry 中完成；这里仅按实/虚线绘制。
            chart.segments.forEach { segment ->
                drawPath(
                    path = segment.path,
                    color = lineColor,
                    style = if (segment.crossesMissingDays) dashedStroke else solidStroke
                )
            }
        }

        // 选中态独立图层同时承接手势；状态变化不会让主 draw 块依赖失效。
        Canvas(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(geometry?.positions) {
                    detectTapGestures { tapOffset ->
                        val positions = geometry?.positions.orEmpty()
                        if (positions.size < 2) return@detectTapGestures
                        val index = nearestPointIndex(tapOffset.x, positions)
                        if (index >= 0) {
                            selectedPointIndex.value = if (selectedPointIndex.value == index) null else index
                        }
                    }
                }
                .pointerInput(geometry?.positions) {
                    val positions = geometry?.positions.orEmpty()
                    var dragStartX = 0f
                    var accumulatedDragX = 0f
                    detectHorizontalDragGestures(
                        onDragStart = { offset ->
                            dragStartX = offset.x
                            accumulatedDragX = 0f
                        },
                        onDragEnd = { accumulatedDragX = 0f },
                        onDragCancel = { accumulatedDragX = 0f },
                        onHorizontalDrag = { _, dragAmount ->
                            if (positions.size < 2) return@detectHorizontalDragGestures
                            // dragAmount 是每帧增量，先累计到手势起点上再吸附最近点，
                            // 慢拖也能跟手（旧实现把单帧增量加在当前吸附点，基本拖不动）。
                            accumulatedDragX += dragAmount
                            val newIndex = dragSelectionIndex(dragStartX, accumulatedDragX, positions)
                            if (newIndex >= 0) selectedPointIndex.value = newIndex
                        }
                    )
                }
        ) {
            val chart = geometry ?: return@Canvas
            selectedPointIndex.value?.let { index ->
                if (index in chart.points.indices) {
                    val point = chart.points[index]
                    drawLine(
                        crosshairColor,
                        Offset(point.x, chart.paddingTop),
                        Offset(point.x, chart.paddingBottomY),
                        1f
                    )
                    drawLine(
                        crosshairColor,
                        Offset(chart.paddingLeft, point.y),
                        Offset(chart.paddingRightX, point.y),
                        1f
                    )
                    drawCircle(color = pointFill, radius = 6f, center = point)
                    drawCircle(color = lineColor, radius = 6f, center = point, style = Stroke(width = 2f))
                }
            }
        }

        TrendSelectionCard(
            selectedPointIndex = selectedPointIndex,
            snapshots = snapshots,
            geometry = geometry,
            modifier = Modifier
                .fillMaxWidth()
                .align(Alignment.BottomCenter)
                .padding(horizontal = 16.dp)
        )
    }
}

/** 详情卡在自己的重组作用域读取选中状态，避免状态变化连带重组主 Canvas。 */
@Composable
private fun TrendSelectionCard(
    selectedPointIndex: State<Int?>,
    snapshots: List<AssetSnapshot>,
    geometry: TrendChartGeometry?,
    modifier: Modifier = Modifier
) {
    val idx = selectedPointIndex.value
    if (idx == null || idx !in snapshots.indices) return

    val colors = AppTheme.colors
    val snapshot = snapshots[idx]
    // 资产增值口径：与上一期快照比净资产的增量，不再展示基于成本的盈亏
    val previous = if (idx > 0) snapshots[idx - 1] else null
    val delta = previous?.let { snapshot.netAssets - it.netAssets }
    // 时间跨度：复用几何缓存中的日期解析结果，避免每次拖动再次 toLocalDate。
    val spanText = previous?.let { prevSnapshot ->
        val previousDate = geometry?.dates?.getOrNull(idx - 1)
        val currentDate = geometry?.dates?.getOrNull(idx)
        if (previousDate != null && currentDate != null) {
            val days = ChronoUnit.DAYS.between(previousDate, currentDate).toInt()
            if (days > 1) "较 ${prevSnapshot.date} · 共 $days 天" else "较 ${prevSnapshot.date}"
        } else null
    }
    Card(
        modifier = modifier,
        colors = CardDefaults.cardColors(containerColor = colors.surfaceContainerLow.copy(alpha = 0.95f)),
        shape = RoundedCornerShape(10.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(12.dp),
            horizontalArrangement = androidx.compose.foundation.layout.Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column {
                Text(snapshot.date, fontSize = 13.sp, fontWeight = FontWeight.Medium, color = colors.onSurface)
                if (spanText != null) {
                    Text(
                        spanText,
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.onSurfaceVariant
                    )
                }
                // 不要再在这里显示 totalAssets（总资产，含负债）：本页所有卡片
                // （资产总览/期间增值/风险指标）与本图画的都是净资产 netAssets，
                // 混进一个含负债的总资产，数值可能差数倍，用户会以为图本身画错了
            }
            Column(horizontalAlignment = Alignment.End) {
                Text("¥${snapshot.netAssets.format(2)}", fontSize = 14.sp, fontWeight = FontWeight.Bold, color = colors.onSurface)
                Text(
                    delta?.toProfitDisplay("¥") ?: "起始",
                    fontSize = 12.sp, color = delta?.profitColor() ?: colors.onSurface
                )
            }
        }
    }
}
