package com.example.stockdiary.data.repository

import com.example.stockdiary.database.Asset
import com.example.stockdiary.database.AssetType
import com.example.stockdiary.utils.StockCodeManager

/**
 * 「歧义符号」候选：symbol 的形态与 type 自相矛盾，离线无法判定该问哪个数据源。
 *
 * ## 为什么需要它（本类存在的唯一理由）
 *
 * 存量修复历史上一直靠**号段表**猜，而号段表对同一批代码给出过相反结论：
 * [StockCodeManager.isOTCFundCode] 明确把 `000–003` 段判成「深市股票」，
 * 而 [computeSzPrefixedFundRepairs] 又把 `sz003537` 当「被加了前缀的场外基金」去纠。
 * 跨场内外（`fund_` 与 10/11/12xxxx）与跨所（深市转债 127/128 与基金 1xxxxx）
 * 本身就有真歧义，号段在数学上分不开。
 *
 * 所以判据不再是号段，而是 [AmbiguousSymbolProbe] 里的**双源实测结果**：
 * 股票源（sh/sz 各一次）与基金源（净值）各查一遍，按命中情况决定。
 * 本文件只负责「哪些资产的形态本身矛盾、值得花一次网络预算去实测」，是纯函数。
 *
 * ## 两类矛盾形态（都要求形态与类型自相矛盾，不是「号段像什么」）
 *
 * - [AmbiguousSymbolKind.FUND_MARKER_ON_BOND_RANGE]：`fund_` + 6 位可转债号段。
 *   `fund_` 是显式基金标记，可转债权段是场内债 —— 两者不可能同时成立，
 *   必有一边是错的（真机样本：`fund_127110` 深市广核转债，4 次取价失败）。
 * - [AmbiguousSymbolKind.MARKET_PREFIX_FUND_TYPE]：带 `sh`/`sz` 市场前缀、
 *   类型却是 FUND，且号段不属于场内基金。场内品种才带市场前缀，交易所里能
 *   带前缀的基金只有 ETF / LOF / 场内基金（15/16/50/51/58 号段），其余组合
 *   必然一边是错的（真机样本：`sz003537` 8 次、`sz003316` 2 次取价失败）。
 *
 * ## 刻意**不**进候选的形态
 *
 * - 正常股票（`sh600519` + STOCK）、ETF/LOF/场内基金（`sh510300` / `sz161725` + FUND）、
 *   可转债（`sz127110` + STOCK）：形态与类型一致，没有歧义，不能浪费网络预算。
 * - `fund_` + 非转债权段：`fund_` 是显式标记，非债号段的目标只能是基金，
 *   由 [computeFundPrefixTypeRepairs] 只改 type 即可收敛，不需要联网。
 * - 老三板（`400030` 等）：[computeDelistedSymbolRepairs] 负责，形态规则明确。
 */
enum class AmbiguousSymbolKind {
    /** `fund_` 前缀 + 6 位可转债权段：真基金还是被污染的可转债？ */
    FUND_MARKER_ON_BOND_RANGE,

    /** sh/sz 市场前缀 + type=FUND + 非场内基金号段：真是场外基金，还是类型错的场内品种？ */
    MARKET_PREFIX_FUND_TYPE
}

/**
 * 一个待探测的歧义资产。
 *
 * @param assetId 资产主键（探测结论要落回这条记录）
 * @param oldSymbol 探测前库里存的 symbol，改写时作为分红/流水改名的旧键
 * @param code 6 位纯数字代码；股票源与基金源都用它（前缀由探测结果决定）
 * @param name 资产名称。[decideAmbiguousProbe] 用它做「转债」证据的**否决**判定
 *   （`fund_110022` 易方达消费 vs `fund_110059` 浦发转债 号段相同，只能靠它防误改）。
 *   名称是用户可改的自由文本，所以只作否决证据、不作肯定证据。
 * @param kind 矛盾形态的来源，写进日志便于区分批次
 * @param staticGuessSymbol 按**旧号段表**它「最像」的形态。本任务的核心动机就是号段不可信，
 *   所以 [AmbiguousSymbolProbe] **只把它当候选自检**、不读这里做任何判定：
 *   真正生效的目标形态只由双源实测决定（[decideAmbiguousProbe] 的返回值）。
 *   保留该字段是为了让单测能逐条断言「静态猜什么」与「实测后改什么」是两件事。
 * @param staticGuessType 同上，旧号段表猜的类型；同样不参与判定。
 */
data class AmbiguousSymbolCandidate(
    val assetId: Long,
    val oldSymbol: String,
    val code: String,
    val name: String,
    val kind: AmbiguousSymbolKind,
    val staticGuessSymbol: String,
    val staticGuessType: AssetType
)

/** 单轮探测的候选上限：启动期低频任务，不能因为库里脏数据多就把启动拖成同步。 */
internal const val MAX_AMBIGUOUS_PROBE_CANDIDATES = 10

/** 带市场前缀的场内基金号段（ETF 由 [StockCodeManager.isETF] 另行判，含 159）。 */
internal val EXCHANGE_TRADED_FUND_PREFIXES = setOf("15", "16", "50", "51", "58")

/**
 * 找出本轮要探测的歧义符号候选。
 *
 * ## 候选来源：只有「静态歧义」这一路
 *
 * 设计稿里原本还有「失败驱动」一路（最近一次同步是**符号类**失败才探测）。实测
 * [com.example.stockdiary.data.repository.AssetSyncFailureStore] 只持久化 `Set<Long>` 资产 id，
 * 不记录失败类别；[com.example.stockdiary.data.contract.SyncStrategy.classifyError]
 * 的 `DATA` 同时覆盖「代码不存在」与「解析失败」，也没有独立的符号类目。
 * 两者都分不出符号类与网络类，所以首版**不**用失败记录决定是否入选 ——
 * 宁可少入选，也不把网络抖动误判成符号错、触发无意义的探测。
 *
 * [failedAssetIds] 只用来**排优先级**：预算只有 [MAX_AMBIGUOUS_PROBE_CANDIDATES] 个，
 * 最近确实失败过的排前面，先修用户看得见的问题；它不改变「谁有资格入选」。
 *
 * ## [excludeAssetIds] 必须在截断之前生效
 *
 * 已有结论（改成功 / 双命中 / 双查无 / 已放弃）的资产不该再占名额。若先 `take(limit)`
 * 再过滤，库里 id 小的 10 条脏数据会把预算永久占满，id 大的候选**永远探不到**
 * （饥饿：每轮 candidates 都被过滤成空，一次请求都不发）。
 * 所以排除集是入参、在 `take(limit)` 之前生效。
 *
 * ## 幂等 / 纯函数
 *
 * 输出只取决于入参，同一份资产列表调两次结果完全一致；无副作用、无 IO。
 *
 * @param assets 全部资产（调用方按 STOCK/FUND 过滤即可，本函数也只看这两类形态）
 * @param failedAssetIds 最近一次同步失败的资产 id，仅用于排序
 * @param excludeAssetIds 已有结论、本轮不再探测的资产 id（在截断之前排除）
 * @param limit 候选上限，默认 [MAX_AMBIGUOUS_PROBE_CANDIDATES]
 */
internal fun computeAmbiguousSymbolCandidates(
    assets: List<Asset>,
    failedAssetIds: Set<Long> = emptySet(),
    excludeAssetIds: Set<Long> = emptySet(),
    limit: Int = MAX_AMBIGUOUS_PROBE_CANDIDATES
): List<AmbiguousSymbolCandidate> {
    if (limit <= 0) return emptyList()
    val found = assets
        .mapNotNull { candidateOf(it) }
        .filter { it.assetId !in excludeAssetIds }
    // 先按「是否最近失败过」降序，再按 id 升序：排序是确定的，不依赖 List 输入顺序，
    // 因此同一批资产无论从库里以什么顺序读出，本轮探测的都是同一批候选。
    val ordered = found.sortedWith(
        compareByDescending<AmbiguousSymbolCandidate> { it.assetId in failedAssetIds }
            .thenBy { it.assetId }
    )
    return ordered.take(limit)
}

/** 单个资产是否构成歧义候选；不构成返回 null。 */
private fun candidateOf(asset: Asset): AmbiguousSymbolCandidate? {
    val symbol = asset.symbol?.trim()
    if (symbol.isNullOrEmpty()) return null

    // 形态一：fund_ 显式基金标记 vs 可转债权段
    if (StockCodeManager.hasFundPrefix(symbol)) {
        val code = StockCodeManager.extractDigits(symbol)
        if (!StockCodeManager.isConvertibleBondCode(code)) return null
        // 静态猜测只作诊断：深市 123/127/128 按 sz，沪市 110/111/113/118 按 sh。
        val guessPrefix = if (StockCodeManager.isPureDigitConvertibleBondCode(code)) "sz" else "sh"
        return AmbiguousSymbolCandidate(
            assetId = asset.id,
            oldSymbol = symbol,
            code = code,
            name = asset.name,
            kind = AmbiguousSymbolKind.FUND_MARKER_ON_BOND_RANGE,
            staticGuessSymbol = guessPrefix + code,
            staticGuessType = AssetType.STOCK
        )
    }

    // 形态二：市场前缀 vs FUND 类型
    if (asset.type != AssetType.FUND) return null
    val lower = symbol.lowercase()
    val prefix = when {
        lower.startsWith("sh") -> "sh"
        lower.startsWith("sz") -> "sz"
        else -> return null
    }
    val code = lower.substring(prefix.length)
    if (code.length != 6 || !code.all { it.isDigit() }) return null
    // 场内基金（ETF / LOF / 其它场内基金）本来就该带市场前缀，FUND 类型也正确，不算矛盾。
    // 可转债**不**排除：`sz127110 + FUND` 同样自相矛盾（债是场内品种、不该是 FUND），
    // 但它由 computeConvertibleBondTypeRepairs 先行只改 type 处理，通常到不了这里；
    // 万一到了（例如那一步的守卫已置位），也用实测结果判，比号段再来一次猜测更可靠。
    if (StockCodeManager.isETF(code)) return null
    if (code.take(2) in EXCHANGE_TRADED_FUND_PREFIXES) return null
    return AmbiguousSymbolCandidate(
        assetId = asset.id,
        oldSymbol = symbol,
        code = code,
        name = asset.name,
        kind = AmbiguousSymbolKind.MARKET_PREFIX_FUND_TYPE,
        staticGuessSymbol = StockCodeManager.FUND_PREFIX + code,
        staticGuessType = AssetType.FUND
    )
}
