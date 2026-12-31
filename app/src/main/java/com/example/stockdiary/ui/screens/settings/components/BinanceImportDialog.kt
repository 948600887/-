package com.example.stockdiary.ui.screens.settings.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.background
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.example.stockdiary.data.importer.BinanceImportService
import com.example.stockdiary.data.importer.estimatedValueCny
import com.example.stockdiary.data.importer.isLoanCollateralSymbol
import com.example.stockdiary.data.importer.isLoanDebtSymbol
import androidx.compose.ui.graphics.Color
import com.example.stockdiary.di.AppContainer
import com.example.stockdiary.ui.components.import.ImportAccountField
import com.example.stockdiary.ui.components.import.ImportCommitSummary
import com.example.stockdiary.ui.components.import.ImportCommittingStep
import com.example.stockdiary.ui.components.import.ImportErrorDialog
import com.example.stockdiary.ui.components.import.ImportPreviewBottomBar
import com.example.stockdiary.ui.components.import.ImportResultStep
import com.example.stockdiary.ui.components.import.ImportWizardScaffold
import com.example.stockdiary.ui.theme.AppTheme
import com.example.stockdiary.ui.viewmodels.BinanceImportViewModel
import com.example.stockdiary.utils.format
import com.example.stockdiary.utils.formatCryptoQuantity

/**
 * 同步币安资产全屏 Dialog：填密钥 → 拉取 → 预览核对 → 完成。
 *
 * 镜像 [com.example.stockdiary.ui.screens.settings.components.HoldingSnapshotDialog]
 * 的结构与状态机，区别只在第一步是填 API 密钥而不是选文件。孪生页面刻意共用
 * 一套布局套路，减少「两边各犯一遍同样的 bug」。
 *
 * 全屏外壳、错误弹窗、写入中与结果页已抽到
 * `com.example.stockdiary.ui.components.import` 公共骨架，这里只留来源特有步骤。
 *
 * ## 只读与安全提示
 *
 * 界面明确告诉用户：要的是**只读**密钥、App 不会动你的币、密钥只存本地。
 * 这不是免责声明——是让用户敢用这个功能的前提。
 */
@Composable
fun BinanceImportDialog(
    container: AppContainer,
    onDismiss: () -> Unit
) {
    val viewModel: BinanceImportViewModel = viewModel(
        factory = BinanceImportViewModel.factory(container)
    )
    val state by viewModel.uiState.collectAsStateWithLifecycle()

    ImportWizardScaffold(
        title = when (state.step) {
            BinanceImportViewModel.Step.INPUT -> "同步币安资产"
            BinanceImportViewModel.Step.FETCHING -> "正在拉取…"
            BinanceImportViewModel.Step.PREVIEW -> "核对币安持仓"
            BinanceImportViewModel.Step.COMMITTING -> "正在导入…"
            BinanceImportViewModel.Step.RESULT -> "导入完成"
        },
        onDismiss = onDismiss,
        onReset = viewModel::reset,
        bottomBar = {
            if (state.step == BinanceImportViewModel.Step.PREVIEW) {
                ImportPreviewBottomBar(
                    resetText = "重填",
                    unit = "项",
                    pendingCount = state.preview?.pendingCount ?: 0,
                    onReset = viewModel::reset,
                    onCommit = viewModel::commit
                )
            }
        }
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            // 落盘失败不阻断本次导入，但必须留在界面上（失败在 INPUT/PREVIEW 都可能发生）
            state.credentialWarning?.let { message ->
                Card(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 8.dp),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.35f)
                    )
                ) {
                    Text(
                        message,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        modifier = Modifier.padding(12.dp)
                    )
                }
            }

            Box(modifier = Modifier.weight(1f)) {
                when (state.step) {
                    BinanceImportViewModel.Step.INPUT ->
                        BinanceInputStep(state = state, viewModel = viewModel)

                    BinanceImportViewModel.Step.FETCHING -> BinanceFetchingStep()

                    BinanceImportViewModel.Step.PREVIEW ->
                        BinancePreviewStep(state, viewModel)

                    BinanceImportViewModel.Step.COMMITTING -> ImportCommittingStep()

                    BinanceImportViewModel.Step.RESULT -> ImportResultStep(
                        summary = ImportCommitSummary(
                            inserted = state.result?.inserted ?: 0,
                            updated = state.result?.updated ?: 0,
                            skipped = state.result?.skipped ?: 0,
                            // 币安结果没有「同名不唯一」冲突概念
                            conflicts = 0,
                            extraNote = "新导入的加密货币现价留空，去「持仓」页刷新一次行情就会显示市值。"
                        ),
                        unit = "项"
                    )
                }
            }
        }
    }

    state.error?.let { message ->
        ImportErrorDialog(
            title = "没能同步",
            message = message,
            onDismiss = { viewModel.clearError() }
        )
    }
}

// ---------------- 第一步：填密钥 ----------------

@Composable
private fun BinanceInputStep(
    state: BinanceImportViewModel.UiState,
    viewModel: BinanceImportViewModel
) {
    val focusManager = LocalFocusManager.current
    // Secret 默认掩码；这个显隐只在本地决定，不进 ViewModel（同 HoldingSnapshot 的识别原文思路）
    var secretVisible by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier.fillMaxSize().padding(24.dp).verticalScroll(rememberScrollState()),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        // 只读 + 安全说明。放在最上面，让用户填密钥前先知道这是干嘛的、密钥会去哪
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f)
            )
        ) {
            Row(modifier = Modifier.padding(12.dp)) {
                Icon(
                    Icons.Default.Lock,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(Modifier.width(8.dp))
                Column {
                    Text(
                        "只读拉取你的币安现货持仓，按代码合并进加密资产。",
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.Medium
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "App 只用它查询余额，不能下单、不能提币。密钥只存在本机，" +
                            "请使用开启了「读取」权限、关闭了「交易/提币」权限的 API Key。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }

        if (viewModel.isPlaintextStorage) {
            Spacer(Modifier.height(12.dp))
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.35f)
                )
            ) {
                Row(modifier = Modifier.padding(12.dp)) {
                    Icon(
                        Icons.Default.Warning,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        if (viewModel.needsCredentialReentry) {
                            "本设备不支持加密存储，且没有找到此前保存的密钥，请重新填写 API Key 与 Secret。" +
                                "重新保存后将明文存在本机，已 root 的设备可读。"
                        } else {
                            "本设备不支持加密存储，币安密钥将以明文保存在本机。已 root 的设备可读，" +
                                "建议仅在可信环境使用，或尽快更换支持加密存储的设备。"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onErrorContainer
                    )
                }
            }
        }

        Spacer(Modifier.height(20.dp))

        if (state.fetching) {
            CircularProgressIndicator()
            Spacer(Modifier.height(16.dp))
            Text("正在拉取账户余额…", style = MaterialTheme.typography.bodyLarge)
            Spacer(Modifier.height(8.dp))
            Text(
                "通常只要一两秒",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        } else {
            OutlinedTextField(
                value = state.apiKey,
                onValueChange = viewModel::onApiKeyChange,
                label = { Text("API Key") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next)
            )
            Spacer(Modifier.height(12.dp))
            OutlinedTextField(
                value = state.apiSecret,
                onValueChange = viewModel::onApiSecretChange,
                label = { Text("API Secret") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
                // Secret 掩码显示，并可临时显形核对（币安 Secret 很长，抄错一位就签名失败）
                visualTransformation = if (secretVisible) {
                    VisualTransformation.None
                } else {
                    PasswordVisualTransformation()
                },
                trailingIcon = {
                    IconButton(onClick = { secretVisible = !secretVisible }) {
                        Icon(
                            if (secretVisible) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                            contentDescription = if (secretVisible) "隐藏 Secret" else "显示 Secret"
                        )
                    }
                },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { focusManager.clearFocus() })
            )
            Spacer(Modifier.height(20.dp))
            Button(
                onClick = viewModel::fetch,
                enabled = state.canFetch,
                modifier = Modifier.fillMaxWidth()
            ) {
                Icon(
                    Icons.Default.CloudDownload,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(Modifier.width(8.dp))
                Text("拉取持仓")
            }

            if (state.apiKey.isBlank() || state.apiSecret.isBlank()) {
                Spacer(Modifier.height(8.dp))
                Text(
                    "请填写 API Key 与 Secret 后拉取。已保存过的密钥会在进入时自动填好。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center
                )
            }
        }
    }
}

// ---------------- 拉取中 ----------------

@Composable
private fun BinanceFetchingStep() {
    Column(
        modifier = Modifier.fillMaxSize(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        CircularProgressIndicator()
        Spacer(Modifier.height(16.dp))
        Text("正在拉取…", style = MaterialTheme.typography.bodyLarge)
    }
}

// ---------------- 第二步：预览核对 ----------------

@Composable
private fun BinancePreviewStep(
    state: BinanceImportViewModel.UiState,
    viewModel: BinanceImportViewModel
) {
    val preview = state.preview ?: return
    // 同一份 priceOf 既用于「是否被过滤」也用于每行市值显示
    val priceOf: (String) -> Double? = { state.prices[it] }

    // 预览顶部总览：预估市值 + 待估值项数（拿不到价的那批保留而非丢弃，单独点出来，
    // 免得用户以为漏算）。稳定币/LD 稳定币壳按 1 美元计，不计入「待估值」。
    val pricedRows = preview.items.map { it to estimatedValueCny(it.name, it.quantity, priceOf) }
    val totalCny = pricedRows.sumOf { (_, v) -> v ?: 0.0 }
    val unknownCount = pricedRows.count { (_, v) -> v == null }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f)
                )
            ) {
                Column(modifier = Modifier.padding(12.dp)) {
                    Text(
                        "共读到 ${preview.items.size} 项持仓",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(
                        buildString {
                            append("新增 ${preview.newItems.size} · 覆盖 ${preview.updatedItems.size} · ")
                            append("未变 ${preview.unchangedItems.size}")
                            if (preview.conflictItems.isNotEmpty()) {
                                append(" · 待处理 ${preview.conflictItems.size}")
                            }
                        },
                        style = MaterialTheme.typography.bodySmall
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        buildString {
                            append("预估市值 ≈ ¥${totalCny.format(2)}")
                            if (unknownCount > 0) append("（含 $unknownCount 项待估值）")
                        },
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.Medium
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "覆盖只改数量，不会动你已经整理过的名称和账户。" +
                            "新资产的现价留空，导入后要点「持仓」页的刷新才会显示市值。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }

        // 多账户冲突：必须说清为什么跳过，否则用户只看到这行没进去、以为是解析失败
        if (preview.conflictItems.isNotEmpty()) {
            item {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.35f)
                    )
                ) {
                    Row(modifier = Modifier.padding(12.dp)) {
                        Icon(
                            Icons.Default.Warning,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.error,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            "${preview.conflictItems.joinToString("、") { it.symbol }} 在库里有多条" +
                                "同名持仓（分属不同账户），币安只给一个总量且合计对不上 → 已跳过不动，" +
                                "请在持仓页手动合并或删除多余的。",
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                }
            }
        }

        // 部分行解析失败：列表非空时也要说，否则用户以为导入完整，少掉的仓位无从发现
        state.balanceSkipWarning?.let { warning ->
            item {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.35f)
                    )
                ) {
                    Row(modifier = Modifier.padding(12.dp)) {
                        Icon(
                            Icons.Default.Warning,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.error,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(warning, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }

        // 理财没拉全时明确告知：否则用户只会看到总资产比对账单少一块，却找不到原因
        state.earnWarning?.let { warning ->
            item {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.35f)
                    )
                ) {
                    Row(modifier = Modifier.padding(12.dp)) {
                        Icon(
                            Icons.Default.Info,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.error,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(warning, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }

        // 借币负债没拉全时明确告知：否则用户只会看到总资产比对账单高一块（没扣负债），却找不到原因
        state.loanWarning?.let { warning ->
            item {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.35f)
                    )
                ) {
                    Row(modifier = Modifier.padding(12.dp)) {
                        Icon(
                            Icons.Default.Info,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.error,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(warning, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }

        // 借币（含抵押）成功拉到时：明确告知已把抵押资产与负债都计入，
        // 直接回答「抵押资产为什么没出现在导入里」——它已作为持仓出现，净资产按币安净额口径。
        // 用锁图标呼应「抵押资产被币安锁定」的语义（与顶部只读说明的锁图标同族）。
        state.loanNote?.let { note ->
            item {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.35f)
                    )
                ) {
                    Row(modifier = Modifier.padding(12.dp)) {
                        Icon(
                            Icons.Default.Lock,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.tertiary,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(note, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }

        item {
            ImportAccountField(
                account = state.account,
                knownAccounts = state.knownAccounts,
                onAccountChange = viewModel::onAccountChange,
                placeholder = "不填则记为「币安」"
            )
        }

        item {
            Text(
                "逐条核对",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold
            )
        }

        items(preview.items, key = { it.symbol }) { item ->
            BinancePreviewItemRow(item, priceOf)
        }
    }
}

@Composable
private fun BinancePreviewItemRow(
    item: BinanceImportService.PreviewItem,
    priceOf: (String) -> Double?
) {
    // 借币负债 / 抵押资产在预览里是带 #loan / #collateral 后缀的独立 symbol，
    // 不与同币种现货合并抵消——这里据此打标签，让用户一眼看到「负债」和「抵押」。
    val isLoanDebt = isLoanDebtSymbol(item.symbol)
    val isCollateral = isLoanCollateralSymbol(item.symbol)

    val (statusText, statusColor) = when (item.status) {
        BinanceImportService.ItemStatus.NEW -> "新增" to AppTheme.colors.profitGreen
        BinanceImportService.ItemStatus.UPDATE ->
            // 数量固定 8 位（formatCryptoQuantity）：旧口径的 formatTrim 会把尾随 0 去掉，
            // 于是「覆盖 0 → 0.00000299」与「覆盖 0 → 127.13507288」看着位数不一样，
            // 用户会以为小数位被截断了。币安持仓全是加密货币，这里整屏统一 8 位。
            "覆盖 ${item.existing?.balance?.formatCryptoQuantity() ?: 0.0.formatCryptoQuantity()} → ${item.quantity.formatCryptoQuantity()}" to
                MaterialTheme.colorScheme.tertiary
        BinanceImportService.ItemStatus.UNCHANGED -> "未变" to MaterialTheme.colorScheme.onSurfaceVariant
        BinanceImportService.ItemStatus.CONFLICT -> "待你处理" to AppTheme.colors.lossRed
    }

    // 估算人民币市值：拿不到价显示「—」（这类资产会被保留，不会被过滤）
    val valueCny = estimatedValueCny(item.name, item.quantity, priceOf)

    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(12.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                // name 是基础资产名（BTC），symbol 是交易对（BTCUSDT）——
                // 两个都显示：前者好认，后者是真正落库/取价的代码
                // LD 理财/锁仓壳已剥前缀、与现货合并成一行，不再单独打「理财/锁仓」标；
                // 仅借币负债 / 抵押资产分别打「借币」「抵押」标，避免被误读成普通持仓
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(item.name, fontWeight = FontWeight.Medium)
                    if (isLoanDebt) {
                        Spacer(Modifier.width(6.dp))
                        // 负债用红（与 AssetCards 的 isDebt→lossRed 同一语义）：红=应还/减少
                        BinanceKindTag("借币", AppTheme.colors.lossRed, AppTheme.colors.lossRed.copy(alpha = 0.16f))
                    }
                    if (isCollateral) {
                        Spacer(Modifier.width(6.dp))
                        BinanceKindTag("抵押", MaterialTheme.colorScheme.tertiary, MaterialTheme.colorScheme.tertiaryContainer)
                    }
                }
                Text(
                    item.symbol,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Column(horizontalAlignment = Alignment.End) {
                // 借币负债是负数，用红突出「这是欠币安的」；抵押/普通资产用默认色。
                // 数量固定 8 位（formatCryptoQuantity），与上方「覆盖 A → B」同口径
                Text(
                    item.quantity.formatCryptoQuantity(),
                    fontWeight = FontWeight.Bold,
                    color = if (isLoanDebt) AppTheme.colors.lossRed else MaterialTheme.colorScheme.onSurface
                )
                Text(
                    valueCny?.let { "≈ ¥${it.format(2)}" } ?: "市值 —",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(statusText, style = MaterialTheme.typography.bodySmall, color = statusColor)
            }
        }
    }
}

/**
 * 预览行里的小标签（锁仓 / 借币 / 抵押）。
 *
 * @param textColor 文字色（语义色：红色=负债、tertiary=锁仓/抵押）
 * @param bgColor   底纹色（语义色的低透明度版本，避免实色块太刺眼）
 */
@Composable
private fun BinanceKindTag(text: String, textColor: Color, bgColor: Color) {
    Text(
        text,
        style = MaterialTheme.typography.labelSmall,
        color = textColor,
        modifier = Modifier
            .background(bgColor, MaterialTheme.shapes.extraSmall)
            .padding(horizontal = 6.dp, vertical = 2.dp)
    )
}
