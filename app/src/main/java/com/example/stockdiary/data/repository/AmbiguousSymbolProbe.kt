package com.example.stockdiary.data.repository

import com.example.stockdiary.utils.NameMatchText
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
        // sh 在前：同一代码在沪深两市同时有行情的概率极低（127110 这类债号段两市都有，
        // 才可能双命中）。**这个顺序是刻意的**：两所都命中时静默取 sh，让同一份数据每次
        // 判定出同一个结果（可复现、可 grep），而不是按网络返回先后随机。若确属深市标的，
        // 用户到编辑页改成 sz 即可；这里绝不做「猜一个更可能的」。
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

/** 名称里是否带「转债」证据（繁简归一后匹配，繁体「轉債」同样算证据）。只用于**否决**股票源改写，见 [decideAmbiguousProbe] 的说明。 */
internal fun hasBondNameEvidence(name: String): Boolean =
    NameMatchText.simplify(name).contains("转债")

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
 * 所以键按资产 id 分开。
 *
 * ## 四类键（全部以 [KEY_PREFIX] 开头，恢复备份时按前缀整批清）
 *
 * - `decided:<原因>`：已有结论，永不再探测（`rewrite` / `unchanged` / `both_hit` /
 *   `neither_hit` / `collision` / `asset_changed` / `given_up`）；
 * - `attempt_<n>`：**名称证据否决**（`StockHitWithoutNameEvidence`）累计次数。
 *   达到 [MAX_AMBIGUOUS_PROBE_ATTEMPTS] 次后转 `decided:given_up`；
 * - `unknown_<n>`：**网络/超时/仅旧缓存**（`Inconclusive`）累计次数。只用于诊断与选退避档位，
 *   **永不转 `given_up`**；
 * - `next_<epoch millis>`：`Inconclusive` 的下一次允许探测时刻（时间退避）。
 *
 * ## 两类「没拿到结论」为什么额度不同
 *
 * - 名称证据（股票源唯一命中但名称无「转债」）靠的是**用户可改的名称**，是全部判据里
 *   最不可靠的一条：给 3 次额度后定格，避免每轮启动白打三次请求。
 * - 网络/超时**不是数据问题，是环境问题**：三次可能全落在同一段断网或启动期无网窗口里。
 *   早先版本两者共用 3 次额度，第 3 次直接 `decided:given_up` —— 资产被**永久判死**，
 *   而用户没有单资产的「重新探测」入口，只能靠恢复备份触发 `resetRepairGuards`。
 *   现在网络类只做**时间退避**（见 [ambiguousProbeBackoffMillis]）：2 小时 → 6 小时 →
 *   之后固定 24 小时，永不放弃，也不会每轮启动都重试。
 *
 * ## 为什么名称证据不直接 settle
 *
 * 它靠用户可改的名称：一旦永久定格，用户之后把名字改成含「转债」就再也验不出来。
 * 反过来证据最可靠的「双命中 / 双查无」都已 settle。把最不确定的一条做得最不可逆是反的，
 * 所以给它额度而不是立即定格。
 *
 * 构造传 null 即纯内存实现（单测用），生产走 [create]。
 */
internal class AmbiguousProbeGuardStore internal constructor(
    private val prefs: SharedPreferences?
) {
    /** 纯内存实现的存储（键是完整 guard key，值是字符串；长整型也按字符串存）。 */
    private val memory = mutableMapOf<String, String>()

    /** 该候选是否已有结论（有结论就不再探测）。 */
    @Synchronized
    fun isSettled(assetId: Long): Boolean = settledReason(assetId) != null

    /** 已有结论的原因（`rewrite` / `both_hit` / `asset_changed` …）；没有结论返回 null。 */
    @Synchronized
    fun settledReason(assetId: Long): String? {
        val raw = read(keyOf(assetId)) ?: return null
        if (!raw.startsWith(SETTLED_PREFIX)) return null
        return raw.removePrefix(SETTLED_PREFIX)
    }

    /** 记一条结论：此后不再探测该资产，并把额度 / 退避痕迹一起清掉。 */
    @Synchronized
    fun markSettled(assetId: Long, reason: String) {
        write(keyOf(assetId), SETTLED_PREFIX + reason)
        // 结论已定：额度与退避时刻不再有意义，留着只会让诊断时误读「还剩几次」
        write(attemptKeyOf(assetId), null)
        write(unknownKeyOf(assetId), null)
        write(nextAttemptKeyOf(assetId), null)
    }

    /**
     * 名称证据否决累计了多少次。
     *
     * 已有结论（`decided:`）时返回 0：结论定了就不再重试，历史尝试次数没有意义，
     * 也不该被当成「还剩几次机会」再算一遍。
     */
    @Synchronized
    fun nameEvidenceAttempts(assetId: Long): Int =
        if (isSettled(assetId)) 0 else intValue(attemptKeyOf(assetId))

    /** 累加一次名称证据否决，返回累加后的次数。 */
    @Synchronized
    fun recordNameEvidenceAttempt(assetId: Long): Int {
        val next = nameEvidenceAttempts(assetId) + 1
        write(attemptKeyOf(assetId), next.toString())
        return next
    }

    /** 网络/超时/仅旧缓存「没查出来」累计了多少次（只作诊断与退避档位）。 */
    @Synchronized
    fun inconclusiveAttempts(assetId: Long): Int =
        if (isSettled(assetId)) 0 else intValue(unknownKeyOf(assetId))

    /** 累加一次「没查出来」，返回累加后的次数。 */
    @Synchronized
    fun recordInconclusiveAttempt(assetId: Long): Int {
        val next = inconclusiveAttempts(assetId) + 1
        write(unknownKeyOf(assetId), next.toString())
        return next
    }

    /** 该候选下一次允许探测的时刻（epoch millis）；0 表示没有退避、随时可探。 */
    @Synchronized
    fun nextAttemptAt(assetId: Long): Long = read(nextAttemptKeyOf(assetId))?.toLongOrNull() ?: 0L

    /** 记下退避：`now < atMillis` 之前不再让该候选进入探测。 */
    @Synchronized
    fun deferUntil(assetId: Long, atMillis: Long) {
        write(nextAttemptKeyOf(assetId), atMillis.toString())
    }

    /**
     * 该候选本轮是否该进入探测：没有结论，且退避时刻已到。
     *
     * 候选挑选与探测前的唯一入口 —— 用「已结算 or 未到点」一句判完，
     * 避免调用方各自拼条件时漏掉退避。
     */
    @Synchronized
    fun isReadyForProbe(assetId: Long, nowMillis: Long): Boolean =
        !isSettled(assetId) && nowMillis >= nextAttemptAt(assetId)

    private fun intValue(key: String): Int = read(key)?.toIntOrNull() ?: 0

    private fun read(key: String): String? =
        if (prefs == null) memory[key] else prefs.getString(key, null)

    private fun write(key: String, value: String?) {
        if (prefs == null) {
            if (value == null) memory.remove(key) else memory[key] = value
        } else {
            val editor = prefs.edit()
            if (value == null) editor.remove(key) else editor.putString(key, value)
            editor.apply()
        }
    }

    companion object {
        /** 守卫键前缀。恢复备份时按前缀整批清，见 `AssetRepository.resetRepairGuards`。 */
        const val KEY_PREFIX = "ambiguous_symbol_probe_"

        private const val SETTLED_PREFIX = "decided:"

        /** 各子键的分隔符：拼出来仍以 [KEY_PREFIX] 开头，恢复备份按前缀能一次清干净。 */
        private const val SUB_KEY_PREFIX = "sub_"

        private fun keyOf(assetId: Long): String = KEY_PREFIX + assetId

        private fun attemptKeyOf(assetId: Long): String = KEY_PREFIX + SUB_KEY_PREFIX + "attempt_" + assetId

        private fun unknownKeyOf(assetId: Long): String = KEY_PREFIX + SUB_KEY_PREFIX + "unknown_" + assetId

        private fun nextAttemptKeyOf(assetId: Long): String = KEY_PREFIX + SUB_KEY_PREFIX + "next_" + assetId

        /** 生产实现：与其它一次性修复共用 `stock_diary_repair` 偏好文件，恢复备份时一并清。 */
        fun create(context: Context): AmbiguousProbeGuardStore = AmbiguousProbeGuardStore(
            context.getSharedPreferences(RepairGuardKeys.PREFS, Context.MODE_PRIVATE)
        )

        /** 纯内存实现（单测用，不碰磁盘）。 */
        fun inMemory(): AmbiguousProbeGuardStore = AmbiguousProbeGuardStore(null)
    }
}

/**
 * 名称证据否决（`StockHitWithoutNameEvidence`）的额度：用满即转 `decided:given_up`。
 *
 * **只用于名称证据**。网络/超时类 `Inconclusive` 不再消耗这个额度，改走
 * [ambiguousProbeBackoffMillis] 的时间退避（理由见 [AmbiguousProbeGuardStore] 的 KDoc）。
 */
internal const val MAX_AMBIGUOUS_PROBE_ATTEMPTS = 3

/** 网络类 `Inconclusive` 第一次失败后的退避：2 小时。 */
internal const val AMBIGUOUS_PROBE_BACKOFF_FIRST_MS = 2 * 60 * 60 * 1000L

/** 网络类 `Inconclusive` 第二次失败后的退避：6 小时。 */
internal const val AMBIGUOUS_PROBE_BACKOFF_SECOND_MS = 6 * 60 * 60 * 1000L

/** 网络类 `Inconclusive` 第三次及以后的退避：固定 24 小时（有上限，不能无限增长到永久）。 */
internal const val AMBIGUOUS_PROBE_BACKOFF_MAX_MS = 24 * 60 * 60 * 1000L

/**
 * 第 [attempt] 次「网络没查出来」之后要等多久再探（纯函数，便于单测逐档断言）。
 *
 * 梯度：2 小时 → 6 小时 → 之后固定 24 小时。
 *
 * 为什么不是「一直重试」：某个常年联不上网的资产会在每次启动都白打三次请求。
 * 为什么不是「三次后放弃」：三次可能全落在同一段断网 / 启动期无网窗口里，
 * 而用户没有单资产的「重新探测」入口 —— 永久判死一个本来能修的资产，比多打几次请求严重。
 */
internal fun ambiguousProbeBackoffMillis(attempt: Int): Long = when {
    attempt <= 1 -> AMBIGUOUS_PROBE_BACKOFF_FIRST_MS
    attempt == 2 -> AMBIGUOUS_PROBE_BACKOFF_SECOND_MS
    else -> AMBIGUOUS_PROBE_BACKOFF_MAX_MS
}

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
 *   （`fund_` + 债号段的真基金走这条路，见 [decideAmbiguousProbe]；**不 settle 立即**，
 *   用满 [MAX_AMBIGUOUS_PROBE_ATTEMPTS] 次额度才放弃，见 [AmbiguousProbeGuardStore]）
 * @param inconclusive 「没查出来」（网络/超时/仅旧缓存）导致本轮无结论的条数。
 *   **永不放弃**：只记 `nextAttemptAt`，按 [ambiguousProbeBackoffMillis] 的时间退避后再试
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

/**
 * 已持久化的探测结论 → 资产详情页那一行中文提示（null = 不需要提示）。
 *
 * ## 为什么要这一行
 *
 * 双命中 / 双查无这两类结论**刻意不改库**（改了就可能把用户资产改成错的品种，见
 * [decideAmbiguousProbe]），可它们从前只打在 WARN 日志里：用户看到的只是「这只标的
 * 价格一直不更新」，没有任何地方告诉他「因为代码在两个源都能查到 / 都查不到」。
 *
 * ## 为什么只读、不重新探测
 *
 * 结论在 [AmbiguousProbeGuardStore] 里已经持久化成 `decided:<原因>`，读一次偏好即可；
 * 详情页每进一次就打三个源的网络，等于把启动期一次性任务变成用户交互级任务。
 *
 * 文案刻意区分两类原因：**都查不到**要用户核对代码，**两边都有**要用户到编辑页确认品种。
 */
internal fun ambiguousProbeHint(reason: String?): String? = when (reason) {
    AmbiguousSymbolProbe.REASON_NEITHER_HIT ->
        "代码在股票源与基金源都查不到，请核对该代码是否正确"

    AmbiguousSymbolProbe.REASON_BOTH_HIT ->
        "该代码在股票源与基金源都能查到（存在歧义），已保留当前品种，请到编辑页确认"

    else -> null
}

/** 生产读法：取该资产已落定的探测结论并翻译成提示；没有结论时返回 null。 */
internal fun ambiguousProbeHintFor(context: Context, assetId: Long): String? =
    ambiguousProbeHint(AmbiguousProbeGuardStore.create(context).settledReason(assetId))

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
 * ## 放弃策略（三条边界，取舍都是「宁可修不掉，也不搬错数据」）
 *
 * - 有结论的判定（双命中 / 双查无 / 改写成功 / 判定不通过）→ `decided:` 永不再探；
 * - 名称证据否决 → [MAX_AMBIGUOUS_PROBE_ATTEMPTS] 次额度，用满才 `decided:given_up`；
 * - 网络/超时/仅旧缓存 → **不放弃**，只记 `nextAttemptAt`，按 [ambiguousProbeBackoffMillis]
 *   退避（2h → 6h → 24h 封顶）。早先版本这种情形也在第 3 次 `given_up`，等于把一次
 *   断网窗口变成永久判死，且用户没有单资产重探入口。
 *
 * @param store 读取端口（资产与分红除息日）
 * @param renamer 三表一致改写端口
 * @param prober 单源探测端口（生产实现 [UnifiedPriceProber]）
 * @param guard 逐候选守卫（结论 / 名称证据额度 / 网络退避）
 * @param failedAssetIds 最近一次同步失败的资产 id，仅用于排探测优先级
 * @param nowMillis 时钟（单测注入假时钟以验证预算截断与退避到期）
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
        // 已有结论的资产、以及还没到退避时刻的资产，在**截断之前**排除。反过来先截断再过滤会饥饿：
        // 库里 id 小的 10 条脏数据一旦判完，就会永久占满 10 个名额，
        // id 更大的候选每轮都被过滤掉、一次请求也发不出去。
        val now = startedAt
        val excluded = assets
            .filter { !guard.isReadyForProbe(it.id, now) }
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
                    // 所以**这一轮**不改，走「名称证据额度」（3 次），不写 decided 立即放弃。
                    //
                    // 为什么不立即 settle：这条路的证据恰恰是**最不可靠**的那一类（靠用户可改的名称），
                    // 一旦永久定格，用户之后把名字改成含「转债」也永远验不出来；
                    // 而证据最可靠的「双命中/双查无」都已经 settle，把最不确定的一条做得最不可逆是反的。
                    noNameEvidence++
                    val attempts = guard.recordNameEvidenceAttempt(candidate.assetId)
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
                    // 网络/超时/仅旧缓存：**永不放弃**，只按时间退避。
                    //
                    // 早先版本与名称证据共用 3 次额度、第 3 次直接 markSettled(given_up)，
                    // 后果是「三次网络抖动就把这条资产永久判死」，而用户没有单资产重探入口。
                    // 网络失败是环境问题不是数据问题，所以这里不写 decided，只写 nextAttemptAt：
                    // 2 小时 → 6 小时 → 之后固定 24 小时（见 ambiguousProbeBackoffMillis）。
                    val attempts = guard.recordInconclusiveAttempt(candidate.assetId)
                    val backoff = ambiguousProbeBackoffMillis(attempts)
                    val nextAt = nowMillis() + backoff
                    guard.deferUntil(candidate.assetId, nextAt)
                    // 逐候选一行 INFO：一轮最多 10 行，谈不上打爆日志
                    AppLogger.i(
                        "歧义符号探测：第 $attempts 次未取得结论（网络/超时/仅旧缓存），" +
                            "退避 ${backoff / 60_000} 分钟后重试（nextAttemptAt=$nextAt）" +
                            " assetId=${candidate.assetId} symbol=${candidate.oldSymbol}" +
                            " ${decision.evidence}",
                        TAG
                    )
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
            // 放弃而不是冒险：合并资产要用户确认，删分红记录更不可以，
            // 而按「被多条资产共用的 symbol」整表迁移会把别的账户的历史一起搬走。
            // 记结论避免每次启动重复尝试（grep「歧义符号探测：落库放弃」/「放弃改名」）。
            val head = if (verdict is RenameVerdict.SymbolShared) {
                "歧义符号探测：放弃改名（${describe(verdict)}）"
            } else {
                "歧义符号探测：落库放弃（判定唯一命中但无法安全迁移；${describe(verdict)}）"
            }
            AppLogger.w(
                "$head" +
                    " assetId=${candidate.assetId} symbol=${candidate.oldSymbol}" +
                    " 目标=${decision.newSymbol} ${decision.evidence}",
                TAG
            )
            guard.markSettled(candidate.assetId, REASON_COLLISION)
            return RewriteOutcome.ABANDONED
        }

        return try {
            when (
                renamer.renameSymbol(
                    assetId = candidate.assetId,
                    oldSymbol = candidate.oldSymbol,
                    newSymbol = decision.newSymbol,
                    newType = decision.newType
                )
            ) {
                RenameApplyResult.APPLIED -> {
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
                }

                RenameApplyResult.ASSET_CHANGED -> {
                    // 事务内的条件更新命中 0 行：这条资产在判定之后被改过（用户编辑 / 同步写回）。
                    // 一行都没覆盖、三张表一行都没迁，保持用户编辑后的样子。
                    // 记结论避免每次启动重复探测同一条已被用户改过的记录。
                    AppLogger.w(
                        "歧义符号探测：落库放弃（资产已被修改）" +
                            " assetId=${candidate.assetId} 期望旧 symbol=${candidate.oldSymbol} 实际已变" +
                            " 目标=${decision.newSymbol} ${decision.evidence}",
                        TAG
                    )
                    guard.markSettled(candidate.assetId, REASON_ASSET_CHANGED)
                    RewriteOutcome.ABANDONED
                }

                RenameApplyResult.TARGET_TAKEN -> {
                    // 事务内复查发现目标符号已被另一条资产占用（轮次快照没看见的新增）。
                    // 写进去就是两行同 symbol，快照聚合会把持仓算错，所以放弃。
                    AppLogger.w(
                        "歧义符号探测：落库放弃（目标符号已被占用，快照未看见）" +
                            " assetId=${candidate.assetId} symbol=${candidate.oldSymbol}" +
                            " 目标=${decision.newSymbol} ${decision.evidence}",
                        TAG
                    )
                    guard.markSettled(candidate.assetId, REASON_COLLISION)
                    RewriteOutcome.ABANDONED
                }
            }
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
        // 「宁可修不掉，也不搬错数据」：另一条资产也用着同一个源 symbol，而分红/流水
        // 没有 account 列，按 oldSymbol 整表迁移无法区分归属
        is RenameVerdict.SymbolShared ->
            "该 symbol 被 ${verdict.sharedWith.size + 1} 条资产共用" +
                "（另有 ${verdict.sharedWith}），分红/流水无 account 列无法区分归属"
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

        /** 事务内条件更新命中 0 行：资产在判定之后被用户/同步改过，放弃且不迁三表。 */
        const val REASON_ASSET_CHANGED = "asset_changed"

        /** 名称证据额度用尽（网络类 `Inconclusive` **不再**产生这个结论）。 */
        const val REASON_GIVEN_UP = "given_up"
    }
}
