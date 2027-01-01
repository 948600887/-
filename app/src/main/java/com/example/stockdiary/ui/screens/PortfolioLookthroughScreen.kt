package com.example.stockdiary.ui.screens

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.stockdiary.common.DateFormats
import com.example.stockdiary.data.calculator.IndexWeightReconciler
import com.example.stockdiary.data.calculator.PortfolioLookthroughCalculator
import com.example.stockdiary.network.FundHoldingTtlPolicy
import com.example.stockdiary.ui.theme.AppTheme
import com.example.stockdiary.ui.viewmodels.PortfolioLookthroughViewModel
import com.example.stockdiary.utils.formatMoneyGrouped
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** 金额展示：与持仓页一致的两位小数（大金额带千分位分组）；负数（负债）自然带符号。 */
private fun formatAmount(value: Double): String =
    value.formatMoneyGrouped()

private val FETCH_TIME_FORMATTER: DateTimeFormatter =
    DateFormats.ofPattern(DateFormats.MONTH_DAY_TIME)

/** 抓取时刻展示；时间戳异常时给 `—`，不让格式化异常崩页面。 */
private fun formatFetchTime(epochMillis: Long): String = try {
    Instant.ofEpochMilli(epochMillis)
        .atZone(ZoneId.systemDefault())
        .format(FETCH_TIME_FORMATTER)
} catch (e: Exception) {
    "—"
}

/**
 * 基金前十大持仓穿透页（独立页，从持仓页顶栏进入）。
 *
 * 只读派生视图：不改资产、不回写快照、不改总资产口径。
 * 顶部卡把「覆盖率 + 报告期 + 未穿透市值 + 免责声明」一次说清，
 * 主体按标的敞口降序；点开一行看来源基金明细与自持金额。
 *
 * 主列表约 600 行（110 只基金的个股敞口 + IVV 503 只代理成分按金额降序混排），
 * 所以顶部有搜索框（按代码 / 名称即时过滤）、右侧有可拖动的快速滚动条。
 * 两者都**只改可见行与滚动位置**：排序、来源标注、代理与实盘的合并、覆盖率与四项对账一律不动。
 */
/**
 * 增量补抓进度行。
 *
 * 只在这里收集与补抓进度分离的 [PortfolioLookthroughViewModel.progress]，
 * 抓取过程中每只基金完成只重组这一行；整页 UiState 只在首屏 / 收尾发布时变化。
 */
@Composable
private fun LookthroughProgressLine(
    viewModel: PortfolioLookthroughViewModel,
    backgroundFetching: Boolean
) {
    val progress by viewModel.progress.collectAsStateWithLifecycle()
    progress?.let { current ->
        // 「档案无数据」单列：它们没有明细，不能混进「已补」把数做高（2026-12-21）。
        val noDataSuffix = if (current.noData > 0) {
            "，其中 ${current.noData} 只档案无数据"
        } else {
            ""
        }
        val suffix = if (current.pending > 0) {
            "，剩余 ${current.pending} 只稍后继续（点刷新可接着补）"
        } else {
            ""
        }
        // 顶栏 loading 只覆盖首屏缓存读取；后台补抓期间用这行明确告诉用户还在补。
        val backgroundPrefix = if (backgroundFetching) "后台补抓中 · " else ""
        // 强刷时缓存快照仍在「已补 N/N」里，必须单列本轮 k/15，否则进度看起来冻住。
        val forcePrefix = if (current.forceTotal > 0) {
            "本轮强刷 ${current.forceDone}/${current.forceTotal} · "
        } else {
            ""
        }
        Text(
            "${backgroundPrefix}${forcePrefix}已补 ${current.filled}/${current.total}$noDataSuffix$suffix",
            style = MaterialTheme.typography.bodySmall,
            color = AppTheme.colors.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp)
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PortfolioLookthroughScreen(
    viewModel: PortfolioLookthroughViewModel,
    onNavigateBack: () -> Unit,
    modifier: Modifier = Modifier
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val result = uiState.result
    // 每次进入都先出缓存、再静默补一批：VM 挂在 Activity 上不会随页面销毁，
    // 只靠 init 的话返回再进入会直接显示旧结果（2026-12-21）。
    LaunchedEffect(Unit) { viewModel.onEnter() }

    // 搜索词只活在本页（旋转后保留）：不进 VM、不回写结果，清空即恢复全部。
    var query by rememberSaveable { mutableStateOf("") }
    // 过滤保持原有顺序（金额降序），不重排、不分组、不动来源行。
    val visibleExposures = remember(result.exposures, query) {
        filterLookthroughExposures(result.exposures, query)
    }
    val listState = rememberLazyListState()
    // 过滤条件一变就回顶部：否则会停在旧列表的深位置，看起来像「一条都没筛到」。
    LaunchedEffect(query) { listState.scrollToItem(0) }
    // 主列表前面还有几张卡（覆盖率 / 错误 / 空态）；滚动条按下标跳转要把它们算进去。
    val firstExposureIndex = 1 +
        (if (uiState.error != null) 1 else 0) +
        (if (!uiState.isLoading && !uiState.backgroundFetching && result.exposures.isEmpty()) 1 else 0)

    Scaffold(
        modifier = modifier,
        topBar = {
            TopAppBar(
                title = { Text("持仓穿透") },
                navigationIcon = {
                    IconButton(onClick = onNavigateBack) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = "返回持仓"
                        )
                    }
                },
                actions = {
                    IconButton(
                        onClick = { viewModel.refresh(forceRefresh = true) },
                        enabled = !uiState.isLoading
                    ) {
                        if (uiState.isLoading) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(20.dp),
                                strokeWidth = 2.dp
                            )
                        } else {
                            Icon(Icons.Filled.Refresh, contentDescription = "刷新持仓穿透")
                        }
                    }
                }
            )
        }
    ) { padding ->
        Column(modifier = Modifier.fillMaxSize().padding(padding)) {
            if (uiState.isLoading) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }
            // 增量补抓提示：不让用户以为「页面坏了 / 数据已经全了」。
            // 进度单独收集在子 Composable 里，补抓每只基金只重组这一行，不重组整页列表。
            LookthroughProgressLine(
                viewModel = viewModel,
                backgroundFetching = uiState.backgroundFetching
            )

            // 顶部搜索框：输入即生效（不点按钮），清空即恢复全部；空结果提示在列表尾部。
            LookthroughSearchField(
                query = query,
                onQueryChange = { query = it },
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
            )

            // 主列表 + 右侧快速滚动条。滚动条按「下标」跳转，所以主列表必须是
            // LazyColumn（带稳定 key）——`Column + verticalScroll` 没有可寻址的项。
            Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    // 右侧多留 8dp 给滚动条轨道：它不压在卡片上，卡片的展开箭头照常可点。
                    contentPadding = PaddingValues(
                        start = 16.dp,
                        end = 24.dp,
                        top = 12.dp,
                        bottom = 12.dp
                    ),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    item {
                        // 首帧还没 publish（进度 / 抓取时刻都为空、也无结果）时不要先渲染
                        // 一张「0 只基金 / 覆盖率 0」的卡再闪成真实数据；占位仍算 1 个 item，
                        // 上方 firstExposureIndex 的下标映射不变。
                        val awaitingFirstFrame = uiState.isLoading &&
                            uiState.fetchedAt == null &&
                            uiState.error == null &&
                            result.totalFundCount == 0 &&
                            result.exposures.isEmpty()
                        if (awaitingFirstFrame) {
                            LoadingCoverageCard()
                        } else {
                            CoverageCard(
                                result = result,
                                fetchedAt = uiState.fetchedAt,
                                cachedCount = uiState.cachedFundCount,
                                proxyLoading = uiState.proxyLoading,
                                proxyFailure = uiState.proxyFailure,
                                indexWeightChecks = uiState.indexWeightChecks
                            )
                        }
                    }

                    uiState.error?.let { message ->
                        item {
                            Text(
                                text = message,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error
                            )
                        }
                    }

                    if (!uiState.isLoading && !uiState.backgroundFetching && result.exposures.isEmpty()) {
                        item {
                            Text(
                                text = "暂无可穿透的基金持仓",
                                style = MaterialTheme.typography.bodyMedium,
                                color = AppTheme.colors.onSurfaceVariant,
                                modifier = Modifier.padding(vertical = 24.dp)
                            )
                        }
                    }

                    items(items = visibleExposures, key = { it.key }) { exposure ->
                        ExposureCard(
                            exposure = exposure,
                            expanded = exposure.key in uiState.expandedKeys,
                            onToggle = { viewModel.toggleExpanded(exposure.key) }
                        )
                    }

                    // 空结果提示：只说明「筛不到」，不改「暂无可穿透的基金持仓」那条口径。
                    if (query.isNotBlank() && visibleExposures.isEmpty() && result.exposures.isNotEmpty()) {
                        item {
                            Text(
                                text = "没有匹配的标的，清空搜索可恢复全部",
                                style = MaterialTheme.typography.bodyMedium,
                                color = AppTheme.colors.onSurfaceVariant,
                                modifier = Modifier.padding(vertical = 24.dp)
                            )
                        }
                    }

                    if (result.compositions.isNotEmpty()) {
                        item {
                            FundCompositionCard(compositions = result.compositions)
                        }
                    }

                    if (result.qdiiLookthroughs.isNotEmpty()) {
                        item {
                            QdiiFundLookthroughCard(lookthroughs = result.qdiiLookthroughs)
                        }
                    }

                    if (result.unpenetrated.isNotEmpty()) {
                        item {
                            UnpenetratedCard(funds = result.unpenetrated)
                        }
                    }
                }

                ExposureFastScrollBar(
                    listState = listState,
                    exposures = visibleExposures,
                    firstExposureIndex = firstExposureIndex,
                    modifier = Modifier.fillMaxSize()
                )
            }
        }
    }
}

/**
 * 顶部搜索框：按股票代码或名称即时过滤主列表。
 *
 * 刻意只有输入框：不做「搜索按钮 + 提交」，也不做来源切换 / 分组标题——
 * 这页要解决的是「往下翻太久」，多一个动作就是多一道门槛。
 * 结果边打边筛，搜索键只负责收起键盘把结果露出来。
 */
@Composable
private fun LookthroughSearchField(
    query: String,
    onQueryChange: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val focusManager = LocalFocusManager.current
    OutlinedTextField(
        value = query,
        onValueChange = onQueryChange,
        modifier = modifier.fillMaxWidth(),
        placeholder = { Text("搜索代码或名称，如 601988 / NVDA") },
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        keyboardActions = KeyboardActions(onSearch = { focusManager.clearFocus() }),
        trailingIcon = {
            if (query.isNotEmpty()) {
                IconButton(onClick = { onQueryChange("") }) {
                    Icon(
                        Icons.Filled.Close,
                        contentDescription = "清空搜索",
                        tint = AppTheme.colors.onSurfaceVariant
                    )
                }
            }
        },
        singleLine = true,
        colors = OutlinedTextFieldDefaults.colors(
            focusedBorderColor = AppTheme.colors.primary,
            unfocusedBorderColor = AppTheme.colors.outline
        )
    )
}

/**
 * 右侧快速滚动条：可拖动，按下 / 拖动按位置跳到主列表对应项，拖动中显示落到的标的。
 *
 * 只在**主列表**（敞口行）区间内跳转：覆盖率卡 / 基金构成 / 未穿透卡不在它的映射里，
 * 那是页面结构而不是「600 行里的某一项」。因此下标 = [firstExposureIndex] + 敞口序号，
 * [firstExposureIndex] 由页面按其真实的前置 item 数算好传进来（别在这里猜）。
 *
 * 手势用 `awaitEachGesture` 自己实现而不是 `detectVerticalDragGestures`：
 * 后者要等触摸阈值才回调 `onDragStart`，「按下去立刻跳」会晚半拍；这里按下即跳。
 */
@Composable
private fun ExposureFastScrollBar(
    listState: LazyListState,
    exposures: List<PortfolioLookthroughCalculator.UnderlyingExposure>,
    firstExposureIndex: Int,
    modifier: Modifier = Modifier
) {
    if (exposures.isEmpty()) return

    val density = LocalDensity.current
    val scope = rememberCoroutineScope()
    val railWidth = 20.dp
    val thumbStrokeWidth = 6.dp
    val minThumbPx = with(density) { 36.dp.toPx() }

    // 拖动中 / 拖动落点分开存：松手后拖动标记清空，滑块回到列表的真实位置。
    var dragging by remember { mutableStateOf(false) }
    var dragIndex by remember { mutableStateOf(-1) }
    // 轨道高度与标签高度都要布局后才知道；标签要贴着拇指，必须是组合期可见的状态。
    var trackHeightPx by remember { mutableStateOf(0f) }
    var labelHeightPx by remember { mutableStateOf(0) }

    val visibleItemCount by remember(listState) {
        derivedStateOf { listState.layoutInfo.visibleItemsInfo.size }
    }
    val totalItemCount by remember(listState) {
        derivedStateOf { listState.layoutInfo.totalItemsCount }
    }
    // 显示与拖动共用同一份「曝光区间」几何（前置卡 / 尾部卡不参与拇指位置与高度），
    // 避免按下瞬间从整表进度切到曝光下标时拇指跳动。
    val exposureGeometry by remember(listState, firstExposureIndex, exposures.size) {
        derivedStateOf {
            val info = listState.layoutInfo
            fastScrollExposureGeometry(
                visibleItems = info.visibleItemsInfo.map {
                    FastScrollItem(index = it.index, offset = it.offset, size = it.size)
                },
                firstExposureIndex = firstExposureIndex,
                exposureCount = exposures.size,
                viewportStartOffset = info.viewportStartOffset
            )
        }
    }

    // 内容不足一屏时没有可跳的区间，不占这条轨道。
    if (totalItemCount <= visibleItemCount) return

    val thumbHeightPx = fastScrollThumbHeight(
        trackHeight = trackHeightPx,
        visibleCount = exposureGeometry.visibleExposureCount,
        totalCount = exposures.size,
        minThumb = minThumbPx
    )
    val thumbFraction = if (dragging) {
        if (exposures.size <= 1) 0f else dragIndex.toFloat() / (exposures.size - 1)
    } else {
        exposureGeometry.fraction
    }
    val thumbTopPx = (trackHeightPx - thumbHeightPx) * thumbFraction
    // 颜色必须在组合期取（`AppTheme.colors` 是 @Composable getter），draw lambda 里不能再读。
    val trackColor = AppTheme.colors.outlineVariant.copy(alpha = 0.6f)
    val thumbColor = AppTheme.colors.primary.copy(alpha = 0.8f)

    Box(modifier = modifier) {
        Canvas(
            modifier = Modifier
                .align(Alignment.CenterEnd)
                .fillMaxHeight()
                .width(railWidth)
                .onSizeChanged { trackHeightPx = it.height.toFloat() }
                .pointerInput(exposures.size, firstExposureIndex) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        dragging = true
                        dragIndex = -1
                        try {
                            down.consume()
                            fun jumpTo(y: Float) {
                                val height = size.height.toFloat()
                                val info = listState.layoutInfo
                                val geometry = fastScrollExposureGeometry(
                                    visibleItems = info.visibleItemsInfo.map {
                                        FastScrollItem(
                                            index = it.index,
                                            offset = it.offset,
                                            size = it.size
                                        )
                                    },
                                    firstExposureIndex = firstExposureIndex,
                                    exposureCount = exposures.size,
                                    viewportStartOffset = info.viewportStartOffset
                                )
                                val thumb = fastScrollThumbHeight(
                                    trackHeight = height,
                                    visibleCount = geometry.visibleExposureCount,
                                    totalCount = exposures.size,
                                    minThumb = minThumbPx
                                )
                                val index = fastScrollIndexAt(
                                    fraction = fastScrollFractionAt(y, height, thumb),
                                    itemCount = exposures.size
                                )
                                dragIndex = index
                                scope.launch { listState.scrollToItem(firstExposureIndex + index) }
                            }
                            jumpTo(down.position.y)
                            while (true) {
                                val event = awaitPointerEvent()
                                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                if (!change.pressed) break
                                jumpTo(change.position.y)
                                change.consume()
                            }
                        } finally {
                            // 手势中途被取消（刷新导致 exposures.size / firstExposureIndex 变化，
                            // pointerInput 按 key 重启）时也要复位：否则 dragging 留在 true，
                            // 浮出的目标标签与拇指卡在旧位置直到下一次点按。
                            dragging = false
                            dragIndex = -1
                        }
                    }
                }
        ) {
            val centerX = size.width / 2f
            drawLine(
                color = trackColor,
                start = Offset(centerX, 0f),
                end = Offset(centerX, size.height),
                strokeWidth = 2.dp.toPx(),
                cap = StrokeCap.Round
            )
            drawLine(
                color = thumbColor,
                start = Offset(centerX, thumbTopPx),
                end = Offset(centerX, thumbTopPx + thumbHeightPx),
                strokeWidth = thumbStrokeWidth.toPx(),
                cap = StrokeCap.Round
            )
        }

        // 拖动提示：只给「落到的标的」的代码 / 名称 + 金额，不夹带来源与占比。
        val target = if (dragging) exposures.getOrNull(dragIndex) else null
        if (target != null) {
            val maxLabelTop = (trackHeightPx - labelHeightPx).coerceAtLeast(0f)
            val labelTop = (thumbTopPx + thumbHeightPx / 2f - labelHeightPx / 2f)
                .coerceIn(0f, maxLabelTop)
            Card(
                colors = CardDefaults.cardColors(containerColor = AppTheme.colors.surfaceContainerHigh),
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(end = railWidth + 8.dp)
                    .offset(y = with(density) { labelTop.toDp() })
                    .widthIn(max = 220.dp)
                    .onSizeChanged { labelHeightPx = it.height }
            ) {
                Column(modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)) {
                    Text(
                        text = target.name.ifBlank { target.key },
                        style = MaterialTheme.typography.labelLarge,
                        color = AppTheme.colors.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = "${target.key} · ¥${formatAmount(target.totalExposureCny)}",
                        style = MaterialTheme.typography.labelSmall,
                        color = AppTheme.colors.primary
                    )
                }
            }
        }
    }
}

/** 首帧读取中的覆盖率卡占位：不显示 0 值，避免「0 只基金 / 覆盖率 0」误导。 */
@Composable
private fun LoadingCoverageCard() {
    Card(colors = CardDefaults.cardColors(containerColor = AppTheme.colors.surfaceContainer)) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                "覆盖情况",
                style = MaterialTheme.typography.titleMedium,
                color = AppTheme.colors.onSurface
            )
            Text(
                "正在读取持仓数据…",
                style = MaterialTheme.typography.bodyMedium,
                color = AppTheme.colors.onSurfaceVariant
            )
        }
    }
}

/**
 * 顶部覆盖率卡：刻意把免责声明放在同一张卡里，避免用户只看列表误当实时数据。
 *
 * 比例口径（2026-12-21 修正）：**分子分母同口径**——分子是「基金前十大敞口 + 代理权重敞口」，
 * 分母就是「基金市值 + 代理市值」。代理敞口进分子而代理市值不进分母，会让比例虚高；
 * 文案必须把分母由什么组成写出来，不能只给一个百分数。
 */
@Composable
private fun CoverageCard(
    result: PortfolioLookthroughCalculator.Result,
    fetchedAt: Long?,
    cachedCount: Int,
    proxyLoading: Boolean,
    proxyFailure: String?,
    indexWeightChecks: List<IndexWeightReconciler.Check>
) {
    Card(
        colors = CardDefaults.cardColors(containerColor = AppTheme.colors.surfaceContainer)
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("覆盖情况", style = MaterialTheme.typography.titleMedium, color = AppTheme.colors.onSurface)
            // 「已穿透 48 / 共 109」会被误读成 61 只抓失败：分母里本来就有 59 只债基/货基
            // 没有股票行。改成两个互不冲突的口径（2026-12-20 文案修正）。
            Text(
                "有股票敞口 ${result.penetratedFundCount} 只 · 共 ${result.totalFundCount} 只基金",
                style = MaterialTheme.typography.bodyMedium
            )
            Text("报告期：${result.reportDateRange}", style = MaterialTheme.typography.bodyMedium)
            Text(
                "快照来源：${result.sourceSummary}",
                style = MaterialTheme.typography.bodySmall,
                color = AppTheme.colors.onSurfaceVariant
            )
            if (result.qdiiLookthroughs.isNotEmpty()) {
                Text(
                    "QDII 底层基金：" +
                        result.qdiiLookthroughs.joinToString("、") {
                            it.fundName.ifBlank { it.fundKey }
                        } +
                        " 已列季报前十名基金/ETF；仅境内 ETF 继续穿透到股票，" +
                        "海外基金/ETF 市值计入「未披露明细」",
                    style = MaterialTheme.typography.bodySmall,
                    color = AppTheme.colors.onSurfaceVariant
                )
            }
            if (result.throttledFallbackCount > 0) {
                // 限流回落是短 TTL 的临时产物，直接写「预计何时重试」，
                // 不再用「稍后重试可改善」这种与实际行为对不上的话。
                val retryMinutes = FundHoldingTtlPolicy.THROTTLED_TTL_MS / 60_000
                val retryAfter = if (retryMinutes % 60 == 0L) {
                    "约 ${retryMinutes / 60} 小时后自动重试"
                } else {
                    "约 $retryMinutes 分钟后自动重试"
                }
                val retryText = result.throttledRetryAtMillis
                    ?.let { "预计 ${formatFetchTime(it)} 后自动重试" }
                    ?: retryAfter
                Text(
                    "其中 ${result.throttledFallbackCount} 只因档案接口限流回落前十大（$retryText）",
                    style = MaterialTheme.typography.bodySmall,
                    color = AppTheme.colors.onSurfaceVariant
                )
            }
            if (result.pendingFundCount > 0) {
                Text(
                    "本轮未补抓 ${result.pendingFundCount} 只（¥${formatAmount(result.pendingValueCny)}）：" +
                        "已按最久未更新优先增量补抓，点刷新继续",
                    style = MaterialTheme.typography.bodySmall,
                    color = AppTheme.colors.onSurfaceVariant
                )
            }
            if (result.etfPenetratedFundCount > 0 || result.etfFallbackFundCount > 0) {
                val viaEtf = if (result.etfPenetratedFundCount > 0) {
                    "${result.etfPenetratedFundCount} 只经目标 ETF 二次穿透"
                } else {
                    ""
                }
                // 回落不只「目标 ETF 未取到」：目标 ETF 无股票持仓 / 本轮超上限未尝试也会回落。
                // 统一写「已回落自身前十大（目标 ETF 未穿透）」，别把没取到当成唯一原因。
                val fallback = if (result.etfFallbackFundCount > 0) {
                    "${result.etfFallbackFundCount} 只已回落自身前十大（目标 ETF 未取到或暂无可用持仓）"
                } else {
                    ""
                }
                Text(
                    listOf(viaEtf, fallback).filter { it.isNotEmpty() }.joinToString("；"),
                    style = MaterialTheme.typography.bodySmall,
                    color = AppTheme.colors.onSurfaceVariant
                )
            }
            val ratio = result.coverageRatio
            if (ratio != null) {
                Text(
                    "穿透覆盖 ${String.format(Locale.CHINA, "%.1f", ratio * 100)}% = " +
                        "敞口 ¥${formatAmount(result.attributedExposureCny)} / " +
                        "分母 ¥${formatAmount(result.exposureDenominatorCny)}",
                    style = MaterialTheme.typography.bodyMedium
                )
                // 分母由什么组成，必须写死在这一行：只写「基金市值」而分子含代理，就是虚高。
                Text(
                    "分母 = 基金市值 ¥${formatAmount(result.fundMarketValueCny)}" +
                        if (result.proxyMarketValueCny > 0.0) {
                            " + 代理市值 ¥${formatAmount(result.proxyMarketValueCny)}（不含自持）"
                        } else {
                            "（不含自持）"
                        },
                    style = MaterialTheme.typography.bodySmall,
                    color = AppTheme.colors.onSurfaceVariant
                )
                // 四项相加 = 分母 − 敞口。旧文案只列三项、漏了「待补抓」，有待补抓时
                // 数字与分母对不上；这里把参与对账的项目全列出来，并把合计写出来。
                val parts = ArrayList<String>(4)
                parts += "未披露明细 ¥${formatAmount(result.beyondTop10ValueCny)}"
                if (result.proxyMarketValueCny > 0.0) {
                    parts += "代理权重未覆盖 ¥${formatAmount(result.proxyResidualCny)}"
                }
                parts += "未穿透 ¥${formatAmount(result.unpenetratedValueCny)}"
                if (result.pendingValueCny != 0.0) {
                    parts += "未补抓 ¥${formatAmount(result.pendingValueCny)}"
                }
                Text(
                    "分母里未归因到个股的合计 ¥${formatAmount(result.unattributedValueCny)} = " +
                        parts.joinToString(" + "),
                    style = MaterialTheme.typography.bodySmall,
                    color = AppTheme.colors.onSurfaceVariant
                )
            } else {
                // 分母为 0（没有基金也没有代理持仓）时不显示比例，但未穿透市值仍要可见。
                Text(
                    "未穿透市值 ¥${formatAmount(result.unpenetratedValueCny)}（无股票敞口 / 抓取失败 / 代码无效）",
                    style = MaterialTheme.typography.bodyMedium
                )
            }
            if (result.proxyMarketValueCny > 0.0) {
                // 独立卡片已收起：代理口径的汇总信息留在这里一行，明细在下方主列表。
                val asOfText = result.proxyAsOf.takeIf { it.isNotEmpty() }?.let { "，$it" } ?: ""
                val sourceText = result.proxySource.ifEmpty { "IVV" }
                val exposureText = if (result.proxyCoveragePercent > 0.0) {
                    "折算敞口 ¥${formatAmount(result.proxyExposureCny)}" +
                        "（权重合计 ${String.format(Locale.CHINA, "%.2f", result.proxyCoveragePercent)}%）"
                } else {
                    "折算敞口 —"
                }
                // 权重不可用时那一行**不能**再说「已并入下方个股列表」：此时一行标的都
                // 没并进去，代理市值只记在「代理权重未覆盖」里（2026-12-21）。
                val mergedText = if (result.proxyCoveragePercent > 0.0) {
                    "已并入下方个股列表"
                } else {
                    "权重不可用，未并入个股列表"
                }
                Text(
                    "标普500 代理：$sourceText 代理权重$asOfText · 代理市值 " +
                        "¥${formatAmount(result.proxyMarketValueCny)} · $exposureText · $mergedText",
                    style = MaterialTheme.typography.bodySmall,
                    color = AppTheme.colors.onSurfaceVariant
                )
                if (result.proxyCoveragePercent > 0.0 && result.proxyResidualCny > 0.0) {
                    Text(
                        "权重合计不足 100% 的部分 ¥${formatAmount(result.proxyResidualCny)} " +
                            "单列为「代理权重未覆盖」，不混进基金的未披露明细",
                        style = MaterialTheme.typography.bodySmall,
                        color = AppTheme.colors.onSurfaceVariant
                    )
                }
            }
            if (proxyLoading) {
                Text(
                    "代理权重获取中…",
                    style = MaterialTheme.typography.bodySmall,
                    color = AppTheme.colors.onSurfaceVariant
                )
            }
            proxyFailure?.let { reason ->
                Text(
                    if (result.proxyCoveragePercent > 0.0) "代理权重降级：$reason" else "代理权重不可用：$reason",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error
                )
                if (result.proxyCoveragePercent <= 0.0) {
                    Text(
                        "代理市值已计入「代理权重未覆盖」，不当作 0；刷新可重试",
                        style = MaterialTheme.typography.bodySmall,
                        color = AppTheme.colors.onSurfaceVariant
                    )
                }
            }
            fetchedAt?.let { millis ->
                // 缓存既可能是本轮内存里留下的，也可能是冷启动从磁盘读回的：
                // 只写「缓存」，避免把磁盘恢复的条目误标成内存命中。
                val cacheNote = if (cachedCount > 0) "（其中 $cachedCount 只来自缓存）" else ""
                Text(
                    "数据抓取：${formatFetchTime(millis)}$cacheNote",
                    style = MaterialTheme.typography.bodySmall,
                    color = AppTheme.colors.onSurfaceVariant
                )
            }
            // 指数权重对账：单独一段、明确写「不覆盖实际持仓」。取不到时不占位，
            // 避免用户以为「没显示 = 没问题」；它本来就只是交叉校验。
            if (indexWeightChecks.isNotEmpty()) {
                Text(
                    "指数权重对账（仅提示，不覆盖上方敞口）",
                    style = MaterialTheme.typography.bodySmall,
                    color = AppTheme.colors.onSurfaceVariant
                )
                indexWeightChecks.forEach { check ->
                    Text(
                        check.message,
                        style = MaterialTheme.typography.bodySmall,
                        color = AppTheme.colors.onSurfaceVariant
                    )
                }
            }
            Text(
                "非实时 · 持仓合计（半年报/年报全量，季报取明细行）· 报告期见上；仅供观察，不构成投资建议",
                style = MaterialTheme.typography.bodySmall,
                color = AppTheme.colors.onSurfaceVariant
            )
        }
    }
}

/**
 * 单一标的的敞口行；点开后列出来源基金、自持金额与代理权重明细。
 *
 * 一行可能同时由三处持有（自持 / 基金实盘穿透 / 标普500 代理权重），所以来源必须
 * **分别标出各是多少**，不能相加后只写一个来源（2026-12-21 产品口径）。
 */
@Composable
private fun ExposureCard(
    exposure: PortfolioLookthroughCalculator.UnderlyingExposure,
    expanded: Boolean,
    onToggle: () -> Unit
) {
    Card(
        colors = CardDefaults.cardColors(containerColor = AppTheme.colors.surfaceContainer),
        modifier = Modifier.fillMaxWidth().clickable(onClick = onToggle)
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        exposure.name.ifBlank { exposure.key },
                        style = MaterialTheme.typography.titleSmall,
                        color = AppTheme.colors.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        "${exposure.key} · ${exposure.market}" +
                            if (exposure.industry.isEmpty()) "" else " · ${exposure.industry}",
                        style = MaterialTheme.typography.labelSmall,
                        color = AppTheme.colors.onSurfaceVariant
                    )
                }
                Text(
                    "¥${formatAmount(exposure.totalExposureCny)}",
                    style = MaterialTheme.typography.titleSmall,
                    color = AppTheme.colors.primary
                )
                Icon(
                    imageVector = if (expanded) Icons.Filled.KeyboardArrowUp else Icons.Filled.KeyboardArrowDown,
                    contentDescription = if (expanded) "收起来源" else "展开来源",
                    tint = AppTheme.colors.onSurfaceVariant
                )
            }

            // 来源逐条列出（自持 / 基金实盘 / 代理权重）：代理行必须能一眼看出是
            // 「标普500 代理权重（IVV，{asOf}）」，与实盘来源区分开。
            if (exposure.origins.isNotEmpty()) {
                Text(
                    exposure.origins.joinToString(" · ") { part ->
                        "${part.label} ¥${formatAmount(part.amountCny)}"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = AppTheme.colors.onSurfaceVariant
                )
            }

            if (expanded) {
                HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
                if (exposure.sources.isNotEmpty()) {
                    Text(
                        "来源基金",
                        style = MaterialTheme.typography.labelMedium,
                        color = AppTheme.colors.onSurface
                    )
                    exposure.sources.forEach { source ->
                        Text(
                            "${source.fundName}（${source.fundSymbol}）占比 " +
                                "${String.format(Locale.CHINA, "%.2f", source.ratioPercent)}%" +
                                " · ¥${formatAmount(source.exposureCny)} · ${source.reportDate}" +
                                (source.penetrationNote?.let { " · $it" } ?: ""),
                            style = MaterialTheme.typography.bodySmall,
                            color = AppTheme.colors.onSurfaceVariant
                        )
                    }
                }
                if (exposure.directHoldingCny != 0.0) {
                    Text(
                        "自持金额 ¥${formatAmount(exposure.directHoldingCny)}",
                        style = MaterialTheme.typography.bodySmall,
                        color = AppTheme.colors.onSurfaceVariant
                    )
                }
                if (exposure.proxyExposureCny > 0.0) {
                    Text(
                        "标普500 代理权重 · 权重 " +
                            String.format(Locale.CHINA, "%.2f", exposure.proxyWeightPercent) +
                            "% · ¥${formatAmount(exposure.proxyExposureCny)}" +
                            "（非指数官方权重，不足 100% 的部分单列）",
                        style = MaterialTheme.typography.bodySmall,
                        color = AppTheme.colors.onSurfaceVariant
                    )
                }
            }
        }
    }
}

/** 债券 / FOF 基金的构成：占比不再只数条数，纯债、二级债、可转债、FOF 各有自己的画像。 */
@Composable
private fun FundCompositionCard(compositions: List<PortfolioLookthroughCalculator.FundComposition>) {
    Card(colors = CardDefaults.cardColors(containerColor = AppTheme.colors.surfaceContainer)) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                "基金构成（债券 / FOF）",
                style = MaterialTheme.typography.titleMedium,
                color = AppTheme.colors.onSurface
            )
            compositions.forEach { composition ->
                Row(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            composition.fundName.ifBlank { composition.fundKey },
                            style = MaterialTheme.typography.bodyMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            "${composition.ratioText} · ${composition.status.label}",
                            style = MaterialTheme.typography.labelSmall,
                            color = AppTheme.colors.onSurfaceVariant
                        )
                    }
                    Text(
                        composition.profile.label,
                        style = MaterialTheme.typography.labelMedium,
                        color = AppTheme.colors.primary
                    )
                }
            }
        }
    }
}

/**
 * QDII 基金中基金的一层基金穿透卡：季报披露的底层基金/ETF 名称与占净值比。
 *
 * 海外基金/ETF 只到基金层（没有可用的股票持仓源）；境内 ETF 若已核验映射到基金代码，
 * 会继续穿透到股票并标「已穿透到股票」。金额按当前 QDII 市值折算，仅供观察。
 */
@Composable
private fun QdiiFundLookthroughCard(
    lookthroughs: List<PortfolioLookthroughCalculator.QdiiFundLookthrough>
) {
    Card(colors = CardDefaults.cardColors(containerColor = AppTheme.colors.surfaceContainer)) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(
                "QDII 底层基金（季报）",
                style = MaterialTheme.typography.titleMedium,
                color = AppTheme.colors.onSurface
            )
            Text(
                "来源：基金季报「前十名基金投资明细」。海外基金/ETF 仅到基金层；" +
                    "境内 ETF 已继续穿透到股票。季报口径，季度更新。",
                style = MaterialTheme.typography.labelSmall,
                color = AppTheme.colors.onSurfaceVariant
            )
            lookthroughs.forEach { item ->
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                item.fundName.ifBlank { item.fundKey },
                                style = MaterialTheme.typography.bodyMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            val penetrateText = if (item.domesticPenetratedCount > 0) {
                                " · 继续穿透到股票 ${item.domesticPenetratedCount} 只"
                            } else {
                                ""
                            }
                            Text(
                                "${item.fundKey} · 报告期 ${item.reportDate.ifEmpty { "—" }} · " +
                                    "底层基金 ${item.funds.size} 只$penetrateText",
                                style = MaterialTheme.typography.labelSmall,
                                color = AppTheme.colors.onSurfaceVariant
                            )
                        }
                        Text(
                            "¥${formatAmount(item.marketValueCny)}",
                            style = MaterialTheme.typography.bodyMedium,
                            color = AppTheme.colors.onSurface
                        )
                    }
                    item.funds.forEach { fund ->
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(start = 8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    fund.name,
                                    style = MaterialTheme.typography.bodySmall,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis
                                )
                                val typeText = if (fund.fundType.isNotEmpty()) "${fund.fundType} · " else ""
                                Text(
                                    typeText + if (fund.penetratedToStocks) {
                                        "已穿透到股票"
                                    } else {
                                        "仅到基金层"
                                    },
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (fund.penetratedToStocks) {
                                        AppTheme.colors.primary
                                    } else {
                                        AppTheme.colors.onSurfaceVariant
                                    }
                                )
                            }
                            Column(horizontalAlignment = Alignment.End) {
                                Text(
                                    "${String.format(Locale.CHINA, "%.2f", fund.ratioPercent)}%",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = AppTheme.colors.onSurface
                                )
                                Text(
                                    "¥${formatAmount(fund.allocatedCny)}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = AppTheme.colors.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
                HorizontalDivider(color = AppTheme.colors.outlineVariant)
            }
        }
    }
}

/** 未穿透列表：失败 / 未披露持仓的基金单列，市值照常显示，绝不当成 0 敞口。 */
@Composable
private fun UnpenetratedCard(funds: List<PortfolioLookthroughCalculator.UnpenetratedFund>) {
    Card(colors = CardDefaults.cardColors(containerColor = AppTheme.colors.surfaceContainer)) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(
                "未穿透基金（${funds.size}）",
                style = MaterialTheme.typography.titleMedium,
                color = AppTheme.colors.onSurface
            )
            funds.forEach { fund ->
                Row(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            fund.fundName.ifBlank { fund.fundSymbol },
                            style = MaterialTheme.typography.bodyMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            "${fund.fundSymbol} · ${fund.status.label}",
                            style = MaterialTheme.typography.labelSmall,
                            color = AppTheme.colors.primary
                        )
                        Text(
                            fund.reason,
                            style = MaterialTheme.typography.labelSmall,
                            color = AppTheme.colors.onSurfaceVariant
                        )
                    }
                    Text(
                        "¥${formatAmount(fund.marketValueCny)}",
                        style = MaterialTheme.typography.bodyMedium,
                        color = AppTheme.colors.onSurface
                    )
                }
            }
        }
    }
}
