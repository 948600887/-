package com.example.stockdiary.network.model

import com.example.stockdiary.data.contract.SyncStrategy
import com.example.stockdiary.network.base.MarketData
import com.example.stockdiary.network.base.PriceData

data class StockData(
    override val code: String,
    override val name: String,
    override val price: Double,
    override val change: Double?,
    override val changePercent: Double?,
    override val timestamp: Long = System.currentTimeMillis(),
    override val high: Double? = null,
    override val low: Double? = null,
    override val open: Double? = null,
    override val volume: Long? = null,
    override val amount: Double? = null,
    val yesterdayClose: Double? = null,
    val market: String? = null,
    /**
     * 行情源返回的报价日（yyyy-MM-dd），不是抓取时刻。
     *
     * 快照准入用它判断「今天有没有真的收盘价」：周末/节假日缓存命中的是上一个交易日
     * 的价，报价日会明显早于今天。源不返回日期时为 null，调用方回落到 `lastSyncTime`。
     */
    val quoteDate: String? = null
) : PriceData, MarketData {
    
    val isUp: Boolean get() = (change ?: 0.0) > 0
    val isDown: Boolean get() = (change ?: 0.0) < 0
    val isFlat: Boolean get() = (change ?: 0.0) == 0.0
}

data class FundData(
    override val code: String,
    override val name: String,
    override val price: Double,
    override val change: Double?,
    override val changePercent: Double?,
    override val timestamp: Long = System.currentTimeMillis(),
    val netWorth: Double? = null,
    val netWorthDate: String? = null,
    val fundType: String? = null,
    val estimatedValue: Double? = null,
    val millionCopiesIncome: Double? = null,
    /** true = 本次刷新失败/被节流，返回的是旧净值，调用方不得把它当新价落库 */
    val isStale: Boolean = false,
    /** true = 来自 FundAPI 的内存/持久化缓存（用于展示，不代表本次重新抓取） */
    val isFromCache: Boolean = false
) : PriceData {
    
    val isUp: Boolean get() = (changePercent ?: 0.0) > 0
    val isEstimated: Boolean get() = netWorth != null && price != netWorth
}

data class CryptoData(
    override val code: String,
    override val name: String,
    override val price: Double,
    override val change: Double?,
    override val changePercent: Double?,
    override val timestamp: Long = System.currentTimeMillis(),
    override val high: Double? = null,
    override val low: Double? = null,
    override val open: Double? = null,
    override val volume: Long? = null,
    override val amount: Double? = null
) : PriceData, MarketData {
    
    val isUp: Boolean get() = (changePercent ?: 0.0) > 0
}

sealed class AssetPrice {
    data class Stock(val data: StockData) : AssetPrice()
    data class Fund(val data: FundData) : AssetPrice()
    data class Crypto(val data: CryptoData) : AssetPrice()
    
    val price: Double get() = when (this) {
        is Stock -> data.price
        is Fund -> data.price
        is Crypto -> data.price
    }
    
    val code: String get() = when (this) {
        is Stock -> data.code
        is Fund -> data.code
        is Crypto -> data.code
    }
}

data class MarketStatus(
    val isOpen: Boolean,
    val nextOpen: String?,
    val nextClose: String?
) {
    companion object {
        fun current(): MarketStatus {
            // 交易时段判断统一收敛到 SyncStrategy.isInTradingHours()（交易日 + 9:30-11:30 /
            // 13:00-15:00；周末与法定节假日由 TradingCalendar 排除，午间休市也不算）。
            // 删除此处重复的本地副本，避免两处口径漂移。
            val isDuringHours = SyncStrategy.isInTradingHours()
            
            return MarketStatus(
                isOpen = isDuringHours,
                nextOpen = if (!isDuringHours) "09:30:00" else null,
                nextClose = if (isDuringHours) "15:00:00" else null
            )
        }
    }
}
