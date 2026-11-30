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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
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
import com.example.stockdiary.data.repository.AssetQuoteRepository
import com.example.stockdiary.data.repository.FundQuote
import com.example.stockdiary.data.repository.StockCodeNotFoundException
import com.example.stockdiary.data.repository.StockQuote
import com.example.stockdiary.di.LocalAppContainer
import com.example.stockdiary.ui.components.DialogSectionHeader
import com.example.stockdiary.utils.StockCodeManager
import com.example.stockdiary.utils.StockCodeManager.CodeCategory
import com.example.stockdiary.utils.SymbolPolicy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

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
    // 行情/基金查询收口层（审计 H1：UI 不再直接调 network 层）
    val quotes = LocalAppContainer.current.assetQuoteRepository
    // 账户默认值：上次录入**同类型**用过的账户（按 AssetType 分键，不参与任何金额口径）。
    // 弹窗初始类型恒为 STOCK，后续自动识别/手动切换类型时由 applyAccountForType 同步刷新。
    val prefs = LocalAppContainer.current.dashboardPreferencesManager
    var lastUsedAccount by remember {
        mutableStateOf(prefs.loadLastAssetAccount(AssetType.STOCK))
    }

    var selectedType by remember { mutableStateOf(AssetType.STOCK) }
    var name by remember { mutableStateOf("") }
    var symbol by remember { mutableStateOf("") }
    var accountExpanded by remember { mutableStateOf(false) }
    var account by remember { mutableStateOf(lastUsedAccount) }
    var balance by remember { mutableStateOf("") }
    var purchasePrice by remember { mutableStateOf("") }
    var notes by remember { mutableStateOf("") }
    var isSaving by remember { mutableStateOf(false) }
    var saveError by remember { mutableStateOf<String?>(null) }
    var interestRate by remember { mutableStateOf("") }
    // 币种 / 到期日：一一对应改造新增。初始类型是证券 → 默认 CNY
    var currency by remember { mutableStateOf(defaultCurrencyForType(AssetType.STOCK)) }
    var dueDate by remember { mutableStateOf<String?>(null) }
    var isLoading by remember { mutableStateOf(false) }
    var loadError by remember { mutableStateOf<String?>(null) }
    var fundInfo by remember { mutableStateOf<FundQuote?>(null) }
    var stockInfo by remember { mutableStateOf<StockQuote?>(null) }
    // 撞码二选一：代码同时命中股票源与基金源时才有值。只在新增录入时出现，
    // 用户选完按 6 位代码全局记住（见 DashboardPreferencesManager）。
    var ambiguousChoice by remember { mutableStateOf<AmbiguousCodeChoice?>(null) }
    // 用户是否手动选过类型：一旦手动选过，就不再用代码自动识别去覆盖他的选择——
    // 否则选了「股票」输入 ETF 代码会被自动改回「基金」，用户明明想手动指定却总被改（#21）。
    var userPickedType by remember { mutableStateOf(false) }
    // 用户是否手动改过币种：切类型时只在「没手动改过」时给币种默认值，否则保留用户选择（#14）。
    var currencyTouched by remember { mutableStateOf(false) }
    // 用户是否手动改过账户：与 currencyTouched 同一范式。切类型时只替换「未被手动编辑」的
    // 预填账户，用户自己敲进去的账户绝不能被类型变化冲掉。
    var accountTouched by remember { mutableStateOf(false) }

    /**
     * 切到 [type] 后同步账户输入框与「脏表单」比较基准。
     *
     * 基准始终取当前类型的记忆账户：若类型切了但账户未手动改过，账户与基准一起换成新值，
     * 不会因为「预填值变了」就误判用户填过内容、误弹放弃确认。
     */
    fun applyAccountForType(type: AssetType) {
        val remembered = prefs.loadLastAssetAccount(type)
        lastUsedAccount = remembered
        if (!accountTouched) account = remembered
    }

    // 行情自动回填标记：记录最近一次行情填进 name/purchasePrice 的值。
    // 代码变化时只清「仍等于自动填值、用户没手动改过」的那一项，保留用户手填/手改的（#1/#10）。
    var autoFilledName by remember { mutableStateOf<String?>(null) }
    var autoFilledPrice by remember { mutableStateOf<String?>(null) }
    // 退出确认：表单非空时误触关闭要先确认，避免十几项白填（#8）。
    var showExitConfirm by remember { mutableStateOf(false) }
    // 名称默认由行情带出，只有用户点「自定义」才展开输入框；
    // 备注同样收成一行，点开才展开。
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

    val symbolVisible = selectedType == AssetType.STOCK ||
        selectedType == AssetType.FUND ||
        selectedType == AssetType.CRYPTO
    val isDeposit = selectedType == AssetType.BANK_DEPOSIT
    val isLiability = selectedType.isLiability
    // 按类型精细化的字段可见性：
    // - 参考单价：仅证券 + 加密货币（存款恒 1、负债按 balance 计，不适用）
    // - 年利率：存款（必填）+ 贷款（可选）
    // - 到期日：存款 + 负债（信用卡/贷款）
    val showPrice = selectedType == AssetType.STOCK ||
        selectedType == AssetType.FUND ||
        selectedType == AssetType.CRYPTO
    val showRate = isDeposit || selectedType == AssetType.LOAN
    val showDueDate = isDeposit || isLiability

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

    /** 表单是否已填过内容：决定是否在关闭时弹「放弃填写」确认（#8） */
    fun isFormDirty(): Boolean =
        name.isNotBlank() || symbol.isNotBlank() ||
            // 账户是当前类型上次值的预填，不算“用户填过”；只有改动过才算脏。
            // lastUsedAccount 随类型切换同步刷新（见 applyAccountForType），比较基准不会错位。
            (account.isNotBlank() && account.trim() != lastUsedAccount) ||
            balance.isNotBlank() || purchasePrice.isNotBlank() || notes.isNotBlank() ||
            interestRate.isNotBlank() || dueDate != null

    /** 关闭请求：非空则先确认，否则直接关（#8） */
    fun requestDismiss() {
        if (isFormDirty()) showExitConfirm = true else onDismiss()
    }

    // 自动识别代码类别
    // 不能再用长度门槛（从前是 >= 4）：美股 ticker 常只有 3 个字母（SPY/QQQ），
    // 被门槛挡掉后既不识别为美股、也不会自动查行情，用户只能手填名称+价格。
    val detectedCategory by remember {
        derivedStateOf {
            if (symbol.isNotBlank()) StockCodeManager.classifyCode(symbol) else null
        }
    }

    // 识别出美股时把币种默认切到 USD（仅在用户没手动改过币种时）。
    // 不切的话，美元报价会被按人民币计价，市值差一个汇率倍数。
    LaunchedEffect(detectedCategory) {
        if (!currencyTouched && detectedCategory == CodeCategory.US_STOCK) {
            currency = "USD"
        }
    }

    /** 把行情结果回填到 name/price，仅在「字段空 或 仍等于上次自动填值」时覆盖，并记录自动填值标记（#1/#10）。 */
    fun applyAutoFill(fetchedName: String?, fetchedPrice: Double?) {
        if (fetchedName != null && fetchedName.isNotBlank()) {
            if (name.isBlank() || name == autoFilledName) {
                name = fetchedName
                autoFilledName = fetchedName
            }
        }
        if (fetchedPrice != null && fetchedPrice > 0) {
            val priceStr = fetchedPrice.toString()
            if (purchasePrice.isBlank() || purchasePrice == autoFilledPrice) {
                purchasePrice = priceStr
                autoFilledPrice = priceStr
            }
        }
    }

    // 股票/场内基金代码 → 行情回显：统一走行情门面（经 [AssetQuoteRepository]，
    // 60s TTL 内存缓存 + 单飞去重 + 多源容错），不再直连任何单个 API。
    // 返回三种结局：命中 / 源明确查无此码 / 网络或源故障。只有 NOT_FOUND 能当成
    // 「这不是股票」的证据去回落基金源；网络失败只提示，绝不能改类型。
    //
    // 撞码判定需要同时问两个源，所以这里拆成「只查不改状态」的 lookupStock，
    // 再由 tryStockAPI 负责回填 UI，避免两边各写一套查询口径。
    suspend fun lookupStock(rawCode: String): Pair<StockLookupOutcome, StockQuote?> {
        val result = quotes.getStockQuote(quotes.formatStockCode(rawCode))
        if (result.isSuccess) return StockLookupOutcome.HIT to result.getOrNull()
        val outcome = if (result.exceptionOrNull() is StockCodeNotFoundException) {
            StockLookupOutcome.NOT_FOUND
        } else {
            StockLookupOutcome.FAILED
        }
        return outcome to null
    }

    suspend fun tryStockAPI(formattedCode: String): StockLookupOutcome {
        val (outcome, info) = lookupStock(formattedCode)
        if (outcome == StockLookupOutcome.HIT) {
            stockInfo = info
            fundInfo = null
            loadError = null
            applyAutoFill(info?.name, info?.price)
        }
        return outcome
    }

    // 天天基金API查询（必须先定义，因为 LaunchedEffect 中会调用）
    // 只走 FundAPI（无 Referer 头，不会被天天基金反爬拦截），结果经仓库映射成 FundQuote。
    // 旧的 EnhancedFundAPI「兜底」已删除——它只是 FundAPI 的转发壳，且从来没有被真正调用过。
    suspend fun lookupFund(code: String): FundQuote? {
        val direct = quotes.getFundInfo(code)
        if (direct != null && direct.name.isNotEmpty()) return direct
        return quotes.getFundInfoWithCache(code).getOrNull()?.takeIf { it.name.isNotEmpty() }
    }

    suspend fun tryFundAPI() {
        try {
            // 先用 FundAPI（与 AddStockDialog 一致，已确认可用），结果经仓库映射成 FundQuote
            val fundQuote = quotes.getFundInfo(symbol)
            if (fundQuote != null && fundQuote.name.isNotEmpty()) {
                fundInfo = fundQuote
                stockInfo = null
                loadError = null
                applyAutoFill(fundQuote.name, fundQuote.price)
                return
            }

            // FundAPI 失败，尝试带缓存的版本
            val result = quotes.getFundInfoWithCache(symbol)
            if (result.isSuccess) {
                val info = result.getOrNull()
                fundInfo = info
                stockInfo = null
                loadError = null
                if (info != null) applyAutoFill(info.name, info.price)
            } else {
                // 两个基金API都失败，走行情门面兜底（股票/场内基金行情）
                try {
                    if (tryStockAPI(quotes.formatStockCode(symbol)) != StockLookupOutcome.HIT) {
                        loadError = "未找到该代码，请手动输入名称"
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    loadError = "未找到该代码，请手动输入名称"
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            loadError = "网络错误：${e.message}"
        }
    }

    /**
     * 撞码判定：6 位纯数字且落在可转债权段（110/111/113/118/123/127/128）。
     * 这些号段与场外基金重叠，不能再用号段直接定类型。
     */
    fun ambiguousDigits(raw: String): String? {
        val trimmed = raw.trim()
        return trimmed.takeIf {
            it.length == 6 && it.all { c -> c.isDigit() } &&
                StockCodeManager.isConvertibleBondCode(it)
        }
    }

    /** 可转债的规范形态：沪市 110/111/113/118 → sh，深市 123/127/128 → sz */
    fun bondSymbolFor(digits: String): String {
        val prefix = if (digits.take(3) in StockCodeManager.SH_CONVERTIBLE_BOND_PREFIXES) "sh" else "sz"
        return prefix + digits
    }

    /**
     * 按已确定的类型落定撞码：把代码改写成该类型的规范形态，避免保存时
     * normalizeSymbol / buildAssetFromInput 再按号段猜一次。
     */
    fun applyAmbiguousResolution(
        digits: String,
        type: AssetType,
        stock: StockQuote?,
        fund: FundQuote?
    ) {
        selectedType = type
        applyAccountForType(type)
        if (!currencyTouched) currency = defaultCurrencyForType(type)
        when (type) {
            AssetType.STOCK -> {
                symbol = bondSymbolFor(digits)
                stockInfo = stock
                fundInfo = null
                applyAutoFill(stock?.name, stock?.price)
            }
            AssetType.FUND -> {
                symbol = StockCodeManager.FUND_PREFIX + digits
                fundInfo = fund
                stockInfo = null
                applyAutoFill(fund?.name, fund?.price)
            }
            else -> Unit
        }
        loadError = if (stock == null && fund == null) "未找到该代码，请手动输入名称" else null
    }

    // 自动识别并查询，带防抖（#6）：连续输入只在最后一次停下 500ms 后才真正发请求，
    // 避免「600519」逐字符触发 4~6 次网络、弱网下卡片与圈一直闪。
    LaunchedEffect(symbol, selectedType) {
        // 立即清掉旧代码的行情显示，避免残留上一条代码的卡片
        fundInfo = null
        stockInfo = null
        loadError = null

        // 存款/负债没有行情可查，切到这些类型时直接跳过，别白发一次网络请求
        if (!symbolVisible || symbol.isBlank()) {
            return@LaunchedEffect
        }

        // fund_ + 深市转债（123/127/128）：前缀是历史污染，先改写成场内形态再识别。
        // 不改写的话会被前缀判成场外基金，自动选中「基金」后保存出
        // FUND + fund_127110 这种天天基金查无此码、永远取不到价的坏行。
        if ((selectedType == AssetType.STOCK || selectedType == AssetType.FUND) &&
            SymbolPolicy.isFundPrefixedDeepConvertibleBond(symbol)
        ) {
            val target = SymbolPolicy.resolve(selectedType, symbol).symbol
            if (symbol != target) {
                symbol = target
                return@LaunchedEffect
            }
        }

        // 防抖：连续输入时 effect 会反复重启（symbol 变化），delay 被打断不查；
        // 只有停手 500ms 后这一轮才会真正走到下面的查询。
        delay(SYMBOL_DEBOUNCE_MS)

        // 撞码（可转债权段与场外基金号段重叠）：不能再用号段猜类型，必须同时问两个源。
        // 必须在下面的「按分类自动定类型」之前拦截，否则会先被号段判成 STOCK。
        // 只处理证券/基金两个 chip；加密货币输入数字代码时保持原流程。
        val ambiguous = ambiguousDigits(symbol)
        if (ambiguous != null && (selectedType == AssetType.STOCK || selectedType == AssetType.FUND)) {
            isLoading = true
            try {
                // 用户已手动点过类型 chip：以手动选择为准，不弹窗、不套记忆，
                // 只把代码改写成该类型的规范形态（否则 FUND + 纯数字会被校验拦住）。
                if (userPickedType) {
                    if (selectedType == AssetType.STOCK) {
                        val target = bondSymbolFor(ambiguous)
                        if (symbol != target) symbol = target
                        val (outcome, quote) = lookupStock(target)
                        applyAmbiguousResolution(ambiguous, AssetType.STOCK, quote, null)
                        if (outcome != StockLookupOutcome.HIT) {
                            loadError = if (outcome == StockLookupOutcome.FAILED) {
                                "行情源暂时不可用，请稍后重试或手动输入名称"
                            } else {
                                "未找到该代码，请手动输入名称"
                            }
                        }
                    } else {
                        val target = StockCodeManager.FUND_PREFIX + ambiguous
                        if (symbol != target) symbol = target
                        val quote = lookupFund(ambiguous)
                        applyAmbiguousResolution(ambiguous, AssetType.FUND, null, quote)
                        if (quote == null) loadError = "未找到该代码，请手动输入名称"
                    }
                    return@LaunchedEffect
                }

                val remembered = prefs.loadAmbiguousCodeChoice(ambiguous)
                if (remembered != null) {
                    // 用户选过：按记忆类型只查对应源，不再弹窗
                    when (remembered) {
                        AssetType.STOCK -> {
                            val (outcome, quote) = lookupStock(bondSymbolFor(ambiguous))
                            applyAmbiguousResolution(ambiguous, AssetType.STOCK, quote, null)
                            if (outcome != StockLookupOutcome.HIT) {
                                loadError = if (outcome == StockLookupOutcome.FAILED) {
                                    "行情源暂时不可用，请稍后重试或手动输入名称"
                                } else {
                                    "未找到该代码，请手动输入名称"
                                }
                            }
                        }
                        AssetType.FUND -> {
                            val quote = lookupFund(ambiguous)
                            applyAmbiguousResolution(ambiguous, AssetType.FUND, null, quote)
                            if (quote == null) loadError = "未找到该代码，请手动输入名称"
                        }
                        else -> Unit
                    }
                    return@LaunchedEffect
                }

                val (stockOutcome, stockQuote) = lookupStock(bondSymbolFor(ambiguous))
                val fundQuote = lookupFund(ambiguous)
                when {
                    // 两边都命中：不猜，弹一次二选一，选择按 6 位代码全局记住
                    stockOutcome == StockLookupOutcome.HIT && stockQuote != null && fundQuote != null ->
                        ambiguousChoice = AmbiguousCodeChoice(ambiguous, stockQuote, fundQuote)
                    // 只有股票源命中 → 可转债（按股票口径）
                    stockOutcome == StockLookupOutcome.HIT && stockQuote != null ->
                        applyAmbiguousResolution(ambiguous, AssetType.STOCK, stockQuote, null)
                    // 只有基金源命中 → 场外基金
                    fundQuote != null ->
                        applyAmbiguousResolution(ambiguous, AssetType.FUND, null, fundQuote)
                    // 两边都没命中：保持用户已选类型，不自动改
                    else -> {
                        loadError = if (stockOutcome == StockLookupOutcome.FAILED) {
                            "行情源暂时不可用，请稍后重试或手动输入名称"
                        } else {
                            "未找到该代码，请手动输入名称"
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                loadError = "网络错误：${e.message}"
            } finally {
                isLoading = false
            }
            return@LaunchedEffect
        }

        val cat = detectedCategory
        if (cat == null || cat == CodeCategory.UNKNOWN) {
            if (symbol.length >= 4 && selectedType == AssetType.STOCK) {
                // 无法识别但用户选了股票，走行情门面兜底
                isLoading = true
                try {
                    if (tryStockAPI(quotes.formatStockCode(symbol)) != StockLookupOutcome.HIT) {
                        loadError = "未找到该代码，请手动输入名称"
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    loadError = "网络错误：${e.message}"
                } finally {
                    isLoading = false
                }
            }
            return@LaunchedEffect
        }

        // 自动设置资产类型：仅当用户没手动选过类型时才根据代码自动识别，
        // 尊重用户在类型 chip 上的显式选择（#21）
        if (!userPickedType) {
            val detectedType = when (cat) {
                // 可转债是场内品种，新浪认 sz/sh 前缀：带前缀的保持原样，纯数字
                // 123/127/128 段由 formatStockCode 补成 sz 前缀，自动落 STOCK 查股票源
                CodeCategory.STOCK, CodeCategory.US_STOCK, CodeCategory.CONVERTIBLE_BOND -> AssetType.STOCK
                CodeCategory.ETF, CodeCategory.LOF, CodeCategory.EXCHANGE_FUND, CodeCategory.OTC_FUND -> AssetType.FUND
                else -> null
            }
            if (detectedType != null && detectedType != selectedType) {
                selectedType = detectedType
                // 代码自动改类型时同样按新类型换预填账户，且不动用户手填的账户
                applyAccountForType(detectedType)
            }
        }

        isLoading = true
        try {
            when (cat) {
                CodeCategory.STOCK, CodeCategory.US_STOCK, CodeCategory.CONVERTIBLE_BOND,
                CodeCategory.ETF, CodeCategory.LOF, CodeCategory.EXCHANGE_FUND -> {
                    // 股票/场内基金 → 走行情门面（多源容错 + 60s TTL + 单飞）
                    val stockOutcome = tryStockAPI(quotes.formatStockCode(symbol))
                    if (stockOutcome != StockLookupOutcome.HIT) {
                        // 号段不总是对的（如 003537 招商招利宝货币落在深市股票 000-003 段），
                        // 但「股票源没取到」不等于「这不是股票」：网络/超时/熔断时回落基金源，
                        // 会把 000001 这类真实股票静默纠成同码基金、按基金净值永久计价。
                        // 只有源明确查无此码（NOT_FOUND）才允许回落，见 shouldFallbackToFundSource。
                        if (shouldFallbackToFundSource(cat, symbol, stockOutcome)) {
                            tryFundAPI()
                        } else if (stockOutcome == StockLookupOutcome.FAILED) {
                            loadError = "行情源暂时不可用，请稍后重试或手动输入名称"
                        } else {
                            loadError = "未找到该代码，请手动输入名称"
                        }
                    }
                }
                CodeCategory.OTC_FUND -> {
                    // 场外基金 → 天天基金API
                    tryFundAPI()
                }
                else -> {}
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            loadError = "网络错误：${e.message}"
        } finally {
            isLoading = false
        }
    }

    // 校验结果由纯函数统一出，字段红字与「能否提交」读同一份，不可能互相打架。
    // 名称留空时用代码兜底（行情取不到也能保存），校验规则本身不变：
    // 存款/负债没有代码，名称仍按原规则必填。
    val errors by remember {
        derivedStateOf {
            validateAssetInput(
                selectedType = selectedType,
                name = name.trim().ifBlank { symbol.trim().uppercase() },
                symbol = symbol,
                account = account,
                balance = balance,
                purchasePrice = purchasePrice,
                interestRate = interestRate,
                // 利率必填仅存款；贷款选填（留空表示不计息）
                rateRequired = isDeposit,
                // 撞码且两个源都没查到时，保持用户已选类型，不用号段把选择否掉
                preserveSelectedType = ambiguousDigits(symbol) != null
            )
        }
    }

    // 「碰过」的字段才报错。否则一打开弹窗，空的必填项全红，
    // 用户还没输入就被判错，体验等于打了脸。
    var touched by remember { mutableStateOf(setOf<String>()) }
    fun markTouched(field: String) {
        touched = touched + field
        // 用户改了任意字段就把底部旧汇总提示撤掉，避免「字段已修好底部还挂旧错」（#11）
        saveError = null
    }

    val allFields = setOf("name", "account", "balance", "symbol", "price", "rate")
    /** 只在该字段已经被碰过时显示红字 */
    fun errorFor(field: String, error: FieldError?): String? =
        if (field in touched) error?.message else null

    // 重复持仓提示（#2）：与保存时的 (symbol, account) 合并判定保持同一口径。
    // 判定逻辑抽成纯函数，避免提示按 type 过滤、合并却不看 type 的静默合并。
    val duplicateWarning by remember(symbol, account, selectedType, existingAssets) {
        derivedStateOf {
            duplicateHoldingWarning(selectedType, symbol, account, existingAssets)
        }
    }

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
                        onSelectType = { type ->
                            selectedType = type
                            // 用户手动选过类型：后续代码自动识别不再覆盖（#21）
                            userPickedType = true
                            // 按新类型换预填账户（用户手动改过的账户保留）
                            applyAccountForType(type)
                            // 切类型时按类型给币种一个合理默认——但只在用户没手动改过币种时
                            // 才覆盖，否则用户精心选好的 USD 点一下别的类型就被打回 CNY（#14）
                            if (!currencyTouched) currency = defaultCurrencyForType(type)
                            fundInfo = null
                            stockInfo = null
                            loadError = null
                        }
                    )

                    // 基本信息：先填代码（行情自动带出名称/单价），名称默认收起
                    DialogSectionHeader("基本信息")

                    if (symbolVisible) {
                        AssetSymbolField(
                            symbol = symbol,
                            onSymbolChange = {
                                symbol = it
                                markTouched("symbol")
                                // 代码变化：清掉由行情自动填入、且用户没手动改过的名称/单价（#1）。
                                // 用户手填或手改过的值保留，避免「换代码后名称/单价还留着上一只标的」。
                                if (autoFilledName != null && name == autoFilledName) {
                                    name = ""
                                    autoFilledName = null
                                }
                                if (autoFilledPrice != null && purchasePrice == autoFilledPrice) {
                                    purchasePrice = ""
                                    autoFilledPrice = null
                                }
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
                                    name = it
                                    markTouched("name")
                                    // 用户手动改了名称 → 不再是行情自动填的
                                    if (name != autoFilledName) autoFilledName = null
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
                                name = it
                                markTouched("name")
                                if (name != autoFilledName) autoFilledName = null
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
                            account = it
                            accountTouched = true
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
                        val autoPrice = when {
                            fundInfo?.price != null && (fundInfo?.price ?: 0.0) > 0 -> fundInfo?.price
                            stockInfo?.price != null -> stockInfo?.price
                            else -> null
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.Top
                        ) {
                            AssetBalanceField(
                                balance = balance,
                                onBalanceChange = {
                                    // 加密货币允许负余额（借币/欠币，Asset.kt 已放开），其它类型不允许（#12）
                                    balance = sanitizeDecimalInput(it, selectedType == AssetType.CRYPTO)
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
                                onPriceChange = {
                                    purchasePrice = sanitizeDecimalInput(it)
                                    markTouched("price")
                                    // 用户手动改了价格 → 不再是自动填，提示撤掉（#10）
                                    if (purchasePrice != autoFilledPrice) autoFilledPrice = null
                                },
                                autoPrice = autoPrice,
                                // 仅当价格仍等于行情自动填值时才显示"已按行情价自动填充"（#10）
                                isAutoFilled = autoFilledPrice != null && purchasePrice == autoFilledPrice,
                                error = errorFor("price", errors.price),
                                focusRequester = priceFocus,
                                onNext = { focusAfter("price") },
                                modifier = Modifier.weight(1f)
                            )
                        }
                    } else {
                        AssetBalanceField(
                            balance = balance,
                            onBalanceChange = {
                                // 加密货币允许负余额（借币/欠币，Asset.kt 已放开），其它类型不允许（#12）
                                balance = sanitizeDecimalInput(it, selectedType == AssetType.CRYPTO)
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
                        onCurrencyChange = {
                            currency = it
                            currencyTouched = true
                        }
                    )

                    if (showRate) {
                        AssetInterestRateField(
                            interestRate = interestRate,
                            onRateChange = {
                                interestRate = sanitizeDecimalInput(it)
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

                    // 备注：默认收成一行，点开才展开输入框
                    if (notesExpanded) {
                        DialogSectionHeader("备注")
                        AssetNotesField(
                            notes = notes,
                            onNotesChange = { notes = it },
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
                        if (!errors.isValid) {
                            saveError = errors.summary
                            // 滚到第一个出错的字段：requestFocus 会让 TextField 进入可视区，
                            // 否则标红的那一项很可能还在滚动区外，用户压根看不见。
                            errors.firstField?.let { focusField(it) }
                            return@AssetFormActions
                        }
                        isSaving = true
                        saveError = null
                        // Asset 的 init 里有 require(...)，构造本身会抛异常；
                        // 这里运行在主线程且没有任何兜底，抛出去就是整 App 崩溃
                        val asset = try {
                            buildAssetFromInput(
                                selectedType = selectedType,
                                // 与校验同一口径：名称留空 → 用代码兜底
                                name = name.trim().ifBlank { symbol.trim().uppercase() },
                                symbol = symbol,
                                account = account,
                                balance = balance,
                                purchasePrice = purchasePrice,
                                interestRate = interestRate,
                                notes = notes,
                                fundPrice = fundInfo?.price,
                                stockPrice = stockInfo?.price,
                                currency = currency,
                                dueDate = dueDate,
                                // 行情命中证据：号段判不出时（如 003537 招商招利宝货币落在
                                // 深市股票段）由「只有基金源查到」纠正为基金。双命中时
                                // buildAssetFromInput 维持号段判定，避免误伤 000001 平安银行。
                                fundQuoteHit = fundInfo?.price?.let { it > 0.0 } == true,
                                stockQuoteHit = stockInfo?.price?.let { it > 0.0 } == true,
                                // 撞码且两个源都没查到时，按用户已选类型落库
                                preserveSelectedType = ambiguousDigits(symbol) != null
                            )
                        } catch (e: Exception) {
                            // 别把 loader 留在转圈状态——那会让"添加"按钮永久禁用且没有任何提示
                            isSaving = false
                            saveError = e.message ?: "资产数据不合法"
                            return@AssetFormActions
                        }
                        // 记住本次账户，下次打开**同类**表单时预填。用构造后的值：
                        // asset.type 即 buildAssetFromInput 算出的 effectiveType（STOCK + 基金代码
                        // 会校正为 FUND），asset.account 已 trim；避免按 STOCK 读、按 FUND 存错位。
                        prefs.saveLastAssetAccount(asset.type, asset.account)
                        onConfirm(asset)
                    },
                    isSaving = isSaving,
                    saveError = saveError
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
        ambiguousChoice?.let { choice ->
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
                        onClick = {
                            prefs.saveAmbiguousCodeChoice(choice.digits, AssetType.STOCK)
                            ambiguousChoice = null
                            applyAmbiguousResolution(
                                choice.digits,
                                AssetType.STOCK,
                                choice.stock,
                                null
                            )
                        }
                    ) { Text("记作可转债") }
                },
                dismissButton = {
                    TextButton(
                        onClick = {
                            prefs.saveAmbiguousCodeChoice(choice.digits, AssetType.FUND)
                            ambiguousChoice = null
                            applyAmbiguousResolution(
                                choice.digits,
                                AssetType.FUND,
                                null,
                                choice.fund
                            )
                        }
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
 * 撞码二选一的待确认信息。
 *
 * 只有股票源与基金源**都**命中时才会创建；两份行情都带名称/价格，用户选完后
 * 直接回填对应那一份，不再重新请求。
 */
private data class AmbiguousCodeChoice(
    val digits: String,
    val stock: StockQuote,
    val fund: FundQuote
)

/** 代码查询防抖时长（毫秒）：连续输入只在停手这么久后才真正发请求（#6）。 */
private const val SYMBOL_DEBOUNCE_MS = 500L
