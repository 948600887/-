package com.example.stockdiary.data.repository

import com.example.stockdiary.database.AssetType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

/**
 * 双源实测 → 决策（纯函数）的五种组合 + 边界。
 *
 * 判定规则的唯一原则是「**唯一命中**才改」：
 * - 只有一个源说「有」→ 改成那个源要的形态；
 * - 两个源都说「有」（真歧义）→ 不改，留用户决定；
 * - 两个源都说「没有」（代码本身无效）→ 不改，改了也是错；
 * - 有源**没查出来**且恰好挡住唯一结论 → 不改、不记守卫键，下次启动重试。
 *
 * 最后一条是这套判定的价值所在：把网络超时当成「查无」，就会把真基金判成无效代码；
 * 把超时当成「有」，就会把无效代码改成一只别的品种。两种都不能容忍。
 */
class AmbiguousSymbolProbeDecisionTest {

    private val hit = SourceProbe.Hit("有数据")
    private val miss = SourceProbe.Miss("查无")
    private val unknown = SourceProbe.Unknown("超时")

    private fun candidate(
        code: String,
        kind: AmbiguousSymbolKind = AmbiguousSymbolKind.MARKET_PREFIX_FUND_TYPE,
        name: String = "某场外基金"
    ) = AmbiguousSymbolCandidate(
        assetId = 1L,
        oldSymbol = "sz$code",
        code = code,
        name = name,
        kind = kind,
        staticGuessSymbol = "fund_$code",
        staticGuessType = AssetType.FUND
    )

    private fun decide(
        sh: SourceProbe = miss,
        sz: SourceProbe = miss,
        fund: SourceProbe = miss,
        code: String = "003537",
        kind: AmbiguousSymbolKind = AmbiguousSymbolKind.MARKET_PREFIX_FUND_TYPE,
        name: String = "某场外基金"
    ) = decideAmbiguousProbe(candidate(code, kind, name), sh, sz, fund)

    @Test
    fun 股票源唯一命中_sh有行情基金查无_改成sh加STOCK() {
        val decision = decide(sh = hit, sz = miss, fund = miss, code = "600519")
        assertTrue(decision is AmbiguousProbeDecision.Rewrite)
        decision as AmbiguousProbeDecision.Rewrite
        assertEquals("sh600519", decision.newSymbol)
        assertEquals(AssetType.STOCK, decision.newType)
    }

    @Test
    fun 股票源唯一命中_sz有行情基金查无_改成sz加STOCK() {
        val decision = decide(sh = miss, sz = hit, fund = miss, code = "003537")
        assertTrue(decision is AmbiguousProbeDecision.Rewrite)
        decision as AmbiguousProbeDecision.Rewrite
        assertEquals("sz003537", decision.newSymbol)
        assertEquals(AssetType.STOCK, decision.newType)
    }

    @Test
    fun 基金源唯一命中_股票两所都查无_改成fund加FUND() {
        val decision = decide(sh = miss, sz = miss, fund = hit, code = "003537")
        assertTrue(decision is AmbiguousProbeDecision.Rewrite)
        decision as AmbiguousProbeDecision.Rewrite
        assertEquals("fund_003537", decision.newSymbol)
        assertEquals(AssetType.FUND, decision.newType)
    }

    @Test
    fun 双命中_不改() {
        val decision = decide(sh = hit, sz = miss, fund = hit)
        assertTrue("股票与基金都有这只代码，是真歧义", decision is AmbiguousProbeDecision.BothHit)
    }

    @Test
    fun 双查无_不改() {
        val decision = decide()
        assertTrue("两个源都没有这个代码，改了也是错", decision is AmbiguousProbeDecision.NeitherHit)
    }

    @Test
    fun 基金源未定_不改且不记结论() {
        val decision = decide(sh = hit, sz = miss, fund = unknown)
        assertTrue(
            "基金源没查出来就分不清「唯一命中」与「双命中」",
            decision is AmbiguousProbeDecision.Inconclusive
        )
    }

    @Test
    fun 股票源未定挡住基金命中结论时也不改() {
        val decision = decide(sh = unknown, sz = miss, fund = hit)
        assertTrue(decision is AmbiguousProbeDecision.Inconclusive)
    }

    @Test
    fun 一个股票源未定但另一个已命中_结论仍然确定() {
        // sh 超时与「这是深市股票」无关：sz 有行情 + 基金查无，已经足以判定。
        // 若因为一个无关的沪市超时放弃，这只资产就永远修不掉了。
        val decision = decide(sh = unknown, sz = hit, fund = miss, code = "003537")
        assertTrue(decision is AmbiguousProbeDecision.Rewrite)
        decision as AmbiguousProbeDecision.Rewrite
        assertEquals("sz003537", decision.newSymbol)
        assertEquals(AssetType.STOCK, decision.newType)
    }

    @Test
    fun 基金命中且两个股票源都未定_不改() {
        val decision = decide(sh = unknown, sz = unknown, fund = hit)
        assertTrue(decision is AmbiguousProbeDecision.Inconclusive)
    }

    @Test
    fun 三个源全未定_不改() {
        assertTrue(decide(sh = unknown, sz = unknown, fund = unknown) is AmbiguousProbeDecision.Inconclusive)
    }

    @Test
    fun 证据串三种状态齐全_便于从诊断里还原判定() {
        val decision = decide(sh = hit, sz = miss, fund = unknown) as AmbiguousProbeDecision.Inconclusive
        assertTrue(decision.evidence.contains("sh=命中"))
        assertTrue(decision.evidence.contains("sz=查无"))
        assertTrue(decision.evidence.contains("fund=未定"))
    }

    // ---- 名称证据：只否决、不肯定 -------------------------------------------

    @Test
    fun fund加债号段且名称无转债证据时_股票源唯一命中也不改() {
        // 真基金 fund_110022（易方达消费）与污染形态 fund_110059（浦发转债）号段相同：
        // 基金源一时查无 + 沪市有行情，若照双源结论改，真基金就被改成沪市转债了
        val decision = decide(
            sh = hit,
            sz = miss,
            fund = miss,
            code = "110022",
            kind = AmbiguousSymbolKind.FUND_MARKER_ON_BOND_RANGE,
            name = "易方达消费行业"
        )
        assertTrue(
            "名称无「转债」证据必须否决股票源改写",
            decision is AmbiguousProbeDecision.StockHitWithoutNameEvidence
        )
    }

    @Test
    fun fund加债号段且名称含转债时_唯一命中才改() {
        val decision = decide(
            sh = hit,
            sz = miss,
            fund = miss,
            code = "110059",
            kind = AmbiguousSymbolKind.FUND_MARKER_ON_BOND_RANGE,
            name = "浦发转债"
        )
        assertTrue(decision is AmbiguousProbeDecision.Rewrite)
        decision as AmbiguousProbeDecision.Rewrite
        assertEquals("sh110059", decision.newSymbol)
        assertEquals(AssetType.STOCK, decision.newType)
    }

    @Test
    fun 名称含转债但不是唯一命中时仍然不改() {
        // 名称证据只是**否决**项，不是肯定项：双命中 / 双查无 仍按原规则处理
        val both = decide(
            sh = hit,
            sz = miss,
            fund = hit,
            code = "110059",
            kind = AmbiguousSymbolKind.FUND_MARKER_ON_BOND_RANGE,
            name = "浦发转债"
        )
        assertTrue(both is AmbiguousProbeDecision.BothHit)

        val neither = decide(
            sh = miss,
            sz = miss,
            fund = miss,
            code = "110059",
            kind = AmbiguousSymbolKind.FUND_MARKER_ON_BOND_RANGE,
            name = "浦发转债"
        )
        assertTrue(neither is AmbiguousProbeDecision.NeitherHit)
    }

    @Test
    fun 沪深两市都命中时静默按sh处理_这是刻意的顺序() {
        // 127110 这类债号段在沪深两市都有盘，可能真正的双命中（不是「股票 vs 基金」那种歧义）。
        // 判定固定先 sh 后 sz：同一份数据每次出同一个结论，可复现、可 grep；
        // 顺序写死在 decideAmbiguousProbe 的 stockHitPrefix 里（KDoc 已注明刻意）。
        val decision = decide(sh = hit, sz = hit, fund = miss, code = "127110") as AmbiguousProbeDecision.Rewrite
        assertEquals("两市都命中时静默取 sh，不随机、不猜「更可能」的那一个", "sh127110", decision.newSymbol)
        assertEquals(AssetType.STOCK, decision.newType)
    }

    @Test
    fun 两市都命中时若名称含转债也不改变顺序() {
        // 名称证据只否决「股票源唯一命中 → 改成转债」，不参与两市先后顺序
        val decision = decide(
            sh = hit,
            sz = hit,
            fund = miss,
            code = "110059",
            kind = AmbiguousSymbolKind.FUND_MARKER_ON_BOND_RANGE,
            name = "浦发转债"
        ) as AmbiguousProbeDecision.Rewrite
        assertEquals("sh110059", decision.newSymbol)
        assertEquals(AssetType.STOCK, decision.newType)
    }


    @Test
    fun 名称证据不约束市场前缀型候选() {
        // sz003537 + FUND 的矛盾与债号段无关，名称不参与判定
        val decision = decide(
            sh = miss,
            sz = hit,
            fund = miss,
            code = "003537",
            kind = AmbiguousSymbolKind.MARKET_PREFIX_FUND_TYPE,
            name = "随便什么名字"
        )
        assertTrue(decision is AmbiguousProbeDecision.Rewrite)
    }

    // ---- 详情页提示：已落定的结论必须能翻译成用户看得懂的一行 -------------------

    @Test
    fun 双查无与双命中各自翻译成不同的一句中文_其它结论不提示() {
        assertEquals(
            "代码在股票源与基金源都查不到，请核对该代码是否正确",
            ambiguousProbeHint(AmbiguousSymbolProbe.REASON_NEITHER_HIT)
        )
        assertEquals(
            "该代码在股票源与基金源都能查到（存在歧义），已保留当前品种，请到编辑页确认",
            ambiguousProbeHint(AmbiguousSymbolProbe.REASON_BOTH_HIT)
        )
        // 已改写成功的资产不需要提示（价格已经能正常更新）；没有结论也不提示
        assertEquals(null, ambiguousProbeHint(AmbiguousSymbolProbe.REASON_REWRITE))
        assertEquals(null, ambiguousProbeHint(AmbiguousSymbolProbe.REASON_UNCHANGED))
        assertEquals(null, ambiguousProbeHint(null))
    }

    @Test
    fun 名称证据判定是纯函数_只认转债两个字() {
        assertTrue(hasBondNameEvidence("浦发转债"))
        assertTrue(hasBondNameEvidence("广核转债A"))
        assertFalse(hasBondNameEvidence("易方达消费行业"))
        assertFalse(hasBondNameEvidence(""))                      // 空名不构成证据
        assertFalse(hasBondNameEvidence("可转换公司债券"))          // 只认「转债」，不做同义扩展
    }

    @Test
    fun 超时与网络错误一律归未定() {
        assertEquals(ProbeFailureKind.UNKNOWN, classifyProbeFailure(SocketTimeoutException("timeout")))
        assertEquals(ProbeFailureKind.UNKNOWN, classifyProbeFailure(UnknownHostException("api.example.com")))
        assertEquals(ProbeFailureKind.UNKNOWN, classifyProbeFailure(IOException("Bad Gateway")))
        assertEquals(ProbeFailureKind.UNKNOWN, classifyProbeFailure(IOException("HTTP 503")))
        assertEquals(ProbeFailureKind.UNKNOWN, classifyProbeFailure(null))
    }

    @Test
    fun 符号级失败才归查无() {
        // 股票源原文
        assertEquals(
            ProbeFailureKind.MISS,
            classifyProbeFailure(IOException("未获取到股票数据，请检查股票代码"))
        )
        // 基金源原文：天天基金与东财都没这只代码
        assertEquals(ProbeFailureKind.MISS, classifyProbeFailure(Exception("未找到基金数据")))
        assertEquals(ProbeFailureKind.MISS, classifyProbeFailure(Exception("基金数据获取失败")))
        assertEquals(ProbeFailureKind.MISS, classifyProbeFailure(IOException("代码不存在")))
    }

    @Test
    fun 与符号无关的文案不得误判成查无() {
        // 成交额里的 403、行情为空的泛指错误：都不是「本源没有这个代码」
        assertEquals(ProbeFailureKind.UNKNOWN, classifyProbeFailure(IOException("成交额 14035 元")))
        assertEquals(ProbeFailureKind.UNKNOWN, classifyProbeFailure(IOException("数据解析失败")))
    }
}
