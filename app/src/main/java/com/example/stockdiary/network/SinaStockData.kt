package com.example.stockdiary.network

data class SinaStockData(
    val name: String = "",
    val code: String = "",
    val price: Double = 0.0,
    val change: Double = 0.0,
    val changePercent: Double = 0.0,
    val open: Double = 0.0,
    val prevClose: Double = 0.0,
    val high: Double = 0.0,
    val low: Double = 0.0,
    /**
     * 成交量 / 成交额：**口径按来源不同，禁止跨源比较**——
     * 新浪为「股 / 元」，腾讯为「手 / 万元」，同一字段名历史遗留未归一（当前无展示消费方）。
     */
    val volume: Long = 0L,
    val amount: Double = 0.0,
    val date: String = "",
    val time: String = "",
    val peRatio: Double = 0.0,
    val marketCap: Double = 0.0,
    val circulatingCap: Double = 0.0,
    val turnoverRate: Double = 0.0,
    val pbRatio: Double = 0.0,
    val amplitude: Double = 0.0
)