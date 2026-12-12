package com.example.stockdiary.data.repository

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * [DividendCacheEntry.needsFullFetch] 的 30 天硬上限边界（[STALE_CEILING_MS]）。
 *
 * 判定是 `System.currentTimeMillis() - lastFullFetch > STALE_CEILING_MS`：
 * 超过 30 天才全量重抓，否则只做增量合并。此前这条阈值没有任何用例，
 * 误改常量（30 天 → 别值）或把 `>` 写成 `>=` 都不会变红。
 *
 * 注意 [DividendCacheEntry.needsFullFetch] 读的是实时时钟，没有可注入的 clock，
 * 所以全部用「相对当前时刻的偏移」构造，并留 1 秒余量避免测试自身耗时造成抖动。
 */
class DividendCacheStaleCeilingTest {

    /** 常量本身钉成 30 天整：误改成 29 / 31 天或别的毫秒数，这里先红。 */
    @Test
    fun `STALE_CEILING_MS 必须是 30 天整`() {
        assertEquals(
            "分红缓存硬上限必须保持 30 天（2_592_000_000ms）",
            2_592_000_000L,
            STALE_CEILING_MS
        )
    }

    /** 29 天（含差 1 秒到 30 天）都还在硬上限内 → 增量合并，不触发全量拉取。 */
    @Test
    fun `29 天不触发全量拉取`() {
        val twentyNineDays = 29L * 24 * 60 * 60 * 1000
        assertFalse(
            "29 天仍在 30 天硬上限内，不该全量重抓",
            entryFetchedAgo(twentyNineDays).needsFullFetch()
        )
        assertFalse(
            "距 30 天还差 1 秒也不该全量重抓",
            entryFetchedAgo(STALE_CEILING_MS - 1_000).needsFullFetch()
        )
    }

    /** 超过 30 天（留 1 秒余量）→ 必须全量拉取。 */
    @Test
    fun `超过 30 天触发全量拉取`() {
        assertTrue(
            "超过 30 天必须全量重抓",
            entryFetchedAgo(STALE_CEILING_MS + 1_000).needsFullFetch()
        )
    }

    /** 恰好 30 天整 → 不触发：钉住判定是严格 `>` 而不是 `>=`。 */
    @Test
    fun `正好 30 天整不触发_判定是严格大于`() {
        // `>` 与 `>=` 只在「差值恰好等于阈值」这一格结果不同，其余偏移都测不出来。
        // 时钟不可注入，只能反复构造到「捕获 now 与调用发生在同一毫秒内」：
        // 该毫秒内 after == before，内部的 now 只能等于 before → 差值正好是阈值。
        for (attempt in 1..200) {
            val before = System.currentTimeMillis()
            val entry = DividendCacheEntry(
                data = emptyList(),
                timestamp = before,
                lastFullFetch = before - STALE_CEILING_MS
            )
            val needsFetch = entry.needsFullFetch()
            if (System.currentTimeMillis() != before) continue
            assertFalse(
                "差值恰好 30 天整时不应全量重抓：判定必须是严格大于（>），改成 >= 这里会红",
                needsFetch
            )
            return
        }
        fail("200 次尝试都没能在同一毫秒内完成判定，恰好 30 天的边界语义未被钉住")
    }

    private fun entryFetchedAgo(ageMs: Long): DividendCacheEntry {
        val now = System.currentTimeMillis()
        return DividendCacheEntry(
            data = emptyList(),
            timestamp = now,
            lastFullFetch = now - ageMs
        )
    }
}
