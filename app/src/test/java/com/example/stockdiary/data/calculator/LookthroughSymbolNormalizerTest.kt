package com.example.stockdiary.data.calculator

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 标的归一键回归（2026-12-18 审查 P1-4 / P1-5 / 市场标签收口）。
 *
 * 这里钉住三条契约：
 * 1. 港股一律 `hk` + 5 位补零，自持与基金持有必须落到同一个键；
 * 2. 转债 110/111/113/118 不落 `fund_`（与场外基金号段重叠）；
 * 3. 展示市场标签统一由 `StockCodeManager.marketLabel`（classifyCode）给出。
 */
class LookthroughSymbolNormalizerTest {

    @Test
    fun `港股 显式前缀 交易所提示 与 1到5位纯数字都归一到 hk 加五位`() {
        assertEquals("hk00700", LookthroughSymbolNormalizer.normalizeUnderlying("700"))
        assertEquals("hk00700", LookthroughSymbolNormalizer.normalizeUnderlying("0700"))
        assertEquals("hk00700", LookthroughSymbolNormalizer.normalizeUnderlying("00700"))
        assertEquals("hk00700", LookthroughSymbolNormalizer.normalizeUnderlying("HK700"))
        assertEquals("hk00700", LookthroughSymbolNormalizer.normalizeUnderlying("HK00700"))
        assertEquals("hk00700", LookthroughSymbolNormalizer.normalizeUnderlying("700", "HK"))
        assertEquals("hk00700", LookthroughSymbolNormalizer.normalizeUnderlying("00700", "港交所"))
    }

    @Test
    fun `A股与场内基金沿用 normalizeSymbol`() {
        assertEquals("sh600519", LookthroughSymbolNormalizer.normalizeUnderlying("600519"))
        assertEquals("sz000858", LookthroughSymbolNormalizer.normalizeUnderlying("000858"))
        assertEquals("bj430047", LookthroughSymbolNormalizer.normalizeUnderlying("430047"))
        assertEquals("sh510300", LookthroughSymbolNormalizer.normalizeUnderlying("sh510300"))
        assertEquals("sz159915", LookthroughSymbolNormalizer.normalizeUnderlying("sz159915"))
    }

    @Test
    fun `转债号段不落 fund_`() {
        // 110/111/113/118 与场外基金同段，normalizeSymbol 会落成 fund_；
        // 标的侧必须按转债的市场前缀归一键。
        assertEquals("sh110059", LookthroughSymbolNormalizer.normalizeUnderlying("110059"))
        assertEquals("sh111000", LookthroughSymbolNormalizer.normalizeUnderlying("111000"))
        assertEquals("sh113050", LookthroughSymbolNormalizer.normalizeUnderlying("113050"))
        assertEquals("sh118000", LookthroughSymbolNormalizer.normalizeUnderlying("118000"))
        assertEquals("sz123456", LookthroughSymbolNormalizer.normalizeUnderlying("123456"))
        assertEquals("sz127110", LookthroughSymbolNormalizer.normalizeUnderlying("127110"))
        assertEquals("sz128456", LookthroughSymbolNormalizer.normalizeUnderlying("128456"))
    }

    @Test
    fun `美股走统一 ticker 形态`() {
        assertEquals("usSPY", LookthroughSymbolNormalizer.normalizeUnderlying("SPY"))
        assertEquals("usAAPL", LookthroughSymbolNormalizer.normalizeUnderlying("aapl"))
    }

    @Test
    fun `市场标签复用 classifyCode 口径`() {
        assertEquals("A股·沪", LookthroughSymbolNormalizer.marketOf("sh600519"))
        assertEquals("A股·深", LookthroughSymbolNormalizer.marketOf("sz000858"))
        assertEquals("A股·京", LookthroughSymbolNormalizer.marketOf("bj430047"))
        assertEquals("场外基金", LookthroughSymbolNormalizer.marketOf("fund_110022"))
        assertEquals("港股", LookthroughSymbolNormalizer.marketOf("hk00700"))
        assertEquals("可转债·沪", LookthroughSymbolNormalizer.marketOf("sh110059"))
    }

    @Test
    fun `空输入返回空串`() {
        assertEquals("", LookthroughSymbolNormalizer.normalizeUnderlying(null))
        assertEquals("", LookthroughSymbolNormalizer.normalizeUnderlying("   "))
    }
}
