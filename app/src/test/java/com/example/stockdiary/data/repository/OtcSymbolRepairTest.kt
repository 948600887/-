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
    fun 纯数字转债权段的历史数据仍先按旧规则归一场外形态() {
        // 这是启动时的历史数据修复路径，不是新增录入：老库里按 12xxxx 落成纯数字的
        // 127110 先归一成 fund_127110，再由 computeConvertibleBondSymbolRepairs
        // （深市段无需名称证据）修回 sz127110。新增录入现在直接归一成 sz127110。
        val plan = computeOtcSymbolRepairs(listOf(asset(1L, "127110", type = AssetType.FUND)))
        assertEquals(mapOf(1L to OtcSymbolFix("fund_127110", AssetType.FUND)), plan.updates)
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
    fun 被污染的可转债修回市场前缀并校正为股票() {
        val plan = computeConvertibleBondSymbolRepairs(
            listOf(
                pollutedBond(1L, "fund_127110", "广核转债"),
                pollutedBond(2L, "fund_110059", "浦发转债"),
                // 深市 127 段无真基金冲突，名称里没有「转债」也要修回场内形态
                pollutedBond(3L, "fund_128456", "某资产")
            )
        )
        assertEquals(
            mapOf(
                1L to ConvertibleBondSymbolFix("sz127110", AssetType.STOCK),
                2L to ConvertibleBondSymbolFix("sh110059", AssetType.STOCK),
                3L to ConvertibleBondSymbolFix("sz128456", AssetType.STOCK)
            ),
            plan.updates
        )
        assertTrue(plan.skipped.isEmpty())
    }

    @Test
    fun 真场外基金110022不被当成污染的可转债() {
        // 110022（易方达消费）与 110059（浦发转债）同在 110xxx：没有「转债」名称证据
        // 就绝不能动 fund_110022，否则 39564cbd 的取价修复立刻回归
        val plan = computeConvertibleBondSymbolRepairs(
            listOf(
                pollutedBond(1L, "fund_110022", "易方达消费行业股票"),
                pollutedBond(2L, "fund_100038", "富国天惠成长混合"),
                pollutedBond(3L, "fund_121003", "华夏成长混合")
            )
        )
        assertTrue(plan.updates.isEmpty())
        assertTrue(plan.skipped.isEmpty())
    }

    @Test
    fun 规范形态已存在时跳过污染条目_不覆盖() {
        val plan = computeConvertibleBondSymbolRepairs(
            listOf(
                pollutedBond(1L, "fund_127110", "广核转债"),
                asset(2L, "sz127110", type = AssetType.STOCK)
            )
        )
        assertTrue(plan.updates.isEmpty())
        assertEquals(listOf(1L), plan.skipped)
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
    fun 沪市转债权段无名称证据时不动_幂等() {
        val plan = computeConvertibleBondTypeRepairs(
            listOf(
                asset(1L, "sh110059"),                                  // 名字无「转债」→ 保护真基金
                asset(2L, "sz127110", type = AssetType.STOCK)
            )
        )
        assertTrue(plan.updates.isEmpty())
    }

    // ---------- fund_ 前缀 + 类型错配修复 ----------

    @Test
    fun fund前缀的类型错配改回FUND_已是FUND与其它的不动() {
        val plan = computeFundPrefixTypeRepairs(
            listOf(
                asset(1L, "fund_004502", type = AssetType.STOCK),   // 旧版只改 symbol 的产物 → FUND
                asset(2L, "fund_110022", type = AssetType.STOCK).copy(name = "易方达消费行业股票"), // 沪市无「转债」证据按真基金 → FUND
                asset(3L, "fund_004503", type = AssetType.FUND),    // 本来就对
                asset(4L, "sz007467", type = AssetType.STOCK)       // 无 fund_ 前缀，交给场外归一
            )
        )
        assertEquals(mapOf(1L to AssetType.FUND, 2L to AssetType.FUND), plan.updates)
    }

    @Test
    fun fund前缀的明确可转债污染不纠成FUND() {
        // 深市 123/127/128 无真基金；沪市要求「转债」名称证据。目标类型是 STOCK，
        // 必须留给两项 CB 修复，不能被这里纠成 FUND
        val plan = computeFundPrefixTypeRepairs(
            listOf(
                asset(1L, "fund_127110", type = AssetType.STOCK).copy(name = "广核转债"),
                asset(2L, "fund_128456", type = AssetType.STOCK).copy(name = "某资产"),
                asset(3L, "fund_110059", type = AssetType.STOCK).copy(name = "浦发转债")
            )
        )
        assertTrue(plan.updates.isEmpty())
    }
}
