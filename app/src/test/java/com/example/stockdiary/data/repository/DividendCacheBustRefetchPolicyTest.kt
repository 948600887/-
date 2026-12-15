package com.example.stockdiary.data.repository

import com.example.stockdiary.network.FundDividendFetchOutcome
import com.example.stockdiary.network.FundDividendPageVerdict
import com.example.stockdiary.network.SOURCE_EASTMONEY_FHSP
import com.example.stockdiary.network.SourceIdentity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「空结论 / 残缺页要不要再打一次 fhsp」的判据回归（2026-12-15 窄改法）。
 *
 * ## 为什么钉这三个方向
 *
 * 老条件是 `data.isEmpty() || data.size < existingAutoCount`。真机 12-15 21:20 那轮里，
 * 8 只「确实没分红」的场外基金每只都多打了 1 次 fhsp（日志 `分红页记录(0)少于库里自动记录(0)，
 * cache-bust 重抓一次` —— 0 并不小于 0，全靠 `data.isEmpty()` 触发），而 007460 那条幻影记录
 * 就是这条路补回来的（同一张页面 40 秒前刚判「页面明确无分红且确属本基金」）。
 *
 * 但**不能**一刀切成 `existingAutoCount > 0`：可信空结论可能来自新浪 / 东财年度库，
 * 那条分支**压根不问 fhsp**（新浪空 + 年度库无记录 + 档案存在就 `return emptyList()`），
 * 而这两源自己有覆盖缺口。砍掉异源救回 = 写下「今天抓过」时间戳 → 明天还是可信空 →
 * **永久漏分红**。所以判据是「空结论是不是 fhsp 自己说的」，不是「库里是不是 0 条」。
 */
class DividendCacheBustRefetchPolicyTest {

    /** ① 空结论就是 fhsp 自己给的：再问同一个源没有新信息 → 不重抓。 */
    @Test
    fun `空结论来源是fhsp且库空_不重抓`() {
        assertFalse(
            "fhsp 说无分红 + 库里 0 条 —— 同源自问自答，重抓只会白花 1 个请求（007460 幻影行也是这么来的）",
            shouldCacheBustRefetch(
                isOtcFund = true,
                fetchedCount = 0,
                existingAutoCount = 0,
                emptyConclusionSource = SOURCE_EASTMONEY_FHSP
            )
        )
    }

    /** ② 空结论来自新浪 / 年度库：还没问过 fhsp，覆盖缺口只能靠这一次救回 → 仍重抓。 */
    @Test
    fun `空结论来源是新浪或年度库_仍重抓一次fhsp`() {
        assertTrue(
            "新浪的可信空还没问过 fhsp",
            shouldCacheBustRefetch(
                isOtcFund = true,
                fetchedCount = 0,
                existingAutoCount = 0,
                emptyConclusionSource = "sina_fund_dividend"
            )
        )
        assertTrue(
            "东财年度库的可信空还没问过 fhsp",
            shouldCacheBustRefetch(
                isOtcFund = true,
                fetchedCount = 0,
                existingAutoCount = 0,
                emptyConclusionSource = "eastmoney_annual_dividend"
            )
        )
        assertTrue(
            "没有结论对象（来源未知）按「不是 fhsp」处理，宁保守保留补救",
            shouldCacheBustRefetch(
                isOtcFund = true,
                fetchedCount = 0,
                existingAutoCount = 0,
                emptyConclusionSource = null
            )
        )
    }

    /** ③ 库里有记录而页面更少：残缺页 / CDN 缓存，原行为一字不改，仍然重抓。 */
    @Test
    fun `库有记录且页面少于库_仍重抓`() {
        assertTrue(
            "8 条 < 库里 14 条（真实日志形态）",
            shouldCacheBustRefetch(
                isOtcFund = true,
                fetchedCount = 8,
                existingAutoCount = 14,
                emptyConclusionSource = SOURCE_EASTMONEY_FHSP
            )
        )
        assertTrue(
            "页面空但库里有 14 条：即使来源是 fhsp 也必须重抓（库里的行不能白丢）",
            shouldCacheBustRefetch(
                isOtcFund = true,
                fetchedCount = 0,
                existingAutoCount = 14,
                emptyConclusionSource = SOURCE_EASTMONEY_FHSP
            )
        )
    }

    @Test
    fun `非场外基金与足量命中_一律不重抓`() {
        assertFalse(
            "非场外基金没有 fhsp 页面这条补救路径",
            shouldCacheBustRefetch(
                isOtcFund = false,
                fetchedCount = 0,
                existingAutoCount = 0,
                emptyConclusionSource = null
            )
        )
        assertFalse(
            "抓到 8 条、库里只有 5 条：不是残缺，不需要补救",
            shouldCacheBustRefetch(
                isOtcFund = true,
                fetchedCount = 8,
                existingAutoCount = 5,
                emptyConclusionSource = null
            )
        )
    }

    @Test
    fun `负数入参按不重抓处理`() {
        assertFalse(shouldCacheBustRefetch(true, -1, 0, null))
        assertFalse(shouldCacheBustRefetch(true, 0, -1, null))
    }

    /**
     * 接线护栏：判据比对的必须是 [FundDividendFetchOutcome.source] 的**默认值**本身。
     *
     * 若哪天把默认值改回散字符串（或改了常量值），「同源不重抓」会静默失效成「每次都重抓」——
     * 纯函数用例看不出来，所以这里直接拿真实默认值比一次。
     */
    @Test
    fun `默认source就是判据常量`() {
        val outcome = FundDividendFetchOutcome(
            records = emptyList(),
            verdict = FundDividendPageVerdict.NO_DIVIDEND_DECLARED,
            identity = SourceIdentity.MATCH
        )
        assertEquals(SOURCE_EASTMONEY_FHSP, outcome.source)
        assertEquals("eastmoney_fhsp", SOURCE_EASTMONEY_FHSP)
        assertFalse(
            "默认 source 的空结论必须被判成「同源，不重抓」",
            shouldCacheBustRefetch(true, 0, 0, outcome.source)
        )
    }
}
