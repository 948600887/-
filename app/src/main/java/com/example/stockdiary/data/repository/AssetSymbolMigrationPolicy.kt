package com.example.stockdiary.data.repository

import com.example.stockdiary.utils.StockCodeManager

/**
 * 手动改资产代码时，历史记录（分红 + 交易流水）要不要跟着迁移的判定。
 *
 * ## 背景
 *
 * 分红与交易流水都按 symbol 关联。用户把 A 的代码改成 B 时，旧实现无条件
 * `renameSymbolMerging` / `renameSymbol`，于是「把写错的代码改成另一只基金」会
 * **把 A 的历史分红与流水整批搬到 B 头上**，这正是 161226/160719 被别的基金
 * 分红污染的来源之一。
 *
 * ## 规则
 *
 * 只有「改名前后的 6 位代码完全相同 **且** 大类相同（同属股票或同属基金）」才迁移：
 * 这种改名只可能是补 `sh/sz/bj/fund_` 前缀、`000001` ↔ `sz000001` 之类的形态纠正，
 * 资产本质没变。代码不同（换了一只标的）或跨大类（股票改基金）一律不迁移，
 * 历史记录留在原 symbol 下，宁可有孤儿记录，也不把错误数据搬给新标的。
 */
internal object AssetSymbolMigrationPolicy {

    /**
     * @return true 表示可以把旧 symbol 下的分红与交易流水迁到新 symbol
     */
    fun shouldMigrateHistory(oldSymbol: String?, newSymbol: String?): Boolean {
        if (oldSymbol.isNullOrBlank() || newSymbol.isNullOrBlank()) return false
        if (oldSymbol == newSymbol) return false

        val oldCode = sixDigitCode(oldSymbol) ?: return false
        val newCode = sixDigitCode(newSymbol) ?: return false
        if (oldCode != newCode) return false

        return StockCodeManager.classifyCode(oldSymbol).toAssetType() ==
            StockCodeManager.classifyCode(newSymbol).toAssetType()
    }

    /** 去掉 `fund_` 与 `sh/sz/bj` 前缀后的 6 位数字代码；不是纯 6 位数字返回 null。 */
    fun sixDigitCode(symbol: String): String? {
        val pure = StockCodeManager.extractPureCode(StockCodeManager.stripFundPrefix(symbol))
        return pure.takeIf { it.length == 6 && it.all(Char::isDigit) }
    }
}
