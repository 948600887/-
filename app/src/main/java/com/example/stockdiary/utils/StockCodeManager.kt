package com.example.stockdiary.utils

import androidx.compose.ui.graphics.Color
import com.example.stockdiary.database.AssetType
import java.util.Locale

/**
 * 股票代码管理器
 * 统一处理股票代码格式转换、市场推断、类型判断
 */
object StockCodeManager {

    /**
     * 场外份额的显式标记前缀的**规范形态**（`fund_400030`）。落库/缓存键一律用它。
     *
     * 基金E账户导出与天天基金份额都用它标「场外份额」，与场内代码**可以同号**：
     * 场外基金跟深市股票共用 00xxxx 号段，跟老三板共用 400xxx / 420xxx 号段。
     * 所以只按数字推类别必然出错，凡是要判类别的地方都得**先看这个前缀**。
     *
     * 注意：**输入**侧的识别比这一个常量宽 —— 分隔符还接受连字符与空格
     * （`fund-400030` / `fund 400030`，用户手输的常见写法），见 [hasFundPrefix]。
     * 但归一化的**输出**永远是本常量这一个形态。
     */
    const val FUND_PREFIX = "fund_"

    /** 前缀的字母部分（归一成小写比较，即大小写不敏感） */
    private const val FUND_PREFIX_WORD = "fund"

    /**
     * 前缀与代码之间允许的分隔符。
     *
     * `_` 是规范写法（[FUND_PREFIX]）；`-` 与空格是用户手输的常见变体。
     * 三者长度都是 1，所以 [stripFundPrefix] 可以统一 `drop(FUND_PREFIX.length)`。
     */
    private val FUND_PREFIX_SEPARATORS = charArrayOf('_', '-', ' ')

    /**
     * 是否带场外份额标记前缀。
     *
     * 识别口径：`fund` + **一个**分隔符（`_` / `-` / 空格），大小写不敏感，
     * 两端空白忽略。即 `fund_400030`、`FUND-400030`、`Fund 400030` 都算。
     *
     * 为什么要接受 `-` 和空格：`fund-400030`（东方添益债券）从前判不出前缀，
     * 于是落到号段推断 —— 4 开头 → `bj400030`，被 [isDelisted] 判成退市，
     * 同步走退市兜底只问 `fetchLastClose`，价格永久冻结；分红还会按东财股票口径
     * 查成空结果并写 7 天负缓存。前缀识别的宽松度直接决定这些金额对不对。
     *
     * 刻意**不**接受「无分隔符」（`fund400030`）：那会与真实代码 / 交易对撞名。
     * 多写的分隔符（`fund__400030`、`fund -400030`）不影响判定 —— 只看 `fund` 后的
     * 第一个字符；归一化（[normalizeSymbol]）时多余的字符由 [extractDigits] 一并吃掉
     * （注意这不是 [stripFundPrefix] 的职责，见其 KDoc）。这两条边界都由
     * `StockCodeManagerTest` 的 `hasFundPrefix` 用例逐个断言（见 AI_GUIDE §7 第 15 条）。
     *
     * 判定类函数一律先问它，再 fallback 到代码号段。
     */
    fun hasFundPrefix(symbol: String?): Boolean {
        if (symbol.isNullOrBlank()) return false
        val trimmed = symbol.trim()
        // 至少要有「fund + 分隔符 + 至少一个字符」；不够长直接 false，避免下标越界，
        // 也让光秃秃的 `fund` / `fund-` 不算前缀
        if (trimmed.length <= FUND_PREFIX_WORD.length + 1) return false
        if (!trimmed.startsWith(FUND_PREFIX_WORD, ignoreCase = true)) return false
        return trimmed[FUND_PREFIX_WORD.length] in FUND_PREFIX_SEPARATORS
    }

    /**
     * 剥掉场外份额前缀（大小写 / 分隔符不敏感），没带前缀时原样返回。
     *
     * 比 `removePrefix("fund_")` 稳：`removePrefix` 大小写敏感且只认下划线，
     * 于是 `FUND_400030`、`fund-400030` 都剥不掉，后面拿着带前缀的字符串去判号段 /
     * 请求接口，失败还是静默的。
     *
     * 三种分隔符都是 1 个字符，所以统一 `drop(FUND_PREFIX.length)`。
     *
     * ⚠️ **本函数只剥「前缀 + 1 个分隔符」，不做任何字符清理**，所以返回值未必是纯数字：
     * - `fund__400030` → `_400030`（多余的分隔符还在）
     * - `fund_ 400030` → ` 400030`（前缀后的空白还在）
     *
     * 调用方必须自己负责清洗，而这恰恰是**两条不同口径**的分水岭：
     * - 走 [extractDigits] 的调用方（[normalizeSymbol] / [isETF] / [classifyCode] 等）会
     *   过滤掉所有非数字字符，`_400030` / ` 400030` 都能洗干净；
     * - 走 [extractPureCode] 的调用方（`DividendBatchPrefetcher` / `DividendRepository` 里的
     *   场外基金分支）**只剥 sh/sz/bj 前缀、不过滤数字**，`_400030` 会原样留下。
     *   这些调用点喂进来的都是**已归一化入库的 symbol**（`normalizeSymbol` 保证是
     *   `fund_` + 纯数字），所以实际不会碰到多余分隔符；但不要据此认为本函数能兜底。
     *
     * 真实行为由 `StockCodeManagerTest` 的 `stripFundPrefix 只剥前缀不清理分隔符` 用例钉住。
     */
    fun stripFundPrefix(symbol: String): String =
        if (hasFundPrefix(symbol)) symbol.trim().drop(FUND_PREFIX.length) else symbol

    /**
     * 美股代码的内部规范前缀：`us` + 大写 ticker，如 `usSPY`。
     *
     * 新浪与腾讯都要求市场前缀，但写法不同（新浪 `gb_spy`、腾讯 `usSPY`）。
     * 库里统一存 `usSPY`，由 [formatToSinaCode] 在请求前转成新浪形态；
     * 不归一的话 `SPY` 会被 [normalizeSymbol] 原样返回，两个源都只会当成
     * 不存在的 A 股代码，价格永远取不到。
     */
    const val US_PREFIX = "us"

    /**
     * 美股 ticker 形态：1~5 个字母（SPY / QQQ / AAPL / GOOGL），可带**类别股**后缀
     * （如伯克希尔 `BRK.B` / Brown-Forman `BF.B` 的 `B` 类股）。
     *
     * 输入侧的类别分隔符接受点 / 连字符 / 下划线 / 空格（用户手输 `BRK.B`、iShares CSV
     * 写 `BRK B`、Yahoo 写 `BRK-B`、东财写 `BRK_B`），输出统一归成点分 `BRK.B`
     * （腾讯请求码原样可用；新浪请求码在 [formatToSinaCode] 里把点换成 `$`，即 `gb_brk$b`）。
     *
     * 后缀只放行**单个字母**：避免把 `BTC-USD`、`SOME.WORD` 之类写成别的市场代码。
     */
    private val US_TICKER_REGEX = Regex("^([A-Za-z]{1,5})(?:[.\\-_\\s]([A-Za-z]))?$")

    /**
     * 是否美股代码：`usSPY` / `usspy` / 裸 `SPY` / 类别股 `BRK.B` / `usBRK.B` 都算。
     *
     * 只认「1~5 个字母（可选单个字母类别后缀）」，避免与 A 股（数字）、场外基金（`fund_`）、
     * 加密货币交易对（`BTCUSDT` 这类超过 5 位）撞车。加密资产有独立的归一分支
     * （[normalizeSymbolForType]），不会被这里改写。
     */
    fun isUsSymbol(input: String?): Boolean {
        if (input.isNullOrBlank()) return false
        val trimmed = input.trim()
        if (trimmed.equals(US_PREFIX, ignoreCase = true)) return false
        return canonicalUsTicker(trimmed) != null
    }

    /**
     * 美股 ticker 的规范形态（**不带** `us` 前缀）：大写、类别股统一用点分隔，
     * 如 `BRK B` / `BRK-B` / `BRK_B` / `usbrk.b` → `BRK.B`；非美股形态返回 null。
     *
     * 与 [toUsSymbol] 同源，供不需要 `us` 前缀的调用方（如标普500 代理权重表）复用同一口径，
     * 不在调用方另写一套类别股规则。
     */
    fun canonicalUsTicker(input: String): String? {
        val trimmed = input.trim()
        if (trimmed.isEmpty()) return null
        val body = if (hasInternalUsPrefix(trimmed)) trimmed.substring(US_PREFIX.length) else trimmed
        val match = US_TICKER_REGEX.matchEntire(body) ?: return null
        val base = match.groupValues[1].uppercase(Locale.US)
        val classSuffix = match.groupValues[2]
        return if (classSuffix.isEmpty()) base else "$base.${classSuffix.uppercase(Locale.US)}"
    }

    /** 转成内部规范形态 `us` + 大写 ticker（类别股形如 `usBRK.B`）；调用前应先用 [isUsSymbol] 判定。 */
    fun toUsSymbol(input: String): String {
        val trimmed = input.trim()
        val ticker = canonicalUsTicker(trimmed) ?: usTickerBody(trimmed).uppercase(Locale.US)
        return US_PREFIX + ticker
    }

    /**
     * 是否带**内部** `us` 前缀，可从其左侧剥掉取出 ticker 本体。
     *
     * 不能对所有 `ignoreCase` 的 `us` 开头字符串剥前缀：`USB`（U.S. Bancorp）、
     * `USO`（原油 ETF）、`USA` 等是**裸 ticker 本身以 US 开头**。旧实现一律剥掉
     * `US`，把 `USB → usB`、`USO → usO`、`USA → usA`，既显示错代码，又与真实
     * ticker `B`/`O`/`A` 撞归一键；取价还会转成 `gb_o` 把别的股票价格安到 `USO` 上。
     *
     * 判据（内部规范形态恒为小写 `us` + 大写 ticker，如 `usSPY`、`usB`）：
     * - 全大写 `US...` 视为裸 ticker，不剥（`USB`/`USO`/`USFD` 都是合法美股 ticker）；
     * - 小写/混合的 `us` 前缀：ticker 本体含大写（`usSPY` / `usB`）即认；全小写简写
     *   （`usspy`）仅在本体 ≥3 个字母时认，避免 `usb`/`uso` 这类小写裸 ticker 被误剥。
     */
    private fun hasInternalUsPrefix(trimmed: String): Boolean {
        if (trimmed.length <= US_PREFIX.length) return false
        if (!trimmed.startsWith(US_PREFIX, ignoreCase = true)) return false
        if (trimmed.startsWith("US")) return false
        val body = trimmed.substring(US_PREFIX.length)
        val match = US_TICKER_REGEX.matchEntire(body) ?: return false
        val base = match.groupValues[1]
        val classSuffix = match.groupValues[2]
        // 长度按字母算（不含类别分隔符）：`usb` 仍是裸 ticker，`usbrk.b` 才剥前缀。
        val letters = base.length + classSuffix.length
        return base.any { it.isUpperCase() } || classSuffix.any { it.isUpperCase() } ||
            letters >= MIN_LOWER_PREFIX_BODY_LENGTH
    }

    /** 去掉可能存在的**内部** `us` 前缀，取出 ticker 本体；裸 `US` 开头 ticker 原样返回。 */
    private fun usTickerBody(trimmed: String): String =
        if (hasInternalUsPrefix(trimmed)) {
            trimmed.substring(US_PREFIX.length)
        } else {
            trimmed
        }

    /** 全小写 `us` 前缀简写至少需要 3 个字母本体才认，避免吞掉 `usb` / `uso` 等裸 ticker。 */
    private const val MIN_LOWER_PREFIX_BODY_LENGTH = 3

    /**
     * ETF代码前缀
     * - 沪市ETF：510, 511, 512, 513, 515, 516, 517, 518, 588
     * - 深市ETF：159
     */
    val ETF_PREFIXES = setOf("510", "511", "512", "513", "515", "516", "517", "518", "588")
    
    /**
     * 判断是否为ETF
     */
    fun isETF(symbol: String?): Boolean {
        if (symbol.isNullOrBlank()) return false
        val code = extractDigits(symbol)
        if (code.length < 3) return false
        val prefix = code.substring(0, 3)
        return prefix in ETF_PREFIXES || code.startsWith("159")
    }

    /**
     * 是否为**场内基金**（交易所上市交易的 ETF / LOF / 场内基金）。
     *
     * 判定依据不是单看 `sh`/`sz` 交易所前缀，而是「代码形态 + 排除场外显式标记」：
     * - `fund_` 前缀是场外份额的显式标记（同一代码可以既有 `sz163415` 场内 LOF、
     *   又有 `fund_163415` 场外份额），带此前缀一律不是场内；
     * - 其余按 [classifyCode] 的代码段分类，落在 [CodeCategory.ETF]（如 510/515/588/159）、
     *   [CodeCategory.LOF]（如 16/18 开头）、[CodeCategory.EXCHANGE_FUND]（如 5xxxxx/1xxxxx）
     *   的就是场内基金；场外基金号段（01/02/00 中 004-009/10/11/12 等）归 OTC_FUND。
     * - 纯数字裸码（如 `515080`）与带市场前缀形态（`sh515080`）同样识别，因为 [classifyCode]
     *   会先提取数字再按号段分类。
     */
    fun isOnExchangeFund(symbol: String?): Boolean {
        if (symbol.isNullOrBlank()) return false
        if (hasFundPrefix(symbol)) return false
        return when (classifyCode(symbol)) {
            CodeCategory.ETF, CodeCategory.LOF, CodeCategory.EXCHANGE_FUND -> true
            else -> false
        }
    }

    /**
     * 判断是否为股票（非 ETF/LOF/场内基金/场外基金）
     *
     * 带 [FUND_PREFIX] 的一律不是股票：它是场外份额的显式标记。
     * 必须在这里判，不能指望 [classifyCode] —— 本函数先把 symbol 压成纯数字
     * （[extractDigits]）再交给 classifyCode，前缀到那时已经丢了，
     * 而 400030 / 420102 这些场外代码压完数字正好落在「4 开头 = 股票」的分支上。
     * 漏掉这一句的直接后果见 DividendRepository 的分红上限分支。
     */
    fun isStock(symbol: String?): Boolean {
        if (symbol.isNullOrBlank()) return false
        // 美股没有数字，必须在前缀判定之前单独认出，否则会被下面的「不足 6 位」挡掉。
        if (isUsSymbol(symbol)) return true
        if (hasFundPrefix(symbol)) return false
        // 可转债按股票口径取价/分红。本函数先把 symbol 压成纯数字再交给 classifyCode，
        // 带市场前缀的形态（sz127110）必须在压数字前就认出来；纯数字只有 123/127/128
        // 这三个不与已知真场外基金重叠的深市段放行（见 [isPureDigitConvertibleBond]），
        // 110/111/113/118 仍按老规则留给 110022 这类真基金。
        if (isConvertibleBond(symbol) || isPureDigitConvertibleBond(symbol)) return true
        val code = extractDigits(symbol)
        if (code.length < 6) return false
        return classifyCode(code) == CodeCategory.STOCK
    }

    /**
     * 代码层面可识别的退市：老三板（退市板块）代码 400xxx / 420xxx，
     * 归一化后形如 bj400264。注意：暂停上市（停牌）无法仅凭代码判断，
     * 需交易所状态接口，此处不覆盖。
     */
    fun isDelisted(symbol: String?): Boolean {
        if (symbol.isNullOrBlank()) return false
        val code = extractDigits(symbol)
        if (code.length != 6) return false
        return code.startsWith("400") || code.startsWith("420")
    }

    /**
     * 同步链路专用的退市判定：[isDelisted] 之外再排除场外基金份额。
     *
     * 为什么不能直接用 [isDelisted]：它只做「6 位数字 + 400/420 前缀」，
     * 而天天基金的场外代码段里**真有** 400xxx / 420xxx（400030 东方添益债券、
     * 420102 就是用户持仓里的实例）。直接判它们会被误杀：价格冻结、还不计失败，
     * 用户端毫无信号，比没有豁免更糟。
     *
     * `fund_` 前缀是「场外份额」的显式标记（AssetSyncManager 的 FUND 分支靠它
     * 决定走天天基金净值），老三板股票不会带这个前缀，所以排除它既堵住误杀，
     * 又不放过真退市股（bj400264 / sh400123 这类）。
     */
    fun isDelistedForSync(symbol: String?): Boolean {
        if (symbol.isNullOrBlank()) return false
        if (hasFundPrefix(symbol)) return false
        return isDelisted(symbol)
    }

    /**
     * 从字符串中提取纯数字
     */
    fun extractDigits(input: String): String = input.filter { it.isDigit() }
    
    /**
     * 代码分类枚举
     *
     * @param color 浅色分类色（Color.kt 现值，浅色模式使用）
     * @param colorDark 深色分类色（深色模式提亮变体，避免深背景下对比不足）
     */
    enum class CodeCategory(val label: String, val colorDark: Color) {
        STOCK("股票", Color(0xFF64B5F6)),
        US_STOCK("美股", Color(0xFF7986CB)),
        ETF("ETF", Color(0xFF81C784)),
        LOF("LOF基金", Color(0xFFFFB74D)),
        EXCHANGE_FUND("场内基金", Color(0xFFCE93D8)),
        OTC_FUND("场外基金", Color(0xFF4DD0E1)),
        CONVERTIBLE_BOND("可转债", Color(0xFF80CBC4)),
        UNKNOWN("未知", Color(0xFF9E9E9E));

        val color: Color get() = when (this) {
            STOCK -> Color(0xFF1565C0)
            US_STOCK -> Color(0xFF3949AB)
            ETF -> Color(0xFF2E7D32)
            LOF -> Color(0xFFE65100)
            EXCHANGE_FUND -> Color(0xFF6A1B9A)
            OTC_FUND -> Color(0xFF00838F)
            CONVERTIBLE_BOND -> Color(0xFF00695C)
            UNKNOWN -> Color.Gray
        }

        /**
         * 标的列表的**市场标签前缀**：与 [label] 的差异只有 STOCK 用「A股」而不是「股票」。
         *
         * 集中在这里是为了让持仓穿透等只读视图不再各写一套 when —— 同一份分类只在
         * [classifyCode] 里判一次，展示文案跟着枚举走（例如将来新增品类时不会三处漂移）。
         */
        val marketLabel: String
            get() = when (this) {
                STOCK -> "A股"
                else -> label
            }

        /** 映射到 AssetType（STOCK 或 FUND）。可转债是场内品种，走股票行情口径。 */
        fun toAssetType(): AssetType = when (this) {
            STOCK, US_STOCK, CONVERTIBLE_BOND -> AssetType.STOCK
            ETF, LOF, EXCHANGE_FUND, OTC_FUND -> AssetType.FUND
            UNKNOWN -> AssetType.STOCK
        }
    }

    /**
     * 统一分类股票/基金代码类型
     * 根据代码规则自动识别：股票、ETF、LOF、场内基金、场外基金
     *
     * [FUND_PREFIX] 前缀优先于一切号段推断（详见该常量的说明）。
     * 注意本函数**也可能**被喂进已经剥掉前缀的纯数字（如 AssetSyncManager
     * 同步链路先 `removePrefix("fund_")` 再 classifyCode），那条路不受此处影响：
     * 纯数字不含前缀，走的还是原来的号段分支。
     */
    fun classifyCode(input: String): CodeCategory {
        // fund_ 前缀最高优先级，转债权段与场外基金号段在数学上重叠，不能越过它
        if (hasFundPrefix(input)) return CodeCategory.OTC_FUND
        // 带市场前缀的可转债走前缀显式标记（见 [isConvertibleBond]）；纯数字只对
        // 123/127/128 这三个深市段放行（见 [isPureDigitConvertibleBond]），
        // 110/111/113/118 与真基金 110022 同段，仍按老规则走场外基金。
        if (isConvertibleBond(input)) return CodeCategory.CONVERTIBLE_BOND
        if (isPureDigitConvertibleBond(input)) return CodeCategory.CONVERTIBLE_BOND
        // 美股全是字母，必须在「不足 6 位数字 → UNKNOWN」之前判，否则永远识别不出来。
        if (isUsSymbol(input)) return CodeCategory.US_STOCK

        val code = extractDigits(input)
        if (code.length < 6) return CodeCategory.UNKNOWN
        val c = code.take(6)
        
        // ETF: 510/511/512/513/515/516/517/518/588/159 开头
        if (isETF(c)) return CodeCategory.ETF

        // B 股（深市 200xxx / 沪市 900xxx）是股票的一个交易品种，必须显式归为 STOCK：
        // 200xxx 以 "02" 开头，会被 [isOTCFundCode] 的开放式基金分支误判（详见该函数注释）。
        // 放在场外基金判定之前，保证 [isStock] 对 B 股也返回 true。
        if (c.startsWith("200") || c.startsWith("900")) return CodeCategory.STOCK

        // LOF: 16xxxx/18xxxx 深交所上市交易型开放式基金
        if (c.startsWith("16") || c.startsWith("18")) return CodeCategory.LOF
        
        // 场外基金: 01xxxx/02xxxx 全部，00xxxx 中 004xxx-009xxx
        if (isOTCFundCode(c)) return CodeCategory.OTC_FUND
        
        // 场内基金（非ETF/LOF）: 5xxxxx 或 1xxxxx（159/16/18 已排除）
        if (c.startsWith("5") || c.startsWith("1")) return CodeCategory.EXCHANGE_FUND
        
        // 股票: 6/0/3/4/8/9 开头
        if (c.startsWith("6") || c.startsWith("0") || c.startsWith("3") ||
            c.startsWith("4") || c.startsWith("8") || c.startsWith("9")) {
            return CodeCategory.STOCK
        }
        
        return CodeCategory.UNKNOWN
    }

    /**
     * 可转债的 6 位数字号段（仅按号段判，不看市场前缀）。
     *
     * - 沪市：110 / 111 / 113 / 118
     * - 深市：123 / 127 / 128
     *
     * 刻意**不含** 120 / 132（可交换债）：那两段的场外基金重叠面更大，列为未来扩展，
     * 这里不扩大口径。与 [isOTCFundCode] 的 10/11/12xxxx 重叠是客观事实
     * （110022 易方达消费是真基金，110059 浦发转债是真转债）；沪市那几段纯数字
     * **无法**区分，只能看 [isConvertibleBond] 的市场前缀。深市 123/127/128
     * 无已知真基金冲突，另由 [isPureDigitConvertibleBond] 放行纯数字。
     */
    val CONVERTIBLE_BOND_PREFIXES = setOf("110", "111", "113", "118", "123", "127", "128")

    /**
     * 沪市可转债权段：与真场外基金（110022 易方达消费等）硬重叠。
     * 凡是靠代码判「是不是可转债」来纠正存量数据类型的逻辑，这几段都必须
     * 额外要求名称含「转债」证据；否则会把真基金纠成股票、取价永久失败。
     */
    val SH_CONVERTIBLE_BOND_PREFIXES = setOf("110", "111", "113", "118")

    /**
     * 纯 6 位数字是否落在**全部**可转债权段。本函数只回答「号段像不像转债」，
     * **不**据此判定标的类别：110/111/113/118 与场外基金重叠，必须用
     * [isConvertibleBond] 带市场前缀判；只有无真基金冲突的深市段才由
     * [isPureDigitConvertibleBond] 放行纯数字。
     */
    fun isConvertibleBondCode(code: String): Boolean =
        code.length == 6 && code.all { it.isDigit() } && code.take(3) in CONVERTIBLE_BOND_PREFIXES

    /**
     * 是否带市场前缀的可转债（`sz127110` / `sh110059`）。
     *
     * 判据是**前缀形态**：`fund_` 前缀优先排除（真场外基金），再要求 sh/sz 市场前缀 +
     * 6 位转债权段。纯数字（127110 / 110059）刻意返回 false：本函数的契约是
     * 「带市场前缀」；纯数字深市转债由 [isPureDigitConvertibleBond] 单独认，
     * 110/111/113/118 的纯数字仍按 39564cbd 的旧号段口径留给真基金取净值。
     */
    fun isConvertibleBond(symbol: String?): Boolean {
        if (symbol.isNullOrBlank()) return false
        val trimmed = symbol.trim()
        if (hasFundPrefix(trimmed)) return false
        val lower = trimmed.lowercase()
        if (!lower.startsWith("sh") && !lower.startsWith("sz")) return false
        return isConvertibleBondCode(lower.substring(2))
    }

    /**
     * 纯数字也能安全认作可转债的号段：仅深市 123 / 127 / 128。
     *
     * 为什么沪市 110/111/113/118 不能按纯数字放行：110022（易方达消费行业）、
     * 110011 等真场外基金与沪市转债同在 11xxxx，纯数字数学上分不开；
     * 39564cb 修的就是这三只基金被判场内后取价永久失败。
     * 123/127/128 则没有已知真场外基金：提交 58773f9 的数据修复逻辑
     * （`OtcSymbolRepair.kt` 的 `computeConvertibleBondSymbolRepairs`）明确记载
     * 「123/127/128 段没有已知真场外基金，凡是 fund_ 形态就判为污染」，
     * 且现有样本（127110 广核转债 / 123456 / 128456）全是深市转债。
     * 因此手动录入纯数字时也只对这三段放行，避免把真基金送去股票源。
     */
    val PURE_DIGIT_CONVERTIBLE_BOND_PREFIXES = setOf("123", "127", "128")

    /** 纯 6 位数字是否落在「可安全按转债认」的深市号段。 */
    fun isPureDigitConvertibleBondCode(code: String): Boolean =
        code.length == 6 && code.all { it.isDigit() } &&
            code.take(3) in PURE_DIGIT_CONVERTIBLE_BOND_PREFIXES

    /**
     * 用户手输的**纯数字**可转债（127110 / 123456 / 128456）。
     *
     * 与 [isConvertibleBond] 的区别：那个函数要求 sh/sz 前缀，本函数刻意只认裸 6 位，
     * 两者互不包含。fund_ 前缀优先排除，110/111/113/118 的纯数字仍按老规则归场外基金。
     * 这样用户在类型 chip 尚未选择时直接输 127110，也能自动落 STOCK 并归一成 sz127110。
     */
    fun isPureDigitConvertibleBond(symbol: String?): Boolean {
        if (symbol.isNullOrBlank()) return false
        val trimmed = symbol.trim()
        if (hasFundPrefix(trimmed)) return false
        return isPureDigitConvertibleBondCode(trimmed)
    }

    /**
     * 判断是否为场外基金代码（纯场外，不在交易所交易）
     * - 01xxxx/02xxxx - 开放式基金
     * - 00xxxx 中 004xxx-009xxx - 开放式基金
     * - 排除 000xxx-003xxx（深市股票）和 ETF
     */
    fun isOTCFundCode(code: String): Boolean {
        if (code.length != 6) return false

        if (isETF(code)) return false

        // 深市 B 股是 200xxx（如万科 B 200002）。它也以 "02" 开头，若不排除就会被下面的
        // `startsWith("02")` 判成场外基金 —— 导入后被落成 `fund_200xxx`、类型 FUND，
        // 后续行情同步走天天基金净值路径，而 200xxx 根本不是基金代码，净值永远查不到，
        // 市值长期显示 0。B 股必须留在股票口径（沪市 B 股 900xxx 本就不匹配下面的分支）。
        if (code.startsWith("200")) return false

        return when {
            // 01xxxx/02xxxx - 开放式基金（场外，无交易所行情）
            code.startsWith("01") || code.startsWith("02") -> true
            // 00xxxx 中只有 004xxx-009xxx 是场外基金，000xxx-003xxx 是深市股票
            code.startsWith("00") -> {
                val third = code.getOrNull(2) ?: return false
                third >= '4'
            }
            // 10xxxx/11xxxx/12xxxx —— 场外开放式基金的主力号段。
            // 110022（易方达消费行业）、100038、121003 这类手动添加的场外基金会从前被判成
            // EXCHANGE_FUND，归一时加 `sz` 前缀走股票行情，取价永久失败、只表现为「跳过」。
            // 159xxx 是深市 ETF（[isETF] 已排除），不会落进来；15xxxx 场内分级/LOF 保持原判。
            code.startsWith("11") || code.startsWith("10") || code.startsWith("12") -> true
            else -> false
        }
    }

    /**
     * 判断一个 symbol 是不是场外基金：先看 [FUND_PREFIX] 这个显式标记，再看号段。
     *
     * 「这个标的是不是场外」跟「这个代码属不属于场外号段」不是一回事：
     * 400030（东方添益债券）/ 420102 这类场外代码落在 400/420 号段上，
     * [isOTCFundCode] 按号段判不出来。凡是**靠这个结论选数据源**的调用方
     * （分红走天天基金还是东财、净值走天天基金还是股票行情）都必须用本函数，
     * 不能直接用 [isOTCFundCode]，否则真基金会被送去问不存在的证券代码。
     */
    fun isOTCFund(symbol: String?): Boolean {
        if (symbol.isNullOrBlank()) return false
        if (hasFundPrefix(symbol)) return true
        // 带市场前缀的可转债与场外号段重叠，但这是场内品种：分红走东财/新浪、
        // 行情走股票源。纯数字只有 123/127/128 这三条无真基金冲突的段放行；
        // 110/111/113/118 仍按旧号段规则判场外（110022 等真基金靠它取净值）。
        if (isConvertibleBond(symbol) || isPureDigitConvertibleBond(symbol)) return false
        return isOTCFundCode(extractPureCode(symbol))
    }

    /**
     * 推断市场前缀
     * 6/5/9开头 -> sh
     * 0/3/15开头 -> sz
     * 4/8开头 -> bj
     */
    fun inferMarketPrefix(code: String): String = when {
        code.startsWith("6") || code.startsWith("5") || code.startsWith("9") -> "sh"
        code.startsWith("4") || code.startsWith("8") -> "bj"
        else -> "sz"
    }
    
    /**
     * 统一格式化股票代码
     * 支持多种输入格式：
     * - "000001" -> "sz000001"
     * - "000001.SZ" -> "sz000001"
     * - "600519" -> "sh600519"
     * - "sh600519" -> "sh600519"
     * - "510050" -> "sh510050" (沪市ETF)
     * - "159919" -> "sz159919" (深市ETF)
     */
    fun formatToSinaCode(input: String): String {
        // 美股：内部规范形态 `usSPY` → 新浪 `gb_spy`；类别股 `usBRK.B` → `gb_brk$b`
        // （新浪用 `$` 分隔类别股，用点会返回空串）。必须放在最前面，
        // 否则会落到「原样返回」，`usSPY` 被当成 A 股代码请求，永远无报价。
        if (isUsSymbol(input)) {
            val ticker = canonicalUsTicker(input.trim()).orEmpty()
            return "gb_" + ticker.lowercase(Locale.US).replace('.', '$')
        }

        var code = input.trim().lowercase()

        // 如果已经是新浪格式，直接返回
        if (code.startsWith("sh") || code.startsWith("sz") || code.startsWith("bj")) {
            return code
        }

        // 如果带有后缀，如 ".SH" 或 ".SZ"
        if (code.contains(".")) {
            val parts = code.split(".")
            if (parts.size == 2) {
                val market = parts[1].lowercase()
                val stockNum = parts[0]
                return "$market$stockNum"
            }
        }
        
        // 纯数字代码，根据规则判断
        if (code.matches(Regex("\\d+"))) {
            // 纯数字深市转债（127110 等）也必须带市场前缀，否则新浪按裸码请求永远取不到价。
            // 与 [normalizeSymbol] 同一口径；110/111/113/118 不放行，真基金不受影响。
            if (isPureDigitConvertibleBond(code)) return "sz$code"
            return when {
                code.startsWith("6") || code.startsWith("5") || code.startsWith("9") -> "sh$code"
                code.startsWith("0") || code.startsWith("3") || code.startsWith("15") || code.startsWith("16") || code.startsWith("18") -> "sz$code"
                code.startsWith("4") || code.startsWith("8") -> "bj$code"
                else -> code
            }
        }
        
        return code
    }
    
    /**
     * 标准化symbol格式（统一缓存键和数据库查询键）
     * 确保所有模块使用相同的symbol格式
     */
    fun normalizeSymbol(symbol: String): String {
        if (symbol.isBlank()) return ""
        val trimmed = symbol.trim()
        
        // 已包含 A 股市场前缀（sh/sz/bj）→ 统一小写。
        //
        // 必须校验前缀后面是**纯数字代码**，不能只看前缀就转小写：
        // SHIBUSDT、SHELLUSDT 这类加密交易对恰好以 SH/SZ/BJ 开头，会被整体小写成
        // "shibusdt"；而币安导入（BinanceImportService.baseAssetToSymbol）与手动添加落库的
        // 是**大写原样** SHIBUSDT。SQLite 的 = 比较大小写敏感 → 加仓时按 symbol 查不中
        // 已存在的那条，于是走「新建」分支：原持仓数量不变、另起一条只含本次增量的记录
        // （持仓列表出现两条），且新建分支 currency 回落默认 CNY —— 美元报价被按人民币
        // 1.0 汇率折算，市值凭空少算一个汇率倍数。
        if (trimmed.length > 2 &&
            (trimmed.startsWith("sh", ignoreCase = true) ||
                trimmed.startsWith("sz", ignoreCase = true) ||
                trimmed.startsWith("bj", ignoreCase = true))
        ) {
            val codePart = trimmed.substring(2)
            if (codePart.all { it.isDigit() }) return trimmed.lowercase()
        }
        
        // 保留 fund_ 前缀 —— 但必须**归一成固定形态**，不能原样返回。
        //
        // 原先 `return trimmed`：`FUND_400030`、`Fund_400030`、`fund_400030` 三种写法
        // 都合法入库，而快照对齐是按 symbol 字符串精确分组的 → 同一只场外基金被判成
        // 两只基金、落两条资产、持仓翻倍（与下方「纯数字 + fund_ 前缀」那段是同一个坑，
        // 只是从大小写这侧漏进来）。这里强制 `FUND_PREFIX + 纯数字`：
        // 前缀统一小写、代码剥掉任何非数字字符（顺手兼容 `fund_ 400030` 这种前缀后带空格/
        // 分隔符的写法 —— 它靠 extractDigits 归一，确实成立）。
        //
        // `fund-400030` / `fund 400030` 也走这里：hasFundPrefix 接受 `_` `-` 空格三种
        // 分隔符，所以三种写法都归一到 `fund_400030`。从前只认下划线时它们落到下面的
        // 「纯数字代码」分支推市场前缀（`400030` → `bj400030`），被 isDelisted 判成退市，
        // 同步只问 fetchLastClose、价格永久冻结，分红还会按股票口径查空并写 7 天负缓存。
        if (hasFundPrefix(trimmed)) {
            val digits = extractDigits(trimmed)
            // 前缀后面连一个数字都没有（脏数据 `fund_abc`）：保持原样，别把它归一成
            // 光秃秃的 `fund_` —— 那会让所有这类脏数据在库里撞成同一个 symbol。
            if (digits.isEmpty()) return trimmed
            return FUND_PREFIX + digits
        }
        
        // 纯数字代码，判断是否为场外基金
        val pureCode = extractDigits(trimmed)
        if (pureCode.length == 6) {
            // 手动录入纯数字可转债（127110）必须落成 sz 前缀，不能再按 12xxxx
            // 号段落成 fund_，否则存成 FUND 走天天基金查无此码（梦瑶反馈的 bug）。
            // 只放行 123/127/128；110/111/113/118 仍走下面的场外分支保住真基金。
            if (isPureDigitConvertibleBond(pureCode)) return "sz$pureCode"
            // 场外基金统一落成 `fund_` 形态，不再保留纯数字。
            //
            // 从前这里返回纯数字，于是同一只基金在库里有两种形态：手动添加 /
            // 一码通持仓截图走本函数得到 `004502`，基金E账户导入与基金持仓截图一律拼
            // [FUND_PREFIX] 得到 `fund_004502`。两种形态 [isOTCFund] 都认，但字符串
            // 不相等，而快照对齐是按 symbol 精确分组的 —— 同一只基金被判成两只，
            // 落两条资产、持仓翻倍，还分别显示在「场内/场外」两个分组里（持仓页
            // 按 [hasFundPrefix] 分市场）。
            //
            // 只在**号段明确属于场外**（[isOTCFundCode]）时才加前缀：LOF 的场内外
            // 份额（sz163415 场内 / fund_163415 场外）与老三板（400030 既是场外
            // 基金号段也是退市股票号段）刻意保持两态 —— 那正是当年场内外互相覆盖的老坑
            if (isOTCFundCode(pureCode)) {
                return FUND_PREFIX + pureCode
            }
        }
        
        // 纯6位数字代码，推断市场并添加前缀
        if (pureCode.length == 6) {
            val market = inferMarketPrefix(pureCode)
            return "$market$pureCode"
        }
        
        // 其他情况返回原始值
        // 美股：`SPY` / `usspy` / `usSPY` 统一落成 `usSPY`，让缓存键、库内 symbol 与
        // 腾讯请求码（usSPY）一致；新浪形态由 [formatToSinaCode] 在请求前转换。
        if (isUsSymbol(trimmed)) return toUsSymbol(trimmed)

        return trimmed
    }

    /**
     * 按资产类型归一化代码，与 [buildAssetFromInput] 落库口径同源（单一真相，避免两处各写一套）：
     * - 股票/基金：走 [normalizeSymbol]（加市场前缀、场外基金补 `fund_` 等）；
     * - 加密货币：去 `/ -` 与空白并转大写（与币安交易对形态对齐，否则取价 400）；
     * - 其它（存款/负债/信用卡/贷款）：原样。
     *
     * 编辑页「切换类型」时应调用本函数立即归一代码，保证界面上的代码与保存后落库形态一致，
     * 否则用户切到证券/基金时代码还是 BTC - USDT 这种形态，体验割裂（#21）。
     */
    fun normalizeSymbolForType(type: AssetType, symbol: String): String =
        when (type) {
            AssetType.STOCK, AssetType.FUND -> normalizeSymbol(symbol)
            // 带 #loan/#collateral 后缀的加密行是库内稳定唯一键：剥掉后缀会与现货行撞键合并，
            // 这里统一保留（仅 trim），其余加密符号仍去分隔符转大写。写入/读侧共用这一份实现。
            AssetType.CRYPTO -> {
                val trimmed = symbol.trim()
                if ('#' in trimmed) trimmed else trimmed.uppercase().filter { it.isLetterOrDigit() }
            }
            else -> symbol
        }
    
    /**
     * 从新浪格式提取纯数字代码
     * "sh600519" -> "600519"
     * "sz000001" -> "000001"
     */
    fun extractPureCode(sinaCode: String): String {
        return if (sinaCode.length > 2 && 
            (sinaCode.startsWith("sh") || sinaCode.startsWith("sz") || sinaCode.startsWith("bj"))) {
            sinaCode.substring(2)
        } else {
            sinaCode
        }
    }

    /**
     * 基金接口请求码：剥掉 `fund_` 与 `sh/sz/bj` 市场前缀，返回 **6 位纯数字**形态。
     *
     * 与 [extractPureCode] 的区别是**大小写不敏感**：`SH515080` 也必须剥成 `515080`。
     * 东财基金接口（`FundMNInverstPosition` / 天天基金分红）只认纯数字，带任何前缀都会
     * `Success=true` 但数据为空 —— 失败是静默的，所以这里必须一条口径管住。
     *
     * 为什么不能直接用 [extractPureCode]：它 `startsWith("sh")` 是大小写敏感的，
     * `SH515080` 会原样返回；2026-12-18 真机 11 只场内基金抓取失败正是这个前缀形态。
     *
     * 调用方：`FundHoldingAPI` 与分红链路（`DividendRepository` / `DividendBatchPrefetcher` /
     * `DividendAuditWorker`）。**不要**把它当通用股票代码清洗器：`sh600519` 也会被剥成
     * `600519`，这是基金码语义。
     */
    fun fundRequestCode(input: String?): String {
        val trimmed = input?.trim().orEmpty()
        if (trimmed.isEmpty()) return ""
        val stripped = stripFundPrefix(trimmed)
        // 8 位且为 sh/sz/bj（大小写不敏感）+ 后 6 位纯数字 → 剥市场前缀。
        if (stripped.length == 8 &&
            (stripped.startsWith("sh", ignoreCase = true) ||
                stripped.startsWith("sz", ignoreCase = true) ||
                stripped.startsWith("bj", ignoreCase = true)) &&
            stripped.substring(2).all { it.isDigit() }
        ) {
            return stripped.substring(2)
        }
        return stripped
    }

    /**
     * 只读视图用的**市场标签**（如 `A股·沪` / `ETF·深` / `场外基金` / `港股` / `美股`）。
     *
     * 分类只走 [classifyCode]（[CodeCategory.marketLabel]），沪/深/京由前缀或号段补一位；
     * 港股与美股不在 [CodeCategory] 里，单独短路。集中一处，避免「持仓页分组一套、
     * 穿透页标签另一套」的漂移。
     */
    fun marketLabel(symbol: String?): String {
        val raw = symbol?.trim().orEmpty()
        if (raw.isEmpty()) return CodeCategory.UNKNOWN.marketLabel
        // 港股：内部形态 hk00700（小写前缀 + 5 位数字）。
        if (raw.length > 2 && raw.startsWith("hk", ignoreCase = true) && raw.substring(2).all { it.isDigit() }) {
            return "港股"
        }
        if (hasFundPrefix(raw)) return CodeCategory.OTC_FUND.marketLabel
        if (isUsSymbol(raw)) return CodeCategory.US_STOCK.marketLabel

        val category = classifyCode(raw)
        if (category == CodeCategory.OTC_FUND ||
            category == CodeCategory.US_STOCK ||
            category == CodeCategory.UNKNOWN
        ) {
            return category.marketLabel
        }
        val suffix = marketSuffix(raw)
        return if (suffix.isEmpty()) category.marketLabel else "${category.marketLabel}·$suffix"
    }

    /** [marketLabel] 的沪/深/京后缀：优先看显式前缀，其次按 6 位号段推断。 */
    private fun marketSuffix(symbol: String): String {
        val lower = symbol.lowercase()
        when {
            lower.startsWith("sh") -> return "沪"
            lower.startsWith("sz") -> return "深"
            lower.startsWith("bj") -> return "京"
        }
        val digits = extractDigits(symbol)
        if (digits.length != 6) return ""
        return when (inferMarketPrefix(digits)) {
            "sh" -> "沪"
            "bj" -> "京"
            else -> "深"
        }
    }
    
    /**
     * 获取市场前缀
     * "sh600519" -> "sh"
     * "000001" -> "sz" (根据规则推断)
     */
    fun getMarketPrefix(code: String): String {
        // 美股的新浪形态是 `gb_spy`，前两位不是市场前缀，这里显式返回 `us`。
        if (isUsSymbol(code)) return US_PREFIX
        val sinaCode = formatToSinaCode(code)
        return if (sinaCode.length >= 2) {
            sinaCode.substring(0, 2)
        } else {
            "sh"
        }
    }
    
    /**
     * 获取交易所代码（腾讯/东方财富格式）
     * 6/9开头 -> XSHG（上交所）
     * 0/3开头 -> XSHE（深交所）
     * 8开头 -> BJSE（北交所）
     */
    fun getExchangeCode(symbol: String): String {
        val code = extractDigits(symbol)
        return when {
            code.startsWith("6") || code.startsWith("9") -> "XSHG"
            code.startsWith("0") || code.startsWith("3") -> "XSHE"
            code.startsWith("8") -> "BJSE"
            else -> "XSHG"
        }
    }
    
    /**
     * 解析分红金额（统一处理新浪分红文本格式）
     * 返回每10股派息金额，API层不除以10
     */
    fun parseDividendAmount(text: String): Float {
        try {
            val trimmed = text.trim()
            val doubleValue = trimmed.toDoubleOrNull()
            if (doubleValue != null) return doubleValue.toFloat()
            if (trimmed.contains("派")) {
                val parts = trimmed.split("派")
                if (parts.size > 1) {
                    val dividendPart = parts[1].filter { it.isDigit() || it == '.' }
                    val value = dividendPart.toDoubleOrNull()
                    if (value != null) return value.toFloat()
                }
            }
            if (trimmed.endsWith("元")) {
                val value = trimmed.replace("元", "").trim().toDoubleOrNull()
                if (value != null) return value.toFloat()
            }
            val digits = trimmed.filter { it.isDigit() || it == '.' }
            val extracted = digits.toDoubleOrNull()
            if (extracted != null) return extracted.toFloat()
        } catch (e: Exception) {
            // ignore
        }
        return 0f
    }
    
    /**
     * 从日期字符串中提取财年（前4位数字）
     */
    fun extractFiscalYear(dateStr: String): Int {
        return try {
            extractDigits(dateStr).take(4).toIntOrNull() ?: 0
        } catch (e: Exception) {
            0
        }
    }
}