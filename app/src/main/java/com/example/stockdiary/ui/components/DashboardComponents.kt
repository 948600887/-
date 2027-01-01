package com.example.stockdiary.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Sort
import androidx.compose.material.icons.automirrored.filled.TrendingUp
import androidx.compose.material.icons.filled.AccountBalance
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Info
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.stockdiary.data.calculator.AssetGrowthCalculator
import com.example.stockdiary.data.dividend.estimateDisclosureNote
import com.example.stockdiary.data.prefs.SortOrder
import com.example.stockdiary.database.Asset
import com.example.stockdiary.database.AssetType
import com.example.stockdiary.ui.theme.*
import com.example.stockdiary.utils.format
import com.example.stockdiary.utils.formatMoney
import com.example.stockdiary.utils.toProfitDisplay
import com.example.stockdiary.utils.totalValueCny

@Composable
fun TotalAssetCard(
    showTotalAssets: Boolean,
    showNetAssets: Boolean,
    showProfit: Boolean,
    showLiabilities: Boolean = true,
    totalAssets: Double,
    totalLiabilities: Double,
    netAssets: Double,
    realAnnualIncome: Double,
    estimatedDailyDividend: Double,
    dividendLoading: Boolean,
    incomeCalculationStatus: String? = null,
    /**
     * R3：刷新期间冻结的净资产，仅供年化收入率计算用；null 表示用实时 [netAssets]。
     * 带默认值保证其它调用方零改动，顶部「净资产」大数字仍显示实时值。
     */
    yieldNetAssets: Double? = null
) {
    // 分母用**净资产**，与 FIRE 计算器的「年化收入率」同义：
    // 有负债时用总资产会让同一份收入算出两个百分比；净资产 ≤ 0 时不显示收益率（返回 NaN，
    // UI 走「—」分支，而不是显示一个误导性的 0.00%）。
    // 收入非 finite（可能来自万份收益/利率的脏数据）同样不显示。
    //
    // R3：刷新期间价格同步一轮 5~19s，Room 每批落价都让 netAssets 重算，
    // 而 realAnnualIncome 要等 phase-2 才写入 —— 分子分母不原子，比率会随进度条抖。
    // 用冻结值算 realYield，刷新结束后一次性回到实时净资产。
    val yieldBase = yieldNetAssets ?: netAssets
    val realYield = if (yieldBase > 0 && realAnnualIncome.isFinite()) {
        (realAnnualIncome / yieldBase) * 100
    } else {
        Double.NaN
    }

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .shadow(elevation = 4.dp, shape = RoundedCornerShape(12.dp)),
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = AppTheme.colors.surfaceContainer)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(20.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            if (showNetAssets) {
                MetricLabel("净资产", netAssets.formatMoney(), MaterialTheme.typography.headlineMedium)
                if (showTotalAssets) {
                    Spacer(modifier = Modifier.height(8.dp))
                    MetricLabel("总资产", totalAssets.formatMoney(), MaterialTheme.typography.headlineSmall)
                }
                Spacer(modifier = Modifier.height(16.dp))
                HorizontalDivider(color = AppTheme.colors.outline.copy(alpha = 0.5f))
                Spacer(modifier = Modifier.height(16.dp))
            } else if (showTotalAssets) {
                MetricLabel("总资产", totalAssets.formatMoney(), MaterialTheme.typography.headlineMedium)
                Spacer(modifier = Modifier.height(16.dp))
                HorizontalDivider(color = AppTheme.colors.outline.copy(alpha = 0.5f))
                Spacer(modifier = Modifier.height(16.dp))
            }

            if (showTotalAssets || showNetAssets) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceEvenly
                ) {
                    MetricColumn(
                        label = "预计每日收入",
                        // 统一走 formatMoney()：以前金额精度在本文件内就用了 2 位，
                        // 而持仓页的同一份"年度分红"用 0 位，两页切着看像算错了。
                        // 现在两处都由 formatMoney 决定位数（一律 2 位）
                        // coerceAtLeast 挡不住 NaN（NaN 参与比较恒为 false，会原样穿过去），
                        // 万份收益/利率一旦是 NaN 就会显示「¥NaN」。先判 isFinite 再取正。
                        value = when {
                            dividendLoading -> null
                            estimatedDailyDividend.isFinite() ->
                                estimatedDailyDividend.coerceAtLeast(0.0).formatMoney()
                            else -> "—"
                        },
                        loading = dividendLoading
                    )
                    MetricColumn(
                        label = "年化收入率",
                        value = when {
                            dividendLoading -> null
                            realYield.isFinite() -> "${realYield.format(2)}%"
                            else -> "—"
                        },
                        loading = dividendLoading
                    )
                    if (showLiabilities) {
                        MetricColumn(label = "总负债", value = totalLiabilities.formatMoney())
                    }
                }

                if (incomeCalculationStatus != null && realAnnualIncome == 0.0) {
                    Spacer(modifier = Modifier.height(12.dp))
                    StatusHint(text = incomeCalculationStatus)
                }
            }

            if (showProfit) {
                if (showTotalAssets || showNetAssets) Spacer(modifier = Modifier.height(12.dp))
                IncomeDisplay(
                    annualIncome = realAnnualIncome,
                    dividendLoading = dividendLoading
                )
            }

            if (showTotalAssets || showNetAssets || showProfit) {
                // 收入类指标（每日预估/年化收入率/年度收入/月均）都是按当前持仓回算的估算值，
                // 只在卡片底部统一标一次，不在每个数字旁重复标注。
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = estimateDisclosureNote("分红/利息收入"),
                    style = MaterialTheme.typography.labelSmall,
                    color = AppTheme.colors.onSurfaceVariant
                )
            }
        }
    }
}

/**
 * 资产增值卡片：本月新增 / 今年新增。
 *
 * 口径是「净资产相对历史快照的增加额」——因为已经没有成本数据，
 * 无法剔除期间新投入的本金，所以它表达的是净资产的增长，不是纯投资收益。
 */
@Composable
fun AssetGrowthCard(
    growth: AssetGrowthCalculator.Growth,
    modifier: Modifier = Modifier
) {
    Card(modifier = modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = "资产增值",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold
            )
            Spacer(modifier = Modifier.height(12.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceEvenly
            ) {
                GrowthMetric("本月新增", growth.monthDelta)
                GrowthMetric("今年新增", growth.yearDelta)
            }
            if (!growth.hasBaseline) {
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = "在「历史」页保存快照后，这里就能对比出本月 / 今年的增值",
                    style = MaterialTheme.typography.bodySmall,
                    color = AppTheme.colors.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun GrowthMetric(label: String, delta: Double?) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            text = delta?.toProfitDisplay("¥") ?: "—",
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold,
            color = delta?.profitColor() ?: AppTheme.colors.onSurface
        )
        Text(text = label, style = MaterialTheme.typography.labelSmall, color = AppTheme.colors.onSurfaceVariant)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AssetDistributionCard(
    assetsByType: Map<AssetType, List<Asset>>,
    totalAssets: Double
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = "资产分布",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold
            )
            Spacer(modifier = Modifier.height(16.dp))
            val entries = assetsByType.toList().sortedByDescending { it.second.sumOf { asset -> asset.totalValueCny } }
            if (entries.isEmpty() || totalAssets <= 0) {
                Text(
                    text = "暂无资产分布数据",
                    style = MaterialTheme.typography.bodyMedium,
                    color = AppTheme.colors.onSurfaceVariant
                )
            } else {
                // 正值合计作为占比基准：负余额（如借币/欠币的加密货币）是净负债，
                // 不应在资产分布里出现负百分比——金额标红、占比记为「负债」。
                // 设计上负余额加密货币计入总资产而非总负债，这里只修正展示口径，不重分类。
                val positiveTotal = entries.sumOf { it.second.sumOf { a -> a.totalValueCny }.coerceAtLeast(0.0) }
                // 用 FlowRow 而不是固定单行 Row：DistributionItem 是固定 width(70.dp)，
                // 5 种类型就是 350dp + 间距，窄屏（360dp 屏幕减去 32dp 内边距）直接放不下，
                // 最后 1~2 项被裁到屏幕外——用户看不到「虚拟货币/负债」的占比，还以为没这笔钱。
                // 换行后有几类就显示几类；SpaceEvenly 在每一行内部仍然均分，
                // 与原来单行时的视觉一致（参考 ui/components/import/ImportAccountField.kt 的写法）。
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceEvenly,
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    entries.forEach { (type, typeAssets) ->
                        val typeValue = typeAssets.sumOf { it.totalValueCny }
                        val isDebt = typeValue < 0
                        val typePercent = if (isDebt || positiveTotal <= 0) 0.0 else (typeValue / positiveTotal * 100)
                        DistributionItem(label = type.displayName, value = typeValue, percent = typePercent, isDebt = isDebt)
                    }
                }
            }
        }
    }
}

@Composable
fun DistributionItem(label: String, value: Double, percent: Double, isDebt: Boolean = false) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier.width(70.dp)
    ) {
        Text(text = label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = value.formatMoney(),
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.Medium,
            color = if (isDebt) AppTheme.colors.lossRed else MaterialTheme.colorScheme.onSurface
        )
        Text(
            text = if (isDebt) "负债" else "${percent.format(1)}%",
            style = MaterialTheme.typography.labelSmall,
            color = if (isDebt) AppTheme.colors.lossRed else MaterialTheme.colorScheme.primary
        )
    }
}

@Composable
fun EmptyAssetCard(onAddAsset: () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = AppTheme.colors.surfaceContainer)
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(32.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Icon(imageVector = Icons.Default.AccountBalance, contentDescription = null, modifier = Modifier.size(64.dp), tint = AppTheme.colors.onSurfaceVariant)
            Spacer(modifier = Modifier.height(16.dp))
            Text(text = "还没有添加任何资产", style = MaterialTheme.typography.titleMedium, color = AppTheme.colors.onSurface)
            Text(text = "点击下方按钮添加你的第一笔资产", style = MaterialTheme.typography.bodyMedium, color = AppTheme.colors.onSurfaceVariant)
            Spacer(modifier = Modifier.height(16.dp))
            Button(onClick = onAddAsset) {
                Icon(Icons.Default.Add, contentDescription = null)
                Spacer(modifier = Modifier.width(8.dp))
                Text("添加资产")
            }
        }
    }
}

@Composable
fun SortChip(currentSort: SortOrder, onSortChange: (SortOrder) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        AssistChip(
            onClick = { expanded = true },
            label = {
                Text(
                    text = when (currentSort) {
                        SortOrder.BY_TYPE -> "按类型"
                        SortOrder.BY_VALUE_DESC -> "金额↓"
                        SortOrder.BY_VALUE_ASC -> "金额↑"
                        SortOrder.BY_NAME -> "名称"
                    },
                    style = MaterialTheme.typography.labelSmall
                )
            },
            leadingIcon = {
                Icon(Icons.AutoMirrored.Filled.Sort, contentDescription = null, modifier = Modifier.size(16.dp))
            }
        )
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            SortOrder.entries.forEach { sort ->
                DropdownMenuItem(
                    text = {
                        Text(
                            text = when (sort) {
                                SortOrder.BY_TYPE -> "按类型"
                                SortOrder.BY_VALUE_DESC -> "金额从高到低"
                                SortOrder.BY_VALUE_ASC -> "金额从低到高"
                                SortOrder.BY_NAME -> "按名称"
                            }
                        )
                    },
                    onClick = { onSortChange(sort); expanded = false },
                    leadingIcon = {
                        if (currentSort == sort) {
                            Icon(Icons.Default.Check, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                        }
                    }
                )
            }
        }
    }
}

@Composable
private fun MetricLabel(label: String, value: String, valueStyle: androidx.compose.ui.text.TextStyle) {
    Text(text = label, style = MaterialTheme.typography.labelMedium, color = AppTheme.colors.onSurfaceVariant)
    Spacer(modifier = Modifier.height(8.dp))
    Text(text = value, style = valueStyle, fontWeight = FontWeight.Bold, color = AppTheme.colors.onSurface)
}

@Composable
private fun MetricColumn(label: String, value: String? = null, loading: Boolean = false) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(text = label, style = MaterialTheme.typography.labelSmall, color = AppTheme.colors.onSurfaceVariant)
        if (loading) {
            Spacer(modifier = Modifier.height(4.dp))
            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp, color = AppTheme.colors.primary)
        } else if (value != null) {
            Text(text = value, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, color = AppTheme.colors.onSurface)
        }
    }
}

@Composable
private fun StatusHint(text: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 4.dp, vertical = 8.dp)
            .background(AppTheme.colors.warning.copy(alpha = 0.1f), RoundedCornerShape(8.dp))
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(imageVector = Icons.Default.Info, contentDescription = null, tint = AppTheme.colors.warning, modifier = Modifier.size(14.dp))
        Spacer(modifier = Modifier.width(6.dp))
        Text(text = text, fontSize = 11.sp, color = AppTheme.colors.onSurfaceVariant)
    }
}

@Composable
private fun IncomeDisplay(annualIncome: Double, dividendLoading: Boolean) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(
            imageVector = Icons.AutoMirrored.Filled.TrendingUp,
            contentDescription = null,
            tint = AppTheme.colors.primary,
            modifier = Modifier.size(16.dp)
        )
        Spacer(modifier = Modifier.width(4.dp))
        Text(
            text = if (dividendLoading) {
                "预计年度收入：计算中"
            } else {
                // 与持仓页「年度分红 / 月均分红」同源同口径，位数也由 formatMoney 统一
                "预计年度收入 ${annualIncome.formatMoney()} · 月均 ${(annualIncome / 12).formatMoney()}"
            },
            style = MaterialTheme.typography.bodyMedium,
            color = AppTheme.colors.primary,
            fontWeight = FontWeight.Medium
        )
    }
}