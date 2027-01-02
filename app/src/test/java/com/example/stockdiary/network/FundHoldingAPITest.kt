package com.example.stockdiary.network

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.nio.file.Files

/**
 * 持仓取数链路的缓存 / 熔断回归（2026-12-18 审查 P0-2）。
 *
 * 旧实现把「任何异常」都算连续失败、且一开闸就进程级粘死——库里 3 只异常代码就能让
 * 整页永久不可用、刷新按钮也救不回。这里钉住四条新契约：
 * 1. 缓存命中不重复回源，`forceRefresh` 跳过缓存；
 * 2. 符号级失败**不**计数、不熔断；
 * 3. 源级失败 3 次开闸，冷却期内快速失败、冷却到期自动放行；
 * 4. 任一成功清零，手动刷新可重开。
 */
class FundHoldingAPITest {

    private var gateNow = 1_000_000L

    @Before
    fun setUp() {
        FundHoldingAPI.resetForTesting()
        // 默认「未取得持有比例 / 画像」：避免单测真的去问移动端接口（生产走真实网络）。
        FundHoldingAPI.allocationFetcher = { null }
        FundHoldingAPI.profileFetcher = { null }
        // 令牌桶已收紧到 1 次/秒：用假时钟推进，避免每个多报告期用例真的等 1 秒。
        gateNow = 1_000_000L
        FundArchiveTrafficGate.nowProvider = { gateNow }
        FundArchiveTrafficGate.sleeper = { ms -> gateNow += ms }
    }

    @After
    fun tearDown() {
        // 进程级单例状态：不还原会污染同批其它用例。
        FundHoldingAPI.resetForTesting()
    }

    private fun snapshot(code: String) = FundHoldingParser.Snapshot(
        fundCode = code,
        reportDate = "2026-06-30",
        stocks = listOf(
            FundHoldingParser.StockHolding(
                code = "600519",
                name = "贵州茅台",
                ratioPercent = 9.96,
                exchange = "1",
                indexCode = "",
                industry = "食品饮料"
            )
        ),
        bondCount = 0,
        fofCount = 0,
        fetchedAt = 1L
    )

    @Test
    fun `档案首候选超时后不再叠加第二个候选_整个档案阶段不超30秒墙钟`() = runBlocking {
        // 2027-01-02 真机：FundArchivesDatas 13:54:20.032 GET → 13:55:00.913 才报错（40.9s），
        // 因为是 jjcc 两个候选各跑一次 ~20s callTimeout 叠加。硬截止/超时后必须立刻停止后续候选。
        var archiveCalls = 0
        var mobileCalls = 0
        FundHoldingAPI.archiveFetcher = { _, _, _, _ ->
            archiveCalls++
            throw java.net.SocketTimeoutException("模拟首个候选超时")
        }
        FundHoldingAPI.mobileFetcher = {
            mobileCalls++
            throw FundHoldingParser.FundHoldingParseException(
                "模拟移动端也失败",
                FundHoldingParser.FailureKind.SOURCE
            )
        }

        val result = FundHoldingAPI.getHoldings("fund_007014", forceRefresh = true)

        assertTrue("档案与移动端都失败应返回错误", result.isError)
        assertEquals("首个候选超时后不得再试下一个候选（否则 20+20s 叠加）", 1, archiveCalls)
        assertEquals("移动端回落到一次", 1, mobileCalls)
    }

    @Test
    fun `缓存命中不重复回源且标记来自缓存`() = runBlocking {
        var calls = 0
        FundHoldingAPI.holdingSource = { code ->
            calls++
            snapshot(code)
        }

        val first = FundHoldingAPI.getHoldings("fund_110022")
        assertTrue(first.isSuccess)
        assertFalse(first.getOrNull()!!.isFromCache)

        val second = FundHoldingAPI.getHoldings("fund_110022")
        assertTrue(second.getOrNull()!!.isFromCache)
        assertEquals(1, calls)
    }

    @Test
    fun `forceRefresh跳过缓存并重新回源`() = runBlocking {
        var calls = 0
        FundHoldingAPI.holdingSource = { code ->
            calls++
            snapshot(code)
        }

        FundHoldingAPI.getHoldings("fund_110022")
        val refreshed = FundHoldingAPI.getHoldings("fund_110022", forceRefresh = true)

        assertFalse(refreshed.getOrNull()!!.isFromCache)
        assertEquals(2, calls)
    }

    @Test
    fun `符号级失败不喂熔断`() = runBlocking {
        FundHoldingAPI.holdingSource = {
            throw FundHoldingParser.FundHoldingParseException(
                "基金代码不存在",
                FundHoldingParser.FailureKind.SYMBOL
            )
        }

        repeat(3) { index ->
            assertTrue(FundHoldingAPI.getHoldings("fund_90000$index").isError)
        }
        assertEquals(0, FundHoldingAPI.failureCount())
        assertFalse(FundHoldingAPI.isDisabled())
    }

    @Test
    fun `源级失败三次开闸_冷却期内快速失败_冷却到期自动放行`() = runBlocking {
        var now = 1_000_000L
        FundHoldingAPI.nowProvider = { now }
        var calls = 0
        FundHoldingAPI.holdingSource = {
            calls++
            throw RuntimeException("HTTP 502")
        }

        repeat(3) { index ->
            assertTrue(FundHoldingAPI.getHoldings("fund_10000$index").isError)
        }
        assertEquals(3, FundHoldingAPI.failureCount())
        assertTrue(FundHoldingAPI.isDisabled())

        // 冷却期内（< 60s）不再发请求
        assertTrue(FundHoldingAPI.getHoldings("fund_200001").isError)
        assertEquals(3, calls)

        // 冷却到期后自动放行，成功即闭路
        now += 61_000L
        FundHoldingAPI.holdingSource = { code -> snapshot(code) }
        assertTrue(FundHoldingAPI.getHoldings("fund_200002").isSuccess)
        assertFalse(FundHoldingAPI.isDisabled())
        assertEquals(0, FundHoldingAPI.failureCount())

        // 冷却恢复必须**连计数一起清零**：否则单次新失败会立刻凑满阈值重新开闸。
        FundHoldingAPI.holdingSource = { throw RuntimeException("HTTP 502") }
        assertTrue(FundHoldingAPI.getHoldings("fund_200003").isError)
        assertEquals(1, FundHoldingAPI.failureCount())
        assertFalse(FundHoldingAPI.isDisabled())
    }

    @Test
    fun `手动刷新可重开熔断`() = runBlocking {
        FundHoldingAPI.holdingSource = { throw RuntimeException("HTTP 502") }
        repeat(3) { index ->
            FundHoldingAPI.getHoldings("fund_30000$index")
        }
        assertTrue(FundHoldingAPI.isDisabled())

        FundHoldingAPI.holdingSource = { code -> snapshot(code) }
        val recovered = FundHoldingAPI.getHoldings("fund_300009", forceRefresh = true)

        assertTrue(recovered.isSuccess)
        assertFalse(FundHoldingAPI.isDisabled())
        assertEquals(0, FundHoldingAPI.failureCount())
    }

    @Test
    fun `成功一次即清零连续失败计数`() = runBlocking {
        var shouldFail = true
        FundHoldingAPI.holdingSource = { code ->
            if (shouldFail) throw RuntimeException("HTTP 502") else snapshot(code)
        }

        FundHoldingAPI.getHoldings("fund_400001")
        assertEquals(1, FundHoldingAPI.failureCount())

        shouldFail = false
        FundHoldingAPI.getHoldings("fund_400002")
        assertEquals(0, FundHoldingAPI.failureCount())
        assertFalse(FundHoldingAPI.isDisabled())
    }

    @Test
    fun `空代码直接失败不回源`() = runBlocking {
        var calls = 0
        FundHoldingAPI.holdingSource = { code ->
            calls++
            snapshot(code)
        }

        assertTrue(FundHoldingAPI.getHoldings("   ").isError)
        assertEquals(0, calls)
    }

    // ---------------------------------------------------------------- 2026-12-19 数据源升级

    @Test
    fun `档案接口优先_全量快照记来源与覆盖率`() = runBlocking {
        // 固定时钟：档案候选期依日期切换（12 月 → 2026 半年报），不定住就变成「今天才绿」的用例。
        FundHoldingAPI.nowProvider = { at("2026-12-19T10:00:00+08:00") }
        FundHoldingAPI.archiveFetcher = { _, _, _, bond -> if (bond) EMPTY_BODY else ARCHIVE_BODY }
        FundHoldingAPI.mobileFetcher = { code ->
            snapshot(code).copy(etfCode = "510300", etfName = "沪深300ETF")
        }

        val snap = FundHoldingAPI.getHoldings("sh510300").getOrNull()!!

        assertEquals(FundHoldingParser.SOURCE_ARCHIVE_FULL, snap.source)
        assertTrue(snap.isFullHoldings)
        assertEquals(6.65, snap.coveragePercent, 0.001)
        assertEquals(2, snap.stocks.size)
        // 覆盖率 < 20% → 额外问一次移动端补 ETFCODE（联接基金的穿透判据），
        // 但股票行与来源仍取档案接口那份。
        assertEquals("510300", snap.etfCode)
        assertEquals(FundHoldingParser.SOURCE_ARCHIVE_FULL, snap.source)
        // 默认注入点是「未取得比例」：保持 0，由穿透层按不缩放处理并标注
        assertEquals(0.0, snap.etfRatioPercent, 1e-6)
    }

    @Test
    fun `联接基金补上持有目标ETF的比例`() = runBlocking {
        FundHoldingAPI.nowProvider = { at("2026-12-19T10:00:00+08:00") }
        FundHoldingAPI.archiveFetcher = { _, _, _, bond -> if (bond) EMPTY_BODY else ARCHIVE_BODY }
        FundHoldingAPI.mobileFetcher = { code ->
            snapshot(code).copy(etfCode = "510300", etfName = "沪深300ETF")
        }
        FundHoldingAPI.allocationFetcher = { 88.5 }

        val snap = FundHoldingAPI.getHoldings("sh510300").getOrNull()!!

        assertEquals("510300", snap.etfCode)
        assertEquals(88.5, snap.etfRatioPercent, 1e-6)
    }

    @Test
    fun `请求期没披露时不得把其它期的前十大记成全量`() = runBlocking {
        // 2026-12-19 的计划是「2026 半年报 + 2026 三季报」。这里模拟两期都还没披露，
        // 接口只回「别的期」的一块（真实响应里未披露期只回其它期的前十大）。
        FundHoldingAPI.nowProvider = { at("2026-12-19T10:00:00+08:00") }
        FundHoldingAPI.archiveFetcher = { _, _, _, bond ->
            if (bond) EMPTY_BODY else NON_MATCHING_PERIOD_BODY
        }
        var mobileCalls = 0
        FundHoldingAPI.mobileFetcher = { code ->
            mobileCalls++
            snapshot(code)
        }

        val snap = FundHoldingAPI.getHoldings("fund_110022").getOrNull()!!

        // 取不到请求期 → 回落移动端；绝不把 03-31 那块当前十大/全量锁到下一个披露期
        assertEquals(FundHoldingParser.SOURCE_MOBILE, snap.source)
        assertEquals(1, mobileCalls)
    }

    @Test
    fun `清空缓存期间的在途结果不写回内存与磁盘`() = runBlocking {
        val root = Files.createTempDirectory("lookthrough-clear").toFile()
        try {
            FundHoldingAPI.init(FundHoldingDiskStore(root))
            FundHoldingAPI.nowProvider = { at("2026-12-19T10:00:00+08:00") }
            val started = kotlinx.coroutines.CompletableDeferred<Unit>()
            val release = kotlinx.coroutines.CompletableDeferred<Unit>()
            var calls = 0
            FundHoldingAPI.holdingSource = { code ->
                calls++
                started.complete(Unit)
                release.await()
                snapshot(code).copy(
                    source = FundHoldingParser.SOURCE_ARCHIVE_FULL,
                    reportDate = "2026-06-30"
                )
            }

            val pending = async(Dispatchers.Default) {
                FundHoldingAPI.getHoldings("fund_110022")
            }
            kotlinx.coroutines.withTimeout(5_000) { started.await() }
            // 抓取在途时用户点了「清空缓存」
            FundHoldingAPI.clearCache()
            release.complete(Unit)

            assertTrue(pending.await().isSuccess)
            // 内存与磁盘都不该被这轮在途结果回填
            assertEquals(0, FundHoldingDiskStore(root).fileCount())

            // 下一次必须重新回源，而不是命中上一轮写回的快照
            FundHoldingAPI.getHoldings("fund_110022")
            assertEquals(2, calls)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `档案空表且移动端也无明细时标记档案无数据`() = runBlocking {
        // 2026-12-19 产品裁决：货币 / 纯债类两张表都空、移动端也没有股票明细时，
        // 按「无股票持仓」出快照（不能把移动端的空壳当「尚未披露」）。
        // 2026-12-21 补充：同时标成「档案无数据」，编排层从「已补 X/Y」里排除，
        // 不再把它算成补到了。
        FundHoldingAPI.archiveFetcher = { _, _, _, _ -> EMPTY_BODY }
        var mobileCalls = 0
        FundHoldingAPI.mobileFetcher = { code ->
            mobileCalls++
            snapshot(code).copy(reportDate = "STUB", stocks = emptyList())
        }

        val snap = FundHoldingAPI.getHoldings("fund_511990").getOrNull()!!

        // 移动端只问一次（2026-12-22）：同轮不再为补 ETFCODE 连发第二次请求
        // （令牌桶下两次相隔 1 秒，旧日志 159834 出现过 13:51:30.814 / 13:51:31.816）；
        // 拿不到 ETFCODE 的空档案快照按 24 小时重试，次日再自愈。
        assertEquals(1, mobileCalls)
        assertEquals(FundHoldingParser.SOURCE_ARCHIVE_FULL, snap.source)
        assertEquals("", snap.reportDate)
        assertTrue("空档案 + 移动端无明细 = 档案无数据", snap.isEmptyArchive)
        assertFalse(snap.archiveThrottled)
        // 空表不是源级失败：不喂熔断
        assertEquals(0, FundHoldingAPI.failureCount())
    }

    @Test
    fun `空档案但移动端有ETFCODE时只问一次移动端并带上目标ETF`() = runBlocking {
        FundHoldingAPI.archiveFetcher = { _, _, _, _ -> EMPTY_BODY }
        var mobileCalls = 0
        FundHoldingAPI.mobileFetcher = { code ->
            mobileCalls++
            snapshot(code).copy(
                reportDate = "",
                stocks = emptyList(),
                etfCode = "513180",
                etfName = "恒生科技ETF"
            )
        }

        val snap = FundHoldingAPI.getHoldings("fund_013402").getOrNull()!!

        // 已经有 ETFCODE，就不必再为同一份信息补一次请求。
        assertEquals(1, mobileCalls)
        assertEquals("513180", snap.etfCode)
        assertEquals("恒生科技ETF", snap.etfName)
        // 有目标 ETF 代码 = 还能二次穿透，不该按「彻底没数据」处理 TTL 短周期
        assertTrue(snap.isEmptyArchive)
    }

    @Test
    fun `档案空表但移动端有前十大时回落移动端_七类标的形态一致`() = runBlocking {
        // 12-21 真机 7 只：档案 jjcc / zqcc 都没回报告期，但 12-19 还能走移动端前十大。
        // 旧实现直接当「无股票持仓」交出去，界面既无明细也不标回落；现在必须回落移动端。
        val codes = listOf(
            "fund_013402", "sh501225", "sh501312", "sh508016",
            "sh508080", "sh508085", "sz164701"
        )
        FundHoldingAPI.archiveFetcher = { _, _, _, _ -> EMPTY_BODY }

        codes.forEach { code ->
            var mobileCalls = 0
            FundHoldingAPI.mobileFetcher = { requested ->
                mobileCalls++
                snapshot(requested).copy(reportDate = "2026-09-30")
            }

            val snap = FundHoldingAPI.getHoldings(code).getOrNull()!!

            assertEquals("$code 应回落移动端", 1, mobileCalls)
            assertEquals("$code 来源是移动端", FundHoldingParser.SOURCE_MOBILE, snap.source)
            assertEquals("$code 报告期来自移动端", "2026-09-30", snap.reportDate)
            assertTrue("$code 必须有明细", snap.hasHoldings)
            assertFalse("$code 不是「档案无数据」", snap.isEmptyArchive)
            assertFalse("$code 不是限流回落", snap.archiveThrottled)
            // 每只独立键：换下一只前清内存，避免 7 只互相干扰
            FundHoldingAPI.clearMemoryForTesting()
        }
        assertEquals(0, FundHoldingAPI.failureCount())
    }

    @Test
    fun `档案空表且移动端也无明细时七类标的形态都标无数据`() = runBlocking {
        val codes = listOf(
            "fund_013402", "sh501225", "sh501312", "sh508016",
            "sh508080", "sh508085", "sz164701"
        )
        FundHoldingAPI.archiveFetcher = { _, _, _, _ -> EMPTY_BODY }
        FundHoldingAPI.mobileFetcher = { code ->
            snapshot(code).copy(stocks = emptyList(), reportDate = "")
        }

        codes.forEach { code ->
            val snap = FundHoldingAPI.getHoldings(code).getOrNull()!!
            assertTrue("$code 应标「档案无数据」", snap.isEmptyArchive)
            assertFalse("$code 不应算作有持仓", snap.hasHoldings)
            FundHoldingAPI.clearMemoryForTesting()
        }
    }

    @Test
    fun `回源后游标落盘_重启仍读得到上次尝试时刻`() = runBlocking {
        // 断点续跑的落盘层：进程重启后编排层还能按「最久没尝试」接着补（2026-12-21）。
        val root = Files.createTempDirectory("lookthrough-attempt").toFile()
        try {
            FundHoldingAPI.init(FundHoldingDiskStore(root), FundHoldingAttemptLedger(root))
            // fetchedAt 取当下：用固定老时刻会让第二次调用又回源。
            // 用档案全量口径：移动端回落快照 2027-01-01 起不落盘，本用例要验证的是
            // 「重启后磁盘缓存命中 → 游标不推进」，需要一份会落盘的档案快照。
            FundHoldingAPI.holdingSource = { code ->
                snapshot(code).copy(
                    source = FundHoldingParser.SOURCE_ARCHIVE_FULL,
                    coveragePercent = 92.0,
                    fetchedAt = System.currentTimeMillis()
                )
            }
            FundHoldingAPI.getHoldings("fund_110022")

            val recorded = FundHoldingAPI.lastAttemptAt("fund_110022")
            assertTrue("回源后必须有尝试记录", recorded > 0L)

            // 模拟进程重启：内存清空，磁盘（快照 + 尝试表）保留
            FundHoldingAPI.clearMemoryForTesting()
            assertEquals(recorded, FundHoldingAPI.lastAttemptAt("fund_110022"))

            // 命中缓存不算「尝试」：游标不推进
            FundHoldingAPI.getHoldings("fund_110022")
            assertEquals(recorded, FundHoldingAPI.lastAttemptAt("fund_110022"))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `债券ETF股票表为空时改问债券持仓`() = runBlocking {
        FundHoldingAPI.archiveFetcher = { _, _, _, bond -> if (bond) BOND_BODY else EMPTY_BODY }
        var mobileCalls = 0
        FundHoldingAPI.mobileFetcher = { code ->
            mobileCalls++
            snapshot(code)
        }

        val snap = FundHoldingAPI.getHoldings("sh511010").getOrNull()!!

        assertEquals(FundHoldingParser.SOURCE_ARCHIVE_BOND, snap.source)
        assertEquals(2, snap.bondCount)
        assertEquals(48.38, snap.bondRatioPercent, 0.001)
        // 零股票行也要补一次 ETFCODE：不补的话 015299 这类联接会被误判成纯债。
        assertEquals(1, mobileCalls)
        assertEquals("", snap.etfCode)
    }

    @Test
    fun `债券早退分支补上ETFCODE与联接比例_不再掐断二次穿透`() = runBlocking {
        // 股票表完全空表（没回过报告期）→ 转 zqcc 拿到 1 条国债 3.03%。
        // 旧实现这里直接 return，ETFCODE / 联接比例全丢，计算层只能归成纯债。
        FundHoldingAPI.nowProvider = { at("2026-12-19T10:00:00+08:00") }
        FundHoldingAPI.archiveFetcher = { _, _, _, bond ->
            if (bond) LOW_RATIO_BOND_BODY else EMPTY_BODY
        }
        FundHoldingAPI.mobileFetcher = { code ->
            snapshot(code).copy(
                stocks = emptyList(),
                reportDate = "2026-09-30",
                etfCode = "513300",
                etfName = "纳斯达克ETF华夏"
            )
        }
        FundHoldingAPI.allocationFetcher = { 91.68 }

        val snap = FundHoldingAPI.getHoldings("fund_015299").getOrNull()!!

        assertEquals(FundHoldingParser.SOURCE_ARCHIVE_BOND, snap.source)
        assertEquals(1, snap.bondCount)
        assertEquals(3.03, snap.bondRatioPercent, 0.001)
        // 零股票行照样带着目标 ETF 与持有比例返回，LookthroughEtfResolver 才能走 VIA_ETF
        assertEquals("513300", snap.etfCode)
        assertEquals("纳斯达克ETF华夏", snap.etfName)
        assertEquals(91.68, snap.etfRatioPercent, 1e-6)
    }

    @Test
    fun `两张表都空时同样补上ETFCODE`() = runBlocking {
        FundHoldingAPI.nowProvider = { at("2026-12-19T10:00:00+08:00") }
        FundHoldingAPI.archiveFetcher = { _, _, _, _ -> EMPTY_BODY }
        FundHoldingAPI.mobileFetcher = { code ->
            snapshot(code).copy(stocks = emptyList(), etfCode = "520920", etfName = "恒生科技ETF")
        }
        FundHoldingAPI.allocationFetcher = { 92.0 }

        val snap = FundHoldingAPI.getHoldings("fund_012349").getOrNull()!!

        assertFalse(snap.hasHoldings)
        assertEquals("520920", snap.etfCode)
        assertEquals(92.0, snap.etfRatioPercent, 1e-6)
    }

    @Test
    fun `报告期块存在但全是0%行时仍回落移动端`() = runBlocking {
        // 不能用「periods 为空」断言「确认无股票敞口」：015299 的 jjcc 有报告期块，
        // 只是行全是 0.00% 被丢弃。必须回落移动端，让它有机会补 ETFCODE。
        FundHoldingAPI.nowProvider = { at("2026-12-19T10:00:00+08:00") }
        FundHoldingAPI.archiveFetcher = { _, _, _, bond ->
            if (bond) EMPTY_BODY else ZERO_RATIO_BODY
        }
        var mobileCalls = 0
        FundHoldingAPI.mobileFetcher = { code ->
            mobileCalls++
            snapshot(code).copy(
                stocks = emptyList(),
                reportDate = "2026-09-30",
                etfCode = "513300"
            )
        }

        val snap = FundHoldingAPI.getHoldings("fund_015299").getOrNull()!!

        assertEquals(1, mobileCalls)
        assertEquals(FundHoldingParser.SOURCE_MOBILE, snap.source)
        assertEquals("513300", snap.etfCode)
    }

    @Test
    fun `QDII基金中基金补上基金投资占比`() = runBlocking {
        // 501312 形态：jjcc / zqcc 全空、ETFCODE=null，季报基金投资 94.67%。
        FundHoldingAPI.nowProvider = { at("2026-12-19T10:00:00+08:00") }
        FundHoldingAPI.archiveFetcher = { _, _, _, _ -> EMPTY_BODY }
        FundHoldingAPI.mobileFetcher = { code ->
            snapshot(code).copy(stocks = emptyList(), etfCode = "", etfName = "")
        }
        FundHoldingAPI.profileFetcher = { FundNavParser.FundMeta("QDII-普通股票", "") }
        FundHoldingAPI.allocationFetcher = { 94.67 }

        val snap = FundHoldingAPI.getHoldings("fund_501312").getOrNull()!!

        assertEquals("QDII-普通股票", snap.fundType)
        assertEquals("", snap.indexCode)
        assertEquals(94.67, snap.fundInvestmentPercent, 1e-6)
    }

    @Test
    fun `持仓有效期按披露窗口而不是按天`() = runBlocking {
        var now = at("2026-12-19T10:00:00+08:00")
        FundHoldingAPI.nowProvider = { now }
        var calls = 0
        FundHoldingAPI.holdingSource = { code ->
            calls++
            snapshot(code).copy(
                source = FundHoldingParser.SOURCE_ARCHIVE_FULL,
                reportDate = "2026-06-30",
                // 真的全量快照覆盖率是 90%+：夹具若留 0.0，会被 2026-12-22 的
                // 「低覆盖且没有 ETFCODE → 24 小时短 TTL」抢走，本用例就测不到披露窗口了。
                coveragePercent = 92.0
            )
        }

        FundHoldingAPI.getHoldings("fund_110022")
        assertEquals(1, calls)

        // 三周后仍命中：30 天上限内（下一份年报披露截止日 2027-04-30 更晚）
        now = at("2027-01-10T10:00:00+08:00")
        assertTrue(FundHoldingAPI.getHoldings("fund_110022").getOrNull()!!.isFromCache)
        assertEquals(1, calls)

        // 30 天上限过后失效，必须回源
        now = at("2027-04-01T10:00:00+08:00")
        assertFalse(FundHoldingAPI.getHoldings("fund_110022").getOrNull()!!.isFromCache)
        assertEquals(2, calls)
    }

    @Test
    fun `磁盘缓存让进程重启后不回源`() = runBlocking {
        val root = Files.createTempDirectory("lookthrough-api").toFile()
        try {
            var now = at("2026-12-19T10:00:00+08:00")
            FundHoldingAPI.nowProvider = { now }
            FundHoldingAPI.init(FundHoldingDiskStore(root))
            var calls = 0
            FundHoldingAPI.holdingSource = { code ->
                calls++
                snapshot(code).copy(
                    source = FundHoldingParser.SOURCE_ARCHIVE_FULL,
                    reportDate = "2026-06-30",
                    // 同上：全量快照的真实覆盖率是 90%+，别让它落进 24 小时短 TTL。
                    coveragePercent = 92.0,
                    // 快照自己的 fetchedAt 也要是真实抓取时刻：磁盘读回按它判新鲜度。
                    fetchedAt = now
                )
            }

            FundHoldingAPI.getHoldings("fund_110022")
            assertEquals(1, calls)

            // 模拟进程重启：内存清空、磁盘保留
            FundHoldingAPI.clearMemoryForTesting()
            FundHoldingAPI.init(FundHoldingDiskStore(root))
            now = at("2026-12-20T10:00:00+08:00")

            val again = FundHoldingAPI.getHoldings("fund_110022")

            assertTrue(again.isSuccess)
            assertTrue(again.getOrNull()!!.isFromCache)
            assertEquals(1, calls)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `同一代码并发请求只回源一次`() = runBlocking {
        var calls = 0
        FundHoldingAPI.holdingSource = { code ->
            calls++
            delay(50)
            snapshot(code)
        }

        val results = (1..8).map {
            async(Dispatchers.Default) { FundHoldingAPI.getHoldings("fund_110022") }
        }.awaitAll()

        assertEquals(1, calls)
        assertTrue(results.all { it.isSuccess })
    }

    @Test
    fun `在途领头取消不把取消异常当失败交给等待者`() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var calls = 0
        FundHoldingAPI.holdingSource = { code ->
            calls++
            if (calls == 1) {
                started.complete(Unit)
                release.await()
            }
            snapshot(code)
        }

        val leader = launch(Dispatchers.Default) {
            FundHoldingAPI.getHoldings("fund_110022")
        }
        withTimeout(5_000) { started.await() }
        val waiter = async(Dispatchers.Default) {
            FundHoldingAPI.getHoldings("fund_110022")
        }
        // 给等待者一点时间挂到同一个 in-flight 上（与既有并发去重用例同口径）。
        delay(100)
        leader.cancel()
        leader.join()

        val result = withTimeout(5_000) { waiter.await() }
        assertTrue("等待者不得收到取消失败，应自己重试成功", result.isSuccess)
        assertEquals("领头取消后等待者自己回源一次", 2, calls)
    }

    @Test
    fun `forceRefresh不与普通在途请求合并`() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var calls = 0
        FundHoldingAPI.holdingSource = { code ->
            calls++
            if (calls == 1) {
                started.complete(Unit)
                release.await()
            }
            snapshot(code)
        }

        val normal = async(Dispatchers.Default) {
            FundHoldingAPI.getHoldings("fund_110022")
        }
        withTimeout(5_000) { started.await() }
        val forced = withTimeout(5_000) {
            async(Dispatchers.Default) {
                FundHoldingAPI.getHoldings("fund_110022", forceRefresh = true)
            }.await()
        }

        assertTrue("强刷应自己回源成功，不等普通在途请求", forced.isSuccess)
        assertEquals(2, calls)

        release.complete(Unit)
        assertTrue(withTimeout(5_000) { normal.await() }.isSuccess)
    }

    private fun at(iso: String): Long =
        java.time.ZonedDateTime.parse(iso).toInstant().toEpochMilli()

    @Test
    fun `档案候选报告期随披露节奏切换`() {
        fun planAt(iso: String) = FundHoldingAPI.archivePlan(
            java.time.ZonedDateTime.parse(iso).toInstant().toEpochMilli()
        )

        // 12 月：本年半年报（6 月）是最新全量；季报兜底取本年 9 月
        val december = planAt("2026-12-19T10:00:00+08:00")
        assertEquals(2026, december[0].year)
        assertEquals(6, december[0].month)
        assertEquals(FundHoldingParser.SOURCE_ARCHIVE_FULL, december[0].source)
        assertEquals(9, december[1].month)
        assertEquals(FundHoldingParser.SOURCE_ARCHIVE_QUARTER, december[1].source)

        // 4 月：上年年报（12 月）才是最新全量
        val april = planAt("2027-04-10T10:00:00+08:00")
        assertEquals(2026, april[0].year)
        assertEquals(12, april[0].month)

        // 2 月：上年半年报（6 月）是最近的全量（年报 4 月底才截止）
        val february = planAt("2027-02-01T10:00:00+08:00")
        assertEquals(2026, february[0].year)
        assertEquals(6, february[0].month)

        // 3 月：仍是上年半年报（6 月）；年报 4/30 才截止，不能提前当成已披露全量
        val march = planAt("2027-03-15T10:00:00+08:00")
        assertEquals(2026, march[0].year)
        assertEquals(6, march[0].month)
        assertEquals(FundHoldingParser.SOURCE_ARCHIVE_FULL, march[0].source)
        assertEquals(2026, march[1].year)
        assertEquals(9, march[1].month)
    }

    @Test
    fun `零股票行补全时比例只请求一次_外层不重复调用`() = runBlocking {
        FundHoldingAPI.archiveFetcher = { _, _, _, bond ->
            if (bond) LOW_RATIO_BOND_BODY else EMPTY_BODY
        }
        FundHoldingAPI.mobileFetcher = { code ->
            snapshot(code).copy(stocks = emptyList(), etfCode = "513300", etfName = "纳斯达克ETF华夏")
        }
        var allocationCalls = 0
        FundHoldingAPI.allocationFetcher = {
            allocationCalls++
            null
        }

        FundHoldingAPI.getHoldings("fund_015299").getOrNull()!!

        assertEquals("withFeederInfo 已调过 withFeederRatio，外层不得再调一次", 1, allocationCalls)
    }

    @Test
    fun `限流回落窗口不补比例请求`() = runBlocking {
        FundHoldingAPI.archiveFetcher = { _, _, _, _ ->
            throw FundArchiveTrafficGate.ThrottledException("档案源 HTTP 514")
        }
        FundHoldingAPI.mobileFetcher = { code ->
            snapshot(code).copy(etfCode = "510300", etfName = "沪深300ETF")
        }
        var allocationCalls = 0
        FundHoldingAPI.allocationFetcher = {
            allocationCalls++
            88.5
        }

        val snap = FundHoldingAPI.getHoldings("sh510300").getOrNull()!!

        assertTrue(snap.archiveThrottled)
        assertEquals("514 窗口内不再补持有比例", 0, allocationCalls)
        assertEquals(0.0, snap.etfRatioPercent, 1e-6)
    }

    @Test
    fun `档案514立即短路移动端并标记限流回落`() = runBlocking {
        var archiveCalls = 0
        FundHoldingAPI.archiveFetcher = { _, _, _, _ ->
            archiveCalls++
            throw FundArchiveTrafficGate.ThrottledException("档案源 HTTP 514")
        }
        FundHoldingAPI.mobileFetcher = { code -> snapshot(code) }

        val first = FundHoldingAPI.getHoldings("sh510300")

        assertTrue(first.isSuccess)
        val snap = first.getOrNull()!!
        assertEquals(FundHoldingParser.SOURCE_MOBILE, snap.source)
        assertTrue(snap.archiveThrottled)
        // 514 后当轮立即停手：只打了第一个报告期候选，没有继续问季报/债券
        assertEquals(1, archiveCalls)
        assertEquals(1, FundArchiveTrafficGate.throttleCount())

        // 同轮后续基金：档案整段跳过、直接移动端；回落成功**不**清零 514 计数
        val second = FundHoldingAPI.getHoldings("fund_110022")

        assertTrue(second.isSuccess)
        assertEquals(1, archiveCalls)
        assertTrue(second.getOrNull()!!.archiveThrottled)
        assertEquals(1, FundArchiveTrafficGate.throttleCount())
    }

    @Test
    fun `本期未披露但接口有别的期时仍回落移动端_且不标记限流`() = runBlocking {
        // 不能把「新基金还没到披露日」当成「无股票持仓」：接口只要回了任一报告期
        // （哪怕与请求期不匹配），就必须回落移动端，而不是冒充空表。
        FundHoldingAPI.nowProvider = { at("2026-12-19T10:00:00+08:00") }
        FundHoldingAPI.archiveFetcher = { _, _, _, bond ->
            if (bond) EMPTY_BODY else NON_MATCHING_PERIOD_BODY
        }
        FundHoldingAPI.mobileFetcher = { code -> snapshot(code).copy(reportDate = "2026-09-30") }

        val snap = FundHoldingAPI.getHoldings("fund_511990").getOrNull()!!

        assertEquals(FundHoldingParser.SOURCE_MOBILE, snap.source)
        assertEquals("2026-09-30", snap.reportDate)
        assertFalse(snap.archiveThrottled)
        assertEquals(0, FundArchiveTrafficGate.throttleCount())
    }

    @Test
    fun `股票档案回过报告期但未匹配请求期时债券表不抢答_仍回落移动端`() = runBlocking {
        FundHoldingAPI.nowProvider = { at("2026-12-19T10:00:00+08:00") }
        var bondCalls = 0
        FundHoldingAPI.archiveFetcher = { _, _, _, bond ->
            if (bond) {
                bondCalls++
                BOND_BODY
            } else {
                NON_MATCHING_PERIOD_BODY
            }
        }
        var mobileCalls = 0
        FundHoldingAPI.mobileFetcher = { code ->
            mobileCalls++
            snapshot(code).copy(reportDate = "2026-09-30")
        }

        val snap = FundHoldingAPI.getHoldings("fund_110022").getOrNull()!!

        assertEquals("债券表不得抢答", 0, bondCalls)
        assertEquals(1, mobileCalls)
        assertEquals(FundHoldingParser.SOURCE_MOBILE, snap.source)
        assertEquals("2026-09-30", snap.reportDate)
    }

    @Test
    fun `货币基金零股票行但债券占比高时仍补画像`() = runBlocking {
        FundHoldingAPI.archiveFetcher = { _, _, _, bond -> if (bond) BOND_BODY else EMPTY_BODY }
        FundHoldingAPI.mobileFetcher = { code ->
            snapshot(code).copy(stocks = emptyList(), reportDate = "", etfCode = "")
        }
        var profileCalls = 0
        FundHoldingAPI.profileFetcher = {
            profileCalls++
            FundNavParser.FundMeta("货币型-普通货币", "", "005")
        }

        val snap = FundHoldingAPI.getHoldings("fund_004972").getOrNull()!!

        assertEquals(1, profileCalls)
        assertEquals("货币型-普通货币", snap.fundType)
        assertEquals("005", snap.fundTypeCode)
        assertEquals(FundHoldingParser.SOURCE_ARCHIVE_BOND, snap.source)
    }

    @Test
    fun `手动刷新前解除档案限流遮挡与负缓存_进程累计保留`() = runBlocking {
        FundArchiveTrafficGate.markThrottled("fund_110022")
        assertFalse(FundArchiveTrafficGate.canUseArchive("fund_110022"))
        assertFalse(FundArchiveTrafficGate.canUseArchive("fund_110022")) // 负缓存命中
        assertEquals(1, FundArchiveTrafficGate.throttleCount())

        FundHoldingAPI.onManualRefresh()

        // 遮挡与负缓存都解除：手动刷新不会再被上一轮的 514 挡住（否则就是死键）
        assertTrue(FundArchiveTrafficGate.canUseArchive("fund_110022"))
        // 进程累计是复盘用的历史，不清零
        assertEquals(1, FundArchiveTrafficGate.throttleCount())
        assertEquals(0, FundArchiveTrafficGate.roundThrottleCount())
    }

    @Test
    fun `只读缓存命中不改变回源次数`() = runBlocking {
        var calls = 0
        FundHoldingAPI.holdingSource = { code ->
            calls++
            snapshot(code)
        }

        FundHoldingAPI.getHoldings("fund_110022")
        val cached = FundHoldingAPI.getHoldings("fund_110022", cacheOnly = true)

        assertTrue(cached.isSuccess)
        assertTrue(cached.getOrNull()!!.isFromCache)
        assertEquals(1, calls)

        // 缓存里没有的代码：只读模式必须直接失败，绝不偷偷回源
        assertTrue(FundHoldingAPI.getHoldings("fund_110033", cacheOnly = true).isError)
        assertEquals(1, calls)
    }

    @Test
    fun `撞514时止于短TTL的限流回落快照`() = runBlocking {
        FundHoldingAPI.archiveFetcher = { _, _, _, _ ->
            throw FundArchiveTrafficGate.ThrottledException("档案源 HTTP 514")
        }
        FundHoldingAPI.mobileFetcher = { code -> snapshot(code) }

        val snap = FundHoldingAPI.getHoldings("sh510300").getOrNull()!!

        assertTrue(snap.archiveThrottled)
        assertEquals(FundHoldingParser.SOURCE_MOBILE, snap.source)
        val fetchedAt = snap.fetchedAt
        assertTrue(
            FundHoldingTtlPolicy.isFresh(
                snap, fetchedAt, fetchedAt + FundHoldingTtlPolicy.THROTTLED_TTL_MS - 1
            )
        )
        assertFalse(
            "限流回落只能活 3 小时，不得被写成长周期快照",
            FundHoldingTtlPolicy.isFresh(
                snap, fetchedAt, fetchedAt + FundHoldingTtlPolicy.THROTTLED_TTL_MS
            )
        )
    }

    @Test
    fun `限流回落快照不落盘_重启后重新回源`() = runBlocking {
        val root = Files.createTempDirectory("lookthrough-throttled").toFile()
        try {
            FundHoldingAPI.init(FundHoldingDiskStore(root))
            FundHoldingAPI.archiveFetcher = { _, _, _, _ ->
                throw FundArchiveTrafficGate.ThrottledException("档案源 HTTP 514")
            }
            var mobileCalls = 0
            FundHoldingAPI.mobileFetcher = { code ->
                mobileCalls++
                snapshot(code)
            }

            val first = FundHoldingAPI.getHoldings("sh510300").getOrNull()!!
            assertTrue(first.archiveThrottled)
            assertEquals(1, mobileCalls)
            // 临时产物不落盘：否则重启会把它当成 6 小时有效的前十大快照
            assertEquals(0, FundHoldingDiskStore(root).fileCount())

            // 模拟进程重启：内存清空、磁盘保留（这里磁盘本来就没有）
            FundHoldingAPI.clearMemoryForTesting()
            FundHoldingAPI.init(FundHoldingDiskStore(root))

            val again = FundHoldingAPI.getHoldings("sh510300").getOrNull()!!
            assertTrue(again.archiveThrottled)
            assertEquals(2, mobileCalls)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `空档案回落移动端只发一次请求_24小时内不回源_到期后重试一次`() = runBlocking {
        var now = at("2026-12-22T13:51:30+08:00")
        FundHoldingAPI.nowProvider = { now }
        FundHoldingAPI.archiveFetcher = { _, _, _, _ -> EMPTY_BODY }
        var mobileCalls = 0
        FundHoldingAPI.mobileFetcher = { code ->
            mobileCalls++
            snapshot(code).copy(
                stocks = emptyList(),
                reportDate = "",
                etfCode = "",
                etfName = "",
                fetchedAt = now
            )
        }

        val first = FundHoldingAPI.getHoldings("fund_159834").getOrNull()!!
        assertTrue(first.isEmptyArchive)
        assertTrue(first.etfCode.isBlank())
        // 同轮不得为补 ETFCODE 再发第二次移动端请求（旧日志 13:51:30.814 与 13:51:31.816）
        assertEquals(1, mobileCalls)
        assertEquals(
            FundHoldingTtlPolicy.INCOMPLETE_TTL_MS,
            FundHoldingTtlPolicy.validUntil(first, now) - now
        )

        // 23 小时后仍命中缓存，不再打移动端
        now += 23 * 60 * 60 * 1000L
        val cached = FundHoldingAPI.getHoldings("fund_159834").getOrNull()!!
        assertTrue(cached.isFromCache)
        assertEquals(1, mobileCalls)

        // 满 24 小时才重试一次
        now += 60 * 60 * 1000L
        val retried = FundHoldingAPI.getHoldings("fund_159834").getOrNull()!!
        assertFalse(retried.isFromCache)
        assertEquals(2, mobileCalls)
    }

    @Test
    fun `缺ETFCODE的低覆盖快照按24小时重试`() = runBlocking {
        var now = at("2026-12-22T13:51:30+08:00")
        FundHoldingAPI.nowProvider = { now }
        FundHoldingAPI.archiveFetcher = { _, _, _, bond -> if (bond) EMPTY_BODY else ARCHIVE_BODY }
        var mobileCalls = 0
        FundHoldingAPI.mobileFetcher = { code ->
            mobileCalls++
            // 移动端这次也没给 ETFCODE（fund_007467 形态）
            snapshot(code).copy(stocks = emptyList(), reportDate = "2026-06-30", etfCode = "")
        }

        val first = FundHoldingAPI.getHoldings("fund_007467").getOrNull()!!
        assertEquals(FundHoldingParser.SOURCE_ARCHIVE_FULL, first.source)
        assertTrue(first.etfCode.isBlank())
        assertEquals(1, mobileCalls)
        assertEquals(
            FundHoldingTtlPolicy.INCOMPLETE_TTL_MS,
            FundHoldingTtlPolicy.validUntil(first, now) - now
        )

        now += 23 * 60 * 60 * 1000L
        assertTrue(FundHoldingAPI.getHoldings("fund_007467").getOrNull()!!.isFromCache)
        assertEquals(1, mobileCalls)

        now += 60 * 60 * 1000L
        assertFalse(FundHoldingAPI.getHoldings("fund_007467").getOrNull()!!.isFromCache)
        assertEquals(2, mobileCalls)
    }

    @Test
    fun `磁盘缓存读回后20天内命中_超过30天回源`() = runBlocking {
        val root = Files.createTempDirectory("lookthrough-api-disk-ttl").toFile()
        try {
            var now = at("2026-12-22T15:46:29+08:00")
            FundHoldingAPI.nowProvider = { now }
            FundHoldingAPI.init(FundHoldingDiskStore(root))
            var calls = 0
            FundHoldingAPI.holdingSource = { code ->
                calls++
                snapshot(code).copy(
                    source = FundHoldingParser.SOURCE_ARCHIVE_FULL,
                    reportDate = "2026-06-30",
                    coveragePercent = 92.0,
                    fetchedAt = now
                )
            }

            FundHoldingAPI.getHoldings("fund_005178")
            assertEquals(1, calls)

            // 模拟进程重启：内存清空、磁盘保留
            FundHoldingAPI.clearMemoryForTesting()
            FundHoldingAPI.init(FundHoldingDiskStore(root))

            // 20 天后从磁盘读回仍命中，不回源
            now = at("2027-01-11T15:46:29+08:00")
            assertTrue(FundHoldingAPI.getHoldings("fund_005178").getOrNull()!!.isFromCache)
            assertEquals(1, calls)

            // 超过 30 天必须回源
            now = at("2027-01-22T15:46:29+08:00")
            assertFalse(FundHoldingAPI.getHoldings("fund_005178").getOrNull()!!.isFromCache)
            assertEquals(2, calls)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `移动端回落快照不落盘_重启后重新回源`() = runBlocking {
        // 2027-01-01 真机：东财配额限流时移动端持仓对任意 FCODE 回同一份假前十大，
        // 4 只基金被写入并落盘。移动端回落快照统一只留内存，不写磁盘。
        val root = Files.createTempDirectory("lookthrough-mobile-nopersist").toFile()
        try {
            FundHoldingAPI.init(FundHoldingDiskStore(root))
            FundHoldingAPI.nowProvider = { at("2027-01-01T21:00:00+08:00") }
            FundHoldingAPI.archiveFetcher = { _, _, _, bond -> if (bond) EMPTY_BODY else EMPTY_BODY }
            var mobileCalls = 0
            FundHoldingAPI.mobileFetcher = { code ->
                mobileCalls++
                snapshot(code).copy(reportDate = "2026-09-30", coveragePercent = 73.9)
            }

            val first = FundHoldingAPI.getHoldings("sh508080").getOrNull()!!
            assertEquals(FundHoldingParser.SOURCE_MOBILE, first.source)
            assertEquals(1, mobileCalls)
            assertEquals(
                "移动端回落快照不得写盘",
                0,
                FundHoldingDiskStore(root).fileCount()
            )

            // 模拟进程重启：内存清空、磁盘保留（本来就没有）
            FundHoldingAPI.clearMemoryForTesting()
            FundHoldingAPI.init(FundHoldingDiskStore(root))
            val again = FundHoldingAPI.getHoldings("sh508080").getOrNull()!!
            assertEquals(FundHoldingParser.SOURCE_MOBILE, again.source)
            assertEquals(2, mobileCalls)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `旧版本落盘的移动端快照读回时被跳过_不把假持仓带进新进程`() = runBlocking {
        val root = Files.createTempDirectory("lookthrough-mobile-legacy").toFile()
        try {
            // 旧版本写盘的「限流固定包」：source=mobile、报告期看似合法、coverage 73.9%
            FundHoldingDiskStore(root).save(
                "sh508080",
                snapshot("sh508080").copy(
                    reportDate = "2026-09-30",
                    coveragePercent = 73.9,
                    source = FundHoldingParser.SOURCE_MOBILE,
                    fetchedAt = at("2026-12-31T22:57:00+08:00")
                )
            )
            assertEquals(1, FundHoldingDiskStore(root).fileCount())
            FundHoldingAPI.init(FundHoldingDiskStore(root))
            FundHoldingAPI.nowProvider = { at("2027-01-01T21:00:00+08:00") }
            var calls = 0
            FundHoldingAPI.holdingSource = { code ->
                calls++
                snapshot(code).copy(
                    source = FundHoldingParser.SOURCE_ARCHIVE_FULL,
                    reportDate = "2026-06-30",
                    coveragePercent = 92.0
                )
            }

            val snap = FundHoldingAPI.getHoldings("sh508080").getOrNull()!!
            assertFalse("旧的移动端落盘快照不得被当缓存读回", snap.isFromCache)
            assertEquals(FundHoldingParser.SOURCE_ARCHIVE_FULL, snap.source)
            assertEquals(1, calls)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `限流静默窗内移动端闸门短路不计熔断`() = runBlocking {
        // 2027-01-02 真机：静默窗里每只无档案明细的基金回落移动端都被闸门短路，
        // 3 连败就把整条持仓源熔断 60s（003545 显示「冷却中」），连档案可用的基金也被挡。
        // 档案阶段失败后走移动端回落 → 被串号静默窗闸门短路（gateShortCircuited）
        FundHoldingAPI.archiveFetcher = { _, _, _, _ ->
            throw java.net.SocketTimeoutException("模拟档案超时")
        }
        FundMobileGuard.resetForTesting()
        FundMobileGuard.markIdentityMismatch(
            "fund_nav", "016718", "161226", now = System.currentTimeMillis()
        )
        try {
            repeat(5) { index ->
                val r = FundHoldingAPI.getHoldings("fund_40000$index", forceRefresh = true)
                assertTrue("静默窗内应失败", r.isError)
            }
            assertEquals("闸门短路不得累计连续失败", 0, FundHoldingAPI.failureCount())
            assertFalse("闸门短路不得开熔断", FundHoldingAPI.isDisabled())
        } finally {
            FundMobileGuard.resetForTesting()
        }
    }

    @Test
    fun `移动端host熔断期闸门短路不计熔断`() = runBlocking {
        // 与 fetchFromMobile 的 HostTrafficGate.isBlocked 短路点对应：fundmobapi 同域
        // host 级熔断期内，移动端回落入口直接抛 gateShortCircuited=true 的 SOURCE 异常，
        // 这类「闸门自己拦的」失败不得喂整源熔断（否则熔断里再熔断，档案可用的基金也被挡）。
        FundHoldingAPI.archiveFetcher = { _, _, _, _ ->
            throw java.net.SocketTimeoutException("模拟档案超时")
        }
        // 用 setUp 注入的假时钟把 fundmobapi 置为熔断态（45 分钟窗口内）
        HostTrafficGate.markThrottled(
            HostTrafficGate.HOST_FUND_MOBILE, "mobile:fund_400000", 514
        )
        assertTrue(
            "前置：fundmobapi 应处于熔断态",
            HostTrafficGate.isBlocked(HostTrafficGate.HOST_FUND_MOBILE)
        )
        try {
            repeat(5) { index ->
                val r = FundHoldingAPI.getHoldings("fund_40000$index", forceRefresh = true)
                assertTrue("host 熔断短路应失败", r.isError)
            }
            assertEquals("闸门短路不得累计连续失败", 0, FundHoldingAPI.failureCount())
            assertFalse("闸门短路不得开熔断", FundHoldingAPI.isDisabled())
        } finally {
            HostTrafficGate.resetForTesting()
        }
    }

    @Test
    fun `排队期间同域撞限流acquire抛Throttled短路不计熔断`() = runBlocking {
        // 与 fetchFromMobile 的 acquire→ThrottledException 短路点对应：进入移动端回落时
        // host 尚未熔断（isBlocked=false），排队等令牌期间同域其他请求撞上 514 →
        // acquire 复查发现熔断抛 ThrottledException → 转成 gateShortCircuited=true 的
        // SOURCE 异常，同样不得喂整源熔断。
        FundHoldingAPI.archiveFetcher = { _, _, _, _ ->
            throw java.net.SocketTimeoutException("模拟档案超时")
        }
        // 先抽干 fundmobapi 令牌桶（burst 4），让移动端 acquire 真的进入等待
        repeat(4) { HostTrafficGate.acquire(HostTrafficGate.HOST_FUND_MOBILE) }
        var armed = false
        FundArchiveTrafficGate.sleeper = { ms ->
            if (!armed) {
                armed = true
                // 模拟「排队等令牌期间，同域别的请求撞上 514」：等待中被标限流，
                // acquire 下一轮复查发现熔断，抛 ThrottledException。
                HostTrafficGate.markThrottled(
                    HostTrafficGate.HOST_FUND_MOBILE, "mobile:fund_400000", 514
                )
            }
            gateNow += ms
        }
        try {
            repeat(5) { index ->
                val r = FundHoldingAPI.getHoldings("fund_40000$index", forceRefresh = true)
                assertTrue("排队撞限流短路应失败", r.isError)
            }
            assertTrue(
                "前置：等待期间应已被标熔断",
                HostTrafficGate.isBlocked(HostTrafficGate.HOST_FUND_MOBILE)
            )
            assertEquals("闸门短路不得累计连续失败", 0, FundHoldingAPI.failureCount())
            assertFalse("闸门短路不得开熔断", FundHoldingAPI.isDisabled())
        } finally {
            HostTrafficGate.resetForTesting()
        }
    }

    @Test
    fun `档案空表且移动端静默窗短路_降级缓存并保留基金投资占比`() = runBlocking {
        // 2027-01-02 真机 501312 / 501225 / 013402：档案 jjcc/zqcc 都是空 content，
        // 移动端在 161226 串号静默窗里被闸门短路。旧实现失败不缓存 → 每次进页面重抓；
        // 现在应落成「空档案快照 + 基金投资占比（资产配置接口不跟静默窗）」并命中缓存。
        FundMobileGuard.resetForTesting()
        FundMobileGuard.markIdentityMismatch(
            "fund_nav", "016718", "161226", now = System.currentTimeMillis()
        )
        try {
            var archiveCalls = 0
            var mobileCalls = 0
            FundHoldingAPI.archiveFetcher = { _, _, _, _ ->
                archiveCalls++
                EMPTY_ARCHIVE_BODY
            }
            FundHoldingAPI.mobileFetcher = {
                mobileCalls++
                throw FundHoldingParser.FundHoldingParseException(
                    "161226 静默窗短路",
                    FundHoldingParser.FailureKind.SOURCE,
                    gateShortCircuited = true
                )
            }
            FundHoldingAPI.allocationFetcher = { 94.67 }
            FundHoldingAPI.profileFetcher = { null }
            val now = System.currentTimeMillis()
            FundHoldingAPI.nowProvider = { now }

            val result = FundHoldingAPI.getHoldings("sh501312")

            assertTrue("静默窗下空档案基金不得再判失败", result.isSuccess)
            val snap = result.getOrNull()!!
            assertFalse(snap.isFromCache)
            assertTrue(snap.isEmptyArchive)
            assertEquals(94.67, snap.fundInvestmentPercent, 1e-6)
            assertFalse("QDII-FOF 空快照应按完整形态缓存", snap.archiveThrottled)
            assertEquals("档案两期 jjcc + 一期 zqcc", 3, archiveCalls)
            assertEquals("空表分支问过一次移动端", 1, mobileCalls)

            val hit = FundHoldingAPI.getHoldings("sh501312", cacheOnly = true)
            assertTrue("第二次进入必须直接命中缓存", hit.isSuccess)
            assertTrue(hit.getOrNull()!!.isFromCache)
            assertEquals("命中缓存不得再回源档案", 3, archiveCalls)
            assertEquals("命中缓存不得再请求移动端", 1, mobileCalls)
            assertEquals(
                "QDII-FOF 空档案快照按 30 天缓存，不能每天重抓",
                FundHoldingTtlPolicy.MAX_ARCHIVE_TTL_MS,
                FundHoldingTtlPolicy.validUntil(snap, snap.fetchedAt) - snap.fetchedAt
            )
        } finally {
            FundMobileGuard.resetForTesting()
        }
    }

    @Test
    fun `档案限流且移动端静默窗短路_降级为可缓存QDII快照不每次重抓`() = runBlocking {
        // 档案撞 514（或闸门已关）+ 移动端静默窗：旧实现整只抛失败、不入缓存，
        // 每次进穿透页都重打同一批。现在应拿到资产配置占比并缓存为 QDII-FOF。
        FundMobileGuard.resetForTesting()
        FundMobileGuard.markIdentityMismatch(
            "fund_nav", "016718", "161226", now = System.currentTimeMillis()
        )
        try {
            var archiveCalls = 0
            FundHoldingAPI.archiveFetcher = { _, _, _, _ ->
                archiveCalls++
                throw FundArchiveTrafficGate.ThrottledException("模拟 HTTP 514")
            }
            FundHoldingAPI.mobileFetcher = {
                throw FundHoldingParser.FundHoldingParseException(
                    "161226 静默窗短路",
                    FundHoldingParser.FailureKind.SOURCE,
                    gateShortCircuited = true
                )
            }
            FundHoldingAPI.allocationFetcher = { 93.72 }
            FundHoldingAPI.profileFetcher = { null }
            val now = System.currentTimeMillis()
            FundHoldingAPI.nowProvider = { now }

            val result = FundHoldingAPI.getHoldings("sh501225")

            assertTrue("档案 514 + 静默窗应降级成功而不是整只失败", result.isSuccess)
            val snap = result.getOrNull()!!
            assertTrue(snap.isEmptyArchive)
            assertEquals(93.72, snap.fundInvestmentPercent, 1e-6)
            assertFalse("拿到 QDII 占比后按完整形态缓存", snap.archiveThrottled)

            val hit = FundHoldingAPI.getHoldings("sh501225", cacheOnly = true)
            assertTrue("下次进入直接命中缓存", hit.isSuccess && hit.getOrNull()!!.isFromCache)
            assertEquals("命中缓存不得重打档案", 1, archiveCalls)
        } finally {
            FundMobileGuard.resetForTesting()
        }
    }

    @Test
    fun `档案限流且移动端短路_非QDII空快照按限流短TTL且不落盘`() = runBlocking {
        // 非 QDII 拿不到占比时只能保守降级：archiveThrottled=true → 3 小时短 TTL、不落盘，
        // 避免把「这次没取到」固化成整天无数据；但仍写内存缓存，本轮内不再反复回源。
        FundMobileGuard.resetForTesting()
        FundMobileGuard.markIdentityMismatch(
            "fund_nav", "016718", "161226", now = System.currentTimeMillis()
        )
        val root = Files.createTempDirectory("fund-holdings-degraded").toFile()
        try {
            var archiveCalls = 0
            FundHoldingAPI.archiveFetcher = { _, _, _, _ ->
                archiveCalls++
                throw FundArchiveTrafficGate.ThrottledException("模拟 HTTP 514")
            }
            FundHoldingAPI.mobileFetcher = {
                throw FundHoldingParser.FundHoldingParseException(
                    "161226 静默窗短路",
                    FundHoldingParser.FailureKind.SOURCE,
                    gateShortCircuited = true
                )
            }
            FundHoldingAPI.allocationFetcher = { null }
            FundHoldingAPI.profileFetcher = { null }
            val now = System.currentTimeMillis()
            FundHoldingAPI.nowProvider = { now }
            FundHoldingAPI.init(FundHoldingDiskStore(root))

            val result = FundHoldingAPI.getHoldings("sh508080")

            assertTrue(result.isSuccess)
            val snap = result.getOrNull()!!
            assertTrue("非 QDII 降级空快照应保留限流标记", snap.archiveThrottled)
            assertEquals(
                FundHoldingTtlPolicy.THROTTLED_TTL_MS,
                FundHoldingTtlPolicy.validUntil(snap, now) - now
            )
            assertEquals("限流降级空快照不落盘", 0, FundHoldingDiskStore(root).fileCount())

            val hit = FundHoldingAPI.getHoldings("sh508080", cacheOnly = true)
            assertTrue("3 小时内同进程直接命中内存缓存", hit.isSuccess)
            assertEquals("命中缓存不再回源档案", 1, archiveCalls)

            FundHoldingAPI.nowProvider = { now + FundHoldingTtlPolicy.THROTTLED_TTL_MS + 1 }
            assertTrue(
                "3 小时后应过期重试",
                FundHoldingAPI.getHoldings("sh508080", cacheOnly = true).isError
            )
        } finally {
            FundMobileGuard.resetForTesting()
            FundHoldingAPI.init(null)
            root.deleteRecursively()
        }
    }

    private companion object {
        const val EMPTY_ARCHIVE_BODY = "var apidata={ content:\"\",arryear:[],curyear:2026};"
        const val ARCHIVE_BODY = "var apidata={ content:\"<div class='box'><div class='boxitem w790'>" +
            "<h4 class='t'><label class='left'>沪深300ETF</label>" +
            "<label class='right lab2 xq505'>截止至：<font class='px12'>2026-06-30</font></label></h4>" +
            "<table class='w782 comm tzxq'><tbody>" +
            "<tr><td>1</td><td><a href='//quote.eastmoney.com/unify/r/0.300308'>300308</a></td>" +
            "<td class='tol'><a>中际旭创</a></td><td class='tor'></td><td class='tor'></td><td class='xglj'></td>" +
            "<td class='tor'>3.56%</td><td class='tor'>470.63</td><td class='tor'>380,479.67</td></tr>" +
            "<tr><td>2</td><td><a href='//quote.eastmoney.com/unify/r/1.600519'>600519</a></td>" +
            "<td class='tol'><a>贵州茅台</a></td><td class='tor'></td><td class='tor'></td><td class='xglj'></td>" +
            "<td class='tor'>3.09%</td><td class='tor'>262.74</td><td class='tor'>330,685.92</td></tr>" +
            "</tbody></table></div></div>\",arryear:[2026],curyear:2026};"

        const val BOND_BODY = "var apidata={ content:\"<div class='box'><div class='boxitem w790'>" +
            "<h4 class='t'><label class='left'>国债ETF</label>" +
            "<label class='right lab2 xq505'>截止至：<font class='px12'>2026-06-30</font></label></h4>" +
            "<table class='w782 comm tzxq'><tbody>" +
            "<tr><td>1</td><td>250020</td><td class='tol'>25附息国债20</td>" +
            "<td class='tor'>24.59%</td><td class='tor'>74,291.32</td></tr>" +
            "<tr><td>2</td><td>019793</td><td class='tol'>25国债20</td>" +
            "<td class='tor'>23.79%</td><td class='tor'>71,877.15</td></tr>" +
            "</tbody></table></div></div>\",arryear:[2026],curyear:2026};"

        const val EMPTY_BODY = "var apidata={ content:\"\",arryear:[2026],curyear:2026};"

        /** 015299 形态：报告期块存在，但行全是 0.00% 打新行，解析器逐行丢弃。 */
        const val ZERO_RATIO_BODY = "var apidata={ content:\"<div class='box'><div class='boxitem w790'>" +
            "<h4 class='t'><label class='left'>华夏纳斯达克100ETF发起式联接(QDII)A</label>" +
            "<label class='right lab2 xq505'>截止至：<font class='px12'>2026-06-30</font></label></h4>" +
            "<table class='w782 comm tzxq'><tbody>" +
            "<tr><td>1</td><td>920162</td><td class='tol'>莫森泰克</td>" +
            "<td class='tor'>0.00%</td><td class='tor'>0.01</td><td class='tor'>0.10</td></tr>" +
            "<tr><td>2</td><td>920157</td><td class='tol'>宇特光电</td>" +
            "<td class='tor'>0.00%</td><td class='tor'>0.01</td><td class='tor'>0.10</td></tr>" +
            "</tbody></table></div></div>\",arryear:[2026],curyear:2026};"

        /** 联接基金的 zqcc：只有一条 3.03% 国债。 */
        const val LOW_RATIO_BOND_BODY = "var apidata={ content:\"<div class='box'><div class='boxitem w790'>" +
            "<h4 class='t'><label class='left'>华夏纳斯达克100ETF发起式联接(QDII)A</label>" +
            "<label class='right lab2 xq505'>截止至：<font class='px12'>2026-06-30</font></label></h4>" +
            "<table class='w782 comm tzxq'><tbody>" +
            "<tr><td>1</td><td>250016</td><td class='tol'>25附息国债16</td>" +
            "<td class='tor'>3.03%</td><td class='tor'>9,927.00</td></tr>" +
            "</tbody></table></div></div>\",arryear:[2026],curyear:2026};"

        /** 只有 2026-03-31 一期（与 12 月计划请求的 2026-06 / 2026-09 都不匹配）。 */
        const val NON_MATCHING_PERIOD_BODY = "var apidata={ content:\"<div class='box'><div class='boxitem w790'>" +
            "<h4 class='t'><label class='left'>测试基金</label>" +
            "<label class='right lab2 xq505'>截止至：<font class='px12'>2026-03-31</font></label></h4>" +
            "<table class='w782 comm tzxq'><tbody>" +
            "<tr><td>1</td><td>600519</td><td>贵州茅台</td><td></td><td></td><td></td>" +
            "<td>3.09%</td><td>1.00</td><td>100.00</td></tr>" +
            "</tbody></table></div></div>\",arryear:[2026],curyear:2026};"
    }
}
