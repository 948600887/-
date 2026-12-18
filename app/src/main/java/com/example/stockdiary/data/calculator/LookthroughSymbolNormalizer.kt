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
     * 标的归一。
     *
     * @param code 报文里的 GPDM（股票）或资产 symbol
     * @param exchange 报文里的 NEWTEXCH，仅用于非 A 股的市场提示
     * @return 归一键；空白输入返回空串，调用方据此跳过该行
     */
    fun normalizeUnderlying(code: String?, exchange: String? = null): String {
        val raw = code?.trim().orEmpty()
        if (raw.isEmpty()) return ""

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
