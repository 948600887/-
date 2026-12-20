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
        reportDate: String = "2026-06-30"
    ) = FundHoldingParser.Snapshot(
        fundCode = "510300",
        reportDate = reportDate,
        stocks = emptyList(),
        bondCount = 0,
        fofCount = 0,
        source = source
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
}
