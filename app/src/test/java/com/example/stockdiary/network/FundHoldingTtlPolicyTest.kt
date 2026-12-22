package com.example.stockdiary.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZonedDateTime

/**
 * 持仓有效期按**披露周期**判定（2026-12-19 口径修正，2026-12-20 补限流/债券短 TTL）。
 *
 * 钉住五组边界：半年报/年报各自管到下一份全量报告的披露截止日、季报管到下一季报、
 * 移动端仍 6 小时、限流回落只留 20 分钟、债券（zqcc）与报告期缺失时退回短 TTL。
 */
class FundHoldingTtlPolicyTest {

    private fun at(iso: String): Long = ZonedDateTime.parse(iso).toInstant().toEpochMilli()

    private fun snapshot(
        source: String,
        reportDate: String = "2026-06-30",
        // 默认给一行股票：要让 `hasHoldings=false`（空档案）的用例显式传空列表，
        // 免得「报告期缺失」那组用例被 2026-12-21 的空档案短 TTL 抢走。
        stocks: List<FundHoldingParser.StockHolding> = listOf(
            FundHoldingParser.StockHolding(
                code = "600519",
                name = "贵州茅台",
                ratioPercent = 9.96,
                exchange = "1",
                indexCode = "",
                industry = "食品饮料"
            )
        ),
        etfCode: String = "",
        // 默认按**全量口径**的覆盖率：2026-12-22 起「覆盖率 ≤ 20% 且没有 ETFCODE」的
        // 档案快照按 20 分钟短 TTL（见 [FundHoldingTtlPolicy.isFeederCodeMissing]），
        // 夹具若留 0.0，本组「半年报 / 年报 / 季报留到披露截止日」会全被那条抢走。
        coveragePercent: Double = 92.0
    ) = FundHoldingParser.Snapshot(
        fundCode = "510300",
        reportDate = reportDate,
        stocks = stocks,
        bondCount = 0,
        fofCount = 0,
        etfCode = etfCode,
        source = source,
        coveragePercent = coveragePercent
    )

    @Test
    fun `半年报留到下一份年报的披露截止日`() {
        val snap = snapshot(FundHoldingParser.SOURCE_ARCHIVE_FULL, "2026-06-30")
        val fetchedAt = at("2026-06-30T10:00:00+08:00")

        // 2026-12-19：仍是 2026 半年报，下一份全量（年报）还没到披露截止日 2027-03-31
        assertTrue(FundHoldingTtlPolicy.isFresh(snap, fetchedAt, at("2026-12-19T10:00:00+08:00")))
        assertTrue(FundHoldingTtlPolicy.isFresh(snap, fetchedAt, at("2027-03-31T23:00:00+08:00")))
        // 4 月 1 日起失效（年报窗口已过）
        assertFalse(FundHoldingTtlPolicy.isFresh(snap, fetchedAt, at("2027-04-01T00:00:00+08:00")))
    }

    @Test
    fun `年报留到下一份半年报的披露截止日`() {
        val snap = snapshot(FundHoldingParser.SOURCE_ARCHIVE_FULL, "2025-12-31")
        val fetchedAt = at("2026-03-31T10:00:00+08:00")

        assertTrue(FundHoldingTtlPolicy.isFresh(snap, fetchedAt, at("2026-08-31T23:00:00+08:00")))
        assertFalse(FundHoldingTtlPolicy.isFresh(snap, fetchedAt, at("2026-09-01T00:00:00+08:00")))
    }

    @Test
    fun `季报留到下一份定期报告的披露截止日`() {
        // 2026 三季报 → 下一份是 2026 年报，截止 2027-03-31
        val thirdQuarter = snapshot(FundHoldingParser.SOURCE_ARCHIVE_QUARTER, "2026-09-30")
        val fetchedAt = at("2026-10-25T10:00:00+08:00")
        assertTrue(FundHoldingTtlPolicy.isFresh(thirdQuarter, fetchedAt, at("2027-03-31T23:00:00+08:00")))
        assertFalse(FundHoldingTtlPolicy.isFresh(thirdQuarter, fetchedAt, at("2027-04-01T00:00:00+08:00")))

        // 2026 一季报 → 下一份是 2026 半年报，截止 2026-08-31
        val firstQuarter = snapshot(FundHoldingParser.SOURCE_ARCHIVE_QUARTER, "2026-03-31")
        val fetchedAtQ1 = at("2026-04-10T10:00:00+08:00")
        assertTrue(FundHoldingTtlPolicy.isFresh(firstQuarter, fetchedAtQ1, at("2026-08-31T23:00:00+08:00")))
        assertFalse(FundHoldingTtlPolicy.isFresh(firstQuarter, fetchedAtQ1, at("2026-09-01T00:00:00+08:00")))
    }

    @Test
    fun `债券只给前十大_按六小时短TTL`() {
        // zqcc 只给前十大债券，不是完整持仓；旧口径按「下一份全量报告」会把
        // 2026-09-30 的债券快照留到 2027-09-01（一年），2026-12-20 起改为 6 小时。
        val bond = snapshot(FundHoldingParser.SOURCE_ARCHIVE_BOND, "2026-09-30")
        val fetchedAt = at("2026-12-20T10:00:00+08:00")
        assertTrue(FundHoldingTtlPolicy.isFresh(bond, fetchedAt, at("2026-12-20T15:59:00+08:00")))
        assertFalse(FundHoldingTtlPolicy.isFresh(bond, fetchedAt, at("2026-12-20T16:01:00+08:00")))
    }

    @Test
    fun `限流回落的移动端前十大只留二十分钟`() {
        val throttled = snapshot(FundHoldingParser.SOURCE_MOBILE, "2026-09-30")
            .copy(archiveThrottled = true)
        val fetchedAt = at("2026-12-20T10:00:00+08:00")

        // 真正的移动端兜底仍 6 小时；限流回落是临时产物，只留 20 分钟。
        assertTrue(FundHoldingTtlPolicy.isFresh(throttled, fetchedAt, at("2026-12-20T10:19:00+08:00")))
        assertFalse(FundHoldingTtlPolicy.isFresh(throttled, fetchedAt, at("2026-12-20T10:21:00+08:00")))
        assertEquals(
            20 * 60 * 1000L,
            FundHoldingTtlPolicy.validUntil(throttled, fetchedAt) - fetchedAt
        )
    }

    @Test
    fun `移动端前十大仍按六小时`() {
        val mobile = snapshot(FundHoldingParser.SOURCE_MOBILE, "2026-09-30")
        val fetchedAt = at("2026-12-19T10:00:00+08:00")

        assertTrue(FundHoldingTtlPolicy.isFresh(mobile, fetchedAt, at("2026-12-19T15:59:00+08:00")))
        assertFalse(FundHoldingTtlPolicy.isFresh(mobile, fetchedAt, at("2026-12-19T16:01:00+08:00")))
    }

    @Test
    fun `报告期缺失退回旧的七天与一天`() {
        val full = snapshot(FundHoldingParser.SOURCE_ARCHIVE_FULL, "")
        val quarter = snapshot(FundHoldingParser.SOURCE_ARCHIVE_QUARTER, "")
        val fetchedAt = at("2026-12-19T10:00:00+08:00")

        assertTrue(FundHoldingTtlPolicy.isFresh(full, fetchedAt, at("2026-12-26T09:00:00+08:00")))
        assertFalse(FundHoldingTtlPolicy.isFresh(full, fetchedAt, at("2026-12-27T10:00:00+08:00")))
        assertTrue(FundHoldingTtlPolicy.isFresh(quarter, fetchedAt, at("2026-12-20T09:00:00+08:00")))
        assertFalse(FundHoldingTtlPolicy.isFresh(quarter, fetchedAt, at("2026-12-21T10:00:00+08:00")))
    }

    @Test
    fun `报告期解析兼容斜杠与脏数据`() {
        assertTrue(FundHoldingTtlPolicy.parseReportDate("2026-06-30") != null)
        assertTrue(FundHoldingTtlPolicy.parseReportDate("2026/06/30") != null)
        assertTrue(FundHoldingTtlPolicy.parseReportDate("") == null)
        assertTrue(FundHoldingTtlPolicy.parseReportDate("2026-13-99") == null)
    }

    @Test
    fun `空档案且拿不到ETFCODE只留二十分钟_补到ETFCODE仍按全量口径`() {
        val fetchedAt = at("2026-12-22T10:00:00+08:00")
        // 空档案 + 没有 ETFCODE：既无明细又无法二次穿透，20 分钟后重试，
        // 不按全量口径锁 7 天（2026-12-21；真机 7 只「一直刷不到」的成因之一）。
        val noFeeder = snapshot(
            FundHoldingParser.SOURCE_ARCHIVE_FULL,
            reportDate = "",
            stocks = emptyList()
        )
        assertEquals(
            FundHoldingTtlPolicy.THROTTLED_TTL_MS,
            FundHoldingTtlPolicy.validUntil(noFeeder, fetchedAt) - fetchedAt
        )

        // 补到了 ETFCODE：还能靠二次穿透拿到敞口，不必短周期重抓。
        val withFeeder = noFeeder.copy(etfCode = "513180", etfName = "恒生科技ETF")
        assertTrue(
            FundHoldingTtlPolicy.validUntil(withFeeder, fetchedAt) - fetchedAt >
                FundHoldingTtlPolicy.THROTTLED_TTL_MS
        )
    }

    @Test
    fun `有股票行但补不到ETFCODE的低覆盖快照只留二十分钟`() {
        val fetchedAt = at("2026-12-22T10:00:00+08:00")
        // fund_007467 形态：自己前十大只有 1.88%（中国银行），档案接口不回 ETFCODE、
        // 移动端补问也没给到。这份快照若按披露周期锁死，这只联接在整个报告期里都只能
        // 显示成「几乎空仓」，二次穿透再也接不回来（2026-12-22）。
        val noFeeder = snapshot(
            FundHoldingParser.SOURCE_ARCHIVE_FULL,
            reportDate = "2026-06-30",
            coveragePercent = 1.88
        )
        assertEquals(
            FundHoldingTtlPolicy.THROTTLED_TTL_MS,
            FundHoldingTtlPolicy.validUntil(noFeeder, fetchedAt) - fetchedAt
        )
        // 季报来源同样按短 TTL：季报明细 19%~28% 里贴边的那些也是联接的高发区。
        val quarter = noFeeder.copy(source = FundHoldingParser.SOURCE_ARCHIVE_QUARTER)
        assertEquals(
            FundHoldingTtlPolicy.THROTTLED_TTL_MS,
            FundHoldingTtlPolicy.validUntil(quarter, fetchedAt) - fetchedAt
        )

        // 成功补到 ETFCODE：能穿透了，恢复披露周期，不再按 20 分钟重抓。
        val withFeeder = noFeeder.copy(etfCode = "510050", etfName = "上证50ETF")
        assertTrue(
            FundHoldingTtlPolicy.validUntil(withFeeder, fetchedAt) - fetchedAt >
                FundHoldingTtlPolicy.THROTTLED_TTL_MS
        )
        // 高覆盖的普通股票基金本来就没有 ETFCODE：那是数据源就到这里，不是「这次没补到」，
        // 不能被这条降级（否则全部权益基金都会每 20 分钟回源一次）。
        assertTrue(
            FundHoldingTtlPolicy.validUntil(noFeeder.copy(coveragePercent = 92.0), fetchedAt) -
                fetchedAt > FundHoldingTtlPolicy.THROTTLED_TTL_MS
        )
        // 移动端前十大本来就是 6 小时口径，不在这条里重复降级。
        assertEquals(
            6 * 60 * 60 * 1000L,
            FundHoldingTtlPolicy.validUntil(
                noFeeder.copy(source = FundHoldingParser.SOURCE_MOBILE, coveragePercent = 1.88),
                fetchedAt
            ) - fetchedAt
        )
    }
}
