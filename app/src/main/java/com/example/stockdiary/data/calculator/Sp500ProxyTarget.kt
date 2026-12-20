package com.example.stockdiary.data.calculator

import com.example.stockdiary.database.Asset
import com.example.stockdiary.database.AssetType
import com.example.stockdiary.network.UnifiedPriceService

/**
 * 持仓里哪些资产算「标普500 指数代理」。
 *
 * ## 为什么单独一个口径
 *
 * 币安买的 SPY / SPYB 是代币化美股：库里类型是 [AssetType.CRYPTO]、账户是币安，
 * 这两项都不能动（持仓分组 / 市值口径依赖它们）。但穿透页若只收 FUND 与 STOCK，
 * 这笔钱就既进不了分母、也进不了敞口——页面上凭空少一块。
 *
 * 识别**复用**取价链路的代币化美股白名单与 [UnifiedPriceService.tokenizedUsStockCode]：
 * - `SPY` / `SPYB` / `SPYBUSDT` → `usSPY`；
 * - `SPYUSDT`（无 B 壳层的裸 ticker + USDT）是永续合约命名，**不认**；
 * - BTC / ETH 等其它加密资产一律不进代理口径。
 *
 * 目前白名单里只有 SPY（标普500 ETF）映射到代理；QQQ / AAPL 等代币化美股不是标普500
 * 代理，[proxyKey] 返回 null，不做任何折算。
 */
object Sp500ProxyTarget {

    /** 代理归一键：与美股行情链路的内部规范形态一致（`usSPY`）。 */
    const val PROXY_KEY = "usSPY"

    /** 资产是否是标普500 代理（代币化 SPY / SPYB）。 */
    fun isProxyAsset(asset: Asset): Boolean =
        asset.type == AssetType.CRYPTO && proxyKey(asset.symbol) != null

    /**
     * 代码 → 代理归一键；不是标普500 代理返回 null。
     *
     * 只做形态判定，不碰账户 / 分组 / 落库 symbol。
     */
    fun proxyKey(symbol: String?): String? {
        val raw = symbol?.trim().orEmpty()
        if (raw.isEmpty()) return null
        val usCode = UnifiedPriceService.tokenizedUsStockCode(raw) ?: return null
        return usCode.takeIf { it == PROXY_KEY }
    }
}
