package com.example.stockdiary.data.calculator

import com.example.stockdiary.network.FundHoldingParser
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 指数权重对账执行器回归（2026-12-19 线上 P0：对账阻塞请求跑在 Main）。
 *
 * 钉住三条：
 * 1. 取数整段在 IO 线程执行，不再碰 Main（`NetworkOnMainThreadException` 的根因）；
 * 2. 候选 = 场内优先 + 基金市值降序，最多 3 只；
 * 3. 只有半年报/年报全量快照参与对账。
 */
class IndexWeightCheckRunnerTest {

    private fun snapshot(
        code: String,
        source: String = FundHoldingParser.SOURCE_ARCHIVE_FULL
    ) = FundHoldingParser.Snapshot(
        fundCode = code,
        reportDate = "2026-06-30",
        // 有持仓才可能参与对账：空表快照（档案明确无持仓）2026-12-19 起不再占名额。
        stocks = listOf(
            FundHoldingParser.StockHolding(
                code = "600519",
                name = "贵州茅台",
                ratioPercent = 3.09,
                exchange = "1",
                indexCode = "",
                industry = "食品饮料"
            )
        ),
        bondCount = 0,
        fofCount = 0,
        source = source
    )

    @Test
    fun `对账取数整体在IO线程执行`() = runBlocking {
        val callerThread = Thread.currentThread().name
        var resolveThread: String? = null

        IndexWeightCheckRunner.run(
            snapshots = mapOf("sh510300" to snapshot("510300")),
            resolve = {
                resolveThread = Thread.currentThread().name
                null
            }
        )

        assertNotNull(resolveThread)
        assertFalse(
            "对账取数不得留在调用线程（$callerThread）上",
            resolveThread == callerThread
        )
        assertFalse("对账取数不得跑在 main 上", resolveThread == "main")
    }

    @Test
    fun `候选场内优先再按基金市值降序且只取三只`() = runBlocking {
        val snapshots = linkedMapOf(
            "fund_110022" to snapshot("110022"),
            "sz159915" to snapshot("159915"),
            "sh510300" to snapshot("510300"),
            "fund_012350" to snapshot("012350")
        )
        // 场外 110022 的市值远大于场内两只：场内优先仍要排在它前面。
        val marketValues = mapOf(
            "fund_110022" to 1_000_000.0,
            "sz159915" to 100.0,
            "sh510300" to 500.0,
            "fund_012350" to 3_000.0
        )
        val asked = ArrayList<String>()

        IndexWeightCheckRunner.run(snapshots, marketValues) { code ->
            asked += code
            null
        }

        // 场内按市值降序（510300 > 159915），场外按市值降序补第 3 只（110022 > 012350）
        assertEquals(listOf("510300", "159915", "110022"), asked)
    }

    @Test
    fun `只有全量快照参与对账`() = runBlocking {
        val asked = ArrayList<String>()

        IndexWeightCheckRunner.run(
            snapshots = mapOf(
                "sh510300" to snapshot("510300", FundHoldingParser.SOURCE_ARCHIVE_QUARTER),
                "sz159915" to snapshot("159915", FundHoldingParser.SOURCE_MOBILE),
                // 全量来源但档案明确无持仓（空表）：没有可比对的持仓，不占 3 个名额
                "sh511990" to snapshot("511990").copy(stocks = emptyList())
            )
        ) { code ->
            asked += code
            null
        }

        assertTrue(asked.isEmpty())
    }
}
