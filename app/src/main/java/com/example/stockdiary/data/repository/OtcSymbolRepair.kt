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
        // 与老三板（400030 既是场外基金号段也是退市股票号段）刻意保持两态。
        //
        // 转债权段（110/111/113/118/123/127/128）与场外基金号段数学上重叠，
        // 纯数字**无法**判断它到底是转债还是真基金。这里不再猜：跳过该条并交给用户
        // 到编辑页确认；新增录入会同时问两个源，按命中结果决定。
        if (pure.length == 6 && StockCodeManager.isConvertibleBondCode(pure)) {
            skipped.add(asset.id)
            continue
        }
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

// 摘要类型已统一为 RepairSummary（见 SymbolRepairRunner.kt），
// 旧名 OtcRepairSummary 由 typealias 保留，调用点无需改动。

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
 * @param updates 始终为空：撞码无法离线判定，本修复不再自动改类型
 * @param skipped 需要用户到编辑页确认的资产 id（`fund_` + 可转债权段）
 */
data class ConvertibleBondSymbolRepairPlan(
    val updates: Map<Long, ConvertibleBondSymbolFix>,
    val skipped: List<Long>
)

/**
 * 找出「被旧版写成 `fund_` 形态的可转债」候选，交给用户到编辑页确认。
 *
 * ## 为什么不再自动修
 *
 * 可转债权段与真场外基金号段在数学上重叠：`fund_110022` 是易方达消费（真基金），
 * `fund_110059` 是浦发转债（被污染）。离线状态下，号段与名称都**不是**可靠证据：
 * - 「123/127/128 没有真基金」只是历史样本的归纳，不是数据保证；
 * - 「名称含转债」依赖用户可改的自由文本，改名后就失效。
 *
 * 两类猜测都已删除：本函数不再产生任何 `updates`，只把 `fund_` + 可转债权段的资产
 * 全部放进 `skipped`，由启动修复累计 3 次后打 WARN 列出，用户到编辑页自行确认。
 * 新增录入不再走这条重活路径，而是同时查询股票源与基金源，按命中结果决定类型。
 *
 * ## 幂等
 *
 * 纯函数、无副作用；重复调用结果一致。
 */
fun computeConvertibleBondSymbolRepairs(assets: List<Asset>): ConvertibleBondSymbolRepairPlan {
    val skipped = assets.mapNotNull { asset ->
        val symbol = asset.symbol ?: return@mapNotNull null
        if (!StockCodeManager.hasFundPrefix(symbol)) return@mapNotNull null
        val digits = StockCodeManager.extractDigits(symbol)
        if (!StockCodeManager.isConvertibleBondCode(digits)) return@mapNotNull null
        asset.id
    }
    return ConvertibleBondSymbolRepairPlan(updates = emptyMap(), skipped = skipped)
}

/**
 * 存量「代码形态已对、类型仍是 FUND」的可转债修复。
 *
 * [computeConvertibleBondSymbolRepairs] 只处理 `fund_` 前缀的污染形态；已经写成
 * `sz127110`、类型却还停在 FUND 的资产它碰不到，而编辑弹窗又禁止保存
 * 「FUND + 转债代码」，于是这批资产既改不了字段，也走不回股票行情源。
 * 这里只把 type 改成 STOCK；symbol 不变，分红/交易流水不改名就不会失联。
 *
 * 判定只认带市场前缀的 [StockCodeManager.isConvertibleBond]：sh/sz 前缀本身是
 * 场内形态的显式证据（真场外基金一律归一成 `fund_` 前缀），不再依赖名称含
 * 「转债」这类可被用户改名的猜测。纯数字仍不在这里改类型——它可能真是同号场外
 * 基金，交给新增录入的「双源命中」判定或用户到编辑页确认。
 */
fun computeConvertibleBondTypeRepairs(assets: List<Asset>): ConvertibleBondTypeRepairPlan {
    val updates = linkedMapOf<Long, AssetType>()
    for (asset in assets) {
        if (asset.type != AssetType.FUND) continue
        val symbol = asset.symbol ?: continue
        if (!StockCodeManager.isConvertibleBond(symbol)) continue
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
 * `fund_` 前缀是显式基金标记，非可转债权段的形态目标就是 FUND。可转债权段
 * （110/111/113/118/123/127/128）与真基金号段重叠：`fund_110022` 可能是真基金，
 * `fund_110059` 可能是被污染的可转债，离线无法区分。这里不再猜，统一放进 `skipped`，
 * 由用户在编辑页确认；本函数不再把它们纠成任何一种类型。
 */
fun computeFundPrefixTypeRepairs(assets: List<Asset>): FundPrefixTypeRepairPlan {
    val updates = linkedMapOf<Long, AssetType>()
    val skipped = mutableListOf<Long>()
    for (asset in assets) {
        if (asset.type == AssetType.FUND) continue
        val symbol = asset.symbol ?: continue
        if (!StockCodeManager.hasFundPrefix(symbol)) continue
        val digits = StockCodeManager.extractDigits(symbol)
        if (StockCodeManager.isConvertibleBondCode(digits)) {
            skipped.add(asset.id)
            continue
        }
        updates[asset.id] = AssetType.FUND
    }
    return FundPrefixTypeRepairPlan(updates, skipped)
}

/** [computeFundPrefixTypeRepairs] 的产出：资产 id → 应改成的新类型，以及需用户确认的撞码 id。 */
data class FundPrefixTypeRepairPlan(
    val updates: Map<Long, AssetType>,
    val skipped: List<Long> = emptyList()
)

/**
 * 存量「6 位场外基金代码被写成 `sz` 前缀」的修复。
 *
 * 真机诊断里出现过 `sz003537` / `sz003316`：type 已是 FUND，symbol 却带了深市前缀，
 * 股票源查无此码，行情永久失败。这里只处理 **type == FUND + sz + 6 位数字**：
 * - 场内 ETF / LOF / REIT（15/16/50/51/58 号段）本来就该带 sh/sz，跳过；
 * - 可转债（sz127110 等）跳过；
 * - 规范形态 `fund_xxxxxx` 已被占用时跳过，不覆盖、不合并，留给用户确认。
 *
 * 纯函数、幂等；已带 `fund_` 前缀或不是 sz 前缀的不会产生 update。
 */
fun computeSzPrefixedFundRepairs(assets: List<Asset>): SzPrefixedFundRepairPlan {
    val existingSymbols = assets.mapNotNull { it.symbol }.toSet()
    val updates = linkedMapOf<Long, SzPrefixedFundFix>()
    val skipped = mutableListOf<Long>()

    for (asset in assets) {
        if (asset.type != AssetType.FUND) continue
        val symbol = asset.symbol ?: continue
        if (!symbol.startsWith("sz") || symbol.length != 8) continue
        val pure = symbol.substring(2)
        if (!pure.all { it.isDigit() }) continue
        if (StockCodeManager.isConvertibleBond(symbol)) continue
        // 场内基金/LOF/REIT 的号段本来就带市场前缀，不能改成场外 fund_ 形态。
        if (StockCodeManager.isETF(pure) || pure.take(2) in EXCHANGE_FUND_PREFIXES) continue

        val canonical = StockCodeManager.FUND_PREFIX + pure
        if (canonical == symbol) continue
        if (existingSymbols.contains(canonical)) {
            skipped.add(asset.id)
            continue
        }
        updates[asset.id] = SzPrefixedFundFix(canonical, AssetType.FUND)
    }
    return SzPrefixedFundRepairPlan(updates, skipped)
}

private val EXCHANGE_FUND_PREFIXES = setOf("15", "16", "50", "51", "58")

data class SzPrefixedFundFix(val symbol: String, val type: AssetType)

data class SzPrefixedFundRepairPlan(
    val updates: Map<Long, SzPrefixedFundFix>,
    val skipped: List<Long> = emptyList()
)
