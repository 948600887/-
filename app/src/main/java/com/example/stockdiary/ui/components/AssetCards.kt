package com.example.stockdiary.ui.components

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.stockdiary.ui.theme.*
import androidx.compose.foundation.clickable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Savings
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.stockdiary.data.importer.isLoanDebtSymbol
import com.example.stockdiary.data.importer.stripLoanSuffix
import com.example.stockdiary.database.Asset
import com.example.stockdiary.database.AssetType
import com.example.stockdiary.di.LocalAppContainer
import com.example.stockdiary.utils.ExchangeRateManager
import com.example.stockdiary.utils.StockCodeManager
import com.example.stockdiary.utils.format
import com.example.stockdiary.utils.formatMoney
import com.example.stockdiary.utils.CRYPTO_DECIMALS
import com.example.stockdiary.utils.formatCryptoQuantity
import com.example.stockdiary.utils.formatTrim
import com.example.stockdiary.utils.pricePrecisionFor
import com.example.stockdiary.utils.quantityPrecisionFor
import com.example.stockdiary.utils.totalValueCny

/** 参与行情同步、因而可能带上「上次更新未成功」提示的资产类型。 */
private val QUOTE_ASSET_TYPES = setOf(AssetType.STOCK, AssetType.FUND, AssetType.CRYPTO)

@Composable
fun PortfolioOverviewCard(
    totalAssets: Double,
    totalLiabilities: Double,
    netAssets: Double,
    estimatedAnnualDividend: Double,
    isDividendLoading: Boolean,
    dividendStatus: String?,
    assetCount: Int,
    /** 被显示开关藏起来的资产条数；>0 时在标题行如实标出（列表项数 ≠ 总资产口径） */
    hiddenAssetCount: Int = 0
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = AppTheme.colors.primaryContainer)
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("总资产", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, color = AppTheme.colors.onSurface)
                Text(
                    // 总资产是全量口径（与资产页、每日快照一致），列表只显示其中一部分时
                    // 必须说清楚，否则用户拿列表逐项加总会对不上顶部这个数字
                    if (hiddenAssetCount > 0) "$assetCount 项 · 另有 $hiddenAssetCount 项已隐藏" else "$assetCount 项",
                    style = MaterialTheme.typography.bodySmall,
                    color = AppTheme.colors.onSurfaceVariant
                )
            }
            Spacer(modifier = Modifier.height(8.dp))
            Text(totalAssets.formatMoney(), style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold, color = AppTheme.colors.onSurface)
            // 有负债时净资产比总资产更值得看，别让用户自己心算
            if (totalLiabilities > 0) {
                Spacer(modifier = Modifier.height(6.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text("净资产 ${netAssets.formatMoney()}", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium, color = AppTheme.colors.onSurface)
                    // 原来负债用的是 profitGreen：本 App 里绿色 = 跌/负，看上去像"负债在跌"，
                    // 语义是反的。改成 error 色（Material 里代表需要注意的负面数值）。
                    Text("负债 ${totalLiabilities.formatMoney()}", style = MaterialTheme.typography.bodyMedium, color = AppTheme.colors.error)
                }
            }
            Spacer(modifier = Modifier.height(12.dp))
            HorizontalDivider(color = AppTheme.colors.outline.copy(alpha = 0.3f))
            Spacer(modifier = Modifier.height(12.dp))
            // 抓取期间照常显示旧值，不用「计算中」把屏幕占住——
            // 缓存命中时根本不抓，冷启动那一下也会有旧值可看
            // 精度口径：以前这里用了 format(0)（"¥1234"），而资产页同一份"年度收入"
            // 用的是 format(2)（"¥1234.56"）。同一个数字在两个标签页位数不同，用户左右
            // 一切就以为算错了。统一走 formatMoney()（一律 2 位），两处就对得上了。
            val dividendText = when {
                isDividendLoading && estimatedAnnualDividend <= 0.0 -> "计算中"
                estimatedAnnualDividend > 0.0 -> estimatedAnnualDividend.formatMoney()
                else -> "-"
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceEvenly
            ) {
                PortfolioMetricColumn("年度分红", dividendText, isDividendLoading && estimatedAnnualDividend <= 0.0)
                PortfolioMetricColumn("月均分红", if (estimatedAnnualDividend > 0) (estimatedAnnualDividend / 12).formatMoney() else "-", false)
                PortfolioMetricColumn(dividendStatus ?: "持有", if (dividendStatus != null) "" else "$assetCount", isDividendLoading && dividendStatus != null)
            }
        }
    }
}

/**
 * 市场大区头（场内 / 场外 / 其他）。比账户头更醒目，让两批来源一眼分开。
 *
 * 分组依据是 symbol 形态（`fund_` 前缀 = 场外份额，`sh`/`sz`/`bj` = 场内），
 * 不是账户名——账户名是用户自己填的，两次导入填同一个名字就会混在一起。
 *
 * ## 批量选择态下的「整组勾选」
 *
 * [selectionMode] 为真时左侧出现一个**三态**勾选框（全选 / 部分选中 / 未选），
 * 点它可以整组选中或取消。上次重复录入了 ~200 条加密资产，用户只能一条条点过去
 * 删 —— 那正是这里加勾选框的原因。成员包含**收起状态下看不见的**那些，
 * 与本头显示的「N 项」同源 —— 头上的数字就是勾下去的条数，不多不少。
 *
 * 勾选框是独立点击区，卡片本体仍然是展开/收起，两者互不干扰。
 */
@Composable
fun MarketHeaderCard(
    label: String,
    assetCount: Int,
    totalValue: Double,
    isExpanded: Boolean,
    expandKey: String,
    onToggleExpand: (String) -> Unit,
    selectionMode: Boolean = false,
    /** 整组三态：组内全选=[ToggleableState.On]，部分选中=Indeterminate，全未选=Off */
    selectionState: ToggleableState = ToggleableState.Off,
    /** 整组勾选/取消；成员集合与勾选语义由调用方决定（见 PortfolioScreen.groupMembers） */
    onToggleSelection: () -> Unit = {}
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = AppTheme.colors.primaryContainer)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().clickable(onClick = { onToggleExpand(expandKey) }).padding(16.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (selectionMode) {
                TriStateCheckbox(
                    state = selectionState,
                    onClick = onToggleSelection,
                    modifier = Modifier.padding(end = 8.dp)
                )
            }
            Column {
                Text(
                    label,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = AppTheme.colors.onSurface
                )
                Text("$assetCount 项", style = MaterialTheme.typography.bodySmall, color = AppTheme.colors.onSurfaceVariant)
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    totalValue.formatMoney(),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = AppTheme.colors.onSurface
                )
                Spacer(modifier = Modifier.width(8.dp))
                Icon(
                    imageVector = if (isExpanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                    contentDescription = if (isExpanded) "收起" else "展开",
                    tint = AppTheme.colors.onSurfaceVariant
                )
            }
        }
    }
}

/**
 * 账户分组头。**只渲染头部**，资产行由外层 LazyColumn 直接渲染。
 *
 * 这里曾经把该账户下的资产也用 Column + forEach 一起渲染，结果 LazyColumn 的懒加载
 * 完全失效——它只对自己的直接子项生效。持仓上百只时，一个账户就是上百个 Card
 * 一次性全部组合，首屏必然卡死。现在拍扁后每一项都是 LazyColumn 的直接子项。
 */
@Composable
fun AccountHeaderCard(
    account: String,
    assetCount: Int,
    totalValue: Double,
    isExpanded: Boolean,
    expandKey: String,
    onToggleExpand: (String) -> Unit,
    selectionMode: Boolean = false,
    /** 整组三态，语义与 [MarketHeaderCard] 相同 */
    selectionState: ToggleableState = ToggleableState.Off,
    /** 整组勾选/取消 */
    onToggleSelection: () -> Unit = {}
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = AppTheme.colors.surfaceContainer)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().clickable(onClick = { onToggleExpand(expandKey) }).padding(16.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            // 二级头的整组勾选：比如只想删掉某个券商账户下的全部标的
            if (selectionMode) {
                TriStateCheckbox(
                    state = selectionState,
                    onClick = onToggleSelection,
                    modifier = Modifier.padding(end = 8.dp)
                )
            }
            // 账户名是可压缩的那一侧：券商导入的账户名可以很长（"华泰证券-融资融券账户"），
            // 以前这里没有 weight，Row 会先按它想要的最大宽度去量，结果把右侧金额挤出卡片。
            // 现在文本侧 weight(1f) 先让位给金额，截断也只截文字、不截数字。
            Column(modifier = Modifier.weight(1f)) {
                SingleLineText(
                    account,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold
                )
                Text("$assetCount 项", style = MaterialTheme.typography.bodySmall, color = AppTheme.colors.onSurfaceVariant)
            }
            // 金额侧不加 weight：先按自身宽度量，永远完整显示
            Column(horizontalAlignment = Alignment.End) {
                Text(totalValue.formatMoney(), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, color = AppTheme.colors.onSurface)
            }
            Icon(
                imageVector = if (isExpanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                contentDescription = if (isExpanded) "收起" else "展开",
                tint = AppTheme.colors.onSurfaceVariant
            )
        }
    }
}

/**
 * 一只资产的列表行：持仓页与搜索弹窗**共用这一个实现**。
 *
 * 以前搜索弹窗里另有一份 `SearchAssetItem`，结构完全相同但已经漂移：少了到期日显示、
 * 没有批量选择态、价格的几种状态（退市 / 币安不可达 / 待更新）又抄了一遍。
 * 现在搜索那边直接复用本组件，改价格口径只改一处。
 *
 * @param onToggleSelection 批量选择态下勾选/取消；不需要选择功能的调用方可以不传
 */
@Composable
fun StockAssetItem(
    asset: Asset,
    onClick: (Long) -> Unit,
    onDividendClick: (Long) -> Unit,
    selectionMode: Boolean = false,
    isSelected: Boolean = false,
    onToggleSelection: (Long) -> Unit = {}
) {
    val isLiability = asset.type.isLiability
    val currentPrice = asset.currentPrice
    // 精度口径单点定义（utils/Extensions.pricePrecisionFor）：加减仓弹窗以前硬编成恒 3 位，
    // 同一只股票列表显示 12.34、弹窗显示 12.340，现在三处共用同一套判定
    val pricePrecision = pricePrecisionFor(asset.type, asset.symbol)
    val unitLabel = if (asset.type == AssetType.STOCK) "股" else "份"
    // 订阅汇率版本：外币标的的「¥」折算在汇率刷新后立即跟着变，不再停留在旧汇率
    rememberExchangeRateRevision()

    Card(
        modifier = Modifier.fillMaxWidth().clickable(onClick = { onClick(asset.id) }),
        shape = RoundedCornerShape(8.dp),
        colors = CardDefaults.cardColors(
            containerColor = if (isSelected) AppTheme.colors.primaryContainer.copy(alpha = 0.4f) else AppTheme.colors.surfaceContainerLow
        )
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(12.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (selectionMode) {
                Checkbox(
                    checked = isSelected,
                    onCheckedChange = { onToggleSelection(asset.id) },
                    modifier = Modifier.padding(end = 8.dp)
                )
            }
            Column(modifier = Modifier.weight(1f)) {
                // 资产名是可压缩的一侧：基金名动辄二十几个字，以前只写了 maxLines=1
                // （默认 Clip，从中间硬切、没有省略号），现在统一走 SingleLineText
                SingleLineText(
                    asset.name,
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.SemiBold
                )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                // 抵押/借币行的 symbol 带 #collateral / #loan 后缀（库内稳定唯一键，保证重复导入命中同一行），
                // 但展示时已有中文「抵押」「借币」标签，裸英文后缀既冗余又会让这行被拉长、
                // 把末尾的「数量」挤到右侧市值文字下面盖住（2026-10-31 排查：XAUT 抵押行数量看不见）。
                // 这里剥掉后缀只显示交易对，并给单行省略号兜底，任何长基础代码都不会再溢出隐藏数量。
                asset.symbol?.let { rawSymbol ->
                    SingleLineText(
                        stripLoanSuffix(rawSymbol),
                        modifier = Modifier.weight(1f, fill = false),
                        style = MaterialTheme.typography.bodySmall,
                        color = AppTheme.colors.onSurfaceVariant
                    )
                    Text("•", style = MaterialTheme.typography.bodySmall, color = AppTheme.colors.onSurfaceVariant)
                }
                    // 负债没有「持仓数量」的概念，balance 就是欠多少钱。
                    // 加密货币数量**固定 8 位小数**（formatCryptoQuantity，保留尾随 0）：
                    // 以前走 formatTrim(CRYPTO_DECIMALS) 会 trim 掉尾随 0，同一列里
                    // 0.0006068（7 位）与 127.13507288（8 位）看着像精度不一致——
                    // 用户报的「为什么有些显示到 8 位、有些没有」就是它。价格不走这里
                    // （价格仍 trim，67000.12000000 更难读）。
                    // 其余类型统一走 quantityPrecisionFor（股票 0 位、基金/其它 2 位）：
                    // 旧写法对非加密一律 format(0)，基金份额 100.5 会被显示成 100/101，
                    // 与详情页 format(2) 的口径不一致，用户据此加减仓会判断错。
                    Text(
                        if (isLiability) "负债"
                        else if (asset.type == AssetType.CRYPTO) "${asset.balance.formatCryptoQuantity()}$unitLabel"
                        else "${asset.balance.format(quantityPrecisionFor(asset.type, asset.symbol))}$unitLabel",
                        style = MaterialTheme.typography.bodySmall, color = AppTheme.colors.onSurfaceVariant
                    )
                    // 理财/锁仓不再单独打标签：活期与现货本就是同一底层资产、已合并成一行，
                    // 仅借币/抵押（下方）保留标签，避免误导。

                    // 借币负债以 #loan 后缀独立成行（2026-10-30 起不再并入同币种现货），
                    // 否则用户会对着一条负数孤单的 USDT 不知道它是什么。
                    // 抵押行（#collateral）不再打「抵押」标：它已经在展示层并回同币种的
                    // 普通持仓行（见 PortfolioScreen.mergeLoanCollateralHoldings），
                    // 那个标签以前挤在副标题里、紧挨着单价，看着像「抵押 ¥24778」的额度。
                    val loanLabel = asset.symbol?.let {
                        if (isLoanDebtSymbol(it)) "借币" else null
                    }
                    if (loanLabel != null) {
                        Text("•", style = MaterialTheme.typography.bodySmall, color = AppTheme.colors.onSurfaceVariant)
                        Text(
                            loanLabel,
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.SemiBold,
                            color = AppTheme.colors.lossRed
                        )
                    }
                }
            }
            // 行情提示只看「上一次刷新该资产的结果」，不再显示「N小时前 / N天前更新」。
            // lastSyncFailed 仅由同步编排器在**真失败**时置位（断网无可用缓存、服务端/解析错误等），
            // 熔断、不可交易、停牌、退市跳过、缓存过期等「跳过」一律不算失败；成功落价即清除。
            // 读 StateFlow 而不是读 Asset 字段：该状态是轻量持久层（见 AssetSyncFailureStore），
            // 不占 Room 列、不需要迁移；收藏集变化会精确触发本卡片重组。
            val lastSyncFailed = asset.id in
                LocalAppContainer.current.assetSyncFailureStore.failedAssetIds.collectAsStateWithLifecycle().value
            // 币安主机级熔断期间（连不上币安公开行情）要给一个
            // 区别于「价格待更新」的提示：前者是网络/主机问题，后者可能是数据源缺数据。
            // 随生命周期订阅 StateFlow：熔断进入/解除的瞬间标签就刷新，不再依赖「下一轮同步后顺手重组」
            // （旧实现读一次性 volatile 快照，值变了不会触发重组）。
            // 它只读状态、不驱动熔断状态机（请求闸门是 tryAcquireProbe 的职责）。
            // 经 AssetQuoteRepository 收口，UI 不再直接 import network 层（审计 H1）。
            val binanceUnavailable = LocalAppContainer.current.assetQuoteRepository
                .binanceUnavailable.collectAsStateWithLifecycle().value
            val priceText = when {
                isLiability -> "待偿还"
                // 价格是原币口径（与 totalValue 同币种），而同行市值是折算后人民币。
                // 不过这道换算直接套 ¥，USD 加密货币会把 $67,000 显示成 ¥67,000
                // （真实约 ¥48 万）——与详情页 AssetDetailScreen:180 同一口径
                currentPrice != null ->
                    if (asset.type == AssetType.CRYPTO)
                        "¥" + ExchangeRateManager.toCny(currentPrice, asset.currency).formatTrim(CRYPTO_DECIMALS)
                    else
                        ExchangeRateManager.toCny(currentPrice, asset.currency).formatMoney(digits = pricePrecision)
                // 退市标记必须和同步链路的判断同口径：只有 STOCK 才可能走老三板兜底。
                // 400xxx/420xxx 与天天基金场外代码段重叠——手动录入的 400030/420102
                // 规范成 bj400030/bj420102 后仍是 FUND，这里若只看 symbol 会误标「退市」。
                asset.type == AssetType.STOCK && StockCodeManager.isDelistedForSync(asset.symbol) -> "退市"
                asset.type == AssetType.CRYPTO && binanceUnavailable -> "币安暂不可达"
                else -> "价格待更新"
            }
            // 金额列**不加 weight**（见 SingleLineText 的用法约定）：
            // 名称和金额都 weight(1f) 时两者同权争夺剩余宽度，长基金名会把
            // ¥1,234,567.89 挤成两行「¥1,234,5 / 67.89」——金额被折行比名字被省略严重得多。
            // 这里的取舍与全项目一致：文字可以省略号，金额一个字符都不能少。
            // maxLines=1 兜住极端情况（超长金额 + 大字号无障碍设置）也不折行。
            Column(horizontalAlignment = Alignment.End) {
                // 负债行按「欠多少」取正数展示：借币以负余额存储，直接透出会变成
                // 「-¥12,000」，组内/组间看起来像负资产，与「负债合计取正」的口径也不一致。
                val displayValue =
                    if (isLiability) kotlin.math.abs(asset.totalValueCny) else asset.totalValueCny
                Text(displayValue.formatMoney(), style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.SemiBold, color = AppTheme.colors.onSurface, maxLines = 1)
                Text(
                    // 状态词（「价格待更新」「退市」「币安暂不可达」）保持原样，不再拼任何相对时间。
                    priceText,
                    style = MaterialTheme.typography.bodySmall,
                    color = AppTheme.colors.onSurfaceVariant,
                    fontWeight = FontWeight.Medium
                )
                // 只有「这次刷新确实失败」才出现；成功后自动消失。
                // 与「价格旧」无关：价格三天没变但每次刷新都成功时，这里不会出现任何提示。
                // 类型闸：存款/负债不参与行情同步；若资产被改成这些类型，旧失败标记不应再露出。
                if (lastSyncFailed && asset.type in QUOTE_ASSET_TYPES) {
                    Text(
                        "上次更新未成功",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error,
                        fontWeight = FontWeight.Medium
                    )
                }
                if (asset.millionCopiesIncome != null) {
                    Text("万份收益 ${asset.millionCopiesIncome.format(4)}",
                        style = MaterialTheme.typography.bodySmall, color = AppTheme.colors.onSurfaceVariant)
                }
                // 到期日：存款/贷款/信用卡等固定期限资产才有，但统一「有值就显示」
                asset.dueDate?.let {
                    Text("到期日 $it",
                        style = MaterialTheme.typography.bodySmall, color = AppTheme.colors.onSurfaceVariant)
                }
            }
            // 分红入口只对能分红的类型（股票 / 基金）有意义；存款没有代码、加密无分红口径，
            // 露出来点开只会得到「无有效代码」空弹窗（与详情页分红信息卡条件保持一致）。
            if (!selectionMode && (asset.type == AssetType.STOCK || asset.type == AssetType.FUND)) {
                // 触摸目标从 32dp 放大到 40dp：这是每行都要点的次高频入口，32dp 明显偏小，
                // 而且紧贴卡片右缘容易点空。图标同步放大到 20dp，右侧留 4dp 不让按钮贴边。
                IconButton(onClick = { onDividendClick(asset.id) }, modifier = Modifier.size(40.dp)) {
                    Icon(
                        Icons.Filled.Savings,
                        contentDescription = "查看「${asset.name}」的分红",
                        tint = AppTheme.colors.primary,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun PortfolioMetricColumn(label: String, value: String, isLoading: Boolean) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        if (isLoading) {
            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp, color = AppTheme.colors.primary)
        } else {
            Text(value, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, color = AppTheme.colors.onSurface)
        }
        Text(label, style = MaterialTheme.typography.labelSmall, color = AppTheme.colors.onSurfaceVariant)
    }
}
