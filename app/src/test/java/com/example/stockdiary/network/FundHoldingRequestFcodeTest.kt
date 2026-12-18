package com.example.stockdiary.network

import com.example.stockdiary.data.calculator.LookthroughSymbolNormalizer
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 持仓接口请求码回归（2026-12-18 真机 109 只全挂 + 穿透 43/109 后仍失败 11 只的根因）。
 *
 * 调用链：ViewModel 传 `LookthroughSymbolNormalizer.normalizeFund(symbol)` 的归一键
 * → [FundHoldingAPI.requestFcode] 换成 **6 位纯数字** → 接口 FCODE。
 * 归一键有两种形态：
 * - 场外基金 `fund_012350`（带 `fund_` 前缀）；
 * - 场内 ETF / LOF / REIT（`sh515080` / `sh508080` / `sz159915`）与被推成 sz 的场外基金
 *   （`sz000961`）——带 `sh/sz` 市场前缀。
 * 接口对两类前缀都会 `Success=true` 但 `Expansion` / `fundStocks` 为空（静默空结果），
 * 所以「两类前缀都必须被剥成纯数字」是硬契约，用本测试钉死。
 *
 * ⚠️ `sh600519` 在本函数里也会被剥成 `600519`：`requestFcode` 只服务基金持仓请求，
 * 这是**基金码**语义而非股票码语义，不要把这里当通用股票代码清洗器。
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
    fun `场内ETF与市场前缀归一键剥成6位纯数字`() {
        // 515080 全球芯片 / 508080 北京亦庄 REIT / 159915 创业板ETF / 000961 被推成 sz 的场外基金
        assertEquals("515080", FundHoldingAPI.requestFcode("sh515080"))
        assertEquals("508080", FundHoldingAPI.requestFcode("sh508080"))
        assertEquals("159915", FundHoldingAPI.requestFcode("sz159915"))
        assertEquals("000961", FundHoldingAPI.requestFcode("sz000961"))
        // 市场前缀大小写不敏感
        assertEquals("515080", FundHoldingAPI.requestFcode("SH515080"))
    }

    @Test
    fun `已是纯数字原样保留`() {
        assertEquals("110022", FundHoldingAPI.requestFcode("110022"))
        assertEquals("515080", FundHoldingAPI.requestFcode("515080"))
    }

    @Test
    fun `sh加6位数字按基金码语义剥成纯数字_不再原样保留`() {
        // 旧断言是「sh600519 原样保留」，但 requestFcode 只服务基金持仓请求：
        // sh515080 这类场内基金必须剥前缀，同形态的 sh600519 走同一规则 → 600519。
        assertEquals("600519", FundHoldingAPI.requestFcode("sh600519"))
    }

    @Test
    fun `非6位纯数字的市场前缀不误剥`() {
        assertEquals("shIBUSDT", FundHoldingAPI.requestFcode("shIBUSDT"))
        assertEquals("", FundHoldingAPI.requestFcode(""))
    }
}
