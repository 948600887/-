package com.example.stockdiary.data.price

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 报价日归一：新浪标准日期与腾讯紧凑时间戳都必须落成 `yyyy-MM-dd`。
 *
 * 快照闸门用「as-of 是否等于今天」判断有没有今日收盘价，若腾讯的
 * `20261203161439` 原样参与比较，关自动同步的用户会永远判成没收盘价、再也
 * 不会生成兜底快照。
 */
class QuoteDateNormalizerTest {

    @Test
    fun `标准日期原样保留`() {
        assertEquals("2026-12-03", normalizeQuoteDate("2026-12-03"))
        assertEquals("2026-12-03", normalizeQuoteDate(" 2026-12-03 "))
    }

    @Test
    fun `腾讯紧凑时间戳取前八位`() {
        assertEquals("2026-12-03", normalizeQuoteDate("20261203161439"))
        assertEquals("2026-12-03", normalizeQuoteDate("20261203"))
    }

    @Test
    fun `空值或无法解析返回null以回落lastSyncTime`() {
        assertNull(normalizeQuoteDate(null))
        assertNull(normalizeQuoteDate(""))
        assertNull(normalizeQuoteDate("abc"))
    }
}
