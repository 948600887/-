package com.example.stockdiary.data.calculator

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
        // 裸 ticker 本身以 US 开头时不能吞掉 US：与真实 B/O/A 不得撞同一归一键
        assertEquals("usUSB", LookthroughSymbolNormalizer.normalizeUnderlying("USB"))
        assertEquals("usUSO", LookthroughSymbolNormalizer.normalizeUnderlying("USO"))
        assertEquals("usUSB", LookthroughSymbolNormalizer.normalizeUnderlying("USB", "105"))
        assertEquals("usO", LookthroughSymbolNormalizer.normalizeUnderlying("O"))
        assertFalse(
            LookthroughSymbolNormalizer.normalizeUnderlying("USO") ==
                LookthroughSymbolNormalizer.normalizeUnderlying("O")
        )
    }

    @Test
    fun `美股类别股 ticker 归一到 us 点分大写`() {
        // 自持与基金披露 / 代理权重表的类别股写法都归到同一个键 usBRK.B
        assertEquals("usBRK.B", LookthroughSymbolNormalizer.normalizeUnderlying("BRK.B"))
        assertEquals("usBRK.B", LookthroughSymbolNormalizer.normalizeUnderlying("BRK B"))
        assertEquals("usBRK.B", LookthroughSymbolNormalizer.normalizeUnderlying("BRK-B"))
        assertEquals("usBRK.B", LookthroughSymbolNormalizer.normalizeUnderlying("usBRK.B"))
        assertEquals("usBF.B", LookthroughSymbolNormalizer.normalizeUnderlying("BF B"))
        // 东财 marketid 形态（类别股用下划线）同样归到 us 点分
        assertEquals("usBRK.B", LookthroughSymbolNormalizer.normalizeUnderlying("105.BRK.B"))
        assertEquals("usBRK.B", LookthroughSymbolNormalizer.normalizeUnderlying("106.BRK_B"))
        assertEquals("美股", LookthroughSymbolNormalizer.marketOf("usBRK.B"))
    }

    @Test
    fun `LOF场内外同码在穿透层合并成同一个键`() {
        val keys = LookthroughSymbolNormalizer.canonicalFundKeys(
            listOf("fund_501312", "sh501312", "fund_110022", "159915")
        )

        // 同码合并，且组内优先保留场内前缀（IndexWeightCheckRunner 的场内优先依赖它）
        assertEquals("sh501312", keys["fund_501312"])
        assertEquals("sh501312", keys["sh501312"])
        // 6 位纯数字输入先经 normalizeFund，落成 sz159915 后原样保留
        assertEquals("sz159915", keys["sz159915"])
        // 不同代码不合并
        assertEquals("fund_110022", keys["fund_110022"])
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
    fun `东财 marketid 代码落独立命名空间`() {
        // 美股：105/106/107 + ticker → us 前缀；与裸 ticker 同键（基金持有 = 用户自持）
        assertEquals("usNVDA", LookthroughSymbolNormalizer.normalizeUnderlying("105.NVDA"))
        assertEquals("usAAPL", LookthroughSymbolNormalizer.normalizeUnderlying("105.AAPL"))
        assertEquals("usNVDA", LookthroughSymbolNormalizer.normalizeUnderlying("NVDA"))
        assertEquals("usBABA", LookthroughSymbolNormalizer.normalizeUnderlying("106.BABA"))
        // 港股：116/128 + 数字 → hk 前缀；与既有港股键一致
        assertEquals("hk00700", LookthroughSymbolNormalizer.normalizeUnderlying("116.00700"))
        assertEquals("hk00700", LookthroughSymbolNormalizer.normalizeUnderlying("128.700"))
        assertEquals("hk00700", LookthroughSymbolNormalizer.normalizeUnderlying("700"))
        // 沪深：marketid 只是行情前缀，剥掉后必须与 A 股自持同键
        assertEquals("sh600519", LookthroughSymbolNormalizer.normalizeUnderlying("1.600519"))
        assertEquals("sz300308", LookthroughSymbolNormalizer.normalizeUnderlying("0.300308"))
    }

    @Test
    fun `marketid 归并不污染 A 股六位键_反方向同样成立`() {
        // A 股六位绝不落 us/hk
        assertEquals("sh600519", LookthroughSymbolNormalizer.normalizeUnderlying("600519"))
        assertEquals("sz000001", LookthroughSymbolNormalizer.normalizeUnderlying("000001"))
        assertFalse(LookthroughSymbolNormalizer.normalizeUnderlying("600519").startsWith("us"))
        assertFalse(LookthroughSymbolNormalizer.normalizeUnderlying("000001").startsWith("hk"))
        // 美股 / 港股绝不落 sh/sz/bj/fund_
        assertFalse(LookthroughSymbolNormalizer.normalizeUnderlying("NVDA").startsWith("sh"))
        assertFalse(LookthroughSymbolNormalizer.normalizeUnderlying("105.NVDA").startsWith("sz"))
        assertFalse(LookthroughSymbolNormalizer.normalizeUnderlying("116.00700").startsWith("fund_"))
        // 归一键幂等：再喂回来不会二次加前缀
        assertEquals("usNVDA", LookthroughSymbolNormalizer.normalizeUnderlying("usNVDA"))
        assertEquals("hk00700", LookthroughSymbolNormalizer.normalizeUnderlying("hk00700"))
        assertEquals("sh600519", LookthroughSymbolNormalizer.normalizeUnderlying("sh600519"))
        // 认不出的 marketid 不硬猜成 A 股
        assertEquals("90.BK0475", LookthroughSymbolNormalizer.normalizeUnderlying("90.bk0475"))
    }

    @Test
    fun `跨境归一键的市场标签`() {
        assertEquals("美股", LookthroughSymbolNormalizer.marketOf("usNVDA"))
        assertEquals("港股", LookthroughSymbolNormalizer.marketOf("hk00700"))
    }

    @Test
    fun `空输入返回空串`() {
        assertEquals("", LookthroughSymbolNormalizer.normalizeUnderlying(null))
        assertEquals("", LookthroughSymbolNormalizer.normalizeUnderlying("   "))
    }
}
