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

        // 已经是内部规范形态（sh/sz/bj + 6 位数字、fund_ + 数字、usTICKER）：
        // 再走一遍 normalizeSymbol 是幂等的，但按市场前缀判定前先挡掉大小写差异。
        if (isSixDigits(raw)) {
            return StockCodeManager.normalizeSymbol(raw)
        }
        if (raw.startsWith(StockCodeManager.FUND_PREFIX, ignoreCase = true) ||
            raw.startsWith("sh", ignoreCase = true) && isSixDigits(raw.substring(2)) ||
            raw.startsWith("sz", ignoreCase = true) && isSixDigits(raw.substring(2)) ||
            raw.startsWith("bj", ignoreCase = true) && isSixDigits(raw.substring(2))
        ) {
            return StockCodeManager.normalizeSymbol(raw)
        }

        val hint = exchange?.trim().orEmpty()
        if (hint.equals("HK", ignoreCase = true) || hint.equals("hk", ignoreCase = true)) {
            val body = raw.removePrefix("hk").removePrefix("HK")
            return "hk${body.uppercase()}"
        }
        // QDII 报文中美股 ticker 是纯字母短码，复用 StockCodeManager 的美股归一口径。
        if (StockCodeManager.isUsSymbol(raw)) return StockCodeManager.toUsSymbol(raw)
        return raw.uppercase()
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

    /** 归一键对应的展示市场；报告期与金额都不依赖它，仅用于列表标注。 */
    fun marketOf(key: String, exchangeHint: String = ""): String {
        val body = key.removePrefix("hk").removePrefix("HK")
        return when {
            key.length == 8 && key.startsWith("sh") && isSixDigits(key.substring(2)) -> "A股·沪"
            key.length == 8 && key.startsWith("sz") && isSixDigits(key.substring(2)) -> "A股·深"
            key.length == 8 && key.startsWith("bj") && isSixDigits(key.substring(2)) -> "A股·京"
            key.startsWith(StockCodeManager.FUND_PREFIX) -> "场外基金"
            key.startsWith("us", ignoreCase = true) -> "美股"
            key.startsWith("hk", ignoreCase = true) -> "港股"
            isSixDigits(body) -> "A股"
            exchangeHint.equals("HK", ignoreCase = true) -> "港股"
            else -> "其他"
        }
    }
}
