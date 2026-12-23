package com.example.stockdiary.data.repository

import android.content.Context
import com.example.stockdiary.database.StockDatabase
import com.example.stockdiary.database.Transaction
import com.example.stockdiary.common.MarketClock
import com.example.stockdiary.utils.AppLogger
import java.util.Collections

/**
 * 交易流水写入与短时间窗去重。
 *
 * 从 [AssetRepository] 外提：去重键的存活期是**进程内**的，与资产/报价格式无关；
 * 独立出来让「误触两次吃掉、真实分批买入入账」这条口径只有一个实现。
 *
 * ## 为什么是进程内 + 短时间窗
 *
 * 旧口径是按 (symbol,type,quantity,price,date) 五元组**持久化**判重
 * （transactionDao.findDuplicate）：用户同一天、同价位、同数量的两笔真实分批买入
 * （例如两笔各 100 股）会被当成重复而静默丢弃 —— 交易流水与持仓数量凭空少计。
 * 改成进程内 + 短时间窗后：误触两次仍被吃掉，真实分批买入能正常入账。
 */
internal class TransactionRecorder(private val context: Context) {

    /** 进程内「刚记录过」的交易指纹 → 时间戳，用于短时间窗内的重复调用去重。 */
    private val recentKeys = Collections.synchronizedMap(mutableMapOf<String, Long>())

    /**
     * 记录一笔交易；与资产变更同事务调用时直接调用本方法（不要再开事务）。
     *
     * [key] 在 [DEDUP_WINDOW_MS] 内重复出现即判为重复，静默跳过。
     */
    suspend fun record(
        symbol: String,
        name: String,
        type: String,
        quantity: Double,
        price: Double,
        fee: Double = 0.0,
        account: String = ""
    ) {
        val db = StockDatabase.getInstance(context)
        // 交易日期是写入型日期：按北京时间归属，不跟随设备时区
        val date = MarketClock.todayKey()
        // 只在极短时间窗内去重
        val now = System.currentTimeMillis()
        // account 纳入指纹：同 5 秒内两个不同账户的同参数交易不能互相误杀
        val key = "$symbol|$type|$quantity|$price|$date|$fee|$account"
        if (!markRecent(key, now)) {
            AppLogger.d("跳过重复交易记录: $symbol $type $quantity@$price $date", "AssetRepository")
            return
        }
        val transaction = Transaction(
            symbol = symbol,
            name = name,
            type = type,
            quantity = quantity,
            price = price,
            date = date,
            fee = fee
        )
        try {
            db.transactionDao().insertAll(listOf(transaction))
        } catch (e: Throwable) {
            // 写库失败（磁盘满 / 约束 / 取消）必须撤掉刚登记的指纹：
            // 否则用户 5 秒内重试会被当成「重复交易」静默跳过，资产写成功、流水却永久少一条。
            unmarkRecent(key)
            throw e
        }
    }

    /** 撤销一次尚未成功落库的指纹登记。 */
    private fun unmarkRecent(key: String) {
        synchronized(recentKeys) { recentKeys.remove(key) }
    }

    /**
     * 登记一条交易指纹。
     * @return true 表示这条不是重复（已登记，可以落库）
     */
    private fun markRecent(key: String, now: Long): Boolean {
        synchronized(recentKeys) {
            val last = recentKeys[key]
            if (last != null && now - last < DEDUP_WINDOW_MS) return false
            recentKeys[key] = now
            // 顺手清掉过期项，避免长期驻留的进程把这张表撑大
            if (recentKeys.size > 200) {
                recentKeys.entries.removeIf { now - it.value > DEDUP_WINDOW_MS }
            }
            return true
        }
    }

    private companion object {
        /** 交易去重的短时间窗（毫秒）：窗口内完全相同的交易才判为误触重复 */
        const val DEDUP_WINDOW_MS = 5_000L
    }
}
