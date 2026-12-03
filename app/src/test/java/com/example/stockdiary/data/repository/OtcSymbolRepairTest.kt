package com.example.stockdiary.data.repository

import com.example.stockdiary.database.Asset
import com.example.stockdiary.database.AssetType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 场外基金 symbol 形态归一的纯函数回归。
 *
 * 重点是 [computeOtcSymbolRepairs]：把历史落库的纯数字形态（`004502`）改写成
 * `fund_` 形态（`fund_004502`），与 [com.example.stockdiary.utils.StockCodeManager.normalizeSymbol]
 * 之后的规范形态对齐；同时不能碰 LOF 场内外份额与老三板。
 */
class OtcSymbolRepairTest {

    private fun asset(id: Long, symbol: String, type: AssetType = AssetType.FUND) = Asset(
        id = id,
        name = symbol,
        type = type,
        symbol = symbol,
        account = "默认",
        balance = 1.0
    )

    @Test
    fun 纯数字场外基金改成fund形态_其它形态不动() {
        val assets = listOf(
            asset(1L, "004502"),       // → fund_004502（场外号段 004xxx-009xxx）
            asset(2L, "010000"),       // → fund_010000（01 开头开放式基金）
            asset(3L, "fund_004503"),  // 已是规范形态，不动
            asset(4L, "sz163415"),     // LOF 场内份额，不动
            asset(5L, "bj400264"),     // 老三板，号段不属场外，不动
            asset(6L, "600519")        // 股票（库里已规范化成 sh600519 形态），不动
        )
        val plan = computeOtcSymbolRepairs(assets)
        assertEquals(
            mapOf(
                1L to OtcSymbolFix("fund_004502", AssetType.FUND),
                2L to OtcSymbolFix("fund_010000", AssetType.FUND)
            ),
            plan.updates
        )
        assertTrue("无碰撞，skipped 应为空", plan.skipped.isEmpty())
    }

    @Test
    fun 规范形态已存在时跳过该条_不覆盖() {
        // 这正是 bug 的产物：库里同一只基金两条（004502 与 fund_004502）。
        // 自动合并持仓与成本需要用户确认，启动时不该偷偷做 —— 跳过并留日志
        val assets = listOf(
            asset(1L, "004502"),
            asset(2L, "fund_004502")
        )
        val plan = computeOtcSymbolRepairs(assets)
        assertTrue("不该自动合并", plan.updates.isEmpty())
        assertEquals(listOf(1L), plan.skipped)
    }

    @Test
    fun 幂等_已修过的库再跑一遍没有改动() {
        val repaired = listOf(
            asset(1L, "fund_004502"),
            asset(2L, "fund_010000")
        )
        val plan = computeOtcSymbolRepairs(repaired)
        assertTrue(plan.updates.isEmpty())
        assertTrue(plan.skipped.isEmpty())
    }

    @Test
    fun 带市场前缀的场外号段也要归一_类型同时纠回FUND() {
        // 早年被 classifyCode 误判成股票的场外基金可能存成带市场前缀的形态，
        // 类型也一样错成 STOCK；只改 symbol 会拿 fund_ 代码去问股票源
        val assets = listOf(asset(1L, "sz007467", type = AssetType.STOCK))
        val plan = computeOtcSymbolRepairs(assets)
        assertEquals(mapOf(1L to OtcSymbolFix("fund_007467", AssetType.FUND)), plan.updates)
    }

    @Test
    fun 带市场前缀可转债不改写成fund形态() {
        // 转债权段与场外基金号段数学上重叠，靠 sz/sh 前缀区分：
        // 这三只如果被改写成 fund_，就又回到天天基金查无此码、价格冻结的老路
        val assets = listOf(
            asset(1L, "sz127110", type = AssetType.FUND),
            asset(2L, "sh110059", type = AssetType.FUND),
            asset(3L, "sz123456", type = AssetType.FUND),
            asset(4L, "sz007467", type = AssetType.FUND)
        )
        val plan = computeOtcSymbolRepairs(assets)
        assertEquals(mapOf(4L to OtcSymbolFix("fund_007467", AssetType.FUND)), plan.updates)
        assertTrue(plan.skipped.isEmpty())
    }

    @Test
    fun 纯数字转债权段不再自动归一_留给用户确认() {
        // 撞码不再靠「123/127/128 没有真基金」去猜：纯数字 127110 可能真是同号场外基金，
        // 自动改写成 fund_ 会把真基金送去错误源。改为 skipped，启动修复累计 3 次后 WARN。
        val plan = computeOtcSymbolRepairs(listOf(asset(1L, "127110", type = AssetType.FUND)))
        assertTrue(plan.updates.isEmpty())
        assertEquals(listOf(1L), plan.skipped)
    }

    private fun pollutedBond(id: Long, symbol: String, name: String) = Asset(
        id = id,
        name = name,
        type = AssetType.FUND,
        symbol = symbol,
        account = "默认",
        balance = 1.0
    )

    @Test
    fun 被污染的fund形态可转债不再自动改_全部进入待确认清单() {
        // 删除「深市无真基金」与「名称含转债」两类猜测后，离线没有任何可靠证据
        // 区分 fund_127110（转债）与 fund_110022（真基金），一律交给编辑页确认。
        val plan = computeConvertibleBondSymbolRepairs(
            listOf(
                pollutedBond(1L, "fund_127110", "广核转债"),
                pollutedBond(2L, "fund_110059", "浦发转债"),
                pollutedBond(3L, "fund_128456", "某资产")
            )
        )
        assertTrue("不再自动改任何类型", plan.updates.isEmpty())
        assertEquals(listOf(1L, 2L, 3L), plan.skipped)
    }

    @Test
    fun 真场外基金与撞码形态都进入待确认清单_不自动改坏() {
        val plan = computeConvertibleBondSymbolRepairs(
            listOf(
                pollutedBond(1L, "fund_110022", "易方达消费行业股票"),
                pollutedBond(2L, "fund_100038", "富国天惠成长混合"),
                pollutedBond(3L, "fund_121003", "华夏成长混合")
            )
        )
        assertTrue("100038/121003 不在转债权段，根本不算候选", plan.updates.isEmpty())
        assertEquals("只有 110022 落在沪市转债权段，需要用户确认", listOf(1L), plan.skipped)
    }

    @Test
    fun 规范形态已存在时污染条目同样只登记不覆盖() {
        val plan = computeConvertibleBondSymbolRepairs(
            listOf(
                pollutedBond(1L, "fund_127110", "广核转债"),
                asset(2L, "sz127110", type = AssetType.STOCK)
            )
        )
        assertTrue(plan.updates.isEmpty())
        assertEquals("fund_127110 是撞码候选；sz127110 形态规范，不参与", listOf(1L), plan.skipped)
    }

    @Test
    fun 可转债修复幂等_已修过的库没有改动() {
        val plan = computeConvertibleBondSymbolRepairs(
            listOf(asset(1L, "sz127110", type = AssetType.STOCK))
        )
        assertTrue(plan.updates.isEmpty())
        assertTrue(plan.skipped.isEmpty())
    }

    // ---------- 存量「代码对、类型错」修复 ----------

    @Test
    fun 带市场前缀的可转债类型错配改回STOCK_真基金与纯数字不动() {
        val plan = computeConvertibleBondTypeRepairs(
            listOf(
                pollutedBond(1L, "sz127110", "广核转债"),               // 深市转债 + FUND → STOCK
                asset(2L, "fund_110022"),                               // 真场外基金 → 不动
                asset(3L, "127110"),                                    // 纯数字交给场外归一链路 → 不动
                asset(4L, "sz127110", type = AssetType.STOCK),          // 本来就对 → 不动
                asset(5L, "sh110059").copy(name = "浦发转债")           // 沪市 + 名称证据 → STOCK
            )
        )
        assertEquals(mapOf(1L to AssetType.STOCK, 5L to AssetType.STOCK), plan.updates)
    }

    @Test
    fun 沪市转债权段按市场前缀纠类型_不再依赖名称证据() {
        // sh/sz 前缀本身就是场内形态的显式证据；名称可被用户随意改，不能当证据。
        val plan = computeConvertibleBondTypeRepairs(
            listOf(
                asset(1L, "sh110059"),
                asset(2L, "sz127110", type = AssetType.STOCK)
            )
        )
        assertEquals(mapOf(1L to AssetType.STOCK), plan.updates)
    }

    // ---------- fund_ 前缀 + 类型错配修复 ----------

    @Test
    fun fund前缀的非撞码类型错配改回FUND_撞码留待确认() {
        val plan = computeFundPrefixTypeRepairs(
            listOf(
                asset(1L, "fund_004502", type = AssetType.STOCK),   // 旧版只改 symbol 的产物 → FUND
                asset(2L, "fund_110022", type = AssetType.STOCK).copy(name = "易方达消费行业股票"), // 撞码 → 待确认
                asset(3L, "fund_004503", type = AssetType.FUND),    // 本来就对
                asset(4L, "sz007467", type = AssetType.STOCK)       // 无 fund_ 前缀，交给场外归一
            )
        )
        assertEquals(mapOf(1L to AssetType.FUND), plan.updates)
        assertEquals(listOf(2L), plan.skipped)
    }

    @Test
    fun fund前缀撞码一律不纠类型_交给用户确认() {
        val plan = computeFundPrefixTypeRepairs(
            listOf(
                asset(1L, "fund_127110", type = AssetType.STOCK).copy(name = "广核转债"),
                asset(2L, "fund_128456", type = AssetType.STOCK).copy(name = "某资产"),
                asset(3L, "fund_110059", type = AssetType.STOCK).copy(name = "浦发转债")
            )
        )
        assertTrue(plan.updates.isEmpty())
        assertEquals(listOf(1L, 2L, 3L), plan.skipped)
    }

    @Test
    fun sz前缀的场外基金改成fund形态_场内基金与转债不动() {
        val plan = computeSzPrefixedFundRepairs(
            listOf(
                asset(1L, "sz003537"),                    // → fund_003537（诊断里的坏形态）
                asset(2L, "sz003316"),                    // → fund_003316
                asset(3L, "sz163415"),                    // LOF 场内份额，不动
                asset(4L, "sz127110"),                    // 可转债，不动
                asset(5L, "sz000001", type = AssetType.STOCK), // 股票，不看
                asset(6L, "sz007467")                     // 6 位基金，改
            )
        )
        assertEquals(
            mapOf(
                1L to SzPrefixedFundFix("fund_003537", AssetType.FUND),
                2L to SzPrefixedFundFix("fund_003316", AssetType.FUND),
                6L to SzPrefixedFundFix("fund_007467", AssetType.FUND)
            ),
            plan.updates
        )
        assertTrue(plan.skipped.isEmpty())
    }

    @Test
    fun sz前缀基金撞码时跳过_不自动合并() {
        val plan = computeSzPrefixedFundRepairs(
            listOf(
                asset(1L, "sz003537"),
                asset(2L, "fund_003537")
            )
        )
        assertTrue(plan.updates.isEmpty())
        assertEquals(listOf(1L), plan.skipped)
    }
}
