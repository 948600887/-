package com.example.stockdiary.data.repository

import com.example.stockdiary.data.dividend.DividendRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 批量分红「单只失败」与「确实没有分红」的区分口径。
 *
 * ## 为什么必须有这组
 *
 * `getDividendRecordsBatch` 里，「单只失败」和「确实没有分红」的产物是**同形**的：
 * 前者是该 symbol 干脆不在 map 里（批量读 catch 住了异常），后者更常见的是
 * `getDividendsBySymbol` 内部所有数据源都没应答 —— 它不抛异常、直接返回空列表
 * （只 markFailed）。消费端一律 `recordsBySymbol[symbol].orEmpty()` 按 0 条渲染，
 * 于是日历上那几格分红静默消失，而仓库口径（[DividendSourceUnavailableException]）
 * 明确区分「没问到」和「没有」。
 *
 * 判据收在 [batchFailedSymbols] 一个纯函数里，与 `wasLastFetchFailed` 同一口径；
 * 文案收在 [dividendCoverageHint] 里，与首页「N 个标的未取到分红」同一套说法。
 */
class DividendBatchCoverageTest {

    private fun record(date: String = "2025-06-12") = DividendRecord(
        exDividendDate = date,
        dividendPerShare = "5.0",
        announceDate = "",
        fiscalYear = "2025",
        paymentDate = null
    )

    // ---------- batchFailedSymbols：三个分支 ----------

    @Test
    fun `批量读抛出异常的标的不在map里_算没问到`() {
        // getDividendRecordsBatch 的 catch 分支：刻意不往 out 里塞 emptyList() 冒充成功，
        // 于是该 symbol 缺席 —— 缺席必须算「没问到」，不能当成「没有分红」
        val failed = batchFailedSymbols(
            symbols = listOf("sh600519", "sh600900"),
            recordsBySymbol = mapOf("sh600900" to listOf(record())),
            wasLastFetchFailed = { false }
        )
        assertEquals(setOf("sh600519"), failed)
    }

    @Test
    fun `空列表且上一轮抓取失败_算没问到`() {
        // 全源未应答的主路径：getDividendsBySymbol 不抛异常，返回空 + markFailed，
        // 所以 map 里是 symbol -> []。只看「有没有条目」判不出来，必须看抓取状态
        val failed = batchFailedSymbols(
            symbols = listOf("sh600519"),
            recordsBySymbol = mapOf("sh600519" to emptyList()),
            wasLastFetchFailed = { true }
        )
        assertEquals(setOf("sh600519"), failed)
    }

    @Test
    fun `空列表但上一轮抓取成功_不算没问到_那是确实没有分红`() {
        // 反向误报同样有害：抓成功过、结论就是「今年没分红」，报成「未取到」会让用户
        // 以为数据不全，去反复刷新
        val failed = batchFailedSymbols(
            symbols = listOf("sh600519"),
            recordsBySymbol = mapOf("sh600519" to emptyList()),
            wasLastFetchFailed = { false }
        )
        assertTrue(failed.isEmpty())
    }

    @Test
    fun `有记录时不问抓取状态_算问到了`() {
        // 有非空记录就是问到了：即便历史上失败过（wasLastFetchFailed=true），
        // 也不该提示「未取到」——那是拿旧状态吓人
        val failed = batchFailedSymbols(
            symbols = listOf("sh600900"),
            recordsBySymbol = mapOf("sh600900" to listOf(record())),
            wasLastFetchFailed = { true }
        )
        assertTrue(failed.isEmpty())
    }

    @Test
    fun `同一symbol重复出现只算一次_且出参按symbol去重`() {
        // 持仓页可能把同一只票按账户拆成多条（批量读的 symbols 来自 mergedAssets，
        // 但别的调用方未必合并过），重复不能让「N 个标的」多算
        val failed = batchFailedSymbols(
            symbols = listOf("sh600519", "sh600519", "sh600900"),
            recordsBySymbol = mapOf("sh600900" to listOf(record())),
            wasLastFetchFailed = { false }
        )
        assertEquals(setOf("sh600519"), failed)
    }

    @Test
    fun `空输入返回空集合`() {
        assertTrue(
            batchFailedSymbols(emptyList(), emptyMap()) { true }.isEmpty()
        )
    }

    // ---------- dividendCoverageHint：文案与边界 ----------

    @Test
    fun `有失败标的时给出与首页同一口径的提示`() {
        // 首页是「N 个标的未取到分红，收入按已有数据估算」（DividendIncomeLoader 的
        // failedSymbols 那条）。这里只把后半句换成日历语境，前半句一字不差，
        // 不另造第二套说法
        assertEquals("3 个标的未取到分红，日历按已有数据展示", dividendCoverageHint(3))
    }

    @Test
    fun `没有失败标的不提示`() {
        assertNull(dividendCoverageHint(0))
        // 负数是脏输入（理论上不可能），同样不该弹提示
        assertNull(dividendCoverageHint(-1))
    }
}
