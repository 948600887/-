package com.example.stockdiary.data.sync

import com.example.stockdiary.network.model.FundData
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [isReusedOldFundNav] 的口径契约：只有「缓存复用的上一交易日净值」才按无新数据跳过。
 *
 * 回归背景：20:00 前 FundAPI 会复用持久化里的上一交易日净值（isFromCache=true、
 * 净值日期不是今天）。若照常落库，`lastSyncTime` 会被刷成今天 15:00 后，
 * 15:10 兜底就把昨日净值当成今日收盘价写进历史。
 */
class FundPriceWritePolicyTest {

    private val today = "2026-11-30"
    private val yesterday = "2026-11-29"

    private fun fund(
        navDate: String?,
        isFromCache: Boolean,
        isStale: Boolean = false
    ) = FundData(
        code = "000001",
        name = "测试基金",
        price = 1.2345,
        change = 0.0,
        changePercent = 0.0,
        netWorthDate = navDate,
        isStale = isStale,
        isFromCache = isFromCache
    )

    @Test
    fun `缓存复用的昨日净值_判为旧数据`() {
        assertTrue(isReusedOldFundNav(fund(yesterday, isFromCache = true), today))
    }

    @Test
    fun `缓存复用的今日净值_可以落库`() {
        assertFalse(isReusedOldFundNav(fund(today, isFromCache = true), today))
    }

    @Test
    fun `真正下载到的昨日净值_照常落库_避免QDII永远更新不了`() {
        assertFalse(isReusedOldFundNav(fund(yesterday, isFromCache = false), today))
    }

    @Test
    fun `isStale 由原有分支处理_不重复判定`() {
        assertFalse(
            isReusedOldFundNav(fund(yesterday, isFromCache = true, isStale = true), today)
        )
    }

    @Test
    fun `没有净值日期_不按旧数据拦截`() {
        assertFalse(isReusedOldFundNav(fund(null, isFromCache = true), today))
    }
}
