package com.example.stockdiary.data.repository

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * shortfall 条件并集的两个纯函数回归（2027-01-02，「分红漏抓」结构性根因修复）。
 *
 * 钉死的契约：
 * - [shouldCascadeFallbackOnShortfall]：主源非空且库内 > 主源才触发；主源空、
 *   库内为 0、库内 ≤ 主源一律不触发（瀑布短路照旧，零额外请求）；
 * - [shouldStopShortfallMerge]：并集凑够库内数即提前收口，控制兜底请求成本；
 * - [shouldFailIncompleteFetch]：库内有记录时非可信结果少于库内一律报失败（收口不变量）。
 */
class DividendShortfallPolicyTest {

    @Test
    fun `主源非空且少于库内_触发并集兜底`() {
        assertTrue(shouldCascadeFallbackOnShortfall(fetchedCount = 5, storedAutoCount = 38))
        assertTrue(shouldCascadeFallbackOnShortfall(fetchedCount = 37, storedAutoCount = 38))
    }

    @Test
    fun `主源不少于库内_不触发_瀑布短路照旧`() {
        assertFalse(shouldCascadeFallbackOnShortfall(fetchedCount = 38, storedAutoCount = 38))
        assertFalse(shouldCascadeFallbackOnShortfall(fetchedCount = 40, storedAutoCount = 38))
    }

    @Test
    fun `主源空或库内空_一律不触发`() {
        // 主源空：走原有瀑布语义（可信空判定等），绝不能被 shortfall 分支劫持
        assertFalse(shouldCascadeFallbackOnShortfall(fetchedCount = 0, storedAutoCount = 38))
        assertFalse(shouldCascadeFallbackOnShortfall(fetchedCount = -1, storedAutoCount = 38))
        // 库内 0 / 负数：没有「库内全量」可言，谈不上漏抓
        assertFalse(shouldCascadeFallbackOnShortfall(fetchedCount = 5, storedAutoCount = 0))
        assertFalse(shouldCascadeFallbackOnShortfall(fetchedCount = 5, storedAutoCount = -1))
    }

    @Test
    fun `并集凑够库内数_提前收口`() {
        assertTrue(shouldStopShortfallMerge(mergedCount = 38, storedAutoCount = 38))
        assertTrue(shouldStopShortfallMerge(mergedCount = 40, storedAutoCount = 38))
        assertFalse(shouldStopShortfallMerge(mergedCount = 37, storedAutoCount = 38))
        // 防御分支
        assertFalse(shouldStopShortfallMerge(mergedCount = -1, storedAutoCount = 38))
        assertFalse(shouldStopShortfallMerge(mergedCount = 5, storedAutoCount = -1))
    }

    @Test
    fun `并集仍少于库内_交由writer只补不删防线兜底`() {
        // 与 DividendWriter 全量刷新判定（shouldReplaceRecordsOnFullRefresh）联动的口径核对：
        // 并集补完仍少于库内时，绝不删库重插，只 upsert 补差
        val unionSize = 5
        assertFalse(shouldReplaceRecordsOnFullRefresh(existingAutoRecordCount = 38, incomingValidRecordCount = unionSize))
        // 反向核对：并集 ≥ 库内时才进入覆盖式路径
        assertTrue(shouldReplaceRecordsOnFullRefresh(existingAutoRecordCount = 38, incomingValidRecordCount = 38))
    }

    // ------------------------------------------------------------------
    // 收口不变量：抓不到就报失败，绝不返回比库内更少的记录
    // ------------------------------------------------------------------

    @Test
    fun `收口不变量_库内有记录时非可信结果少于库内一律失败`() {
        // 非空且少于库内 → 失败（残缺解析/兜底源没凑够）
        assertTrue(shouldFailIncompleteFetch(fetchedCount = 5, storedAutoCount = 38, trustworthyEmpty = false))
        assertTrue(shouldFailIncompleteFetch(fetchedCount = 37, storedAutoCount = 38, trustworthyEmpty = false))
        // 空结果且不是可信空 → 失败（没问到不能当成功）
        assertTrue(shouldFailIncompleteFetch(fetchedCount = 0, storedAutoCount = 38, trustworthyEmpty = false))
        // 可信空结论（页面明确无分红且确属本基金）→ 放行，保持既有清空旧记录语义
        assertFalse(shouldFailIncompleteFetch(fetchedCount = 0, storedAutoCount = 38, trustworthyEmpty = true))
        // 凑够或更多 → 放行
        assertFalse(shouldFailIncompleteFetch(fetchedCount = 38, storedAutoCount = 38, trustworthyEmpty = false))
        assertFalse(shouldFailIncompleteFetch(fetchedCount = 40, storedAutoCount = 38, trustworthyEmpty = false))
        // 库内没有基线（首抓/清库后）→ 不触发
        assertFalse(shouldFailIncompleteFetch(fetchedCount = 5, storedAutoCount = 0, trustworthyEmpty = false))
        assertFalse(shouldFailIncompleteFetch(fetchedCount = 0, storedAutoCount = 0, trustworthyEmpty = false))
        assertFalse(shouldFailIncompleteFetch(fetchedCount = 5, storedAutoCount = -1, trustworthyEmpty = false))
    }
}
