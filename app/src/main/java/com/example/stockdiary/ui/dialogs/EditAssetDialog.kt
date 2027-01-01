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
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.example.stockdiary.database.Asset
import com.example.stockdiary.database.AssetType
import com.example.stockdiary.ui.components.DialogSectionHeader
import com.example.stockdiary.ui.components.DialogTypeChip
import com.example.stockdiary.utils.SymbolPolicy

/**
 * 编辑资产弹窗。
 *
 * 与「添加资产」是孪生页面，原先两处各写各的，于是同一批问题各犯一遍
 * （底部错误提示压住按钮、键盘串不起来、校验逻辑写了两套）。
 * 现在字段构件、校验、构造口径全部复用 AddAssetForm / AssetInputValidation
 * 里同一套，两个页面行为不会再分叉。
 *
 * 仅保留一处差异：**类型选择这里股票与基金是两个独立 chip**。
 * 添加页把两者合并成「证券」是因为代码会自动识别归属；编辑页没有自动识别，
 * 用户必须能明确指定到底是哪一种。
 */
@OptIn(ExperimentalMaterial3Api::class)
/**
 * 回填输入框用的纯十进制文本。
 *
 * **不能用 `Double.toString()`**：它会对 |v| < 1e-3 输出科学计数法
 * （`0.0006068` → `"6.068E-4"`），而输入框的清洗（`sanitizeDecimalInput`）
 * 只保留数字与小数点，用户一动这个字段就会把 `"6.068E-4"` 变成 `6.0684`
 * —— 币安小额持仓被静默放大一万倍。`BigDecimal.valueOf` 走 Double 的最短十进制
 * 表示再展开，得到 `"0.0006068"`。非有限值（NaN/Infinity）不能交给 BigDecimal，
 * 会抛 NumberFormatException，按 0 处理。
 */
internal fun Double.toPlainInput(): String =
    if (!isFinite()) "0" else java.math.BigDecimal.valueOf(this).toPlainString()

/**
 * 编辑保存时代码或类型是否发生变化。变化后旧的现价/万份收益不再属于新标的，
 * 必须清空交给下一次同步重取；弹窗也据此提示用户保存后刷新。
 */
internal fun isEditIdentityChanged(
    original: Asset,
    resolvedType: AssetType,
    resolvedSymbol: String?
): Boolean {
    val originalSymbol = original.symbol?.takeIf { it.isNotBlank() }
    val nextSymbol = resolvedSymbol?.takeIf { it.isNotBlank() }
    return resolvedType != original.type || nextSymbol != originalSymbol
}

@Composable
fun EditAssetDialog(
    asset: Asset,
    onDismiss: () -> Unit,
    onConfirm: (Asset) -> Unit
) {
    // 存量脏数据兜底：代码已是带市场前缀的可转债、类型却还是 FUND 的资产，
    // 由 correctedTypeForEdit 纠回 STOCK；可转债权段与场外基金撞码时**不自动改**，
    // 以已存选择或用户手动选择为准。
    var selectedType by remember { mutableStateOf(correctedTypeForEdit(asset.type, asset.symbol)) }
    var name by remember { mutableStateOf(asset.name) }
    var symbol by remember { mutableStateOf(asset.symbol ?: "") }
    var account by remember { mutableStateOf(asset.account) }
    var balance by remember { mutableStateOf(asset.balance.toPlainInput()) }
    var purchasePriceInput by remember { mutableStateOf(asset.purchasePrice.toPlainInput()) }
    var notes by remember { mutableStateOf(asset.notes ?: "") }
    var interestRateInput by remember { mutableStateOf(asset.interestRate?.toPlainInput() ?: "") }
    // 币种 / 到期日：一一对应改造新增，编辑时从原资产带出
    var currency by remember { mutableStateOf(asset.currency) }
    var dueDate by remember { mutableStateOf(asset.dueDate) }
    var isSaving by remember { mutableStateOf(false) }
    var saveError by remember { mutableStateOf<String?>(null) }

    // 焦点链：与添加页同样的处理，让键盘能一路走完
    val nameFocus = remember { FocusRequester() }
    val symbolFocus = remember { FocusRequester() }
    val accountFocus = remember { FocusRequester() }
    val balanceFocus = remember { FocusRequester() }
    val priceFocus = remember { FocusRequester() }
    val rateFocus = remember { FocusRequester() }
    val notesFocus = remember { FocusRequester() }
    val focusManager = LocalFocusManager.current

    val symbolVisible = selectedType == AssetType.STOCK ||
        selectedType == AssetType.FUND ||
        selectedType == AssetType.CRYPTO
    val isDeposit = selectedType == AssetType.BANK_DEPOSIT
    val isLiability = selectedType.isLiability
    // 与添加页同一套按类型精细化：参考单价仅证券+加密；年利率存款+贷款；到期日存款+负债
    val showPrice = selectedType == AssetType.STOCK ||
        selectedType == AssetType.FUND ||
        selectedType == AssetType.CRYPTO
    val showRate = isDeposit || selectedType == AssetType.LOAN
    val showDueDate = isDeposit || isLiability

    /** 下一个该聚焦的字段：跳过当前类型下不可见的那些 */
    fun focusAfter(field: String) {
        when (field) {
            "name" -> if (symbolVisible) symbolFocus else accountFocus
            "symbol" -> accountFocus
            "account" -> balanceFocus
            "balance" -> when {
                showPrice -> priceFocus
                showRate -> rateFocus
                else -> notesFocus
            }
            "price", "rate" -> notesFocus
            else -> return
        }.requestFocus()
    }

    /** 聚焦到指定字段本身（校验失败时用来定位到出错的那一项） */
    fun focusField(field: String) {
        when (field) {
            "name" -> nameFocus
            "symbol" -> symbolFocus
            "account" -> accountFocus
            "balance" -> balanceFocus
            "price" -> priceFocus
            "rate" -> rateFocus
            else -> return
        }.requestFocus()
    }

    // 「碰过」的字段才报错：编辑弹窗一打开字段都是有值的，只有用户改坏了才提示
    var touched by remember { mutableStateOf(setOf<String>()) }
    fun markTouched(field: String) { touched = touched + field }

    val allFields = setOf("name", "account", "balance", "symbol", "price", "rate")

    // 与添加页共用同一套校验。
    // rateRequired = false：编辑时利率留空表示「沿用原值」，不是「没填」。
    val errors by remember {
        derivedStateOf {
            validateAssetInput(
                selectedType = selectedType,
                name = name,
                symbol = symbol,
                account = account,
                balance = balance,
                purchasePrice = purchasePriceInput,
                interestRate = interestRateInput,
                rateRequired = false
            )
        }
    }

    val willResetMarketFields by remember {
        derivedStateOf {
            val resolved = runCatching {
                SymbolPolicy.resolve(selectedType, symbol, explicitType = true)
            }.getOrNull()
            resolved != null && selectedType != AssetType.BANK_DEPOSIT &&
                isEditIdentityChanged(
                    original = asset,
                    resolvedType = resolved.type,
                    resolvedSymbol = resolved.symbol.takeIf { it.isNotBlank() }
                )
        }
    }

    /** 只在该字段已经被碰过时显示红字 */
    fun errorFor(field: String, error: FieldError?): String? =
        if (field in touched) error?.message else null

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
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
                AssetFormHeader(title = "编辑资产", onDismiss = onDismiss)

                Column(
                    modifier = Modifier
                        .weight(1f)
                        .verticalScroll(rememberScrollState())
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(20.dp)
                ) {
                    DialogSectionHeader("资产类型")

                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            listOf(AssetType.STOCK, AssetType.FUND, AssetType.BANK_DEPOSIT).forEach { type ->
                                DialogTypeChip(
                                    type = type,
                                    selected = selectedType == type,
                                    onClick = {
                                        // 只有类型**真的发生变化**才重置币种：无条件重置的话，编辑
                                        // 美元/港币资产时误触已经选中的「股票」chip，币种就被静默冲回 CNY，
                                        // 保存后该资产按 1:1 折人民币 → 市值/盈亏全错。
                                        if (selectedType != type) {
                                            selectedType = type
                                            currency = defaultCurrencyForType(type)
                                            // 类型切换时同步归一代码，使界面代码与落库形态一致：
                                            // 证券/基金补市场前缀、加密货币去 /- 空白并转大写（#21）。
                                            // 另外 fund_ + 可转债权段切到股票时改回 sh/sz，
                                            // 否则会留下 STOCK + fund_ 这种永远取不到价的行。
                                            symbol = normalizeSymbolForEditType(type, symbol)
                                        }
                                    },
                                    modifier = Modifier.weight(1f)
                                )
                            }
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            listOf(AssetType.CRYPTO, AssetType.CREDIT_CARD, AssetType.LOAN).forEach { type ->
                                DialogTypeChip(
                                    type = type,
                                    selected = selectedType == type,
                                    onClick = {
                                        // 只有类型**真的发生变化**才重置币种：无条件重置的话，编辑
                                        // 美元/港币资产时误触已经选中的「股票」chip，币种就被静默冲回 CNY，
                                        // 保存后该资产按 1:1 折人民币 → 市值/盈亏全错。
                                        if (selectedType != type) {
                                            selectedType = type
                                            currency = defaultCurrencyForType(type)
                                            // 类型切换时同步归一代码，使界面代码与落库形态一致：
                                            // 证券/基金补市场前缀、加密货币去 /- 空白并转大写（#21）。
                                            // 另外 fund_ + 可转债权段切到股票时改回 sh/sz，
                                            // 否则会留下 STOCK + fund_ 这种永远取不到价的行。
                                            symbol = normalizeSymbolForEditType(type, symbol)
                                        }
                                    },
                                    modifier = Modifier.weight(1f)
                                )
                            }
                        }
                    }

                    if (willResetMarketFields) {
                        Text(
                            text = "代码或类型已变更：保存后将清空现价与万份收益，需在保存后刷新行情",
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall
                        )
                    }

                    DialogSectionHeader("基本信息")

                    AssetNameField(
                        name = name,
                        onNameChange = { name = it; markTouched("name") },
                        error = errorFor("name", errors.name),
                        focusRequester = nameFocus,
                        onNext = { focusAfter("name") }
                    )

                    if (symbolVisible) {
                        AssetSymbolField(
                            symbol = symbol,
                            onSymbolChange = { symbol = it; markTouched("symbol") },
                            selectedType = selectedType,
                            isLoading = false,
                            error = errorFor("symbol", errors.symbol),
                            focusRequester = symbolFocus,
                            onNext = { focusAfter("symbol") }
                        )
                    }

                    AssetAccountField(
                        account = account,
                        onAccountChange = { account = it; markTouched("account") },
                        expanded = false,
                        onExpandedChange = {},
                        filteredAccounts = emptyList(),
                        error = errorFor("account", errors.account),
                        focusRequester = accountFocus,
                        onNext = { focusAfter("account") }
                    )

                    DialogSectionHeader("交易信息")

                    AssetBalanceField(
                        balance = balance,
                        onBalanceChange = {
                            balance = sanitizeDecimalInput(it)
                            markTouched("balance")
                        },
                        selectedType = selectedType,
                        error = errorFor("balance", errors.balance),
                        focusRequester = balanceFocus,
                        onNext = { focusAfter("balance") }
                    )

                    // 币种：所有类型都显示
                    AssetCurrencyField(
                        currency = currency,
                        onCurrencyChange = { currency = it }
                    )

                    if (showPrice) {
                        AssetPriceField(
                            purchasePrice = purchasePriceInput,
                            onPriceChange = {
                                purchasePriceInput = sanitizeDecimalInput(it)
                                markTouched("price")
                            },
                            autoPrice = null,
                            error = errorFor("price", errors.price),
                            focusRequester = priceFocus,
                            onNext = { focusAfter("price") }
                        )
                    }

                    if (showRate) {
                        AssetInterestRateField(
                            interestRate = interestRateInput,
                            onRateChange = {
                                interestRateInput = sanitizeDecimalInput(it)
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
                            onDueDateChange = { dueDate = it }
                        )
                    }

                    DialogSectionHeader("备注")
                    AssetNotesField(
                        notes = notes,
                        onNotesChange = { notes = it },
                        focusRequester = notesFocus,
                        onDone = { focusManager.clearFocus() }
                    )
                }

                AssetFormActions(
                    onDismiss = onDismiss,
                    onConfirmClick = {
                        if (isSaving) return@AssetFormActions
                        touched = allFields
                        if (!errors.isValid) {
                            // 这里还没开始保存，不能说「保存失败」——原先正是这么写的
                            saveError = errors.summary
                            errors.firstField?.let { focusField(it) }
                            return@AssetFormActions
                        }
                        isSaving = true
                        saveError = null
                        // asset.copy() 会走 Asset.init 的 require(...)，主线程抛出就是整 App 崩溃
                        val updatedAsset = try {
                            // 代码与类型归一交给 SymbolPolicy（与添加页 / 仓库写入同一份口径）。
                            // 编辑页类型是用户点 chip 的显式选择，所以 explicitType = true：
                            // 只归一代码形态、不按号段改类型（fund_ + 转债切到股票时改回 sh/sz）。
                            val resolved = SymbolPolicy.resolve(selectedType, symbol, explicitType = true)
                            val resolvedSymbol = resolved.symbol.takeIf { it.isNotBlank() }
                            val identityChanged = isEditIdentityChanged(asset, resolved.type, resolvedSymbol)
                            asset.copy(
                                // 名称/账户/备注统一 trim，与添加页 AddAssetForm 的构造口径一致：
                                // 名称尾随空格会让同名资产看起来一样、`.trim()` 后却不等，
                                // 按名字做分组/匹配/搜索时静默漏行（与账户尾空格同一类问题）。
                                // 空名怎么办：添加页是 `require(trimmedName.isNotBlank())` 直接拒绝，
                                // 这里同样不会放行——validateAssetInput 的 `name.isBlank()` 已经在
                                // 保存前拦下纯空格输入（连「三个空格」也算 blank），
                                // 所以 trim 之后不可能落进库里一个空名称。
                                name = name.trim(),
                                type = resolved.type,
                                symbol = resolvedSymbol,
                                // 账户/备注必须 trim，与添加页 AddAssetForm:790 的口径完全一致（#13）：
                                // 账户尾随空格会让 (symbol + account) 精确匹配失效——同一个账户
                                // 被当成两个，加仓不合并、持仓分组也分家；备注的尾空格虽然只影响
                                // 展示，但同一条数据经「添加」和「编辑」落库后形态不同，排查时极易误判。
                                account = account.trim(),
                                balance = balance.toDoubleOrNull() ?: 0.0,
                                purchasePrice = if (isDeposit) {
                                    1.0
                                } else {
                                    // 留空表示沿用原值，与校验口径一致
                                    purchasePriceInput.toDoubleOrNull() ?: asset.purchasePrice
                                },
                                // 存款恒为 1。但反过来——从存款改成股票/基金时，
                                // asset.currentPrice 那个 1.0 是存款的占位值、不是真实行情价，
                                // 必须置空交给后续价格同步填充，否则市值会按 1 元/份算。
                                // 改代码或类型同理：旧现价/万份收益属于旧标的，清空交下一次同步重取。
                                currentPrice = when {
                                    isDeposit -> 1.0
                                    asset.type == AssetType.BANK_DEPOSIT || identityChanged -> null
                                    else -> asset.currentPrice
                                },
                                millionCopiesIncome = if (identityChanged) null else asset.millionCopiesIncome,
                                // 利率：存款/贷款都可能有；留空表示沿用原值，与校验的 rateRequired = false 对应
                                interestRate = if (showRate) {
                                    interestRateInput.toDoubleOrNull() ?: asset.interestRate
                                } else {
                                    null
                                },
                                // 币种 / 到期日：一一对应改造新增写入
                                currency = currency,
                                dueDate = dueDate,
                                // 与添加页同口径（#13）：先 trim 再判空，避免只输空格时存进一条空白备注
                                notes = notes.trim().takeIf { it.isNotBlank() }
                            )
                        } catch (e: Exception) {
                            // 保留可操作性：把 loader 复位，否则按钮永久禁用且无提示
                            isSaving = false
                            saveError = "保存失败：${e.message ?: "资产数据不合法"}"
                            return@AssetFormActions
                        }
                        onConfirm(updatedAsset)
                    },
                    isSaving = isSaving,
                    saveError = saveError,
                    confirmLabel = "保存"
                )
            }
        }
    }
}
