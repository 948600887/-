package com.example.stockdiary.data.repository

import android.content.Context
import android.content.SharedPreferences
import com.example.stockdiary.common.FailureClassifier
import com.example.stockdiary.common.FailureKind
import com.example.stockdiary.database.Asset
import com.example.stockdiary.database.AssetType
import com.example.stockdiary.database.StockDatabase
import com.example.stockdiary.network.UnifiedPriceService
import com.example.stockdiary.network.model.AssetPrice
import com.example.stockdiary.utils.AppLogger
import com.example.stockdiary.utils.StockCodeManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 单个数据源对某个代码的实测结论。
 *
 * 三态是刻意的：**「查无」与「没查出来」必须分开**。把网络超时当成「查无」，
 * 就会把一只真基金判成无效代码、进而把用户资产改成错的类型；把「查无」当成
 * 「没查出来」，则永远修不掉任何一条脏数据。这一区分是本任务的全部价值所在。
 */
internal sealed interface SourceProbe {
    /** 源正常应答且确实有这个代码（有行情 / 有净值）。 */
    data class Hit(val evidence: String) : SourceProbe

    /** 源正常应答但**没有**这个代码（符号级失败：代码在本源不存在）。 */
    data class Miss(val evidence: String) : SourceProbe

    /** 网络/超时/源故障/只有旧缓存 —— 不能作为任何判定的证据。 */
    data class Unknown(val evidence: String) : SourceProbe
}

/** 单源探测端口。抽成接口只为在单测里注入假实现，**不**新写网络层。 */
internal fun interface PriceProber {
    suspend fun probe(code: String, type: AssetType): SourceProbe
}

/** [classifyProbeFailure] 的两分类：符号级「查无」与「没查出来」。 */
internal enum class ProbeFailureKind { MISS, UNKNOWN }

/**
 * 失败文案 → 「查无」还是「没查出来」（纯函数）。
 *
 * 复用 [FailureClassifier] 的口径，不另写一套正则：
 * 1. 先按 [FailureClassifier.classify] 排掉网络/服务端类（`NETWORK` / `SERVER`）——
 *    这类失败对符号判定毫无信息量，只能是 [ProbeFailureKind.UNKNOWN]；
 * 2. 再看文案是否是「代码不在此源」的确定性词组。
 *
 * 词组覆盖两个源各自的原文：
 * - 股票源：`未获取到股票数据，请检查股票代码`（[FailureClassifier.isSymbolLevelFailure] 同源）；
 * - 基金源：`未找到基金数据` / `基金数据获取失败`（天天基金与东财都没这只代码）。
 *
 * 其余一律 [ProbeFailureKind.UNKNOWN]：宁可下次重试，也不拿猜测去改用户资产。
 */
internal fun classifyProbeFailure(error: Throwable?): ProbeFailureKind {
    if (error == null) return ProbeFailureKind.UNKNOWN
    when (FailureClassifier.classify(error)) {
        FailureKind.NETWORK, FailureKind.SERVER -> return ProbeFailureKind.UNKNOWN
        FailureKind.DATA, FailureKind.UNKNOWN -> Unit
    }
    val message = error.message ?: return ProbeFailureKind.UNKNOWN
    if (FailureClassifier.isSymbolLevelFailure(message)) return ProbeFailureKind.MISS
    val isMiss = MISS_PHRASES.any { message.contains(it, ignoreCase = true) }
    return if (isMiss) ProbeFailureKind.MISS else ProbeFailureKind.UNKNOWN
}

/** 明确的「此源没有这个代码」文案。命中任意一条即判符号级查无。 */
private val MISS_PHRASES = listOf(
    "未获取到股票数据",
    "请检查股票代码",
    "未找到基金数据",
    "基金数据获取失败",
    "代码不存在",
    "无效的代码"
)

/**
 * 双源实测 → 改不改 / 怎么改（纯函数，五种组合逐一可单测）。
 *
 * ## 判定规则（严格：唯一命中才改）
 *
 * - 股票源唯一命中（sh 或 sz 有行情，基金源查无）→ 改成 `sh/sz` + code、`type = STOCK`
 * - 基金源唯一命中（有净值，股票源 sh/sz 都查无）→ 改成 `fund_` + code、`type = FUND`
 * - **双命中** → [AmbiguousProbeDecision.BothHit]，不改（真歧义，留用户决定）
 * - **双查无** → [AmbiguousProbeDecision.NeitherHit]，不改（代码本身无效，改了也是错）
 * - 任一源「没查出来」且恰好挡住了唯一的结论 → [AmbiguousProbeDecision.Inconclusive]，
 *   不改、**不记守卫键**，下次启动还能重试
 *
 * 「没查出来」只在**挡住结论**时才否决：例如 `sz` 命中而 `sh` 超时，基金源查无，
 * 结论仍然是确定的（深市有这只股票、基金源没有），不该因为一个无关的沪市超时放弃。
 *
 * ## 名称证据：只否决、不肯定（防「真基金被改成转债」）
 *
 * `fund_110022` 是易方达消费（真基金），`fund_110059` 是浦发转债（被污染）：两者号段
 * 完全一样。若基金源一时查无、而沪市恰好有 110022 的行情，纯双源判定就会把**真基金
 * 改成沪市转债** —— 这比「修不好」严重得多（用户资产品种被悄悄改错）。
 *
 * 所以对 [AmbiguousSymbolKind.FUND_MARKER_ON_BOND_RANGE] 这类「显式基金标记 vs 债号段」
 * 的候选再加一道否决：资产名不含「转债」时，即使股票源唯一命中也不改
 * （[AmbiguousProbeDecision.StockHitWithoutNameEvidence]）。
 *
 * 名称是**用户可改的自由文本**，所以它只作否决证据：含「转债」也不单独构成改的理由
 * （仍必须唯一命中）；不含「转债」则一律否决。
 *
 * @param candidate 候选（判定要用到 code / kind / 资产名称）
 * @param shProbe `sh` + code 的股票源实测结果
 * @param szProbe `sz` + code 的股票源实测结果
 * @param fundProbe 纯 code 的基金源实测结果
 */
internal fun decideAmbiguousProbe(
    candidate: AmbiguousSymbolCandidate,
    shProbe: SourceProbe,
    szProbe: SourceProbe,
    fundProbe: SourceProbe
): AmbiguousProbeDecision {
    val code = candidate.code
    val evidence = "sh=${label(shProbe)},sz=${label(szProbe)},fund=${label(fundProbe)}"
    // sh 在前：同一代码在沪深两市同时有行情的概率极低，固定顺序只为让结论可复现
    val stockHitPrefix = when {
        shProbe is SourceProbe.Hit -> "sh"
        szProbe is SourceProbe.Hit -> "sz"
        else -> null
    }
    val stockUnknown = shProbe is SourceProbe.Unknown || szProbe is SourceProbe.Unknown

    return when (fundProbe) {
        is SourceProbe.Unknown -> AmbiguousProbeDecision.Inconclusive(evidence)

        is SourceProbe.Hit -> when {
            stockHitPrefix != null -> AmbiguousProbeDecision.BothHit(evidence)
            // 基金命中、但股票源有一个没查出来：分不清「唯一命中」与「双命中」
            stockUnknown -> AmbiguousProbeDecision.Inconclusive(evidence)
            else -> AmbiguousProbeDecision.Rewrite(
                newSymbol = StockCodeManager.FUND_PREFIX + code,
                newType = AssetType.FUND,
                evidence = evidence
            )
        }

        is SourceProbe.Miss -> when {
            stockHitPrefix == null ->
                if (stockUnknown) AmbiguousProbeDecision.Inconclusive(evidence)
                else AmbiguousProbeDecision.NeitherHit(evidence)
            // 股票源唯一命中，但形态是「fund_ + 债号段」且名称没有转债证据：
            // 真基金被悄悄改成转债的代价远大于修不好，宁可不改（WARN 让用户到编辑页确认）
            candidate.kind == AmbiguousSymbolKind.FUND_MARKER_ON_BOND_RANGE &&
                !hasBondNameEvidence(candidate.name) ->
                AmbiguousProbeDecision.StockHitWithoutNameEvidence(evidence)
            else -> AmbiguousProbeDecision.Rewrite(
                newSymbol = stockHitPrefix + code,
                newType = AssetType.STOCK,
                evidence = evidence
            )
        }
    }
}

/** 名称里是否带「转债」证据。只用于**否决**股票源改写，见 [decideAmbiguousProbe] 的说明。 */
internal fun hasBondNameEvidence(name: String): Boolean = name.contains("转债")

/** 探测结论。 */
internal sealed interface AmbiguousProbeDecision {
    /** 唯一命中：按实测结果改写 symbol + type。 */
    data class Rewrite(
        val newSymbol: String,
        val newType: AssetType,
        val evidence: String
    ) : AmbiguousProbeDecision

    /** 股票源与基金源都有这只代码（真歧义）：不改，打 WARN 留证据。 */
    data class BothHit(val evidence: String) : AmbiguousProbeDecision

    /** 两个源都没有：代码本身无效：不改，打 WARN。 */
    data class NeitherHit(val evidence: String) : AmbiguousProbeDecision

    /**
     * 股票源唯一命中，但 `fund_` + 债号段的候选名称里没有「转债」证据：
     * 可能是真基金一时查不到净值，不改；打 WARN 让用户到编辑页确认。
     */
    data class StockHitWithoutNameEvidence(val evidence: String) : AmbiguousProbeDecision

    /** 有源没查出来，挡不住结论：不改、不记守卫键，下次启动重试。 */
    data class Inconclusive(val evidence: String) : AmbiguousProbeDecision
}

/** 证据的短标签，写进日志便于 grep。 */
private fun label(probe: SourceProbe): String = when (probe) {
    is SourceProbe.Hit -> "命中"
    is SourceProbe.Miss -> "查无"
    is SourceProbe.Unknown -> "未定"
}

/**
 * [PriceProber] 的生产实现：直接复用行情门面的现有两条路径，不新写网络层。
 *
 * - 股票源：[UnifiedPriceService.getPrice] 的 `STOCK` 分支（多源容错 + 熔断 + 三级缓存）；
 * - 基金源：[UnifiedPriceService.getPrice] 的 `FUND` 分支（天天基金 / 东财净值）。
 *
 * `forceRefresh = true` 是刻意的：启动期探测要的是**现在**这一问的答案，
 * 命中 60s 内存缓存等于拿同步失败时的旧结论做判定。
 */
internal object UnifiedPriceProber : PriceProber {

    override suspend fun probe(code: String, type: AssetType): SourceProbe {
        val result = UnifiedPriceService.getPrice(code, type, forceRefresh = true)
        return result.fold(
            onSuccess = { price ->
                // 基金源在两源都失败时会回退旧净值并带 isStale：那是「没查出来」，
                // 不是「有这个代码」的证据，不能当命中
                val stale = (price as? AssetPrice.Fund)?.data?.isStale == true
                if (stale) {
                    SourceProbe.Unknown("仅旧缓存（isStale）")
                } else {
                    SourceProbe.Hit("有数据")
                }
            },
            onFailure = { error ->
                when (classifyProbeFailure(error)) {
                    ProbeFailureKind.MISS -> SourceProbe.Miss(error.message ?: "查无")
                    ProbeFailureKind.UNKNOWN -> SourceProbe.Unknown(error.message ?: "未定")
                }
            }
        )
    }
}

/**
 * 探测需要的读取端口。
 *
 * 抽成接口的原因是 [AmbiguousSymbolProbe] 的核心是「判定 + 三表一致改写」，
 * 这两件事必须能在 JVM 单测里用假库跑（真 Room 需要 Robolectric/真机，
 * 本项目没有 adb，见 `tools/check_invariants.py` 的 A7）。
 */
internal interface AmbiguousSymbolStore {
    /** 库内全部 STOCK / FUND 资产（探测只关心这两类）。 */
    suspend fun loadAssets(): List<Asset>

    /** 某个 symbol 下已有的分红除息日集合，用于判 `(symbol,date)` 唯一索引是否会被撞。 */
    suspend fun dividendDatesOf(symbol: String): Set<String>
}

/** [AmbiguousSymbolStore] 的 Room 实现。 */
internal class RoomAmbiguousSymbolStore(private val db: StockDatabase) : AmbiguousSymbolStore {

    override suspend fun loadAssets(): List<Asset> =
        db.assetDao().getAssetsByTypes(PROBE_ASSET_TYPES)

    override suspend fun dividendDatesOf(symbol: String): Set<String> =
        db.dividendDao().getBySymbol(symbol).mapTo(mutableSetOf()) { it.date }
}

/** 探测覆盖的资产类型：只有股票与基金有「symbol 形态 × 数据源」这层歧义。 */
private val PROBE_ASSET_TYPES = listOf(AssetType.STOCK, AssetType.FUND)

/**
 * 逐资产的探测守卫（SharedPreferences 或纯内存）。
 *
 * ## 为什么守卫要「逐候选」而不是「一次性布尔」
 *
 * 老的一次性修复是「整轮跑完置一个布尔」。探测不一样：网络失败时不该置位（下次要能重试），
 * 而已经**判定完成**的候选（改成功 / 双命中 / 双查无）不该每轮启动都再打三次网络。
 * 所以键按资产 id 分开，值只有两种：
 * - `decided:<原因>`：已有结论，永不再探测（原因是给诊断用的，`rewrite` / `both_hit` /
 *   `neither_hit` / `collision` / `given_up`）；
 * - `attempt:<n>`：「这一轮没拿到可用结论」的额度，两类共用 —— 网络没查出来
 *   （`Inconclusive`），以及股票源唯一命中但名称无「转债」证据（`StockHitWithoutNameEvidence`）。
 *   达到 [MAX_AMBIGUOUS_PROBE_ATTEMPTS] 次后转成 `decided:given_up`，避免某个常年联不上网
 *   的资产每轮启动都白打 3 次请求。
 *
 * 名称证据为什么不直接 settle：它靠的是**用户可改的名称**，是全部判据里最不可靠的一条；
 * 一旦永久定格，用户之后把名字改成含「转债」就再也验不出来。反过来证据最可靠的
 * 「双命中 / 双查无」都已经 settle。把最不确定的一条做得最不可逆是反的，所以给它额度。
 *
 * 构造传 null 即纯内存实现（单测用），生产走 [create]。
 */
internal class AmbiguousProbeGuardStore internal constructor(
    private val prefs: SharedPreferences?
) {
    private val memory = mutableMapOf<Long, String>()

    /** 该候选是否已有结论（有结论就不再探测）。 */
    @Synchronized
    fun isSettled(assetId: Long): Boolean = read(assetId)?.startsWith(SETTLED_PREFIX) == true

    /**
     * 该候选「没查出来」累计了多少次。
     *
     * 已有结论（`decided:`）时返回 0：结论定了就不再重试，历史尝试次数没有意义，
     * 也不该被当成「还剩几次机会」再算一遍。
     */
    @Synchronized
    fun attempts(assetId: Long): Int {
        val raw = read(assetId) ?: return 0
        if (!raw.startsWith(ATTEMPT_PREFIX)) return 0
        return raw.removePrefix(ATTEMPT_PREFIX).toIntOrNull() ?: 0
    }

    /** 记一条结论：此后不再探测该资产。 */
    @Synchronized
    fun markSettled(assetId: Long, reason: String) {
        write(assetId, SETTLED_PREFIX + reason)
    }

    /** 累加一次「没查出来」，返回累加后的次数。 */
    @Synchronized
    fun recordAttempt(assetId: Long): Int {
        val next = attempts(assetId) + 1
        write(assetId, ATTEMPT_PREFIX + next)
        return next
    }

    private fun read(assetId: Long): String? =
        if (prefs == null) memory[assetId] else prefs.getString(keyOf(assetId), null)

    private fun write(assetId: Long, value: String) {
        if (prefs == null) {
            memory[assetId] = value
        } else {
            prefs.edit().putString(keyOf(assetId), value).apply()
        }
    }

    companion object {
        /** 守卫键前缀。恢复备份时按前缀整批清，见 `AssetRepository.resetRepairGuards`。 */
        const val KEY_PREFIX = "ambiguous_symbol_probe_"

        private const val SETTLED_PREFIX = "decided:"
        private const val ATTEMPT_PREFIX = "attempt:"

        private fun keyOf(assetId: Long): String = KEY_PREFIX + assetId

        /** 生产实现：与其它一次性修复共用 `stock_diary_repair` 偏好文件，恢复备份时一并清。 */
        fun create(context: Context): AmbiguousProbeGuardStore = AmbiguousProbeGuardStore(
            context.getSharedPreferences(RepairGuardKeys.PREFS, Context.MODE_PRIVATE)
        )

        /** 纯内存实现（单测用，不碰磁盘）。 */
        fun inMemory(): AmbiguousProbeGuardStore = AmbiguousProbeGuardStore(null)
    }
}

/** 同一资产「这一轮没拿到可用结论」最多几次（网络未定 + 名称证据否决共用），超过就放弃。 */
internal const val MAX_AMBIGUOUS_PROBE_ATTEMPTS = 3

/** 单个候选的总超时：三个源查询共享这一份预算。 */
internal const val AMBIGUOUS_PROBE_PER_CANDIDATE_TIMEOUT_MS = 3_000L

/** 整轮预算：超时后的候选留到下次启动，绝不把启动拖成同步。 */
internal const val AMBIGUOUS_PROBE_ROUND_BUDGET_MS = 10_000L

/**
 * 一轮探测的结果（一条汇总日志的全部字段）。
 *
 * @param candidates 本轮实际参与探测的候选数（已排除已有结论的）
 * @param rewritten 成功改写 symbol/type 的条数
 * @param unchanged 实测结论与现状完全一致、无需改动的条数
 * @param bothHit 股票源与基金源双命中、未改动的条数
 * @param neitherHit 两个源都查无、未改动的条数
 * @param noNameEvidence 股票源唯一命中但名称无「转债」证据、本轮被否决未改动的条数
 *   （`fund_` + 债号段的真基金走这条路，见 [decideAmbiguousProbe]；**不 settle**，
 *   只消耗与「网络未定」同一份额度，见 [AmbiguousProbeGuardStore]）
 * @param inconclusive 「没查出来」导致本轮无结论的条数（下次启动重试）
 * @param abandoned 落库未生效的条数（目标符号被占 / 分红撞唯一索引 / 事务失败回滚）
 * @param truncated 因整轮预算用尽而留到下次的候选数
 * @param elapsedMillis 整轮耗时
 * @param changes 逐条改动的「旧 → 新」描述，作为汇总日志的末尾明细（逐条另有 INFO 行）
 */
data class AmbiguousProbeSummary(
    val candidates: Int = 0,
    val rewritten: Int = 0,
    val unchanged: Int = 0,
    val bothHit: Int = 0,
    val neitherHit: Int = 0,
    val noNameEvidence: Int = 0,
    val inconclusive: Int = 0,
    val abandoned: Int = 0,
    val truncated: Int = 0,
    val elapsedMillis: Long = 0L,
    val changes: List<String> = emptyList()
) {
    /** 本轮的汇总日志文案（单行，便于从诊断里 grep「歧义符号探测」）。 */
    fun toLogLine(): String {
        val skipped = unchanged + bothHit + neitherHit + noNameEvidence + abandoned
        val head = "歧义符号探测完成：候选 $candidates 个，改动 $rewritten 条，跳过 $skipped 条" +
            "（无需改动 $unchanged，双命中 $bothHit，双查无 $neitherHit，" +
            "名称无转债证据 $noNameEvidence，落库放弃 $abandoned），" +
            "未定 $inconclusive，预算截断 $truncated，耗时 ${elapsedMillis}ms"
        if (changes.isEmpty()) return head
        return "$head；改动明细 ${changes.joinToString("，")}"
    }
}

/** [AmbiguousSymbolProbe.applyRewrite] 的三种结局。 */
private enum class RewriteOutcome { APPLIED, ALREADY_CORRECT, ABANDONED }

/**
 * 歧义符号双源探测器。
 *
 * ## 判据是实测，不是号段
 *
 * 号段表对同一批代码给出过相反结论（见 [AmbiguousSymbolKind] 的 KDoc），所以本类
 * 对每个候选查三个源：`sh` + code、`sz` + code（股票源）与 code（基金源净值），
 * 再由纯函数 [decideAmbiguousProbe] 按命中情况给出唯一结论。
 *
 * ## 为什么**不**接入 `SymbolRepairRunner.runAssetRepair`
 *
 * 那个脚手架的契约是「同步纯函数 + 幂等 + 可重放」：它一次读全表、跑纯函数、开一个事务
 * 全部应用完。探测是 suspend 网络 + 逐条三态判定 + 逐条独立事务，混进脚手架会破坏契约
 * （网络卡住时整个事务挂在那儿），也会让 `StartupRepairOrderTest` 钉死的
 * 「7 个资产类修复 + 1 个快照去重」失真。所以它是**独立**的一步，排在全部修复之后。
 *
 * ## 预算
 *
 * 候选上限 [MAX_AMBIGUOUS_PROBE_CANDIDATES]、单候选 [AMBIGUOUS_PROBE_PER_CANDIDATE_TIMEOUT_MS]、
 * 整轮 [AMBIGUOUS_PROBE_ROUND_BUDGET_MS]。**候选之间串行**（启动期低频任务，不复用同步链路的
 * `MAX_CONCURRENT_SYNC` 闸门），单候选内的 3 个源查询并发发出（串行三次网络在 3s 预算里
 * 几乎必然全部超时，等于永远修不掉）。被预算截断的候选不记守卫键，下次启动继续。
 *
 * @param store 读取端口（资产与分红除息日）
 * @param renamer 三表一致改写端口
 * @param prober 单源探测端口（生产实现 [UnifiedPriceProber]）
 * @param guard 逐候选守卫
 * @param failedAssetIds 最近一次同步失败的资产 id，仅用于排探测优先级
 * @param nowMillis 时钟（单测注入假时钟以验证预算截断）
 */
internal class AmbiguousSymbolProbe(
    private val store: AmbiguousSymbolStore,
    private val renamer: SymbolRenamePort,
    private val prober: PriceProber,
    private val guard: AmbiguousProbeGuardStore,
    private val failedAssetIds: Set<Long> = emptySet(),
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val roundBudgetMillis: Long = AMBIGUOUS_PROBE_ROUND_BUDGET_MS,
    private val perCandidateTimeoutMillis: Long = AMBIGUOUS_PROBE_PER_CANDIDATE_TIMEOUT_MS
) {

    /**
     * 跑一轮探测。任何异常都不外抛（启动期后台任务，失败只影响「这次没修成」）。
     *
     * @return 本轮汇总；调用方只把它打成一行日志。
     */
    suspend fun run(): AmbiguousProbeSummary = withContext(Dispatchers.IO) {
        val startedAt = nowMillis()
        try {
            probeRound(startedAt)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.e("歧义符号探测失败: ${e.message}", e, TAG)
            AmbiguousProbeSummary(elapsedMillis = nowMillis() - startedAt)
        }
    }

    private suspend fun probeRound(startedAt: Long): AmbiguousProbeSummary {
        val assets = store.loadAssets()
        // 已加载的快照在本轮内就地更新：同一轮里两条候选可能改到同一个目标符号，
        // 不更新快照就会让后一条撞上前面刚改写出来的 symbol 而不自知。
        val working = assets.toMutableList()
        // 已有结论的资产在**截断之前**排除。反过来先截断再过滤会饥饿：
        // 库里 id 小的 10 条脏数据一旦判完，就会永久占满 10 个名额，
        // id 更大的候选每轮都被过滤掉、一次请求也发不出去。
        val excluded = assets
            .filter { guard.isSettled(it.id) || guard.attempts(it.id) >= MAX_AMBIGUOUS_PROBE_ATTEMPTS }
            .mapTo(mutableSetOf()) { it.id }
        val candidates = computeAmbiguousSymbolCandidates(
            assets = assets,
            failedAssetIds = failedAssetIds,
            excludeAssetIds = excluded
        )

        var rewritten = 0
        var unchanged = 0
        var bothHit = 0
        var neitherHit = 0
        var noNameEvidence = 0
        var inconclusive = 0
        var abandoned = 0
        var truncated = 0
        val changes = mutableListOf<String>()

        for ((index, candidate) in candidates.withIndex()) {
            if (nowMillis() - startedAt >= roundBudgetMillis) {
                truncated = candidates.size - index
                AppLogger.i("歧义符号探测：本轮预算用尽，剩余 $truncated 个候选留到下次启动", TAG)
                break
            }
            when (val decision = probeOne(candidate)) {
                is AmbiguousProbeDecision.Rewrite -> when (applyRewrite(candidate, decision, working)) {
                    RewriteOutcome.APPLIED -> {
                        rewritten++
                        changes.add("${candidate.oldSymbol} → ${decision.newSymbol}(${decision.newType})")
                    }

                    RewriteOutcome.ALREADY_CORRECT -> {
                        unchanged++
                        AppLogger.i(
                            "歧义符号探测：实测结论与现状一致，无需改动" +
                                " assetId=${candidate.assetId} symbol=${candidate.oldSymbol}" +
                                " ${decision.evidence}",
                            TAG
                        )
                    }

                    RewriteOutcome.ABANDONED -> abandoned++
                }

                is AmbiguousProbeDecision.BothHit -> {
                    bothHit++
                    // 真歧义：两个源都有这只代码，改了就可能把用户资产改成错的品种。
                    // 留证据给用户到编辑页确认（grep「歧义符号探测：双命中」）。
                    AppLogger.w(
                        "歧义符号探测：双命中，不改（请到编辑页确认）" +
                            " assetId=${candidate.assetId} symbol=${candidate.oldSymbol}" +
                            " code=${candidate.code} ${decision.evidence}",
                        TAG
                    )
                    guard.markSettled(candidate.assetId, REASON_BOTH_HIT)
                }

                is AmbiguousProbeDecision.NeitherHit -> {
                    neitherHit++
                    // 代码本身无效：改成任何一种形态都是错，只报告不动手
                    // （grep「歧义符号探测：双查无」）。
                    AppLogger.w(
                        "歧义符号探测：双查无，不改（代码本身无效，改了也是错）" +
                            " assetId=${candidate.assetId} symbol=${candidate.oldSymbol}" +
                            " code=${candidate.code} ${decision.evidence}",
                        TAG
                    )
                    guard.markSettled(candidate.assetId, REASON_NEITHER_HIT)
                }

                is AmbiguousProbeDecision.StockHitWithoutNameEvidence -> {
                    // 股票源说「有」，但 fund_ + 债号段的候选名称里没有「转债」证据：
                    // 很可能是真基金一时查不到净值。真基金被改成转债的代价远大于修不好，
                    // 所以**这一轮**不改，走「未取得结论」的额度（3 次），不写 decided。
                    //
                    // 为什么不 settle：这条路的证据恰恰是**最不可靠**的那一类（靠用户可改的名称），
                    // 一旦永久定格，用户之后把名字改成含「转债」也永远验不出来；
                    // 而证据最可靠的「双命中/双查无」都已经 settle，把最不确定的一条做得最不可逆是反的。
                    noNameEvidence++
                    val attempts = guard.recordAttempt(candidate.assetId)
                    if (attempts >= MAX_AMBIGUOUS_PROBE_ATTEMPTS) {
                        AppLogger.w(
                            "歧义符号探测：股票源唯一命中但名称无转债证据，不改；连续 $attempts 次仍无结论，停止探测" +
                                "（如确为转债，请到编辑页把类型改为股票并确认，" +
                                "或到设置里重置一次性修复守卫后重试）" +
                                " assetId=${candidate.assetId} symbol=${candidate.oldSymbol}" +
                                " code=${candidate.code} name=${candidate.name} ${decision.evidence}",
                            TAG
                        )
                        guard.markSettled(candidate.assetId, REASON_GIVEN_UP)
                    } else {
                        AppLogger.w(
                            "歧义符号探测：股票源唯一命中但名称无转债证据，不改" +
                                "（fund_ 前缀可能是真基金；如确为转债，请到编辑页把类型改为股票并确认）" +
                                " assetId=${candidate.assetId} symbol=${candidate.oldSymbol}" +
                                " code=${candidate.code} name=${candidate.name} ${decision.evidence}" +
                                " 第 $attempts/$MAX_AMBIGUOUS_PROBE_ATTEMPTS 次",
                            TAG
                        )
                    }
                }

                is AmbiguousProbeDecision.Inconclusive -> {
                    inconclusive++
                    // 网络/超时：不记结论，下次启动还能重试；但也不能无限重试
                    val attempts = guard.recordAttempt(candidate.assetId)
                    if (attempts >= MAX_AMBIGUOUS_PROBE_ATTEMPTS) {
                        AppLogger.w(
                            "歧义符号探测：连续 $attempts 次未取得结论，停止探测" +
                                " assetId=${candidate.assetId} symbol=${candidate.oldSymbol}" +
                                " ${decision.evidence}",
                            TAG
                        )
                        guard.markSettled(candidate.assetId, REASON_GIVEN_UP)
                    } else {
                        // 逐候选一行 INFO：一轮最多 10 行，谈不上打爆日志
                        AppLogger.i(
                            "歧义符号探测：第 $attempts/$MAX_AMBIGUOUS_PROBE_ATTEMPTS 次未取得结论，下次启动重试" +
                                " assetId=${candidate.assetId} symbol=${candidate.oldSymbol}" +
                                " ${decision.evidence}",
                            TAG
                        )
                    }
                }
            }
        }

        val summary = AmbiguousProbeSummary(
            candidates = candidates.size,
            rewritten = rewritten,
            unchanged = unchanged,
            bothHit = bothHit,
            neitherHit = neitherHit,
            noNameEvidence = noNameEvidence,
            inconclusive = inconclusive,
            abandoned = abandoned,
            truncated = truncated,
            elapsedMillis = nowMillis() - startedAt,
            changes = changes
        )
        if (summary.candidates > 0) AppLogger.i(summary.toLogLine(), TAG)
        return summary
    }

    /** 单候选：三个源（sh / sz / 基金）各查一次，共享 [perCandidateTimeoutMillis] 预算。 */
    private suspend fun probeOne(candidate: AmbiguousSymbolCandidate): AmbiguousProbeDecision {
        val code = candidate.code
        var sh: SourceProbe = SourceProbe.Unknown("超时")
        var sz: SourceProbe = SourceProbe.Unknown("超时")
        var fund: SourceProbe = SourceProbe.Unknown("超时")
        // 三个查询并发发出：串行三次网络在 3s 预算里几乎必然全部超时，等于永远修不掉。
        // 并发度固定为 3，且只在启动期跑一次，刻意不复用同步链路的 MAX_CONCURRENT_SYNC 闸门。
        val completed = withTimeoutOrNull(perCandidateTimeoutMillis) {
            coroutineScope {
                val shJob = async { sh = safeProbe("sh$code", AssetType.STOCK) }
                val szJob = async { sz = safeProbe("sz$code", AssetType.STOCK) }
                val fundJob = async { fund = safeProbe(code, AssetType.FUND) }
                shJob.await()
                szJob.await()
                fundJob.await()
            }
            true
        }
        if (completed == null) {
            // 超时的源保持 "未定"：这一轮拿不到证据，但不影响其它源已经给出的证据
            AppLogger.d(
                "歧义符号探测：${candidate.oldSymbol} 超时（${perCandidateTimeoutMillis}ms），留到下次",
                TAG
            )
        }
        return decideAmbiguousProbe(candidate, sh, sz, fund)
    }

    /** 单源探测，异常一律折算成 [SourceProbe.Unknown]（证明不了任何事）。 */
    private suspend fun safeProbe(code: String, type: AssetType): SourceProbe = try {
        prober.probe(code, type)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        SourceProbe.Unknown(e.message ?: e::class.java.simpleName)
    }

    /**
     * 落库：先纯函数判定，再三表一致改写。
     *
     * @return [RewriteOutcome.APPLIED] 已改写；[RewriteOutcome.ALREADY_CORRECT] 实测结论与现状
     *   一致（例如 `fund_127110` 实测确实是基金，形态与类型都不用动）；[RewriteOutcome.ABANDONED]
     *   判定不通过或事务失败而放弃（已 WARN，且除事务失败外都记了结论）。
     */
    private suspend fun applyRewrite(
        candidate: AmbiguousSymbolCandidate,
        decision: AmbiguousProbeDecision.Rewrite,
        working: MutableList<Asset>
    ): RewriteOutcome {
        if (candidate.oldSymbol == decision.newSymbol &&
            typeOf(candidate, working) == decision.newType
        ) {
            // 实测结论支持现状（形态与类型都已正确）：记结论，不写库
            guard.markSettled(candidate.assetId, REASON_UNCHANGED)
            return RewriteOutcome.ALREADY_CORRECT
        }

        // 同一 symbol 只纠 type（例如 sz127110 从 FUND 改 STOCK）时不查分红：
        // symbol 没变，不可能撞 (symbol,date) 唯一索引
        val renamed = candidate.oldSymbol != decision.newSymbol
        val oldDates = if (renamed) store.dividendDatesOf(candidate.oldSymbol) else emptySet()
        val newDates = if (renamed) store.dividendDatesOf(decision.newSymbol) else emptySet()
        val verdict = checkSymbolRename(
            assets = working,
            assetId = candidate.assetId,
            oldSymbol = candidate.oldSymbol,
            newSymbol = decision.newSymbol,
            oldDividendDates = oldDates,
            newDividendDates = newDates
        )
        if (verdict != RenameVerdict.Allowed) {
            // 放弃而不是冒险：合并资产要用户确认，删分红记录更不可以。
            // 记结论避免每次启动重复尝试（grep「歧义符号探测：落库放弃」）。
            AppLogger.w(
                "歧义符号探测：落库放弃（判定唯一命中但无法安全迁移）" +
                    " assetId=${candidate.assetId} symbol=${candidate.oldSymbol}" +
                    " 目标=${decision.newSymbol} 原因=${describe(verdict)} ${decision.evidence}",
                TAG
            )
            guard.markSettled(candidate.assetId, REASON_COLLISION)
            return RewriteOutcome.ABANDONED
        }

        return try {
            renamer.renameSymbol(
                assetId = candidate.assetId,
                oldSymbol = candidate.oldSymbol,
                newSymbol = decision.newSymbol,
                newType = decision.newType
            )
            // 快照就地更新：本轮的后续候选要靠它判撞键
            val index = working.indexOfFirst { it.id == candidate.assetId }
            if (index >= 0) {
                working[index] = working[index].copy(
                    symbol = decision.newSymbol,
                    type = decision.newType
                )
            }
            guard.markSettled(candidate.assetId, REASON_REWRITE)
            AppLogger.i(
                "歧义符号探测：${candidate.oldSymbol}(${kindLabel(candidate.kind)}) → " +
                    "${decision.newSymbol}(${decision.newType}) ${decision.evidence}",
                TAG
            )
            RewriteOutcome.APPLIED
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // 事务已回滚，数据没动：不记结论，下次启动再试
            AppLogger.e(
                "歧义符号探测：${candidate.oldSymbol} 改写失败，数据已回滚: ${e.message}",
                e,
                TAG
            )
            RewriteOutcome.ABANDONED
        }
    }

    private fun typeOf(candidate: AmbiguousSymbolCandidate, working: List<Asset>): AssetType? =
        working.firstOrNull { it.id == candidate.assetId }?.type

    private fun describe(verdict: RenameVerdict): String = when (verdict) {
        is RenameVerdict.Allowed -> "允许"
        is RenameVerdict.SymbolTaken -> "目标符号已被资产 ${verdict.takenBy} 占用"
        is RenameVerdict.DividendConflict -> "分红同日撞唯一索引 ${verdict.dates}"
    }

    private fun kindLabel(kind: AmbiguousSymbolKind): String = when (kind) {
        AmbiguousSymbolKind.FUND_MARKER_ON_BOND_RANGE -> "fund_+转债权段"
        AmbiguousSymbolKind.MARKET_PREFIX_FUND_TYPE -> "市场前缀+FUND类型"
    }

    companion object {
        const val TAG = "AmbiguousSymbolProbe"

        /** 守卫里记录的结论原因，同时也是诊断时 grep 的关键词。 */
        const val REASON_REWRITE = "rewrite"
        const val REASON_UNCHANGED = "unchanged"
        const val REASON_BOTH_HIT = "both_hit"
        const val REASON_NEITHER_HIT = "neither_hit"
        const val REASON_COLLISION = "collision"
        const val REASON_GIVEN_UP = "given_up"
    }
}
