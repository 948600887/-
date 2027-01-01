package com.example.stockdiary.data.calculator

import kotlin.math.abs

/**
 * 加减仓的成交价与加权成本计算（纯函数，供弹窗与仓储共用）。
 *
 * 成交单价必须由调用方显式传入：留空时统一回退到 `currentPrice ?: purchasePrice`，
 * 同一笔交易的流水价格、成交金额与摊薄成本都只能来自这一个价格，不能再从
 * 「摊薄后的成本」反解本次成交价（旧实现留空时反解出的是旧成本）。
 */
internal fun resolvePositionTradePrice(
    inputPrice: Double?,
    currentPrice: Double?,
    purchasePrice: Double
): Double = inputPrice ?: currentPrice ?: purchasePrice

/**
 * 加仓摊薄成本：`(旧余额 × 旧成本 + 本次数量 × 本次成交价 + 手续费) / 新余额`。
 * 非正新余额返回本次成交价（由调用方再做正数守卫）。
 */
internal fun computeWeightedPurchasePrice(
    existingBalance: Double,
    existingPurchasePrice: Double,
    addedQuantity: Double,
    tradePrice: Double,
    fee: Double = 0.0
): Double {
    val newBalance = existingBalance + addedQuantity
    return if (newBalance > 0.0) {
        ((existingBalance * existingPurchasePrice) + (addedQuantity * tradePrice) + fee) / newBalance
    } else {
        tradePrice
    }
}

/** 一次加减仓预览/提交共用的结果。 */
internal data class PositionTradePlan(
    val newBalance: Double,
    val tradePrice: Double,
    val tradeAmount: Double,
    val newPurchasePrice: Double
)

/**
 * 生成加减仓计划。加仓按 [tradePrice] 加权摊薄成本；减仓只减余额，成本价沿用原值。
 * [quantity] 取绝对值，方向由 [isAdd] 决定。
 */
internal fun planPositionChange(
    currentBalance: Double,
    currentPurchasePrice: Double,
    currentPrice: Double?,
    isAdd: Boolean,
    quantity: Double,
    inputPrice: Double?
): PositionTradePlan {
    val tradePrice = resolvePositionTradePrice(inputPrice, currentPrice, currentPurchasePrice)
    val absQuantity = abs(quantity)
    val signedDelta = if (isAdd) absQuantity else -absQuantity
    val newBalance = currentBalance + signedDelta
    val newPurchasePrice = if (isAdd) {
        computeWeightedPurchasePrice(
            existingBalance = currentBalance,
            existingPurchasePrice = currentPurchasePrice,
            addedQuantity = absQuantity,
            tradePrice = tradePrice
        )
    } else {
        currentPurchasePrice
    }
    return PositionTradePlan(
        newBalance = newBalance,
        tradePrice = tradePrice,
        tradeAmount = absQuantity * tradePrice,
        newPurchasePrice = newPurchasePrice
    )
}
