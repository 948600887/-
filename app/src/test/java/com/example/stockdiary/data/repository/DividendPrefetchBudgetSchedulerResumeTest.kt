package com.example.stockdiary.data.repository

import android.content.Context
import android.content.SharedPreferences
import com.example.stockdiary.data.dividend.DividendRecord
import com.example.stockdiary.utils.StockCodeManager
import io.mockk.every
import io.mockk.mockk
import java.util.Collections
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 分红预取「可续跑 + 并发请求不丢弃」回归。
 *
 * 1. 预算到点跳过的标的下一轮必须排在最前（本轮已尝试过的标的靠持久化进度时间让位）；
 * 2. 已有预取在跑时，后续请求并入待续跑队列并在当前轮结束后执行，不再整轮丢弃。
 */
class DividendPrefetchBudgetSchedulerResumeTest {

    private val prefs = FakeSharedPreferences()
    private val context = mockk<Context>(relaxed = true) {
        every { getSharedPreferences(any(), any()) } returns prefs
    }

    private fun newScheduler(): DividendPrefetchBudgetScheduler = DividendPrefetchBudgetScheduler(
        memoryCache = DividendMemoryCache(),
        fetchStateStore = DividendFetchStateStore(context)
    )

    @Test
    fun 预算跳过的标的下一轮优先接续_不会每次从头再撞预算() = runBlocking {
        val scheduler = newScheduler()
        val symbols = listOf("fund_010001", "fund_010002", "fund_010003")
        val normalized = symbols.map { StockCodeManager.normalizeSymbol(it) }
        val round1Fetched = Collections.synchronizedList(mutableListOf<String>())
        val round2Fetched = Collections.synchronizedList(mutableListOf<String>())

        // 第一轮：预算 60ms，前两个抓取各耗时 120ms，第三个在信号量排队超过预算 → 被跳过
        scheduler.prefetch(
            symbols = symbols,
            forceRefresh = true,
            timeBudgetMs = 60L,
            prefetchBatch = { _, _ -> emptyMap() },
            fetchSingle = { symbol, _, _ ->
                round1Fetched.add(symbol)
                delay(120)
                emptyList<DividendRecord>()
            },
            onOtcRateLimited = {}
        )
        assertEquals("预算内只应处理前两个", 2, round1Fetched.size)
        val skipped = normalized.filter { it !in round1Fetched }
        assertEquals("第三个应被预算跳过", 1, skipped.size)

        // 第二轮：预算充足。未尝试过的那个必须排最前（而不是重新从 010001 开始）
        scheduler.prefetch(
            symbols = symbols,
            forceRefresh = true,
            timeBudgetMs = 600_000L,
            prefetchBatch = { _, _ -> emptyMap() },
            fetchSingle = { symbol, _, _ ->
                round2Fetched.add(symbol)
                emptyList<DividendRecord>()
            },
            onOtcRateLimited = {}
        )
        assertEquals("第二轮应处理全部 3 只", 3, round2Fetched.size)
        assertTrue(
            "上一轮被预算跳过的标的必须进入第一片（排最前）: $round2Fetched",
            skipped.single() in round2Fetched.take(2)
        )
        assertTrue(
            "上一轮被跳过的标的不能又被排到最后: $round2Fetched",
            round2Fetched.last() != skipped.single()
        )
    }

    @Test
    fun 已有预取在进行时后续请求并入待续跑队列_不丢弃() = runBlocking {
        val scheduler = newScheduler()
        val firstEntered = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val fetched = Collections.synchronizedList(mutableListOf<String>())

        val firstJob = launch {
            scheduler.prefetch(
                symbols = listOf("fund_010001"),
                forceRefresh = true,
                timeBudgetMs = 600_000L,
                prefetchBatch = { _, _ -> emptyMap() },
                fetchSingle = { symbol, _, _ ->
                    fetched.add(symbol)
                    if (symbol == StockCodeManager.normalizeSymbol("fund_010001")) {
                        firstEntered.complete(Unit)
                        releaseFirst.await()
                    }
                    emptyList<DividendRecord>()
                },
                onOtcRateLimited = {}
            )
        }
        firstEntered.await()

        // 第一轮还卡在 fetchSingle 里，第二轮进来不能直接丢弃，应排队等待接续
        val secondJob = async {
            scheduler.prefetch(
                symbols = listOf("fund_010002"),
                forceRefresh = true,
                timeBudgetMs = 600_000L,
                prefetchBatch = { _, _ -> emptyMap() },
                fetchSingle = { symbol, _, _ ->
                    fetched.add(symbol)
                    emptyList<DividendRecord>()
                },
                onOtcRateLimited = {}
            )
        }
        // 超过撞锁短等窗口（1s），确保走「并入待续跑队列」而不是直接等锁
        delay(1_300)
        releaseFirst.complete(Unit)

        withTimeout(10_000) {
            firstJob.join()
            secondJob.await()
        }
        assertTrue("第一轮的标的应已抓取: $fetched", StockCodeManager.normalizeSymbol("fund_010001") in fetched)
        assertTrue(
            "已有预取在跑时，后续请求不能丢弃，应在当前轮结束后接续执行: $fetched",
            StockCodeManager.normalizeSymbol("fund_010002") in fetched
        )
    }

    @Test
    fun 预取进度时间写入并随批次落盘_用于接续排序() {
        val store = DividendFetchStateStore(context)
        store.beginBatch()
        store.markPrefetchAttempted("fund_010001")
        assertTrue(
            "批次内立即可见进度时间",
            store.lastPrefetchAttemptAt("fund_010001") != null
        )
        assertTrue(
            "批量读取也应包含进度键",
            store.allLongEntries().containsKey("prefetchAt_fund_010001")
        )
        store.endBatch()
        assertTrue(
            "轮末落盘后仍可读",
            store.lastPrefetchAttemptAt("fund_010001") != null
        )
        assertNull("未尝试的标的没有进度时间", store.lastPrefetchAttemptAt("fund_010002"))
    }

    /** 纯 JVM 内存版 SharedPreferences：让批次落盘/跨轮读取在单测里真实生效 */
    private class FakeSharedPreferences : SharedPreferences {
        private val data = HashMap<String, Any?>()

        override fun getAll(): MutableMap<String, *> = HashMap(data)
        override fun getString(key: String, defValue: String?): String? = data[key] as? String ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String, defValues: MutableSet<String>?): MutableSet<String>? =
            data[key] as? MutableSet<String> ?: defValues
        override fun getInt(key: String, defValue: Int): Int = data[key] as? Int ?: defValue
        override fun getLong(key: String, defValue: Long): Long = data[key] as? Long ?: defValue
        override fun getFloat(key: String, defValue: Float): Float = data[key] as? Float ?: defValue
        override fun getBoolean(key: String, defValue: Boolean): Boolean = data[key] as? Boolean ?: defValue
        override fun contains(key: String): Boolean = data.containsKey(key)
        override fun edit(): SharedPreferences.Editor = EditorImpl()
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit

        private inner class EditorImpl : SharedPreferences.Editor {
            private val pending = HashMap<String, Any?>()
            private val removals = HashSet<String>()
            private var clearAll = false

            override fun putString(key: String, value: String?): SharedPreferences.Editor = apply { pending[key] = value }
            override fun putStringSet(key: String, values: MutableSet<String>?): SharedPreferences.Editor = apply { pending[key] = values }
            override fun putInt(key: String, value: Int): SharedPreferences.Editor = apply { pending[key] = value }
            override fun putLong(key: String, value: Long): SharedPreferences.Editor = apply { pending[key] = value }
            override fun putFloat(key: String, value: Float): SharedPreferences.Editor = apply { pending[key] = value }
            override fun putBoolean(key: String, value: Boolean): SharedPreferences.Editor = apply { pending[key] = value }
            override fun remove(key: String): SharedPreferences.Editor = apply { removals.add(key) }
            override fun clear(): SharedPreferences.Editor = apply { clearAll = true }
            override fun commit(): Boolean {
                if (clearAll) data.clear()
                removals.forEach { data.remove(it) }
                pending.forEach { (k, v) -> if (v == null) data.remove(k) else data[k] = v }
                return true
            }
            override fun apply() { commit() }
        }
    }
}
