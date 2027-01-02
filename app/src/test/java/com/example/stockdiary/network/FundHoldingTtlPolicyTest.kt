package com.example.stockdiary.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZonedDateTime

/**
 * 持仓有效期按**披露周期 + 最长缓存上限**判定（2026-12-22 口径）。
 *
 * 钉住：全量/季报从抓取时刻起最长 30 天（下一披露截止日仅在晚于抓取时刻时用于判
 * 「报告期被更新的报告取代」；抓取时已过去则不再截断 30 天）、移动端前十大 7 天、
 * 空档案/缺 ETFCODE 24 小时、限流回落 3 小时（2~4 小时区间）、债券仍 6 小时、
 * 报告期缺失退回旧的 7 天 / 1 天。
 */
class FundHoldingTtlPolicyTest {

    private fun at(iso: String): Long = ZonedDateTime.parse(iso).toInstant().toEpochMilli()

    private fun snapshot(
        source: String,
        reportDate: String = "2026-06-30",
        // 默认给一行股票：要让 `hasHoldings=false`（空档案）的用例显式传空列表，
        // 免得「报告期缺失」那组用例被空档案 / 缺 ETFCODE 的短 TTL 抢走。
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
        // 默认按全量口径的覆盖率：低于 20% 且没有 ETFCODE 的档案快照按 24 小时重试。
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
    fun `半年报最长缓存30天`() {
        val snap = snapshot(FundHoldingParser.SOURCE_ARCHIVE_FULL, "2026-06-30")
        val fetchedAt = at("2026-12-20T10:00:00+08:00")
        val validUntil = fetchedAt + FundHoldingTtlPolicy.MAX_ARCHIVE_TTL_MS

        assertEquals(
            "全量快照最长 30 天（披露截止日远于 30 天时取 30 天）",
            30L * 24 * 60 * 60 * 1000,
            FundHoldingTtlPolicy.validUntil(snap, fetchedAt) - fetchedAt
        )
        assertTrue(FundHoldingTtlPolicy.isFresh(snap, fetchedAt, validUntil - 1))
        assertFalse(FundHoldingTtlPolicy.isFresh(snap, fetchedAt, validUntil))
    }

    @Test
    fun `全量快照不得超过下一份年报的披露截止日`() {
        val snap = snapshot(FundHoldingParser.SOURCE_ARCHIVE_FULL, "2026-06-30")
        // 3/31 不再判过期：2027-03-15 抓取，30 天后是 04-14，4/1 仍在有效期内。
        val marchFetchedAt = at("2027-03-15T10:00:00+08:00")
        assertTrue(
            FundHoldingTtlPolicy.isFresh(snap, marchFetchedAt, at("2027-04-01T00:00:00+08:00"))
        )
        // 2027-04-10 抓取：30 天后是 05-10，但 2026 年报披露截止日 04-30 更早。
        val fetchedAt = at("2027-04-10T10:00:00+08:00")
        assertTrue(FundHoldingTtlPolicy.isFresh(snap, fetchedAt, at("2027-04-30T23:59:00+08:00")))
        assertFalse(FundHoldingTtlPolicy.isFresh(snap, fetchedAt, at("2027-05-01T00:00:00+08:00")))
    }

    @Test
    fun `年报同样受30天上限与披露截止日约束`() {
        val snap = snapshot(FundHoldingParser.SOURCE_ARCHIVE_FULL, "2025-12-31")
        val fetchedAt = at("2026-03-31T10:00:00+08:00")
        val validUntil = fetchedAt + FundHoldingTtlPolicy.MAX_ARCHIVE_TTL_MS

        assertTrue(FundHoldingTtlPolicy.isFresh(snap, fetchedAt, validUntil - 1))
        assertFalse(FundHoldingTtlPolicy.isFresh(snap, fetchedAt, validUntil))

        // 临近下一份半年报截止日（2026-08-31）时以截止日为准。
        val lateFetchedAt = at("2026-08-20T10:00:00+08:00")
        assertTrue(
            FundHoldingTtlPolicy.isFresh(snap, lateFetchedAt, at("2026-08-31T23:59:00+08:00"))
        )
        assertFalse(
            FundHoldingTtlPolicy.isFresh(snap, lateFetchedAt, at("2026-09-01T00:00:00+08:00"))
        )
    }

    @Test
    fun `季报明细最长30天且不超过下一份定期报告截止日`() {
        val thirdQuarter = snapshot(FundHoldingParser.SOURCE_ARCHIVE_QUARTER, "2026-09-30")
        val fetchedAt = at("2026-10-25T10:00:00+08:00")
        val validUntil = fetchedAt + FundHoldingTtlPolicy.MAX_ARCHIVE_TTL_MS

        assertTrue(FundHoldingTtlPolicy.isFresh(thirdQuarter, fetchedAt, validUntil - 1))
        assertFalse(FundHoldingTtlPolicy.isFresh(thirdQuarter, fetchedAt, validUntil))

        // 3/31 不再判过期：2027-03-20 抓取，30 天后是 04-19，4/1 仍在有效期内。
        val lateFetchedAt = at("2027-03-20T10:00:00+08:00")
        assertTrue(
            FundHoldingTtlPolicy.isFresh(thirdQuarter, lateFetchedAt, at("2027-04-01T00:00:00+08:00"))
        )
        // 2027-04-10 抓取：30 天后是 05-10，但下一份年报披露截止日 04-30 更早。
        val deadlineFetchedAt = at("2027-04-10T10:00:00+08:00")
        assertTrue(
            FundHoldingTtlPolicy.isFresh(
                thirdQuarter, deadlineFetchedAt, at("2027-04-30T23:59:00+08:00")
            )
        )
        assertFalse(
            FundHoldingTtlPolicy.isFresh(
                thirdQuarter, deadlineFetchedAt, at("2027-05-01T00:00:00+08:00")
            )
        )

        // 一季报：下一份是半年报，截止 2026-08-31。
        val firstQuarter = snapshot(FundHoldingParser.SOURCE_ARCHIVE_QUARTER, "2026-03-31")
        val fetchedAtQ1 = at("2026-04-10T10:00:00+08:00")
        assertEquals(
            30L * 24 * 60 * 60 * 1000,
            FundHoldingTtlPolicy.validUntil(firstQuarter, fetchedAtQ1) - fetchedAtQ1
        )
        val lateQ1 = at("2026-08-20T10:00:00+08:00")
        assertTrue(
            FundHoldingTtlPolicy.isFresh(firstQuarter, lateQ1, at("2026-08-31T23:59:00+08:00"))
        )
        assertFalse(
            FundHoldingTtlPolicy.isFresh(firstQuarter, lateQ1, at("2026-09-01T00:00:00+08:00"))
        )
    }

    @Test
    fun `跨年边界的十二月报按下一份定期报告截止日`() {
        // 年报（全量 12 月报）→ 下一份是次年半年报，截止次年 8/31。
        val annual = snapshot(FundHoldingParser.SOURCE_ARCHIVE_FULL, "2025-12-31")
        val fetchedForAnnual = at("2026-08-20T10:00:00+08:00")
        assertTrue(
            FundHoldingTtlPolicy.isFresh(annual, fetchedForAnnual, at("2026-08-31T23:59:00+08:00"))
        )
        assertFalse(
            FundHoldingTtlPolicy.isFresh(annual, fetchedForAnnual, at("2026-09-01T00:00:00+08:00"))
        )

        // 季报明细 12 月报 → 下一份是次年一季报，截止次年 4/30（跨年取 year + 1）。
        val quarter = snapshot(FundHoldingParser.SOURCE_ARCHIVE_QUARTER, "2026-12-31")
        val fetchedForQuarter = at("2027-04-10T10:00:00+08:00")
        assertTrue(
            FundHoldingTtlPolicy.isFresh(
                quarter, fetchedForQuarter, at("2027-04-30T23:59:00+08:00")
            )
        )
        assertFalse(
            FundHoldingTtlPolicy.isFresh(
                quarter, fetchedForQuarter, at("2027-05-01T00:00:00+08:00")
            )
        )
    }

    @Test
    fun `债券只给前十大_按六小时短TTL`() {
        // zqcc 只给前十大债券，不是完整持仓；2026-12-20 起改为 6 小时，2026-12-22 未动。
        val bond = snapshot(FundHoldingParser.SOURCE_ARCHIVE_BOND, "2026-09-30")
        val fetchedAt = at("2026-12-20T10:00:00+08:00")
        assertTrue(FundHoldingTtlPolicy.isFresh(bond, fetchedAt, at("2026-12-20T15:59:00+08:00")))
        assertFalse(FundHoldingTtlPolicy.isFresh(bond, fetchedAt, at("2026-12-20T16:01:00+08:00")))
    }

    @Test
    fun `限流回落的移动端前十大按三小时重试`() {
        val throttled = snapshot(FundHoldingParser.SOURCE_MOBILE, "2026-09-30")
            .copy(archiveThrottled = true)
        val fetchedAt = at("2026-12-20T10:00:00+08:00")

        assertEquals(3 * 60 * 60 * 1000L, FundHoldingTtlPolicy.THROTTLED_TTL_MS)
        assertTrue(FundHoldingTtlPolicy.THROTTLED_TTL_MS in 2 * 60 * 60 * 1000L..4 * 60 * 60 * 1000L)
        assertTrue(
            FundHoldingTtlPolicy.isFresh(
                throttled, fetchedAt, fetchedAt + FundHoldingTtlPolicy.THROTTLED_TTL_MS - 1
            )
        )
        assertFalse(
            FundHoldingTtlPolicy.isFresh(
                throttled, fetchedAt, fetchedAt + FundHoldingTtlPolicy.THROTTLED_TTL_MS
            )
        )
        assertEquals(
            FundHoldingTtlPolicy.THROTTLED_TTL_MS,
            FundHoldingTtlPolicy.validUntil(throttled, fetchedAt) - fetchedAt
        )
    }

    @Test
    fun `移动端前十大最长按七天`() {
        val mobile = snapshot(FundHoldingParser.SOURCE_MOBILE, "2026-09-30")
        val fetchedAt = at("2026-12-19T10:00:00+08:00")

        assertEquals(
            7L * 24 * 60 * 60 * 1000,
            FundHoldingTtlPolicy.validUntil(mobile, fetchedAt) - fetchedAt
        )
        assertTrue(FundHoldingTtlPolicy.isFresh(mobile, fetchedAt, at("2026-12-26T09:59:00+08:00")))
        assertFalse(FundHoldingTtlPolicy.isFresh(mobile, fetchedAt, at("2026-12-26T10:01:00+08:00")))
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
    fun `空档案且拿不到ETFCODE按24小时重试_补到ETFCODE仍按长周期`() {
        val fetchedAt = at("2026-12-22T10:00:00+08:00")
        // 空档案 + 没有 ETFCODE：既无明细又无法二次穿透，24 小时后重试。
        val noFeeder = snapshot(
            FundHoldingParser.SOURCE_ARCHIVE_FULL,
            reportDate = "",
            stocks = emptyList()
        )
        assertEquals(24 * 60 * 60 * 1000L, FundHoldingTtlPolicy.INCOMPLETE_TTL_MS)
        assertEquals(
            FundHoldingTtlPolicy.INCOMPLETE_TTL_MS,
            FundHoldingTtlPolicy.validUntil(noFeeder, fetchedAt) - fetchedAt
        )
        assertTrue(
            FundHoldingTtlPolicy.isFresh(
                noFeeder, fetchedAt, fetchedAt + FundHoldingTtlPolicy.INCOMPLETE_TTL_MS - 1
            )
        )
        assertFalse(
            FundHoldingTtlPolicy.isFresh(
                noFeeder, fetchedAt, fetchedAt + FundHoldingTtlPolicy.INCOMPLETE_TTL_MS
            )
        )

        // 补到了 ETFCODE：还能靠二次穿透拿到敞口，不必短周期重抓。
        val withFeeder = noFeeder.copy(etfCode = "513180", etfName = "恒生科技ETF")
        assertTrue(
            FundHoldingTtlPolicy.validUntil(withFeeder, fetchedAt) - fetchedAt >
                FundHoldingTtlPolicy.INCOMPLETE_TTL_MS
        )
    }

    @Test
    fun `有股票行但补不到ETFCODE的低覆盖快照按24小时重试`() {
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
            FundHoldingTtlPolicy.INCOMPLETE_TTL_MS,
            FundHoldingTtlPolicy.validUntil(noFeeder, fetchedAt) - fetchedAt
        )
        // 季报来源同样按 24 小时：季报明细 19%~28% 里贴边的那些也是联接的高发区。
        val quarter = noFeeder.copy(source = FundHoldingParser.SOURCE_ARCHIVE_QUARTER)
        assertEquals(
            FundHoldingTtlPolicy.INCOMPLETE_TTL_MS,
            FundHoldingTtlPolicy.validUntil(quarter, fetchedAt) - fetchedAt
        )

        // 成功补到 ETFCODE：能穿透了，恢复长周期，不再按 24 小时重抓。
        val withFeeder = noFeeder.copy(etfCode = "510050", etfName = "上证50ETF")
        assertTrue(
            FundHoldingTtlPolicy.validUntil(withFeeder, fetchedAt) - fetchedAt >
                FundHoldingTtlPolicy.INCOMPLETE_TTL_MS
        )
        // 高覆盖的普通股票基金本来就没有 ETFCODE：那是数据源就到这里，不是「这次没补到」，
        // 不能被这条降级（否则全部权益基金都会每 24 小时回源一次）。
        assertTrue(
            FundHoldingTtlPolicy.validUntil(noFeeder.copy(coveragePercent = 92.0), fetchedAt) -
                fetchedAt > FundHoldingTtlPolicy.INCOMPLETE_TTL_MS
        )
        // 移动端前十大本来就是 7 天口径，不在这条里重复降级。
        assertEquals(
            7L * 24 * 60 * 60 * 1000,
            FundHoldingTtlPolicy.validUntil(
                noFeeder.copy(source = FundHoldingParser.SOURCE_MOBILE, coveragePercent = 1.88),
                fetchedAt
            ) - fetchedAt
        )
    }

    @Test
    fun `同一报告期内距上次抓取两小时九小时二十天都命中缓存`() {
        // 2026-12-22 真机 005178：15:46:29 抓到 2026-06-30 全量，18:06:10 又回源一次。
        // 同一报告期内数据是冻结的，30 天内必须命中缓存。
        val full = snapshot(FundHoldingParser.SOURCE_ARCHIVE_FULL, "2026-06-30")
        val fetchedAt = at("2026-12-22T15:46:29+08:00")

        assertTrue(
            "2 小时后仍应命中缓存",
            FundHoldingTtlPolicy.isFresh(full, fetchedAt, fetchedAt + 2 * 60 * 60 * 1000L)
        )
        assertTrue(
            "9 小时后仍应命中缓存",
            FundHoldingTtlPolicy.isFresh(full, fetchedAt, fetchedAt + 9 * 60 * 60 * 1000L)
        )
        assertTrue(
            "20 天后仍应命中缓存",
            FundHoldingTtlPolicy.isFresh(full, fetchedAt, at("2027-01-11T15:46:29+08:00"))
        )

        // 季报明细同一报告期内同样适用。
        val quarter = snapshot(FundHoldingParser.SOURCE_ARCHIVE_QUARTER, "2026-09-30")
        assertTrue(
            FundHoldingTtlPolicy.isFresh(quarter, fetchedAt, at("2027-01-11T15:46:29+08:00"))
        )
    }

    @Test
    fun `超过30天必须回源`() {
        val full = snapshot(FundHoldingParser.SOURCE_ARCHIVE_FULL, "2026-06-30")
        val fetchedAt = at("2026-12-22T15:46:29+08:00")
        val validUntil = fetchedAt + FundHoldingTtlPolicy.MAX_ARCHIVE_TTL_MS

        assertTrue(FundHoldingTtlPolicy.isFresh(full, fetchedAt, validUntil - 1))
        assertFalse(FundHoldingTtlPolicy.isFresh(full, fetchedAt, validUntil))
        assertFalse(
            FundHoldingTtlPolicy.isFresh(full, fetchedAt, at("2027-01-22T10:00:00+08:00"))
        )
    }

    @Test
    fun `报告期已被更新的报告取代则回源`() {
        // 2026 半年报的下一份全量是 2026 年报（披露截止日 2027-04-30）：
        // 截止日次日 0 点起新报告应已披露，旧报告期被取代 → 回源。
        val full = snapshot(FundHoldingParser.SOURCE_ARCHIVE_FULL, "2026-06-30")
        val fetchedAt = at("2027-04-10T10:00:00+08:00")

        assertTrue(
            FundHoldingTtlPolicy.isFresh(full, fetchedAt, at("2027-04-30T23:59:00+08:00"))
        )
        assertFalse(
            FundHoldingTtlPolicy.isFresh(full, fetchedAt, at("2027-05-01T00:00:00+08:00"))
        )
    }

    @Test
    fun `下一披露截止日已过但距上次抓取仍在30天内仍命中缓存`() {
        // 季报明细 2026-06-30 的下一份定期报告是三季报（截止 2026-10-31），
        // 抓取时该截止日早已过去：不能把 30 天窗口截成负数（否则缓存一写入就过期），
        // 仍按抓取时刻起算 30 天。
        val quarter = snapshot(FundHoldingParser.SOURCE_ARCHIVE_QUARTER, "2026-06-30")
        val fetchedAt = at("2026-12-22T10:00:00+08:00")

        assertEquals(
            FundHoldingTtlPolicy.MAX_ARCHIVE_TTL_MS,
            FundHoldingTtlPolicy.validUntil(quarter, fetchedAt) - fetchedAt
        )
        assertTrue(
            FundHoldingTtlPolicy.isFresh(quarter, fetchedAt, at("2026-12-22T12:00:00+08:00"))
        )
        assertTrue(
            FundHoldingTtlPolicy.isFresh(quarter, fetchedAt, at("2027-01-11T10:00:00+08:00"))
        )
        assertFalse(
            FundHoldingTtlPolicy.isFresh(quarter, fetchedAt, at("2027-01-21T10:00:00+08:00"))
        )

        // 全量 2025 年报同理：下一份半年报截止 2026-08-31 已过，抓取后 30 天内仍有效。
        val annual = snapshot(FundHoldingParser.SOURCE_ARCHIVE_FULL, "2025-12-31")
        assertEquals(
            FundHoldingTtlPolicy.MAX_ARCHIVE_TTL_MS,
            FundHoldingTtlPolicy.validUntil(annual, fetchedAt) - fetchedAt
        )
        assertTrue(
            FundHoldingTtlPolicy.isFresh(annual, fetchedAt, at("2027-01-11T10:00:00+08:00"))
        )
        assertFalse(
            FundHoldingTtlPolicy.isFresh(annual, fetchedAt, at("2027-01-21T10:00:00+08:00"))
        )
    }

    @Test
    fun `旧口径空档案快照按过期处理_新口径恢复24小时`() {
        // 2027-01-02：501312 / 501225 / 013402 旧包留下的空快照（无画像、无基金投资占比）
        // 曾按 24 小时锁住，装新包后不点强刷就一直无数据；enrichmentVersion=0 的旧空快照
        // 必须直接判过期，让进入态静默补抓一次自愈。
        val fetchedAt = at("2027-01-02T14:06:00+08:00")
        val legacy = snapshot(
            FundHoldingParser.SOURCE_ARCHIVE_FULL,
            reportDate = "",
            stocks = emptyList()
        ).copy(enrichmentVersion = 0, fetchedAt = fetchedAt)

        assertFalse(
            "旧口径空快照必须判过期（进入态补抓一次）",
            FundHoldingTtlPolicy.isFresh(legacy, fetchedAt, fetchedAt + 60_000L)
        )

        val current = legacy.copy(enrichmentVersion = FundHoldingParser.ENRICHMENT_VERSION)
        assertTrue(
            FundHoldingTtlPolicy.isFresh(current, fetchedAt, fetchedAt + 23 * 60 * 60 * 1000L)
        )
        assertFalse(
            FundHoldingTtlPolicy.isFresh(current, fetchedAt, fetchedAt + 25 * 60 * 60 * 1000L)
        )
        // 新口径的快照即使没有投资占比也按 24h，不会每次进入都重抓。
        assertEquals(
            FundHoldingTtlPolicy.INCOMPLETE_TTL_MS,
            FundHoldingTtlPolicy.validUntil(current, fetchedAt) - fetchedAt
        )
    }

    @Test
    fun `QDII_FOF空档案快照按30天缓存_限流降级空快照按3小时`() {
        val fetchedAt = at("2027-01-02T20:10:00+08:00")
        // 501312 / 501225 / 013402：档案本来就只有基金投资、占比 94%+，不是「没取到」。
        val qdiiFof = snapshot(
            FundHoldingParser.SOURCE_ARCHIVE_FULL,
            reportDate = "",
            stocks = emptyList()
        ).copy(fundInvestmentPercent = 94.67)

        assertEquals(
            FundHoldingTtlPolicy.MAX_ARCHIVE_TTL_MS,
            FundHoldingTtlPolicy.validUntil(qdiiFof, fetchedAt) - fetchedAt
        )
        assertTrue(
            FundHoldingTtlPolicy.isFresh(qdiiFof, fetchedAt, fetchedAt + 29 * 24 * 60 * 60 * 1000L)
        )
        assertFalse(
            FundHoldingTtlPolicy.isFresh(qdiiFof, fetchedAt, fetchedAt + 31 * 24 * 60 * 60 * 1000L)
        )

        // 非 QDII 的限流降级空快照：archiveThrottled=true 优先按 3 小时短 TTL，
        // 不能被空档案的 24 小时规则抢走。
        val throttled = snapshot(
            FundHoldingParser.SOURCE_ARCHIVE_FULL,
            reportDate = "",
            stocks = emptyList()
        ).copy(archiveThrottled = true)
        assertEquals(
            FundHoldingTtlPolicy.THROTTLED_TTL_MS,
            FundHoldingTtlPolicy.validUntil(throttled, fetchedAt) - fetchedAt
        )
    }
}
