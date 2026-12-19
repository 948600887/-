package com.example.stockdiary.network

import com.example.stockdiary.common.APIEndpoints
import com.example.stockdiary.common.BoundedTtlCache
import com.example.stockdiary.common.CacheConfig
import com.example.stockdiary.common.PriceCacheClearRegistry
import com.example.stockdiary.common.Result
import com.example.stockdiary.common.ThreeStateCircuitBreaker
import com.example.stockdiary.utils.AppLogger
import com.example.stockdiary.utils.StockCodeManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.util.Calendar
import java.util.TimeZone

/**
 * 基金前十大持仓明细的取数入口：**纯内存缓存**，不落 Room、不建 DAO、不升库版本。
 *
 * ## 为什么是纯内存缓存
 *
 * 持仓明细是**可重抓的派生数据**（季报披露的前十大，纯 JSON 约 2KB/只），
 * 不是用户资产。为它加一张表就要走 v18→v19 migration，而 A7 门禁明确锁死
 * 「本机无 adb，v19 迁移无法真机端到端验证」——这类不可验证的改动不值得。
 * 进程重启后缓存清空，进页面重新抓即可，UI 无需提示。
 *
 * ## 缓存与新鲜度（2026-12-19 起分级）
 *
 * - key = 基金代码，value = [FundHoldingParser.Snapshot]（含报告期 + 抓取时刻 + 来源）；
 * - **TTL 跟着快照来源走**（见 [ttlMs]）：半年报 / 年报全量 7 天、季报明细 1 天、
 *   移动端回落仍 6 小时。数据源升级后单只全量 150~250KB，统一按 6 小时重抓纯属浪费
 *   （109 只一轮 15~25MB）；
 * - 上限 128 只，超限时 [BoundedTtlCache.trim] 按过期 / 写入时间淘汰。全量快照解析后
 *   每只约 500 行持仓对象（约 60KB），128 只约 7~8MB，可接受；缓存里存的是解析结果，
 *   不是 150~250KB 的原始 HTML。
 * - `forceRefresh=true` 跳过 TTL 直接回源，手动刷新按钮走这条路。
 *
 * ## 熔断是**本链路自己**的，但口径与净值源对齐
 *
 * 连续失败计数 / 进程级禁用闸都是本对象独有的实例，**不与净值源
 * [FundAPI] 共享**。理由：两个接口、两种频度、两种失败含义，净值源熔断
 * 不该让穿透页也拿不到数据，反之亦然。
 *
 * 但**失败分类**必须与净值源同口径（见 [FundHoldingParser.FailureKind]）：
 * - 只有源级失败（网络/网关/接口契约）计入连续失败，单只基金的数据缺口不计；
 * - 任一成功立即清零并闭路；
 * - 达到阈值后只暂停 [COOLDOWN_MS]（不是进程级粘死），冷却到期或用户手动刷新都放行。
 *
 * 2026-12-18 审查 P0-2：旧实现把「任何异常」都算失败且一开闸就永不恢复，
 * 库里 3 只异常代码就能把整页永久禁用、刷新按钮也救不回。
 */
interface FundHoldingLoader {
    suspend fun getHoldings(fundCode: String, forceRefresh: Boolean = false): Result<FundHoldingParser.Snapshot>
}

object FundHoldingAPI : FundHoldingLoader {
    const val TAG = "FundHoldingAPI"

    /**
     * 内存缓存上限。2026-12-18 从 64 提到 128：真机实测用户持有 109 只基金，
     * 64 会在一轮抓取中把早期抓到的基金挤出缓存，导致二次进入/详情重抓、对有风控的
     * 接口造成不必要的重复请求。128 覆盖当前规模并留有余量；仍超则按写入时间淘汰最旧。
     */
    internal const val MAX_ENTRIES = 128

    /** 连续失败阈值：与净值源同口径（3 次），但计数实例独立。 */
    private const val FAILURE_THRESHOLD = 3

    /** 失败时间窗：两次失败间隔超过 10 分钟就不算同一轮故障。 */
    private const val FAILURE_WINDOW_MS = 10 * 60 * 1000L

    /**
     * 熔断后的暂停时长：60s，与净值/分红链路的限流退避同口径。
     *
     * 不用「进程级粘死」：这是用户主动打开的只读页，一开闸就永不自愈会让刷新按钮
     * 变成死键（2026-12-18 审查 P0-2）。
     */
    private const val COOLDOWN_MS = 60_000L

    /**
     * 覆盖率低于这个值（百分数值）时，额外问一次移动端接口只为拿 `ETFCODE`。
     *
     * 档案接口（[APIEndpoints.Eastmoney.FUND_ARCHIVES_PATH]）不返回 `Datas.ETFCODE`，
     * 而联接基金的二次穿透判据正是它。联接基金在档案接口里的股票行占比只有 0.4%~1.9%
     * （实测 000961 = 1.87%、110020 = 0.44%），所以「覆盖很低」正好是它们的特征：
     * 只对这批基金补一次移动端请求，其余基金不为拿 ETFCODE 多付一次请求。
     * 20.0 与 `LookthroughEtfResolver.FEEDER_TOP10_MAX_PERCENT` 同口径（此处不复用常量是
     * 为了不让 network 层反向依赖 calculator 层；两处漂移由单测钉住）。
     */
    private const val LOW_COVERAGE_FEEDER_PROBE = 20.0

    private val client = NetworkClient.fundClient
    private val cache = BoundedTtlCache<String, FundHoldingParser.Snapshot>(MAX_ENTRIES)
    private val failureWindow = ConsecutiveFailureWindow(
        threshold = FAILURE_THRESHOLD,
        windowMs = FAILURE_WINDOW_MS
    )
    private val gate = ThreeStateCircuitBreaker(
        cooldownMs = COOLDOWN_MS,
        probeTimeoutMs = 0L,
        // 本链路不用 HALF_OPEN 单探针：冷却到期直接放行整批（页面是用户触发的短时任务，
        // 不存在后台轮询），到期判定见 getHoldings 的 blockedUntil 分支。
        allowProbe = { false }
    )

    init {
        // 清缓存注册制：设置页「清空缓存」也要能清掉持仓快照，避免与净值源的维护链分家。
        PriceCacheClearRegistry.register("fund-holding") { clearCache() }
    }

    /**
     * 回源注入点，默认走真实网络。JVM 单测替换成假源即可钉死缓存 / 熔断语义。
     *
     * 生产代码永不改写它；[resetForTesting] 负责在用例之间恢复出厂值。
     */
    @Volatile
    internal var holdingSource: suspend (String) -> FundHoldingParser.Snapshot = { code ->
        fetchFromNetwork(code)
    }

    /**
     * 档案接口（网页端）的原始响应取数点：`(基金码, 年, 月, 是否债券)` → 响应体。
     *
     * 与 [holdingSource] 分开是为了让单测能**只替换网络**、保留真实的
     * 「档案 → 债券 → 移动端」编排与解析（那是本类最容易写错的部分）。
     */
    @Volatile
    internal var archiveFetcher: suspend (String, Int, Int, Boolean) -> String = { code, year, month, bond ->
        fetchArchive(code, year, month, bond)
    }

    /** 移动端接口的取数点（回落路径）：返回已解析的快照；注入点同样只为单测。 */
    @Volatile
    internal var mobileFetcher: suspend (String) -> FundHoldingParser.Snapshot = { code ->
        fetchFromMobile(code)
    }

    /**
     * 时钟注入点：默认系统时间。单测用它推进「冷却到期」而不真的等 60s。
     *
     * 只影响 TTL / 熔断冷却判定，不参与报文内容。
     */
    @Volatile
    internal var nowProvider: () -> Long = { System.currentTimeMillis() }

    override suspend fun getHoldings(
        fundCode: String,
        forceRefresh: Boolean
    ): Result<FundHoldingParser.Snapshot> = withContext(Dispatchers.IO) {
        val code = fundCode.trim()
        if (code.isEmpty()) {
            return@withContext Result.failure("基金代码为空，无法抓取持仓")
        }

        val now = nowProvider()
        val cached = cache.get(code)
        if (!forceRefresh && cached != null && now - cached.timestamp < ttlMs(cached.value)) {
            return@withContext Result.success(cached.value.copy(isFromCache = true))
        }

        // 熔断闸：冷却期内直接失败；冷却到期或用户手动刷新都重新放行。
        // 手动刷新（forceRefresh）视为用户主动要求重试——不 reset 的话，页面上的刷新按钮
        // 在熔断后永远救不回来，只能杀进程（2026-12-18 审查 P0-2）。
        if (gate.isUnavailable()) {
            if (forceRefresh || now >= gate.blockedUntil()) {
                resetBreaker()
            } else {
                return@withContext Result.failure(
                    IllegalStateException(
                        "基金持仓源连续失败，冷却中（约 ${COOLDOWN_MS / 1000}s 后自动重试，或点刷新）"
                    )
                )
            }
        }

        try {
            val snapshot = holdingSource(code)
            // 任一成功即闭路：熔断只在「连续源级失败」时维持。
            resetBreaker()
            cache.put(code, snapshot, now)
            cache.trim(now - CacheConfig.FUND_HOLDING_TTL_MS)
            Result.success(snapshot)
        } catch (e: CancellationException) {
            throw e
        } catch (e: FundHoldingParser.FundHoldingParseException) {
            noteFailure(code, e, e.kind)
            Result.failure(e)
        } catch (e: Exception) {
            noteFailure(code, e, FundHoldingParser.FailureKind.SOURCE)
            Result.failure(e)
        }
    }

    /**
     * 缓存新鲜度**按快照来源分级**（2026-12-19 数据源升级）。
     *
     * - 半年报 / 年报全量（[FundHoldingParser.SOURCE_ARCHIVE_FULL]）：7 天。
     *   一年只披露两次，报告期内数据不变；单只 150~250KB，短 TTL 纯浪费流量。
     * - 季报明细（[FundHoldingParser.SOURCE_ARCHIVE_QUARTER]）：1 天。
     * - 债券 / 空表 / 移动端回落：沿用 6 小时（历史口径，变化最快的是季报前十大）。
     *
     * 用**快照自己的来源**而不是「请求参数」判定：缓存里可能同时存在同一只基金的
     * 全量快照与季报快照（报告期滚动后），TTL 必须跟着那份数据走。
     */
    private fun ttlMs(snapshot: FundHoldingParser.Snapshot): Long = when (snapshot.source) {
        FundHoldingParser.SOURCE_ARCHIVE_FULL -> CacheConfig.FUND_ARCHIVE_FULL_TTL_MS
        FundHoldingParser.SOURCE_ARCHIVE_QUARTER -> CacheConfig.FUND_ARCHIVE_QUARTER_TTL_MS
        else -> CacheConfig.FUND_HOLDING_TTL_MS
    }

    /**
     * 清零失败计数与熔断闸。
     *
     * **计数必须和闸一起清**：只清闸不清计数的话，冷却到期后第一次失败就会
     * 立刻凑满阈值重新开闸，等于每 60s 只放一只基金过去——「可恢复」形同虚设。
     */
    private fun resetBreaker() {
        failureWindow.reset()
        gate.reset()
    }

    /**
     * 记一次失败，并按 [FundHoldingParser.FailureKind] 决定要不要喂熔断。
     *
     * 符号级失败（代码不存在 / 单行占比非法 / 缺报告期）只记日志，不计数：
     * 库里 3 只异常代码不该让整页永久不可用。只有源级失败才累计到阈值并开闸。
     */
    private fun noteFailure(
        code: String,
        e: Exception,
        kind: FundHoldingParser.FailureKind
    ) {
        if (kind == FundHoldingParser.FailureKind.SYMBOL) {
            AppLogger.w("抓取基金持仓失败（单只标的，不计熔断）: $code ${e.message}", TAG)
            return
        }
        val failures = failureWindow.recordFailure()
        if (failures >= FAILURE_THRESHOLD) {
            gate.tryOpenIfClosed(nowProvider())
            AppLogger.w(
                "基金持仓源连续失败 $failures 次（最后一只 $code），暂停 ${COOLDOWN_MS / 1000}s: ${e.message}",
                TAG
            )
        }
        AppLogger.w("抓取基金持仓失败: $code ${e.message}", TAG)
    }

    /** 清掉内存缓存（进程重启等价物）；手动「清空缓存」入口与单测复位共用。 */
    fun clearCache() {
        cache.clear()
    }

    /**
     * 单测专用：把源、缓存、失败计数、熔断闸一起恢复出厂值。
     *
     * 这些是进程级单例状态，一个用例改了不还原会污染同批其它用例。
     */
    internal fun resetForTesting() {
        holdingSource = { code -> fetchFromNetwork(code) }
        archiveFetcher = { code, year, month, bond -> fetchArchive(code, year, month, bond) }
        mobileFetcher = { code -> fetchFromMobile(code) }
        nowProvider = { System.currentTimeMillis() }
        failureWindow.reset()
        gate.reset()
        cache.clear()
        // 档案流量闸也是进程级单例：令牌 / 514 熔断 / 负缓存必须一起复位。
        FundArchiveTrafficGate.resetForTesting()
    }

    /** 当前连续失败次数（单测用） */
    internal fun failureCount(): Int = failureWindow.count()

    /** 本链路是否已熔断（单测用） */
    internal fun isDisabled(): Boolean = gate.isUnavailable()

    /**
     * 把调用方传入的归一键换成接口要的 FCODE（**6 位纯数字**）。
     *
     * 调用方传的是 `LookthroughSymbolNormalizer.normalizeFund` 的结果，实际有两种形态：
     * - 场外基金：`fund_012350`（带 `fund_` 前缀，用于 UI / 缓存归并）；
     * - 场内 ETF / LOF / REIT 以及被 `inferMarketPrefix` 推成 sz 的部分场外基金：
     *   `sh515080` / `sh508080` / `sz159915` / `sz000961`（市场前缀 + 6 位数字）。
     *
     * `FundMNInverstPosition` 只认**纯数字**基金码：带 `fund_` 或 `sh/sz/bj` 前缀都会
     * 静默返回 `Success=true` 但 `Expansion` / `fundStocks` 为空（2026-12-18 真机 109 只
     * 全挂、以及穿透 43/109 后仍失败 11 只的两个根因），解析器随之抛「缺少报告期」。
     *
     * ⚠️ 这里剥 `sh/sz/bj` 是**基金码**语义，不是股票码语义：`requestFcode` 只服务基金
     * 持仓请求，`sh600519` 这种入参同样会被剥成 `600519`（不再「原样保留」）；别把本函数
     * 当通用股票代码清洗器复用。
     *
     * 具体规则收口在 [StockCodeManager.fundRequestCode]（大小写不敏感），分红链路共用同一份；
     * 这里保留薄封装只为让既有回归测试继续钉住「持仓请求码」这条契约。
     */
    internal fun requestFcode(normalizedKey: String): String =
        StockCodeManager.fundRequestCode(normalizedKey)

    /**
     * 真实回源：**档案接口优先，移动端回落**（2026-12-19 数据源升级）。
     *
     * ## 编排顺序
     *
     * 1. 网页端档案 `type=jjcc` 按「最新全量期 → 最新季报期」逐个请求，同一响应内多个
     *    报告期取**覆盖率更高**的那份（产品口径）。全量期是半年报 / 年报，
     *    实测能覆盖 90%~99% 净值；季报期也能给到 40~80 行明细（19%~28%），
     *    而移动端只有前十大（9%~22%）。
     * 2. 股票档案一行可用行都没有时，再问 `type=zqcc`（债券持仓）——债券 ETF 的
     *    `jjcc` 是空表（实测 511010 年报 12 只债券、5KB），不补这一步会被误判成抓取失败。
     * 3. 仍然没有 → 回落移动端 [fetchFromMobile]（旧接口保留，不删）。
     *
     * 覆盖率低于 [LOW_COVERAGE_FEEDER_PROBE] 时额外问一次移动端，只为补 `ETFCODE`
     * /`ETFSHORTNAME`：联接基金在档案接口里的股票行只有 0.4%~1.9%，没有 ETFCODE
     * 就无法二次穿透（[LookthroughEtfResolver] 的判据），这一份快照本身照常使用。
     *
     * ## 货币 ETF 不是失败
     *
     * 货币 ETF 的 `jjcc` / `zqcc` 都是空表（实测 511990 返回 50 字节空 content）。
     * 空表按**成功快照**返回（`source=SOURCE_ARCHIVE_EMPTY`），由计算层归到
     * 「无股票敞口」而不是「抓取失败」。
     *
     * ## 流量闸（2026-12-19 线上 514 事故）
     *
     * 每次 `archiveFetcher` 前都过 [FundArchiveTrafficGate]：先取令牌（4 次/秒），
     * 再判熔断 / 负缓存。见到一次 514 就 `markThrottled` 并**当轮立刻停手**，
     * 后面的基金不再打档案，直接回落移动端且快照标 `archiveThrottled=true`。
     */
    private suspend fun fetchFromNetwork(code: String): FundHoldingParser.Snapshot {
        val fcode = requestFcode(code)
        val numericFcode = fcode.length == 6 && fcode.all { it.isDigit() }
        // 档案闸已关（514 熔断 / 这只基金自己的 514 负缓存）：整条档案路跳过，
        // 直接回落移动端，并把快照标成「因限流回落」供覆盖率卡区分口径。
        val archiveAllowed = numericFcode && FundArchiveTrafficGate.canUseArchive(code)
        var archiveThrottled = numericFcode && !archiveAllowed
        var archiveError: Exception? = null

        if (archiveAllowed) {
            val plan = archivePlan(nowProvider())
            for (query in plan) {
                // 并发里别的基金已经撞上 514：本轮立即停手，不再打档案。
                if (!FundArchiveTrafficGate.canUseArchive(code)) {
                    archiveThrottled = true
                    break
                }
                val body = try {
                    FundArchiveTrafficGate.acquire()
                    archiveFetcher(fcode, query.year, query.month, false)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: FundArchiveTrafficGate.ThrottledException) {
                    // 514 只由 fetchArchive 抛；注入点单测同样用它模拟。
                    archiveError = e
                    FundArchiveTrafficGate.markThrottled(code)
                    archiveThrottled = true
                    break
                } catch (e: Exception) {
                    archiveError = e
                    continue
                }
                // 档案返回 200：清零 514 计数（移动端回落成功**不**清零）。
                FundArchiveTrafficGate.markArchiveOk(code)
                val periods = try {
                    FundArchivesParser.parseStockArchive(body, code)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    archiveError = e
                    continue
                }
                val best = FundArchivesParser.pickBest(periods) ?: continue
                val snapshot = snapshotOf(code, best, query.source)
                return withFeederInfo(snapshot, code)
            }

            // 债券 ETF：股票表为空不等于「没持仓」，改问债券表。
            // 本轮已被 514 打断（含并发里别的基金触发的熔断）就不再打——514 是源级拒绝，
            // 多打一次只会更糟。
            if (!archiveThrottled && !FundArchiveTrafficGate.canUseArchive(code)) {
                archiveThrottled = true
            }
            if (!archiveThrottled) {
                val bondQuery = plan.first()
                val bond = try {
                    FundArchiveTrafficGate.acquire()
                    val body = archiveFetcher(fcode, bondQuery.year, bondQuery.month, true)
                    FundArchiveTrafficGate.markArchiveOk(code)
                    FundArchivesParser.parseBondArchive(body, code)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: FundArchiveTrafficGate.ThrottledException) {
                    archiveError = e
                    FundArchiveTrafficGate.markThrottled(code)
                    archiveThrottled = true
                    null
                } catch (e: Exception) {
                    archiveError = e
                    null
                }
                if (bond != null && bond.bondCount > 0) {
                    return FundHoldingParser.Snapshot(
                        fundCode = code,
                        reportDate = bond.reportDate,
                        stocks = emptyList(),
                        bondCount = bond.bondCount,
                        fofCount = 0,
                        bondRatioPercent = bond.bondRatioPercent,
                        fofRatioPercent = 0.0,
                        coveragePercent = 0.0,
                        source = FundHoldingParser.SOURCE_ARCHIVE_BOND
                    )
                }
            }
        }

        val mobile = try {
            // 走注入点而不是直调 fetchFromMobile：单测要能只替换网络、保留本条编排。
            mobileFetcher(code)
        } catch (e: CancellationException) {
            throw e
        } catch (e: FundHoldingParser.FundHoldingParseException) {
            // 档案接口与移动端都失败时，把档案侧的真实原因抛出去（通常是网络 / 反爬），
            // 而不是移动端那句「缺少报告期」——后者会把人往「这只基金没披露」上带。
            val cause = archiveError
            if (cause is FundArchiveTrafficGate.ThrottledException) throw cause
            if (cause is FundHoldingParser.FundHoldingParseException &&
                cause.kind == FundHoldingParser.FailureKind.SOURCE
            ) {
                throw cause
            }
            throw e
        } catch (e: Exception) {
            throw archiveError ?: e
        }
        return if (archiveThrottled) mobile.copy(archiveThrottled = true) else mobile
    }

    /**
     * 低覆盖快照补 `ETFCODE`：只为让联接基金能走二次穿透。
     *
     * 移动端自己失败**不影响**这份快照——它的股票行是完整的，缺的只是「目标 ETF 是谁」。
     */
    private suspend fun withFeederInfo(
        snapshot: FundHoldingParser.Snapshot,
        code: String
    ): FundHoldingParser.Snapshot {
        if (snapshot.coveragePercent > LOW_COVERAGE_FEEDER_PROBE) return snapshot
        return try {
            val mobile = mobileFetcher(code)
            if (mobile.etfCode.isBlank()) {
                snapshot
            } else {
                snapshot.copy(etfCode = mobile.etfCode, etfName = mobile.etfName)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.v("补 ETFCODE 失败（不影响本次快照）: $code ${e.message}", TAG)
            snapshot
        }
    }

    /** 档案接口一个报告期的解析结果 → 快照。 */
    private fun snapshotOf(
        code: String,
        period: FundArchivesParser.Period,
        source: String
    ): FundHoldingParser.Snapshot = FundHoldingParser.Snapshot(
        fundCode = code,
        reportDate = period.reportDate,
        stocks = period.stocks,
        bondCount = period.bondCount,
        fofCount = 0,
        bondRatioPercent = period.bondRatioPercent,
        fofRatioPercent = 0.0,
        coveragePercent = period.coveragePercent,
        source = source
    )

    /** 档案接口的一次候选请求。 */
    internal data class ArchiveQuery(val year: Int, val month: Int, val source: String)

    /**
     * 按当前日期给出档案接口的候选报告期：**先最新全量期（半年报 / 年报），再最新季报期**。
     *
     * 披露节奏（法定截止日）：季报 4/30、半年报 8/31、年报次年 3/31。所以：
     * - 9 月及以后：本年半年报（6 月）已披露 → 全量期 = (本年, 6)；否则……
     * - 4~8 月：只有上年年报（12 月）是全量；
     * - 1~3 月：上年半年报（6 月）是最近的全量（上年年报 3/31 才截止，可能还没出）。
     *
     * 季报候选用于「新基金 / 报表还没出全量」的兜底，取最近一个已过披露日的季末。
     * 两个候选都是**月份**语义，与接口的 `month` 参数一一对应（3/6/9/12）。
     */
    internal fun archivePlan(nowMillis: Long): List<ArchiveQuery> {
        val calendar = Calendar.getInstance(TimeZone.getTimeZone("Asia/Shanghai")).apply {
            timeInMillis = nowMillis
        }
        val year = calendar.get(Calendar.YEAR)
        val month = calendar.get(Calendar.MONTH) + 1

        val full = when {
            month >= 9 -> ArchiveQuery(year, 6, FundHoldingParser.SOURCE_ARCHIVE_FULL)
            month >= 4 -> ArchiveQuery(year - 1, 12, FundHoldingParser.SOURCE_ARCHIVE_FULL)
            month >= 3 -> ArchiveQuery(year - 1, 12, FundHoldingParser.SOURCE_ARCHIVE_FULL)
            else -> ArchiveQuery(year - 1, 6, FundHoldingParser.SOURCE_ARCHIVE_FULL)
        }
        val quarter = when {
            month >= 11 -> ArchiveQuery(year, 9, FundHoldingParser.SOURCE_ARCHIVE_QUARTER)
            month >= 5 -> ArchiveQuery(year, 3, FundHoldingParser.SOURCE_ARCHIVE_QUARTER)
            else -> ArchiveQuery(year - 1, 9, FundHoldingParser.SOURCE_ARCHIVE_QUARTER)
        }
        return listOf(full, quarter)
    }

    /** 网页端档案接口：桌面 UA + Referer（移动端 UA 反而拿不到，与移动端接口相反）。 */
    private suspend fun fetchArchive(
        fcode: String,
        year: Int,
        month: Int,
        bond: Boolean
    ): String {
        val url = APIEndpoints.Eastmoney.BASE_URL +
            APIEndpoints.Eastmoney.FUND_ARCHIVES_PATH +
            "?type=${if (bond) "zqcc" else "jjcc"}" +
            "&code=$fcode&topline=10&year=$year&month=$month&rt=0.1"
        AppLogger.v(AppLogger.sanitizeForLog("GET $url"), TAG)
        val request = Request.Builder()
            .url(url)
            .addHeader("User-Agent", APIEndpoints.Headers.USER_AGENT)
            .addHeader("Referer", "${APIEndpoints.Eastmoney.BASE_URL}/ccmx_$fcode.html")
            .build()
        val response = client.newCall(request).execute()
        response.use {
            if (it.code == FundArchiveTrafficGate.THROTTLE_HTTP_CODE) {
                // 东财的「请求过密」：单独一类，编排层据此当轮停用档案并回落移动端。
                throw FundArchiveTrafficGate.ThrottledException(
                    "档案源 HTTP ${it.code}: fundCode=$fcode"
                )
            }
            if (!it.isSuccessful) {
                throw FundHoldingParser.FundHoldingParseException(
                    "档案源 HTTP ${it.code}: fundCode=$fcode",
                    FundHoldingParser.FailureKind.SOURCE
                )
            }
            return ResponseBodyLimits.readTextLimited(it.body)
                ?: throw FundHoldingParser.FundHoldingParseException(
                    "档案响应体为空或超过大小上限: fundCode=$fcode",
                    FundHoldingParser.FailureKind.SOURCE
                )
        }
    }

    /** 移动端回落：只带 UA + Referer，不额外塞 Accept / Accept-Encoding（主链路口径不动）。 */
    private suspend fun fetchFromMobile(code: String): FundHoldingParser.Snapshot {
        val fcode = requestFcode(code)
        val url = APIEndpoints.Eastmoney.MOBILE_BASE_URL +
            APIEndpoints.Eastmoney.FUND_HOLDINGS_PATH +
            "?FCODE=$fcode&deviceid=Wap&plat=Wap&product=EFund&version=2.0.0"
        AppLogger.v(AppLogger.sanitizeForLog("GET $url"), TAG)

        val request = Request.Builder()
            .url(url)
            // 移动端接口必须带手机 UA：桌面 UA 会返回 ErrCode=61136403（真机实测 109 只全挂）。
            .addHeader("User-Agent", APIEndpoints.Headers.MOBILE_UA)
            .addHeader("Referer", APIEndpoints.Headers.EASTMONEY_REFERER)
            .build()

        val response = client.newCall(request).execute()
        response.use {
            if (!it.isSuccessful) {
                throw FundHoldingParser.FundHoldingParseException(
                    "持仓源 HTTP ${it.code}: fundCode=$code",
                    FundHoldingParser.FailureKind.SOURCE
                )
            }
            val body = ResponseBodyLimits.readTextLimited(it.body)
                ?: throw FundHoldingParser.FundHoldingParseException(
                    "持仓响应体为空或超过大小上限: fundCode=$code",
                    FundHoldingParser.FailureKind.SOURCE
                )
            return FundHoldingParser.parse(body, code)
        }
    }
}
