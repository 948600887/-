package com.example.stockdiary.network

import com.example.stockdiary.data.calculator.LookthroughSymbolNormalizer
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 持仓接口请求码回归（2026-12-18 真机 109 只全挂的第二个根因）。
 *
 * 调用链：ViewModel 传 `LookthroughSymbolNormalizer.normalizeFund(symbol)` 的归一键
 * （带 `fund_` 前缀）→ [FundHoldingAPI.requestFcode] 换成纯数字 → 接口 FCODE。
 * 接口对带前缀的代码会 `Success=true` 但 `fundStocks` 为空（静默空结果），
 * 所以「前缀必须被剥掉」是硬契约，用本测试钉死。
 */
class FundHoldingRequestFcodeTest {

    @Test
    fun `归一键带fund前缀时请求码剥成纯数字`() {
        // 真实链路：Asset.symbol = "fund_012350" → normalizeFund → 请求码必须纯数字
        val key = LookthroughSymbolNormalizer.normalizeFund("fund_012350")
        assertEquals("fund_012350", key)
        assertEquals("012350", FundHoldingAPI.requestFcode(key))
    }

    @Test
    fun `大小写与分隔符前缀也能剥成纯数字`() {
        assertEquals("519511", FundHoldingAPI.requestFcode("FUND_519511"))
        assertEquals("001323", FundHoldingAPI.requestFcode("fund-001323"))
    }

    @Test
    fun `已是纯数字或带市场前缀时原样保留`() {
        assertEquals("110022", FundHoldingAPI.requestFcode("110022"))
        assertEquals("sh600519", FundHoldingAPI.requestFcode("sh600519"))
    }
}
