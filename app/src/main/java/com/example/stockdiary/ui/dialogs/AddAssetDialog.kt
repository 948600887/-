package com.example.stockdiary.ui.dialogs

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.example.stockdiary.database.Asset
import com.example.stockdiary.database.AssetType
import com.example.stockdiary.di.LocalAppContainer
import com.example.stockdiary.ui.components.DialogSectionHeader
import com.example.stockdiary.utils.StockCodeManager
import com.example.stockdiary.utils.StockCodeManager.CodeCategory

/**
 * 添加资产弹窗。
 *
 * 原先是一个 660 行的巨型 composable（状态 + 代码查询 + 11 个字段 + 提交全挤在一起）。
 * 现在这里只负责四件事：**表单状态**、**代码自动识别查询**、**焦点链**、**布局组装**；
 * 具体字段构件见 [AddAssetForm.kt]，构造与校验分别在
 * [buildAssetFromInput] / [validateAssetInput]（都是纯函数，可单测）。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AddAssetDialog(
    onDismiss: () -> Unit,
    onConfirm: (Asset) -> Unit,
    existingAccounts: List<String> = emptyList(),
    /**
     * 现有资产列表，用于检测「该账户已有同名持仓」并提示累加/覆盖语义（#2）。
     * 不阻断保存，只给一句提醒，避免用户无意识地重复建仓。
     */
    existingAssets: List<Asset> = emptyList()
) {
    // 行情/基金查询收口层（审计 H1：UI 不再直接调 network 层）。
    // 状态机自己持有端口，这里只负责把真实实现塞进去。
    val container = LocalAppContainer.current
    // 弹窗开关宿主是 rememberSaveable（重建后会重开弹窗）：表单状态也必须是 saveable，
    // 否则旋屏后同一个弹窗以空表单重新打开，用户填了半天的字段全部消失。
    // 只保存用户输入草稿，行情结果由重建后首帧的代码查询重新拉取。
    val stateQuotes = remember(container) { AssetQuoteLookupAdapter(container.assetQuoteRepository) }
    val statePrefs = remember(container) { FormPreferencesAdapter(container.dashboardPreferencesManager) }
    val state = rememberSaveable(saver = addAssetFormStateSaver(stateQuotes, statePrefs)) {
        AddAssetFormState(quotes = stateQuotes, prefs = statePrefs)
    }
    // 单向数据流：Composable 只读快照，所有写入都走 state.onXxx()。
    // 下面这批 val 是"只读投影"，让 UI 树的绑定表达式一个字都不用改。
    val ui by state.ui.collectAsState()
    val selectedType = ui.selectedType
    val name = ui.name
    val symbol = ui.symbol
    val account = ui.account
    val balance = ui.balance
    val purchasePrice = ui.purchasePrice
    val notes = ui.notes
    val interestRate = ui.interestRate
    val currency = ui.currency
    val dueDate = ui.dueDate
    val isLoading = ui.isLoading
    val loadError = ui.loadError
    val fundInfo = ui.fundInfo
    val stockInfo = ui.stockInfo
    val detectedCategory = ui.detectedCategory
    val symbolVisible = ui.symbolVisible
    val showPrice = ui.showPrice
    val showRate = ui.showRate
    val showDueDate = ui.showDueDate

    // —— 以下仍是纯 UI 态，刻意不进状态机（见 AddAssetFormState 的 KDoc「不搬进来的东西」）——
    // isSaving 是 Composable 自己的重入锁；touched/展开态/退出确认/FocusRequester 与业务判定无关。
    var isSaving by remember { mutableStateOf(false) }
    var accountExpanded by remember { mutableStateOf(false) }
    var showExitConfirm by remember { mutableStateOf(false) }
    var nameExpanded by remember { mutableStateOf(false) }
    var notesExpanded by remember { mutableStateOf(false) }

    // 焦点链：让键盘「下一步」能一路走到最后一个字段，而不是每填一项都要手点屏幕。
    val nameFocus = remember { FocusRequester() }
    val symbolFocus = remember { FocusRequester() }
    val accountFocus = remember { FocusRequester() }
    val balanceFocus = remember { FocusRequester() }
    val priceFocus = remember { FocusRequester() }
    val rateFocus = remember { FocusRequester() }
    val notesFocus = remember { FocusRequester() }
    val focusManager = LocalFocusManager.current

    /** 下一个该聚焦的字段：跳过当前类型下不可见的那些 */
    fun focusAfter(field: String) {
        when (field) {
            // 名称排在代码之后，「下一步」直接去账户，不要反向跳回代码
            "name" -> accountFocus
            "symbol" -> accountFocus
            "account" -> balanceFocus
            "balance" -> when {
                showPrice -> priceFocus
                showRate -> rateFocus
                // 备注收成一行时输入框不在组合里，requestFocus 会抛「未初始化」，这里直接收键盘
                notesExpanded -> notesFocus
                else -> { focusManager.clearFocus(); return }
            }
            "price", "rate" -> {
                if (notesExpanded) notesFocus else { focusManager.clearFocus(); return }
            }
            else -> return
        }.requestFocus()
    }

    /** 聚焦到指定字段本身（校验失败时用来定位到出错的那一项） */
    fun focusField(field: String) {
        when (field) {
            // 名称默认收起；此时输入框还没进组合，直接 requestFocus 会抛「未初始化」。
            // 展开后本次不聚焦（下一帧才组合出来），底部仍有错误汇总。
            "name" -> if (symbolVisible && !nameExpanded) {
                nameExpanded = true
                return
            } else {
                nameFocus
            }
            "symbol" -> symbolFocus
            "account" -> accountFocus
            "balance" -> balanceFocus
            "price" -> priceFocus
            "rate" -> rateFocus
            else -> return
        }.requestFocus()
    }

    /** 关闭请求：非空则先确认，否则直接关（#8） */
    fun requestDismiss() {
        if (state.isFormDirty()) showExitConfirm = true else onDismiss()
    }

    // 只打一次首帧（此时 symbol 为空，runLookup 会立即返回）。
    // **后续重启由 AddAssetFormState 自己在 onSymbolChanged / onTypeSelected 里负责**。
    // 为什么不用 key 驱动（`LaunchedEffect(ui.symbol, ui.selectedType)`）：那版**能跑**、也与
    // 改造前等价，但触发逻辑落在 Compose 里，JVM 单测驱动不了 —— 一旦有人把 key 收成只有 state，
    // 就变成"门禁全绿、输入代码却一次都不查"。触发点放进 Kotlin，测试才够得着。
    LaunchedEffect(state) { state.startSymbolLookup() }
    // 弹窗收起时必须取消在途查询，否则关掉之后还在打网络。
    DisposableEffect(state) { onDispose { state.dispose() } }

    // 校验结果由纯函数统一出，字段红字与「能否提交」读同一份，不可能互相打架。
    // 每次重组重算一次（纯函数、代价可忽略），不塞进 ui 快照，避免第二份真相。
    val errors = state.errors()
    // 「碰过」的字段才报错。否则一打开弹窗，空的必填项全红，用户还没输入就被判错。
    var touched by remember { mutableStateOf(setOf<String>()) }
    fun markTouched(field: String) {
        touched = touched + field
        // 用户改了任意字段就把底部旧汇总提示撤掉，避免「字段已修好底部还挂旧错」（#11）
        state.clearSaveError()
    }

    val allFields = setOf("name", "account", "balance", "symbol", "price", "rate")
    /** 只在该字段已经被碰过时显示红字 */
    fun errorFor(field: String, error: FieldError?): String? =
        if (field in touched) error?.message else null

    // 重复持仓提示（#2）：与保存时的 (symbol, account) 合并判定保持同一口径。
    // 判定逻辑抽成纯函数，避免提示按 type 过滤、合并却不看 type 的静默合并。
    val duplicateWarning = state.duplicateWarning(existingAssets)



    Dialog(
        onDismissRequest = { requestDismiss() },
        // 禁用点窗外/返回键直接关闭：表单十几项填到一半误触就没了，且没有确认（#8）
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            dismissOnClickOutside = false,
            dismissOnBackPress = false
        )
    ) {
        Card(
            modifier = Modifier
                .fillMaxWidth(0.95f)
                .fillMaxHeight(0.9f),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surface
            )
        ) {
            Column(
                modifier = Modifier.fillMaxSize()
            ) {
                // 头部
                AssetFormHeader(title = "添加资产", onDismiss = { requestDismiss() })

                // 内容区域
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .verticalScroll(rememberScrollState())
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(20.dp)
                ) {
                    // 资产类型
                    AssetTypePicker(
                        selectedType = selectedType,
                        // 用户手动选过类型 → 后续代码自动识别不再覆盖（#21）；
                        // 换预填账户、按类型给币种默认值（手改过的都不动）——全在 state 里（#14）。
                        onSelectType = { type -> state.onTypeSelected(type) }
                    )

                    // 基本信息：先填代码（行情自动带出名称/单价），名称默认收起
                    DialogSectionHeader("基本信息")

                    if (symbolVisible) {
                        AssetSymbolField(
                            symbol = symbol,
                            // 代码变化：state 负责清掉"由行情自动填入、且用户没手动改过"的
                            // 名称/单价，手填手改的保留（#1/#10）。
                            onSymbolChange = {
                                state.onSymbolChanged(it)
                                markTouched("symbol")
                            },
                            selectedType = selectedType,
                            isLoading = isLoading,
                            error = errorFor("symbol", errors.symbol),
                            focusRequester = symbolFocus,
                            onNext = { focusAfter("symbol") }
                        )

                        // 自动识别类型标签
                        val cat = detectedCategory
                        if (cat != null && cat != CodeCategory.UNKNOWN) {
                            DetectedCategoryLabel(category = cat)
                        }

                        // 显示查找结果
                        LookupResultCards(
                            stockInfo = stockInfo,
                            fundInfo = fundInfo,
                            loadError = loadError,
                            category = detectedCategory
                        )

                        // 名称：默认只读展示行情带出的值（兜底显示代码），点「自定义」才展开输入框。
                        // 这样一进来不会先要求用户手打名称，也不会因为行情失败而卡住。
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "资产名称",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Text(
                                    text = name.trim().ifBlank { symbol.trim().uppercase() }
                                        .ifBlank { "填写代码后自动带出" },
                                    style = MaterialTheme.typography.bodyLarge,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            TextButton(onClick = { nameExpanded = !nameExpanded }) {
                                Text(if (nameExpanded) "收起" else "自定义")
                            }
                        }
                        if (nameExpanded) {
                            AssetNameField(
                                name = name,
                                onNameChange = {
                                    state.onNameChanged(it)
                                    markTouched("name")
                                },
                                error = errorFor("name", errors.name),
                                focusRequester = nameFocus,
                                onNext = { focusAfter("name") }
                            )
                        }
                    } else {
                        // 存款 / 负债没有代码可带出名称，保持原来的必填输入框
                        AssetNameField(
                            name = name,
                            onNameChange = {
                                state.onNameChanged(it)
                                markTouched("name")
                            },
                            error = errorFor("name", errors.name),
                            focusRequester = nameFocus,
                            onNext = { focusAfter("name") }
                        )
                    }

                    val filteredAccounts = remember(account, existingAccounts) {
                        when {
                            account.isBlank() -> existingAccounts
                            // 已预填成某个完整账户名时，下拉要展示全部账户方便切换；
                            // 否则按输入内容过滤（新账户名还是靠手输）。
                            existingAccounts.any { it.equals(account.trim(), ignoreCase = true) } ->
                                existingAccounts
                            else -> existingAccounts.filter { it.contains(account, ignoreCase = true) }
                        }
                    }

                    AssetAccountField(
                        account = account,
                        onAccountChange = {
                            state.onAccountChanged(it)
                            markTouched("account")
                        },
                        expanded = accountExpanded,
                        onExpandedChange = { accountExpanded = it },
                        filteredAccounts = filteredAccounts,
                        error = errorFor("account", errors.account),
                        focusRequester = accountFocus,
                        onNext = { focusAfter("account") },
                        // 账户已预填上次值 / 手输时，明确告诉用户这笔会记到哪
                        hint = if (account.isNotBlank()) "将记入该账户，可直接修改或下拉更换" else null
                    )

                    // 重复持仓提醒（#2）：填完代码+账户即可看到
                    duplicateWarning?.let { warning ->
                        Column(
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            HorizontalDivider()
                            Text(
                                text = "⚠ $warning",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                                modifier = Modifier.padding(top = 8.dp)
                            )
                        }
                    }

                    // 交易信息
                    DialogSectionHeader("交易信息")

                    // 数量与单价并排一行；存款/负债没有单价，数量独占一行。
                    if (showPrice) {
                        // 优先基金净值，其次股票行情；两处都只有"有值且大于 0"才算数
                        val autoPrice: Double? = when {
                            fundInfo != null && fundInfo.price > 0 -> fundInfo.price
                            stockInfo != null -> stockInfo.price
                            else -> null
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.Top
                        ) {
                            AssetBalanceField(
                                balance = balance,
                                // 加密货币允许负余额（借币/欠币，Asset.kt 已放开），其它不允许（#12）
                                onBalanceChange = {
                                    state.onBalanceChanged(it)
                                    markTouched("balance")
                                },
                                selectedType = selectedType,
                                error = errorFor("balance", errors.balance),
                                focusRequester = balanceFocus,
                                onNext = { focusAfter("balance") },
                                modifier = Modifier.weight(1f)
                            )
                            AssetPriceField(
                                purchasePrice = purchasePrice,
                                // 用户手改价格 → state 里撤掉"自动填充"标记（#10）
                                onPriceChange = {
                                    state.onPriceChanged(it)
                                    markTouched("price")
                                },
                                autoPrice = autoPrice,
                                // 仅当价格仍等于行情自动填值时才显示"已按行情价自动填充"（#10）
                                isAutoFilled = ui.isPriceAutoFilled,
                                error = errorFor("price", errors.price),
                                focusRequester = priceFocus,
                                onNext = { focusAfter("price") },
                                modifier = Modifier.weight(1f)
                            )
                        }
                    } else {
                        AssetBalanceField(
                            balance = balance,
                            // 加密货币允许负余额（借币/欠币，Asset.kt 已放开），其它不允许（#12）
                            onBalanceChange = {
                                state.onBalanceChanged(it)
                                markTouched("balance")
                            },
                            selectedType = selectedType,
                            error = errorFor("balance", errors.balance),
                            focusRequester = balanceFocus,
                            onNext = { focusAfter("balance") }
                        )
                    }

                    // 币种：所有类型都显示（决定市值换算口径，加密默认 USD）
                    AssetCurrencyField(
                        currency = currency,
                        onCurrencyChange = { state.onCurrencyChanged(it) }
                    )

                    if (showRate) {
                        AssetInterestRateField(
                            interestRate = interestRate,
                            onRateChange = {
                                state.onInterestRateChanged(it)
                                markTouched("rate")
                            },
                            error = errorFor("rate", errors.rate),
                            focusRequester = rateFocus,
                            onNext = { focusAfter("rate") }
                        )
                    }

                    if (showDueDate) {
                        AssetDueDateField(
                            dueDate = dueDate,
                            onDueDateChange = { state.onDueDateChanged(it) }
                        )
                    }

                    // 备注：默认收成一行，点开才展开输入框
                    if (notesExpanded) {
                        DialogSectionHeader("备注")
                        AssetNotesField(
                            notes = notes,
                            onNotesChange = { state.onNotesChanged(it) },
                            focusRequester = notesFocus,
                            onDone = { focusManager.clearFocus() }
                        )
                    } else {
                        TextButton(
                            onClick = { notesExpanded = true },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                text = notes.trim().ifBlank { "添加备注（可选）" },
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f)
                            )
                            Text("展开")
                        }
                    }
                }

                // 底部按钮
                AssetFormActions(
                    onDismiss = { requestDismiss() },
                    onConfirmClick = {
                        if (isSaving) return@AssetFormActions
                        // 点保存时把所有字段标记为"已碰过"：否则按钮直接灰着、
                        // 界面上却没有一处红字，用户不知道该改哪一项。
                        touched = allFields
                        val current = state.errors()
                        if (!current.isValid) {
                            state.setSaveError(current.summary)
                            // 滚到第一个出错的字段：requestFocus 会让 TextField 进入可视区，
                            // 否则标红的那一项很可能还在滚动区外，用户压根看不见。
                            current.firstField?.let { focusField(it) }
                            return@AssetFormActions
                        }
                        isSaving = true
                        state.clearSaveError()
                        // Asset 的 init 里有 require(...)，构造本身会抛异常；
                        // 这里运行在主线程且没有任何兜底，抛出去就是整 App 崩溃
                        val asset = try {
                            state.buildForSave()
                        } catch (e: Exception) {
                            // 别把 loader 留在转圈状态——那会让"添加"按钮永久禁用且没有任何提示
                            isSaving = false
                            state.setSaveError(e.message ?: "资产数据不合法")
                            return@AssetFormActions
                        }
                        // 记住本次账户，下次打开**同类**表单时预填。用构造后的值：
                        // asset.type 即 buildAssetFromInput 算出的 effectiveType（STOCK + 基金代码
                        // 会校正为 FUND），asset.account 已 trim；避免按 STOCK 读、按 FUND 存错位。
                        state.rememberAccount(asset)
                        onConfirm(asset)
                    },
                    isSaving = isSaving,
                    saveError = ui.saveError
                )
            }
        }

        // 退出确认：表单已填内容时误触关闭要先确认（#8）
        if (showExitConfirm) {
            AlertDialog(
                onDismissRequest = { showExitConfirm = false },
                title = { Text("放弃填写？") },
                text = { Text("已填写的内容将不会保存。") },
                confirmButton = {
                    TextButton(
                        onClick = {
                            showExitConfirm = false
                            onDismiss()
                        }
                    ) { Text("放弃") }
                },
                dismissButton = {
                    TextButton(
                        onClick = { showExitConfirm = false }
                    ) { Text("继续编辑") }
                }
            )
        }

        // 撞码二选一：股票源与基金源都命中，系统没有可靠依据替用户决定。
        // 必须选一个才能继续；选择按 6 位代码全局记住，之后新增同码不再询问。
        ui.ambiguousChoice?.let { choice ->
            AlertDialog(
                // 不允许直接点外部关闭：没选类型就继续，等于又回到猜测
                onDismissRequest = {},
                title = { Text("这个代码同时有可转债和基金") },
                text = {
                    Text(
                        "${choice.digits} 在股票源和基金源都查到了行情。请选择要记成哪种：" +
                            "可转债按股票口径取价，场外基金按净值取价。选择会按代码记住，以后不再询问。"
                    )
                },
                confirmButton = {
                    TextButton(
                        // 记住选择 + 按股票口径落定：**单一入口**，调用方不需要也不应该补写任何字段。
                        // （state 内部是 4 次 _ui.update：6 个字段 → 账户 → 名称/单价 → loadError；
                        //   同帧不渲染，但别据此说"一次写完"。）
                        onClick = { state.resolveAmbiguousAsStock() }
                    ) { Text("记作可转债") }
                },
                dismissButton = {
                    TextButton(
                        onClick = { state.resolveAmbiguousAsFund() }
                    ) { Text("记作场外基金") }
                }
            )
        }
    }
}

/**
 * 重复持仓提示：口径必须与保存时的 (symbol, account) 合并判定完全一致。
 *
 * 保存走 [com.example.stockdiary.data.repository.AssetRepository.addOrUpdateStockAsset]
 * / `upsertCryptoAsset`，两者都只按 symbol + account 查找，**不看 type**。这里如果
 * 再加 `type == selectedType`，就会出现「提示不出现、保存却悄悄并进已有资产」的
 * 静默合并。因此判定刻意不带 type 过滤。
 *
 * 产品定位是资产展示，不写交易流水：文案必须明确“不记交易”，不能承诺记一笔买入。
 */
internal fun duplicateHoldingWarning(
    selectedType: AssetType,
    symbol: String,
    account: String,
    existingAssets: List<Asset>
): String? {
    if (symbol.isBlank() || account.isBlank()) return null
    val normalized = when (selectedType) {
        AssetType.STOCK, AssetType.FUND -> StockCodeManager.normalizeSymbol(symbol)
        AssetType.CRYPTO -> symbol.uppercase().filter { it.isLetterOrDigit() }
        else -> symbol
    }
    val exists = existingAssets.any {
        // 存量行的 symbol 可能是历史形态（`spy` / `SPY` / `600519`），
        // 这里按它自己的类型再归一一次，否则新输入的 `usSPY` 会漏判重复，
        // 保存后同一持仓变成两行。
        val existingSymbol = when (it.type) {
            AssetType.STOCK, AssetType.FUND ->
                StockCodeManager.normalizeSymbol(it.symbol.orEmpty())
            AssetType.CRYPTO ->
                it.symbol.orEmpty().uppercase().filter { c -> c.isLetterOrDigit() }
            else -> it.symbol.orEmpty()
        }
        existingSymbol.equals(normalized, ignoreCase = true) &&
            it.account.equals(account.trim(), ignoreCase = true)
    }
    if (!exists) return null
    return if (selectedType == AssetType.CRYPTO) {
        "该账户已有此加密货币，保存将覆盖原持仓（不记交易）"
    } else {
        "该账户已有此持仓，保存将累加数量（不记交易流水）"
    }
}


/**
 * 表单状态的 Saver：保存用户输入草稿，恢复时按原端口重建状态机。
 *
 * 行情端口是重建后重新注入的（不参与序列化）；恢复后的首帧 `LaunchedEffect(state)` 会按
 * 已有代码重新查询行情，因此草稿里不需要也不应该带旧行情结果。
 */
private fun addAssetFormStateSaver(
    quotes: QuoteLookup,
    prefs: FormPreferences
): Saver<AddAssetFormState, AddAssetFormDraft> = Saver(
    save = { it.snapshotDraft() },
    restore = { draft -> AddAssetFormState(quotes = quotes, prefs = prefs, restored = draft) }
)
