package com.example.stockdiary.data.sync

import com.example.stockdiary.data.price.ExchangeRateManager
import com.example.stockdiary.database.Asset
import com.example.stockdiary.database.perTenSharesToAmount

/** 通知侧多账户合并键：代码 + 币种（同代码不同币种各自独立，不沿用第一条的币种）。 */
internal fun notificationAssetKey(symbol: String, currency: String): String =
    "$symbol|${currency.uppercase()}"

/**
 * 合并同代码同币种的多账户持仓（balance 求和）；同代码不同币种保留为不同条目。
 */
internal fun mergeNotificationAssets(assets: List<Asset>): Map<String, Asset> =
    assets.mapNotNull { asset -> asset.symbol?.let { notificationAssetKey(it, asset.currency) to asset } }
        .groupBy({ it.first }, { it.second })
        .mapValues { (_, group) ->
            if (group.size == 1) {
                group.first()
            } else {
                group.first().copy(balance = group.sumOf { it.balance })
            }
        }

/** 按代码找出所有币种分组的持仓（通常 1 个；同代码跨币种时多个，各自按自身币种结算）。 */
internal fun matchingNotificationAssets(assetGroups: Map<String, Asset>, symbol: String): List<Asset> =
    assetGroups.entries
        .filter { it.key.substringBefore('|') == symbol }
        .map { it.value }

/** 单条分红记录在某持仓币种下折算的人民币金额。 */
internal fun dividendCnyForAsset(perTenAmount: Double, asset: Asset): Double =
    ExchangeRateManager.toCny(perTenSharesToAmount(perTenAmount, asset.balance), asset.currency)
