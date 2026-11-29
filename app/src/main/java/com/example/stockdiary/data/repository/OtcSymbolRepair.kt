package com.example.stockdiary.data.repository

import com.example.stockdiary.database.Asset
import com.example.stockdiary.database.AssetType
import com.example.stockdiary.utils.StockCodeManager

/**
 * 一次性修复「同一只场外基金在库里存成两种形态」的历史数据。
 *
 * ## 背景
 *
 * [StockCodeManager.normalizeSymbol] 从前对场外号段的纯数字代码**原样返回**
 * （`004502`），而基金E账户导入与基金持仓截图一律拼 `fund_` 前缀（`fund_004502`）。
 * 两种形态 [StockCodeManager.isOTCFund] 都认，但字符串不相等 —— 快照对齐按 symbol
 * 精确分组，于是同一只基金被判成两只：落两条资产、持仓翻倍，还分别显示在「场内/
 * 场外」两个分组里（持仓页按前缀分市场）。
 *
 * 现在 normalizeSymbol 统一落成 `fund_` 形态，**新数据不会再分裂**；这里修的是
 * 已经按纯数字落库的历史数据。
 *
 * ## 修复规则
 *
 * 对 symbol 的 6 位纯数字属于场外号段（[StockCodeManager.isOTCFundCode]）且尚未带
 * `fund_` 前缀的资产，改写为 `fund_` + 纯码，并把 type 一并纠为 FUND：取价是按
 * type 分派的（`AssetSyncManager`），只改 symbol 不改 type 会拿基金代码去问股票源，
 * 资产永久取不到价（与转债「代码对、类型错」的死锁同类）。
 * 同时把它在 dividend / transactions 表里的 symbol 一起改过去，否则分红与交易
 * 流水会因为 symbol 对不上而整段失联。
 *
 * ### 碰撞保护
 *
 * 若规范形态已被另一条资产占用（说明用户库里已经同时存在两种形态 —— 正是这个 bug
 * 的产物），**跳过**该条：不覆盖、不合并（合并持仓与成本需要用户确认，不该在启动
 * 时偷偷做），记一条警告留给用户手工处理。
 *
 * ## 幂等 & 纯函数
 *
 * 本函数是纯函数：输出只取决于入参，便于单测，也保证 repair 幂等 —— 已修过的库
 * 再跑一遍，[OtcSymbolRepairPlan.updates] 为空。
 */
fun computeOtcSymbolRepairs(assets: List<Asset>): OtcSymbolRepairPlan {
    // 库里现有 symbol 全集，用于碰撞检测（同一遍内复用，避免链式改名误判）
    val existingSymbols = assets.mapNotNull { it.symbol }.toSet()
    val updates = linkedMapOf<Long, OtcSymbolFix>()
    val skipped = mutableListOf<Long>()

    for (asset in assets) {
        val symbol = asset.symbol ?: continue
        // 带 sh/sz 前缀的可转债与场外号段在数学上重叠（127110 / 110059），
        // 但它是场内品种：绝不能被改写成 fund_ 形态，否则又走回天天基金查无此码。
        // 纯数字转债权段不带市场前缀，仍按旧号段规则归一场外（39564cbd 的三个真基金）。
        if (StockCodeManager.isConvertibleBond(symbol)) continue
        // 已经是规范（或显式标记）形态的不用动
        if (StockCodeManager.hasFundPrefix(symbol)) continue
        val pure = StockCodeManager.extractDigits(symbol)
        // 只有号段明确属于场外的才改：LOF 的场内外份额（sz163415 / fund_163415）
        // 与老三板（400030 既是场外基金号段也是退市股票号段）刻意保持两态
        if (pure.length != 6 || !StockCodeManager.isOTCFundCode(pure)) continue
        val canonical = StockCodeManager.FUND_PREFIX + pure
        if (canonical == symbol) continue
        // 碰撞：规范形态已被另一条资产占用 → 跳过，绝不覆盖、不丢数据
        if (existingSymbols.contains(canonical)) {
            skipped.add(asset.id)
            continue
        }
        updates[asset.id] = OtcSymbolFix(canonical, AssetType.FUND)
    }
    return OtcSymbolRepairPlan(updates = updates, skipped = skipped)
}

/** 一条场外基金归一要改成的目标值：symbol 与 type 必须一起改，否则取价按 type 分派会失败。 */
data class OtcSymbolFix(val symbol: String, val type: AssetType)

/**
 * [computeOtcSymbolRepairs] 的产出。
 *
 * @param updates 需要改 symbol + type 的资产 id → 修正值
 * @param skipped 因规范形态已被占用而跳过的资产 id（不覆盖、不丢数据）
 */
data class OtcSymbolRepairPlan(
    val updates: Map<Long, OtcSymbolFix>,
    val skipped: List<Long>
)

/**
 * [AssetRepository.repairOtcSymbolForms] 的产出摘要，便于日志与测试断言。
 *
 * @param updated  实际改了 symbol 的条数
 * @param skipped  因碰撞被跳过的条数
 * @param alreadyDone 本次是否因 SharedPreferences 守卫而直接跳过（true 表示以前已修过）
 */
data class OtcRepairSummary(
    val updated: Int,
    val skipped: Int,
    val alreadyDone: Boolean
)

/** 沪市可转债权段；其余转债权段（123/127/128）在深市。号段统一由 StockCodeManager 持有。 */
private val SH_CONVERTIBLE_BOND_PREFIXES = StockCodeManager.SH_CONVERTIBLE_BOND_PREFIXES
private val SZ_CONVERTIBLE_BOND_PREFIXES = StockCodeManager.PURE_DIGIT_CONVERTIBLE_BOND_PREFIXES

/**
 * 一条被误写成场外形态的可转债要改回的值。
 *
 * @param symbol 带市场前缀的规范形态（`sz127110` / `sh110059`）
 * @param type 场内品种按股票口径同步与分红
 */
data class ConvertibleBondSymbolFix(val symbol: String, val type: AssetType)

/**
 * [computeConvertibleBondSymbolRepairs] 的产出。
 *
 * @param updates 需要改 symbol + type 的资产 id → 修正值
 * @param skipped 因规范形态已被另一条资产占用而跳过的 id（不覆盖、不丢数据）
 */
data class ConvertibleBondSymbolRepairPlan(
    val updates: Map<Long, ConvertibleBondSymbolFix>,
    val skipped: List<Long>
)

/**
 * 一次性修复被旧版 OtcSymbolRepair / normalizeSymbol 误写成 `fund_` 的可转债。
 *
 * ## 为什么需要证据才动手
 *
 * 可转债权段与真场外基金号段在数学上重叠：`fund_110022` 是易方达消费（真基金），
 * `fund_110059` 是浦发转债（被污染）。纯数字无法区分，因此：
 * - 123/127/128 段没有已知真场外基金，凡是 `fund_` 形态就判为污染；
 * - 110/111/113/118 段还要求资产名称含「转债」，避免把 110022 这类真基金改成股票。
 *
 * 这不是运行时猜源，只是修历史落库形态；修完以后 source 仍只由 symbol 前缀决定。
 *
 * ## 碰撞与幂等
 *
 * 若目标市场前缀形态已被另一条资产占用则整体跳过（不覆盖、不合并）；已修过的库
 * 再跑一遍 [updates] 为空。
 */
fun computeConvertibleBondSymbolRepairs(assets: List<Asset>): ConvertibleBondSymbolRepairPlan {
    val existingSymbols = assets.mapNotNull { it.symbol }.toSet()
    val updates = linkedMapOf<Long, ConvertibleBondSymbolFix>()
    val skipped = mutableListOf<Long>()

    for (asset in assets) {
        val symbol = asset.symbol ?: continue
        if (!StockCodeManager.hasFundPrefix(symbol)) continue
        val digits = StockCodeManager.extractDigits(symbol)
        if (!StockCodeManager.isConvertibleBondCode(digits)) continue
        val inShenzhen = digits.take(3) in SZ_CONVERTIBLE_BOND_PREFIXES
        if (!inShenzhen && digits.take(3) !in SH_CONVERTIBLE_BOND_PREFIXES) continue
        // 沪市号段与真基金重叠：没有「转债」名称证据就不动，宁可留着也不改坏用户数据
        if (!inShenzhen && !asset.name.contains("转债")) continue

        val canonical = (if (inShenzhen) "sz" else "sh") + digits
        if (canonical == symbol) continue
        if (existingSymbols.contains(canonical)) {
            skipped.add(asset.id)
            continue
        }
        updates[asset.id] = ConvertibleBondSymbolFix(canonical, AssetType.STOCK)
    }
    return ConvertibleBondSymbolRepairPlan(updates = updates, skipped = skipped)
}

/**
 * 存量「代码形态已对、类型仍是 FUND」的可转债修复。
 *
 * [computeConvertibleBondSymbolRepairs] 只处理 `fund_` 前缀的污染形态；已经写成
 * `sz127110`、类型却还停在 FUND 的资产它碰不到，而编辑弹窗又禁止保存
 * 「FUND + 转债代码」，于是这批资产既改不了字段，也走不回股票行情源。
 * 这里只把 type 改成 STOCK；symbol 不变，分红/交易流水不改名就不会失联。
 *
 * 判定只认带市场前缀的 [StockCodeManager.isConvertibleBond]：纯数字 127110 若在这里
 * 提前改类型，紧接着的场外归一仍会把它写成 fund_ 形态，反而更糟。沪市
 * 110/111/113/118 与真场外基金硬重叠，沿用名称含「转债」的证据口径。
 */
fun computeConvertibleBondTypeRepairs(assets: List<Asset>): ConvertibleBondTypeRepairPlan {
    val updates = linkedMapOf<Long, AssetType>()
    for (asset in assets) {
        if (asset.type != AssetType.FUND) continue
        val symbol = asset.symbol ?: continue
        if (!StockCodeManager.isConvertibleBond(symbol)) continue
        val digits = StockCodeManager.extractDigits(symbol)
        if (digits.take(3) in SH_CONVERTIBLE_BOND_PREFIXES && !asset.name.contains("转债")) continue
        updates[asset.id] = AssetType.STOCK
    }
    return ConvertibleBondTypeRepairPlan(updates = updates)
}

/** [computeConvertibleBondTypeRepairs] 的产出：资产 id → 应改成的新类型。 */
data class ConvertibleBondTypeRepairPlan(val updates: Map<Long, AssetType>)

/**
 * 存量「symbol 已归一成 `fund_` 形态、type 却不是 FUND」的修复。
 *
 * 旧版场外归一（[computeOtcSymbolRepairs] 的前身）只改 symbol 不改 type，于是库里留下
 * `fund_004502 + STOCK` 这样的行：同步按 type 分派到股票源，`fund_004502` 既不是纯数字
 * 也没有 sh/sz 前缀，行情接口查无此码，价格永久为 0。新版 [computeOtcSymbolRepairs]
 * 虽然会同时纠 type，但它被旧守卫键挡住、且对已带 `fund_` 前缀的行直接跳过，
 * 这批存量数据永远修不到——所以单独做一遍，只改 type、不碰 symbol（没有碰撞风险，
 * 分红/交易流水也不需要改名）。
 *
 * `fund_` 前缀是显式基金标记，正常情况下目标就是 FUND；唯一例外是**明确的可转债污染**
 * （深市 123/127/128 号段，或沪市号段且名称含「转债」）：那是场内品种，目标类型是
 * STOCK，交给两项 CB 修复处理，不能在这里纠成 FUND。
 */
fun computeFundPrefixTypeRepairs(assets: List<Asset>): FundPrefixTypeRepairPlan {
    val updates = linkedMapOf<Long, AssetType>()
    for (asset in assets) {
        if (asset.type == AssetType.FUND) continue
        val symbol = asset.symbol ?: continue
        if (!StockCodeManager.hasFundPrefix(symbol)) continue
        val digits = StockCodeManager.extractDigits(symbol)
        if (StockCodeManager.isConvertibleBondCode(digits)) {
            val inShenzhen = digits.take(3) in SZ_CONVERTIBLE_BOND_PREFIXES
            // 沪市号段与真基金重叠（fund_110022 是易方达消费），没有「转债」名称证据就不动；
            // 深市 123/127/128 无真基金，fund_ 形态一律视为污染
            if (inShenzhen || asset.name.contains("转债")) continue
        }
        updates[asset.id] = AssetType.FUND
    }
    return FundPrefixTypeRepairPlan(updates)
}

/** [computeFundPrefixTypeRepairs] 的产出：资产 id → 应改成的新类型。 */
data class FundPrefixTypeRepairPlan(val updates: Map<Long, AssetType>)
