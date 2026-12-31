package com.example.stockdiary.data.calculator

import com.example.stockdiary.common.Result
import com.example.stockdiary.network.FundHoldingParser
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ETF 联接二次穿透回归（2026-12-18）。
 *
 * 重点钉住：只穿一层、同目标去重、复用已抓快照、失败回落、上限护栏。
 * 全部用注入的假 `fetch`，不发真实网络请求。
 */
class LookthroughEtfResolverTest {

    private fun snapshot(
        code: String,
        rows: List<Pair<String, Double>> = emptyList(),
        etfCode: String = "",
        etfName: String = "",
        etfRatioPercent: Double = 0.0,
        reportDate: String = "2026-06-30"
    ) = FundHoldingParser.Snapshot(
        fundCode = code,
        reportDate = reportDate,
        stocks = rows.map { (symbol, ratio) ->
            FundHoldingParser.StockHolding(
                code = symbol,
                name = symbol,
                ratioPercent = ratio,
                exchange = "1",
                indexCode = "",
                industry = ""
            )
        },
        bondCount = 0,
        fofCount = 0,
        etfCode = etfCode,
        etfName = etfName,
        etfRatioPercent = etfRatioPercent,
        fetchedAt = 0L
    )

    @Test
    fun `联接判定_目标代码加低前十大才算`() {
        assertTrue(
            LookthroughEtfResolver.isFeeder(
                snapshot("001", listOf("600519" to 3.0), etfCode = "515080")
            )
        )
        // 没有目标 ETF 代码：即使前十大为空也不当联接
        assertTrue(
            !LookthroughEtfResolver.isFeeder(snapshot("002", emptyList(), etfCode = ""))
        )
        // 前十大合计高于阈值：自己有完整持仓，不替换
        assertTrue(
            !LookthroughEtfResolver.isFeeder(
                snapshot("003", listOf("600519" to 60.0), etfCode = "515080")
            )
        )
        // 含 >100% 异常行的快照不可信：不得据此认定为联接基金去追目标 ETF
        assertTrue(
            !LookthroughEtfResolver.isFeeder(
                snapshot("004", listOf("600519" to 120.0, "000001" to 3.0), etfCode = "515080")
            )
        )
    }

    @Test
    fun `零股票行的联接也走二次穿透并按持有比例缩放`() = runBlocking {
        // 015299 / 012349 形态：自己只有 0% 打新行、zqcc 一两条国债，股票行合计为 0。
        // 旧编排把它们掐在二次穿透之前，计算层只能归成纯债；现在必须能换成目标 ETF。
        val own = snapshot(
            "015299", emptyList(),
            etfCode = "513300", etfName = "纳斯达克ETF华夏", etfRatioPercent = 91.68
        )
        val etf = snapshot("513300", listOf("NVDA" to 8.14, "AAPL" to 7.18))

        val resolution = LookthroughEtfResolver.resolve(linkedMapOf("fund_015299" to own)) { code ->
            assertEquals("513300", code)
            Result.success(etf)
        }

        assertTrue(LookthroughEtfResolver.isFeeder(own))
        val path = resolution.paths.getValue("fund_015299")
        assertNull(path.fallbackReason)
        assertEquals(91.68, path.etfRatioPercent!!, 1e-6)
        val scaled = resolution.snapshots.getValue("fund_015299")
        assertEquals(8.14 * 0.9168, scaled.stocks[0].ratioPercent, 1e-6)
        assertEquals(7.18 * 0.9168, scaled.stocks[1].ratioPercent, 1e-6)
    }

    @Test
    fun `同一目标ETF的多只联接只请求一次`() = runBlocking {
        val calls = mutableListOf<String>()
        val etf = snapshot("515080", listOf("600519" to 10.0))
        val direct = linkedMapOf(
            "fund_001" to snapshot("001", listOf("600519" to 2.0), etfCode = "515080", etfName = "中证500ETF"),
            "fund_002" to snapshot("002", listOf("600519" to 1.0), etfCode = "515080", etfName = "中证500ETF")
        )

        val resolution = LookthroughEtfResolver.resolve(direct) { code ->
            calls += code
            Result.success(etf)
        }

        assertEquals(listOf("515080"), calls)
        assertEquals(etf, resolution.snapshots["fund_001"])
        assertEquals(etf, resolution.snapshots["fund_002"])
        assertEquals("中证500ETF", resolution.paths.getValue("fund_001").etfName)
        assertNull(resolution.paths.getValue("fund_001").fallbackReason)
    }

    @Test
    fun `非联接基金原样透传且不发起目标请求`() = runBlocking {
        val calls = mutableListOf<String>()
        val own = snapshot("003", listOf("600519" to 60.0), etfCode = "515080")
        val resolution = LookthroughEtfResolver.resolve(linkedMapOf("fund_003" to own)) { code ->
            calls += code
            Result.failure("should not be called")
        }

        assertTrue(calls.isEmpty())
        assertEquals(own, resolution.snapshots["fund_003"])
        assertTrue(resolution.paths.isEmpty())
    }

    @Test
    fun `只穿一层_目标ETF自己的ETFCODE不再请求`() = runBlocking {
        val calls = mutableListOf<String>()
        // 目标 ETF 自己也带 ETFCODE（FOF 常见），但它已经是最后一层
        val etf = snapshot(
            "515080", listOf("600519" to 10.0), etfCode = "510300", etfName = "沪深300ETF"
        )
        val direct = linkedMapOf(
            "fund_001" to snapshot("001", emptyList(), etfCode = "515080", etfName = "中证500ETF")
        )

        val resolution = LookthroughEtfResolver.resolve(direct) { code ->
            calls += code
            Result.success(etf)
        }

        assertEquals(listOf("515080"), calls)
        assertEquals(etf, resolution.snapshots["fund_001"])
    }

    @Test
    fun `按持有目标ETF的比例缩放持仓占比`() = runBlocking {
        val etf = snapshot("515080", listOf("600519" to 10.0, "000858" to 5.0))
            .copy(coveragePercent = 15.0)
        val own = snapshot(
            "001", listOf("600519" to 2.0),
            etfCode = "515080", etfName = "中证500ETF", etfRatioPercent = 90.0
        )

        val resolution = LookthroughEtfResolver.resolve(linkedMapOf("fund_001" to own)) {
            Result.success(etf)
        }

        val scaled = resolution.snapshots.getValue("fund_001")
        // 10% × 90% / 5% × 90% = 9% / 4.5%：联接到 ETF 的 10% 现金不再被算成股票敞口
        assertEquals(9.0, scaled.validStocks.first { it.code == "600519" }.ratioPercent, 1e-9)
        assertEquals(4.5, scaled.validStocks.first { it.code == "000858" }.ratioPercent, 1e-9)
        assertEquals(13.5, scaled.coveragePercent, 1e-9)
        assertEquals(90.0, resolution.paths.getValue("fund_001").etfRatioPercent!!, 1e-9)
        // 目标 ETF 的快照可能被直接持有 / 多只联接共用：必须返回副本，不能就地改
        assertEquals(10.0, etf.stocks.first().ratioPercent, 1e-9)
    }

    @Test
    fun `比例未取得时不缩放且路径留空供标注`() = runBlocking {
        val etf = snapshot("515080", listOf("600519" to 10.0))
        val own = snapshot("001", listOf("600519" to 2.0), etfCode = "515080")

        val resolution = LookthroughEtfResolver.resolve(linkedMapOf("fund_001" to own)) {
            Result.success(etf)
        }

        // 拿不到比例就按目标 ETF 100% 持仓估算，路径留 null 让计算层标注原因
        assertEquals(etf, resolution.snapshots.getValue("fund_001"))
        assertNull(resolution.paths.getValue("fund_001").etfRatioPercent)
        assertNull(resolution.paths.getValue("fund_001").fallbackReason)
    }

    @Test
    fun `目标ETF请求失败回落本基金并带原因`() = runBlocking {
        val own = snapshot("001", listOf("600519" to 3.0), etfCode = "515080", etfName = "中证500ETF")
        val resolution = LookthroughEtfResolver.resolve(linkedMapOf("fund_001" to own)) {
            Result.failure("HTTP 502")
        }

        assertEquals(own, resolution.snapshots["fund_001"])
        val path = resolution.paths.getValue("fund_001")
        assertTrue(path.isFallback)
        assertEquals("HTTP 502", path.fallbackReason)
        assertEquals("中证500ETF", path.etfName)
    }

    @Test
    fun `目标ETF返回空持仓也回落_避免假穿透`() = runBlocking {
        val own = snapshot("001", listOf("600519" to 3.0), etfCode = "515080", etfName = "中证500ETF")
        val emptyEtf = snapshot("515080", emptyList())
        val resolution = LookthroughEtfResolver.resolve(linkedMapOf("fund_001" to own)) {
            Result.success(emptyEtf)
        }

        assertEquals(own, resolution.snapshots["fund_001"])
        assertEquals(
            "目标 ETF 未披露股票持仓",
            resolution.paths.getValue("fund_001").fallbackReason
        )
    }

    @Test
    fun `本轮已抓到的目标ETF直接复用不回源`() = runBlocking {
        val etf = snapshot("515080", listOf("600519" to 10.0))
        val own = snapshot("001", listOf("600519" to 2.0), etfCode = "515080", etfName = "中证500ETF")
        var calls = 0

        val resolution = LookthroughEtfResolver.resolve(
            direct = linkedMapOf("fund_001" to own),
            known = mapOf("515080" to etf)
        ) {
            calls++
            Result.failure("不应回源")
        }

        assertEquals(0, calls)
        assertEquals(etf, resolution.snapshots["fund_001"])
    }

    @Test
    fun `ETFCODE 为空或无效时按非联接处理_不建回落路径`() = runBlocking {
        // 2026-12-19 线上事故：ETFCODE 为 null（被读成 "null"）也进了回落分支，
        // 82 只债基/混合被误标「目标 ETF 未取到」。非联接必须原样透传、零路径、零请求。
        val emptyCode = snapshot("001", listOf("600519" to 2.0))
        val literalNull = snapshot("002", listOf("600519" to 2.0), etfCode = "null")
        val garbage = snapshot("003", listOf("600519" to 2.0), etfCode = "N/A", etfName = "未知")
        var calls = 0

        val resolution = LookthroughEtfResolver.resolve(
            linkedMapOf(
                "fund_001" to emptyCode,
                "fund_002" to literalNull,
                "fund_003" to garbage
            )
        ) {
            calls++
            Result.success(snapshot("000000", listOf("600519" to 10.0)))
        }

        assertEquals(0, calls)
        assertTrue(resolution.paths.isEmpty())
        assertEquals(emptyCode, resolution.snapshots["fund_001"])
        assertEquals(literalNull, resolution.snapshots["fund_002"])
        assertEquals(garbage, resolution.snapshots["fund_003"])
    }

    @Test
    fun `目标ETF数量超过上限时不再新增请求`() = runBlocking {
        val direct = linkedMapOf<String, FundHoldingParser.Snapshot>()
        // 每只联接指向不同目标 ETF（600001..600033），共 33 只
        for (index in 1..(LookthroughEtfResolver.MAX_ETF_TARGETS + 1)) {
            val etfCode = (600000 + index).toString()
            direct["fund_$index"] = snapshot(
                "00$index", listOf("600519" to 1.0), etfCode = etfCode, etfName = "ETF$index"
            )
        }
        var calls = 0

        val resolution = LookthroughEtfResolver.resolve(direct) {
            calls++
            Result.success(snapshot("target", listOf("600519" to 10.0)))
        }

        assertEquals(LookthroughEtfResolver.MAX_ETF_TARGETS, calls)
        val lastKey = "fund_${LookthroughEtfResolver.MAX_ETF_TARGETS + 1}"
        assertTrue(resolution.paths.getValue(lastKey).isFallback)
        // 最后一只是「超出上限」，前面 32 只已换成目标 ETF 的持仓
        assertTrue(
            resolution.snapshots.getValue(lastKey).validStocks.any { it.ratioPercent == 1.0 }
        )
        assertTrue(
            resolution.snapshots.getValue("fund_1").validStocks.any { it.ratioPercent == 10.0 }
        )
    }
}
