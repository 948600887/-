package com.example.stockdiary.utils

import com.example.stockdiary.database.Asset

/**
 * 总资产 / 总负债 / 净资产（全部折算成人民币）。
 *
 * 首页、持仓页、导出、保存快照弹窗、快照落库原先各写一遍「先拆负债、再求和」，
 * 任何一处改了口径（比如忘记把负余额借币挪进负债），同一个名字就会在不同页面
 * 显示两个数。这里收敛成唯一实现。
 *
 * 口径（已确认，不要改）：
 * - 负债口径统一为 [Asset.isDebt]：负债类型 + 负余额持仓（币安借币）；
 * - 负债取绝对值求和（币安借币以负余额存储，直接加会把总负债算成负数）；
 * - 净资产 = 总资产 − 总负债。
 */
data class PortfolioTotals(
    val totalAssets: Double,
    val totalLiabilities: Double,
    val netAssets: Double
) {
    companion object {
        fun of(assets: List<Asset>): PortfolioTotals {
            val totalAssets = assets.excludingDebts().sumTotalValueCny()
            val totalLiabilities = assets.debts().sumDebtValueCny()
            return PortfolioTotals(
                totalAssets = totalAssets,
                totalLiabilities = totalLiabilities,
                netAssets = totalAssets - totalLiabilities
            )
        }
    }
}
