package com.example.stockdiary.data.prefs

import android.content.Context
import android.content.SharedPreferences

/**
 * 「每个标的上一次成功落库的行情，属于哪一天」的轻量持久层。
 *
 * ## 为什么不用 Room 加字段
 *
 * `assets` 加一列会把 DB 版本从 18 提到 19，而 v19 迁移没有真机可验证
 * （`tools/check_invariants.py` 的 A7 锁 Room v18）。as-of 日期只用于「今天有没有
 * 真的收盘价」这一条快照准入判断，丢了最坏是回落到旧的 `lastSyncTime` 口径，
 * 不会让金额错误。所以用 SharedPreferences 存 `symbol → yyyy-MM-dd`，零迁移。
 *
 * ## 写入口径
 *
 * 只在**价格成功写库**时写：[com.example.stockdiary.data.contract.PendingPriceWrite.asOfDate]
 * - 股票/场内基金取行情源返回的报价日；
 * - 场外基金取净值公布日 `navDate`；
 * - 加密、退市兜底等没有「交易日」概念的，不写，读取时自然回落 `lastSyncTime`。
 *
 * 与 Room 不共享事务：极端情况下价格写成功、日期写失败，只会少一条 as-of 证据，
 * 由回落口径兜住，不会出现「金额是新的、日期是旧的」这种互相矛盾的持久状态。
 */
class QuoteAsOfStore private constructor(context: Context) {

    private val prefs: SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /** 记录 [symbol] 最近一次成功落库行情的 as-of 日期（yyyy-MM-dd） */
    @Synchronized
    fun mark(symbol: String, date: String) {
        markAll(mapOf(symbol to date))
    }

    /**
     * 一轮批量落价收尾：把本轮所有 `symbol → asOfDate` 合并进**一次** `apply()`。
     * 逐个 `mark` 会在一轮上百只标的时触发上百次 SharedPreferences 写盘。
     */
    @Synchronized
    fun markAll(marks: Map<String, String>) {
        if (marks.isEmpty()) return
        val editor = prefs.edit()
        var hasWrite = false
        for ((symbol, date) in marks) {
            if (symbol.isBlank() || date.isBlank()) continue
            editor.putString(symbol, date.trim())
            hasWrite = true
        }
        if (hasWrite) editor.apply()
    }

    /** 删除单个 symbol 的 as-of 记录（删除资产时调用）。 */
    @Synchronized
    fun remove(symbol: String) {
        if (symbol.isBlank()) return
        if (!prefs.contains(symbol)) return
        prefs.edit().remove(symbol).apply()
    }

    /** 全量读取 `symbol → as-of 日期`；快照准入一次取完，避免逐资产查 prefs */
    fun readAll(): Map<String, String> =
        prefs.all.mapNotNull { (symbol, value) ->
            (value as? String)?.takeIf { it.isNotBlank() }?.let { symbol to it }
        }.toMap()

    /** 清空（删除所有数据时调用） */
    @Synchronized
    fun clearAll() {
        prefs.edit().clear().apply()
    }

    companion object {
        private const val PREFS_NAME = "quote_as_of_prefs"

        @Volatile
        private var instance: QuoteAsOfStore? = null

        fun getInstance(context: Context): QuoteAsOfStore =
            instance ?: synchronized(this) {
                instance ?: QuoteAsOfStore(context.applicationContext).also { instance = it }
            }
    }
}
