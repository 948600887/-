package com.example.stockdiary.database

/**
 * `GROUP BY symbol` 的计数投影：只携带 symbol 与行数，不把整行实体读进内存。
 *
 * 供设置页的交易 / 分红笔数统计使用（SQL 侧 COUNT/GROUP BY，Flow 只发计数）。
 */
data class SymbolCount(
    val symbol: String,
    val count: Int
)
