package com.example.stockdiary.data.calculator

import com.example.stockdiary.network.FundHoldingParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 指数权重对账（阶段 3）：**只提示、不覆盖**。
 *
 * 这里钉住四条契约：
 * 1. 偏差按交集上的总变差距离算（`Σ|w_基金 − w_指数| / 2`），单位百分点；
 * 2. 交集太小 / 覆盖太低时**不给结论**（返回 null），避免用前十大去和 300 只比；
 * 3. 超阈值只改提示语气，不产生任何金额字段；
 * 4. 归一键复用标的归一（`600519` 与 `sh600519` 必须对上）。
 */
class IndexWeightReconcilerTest {

    @Test
    fun `偏差按交集总变差距离计算`() {
        val snapshot = snapshotOf(
            "600519" to 6.0,
            "000001" to 5.0,
            "000002" to 5.0,
            "600036" to 5.0,
            "000858" to 4.0,
            "601318" to 5.0
        )
        val index = mapOf(
            "600519" to 7.0,
            "000001" to 5.0,
            "000002" to 5.0,
            "600036" to 5.0,
            "000858" to 4.0,
            "601318" to 5.0
        )

        val check = IndexWeightReconciler.compare(
            snapshot = snapshot,
            fundKey = "sh510300",
            indexCode = "000300",
            indexName = "沪深300",
            weightDate = "20261130",
            indexWeights = index
        )

        assertEquals(6, check!!.comparedCount)
        assertEquals(31.0, check.coveragePercent, 0.001)
        // 只有 600519 差 1 个点，总变差 = 1/2
        assertEquals(0.5, check.deviationPp, 0.001)
        assertFalse(check.exceedsThreshold)
        assertTrue(check.message.contains("沪深300"))
        assertTrue(check.message.contains("不覆盖实际持仓"))
    }

    @Test
    fun `偏差超阈值只改提示语气`() {
        val snapshot = snapshotOf(
            "600519" to 1.0, "000001" to 1.0, "000002" to 1.0,
            "600036" to 1.0, "000858" to 1.0, "601318" to 1.0
        )
        val index = mapOf(
            "600519" to 8.0, "000001" to 8.0, "000002" to 8.0,
            "600036" to 8.0, "000858" to 8.0, "601318" to 8.0
        )

        val check = IndexWeightReconciler.compare(
            snapshot, "sh510300", "000300", "沪深300", "20261130", index
        )!!

        assertEquals(21.0, check.deviationPp, 0.001)
        assertTrue(check.exceedsThreshold)
        assertTrue(check.message.startsWith("指数权重偏差偏大"))
    }

    @Test
    fun `交集太小或覆盖太低不给结论`() {
        // 只有 3 只能对上 → null
        val thin = snapshotOf("600519" to 9.0, "000001" to 8.0, "000002" to 7.0)
        val index = mapOf(
            "600519" to 9.0, "000001" to 8.0, "000002" to 7.0,
            "600036" to 5.0, "000858" to 5.0, "601318" to 5.0
        )
        assertNull(
            IndexWeightReconciler.compare(thin, "sh510300", "000300", "沪深300", "20261130", index)
        )

        // 6 只都能对上，但指数权重合计只有 6% → 覆盖面不够，仍是 null
        val wide = snapshotOf(
            "600519" to 0.1, "000001" to 0.1, "000002" to 0.1,
            "600036" to 0.1, "000858" to 0.1, "601318" to 0.1
        )
        val tinyIndex = mapOf(
            "600519" to 1.0, "000001" to 1.0, "000002" to 1.0,
            "600036" to 1.0, "000858" to 1.0, "601318" to 1.0
        )
        assertNull(
            IndexWeightReconciler.compare(wide, "sh510300", "000300", "沪深300", "20261130", tinyIndex)
        )
    }

    @Test
    fun `归一键复用标的归一_带市场前缀的持仓也能对上`() {
        val snapshot = snapshotOf("sh600519" to 9.0, "sh600036" to 5.0)
            .let { base ->
                base.copy(
                    stocks = base.stocks + listOf(
                        row("000001", 5.0),
                        row("000002", 5.0),
                        row("000858", 4.0),
                        row("601318", 5.0)
                    )
                )
            }
        val index = mapOf(
            "600519" to 9.0, "600036" to 5.0, "000001" to 5.0,
            "000002" to 5.0, "000858" to 4.0, "601318" to 5.0
        )

        val check = IndexWeightReconciler.compare(
            snapshot, "sh510300", "000300", "沪深300", "20261130", index
        )

        assertEquals(6, check!!.comparedCount)
        assertEquals(0.0, check.deviationPp, 0.001)
    }

    private fun row(code: String, ratio: Double) = FundHoldingParser.StockHolding(
        code = code,
        name = code,
        ratioPercent = ratio,
        exchange = "",
        indexCode = "",
        industry = ""
    )

    private fun snapshotOf(vararg pairs: Pair<String, Double>) = FundHoldingParser.Snapshot(
        fundCode = "sh510300",
        reportDate = "2026-06-30",
        stocks = pairs.map { row(it.first, it.second) },
        bondCount = 0,
        fofCount = 0,
        coveragePercent = pairs.sumOf { it.second },
        source = FundHoldingParser.SOURCE_ARCHIVE_FULL
    )
}
