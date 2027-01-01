package com.example.stockdiary.data.dividend

import com.example.stockdiary.database.perTenSharesToAmount

/**
 * 见 [perTenSharesToAmount]。
 *
 * P3-1：原在 `database/DividendExtensions.kt`，但 [DividendRecord] 属于本包，
 * 留在 database 包会形成 database → data 的反向依赖边；现下沉到本包。
 * 公式本体仍只在 [perTenSharesToAmount] 一处实现，签名与行为不变。
 */
fun DividendRecord.amountFor(balance: Double): Double =
    perTenSharesToAmount(dividendPerShare.toDoubleOrNull() ?: 0.0, balance)
