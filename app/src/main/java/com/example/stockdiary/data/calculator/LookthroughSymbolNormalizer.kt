package com.example.stockdiary.data.calculator

import com.example.stockdiary.utils.StockCodeManager

/**
 * 穿透结果的**归一键**归一化：把同一标的在不同基金报文里的多种写法压成同一个键。
 *
 * A 股一律走 [StockCodeManager.normalizeSymbol]（复用它已有的号段判定：
 * 6/9/5 → sh，0/3/15/16/18 → sz，4/8 → bj），不在穿透链里另写一套号段规则——
 * 两边规则一旦漂移，同一只股票会和持仓页 / 缓存键分家，归并出来的敞口就少一份。
 *
 * 非 A 股（QDII 持有的港股 / 美股）只做保守归一：大写入参、按交易所提示补 hk 前缀，
 * 不强猜号段。这里不追求覆盖全部海外品种，追求的是**不把两只不同标的压成一只**。
 */
object LookthroughSymbolNormalizer {

    /** 是否 6 位纯数字（A 股 / 场外基金代码的形态） */
    private fun isSixDigits(value: String): Boolean =
        value.length == 6 && value.all { it.isDigit() }

    /**
     * 东财 marketid（`105.NVDA` 里的 `105`）→ 命名空间的分组。
     *
     * 取值来自东财行情统一码 `//quote.eastmoney.com/unify/r/<marketid>.<code>`：
     * - `0` 深市、`1` 沪市（A 股 / 场内基金）：剥掉 marketid 后仍走
     *   [StockCodeManager.normalizeSymbol]，与用户自持的 `sz300308` / `sh600519` 同键；
     * - `116` / `128` 港股：落 `hk` + 5 位补零；
     * - `105` / `106` / `107` 美股（NASDAQ / NYSE / AMEX）：落 `us` + 大写 ticker。
     *
     * 其它 marketid 不硬猜，交给**代码本体的形态**兜底（6 位数字 → A 股号段、
     * 1~5 位数字 → 港股、纯字母 → 美股），仍然不落进 A 股的 6 位键空间。
     */
    private val MARKET_ID_HK = setOf("116", "128")

    /**
     * 标的归一。
     *
     * @param code 报文里的 GPDM（股票）或资产 symbol
     * @param exchange 报文里的 NEWTEXCH / 东财 marketid，仅用于非 A 股的市场提示
     * @return 归一键；空白输入返回空串，调用方据此跳过该行
     */
    fun normalizeUnderlying(code: String?, exchange: String? = null): String {
        val raw = code?.trim().orEmpty()
        if (raw.isEmpty()) return ""

        // 东财 marketid 形态（`105.NVDA` / `116.00700` / `1.600519`）：必须先于号段/
        // 前缀分支处理。跨境 ETF 的半年报就是这种形态，不识别会整行落成
        // `105.NVDA` 这种带点的伪键——既合不上用户自持的 `usNVDA`，也会让同一只
        // 标的在两张报表里分成两行。
        normalizeMarketScoped(raw)?.let { return it }

        // 6 位纯数字：A 股 / ETF / 场内基金。
        //
        // 转债必须在这里单独分流：110/111/113/118 与场外基金号段数学上重叠，
        // 直接交给 normalizeSymbol 会被落成 `fund_110059`（场外基金）——既标错市场，
        // 也无法与用户自持的 `sh110059` 合并。转债只按市场前缀 + 号段归一键。
        if (isSixDigits(raw)) {
            if (StockCodeManager.isConvertibleBondCode(raw)) {
                val market =
                    if (raw.take(3) in StockCodeManager.SH_CONVERTIBLE_BOND_PREFIXES) "sh" else "sz"
                return "$market$raw"
            }
            return StockCodeManager.normalizeSymbol(raw)
        }

        // 已带 fund_ / sh / sz / bj 前缀：复用统一归一（幂等）。
        // 外层括号不能省：`&&` 优先级高于 `||`，否则 substring(2) 会在短串上越界。
        if (raw.startsWith(StockCodeManager.FUND_PREFIX, ignoreCase = true) ||
            ((raw.startsWith("sh", ignoreCase = true) ||
                raw.startsWith("sz", ignoreCase = true) ||
                raw.startsWith("bj", ignoreCase = true)) && isSixDigits(raw.substring(2)))
        ) {
            return StockCodeManager.normalizeSymbol(raw)
        }

        // 港股：显式 hk 前缀 / 交易所提示 / 1~5 位纯数字（A 股与场外基金都是 6 位），
        // 一律归成 `hk` + 5 位补零数字。自持路径也走这里，否则直接持有与基金持有会因
        // 大小写（HK00700 vs hk00700）或补零（700 vs 00700）差异分成两行、金额不相加。
        normalizeHk(raw, exchange)?.let { return it }

        // QDII 报文中美股 ticker 是纯字母短码，复用 StockCodeManager 的美股归一口径。
        if (StockCodeManager.isUsSymbol(raw)) return StockCodeManager.toUsSymbol(raw)
        return raw.uppercase()
    }

    /**
     * 东财 `marketid.code` 形态的归一；不是该形态返回 null（交回既有分支）。
     *
     * 三个出口互斥、且都在**独立命名空间**里：
     * - 代码本体 6 位纯数字 → 复用 [StockCodeManager.normalizeSymbol] 的沪/深/京号段口径，
     *   与 A 股、场内基金、自持资产完全同键（`1.600519` 与 `600519` 都是 `sh600519`）；
     * - marketid ∈ [MARKET_ID_HK] 或本体 1~5 位数字 → `hk` + 5 位补零；
     * - 本体是纯字母 ticker → `us` + 大写（`105.NVDA` 与裸 `NVDA` 都是 `usNVDA`）。
     *
     * 关键约束：**绝不把美股 / 港股落进 `sh`/`sz`/`bj`/`fund_` 键空间**。A 股六位键
     * 是持仓页与价格缓存的既有口径，一旦被跨境代码污染，同一键会指向两个标的、
     * 敞口被错误相加，且不会报错。
     */
    private fun normalizeMarketScoped(raw: String): String? {
        val dot = raw.indexOf('.')
        if (dot <= 0 || dot == raw.length - 1) return null
        val marketId = raw.substring(0, dot)
        if (marketId.length > 3 || !marketId.all { it.isDigit() }) return null
        val body = raw.substring(dot + 1).trim()
        if (body.isEmpty()) return null

        if (isSixDigits(body)) return StockCodeManager.normalizeSymbol(body)
        // 港股代码本体一定是 1~5 位纯数字（`116.00700` / `128.700`）；美股的 ticker
        // 是字母，两者不会撞。
        hkKey(body)?.let { return it }
        if (StockCodeManager.isUsSymbol(body)) return StockCodeManager.toUsSymbol(body)
        // marketid 认不出、本体也不是港股/美股形态：原样大写，保持「不合并、不猜」。
        return raw.uppercase()
    }

    /**
     * 港股形态 → `hk` + 5 位补零；不是港股形态返回 null。
     *
     * 与 [normalizeHk] 的区别：这条只认「代码本体」，不看交易所提示（marketid 已在
     * 调用方判过）；本体必须 1~5 位纯数字。
     */
    private fun hkKey(body: String): String? {
        if (body.length !in 1..5 || !body.all { it.isDigit() }) return null
        return "hk" + body.padStart(5, '0')
    }

    /**
     * 港股归一键：成功返回 `hk` + 5 位数字，不是港股形态返回 null。
     *
     * 判据按可信度排序：显式 `hk` 前缀 > 交易所提示（`HK` / 含「港」）> 1~5 位纯数字。
     * 最后一条是「报文没给交易所提示」时的兜底——A 股与场外基金都是 6 位，港股是 5 位，
     * 不会互相误判；不补这一步，QDII 前十大里的港股（NEWTEXCH 常是 1/0 而非 HK）
     * 会落到 `raw.uppercase()`，与自持的 `hk00700` 永远合不上。
     */
    private fun normalizeHk(raw: String, exchange: String?): String? {
        val prefixed = raw.length > 2 && raw.startsWith("hk", ignoreCase = true)
        val hint = exchange?.trim().orEmpty()
        val hinted = hint.equals("HK", ignoreCase = true) || hint.contains("港")
        val numeric = raw.length in 1..5 && raw.all { it.isDigit() }
        if (!prefixed && !hinted && !numeric) return null

        val body = if (prefixed) raw.substring(2) else raw
        if (body.isEmpty() || body.length > 5 || !body.all { it.isDigit() }) return null
        return "hk" + body.padStart(5, '0')
    }

    /**
     * 基金归一：场外份额落成 `fund_xxxxxx`，场内 ETF/LOF 落成 `sh/szxxxxxx`。
     * 与持仓资产落库口径同源（[StockCodeManager.normalizeSymbol]），否则快照按代码
     * 查不中用户手里的那只基金。
     */
    fun normalizeFund(fundCode: String?): String {
        val raw = fundCode?.trim().orEmpty()
        if (raw.isEmpty()) return ""
        return StockCodeManager.normalizeSymbol(raw)
    }

    /**
     * 穿透层的基金归一键映射：**LOF 场内外同码按 6 位请求码合并**。
     *
     * 同一只 LOF 可能同时以 `fund_501312`（场外份额）与 `sh501312`（场内份额）出现在
     * 资产表里，[normalizeFund] 会给出两个键，导致穿透页产出两条未穿透行、抓取层也发
     * 两次请求。这里只改**穿透层的归并与展示键**，资产落库口径完全不动。
     *
     * 合并规则：
     * - 剥出 6 位请求码后相同的基金视为同一只；
     * - 组内只要有 `sh/sz/bj` 前缀的键就用它（保留场内优先的对账排序与展示形态），
     *   否则沿用第一个归一键；
     * - 形态不是 6 位数字的输入原样保留，不参与合并。
     *
     * @return 归一键 → 合并后的归一键；未命中的键调用方按原值使用
     */
    fun canonicalFundKeys(fundCodes: Collection<String?>): Map<String, String> {
        val grouped = LinkedHashMap<String, MutableList<String>>()
        val passthrough = ArrayList<String>()
        fundCodes.forEach { raw ->
            val normalized = normalizeFund(raw)
            if (normalized.isEmpty()) return@forEach
            val code = StockCodeManager.fundRequestCode(normalized)
            if (isSixDigits(code)) {
                val keys = grouped.getOrPut(code) { mutableListOf() }
                if (normalized !in keys) keys += normalized
            } else {
                passthrough += normalized
            }
        }
        val out = HashMap<String, String>(grouped.size + passthrough.size)
        grouped.forEach { (_, keys) ->
            val canonical = keys.firstOrNull { it.isOnExchangeKey() } ?: keys.first()
            keys.forEach { out[it] = canonical }
        }
        passthrough.forEach { out.putIfAbsent(it, it) }
        return out
    }

    /**
     * 场内键（`sh` / `sz` / `bj` 前缀）。
     *
     * 注意 [IndexWeightCheckRunner] 的场内优先只认 `sh` / `sz`（`bj` 不在指数权重对账口径内），
     * 这里归一键仍认 `bj`。
     */
    private fun String.isOnExchangeKey(): Boolean =
        startsWith("sh") || startsWith("sz") || startsWith("bj")

    /**
     * 基金代码是否可请求：剥掉 `fund_` / 市场前缀后必须是 6 位纯数字。
     *
     * 这是「代码无效」唯一可靠的本地信号——接口对不存在的代码也返回
     * `Success=true / ErrCode=0 / 三类持仓全空`，与「尚未披露」同形。
     * 形态就不对的代码不再发请求，直接归 [PortfolioLookthroughCalculator.LookthroughStatus.INVALID_CODE]。
     */
    fun isValidFundCode(symbol: String?): Boolean {
        val code = StockCodeManager.fundRequestCode(symbol)
        return isSixDigits(code)
    }

    /**
     * 归一键对应的展示市场。
     *
     * 分类与文案统一交给 [StockCodeManager.marketLabel]（底层是 `classifyCode` /
     * `CodeCategory`），本对象不再维护第二份号段→市场的 when —— 两份规则一旦漂移，
     * 同一只标的在持仓页与穿透页会显示成不同市场。
     */
    fun marketOf(key: String, exchangeHint: String = ""): String {
        if (exchangeHint.equals("HK", ignoreCase = true) || exchangeHint.contains("港")) {
            return "港股"
        }
        return StockCodeManager.marketLabel(key)
    }
}
