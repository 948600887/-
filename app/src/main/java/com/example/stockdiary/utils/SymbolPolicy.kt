package com.example.stockdiary.utils

import com.example.stockdiary.database.AssetType

/**
 * 归一后的资产类型与代码。
 *
 * 两者必须**成对**使用：只改 symbol 不改 type（或反向）会落成「类型与代码形态矛盾」的行，
 * 同步按 type 分派数据源时永远取不到价。历史上 `STOCK + fund_127110`、`FUND + sz127110`
 * 这类坏行都来自两处各改一半。
 */
data class ResolvedSymbol(val type: AssetType, val symbol: String)

/**
 * 资产类型与代码归一的唯一入口。
 *
 * 背景：同一套「按号段/前缀定类型 + 按类型归一代码」逻辑原先在三个地方各写一遍
 * （[com.example.stockdiary.ui.dialogs.buildAssetFromInput]、编辑页保存、
 * [com.example.stockdiary.data.repository.AssetRepository.addOrUpdateStockAsset]），
 * 于是某一处修好了、另两处还在产出坏行。现在统一走 [resolve]，三处只负责传参。
 *
 * ## 两种模式
 *
 * - 默认（新增表单 / 仓库写入）：类型可能来自自动识别，按号段 + 行情命中证据纠偏；
 * - [explicitType] = true（编辑页）：类型是用户点 chip 的显式选择，只归一代码、不改类型。
 *
 * ## 已确认的口径（不要改）
 *
 * - 撞码（6 位纯数字且落在可转债权段）：两个源都没查到时以用户已选类型为准，
 *   不按号段把选择否掉（[preserveSelectedType]）；
 * - 沪市 110/111/113/118 与真场外基金（110022 等）重叠，纯数字不自动判转债；
 * - 深市 123/127/128 没有已知真场外基金：纯数字按转债落 `sz`，带 `fund_` 前缀的
 *   属于历史污染，同样落成 `sz` —— 这是本次新增规则，堵住「新增 `fund_` 前缀仍落坏行」。
 */
object SymbolPolicy {

    /**
     * 是否「撞码」形态：6 位纯数字且落在可转债权段（110/111/113/118/123/127/128）。
     *
     * 这些号段与场外基金号段重叠，离线无法判断归属，新增录入必须两个源都问一遍；
     * 都查不到时保持用户已选类型。
     */
    fun isAmbiguousConvertibleBondSymbol(symbol: String): Boolean {
        val trimmed = symbol.trim()
        return trimmed.length == 6 && trimmed.all { it.isDigit() } &&
            StockCodeManager.isConvertibleBondCode(trimmed)
    }

    /** 可转债的规范形态：沪市 110/111/113/118 → `sh`，深市 123/127/128 → `sz`。 */
    fun convertibleBondSymbol(digits: String): String =
        (if (digits.take(3) in StockCodeManager.SH_CONVERTIBLE_BOND_PREFIXES) "sh" else "sz") + digits

    /**
     * `fund_` 前缀 + 深市可转债权段（123/127/128）：前缀是历史污染。
     *
     * 这三段没有已知真场外基金，`fund_127110` 只可能是被旧版错误标成基金的转债。
     * 录入/写入时直接按场内转债归一，否则会存成永远取不到价的
     * `FUND + fund_127110`（天天基金查无此码）。
     *
     * 沪市 110/111/113/118 不在此列：同号可能是真基金（110022），只能交给用户选择。
     */
    fun isFundPrefixedDeepConvertibleBond(symbol: String): Boolean {
        val trimmed = symbol.trim()
        return StockCodeManager.hasFundPrefix(trimmed) &&
            StockCodeManager.isPureDigitConvertibleBondCode(StockCodeManager.extractDigits(trimmed))
    }

    /**
     * @param selectedType 用户选择（或调用方声明）的资产类型
     * @param rawSymbol 用户输入/上游传入的原始代码
     * @param fundQuoteHit 基金源是否明确查到（有名称、非 0 价）
     * @param stockQuoteHit 股票源是否明确查到
     * @param preserveSelectedType 撞码且两个源都没查到：保持 [selectedType]，不按号段猜
     * @param explicitType true 表示类型是显式选择（编辑页），只归一代码不改类型
     */
    fun resolve(
        selectedType: AssetType,
        rawSymbol: String,
        fundQuoteHit: Boolean = false,
        stockQuoteHit: Boolean = false,
        preserveSelectedType: Boolean = false,
        explicitType: Boolean = false
    ): ResolvedSymbol {
        val trimmed = rawSymbol.trim()
        if (trimmed.isEmpty()) return ResolvedSymbol(selectedType, "")

        if (explicitType) {
            return ResolvedSymbol(selectedType, normalizeForExplicitType(selectedType, trimmed))
        }

        // fund_ + 深市转债：前缀按污染处理，优先级高于撞码保留与号段纠偏。
        // 只对证券/基金生效；其它类型的错配由校验层拦住。
        if (selectedType == AssetType.STOCK || selectedType == AssetType.FUND) {
            val deepDigits = deepConvertibleBondDigits(trimmed)
            if (deepDigits != null) return ResolvedSymbol(AssetType.STOCK, "sz$deepDigits")
        }

        val ambiguousCode = isAmbiguousConvertibleBondSymbol(trimmed)
        // 类型与代码号段自洽校正：手选「证券」却填基金号段 → 校正为 FUND（证券 chip 涵盖股票+基金）。
        // 号段判不出的重叠代码（003537 落进深市股票段）只在「基金源明确命中、股票源没命中」时纠偏；
        // 双命中（000001 平安银行/华夏成长）或都没命中时维持号段判定，宁可走错源也不误伤真股票。
        val effectiveType = if (preserveSelectedType && ambiguousCode &&
            (selectedType == AssetType.STOCK || selectedType == AssetType.FUND)
        ) {
            selectedType
        } else if (selectedType == AssetType.STOCK) {
            when (StockCodeManager.classifyCode(trimmed)) {
                StockCodeManager.CodeCategory.ETF, StockCodeManager.CodeCategory.LOF,
                StockCodeManager.CodeCategory.EXCHANGE_FUND, StockCodeManager.CodeCategory.OTC_FUND ->
                    AssetType.FUND
                // 可转债是股票-like 场内品种，显式留在 STOCK：带市场前缀的 sz127110 保持原样，
                // 纯数字 127110 由 normalizeSymbol 补成 sz127110。
                StockCodeManager.CodeCategory.CONVERTIBLE_BOND -> AssetType.STOCK
                StockCodeManager.CodeCategory.STOCK ->
                    if (fundQuoteHit && !stockQuoteHit) AssetType.FUND else selectedType
                else -> selectedType
            }
        } else {
            selectedType
        }

        val normalizedSymbol = when {
            // 撞码且保持用户选择：按所选类型落成规范形态，避免 normalizeSymbol 再按号段猜
            preserveSelectedType && ambiguousCode && effectiveType == AssetType.STOCK &&
                selectedType == AssetType.STOCK ->
                convertibleBondSymbol(StockCodeManager.extractDigits(trimmed))
            preserveSelectedType && ambiguousCode && effectiveType == AssetType.FUND &&
                selectedType == AssetType.FUND ->
                StockCodeManager.FUND_PREFIX + StockCodeManager.extractDigits(trimmed)
            // 号段判 STOCK 但行情证明是基金（003537 落进深市股票段）：normalizeSymbol 只对
            // 场外号段补 fund_，这类代码号段不认，会落成 sz003537 走股票源失败，这里直接补前缀。
            effectiveType == AssetType.FUND && selectedType == AssetType.STOCK &&
                StockCodeManager.classifyCode(trimmed) == StockCodeManager.CodeCategory.STOCK &&
                trimmed.length == 6 && trimmed.all { it.isDigit() } ->
                StockCodeManager.FUND_PREFIX + trimmed
            effectiveType == AssetType.STOCK || effectiveType == AssetType.FUND ->
                StockCodeManager.normalizeSymbol(trimmed)
            // 加密货币归一路径与写入/读侧共用 StockCodeManager.normalizeSymbolForType
            // （豁免 #loan/#collateral 后缀；消除第三份内联表达式）。
            effectiveType == AssetType.CRYPTO ->
                StockCodeManager.normalizeSymbolForType(AssetType.CRYPTO, trimmed)
            else -> trimmed
        }
        return ResolvedSymbol(effectiveType, normalizedSymbol)
    }

    /**
     * 编辑页代码归一：类型由用户显式选择，这里只保证代码与所选类型形态一致。
     *
     * 与 [resolve] 的默认模式不同，这里**不按号段改类型**——编辑页没有自动识别，
     * 用户的 chip 就是唯一依据。唯一需要改写代码形态的是 `fund_` + 可转债权段切到
     * STOCK：那是被旧版误写成基金形态的转债，不改回 `sh`/`sz` 会保存出
     * `STOCK + fund_127110`，股票源永远取不到价。
     */
    private fun normalizeForExplicitType(type: AssetType, trimmed: String): String = when (type) {
        AssetType.STOCK, AssetType.FUND -> {
            val digits = StockCodeManager.extractDigits(trimmed)
            if (type == AssetType.STOCK && StockCodeManager.hasFundPrefix(trimmed) &&
                StockCodeManager.isConvertibleBondCode(digits)
            ) {
                convertibleBondSymbol(digits)
            } else {
                StockCodeManager.normalizeSymbol(trimmed)
            }
        }
        // 编辑页对加密货币沿用 trim：与新增页的「去分隔符 + 转大写」不同，
        // 这里不动用户已存的交易对形态，避免改写已有代码。
        AssetType.CRYPTO -> trimmed
        // 存款 / 负债没有代码概念：从股票改过来时清掉残留旧代码。
        else -> ""
    }

    /** `fund_` + 123/127/128 的纯数字部分；不是该形态则返回 null。 */
    private fun deepConvertibleBondDigits(trimmed: String): String? {
        val digits = StockCodeManager.extractDigits(trimmed)
        if (!StockCodeManager.isPureDigitConvertibleBondCode(digits)) return null
        val isPureDigits = trimmed.length == 6 && trimmed.all { it.isDigit() }
        return if (isPureDigits || StockCodeManager.hasFundPrefix(trimmed)) digits else null
    }
}
