package com.example.stockdiary.ui.dialogs

import com.example.stockdiary.database.AssetType
import com.example.stockdiary.data.repository.AssetWriteSanitizer
import com.example.stockdiary.utils.StockCodeManager
import com.example.stockdiary.utils.SymbolPolicy
import com.example.stockdiary.utils.requiresWholeQuantity

/**
 * 「添加资产」表单的纯校验逻辑。
 *
 * 抽出来的理由：原先校验分散在两处且各写各的——
 * AddAssetDialog 里有一个 isValid（决定能不能提交），每个字段构件里又各有一套
 * isError/supportingText 判断（决定红不红、提示什么）。两处判断一旦漂移，
 * 就会出现「按钮能点但字段标红」或者反过来。现在统一由 [validateAssetInput] 出结果，
 * [isValid] 和各字段的红字都读同一份，不可能再打架。
 *
 * 这里是纯 Kotlin，不碰 Compose，可以直接在 JVM 上单测。
 */

/** 单个字段的错误：[label] 用于汇总提示（"请检查：资产名称"），[message] 用于字段下方的红字。 */
data class FieldError(val label: String, val message: String)

/**
 * 各字段的校验结果，null 表示该字段没问题。
 * 字段顺序即界面上的自上而下顺序，[firstField] 依此决定该滚到/聚焦哪一个。
 */
data class AssetInputErrors(
    val name: FieldError? = null,
    val symbol: FieldError? = null,
    val account: FieldError? = null,
    val balance: FieldError? = null,
    val price: FieldError? = null,
    val rate: FieldError? = null
) {
    val isValid: Boolean
        get() = name == null && symbol == null && account == null &&
            balance == null && price == null && rate == null

    /** 第一个出错的字段名，用于聚焦并滚入可视区；全部合法则为 null */
    val firstField: String?
        get() = when {
            name != null -> "name"
            symbol != null -> "symbol"
            account != null -> "account"
            balance != null -> "balance"
            price != null -> "price"
            rate != null -> "rate"
            else -> null
        }

    /** 汇总提示，如「请检查：资产名称、账户/平台」；全部合法则为 null */
    val summary: String?
        get() = listOfNotNull(name, symbol, account, balance, price, rate)
            .takeIf { it.isNotEmpty() }
            ?.joinToString("、") { it.label }
            ?.let { "请检查：$it" }
}

/** 需要行情价格的资产类型：没有代码就永远同步不到价格，也不参与导入回放/持仓合并/分红匹配。 */
internal fun isSymbolRequired(type: AssetType): Boolean =
    type == AssetType.STOCK || type == AssetType.FUND || type == AssetType.CRYPTO

/**
 * 是否「撞码」形态：6 位纯数字且落在可转债权段。
 *
 * 这些号段与场外基金号段重叠（`110022` 易方达消费 vs `110059` 浦发转债），
 * 离线无法判断。新增录入必须两个源都问一遍；都查不到时保持用户已选类型，
 * 校验也不能再用号段把用户的选择否掉。
 */
internal fun isAmbiguousConvertibleBondSymbol(symbol: String): Boolean =
    SymbolPolicy.isAmbiguousConvertibleBondSymbol(symbol)

/**
 * 编辑页按类型归一代码。
 *
 * 普通情况等价于 [StockCodeManager.normalizeSymbolForType]；唯一例外是
 * `fund_` + 可转债权段在切到 STOCK 时：那是被旧版误写成基金形态的可转债，
 * 必须改回 `sh` / `sz` 形态。否则会保存出「类型 STOCK + symbol fund_127110」，
 * 校验不拦、界面也不报错，但同步按 type 走股票源，价格永远取不到。
 *
 * `fund_` + 非可转债权段（真场外基金）保持不动；基金类型也保持 `fund_`。
 */
internal fun normalizeSymbolForEditType(type: AssetType, raw: String): String =
    when (type) {
        // 证券 / 基金：与保存时同一份 SymbolPolicy，避免 chip 预览与落库形态分叉
        AssetType.STOCK, AssetType.FUND ->
            SymbolPolicy.resolve(type, raw, explicitType = true).symbol
        // 其它类型沿用落库侧同一口径：加密货币豁免 #loan/#collateral 后缀、
        // 其余去分隔符转大写，存款/负债原样（保存时再清空）。
        else -> AssetWriteSanitizer.normalizeStoredSymbol(type, raw.trim())
    }

/**
 * 类型与代码号段是否矛盾（#7）。
 *
 * 只在「手动选了类型、又填了与之不符的代码」时拦截——自动识别路径会按代码定类型，
 * 不会触发。规则：
 * - 选了「基金」却填了股票号段代码（如 600519）→ 矛盾；
 * - 选了「虚拟货币」却填了可识别的股票/基金代码（如 600519 / 510050）→ 矛盾；
 * - 选了「证券(STOCK)」却填了基金号段代码 → 不拦，由 [buildAssetFromInput] 校正为 FUND
 *   （「证券」chip 本就统涵盖股票与基金）；
 * - 代码无法识别（UNKNOWN，如超过 5 位字母的 BTCUSDT）→ 不拦，交由同步链路判断。
 */
private fun typeSymbolMismatch(type: AssetType, symbol: String): FieldError? {
    if (!isSymbolRequired(type)) return null
    if (symbol.isBlank()) return null
    val cat = StockCodeManager.classifyCode(symbol)
    return when {
        type == AssetType.FUND && cat == StockCodeManager.CodeCategory.STOCK ->
            FieldError("代码", "该代码识别为股票，与「基金」类型不符，请确认类型或代码")
        type == AssetType.FUND && cat == StockCodeManager.CodeCategory.US_STOCK ->
            FieldError("代码", "该代码识别为美股，与「基金」类型不符，请确认类型或代码")
        // 可转债按股票口径取价/分红，选 FUND 却填 sz127110 或纯数字 127110 必须拦住，
        // 否则会落成 type=FUND + sz 前缀的畸形资产，取价走天天基金查无此码
        // （110022/100038/121003 仍判 OTC_FUND，不会被这里拦）
        type == AssetType.FUND && cat == StockCodeManager.CodeCategory.CONVERTIBLE_BOND ->
            FieldError("代码", "该代码识别为可转债，与「基金」类型不符，请确认类型或代码")
        // fund_ + 深市转债（123/127/128）：前缀是历史污染，该号段没有真场外基金。
        // 不拦会落成 FUND + fund_127110，天天基金查无此码，永远取不到价。
        type == AssetType.FUND && SymbolPolicy.isFundPrefixedDeepConvertibleBond(symbol) ->
            FieldError("代码", "该代码识别为可转债，与「基金」类型不符，请确认类型或代码")
        // 虚拟货币侧刻意放过美股分类：`BTC` / `ETH` 这类纯字母既是合法 ticker 形态，
        // 也是用户常填的加密货币代码。
        // 纠错信号分两种：白名单代币化美股（SPY/SPYB/SPYBUSDT 等，见
        // UnifiedPriceService.BINANCE_TOKENIZED_US_TICKERS）在币安无盘时会回退美股源、
        // 以正常价展示——这是有意设计（币安买的就该留币安、按标的价计），不再靠失败暴露；
        // 其余错填代码仍由同步链路按取价失败暴露。两类都不在这里拦。
        type == AssetType.CRYPTO && cat != StockCodeManager.CodeCategory.UNKNOWN &&
            cat != StockCodeManager.CodeCategory.US_STOCK ->
            FieldError("代码", "该代码识别为${cat.label}，与「虚拟货币」类型不符，请确认")
        else -> null
    }
}

/**
 * 股票源查询的三种结局：命中 / 明确查无此码 / 网络或源故障。
 *
 * 区分后两者的理由：只有「源正常应答但查无此码」能证明该代码不是股票；
 * 网络 / 超时 / 熔断只是这次没取到，不能据此把真实股票纠成同码基金
 * （000001 既是平安银行也是华夏成长）。
 */
internal enum class StockLookupOutcome { HIT, NOT_FOUND, FAILED }

/**
 * 股票源没命中时，是否允许回落基金源（随后由 `buildAssetFromInput` 纠正类型）。
 *
 * - 场内基金（[StockCodeManager.CodeCategory.EXCHANGE_FUND]）：本来就该优先基金源，保持原回落；
 * - 股票号段纯数字：仅当股票源**确定性**查无此码时才回落，网络失败不回落；
 * - 其余（美股 / 可转债 / ETF / LOF）：不回落。
 */
internal fun shouldFallbackToFundSource(
    category: StockCodeManager.CodeCategory,
    symbol: String,
    stockOutcome: StockLookupOutcome
): Boolean = when {
    stockOutcome == StockLookupOutcome.HIT -> false
    category == StockCodeManager.CodeCategory.EXCHANGE_FUND -> true
    category == StockCodeManager.CodeCategory.STOCK ->
        symbol.all { it.isDigit() } && stockOutcome == StockLookupOutcome.NOT_FOUND
    else -> false
}

/**
 * 编辑已有资产时，回填类型的修正口径。
 *
 * 历史库里存在「代码形态已对、类型却错」的资产：转债 `sz127110` 停在 FUND、
 * 股票代码停在 FUND、基金代码停在 STOCK/CRYPTO……它们会被本文件的
 * [typeSymbolMismatch] 拦住，用户点保存永远过不去。这里按
 * [StockCodeManager.classifyCode] 的映射在回填阶段统一纠偏，口径与添加页
 * `buildAssetFromInput` 一致。
 *
 * 刻意不纠的例外（与 [typeSymbolMismatch] 的例外一致）：
 * - `fund_` 前缀是显式基金标记，优先级最高，`fund_110022` 这类真基金绝不动；
 * - 代码无法识别（UNKNOWN，如长 ticker）无从判断，交给同步链路暴露；
 * - CRYPTO + 美股分类：`BTC`/`ETH` 既是合法 ticker 形态也是美股代码；
 * - **可转债权段（110/111/113/118/123/127/128）一律不自动改类型**：这些号段与
 *   场外基金硬重叠，编辑页以用户已存的选择或手动选择为准，不再靠号段猜。
 *
 * 保存时代码仍会走 [com.example.stockdiary.utils.StockCodeManager.normalizeSymbol]
 * 归一，纯数字 127110 会补成 sz127110。
 */
internal fun correctedTypeForEdit(assetType: AssetType, symbol: String?): AssetType {
    val code = symbol ?: return assetType
    // fund_ 前缀是显式基金标记：已是 FUND 的真基金绝不动；但 STOCK/CRYPTO 类型
    // 配 fund_ 代码恰恰是错配，要纠回 FUND，不能在这里提前返回
    if (assetType == AssetType.FUND && StockCodeManager.hasFundPrefix(code)) return assetType
    val category = StockCodeManager.classifyCode(code)
    if (category == StockCodeManager.CodeCategory.UNKNOWN) return assetType
    if (assetType == AssetType.CRYPTO && category == StockCodeManager.CodeCategory.US_STOCK) return assetType
    // 撞码不自动改类型：同号可能真是场外基金。用户可手动切换，或保留已存类型。
    if (StockCodeManager.isConvertibleBondCode(StockCodeManager.extractDigits(code))) return assetType
    return category.toAssetType()
}

/** 5 位纯数字或 hk + 5 位数字：行情层无港股请求通道，录入侧拒收。 */
private fun isUnsupportedHkCode(symbol: String): Boolean {
    val s = symbol.trim()
    if (s.length == 5 && s.all { it.isDigit() }) return true
    return s.length == 7 && s.startsWith("hk", ignoreCase = true) &&
        s.substring(2).all { it.isDigit() }
}

/** 数量字段在不同类型下的叫法，错误提示要跟界面标签保持一致。 */
internal fun balanceLabel(type: AssetType): String = when (type) {
    AssetType.STOCK -> "持股数量"
    AssetType.FUND -> "持有份额"
    AssetType.CRYPTO -> "持有数量"
    AssetType.BANK_DEPOSIT -> "存款金额"
    AssetType.CREDIT_CARD -> "欠款金额"
    AssetType.LOAN -> "贷款余额"
    else -> "数量/金额"
}

/**
 * 校验表单输入。
 *
 * 与 [buildAssetFromInput] 的构造规则、以及 [com.example.stockdiary.database.Asset]
 * init 里的 require(...) 保持同一套口径，避免「界面说合法、构造时却抛异常」。
 */
fun validateAssetInput(
    selectedType: AssetType,
    name: String,
    symbol: String,
    account: String,
    balance: String,
    purchasePrice: String,
    interestRate: String,
    /**
     * 利率是否必填。新增资产时必须填（没有利率算不出到期收益）；
     * 编辑已有资产时留空表示「沿用原值」，所以传 false。
     */
    rateRequired: Boolean = true,
    /**
     * 撞码且两个源都没查到时为 true：此时保持用户已选类型，
     * 不再按号段把「基金 + 转债代码」判成矛盾。
     */
    preserveSelectedType: Boolean = false
): AssetInputErrors {
    val isDeposit = selectedType == AssetType.BANK_DEPOSIT
    // 参考单价只对"数量×单价=市值"的类型有意义：证券 + 加密货币。存款单价恒 1、负债按 balance 计,不适用。
    val priceApplies = selectedType == AssetType.STOCK ||
        selectedType == AssetType.FUND ||
        selectedType == AssetType.CRYPTO
    // 利率:存款(必填)与贷款(可选)都可能有
    val rateApplies = isDeposit || selectedType == AssetType.LOAN
    val wholeQuantityOnly = requiresWholeQuantity(selectedType, symbol)
    val balanceValue = balance.toDoubleOrNull()
    val priceValue = purchasePrice.toDoubleOrNull()
    val rateValue = interestRate.toDoubleOrNull()
    val qty = balanceLabel(selectedType)

    return AssetInputErrors(
        name = if (name.isBlank()) FieldError("资产名称", "必填") else null,

        symbol = if (isSymbolRequired(selectedType) && symbol.isBlank()) {
            FieldError("代码", "请填写代码，否则无法同步行情价格")
        } else if (isSymbolRequired(selectedType) && isUnsupportedHkCode(symbol)) {
            // 5 位港股代码在行情层没有 hk/rt_hk 请求通道，保存后只会永久取价失败且无提示。
            // 与其静默失败，不如在录入侧明确拒收。
            FieldError("代码", "暂不支持港股代码（5 位），请输入 6 位 A 股 / 基金代码")
        } else if (preserveSelectedType && isAmbiguousConvertibleBondSymbol(symbol)) {
            // 撞码且两个源都没查到时，用户已选类型是唯一依据，不再用号段否掉
            null
        } else {
            typeSymbolMismatch(selectedType, symbol)
        },

        account = if (account.isBlank()) FieldError("账户/平台", "必填") else null,

        balance = when {
            balanceValue == null -> FieldError(qty, "请输入有效数字")
            // toDoubleOrNull 对超长数字串返回 Infinity 而不是 null（如 400 个 9），
            // 必须显式判有限，否则 Infinity 通过校验落库后快照/备份被永久污染。
            !balanceValue.isFinite() -> FieldError(qty, "数值过大，请检查输入")
            // Asset 的 init 里有 require(balance >= 0)，这里必须同口径挡在前面。
            // 但加密货币允许负余额（币安借币/欠币，Asset.kt 已放开），故仅对其它类型拦负数。
            balanceValue < 0 && selectedType != AssetType.CRYPTO -> FieldError(qty, "不能为负数")
            // 场内基金份额只能整数；存量小数份额不改写，仅在录入/编辑输入时拦截并给出明确提示。
            wholeQuantityOnly && balanceValue % 1.0 != 0.0 ->
                FieldError(qty, "场内基金份额必须为整数")
            else -> null
        },

        // 参考单价是可选的：空着不报错，但填了就得是合法非负数；仅对有"单价"的类型生效
        price = when {
            !priceApplies -> null
            purchasePrice.isBlank() -> null
            priceValue == null -> FieldError("参考单价", "请输入有效数字")
            !priceValue.isFinite() -> FieldError("参考单价", "数值过大，请检查输入")
            priceValue < 0 -> FieldError("参考单价", "不能为负数")
            else -> null
        },

        // 存款/贷款的利率：存款新增时必填（没有利率就算不出到期收益/还款额），
        // 贷款选填；编辑时留空是合法的——表示「不改这一项」，回落到原值。
        rate = when {
            !rateApplies -> null
            interestRate.isBlank() -> if (rateRequired) {
                FieldError("年利率", "必填，请输入有效数字")
            } else {
                null
            }
            rateValue == null -> FieldError("年利率", "请输入有效数字")
            !rateValue.isFinite() -> FieldError("年利率", "数值过大，请检查输入")
            rateValue < 0 -> FieldError("年利率", "不能为负数")
            else -> null
        }
    )
}

/**
 * 把输入收敛成合法的小数串：只保留数字与**第一个**小数点，其余字符一律丢弃。
 *
 * 用于数量/单价/利率，挡掉 "1.2.3"、"12-"、"--3" 这类键盘能打出来但毫无意义的输入。
 * 注意是过滤而非拒绝——用户粘贴 "1,234.56" 会得到 "1234.56"，比整段拒绝更顺手。
 *
 * @param allowNegative 是否允许开头的负号（加密货币借币/欠币需要负余额，#12）。
 *   默认 false，保持「数量/单价都不允许负数」的旧行为，既有测试不受影响。
 */
fun sanitizeDecimalInput(input: String, allowNegative: Boolean = false): String {
    val negative = allowNegative && input.startsWith("-")
    val body = if (negative) input.substring(1) else input
    var seenDot = false
    val digits = buildString(body.length) {
        for (ch in body) {
            when {
                ch.isDigit() -> append(ch)
                ch == '.' && !seenDot -> {
                    seenDot = true
                    append(ch)
                }
            }
        }
    }
    return if (negative && digits.isNotEmpty()) "-$digits" else digits
}
