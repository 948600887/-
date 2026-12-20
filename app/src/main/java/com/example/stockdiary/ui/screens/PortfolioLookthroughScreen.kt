package com.example.stockdiary.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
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
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.stockdiary.data.calculator.IndexWeightReconciler
import com.example.stockdiary.data.calculator.PortfolioLookthroughCalculator
import com.example.stockdiary.network.FundHoldingTtlPolicy
import com.example.stockdiary.ui.theme.AppTheme
import com.example.stockdiary.ui.viewmodels.PortfolioLookthroughViewModel
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** 金额展示：与持仓页一致的两位小数；负数（负债）自然带符号。 */
private fun formatAmount(value: Double): String =
    String.format(Locale.CHINA, "%,.2f", value)

private val FETCH_TIME_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("MM-dd HH:mm")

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
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PortfolioLookthroughScreen(
    viewModel: PortfolioLookthroughViewModel,
    onNavigateBack: () -> Unit,
    modifier: Modifier = Modifier
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val result = uiState.result
    val unpenetratedValue = result.unpenetratedValueCny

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
            uiState.progress?.let { progress ->
                val suffix = if (progress.pending > 0) {
                    "，剩余 ${progress.pending} 只稍后继续（点刷新可接着补）"
                } else {
                    ""
                }
                Text(
                    "已补 ${progress.filled}/${progress.total}$suffix",
                    style = MaterialTheme.typography.bodySmall,
                    color = AppTheme.colors.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp)
                )
            }

            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(
                    horizontal = 16.dp,
                    vertical = 12.dp
                ),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                item {
                    CoverageCard(
                        penetrated = result.penetratedFundCount,
                        total = result.totalFundCount,
                        reportDateRange = result.reportDateRange,
                        unpenetratedValue = unpenetratedValue,
                        indirectExposure = result.indirectExposureCny,
                        fundMarketValue = result.fundMarketValueCny,
                        beyondTop10Value = result.beyondTop10ValueCny,
                        coverageRatio = result.coverageRatio,
                        fetchedAt = uiState.fetchedAt,
                        cachedCount = uiState.cachedFundCount,
                        etfPenetratedCount = result.etfPenetratedFundCount,
                        etfFallbackCount = result.etfFallbackFundCount,
                        sourceSummary = result.sourceSummary,
                        throttledFallbackCount = result.throttledFallbackCount,
                        throttledRetryAtMillis = result.throttledRetryAtMillis,
                        pendingFundCount = result.pendingFundCount,
                        pendingValue = result.pendingValueCny,
                        indexWeightChecks = uiState.indexWeightChecks
                    )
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

                // 标普500 代理：单列一行（不拆 501 行），权重取首屏之后异步回填。
                if (result.proxyMarketValueCny > 0.0) {
                    item {
                        Sp500ProxyCard(
                            marketValue = result.proxyMarketValueCny,
                            exposure = result.proxyExposureCny,
                            asOf = result.proxyAsOf,
                            source = result.proxySource,
                            coveragePercent = result.proxyCoveragePercent,
                            top20Percent = result.proxyTop20CoveragePercent,
                            holdings = result.proxyHoldings,
                            loading = uiState.proxyLoading,
                            failure = uiState.proxyFailure,
                            expanded = uiState.proxyExpanded,
                            onToggle = { viewModel.toggleProxyExpanded() }
                        )
                    }
                }

                if (!uiState.isLoading && result.exposures.isEmpty()) {
                    item {
                        Text(
                            text = "暂无可穿透的基金持仓",
                            style = MaterialTheme.typography.bodyMedium,
                            color = AppTheme.colors.onSurfaceVariant,
                            modifier = Modifier.padding(vertical = 24.dp)
                        )
                    }
                }

                items(items = result.exposures, key = { it.key }) { exposure ->
                    ExposureCard(
                        exposure = exposure,
                        expanded = exposure.key in uiState.expandedKeys,
                        onToggle = { viewModel.toggleExpanded(exposure.key) }
                    )
                }

                if (result.compositions.isNotEmpty()) {
                    item {
                        FundCompositionCard(compositions = result.compositions)
                    }
                }

                if (result.unpenetrated.isNotEmpty()) {
                    item {
                        UnpenetratedCard(funds = result.unpenetrated)
                    }
                }
            }
        }
    }
}

/** 顶部覆盖率卡：刻意把免责声明放在同一张卡里，避免用户只看列表误当实时数据。 */
@Composable
private fun CoverageCard(
    penetrated: Int,
    total: Int,
    reportDateRange: String,
    unpenetratedValue: Double,
    indirectExposure: Double,
    fundMarketValue: Double,
    beyondTop10Value: Double,
    coverageRatio: Double?,
    fetchedAt: Long?,
    cachedCount: Int,
    etfPenetratedCount: Int,
    etfFallbackCount: Int,
    sourceSummary: String,
    throttledFallbackCount: Int,
    throttledRetryAtMillis: Long?,
    pendingFundCount: Int,
    pendingValue: Double,
    indexWeightChecks: List<IndexWeightReconciler.Check>
) {
    Card(
        colors = CardDefaults.cardColors(containerColor = AppTheme.colors.surfaceContainer)
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("覆盖情况", style = MaterialTheme.typography.titleMedium, color = AppTheme.colors.onSurface)
            // 「已穿透 48 / 共 109」会被误读成 61 只抓失败：分母里本来就有 59 只债基/货基
            // 没有股票行。改成两个互不冲突的口径（2026-12-20 文案修正）。
            Text("有股票敞口 $penetrated 只 · 共 $total 只基金", style = MaterialTheme.typography.bodyMedium)
            Text("报告期：$reportDateRange", style = MaterialTheme.typography.bodyMedium)
            Text(
                "快照来源：$sourceSummary",
                style = MaterialTheme.typography.bodySmall,
                color = AppTheme.colors.onSurfaceVariant
            )
            if (throttledFallbackCount > 0) {
                // 限流回落是短 TTL 的临时产物，直接写「预计何时重试」，
                // 不再用「稍后重试可改善」这种与实际行为对不上的话。
                val retryText = throttledRetryAtMillis
                    ?.let { "预计 ${formatFetchTime(it)} 后自动重试" }
                    ?: "约 ${FundHoldingTtlPolicy.THROTTLED_TTL_MS / 60_000} 分钟后自动重试"
                Text(
                    "其中 $throttledFallbackCount 只因档案接口限流回落前十大（$retryText）",
                    style = MaterialTheme.typography.bodySmall,
                    color = AppTheme.colors.onSurfaceVariant
                )
            }
            if (pendingFundCount > 0) {
                Text(
                    "本轮未补抓 $pendingFundCount 只（¥${formatAmount(pendingValue)}）：已按市值降序增量补抓，" +
                        "点刷新继续",
                    style = MaterialTheme.typography.bodySmall,
                    color = AppTheme.colors.onSurfaceVariant
                )
            }
            if (etfPenetratedCount > 0 || etfFallbackCount > 0) {
                val viaEtf = if (etfPenetratedCount > 0) "$etfPenetratedCount 只经目标 ETF 二次穿透" else ""
                val fallback = if (etfFallbackCount > 0) "$etfFallbackCount 只目标 ETF 未取到、已回落自身前十大" else ""
                Text(
                    listOf(viaEtf, fallback).filter { it.isNotEmpty() }.joinToString("；"),
                    style = MaterialTheme.typography.bodySmall,
                    color = AppTheme.colors.onSurfaceVariant
                )
            }
            if (fundMarketValue > 0.0 && coverageRatio != null) {
                Text(
                    "持仓合计敞口 ¥${formatAmount(indirectExposure)} / 基金市值 ¥${formatAmount(fundMarketValue)}" +
                        "（${String.format(Locale.CHINA, "%.1f", coverageRatio * 100)}%）",
                    style = MaterialTheme.typography.bodyMedium
                )
                // 三项对账：敞口 + 未披露明细 + 未穿透 = 基金市值。
                // 报告期只披露基金净值的一部分（全量约 95%、季报明细约 20%~28%，
                // 前十大 9%~22%），剩余仓位不列出来就会被当成「算丢了」。
                Text(
                    "其中：未披露明细 ¥${formatAmount(beyondTop10Value)}（同一基金披露之外 + 代理权重未覆盖）",
                    style = MaterialTheme.typography.bodySmall,
                    color = AppTheme.colors.onSurfaceVariant
                )
            }
            Text(
                "未穿透市值 ¥${formatAmount(unpenetratedValue)}（无股票敞口 / 抓取失败 / 代码无效）",
                style = MaterialTheme.typography.bodyMedium
            )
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

/** 单一标的的敞口行；点开后列出来源基金与自持金额。 */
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

            if (exposure.directHoldingCny != 0.0) {
                Text(
                    "含自持 ¥${formatAmount(exposure.directHoldingCny)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = AppTheme.colors.onSurfaceVariant
                )
            }

            if (expanded) {
                HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
                Text("来源基金", style = MaterialTheme.typography.labelMedium, color = AppTheme.colors.onSurface)
                exposure.sources.forEach { source ->
                    Text(
                        "${source.fundName}（${source.fundSymbol}）占比 ${String.format(Locale.CHINA, "%.2f", source.ratioPercent)}%" +
                            " · ¥${formatAmount(source.exposureCny)} · ${source.reportDate}" +
                            (source.penetrationNote?.let { " · $it" } ?: ""),
                        style = MaterialTheme.typography.bodySmall,
                        color = AppTheme.colors.onSurfaceVariant
                    )
                }
                Text(
                    "自持金额 ¥${formatAmount(exposure.directHoldingCny)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = AppTheme.colors.onSurfaceVariant
                )
            }
        }
    }
}

/**
 * 标普500（代理权重）单行卡片：权重来自 IVV 持仓表，**不是指数官方权重**。
 *
 * 不拆 501 行，只把前 20 大放进展开区（覆盖约 47%）。权重取不到时敞口显示 `—`
 * 并写明原因——代理市值仍在对账口径里，不能当成 0 静默抹掉。
 */
@Composable
private fun Sp500ProxyCard(
    marketValue: Double,
    exposure: Double,
    asOf: String,
    source: String,
    coveragePercent: Double,
    top20Percent: Double,
    holdings: List<PortfolioLookthroughCalculator.ProxyHolding>,
    loading: Boolean,
    failure: String?,
    expanded: Boolean,
    onToggle: () -> Unit
) {
    val title = if (asOf.isNotEmpty() && source.isNotEmpty()) {
        "标普500（代理权重，$source，$asOf）"
    } else {
        "标普500（代理权重）"
    }
    Card(
        colors = CardDefaults.cardColors(containerColor = AppTheme.colors.surfaceContainer),
        modifier = Modifier.fillMaxWidth().clickable(onClick = onToggle)
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        title,
                        style = MaterialTheme.typography.titleSmall,
                        color = AppTheme.colors.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        "代理权重，非指数官方权重",
                        style = MaterialTheme.typography.labelSmall,
                        color = AppTheme.colors.onSurfaceVariant
                    )
                }
                Text(
                    if (holdings.isEmpty()) "—" else "¥${formatAmount(exposure)}",
                    style = MaterialTheme.typography.titleSmall,
                    color = AppTheme.colors.primary
                )
                Icon(
                    imageVector = if (expanded) Icons.Filled.KeyboardArrowUp else Icons.Filled.KeyboardArrowDown,
                    contentDescription = if (expanded) "收起代理明细" else "展开代理明细",
                    tint = AppTheme.colors.onSurfaceVariant
                )
            }

            Text(
                "代理持仓 ¥${formatAmount(marketValue)}" +
                    if (holdings.isEmpty()) "" else " · 权重覆盖 " +
                    String.format(Locale.CHINA, "%.1f", coveragePercent) + "%",
                style = MaterialTheme.typography.bodySmall,
                color = AppTheme.colors.onSurfaceVariant
            )
            if (loading) {
                Text(
                    "代理权重获取中…",
                    style = MaterialTheme.typography.bodySmall,
                    color = AppTheme.colors.onSurfaceVariant
                )
            }
            failure?.let { reason ->
                Text(
                    if (holdings.isEmpty()) "代理权重不可用：$reason" else "代理权重降级：$reason",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error
                )
                if (holdings.isEmpty()) {
                    Text(
                        "代理持仓市值已计入「未披露明细」，不当作 0；刷新可重试",
                        style = MaterialTheme.typography.bodySmall,
                        color = AppTheme.colors.onSurfaceVariant
                    )
                }
            }
            if (holdings.isNotEmpty()) {
                Text(
                    "前 20 大覆盖 " + String.format(Locale.CHINA, "%.1f", top20Percent) + "%" +
                        "（代理表合计 ${String.format(Locale.CHINA, "%.2f", coveragePercent)}%，不足 100% 的部分计入未披露明细）",
                    style = MaterialTheme.typography.bodySmall,
                    color = AppTheme.colors.onSurfaceVariant
                )
            }

            if (expanded) {
                HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
                Text(
                    "前 20 大成分（按代理权重）",
                    style = MaterialTheme.typography.labelMedium,
                    color = AppTheme.colors.onSurface
                )
                holdings.take(20).forEach { holding ->
                    Text(
                        "${holding.ticker} · ${holding.name} · " +
                            String.format(Locale.CHINA, "%.2f", holding.weightPercent) + "%" +
                            " · ¥${formatAmount(holding.exposureCny)}",
                        style = MaterialTheme.typography.bodySmall,
                        color = AppTheme.colors.onSurfaceVariant
                    )
                }
            }
        }
    }
}

/** 债券 / FOF 基金的构成：占比不再只数条数，纯债、二级债、可转债、FOF 各有自己的画像。 */@Composable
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
