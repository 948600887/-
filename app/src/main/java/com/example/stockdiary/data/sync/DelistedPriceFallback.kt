package com.example.stockdiary.data.sync

import com.example.stockdiary.common.MarketClock
import com.example.stockdiary.data.contract.PendingPriceWrite
import com.example.stockdiary.common.LineageOrigin
import com.example.stockdiary.common.PriceLineage
import com.example.stockdiary.common.PriceLineageRecorder
import com.example.stockdiary.common.SourceIds
import com.example.stockdiary.database.Asset
import com.example.stockdiary.database.AssetType
import com.example.stockdiary.network.EastmoneyDelistedQuoteApi
import com.example.stockdiary.utils.AppLogger
import com.example.stockdiary.utils.StockCodeManager
import java.time.LocalDate
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/**
 * 退市股兜底：用东财 K 线的最后一根收盘价更新价格。
 *
 * 从 [AssetSyncManager.syncSingleAsset] 外提：这是一条与正常取价源**完全隔离**的
 * 兜底链路，只更新价格，不计成功、不计失败，也不喂任何数据源健康 / 熔断。
 *
 * 退市标的（400xxx/420xxx 老三板）新浪 / 腾讯都没有报价，但东财 K 线仍保留
 * 最后一根周收盘（实测 R东方1 2026-11-06 收盘 0.22）。
 *
 * ## 必须走 isDelistedForSync 而不是 isDelisted
 *
 * 后者的「6 位数字 + 400/420 前缀」和天天基金场外代码段是重叠的——400030
 * （东方添益债券）、420102 都是用户持仓里的真基金。误杀后不发行情请求、不计失败，
 * 价格永久冻结且用户端零信号，比没有豁免更糟。isDelistedForSync 会放行 fund_ 前缀的
 * 场外份额，同时仍能认出老三板真退市股（bj400264 / sh400123）。
 *
 * 还必须再加一道**类型闸**：只兜底 STOCK。FUND 且不带 fund_ 前缀的 400/420
 * （手动录入 400030/420102 后规范化成 bj400030/bj420102）仍是场外基金，
 * 东财股票 K 线里没有它的行情；放进兜底只会拿错价或白等一次请求。
 */
internal class DelistedPriceFallback(
    private val priceWriter: SyncPriceWriter,
    private val cache: DelistedQuoteCache
) {

    /**
     * 若是退市股票则走兜底并返回 true；调用方据此记「退市」跳过并返回。
     * 非退市标的（含 FUND 类型的 400/420 号段）返回 false，走正常取价分支。
     */
    suspend fun handleIfDelisted(
        asset: Asset,
        stats: SyncRoundStats,
        networkAvailable: Boolean?
    ): Boolean {
        val symbol = asset.symbol
        if (asset.type != AssetType.STOCK || !StockCodeManager.isDelistedForSync(symbol)) {
            return false
        }
        val delistedSymbol = symbol ?: return false
        // 同一自然日已经确认过：不再请求东财（失败也落检查日，避免每轮重试）
        if (cache.isCheckedOn(delistedSymbol)) {
            AppLogger.d("跳过退市标的（今日已确认无新收盘）: ${asset.name}（$delistedSymbol）", TAG)
            return true
        }
        if (networkAvailable == false) {
            AppLogger.i("跳过退市标的（当前无网络，待恢复后再取历史收盘）: ${asset.name}（$delistedSymbol）", TAG)
            return true
        }

        val quote = EastmoneyDelistedQuoteApi.fetchLastClose(delistedSymbol)
        if (quote != null) {
            // 顺序很重要：先写价、成功后再落检查日。
            // 反过来的话，写价被打断/失败时检查日已经记下，当天不会再重试，
            // 这只退市股的价格就会一直停在旧值。
            val written = runCatching {
                withContext(NonCancellable) {
                    // P3-02（2026-12-31）：必须带上行情的交易日 —— 与下面血缘的 asOf 同一口径。
                    // 不带的话 `lastSyncTime` 会被写成 `now`，而快照准入把「asOf 缺失」当今日价
                    // （回落 lastSyncTime >= 今日 15:00），于是一周前的老三板周收盘价就被当成
                    // 今日收盘点固化进历史曲线。
                    priceWriter.write(
                        PendingPriceWrite(
                            symbol = delistedSymbol,
                            price = quote.price,
                            asOfDate = quote.tradeDate
                        )
                    )
                }
            }.isSuccess
            if (written) {
                cache.record(delistedSymbol, quote)
                // 兜底价也要有血缘：asOf 用行情交易日（老三板按周成交，可能滞后一周），
                // 不能用抓取时刻冒充。交易日是 A 股口径，时区按北京时间。
                val asOf = runCatching {
                    LocalDate.parse(quote.tradeDate)
                        .atTime(15, 0)
                        .atZone(MarketClock.zone)
                        .toInstant()
                        .toEpochMilli()
                }.getOrDefault(System.currentTimeMillis())
                PriceLineageRecorder.report(
                    delistedSymbol,
                    PriceLineage(
                        code = delistedSymbol,
                        sourceId = SourceIds.EASTMONEY_DELISTED,
                        origin = LineageOrigin.IN_MEMORY,
                        asOf = asOf,
                        fetchedAt = System.currentTimeMillis(),
                        roundId = stats.roundId
                    )
                )
                // 退市兜底也是**成功落到新价**：卡片上的「上次更新未成功」必须随之消失
                stats.markSucceeded(asset.id)
                // 交易日只进日志/缓存，界面按普通价格展示，不加「历史收盘」标注
                AppLogger.i(
                    "退市标的按东财最后收盘更新: ${asset.name}（$delistedSymbol，" +
                        "交易日 ${quote.tradeDate}，收盘 ${quote.price}）",
                    TAG
                )
            } else {
                AppLogger.w(
                    "退市兜底写价失败，保留原价、下一轮重试: ${asset.name}（$delistedSymbol）",
                    TAG
                )
            }
        } else {
            // 没拿到价也要落检查日：同一交易日不重复打东财
            cache.record(delistedSymbol, null)
            AppLogger.i("跳过退市标的: ${asset.name}（$delistedSymbol，东财无可用历史收盘）", TAG)
        }
        return true
    }

    private companion object {
        const val TAG = "AssetSyncManager"
    }
}
