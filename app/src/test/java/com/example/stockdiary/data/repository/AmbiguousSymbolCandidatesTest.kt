package com.example.stockdiary.data.repository

import com.example.stockdiary.database.Asset
import com.example.stockdiary.database.AssetType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 歧义符号候选识别（纯函数）的回归。
 *
 * 这个函数决定「哪些资产值得花一次网络预算去实测」。两条要求方向相反，都要钉死：
 * 1. **必须**收进真机证据里的那三个失败标的（`fund_127110` / `sz003537` / `sz003316`），
 *    否则本任务修不掉任何东西；
 * 2. **不能**收进形态本就正确的股票 / ETF / LOF / 场内基金 / 场外基金 ——
 *    每多收一个就多三次网络请求，启动期预算是硬约束。
 */
class AmbiguousSymbolCandidatesTest {

    private fun asset(
        id: Long,
        symbol: String?,
        type: AssetType = AssetType.FUND,
        name: String = symbol ?: ""
    ) = Asset(
        id = id,
        name = name,
        type = type,
        symbol = symbol,
        account = "默认",
        balance = 1.0
    )

    @Test
    fun 真机三个失败标的全部进候选() {
        val assets = listOf(
            asset(1L, "fund_127110", AssetType.STOCK, "广核转债"),
            asset(2L, "sz003537", AssetType.FUND),
            asset(3L, "sz003316", AssetType.FUND)
        )
        val candidates = computeAmbiguousSymbolCandidates(assets)
        assertEquals(listOf(1L, 2L, 3L), candidates.map { it.assetId })
        assertEquals(
            AmbiguousSymbolKind.FUND_MARKER_ON_BOND_RANGE,
            candidates[0].kind
        )
        assertEquals(
            AmbiguousSymbolKind.MARKET_PREFIX_FUND_TYPE,
            candidates[1].kind
        )
        assertEquals("sz003537", candidates[1].oldSymbol)
        assertEquals("003537", candidates[1].code)
        assertEquals("003316", candidates[2].code)
    }

    @Test
    fun fund下划线加六位可转债权段是候选_拟定形态只是诊断提示() {
        val candidates = computeAmbiguousSymbolCandidates(
            listOf(
                asset(1L, "fund_127110"),   // 深市 127 段
                asset(2L, "fund_110059"),   // 沪市 110 段
                asset(3L, "fund-123456")    // 分隔符变体同样算
            )
        )
        assertEquals(3, candidates.size)
        // 旧号段表的猜测：127 / 123 按 sz，110 按 sh —— 仅诊断用，不落库
        assertEquals("sz127110", candidates[0].staticGuessSymbol)
        assertEquals(AssetType.STOCK, candidates[0].staticGuessType)
        assertEquals("sh110059", candidates[1].staticGuessSymbol)
        assertEquals("sz123456", candidates[2].staticGuessSymbol)
        assertEquals("123456", candidates[2].code)
    }

    @Test
    fun 带市场前缀的场外号段是候选() {
        val candidates = computeAmbiguousSymbolCandidates(
            listOf(
                asset(1L, "sz012345"),                  // 01 开头开放式基金带了 sz 前缀
                asset(2L, "sh110022", AssetType.STOCK)  // type=STOCK：没有类型矛盾，不入选
            )
        )
        assertEquals(listOf(1L), candidates.map { it.assetId })
        assertEquals("fund_012345", candidates[0].staticGuessSymbol)
        assertEquals("012345", candidates[0].code)
    }

    @Test
    fun 形态正确的品种不得进候选() {
        val assets = listOf(
            asset(1L, "sh600519", AssetType.STOCK, "贵州茅台"),
            asset(2L, "sz000001", AssetType.STOCK, "平安银行"),
            asset(3L, "sh510300", AssetType.FUND, "沪深300ETF"),
            asset(4L, "sz159919", AssetType.FUND, "300ETF"),
            asset(5L, "sz161725", AssetType.FUND, "招商中证白酒"),
            asset(6L, "sh501050", AssetType.FUND, "华夏上证50AH"),
            asset(7L, "fund_004502", AssetType.FUND, "某场外基金"),
            asset(8L, "fund_400030", AssetType.STOCK, "东方添益债券"),
            asset(9L, "sz127110", AssetType.STOCK, "广核转债"),
            asset(10L, "sz163415", AssetType.FUND, "兴全商业模式"),
            asset(11L, "sh588000", AssetType.FUND, "科创50ETF"),
            asset(12L, "bj400030", AssetType.FUND, "老三板")
        )
        assertTrue(
            "形态正确的品种不该进候选：${computeAmbiguousSymbolCandidates(assets)}",
            computeAmbiguousSymbolCandidates(assets).isEmpty()
        )
    }

    @Test
    fun 转债权段里的真基金也是候选_只有实测能判() {
        // fund_110022 是易方达消费行业（真基金），fund_110059 是浦发转债（被污染）：
        // 两者**号段完全一样**，离线怎么判都会错一半。所以这类必须靠实测 ——
        // 真基金会得到「基金源唯一命中 → 结论与现状一致」，不写库，且记结论后不再探测。
        val candidates = computeAmbiguousSymbolCandidates(
            listOf(
                asset(1L, "fund_110022", AssetType.FUND, "易方达消费行业"),
                asset(2L, "fund_110059", AssetType.STOCK, "浦发转债")
            )
        )
        assertEquals(listOf(1L, 2L), candidates.map { it.assetId })
        assertTrue(candidates.all { it.kind == AmbiguousSymbolKind.FUND_MARKER_ON_BOND_RANGE })
    }

    @Test
    fun 空符号与非法形态不进候选() {
        val assets = listOf(
            asset(1L, null),
            asset(2L, ""),
            asset(3L, "   "),
            asset(4L, "sh60051", AssetType.FUND),       // 5 位
            asset(5L, "sz600519A", AssetType.FUND),     // 含字母
            asset(6L, "usSPY", AssetType.FUND),
            asset(7L, "fund_1271100")                   // 7 位
        )
        assertTrue(computeAmbiguousSymbolCandidates(assets).isEmpty())
    }

    @Test
    fun 幂等_同一输入两次结果完全一致() {
        val assets = listOf(
            asset(5L, "fund_127110"),
            asset(3L, "sz003537"),
            asset(9L, "sh600519", AssetType.STOCK)
        )
        assertEquals(
            computeAmbiguousSymbolCandidates(assets),
            computeAmbiguousSymbolCandidates(assets)
        )
    }

    @Test
    fun 候选上限十个_超出部分截断() {
        // 6 位代码：350001~350015，都不在场内基金号段，type=FUND + sz 前缀 → 全部是候选
        val assets = (1L..15L).map { asset(it, "sz" + (350_000L + it)) }
        val candidates = computeAmbiguousSymbolCandidates(assets)
        assertEquals(MAX_AMBIGUOUS_PROBE_CANDIDATES, candidates.size)
        assertEquals(10, candidates.size)
        // 按 id 升序截断：最老的资产先修
        assertEquals((1L..10L).toList(), candidates.map { it.assetId })
    }

    @Test
    fun 最近同步失败的资产排前面_但只有它不改变入选资格() {
        val assets = listOf(
            asset(1L, "fund_127110"),
            asset(2L, "sz003537"),
            asset(3L, "sz003316")
        )
        val ordered = computeAmbiguousSymbolCandidates(assets, failedAssetIds = setOf(3L))
        assertEquals(listOf(3L, 1L, 2L), ordered.map { it.assetId })

        // 失败记录只排序、不新增：没失败的候选仍然全部在列
        assertEquals(3, ordered.size)
        assertTrue(
            "没有失败记录的资产也必须入选（静态歧义是唯一入选判据）",
            computeAmbiguousSymbolCandidates(assets, failedAssetIds = emptySet()).size == 3
        )
    }

    @Test
    fun limit为零时不返回任何候选() {
        val assets = listOf(asset(1L, "fund_127110"))
        assertTrue(computeAmbiguousSymbolCandidates(assets, limit = 0).isEmpty())
    }

    @Test
    fun 名称随候选透传_供判定做转债证据否决() {
        // fund_110022 与 fund_110059 号段相同，只有名称能区分真基金与污染转债，
        // 所以候选必须把名称带到判定层（不要在判定时回库再查一次）
        val candidates = computeAmbiguousSymbolCandidates(
            listOf(
                asset(1L, "fund_110022", AssetType.FUND, "易方达消费行业"),
                asset(2L, "fund_110059", AssetType.STOCK, "浦发转债")
            )
        )
        assertEquals(listOf("易方达消费行业", "浦发转债"), candidates.map { it.name })
    }

    @Test
    fun 已结算的资产在截断之前被排除_不会饿死后面的候选() {
        // 饥饿：11 条候选、id 1..10 已判结论。若先 take(10) 再过滤，本轮返回空，
        // id 11 永远探不到。excludeAssetIds 是入参，在 take(limit) 之前生效。
        val assets = (1L..11L).map { asset(it, "sz" + (350_000L + it)) }
        val candidates = computeAmbiguousSymbolCandidates(
            assets = assets,
            excludeAssetIds = (1L..10L).toSet()
        )
        assertEquals(listOf(11L), candidates.map { it.assetId })
    }

    @Test
    fun 排除集不占用上限名额() {
        // 12 条候选，排除 1、2 之后仍然要返回满 10 个（3..12），而不是只剩 8 个
        val assets = (1L..12L).map { asset(it, "sz" + (350_000L + it)) }
        val candidates = computeAmbiguousSymbolCandidates(
            assets = assets,
            excludeAssetIds = setOf(1L, 2L)
        )
        assertEquals(MAX_AMBIGUOUS_PROBE_CANDIDATES, candidates.size)
        assertEquals((3L..12L).toList(), candidates.map { it.assetId })
    }
}
