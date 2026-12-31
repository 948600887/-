package com.example.stockdiary.network

import com.example.stockdiary.utils.AppLogger
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * 按 **host** 共享的流量闸：同一域名共用一个令牌桶、一套 514/429 熔断与负缓存，
 * 不同域名互不影响。
 *
 * ## 为什么按 host 共享（2026-12-30）
 *
 * 12-19 线上 514 事故后，各条链路各自补了互不相识的节流：
 * - `FundArchiveTrafficGate`：档案 jjcc/zqcc + 移动端持仓 + 画像 + 中证 jbgk 共用 1 次/秒桶、
 *   45 分钟熔断（但它把 `fundf10` 与 `fundmobapi` 两个不同域名混在同一只桶里）；
 * - `FundDividendApiService`：fhsp 自己一条 1 秒匀速闸 + 60 秒限流退避 + 整源熔断；
 * - `FundAPI`：轻量/legacy 各自一条 60 秒主机退避，没有令牌桶；
 * - `EastmoneyDividendApiService` / `EastmoneyFundDividendAnnualApiService`：只有 DNS 退避或没有节流；
 * - 价格同步的新浪/腾讯/东财退市/中证权重：没有共享预算，只靠各自并发信号量。
 *
 * 结果就是同一个 `fundf10.eastmoney.com` 上同时跑着档案桶与 fhsp 匀速闸，两边各自认为
 * 「我只发 1 次/秒」，叠加后仍是 2 次/秒；`fundmobapi.eastmoney.com` 上轻量净值与移动端
 * 持仓也各算各的。东财按 IP/域名反爬，打的是同一个域名，预算必须只有一份。
 *
 * ## 口径
 *
 * - **既有口径不推翻**：`fundf10.eastmoney.com` 仍为令牌桶 1 次/秒、桶容量 1、514 熔断
 *   45 分钟、负缓存 45 分钟；穿透 15 只/900ms 的编排间隔在 ViewModel，未动。
 * - **不同域名互不影响**：每个 host 一个 [HostBudget]（独立 Mutex、独立熔断/负缓存），
 *   在一个 host 上等待令牌绝不持有另一个 host 的锁，不会跨域互相阻塞。
 * - **优先级**：同一只桶上 [TrafficPriority.INTERACTIVE]（用户正在看的穿透/单只查询）
 *   优先取令牌；[TrafficPriority.BACKGROUND]（后台同步、批量预取、旁路对账）在存在
 *   交互等待者时让行。价格批量源同时给足速率（新浪 4/s、腾讯 6/s，与既有并发度一致），
 *   避免被 1/s 的档案桶口径拖死。
 * - **可取消**：等待只用 `sleeper`（生产为 `delay`），取消会抛出 `CancellationException`
 *   并在 `finally` 里注销等待者；锁只在读写内存状态时短暂持有，绝不在锁内挂起。
 * - **测试接缝**：时间与等待可注入（[nowProvider] / [sleeper]），单测用假时钟零耗时推进。
 *
 * 状态全在内存，进程重启即清零；不落库、不参与快照与净资产。
 */
internal object HostTrafficGate {

    const val TAG = "HostTrafficGate"

    /** 东财基金档案/分红页/画像同域（反爬配额的主战场）。 */
    const val HOST_FUND_F10 = "fundf10.eastmoney.com"

    /** 东财移动端接口：持仓、资产配置、画像、轻量净值、基金存在性确认。 */
    const val HOST_FUND_MOBILE = "fundmobapi.eastmoney.com"

    /** 东财基金旧版净值（pingzhongdata）与年度分红库。 */
    const val HOST_FUND_LEGACY = "fund.eastmoney.com"

    /** 东财股票分红数据中心。 */
    const val HOST_DATACENTER = "datacenter-web.eastmoney.com"

    /** 东财退市股 K 线兜底。 */
    const val HOST_PUSH2HIS = "push2his.eastmoney.com"

    /** 中证指数搜索。 */
    const val HOST_CSINDEX = "www.csindex.com.cn"

    /** 中证指数权重文件。 */
    const val HOST_CSINDEX_OSS = "oss-ch.csindex.com.cn"

    /** 新浪行情（批量价）。 */
    const val HOST_SINA_HQ = "hq.sinajs.cn"

    /** 腾讯行情（逐只价）。 */
    const val HOST_TENCENT = "qt.gtimg.cn"

    /** 新浪基金分红 JSON。 */
    const val HOST_SINA_FUND_DIVIDEND = "stock.finance.sina.com.cn"

    /** 新浪股票分红 HTML 兜底。 */
    const val HOST_SINA_DIVIDEND = "vip.stock.finance.sina.com.cn"

    /** 同花顺扶摇分红。 */
    const val HOST_FUYAO = "fuyao.aicubes.cn"

    /** 东财妙想 Skill API。 */
    const val HOST_EM_SKILL = "mkapi2.dgcfs.com"

    /** 证监会基金电子披露平台（QDII 季报 XBRL 穿透取数）。 */
    const val HOST_CSRC_EID = "eid.csrc.gov.cn"

    /** 514/429 是东财/各源的限流拒绝码。 */
    const val THROTTLE_HTTP_CODE = 514
    const val TOO_MANY_REQUESTS_HTTP_CODE = 429

    /** 与既有档案口径一致的 45 分钟。 */
    private const val BLOCK_45_MIN_MS = 45 * 60 * 1000L

    /** 每个 host 的预算配置。 */
    data class HostPolicy(
        val permitsPerSecond: Double,
        val burstCapacity: Double,
        val blockMs: Long,
        val negativeTtlMs: Long
    )

    /**
     * 域名 → 预算。速率取「该域名既有并发度」：档案/分红 1/s 是反爬硬口径；
     * 移动端轻量净值既有并发 4、legacy 2、新浪批量 4、腾讯逐只 6，保持吞吐不被拖死。
     * 熔断沿用各源既有量级（东财基金 45 分钟；其它源 60 秒~10 分钟）。
     */
    private val policies: Map<String, HostPolicy> = mapOf(
        HOST_FUND_F10 to HostPolicy(1.0, 1.0, BLOCK_45_MIN_MS, BLOCK_45_MIN_MS),
        HOST_FUND_MOBILE to HostPolicy(4.0, 4.0, BLOCK_45_MIN_MS, BLOCK_45_MIN_MS),
        HOST_FUND_LEGACY to HostPolicy(2.0, 2.0, BLOCK_45_MIN_MS, BLOCK_45_MIN_MS),
        HOST_DATACENTER to HostPolicy(2.0, 2.0, BLOCK_45_MIN_MS, BLOCK_45_MIN_MS),
        HOST_PUSH2HIS to HostPolicy(2.0, 2.0, BLOCK_45_MIN_MS, BLOCK_45_MIN_MS),
        HOST_CSINDEX to HostPolicy(1.0, 1.0, 5 * 60_000L, 5 * 60_000L),
        HOST_CSINDEX_OSS to HostPolicy(1.0, 1.0, 5 * 60_000L, 5 * 60_000L),
        HOST_SINA_HQ to HostPolicy(4.0, 4.0, 60_000L, 60_000L),
        HOST_TENCENT to HostPolicy(6.0, 6.0, 60_000L, 60_000L),
        HOST_SINA_FUND_DIVIDEND to HostPolicy(2.0, 2.0, 60_000L, 60_000L),
        HOST_SINA_DIVIDEND to HostPolicy(1.0, 1.0, 60_000L, 60_000L),
        HOST_FUYAO to HostPolicy(1.0, 1.0, 10 * 60_000L, 10 * 60_000L),
        HOST_EM_SKILL to HostPolicy(1.0, 1.0, 60_000L, 60_000L),
        HOST_CSRC_EID to HostPolicy(1.0, 1.0, 5 * 60_000L, 5 * 60_000L)
    )

    private val defaultPolicy = HostPolicy(1.0, 1.0, 60_000L, 60_000L)

    /** 负缓存上限：覆盖 109 只基金规模并留余量。 */
    private const val MAX_NEGATIVE = 256

    /** 后台请求让行时的复查间隔：交互请求拿令牌后立即放行。 */
    private const val BACKGROUND_YIELD_RECHECK_MS = 20L

    /**
     * 流量闸已熔断：调用方据此短路/回退。
     *
     * 继承 [IOException] 以保持与网络异常同族；[acquire] 在进入等待前以及每次等待醒来后
     * 都会检查熔断窗口，命中即抛出，绝不在 514/429 冷却期内继续发请求（2026-12-31 DS-02）。
     */
    class ThrottledException(message: String) : IOException(message)

    private class HostBudget(val host: String, val policy: HostPolicy) {
        val mutex = Mutex()
        val lock = Any()

        var tokens: Double = policy.burstCapacity
        var lastRefillMillis: Long = 0L

        @Volatile
        var blockedUntilMillis: Long = 0L

        @Volatile
        var throttleCountValue: Int = 0

        @Volatile
        var roundThrottleCountValue: Int = 0

        val negativeUntil = LinkedHashMap<String, Long>()

        /** 当前正在等令牌的交互型协程数（受 [lock] 保护）。 */
        var interactiveWaiters: Int = 0
    }

    private val budgets = ConcurrentHashMap<String, HostBudget>()

    /** 时钟注入点：只影响令牌补充与熔断判定，单测用它推进时间。 */
    @Volatile
    var nowProvider: () -> Long = { System.currentTimeMillis() }

    /** 等待注入点：默认 `delay`；单测替换成推进假时钟即可零耗时验证。 */
    @Volatile
    var sleeper: suspend (Long) -> Unit = { delay(it) }

    private fun normalize(host: String): String = host.trim().lowercase().removeSuffix(".")

    private fun budgetFor(host: String): HostBudget {
        val key = normalize(host)
        return budgets.computeIfAbsent(key) {
            HostBudget(it, policies[it] ?: defaultPolicy)
        }
    }

    /** 从完整 URL 取 host；解析失败返回 null。 */
    fun hostOf(url: String): String? = url.toHttpUrlOrNull()?.host?.let(::normalize)

    /**
     * 取一枚令牌；不够就挂起到够为止。
     *
     * 同一 host 的所有调用方共享同一只桶；不同 host 各用各的 Mutex，互不阻塞。
     */
    suspend fun acquire(host: String, priority: TrafficPriority = TrafficPriority.INTERACTIVE) {
        val budget = budgetFor(host)
        if (priority == TrafficPriority.INTERACTIVE) {
            synchronized(budget.lock) { budget.interactiveWaiters += 1 }
        }
        try {
            while (true) {
                val waitMs = budget.mutex.withLock {
                    val now = nowProvider()
                    // 熔断期内一律不发：既拦入口已熔断的情况，也拦「排队等令牌期间
                    // 同域别的请求撞上 514」后才醒来的请求（旧实现只判 isBlocked 之后
                    // 就 acquire，醒来直接发 HTTP，是 514 当轮停手的漏口）。
                    if (now < budget.blockedUntilMillis) {
                        val remaining = (budget.blockedUntilMillis - now + 999L) / 1000L
                        throw ThrottledException(
                            "host=${budget.host} 限流熔断中（剩 ${remaining}s），不再发请求"
                        )
                    }
                    refill(budget, now)
                    val interactiveWaiting = synchronized(budget.lock) {
                        budget.interactiveWaiters > 0
                    }
                    val canTake = budget.tokens >= 1.0 &&
                        (priority == TrafficPriority.INTERACTIVE || !interactiveWaiting)
                    if (canTake) {
                        budget.tokens -= 1.0
                        0L
                    } else if (priority == TrafficPriority.BACKGROUND && interactiveWaiting) {
                        // 有交互请求在等：让行。令牌已就绪时短暂复查，避免抢走交互方的令牌。
                        if (budget.tokens >= 1.0) {
                            BACKGROUND_YIELD_RECHECK_MS
                        } else {
                            nextTokenWaitMs(budget)
                        }
                    } else {
                        nextTokenWaitMs(budget)
                    }
                }
                if (waitMs <= 0L) return
                sleeper(waitMs)
            }
        } finally {
            if (priority == TrafficPriority.INTERACTIVE) {
                synchronized(budget.lock) {
                    if (budget.interactiveWaiters > 0) budget.interactiveWaiters -= 1
                }
            }
        }
    }

    /** 该 host 当前是否被 514/429 熔断。 */
    fun isBlocked(host: String): Boolean {
        val budget = budgets[normalize(host)] ?: return false
        return nowProvider() < budget.blockedUntilMillis
    }

    /** 熔断截止时刻（epoch ms），0 表示从未熔断。 */
    fun blockedUntil(host: String): Long = budgets[normalize(host)]?.blockedUntilMillis ?: 0L

    /** 熔断剩余秒数（向上取整）；0 = 当前没被熔断。 */
    fun remainingCooldownSeconds(host: String): Long {
        val budget = budgets[normalize(host)] ?: return 0L
        val remaining = budget.blockedUntilMillis - nowProvider()
        if (remaining <= 0L) return 0L
        return (remaining + 999L) / 1000L
    }

    /** 该 host 下这个资源自己还差多少毫秒解禁负缓存；0 = 没有负缓存。 */
    fun negativeRemainingSeconds(host: String, resourceKey: String): Long {
        val budget = budgets[normalize(host)] ?: return 0L
        val now = nowProvider()
        val until = synchronized(budget.lock) { budget.negativeUntil[resourceKey] } ?: return 0L
        val remaining = until - now
        if (remaining <= 0L) return 0L
        return (remaining + 999L) / 1000L
    }

    /**
     * 该 host 上这个资源现在能不能发：熔断期内、或命中它自己的负缓存，都不行。
     */
    fun canUse(host: String, resourceKey: String): Boolean {
        val budget = budgets[normalize(host)] ?: return true
        val now = nowProvider()
        if (now < budget.blockedUntilMillis) return false
        synchronized(budget.lock) {
            val until = budget.negativeUntil[resourceKey] ?: return true
            if (now < until) return false
            budget.negativeUntil.remove(resourceKey)
            return true
        }
    }

    /** 514/429 **进程累计**计数：只增不减，200 也不清零。 */
    fun throttleCount(host: String): Int = budgets[normalize(host)]?.throttleCountValue ?: 0

    /** 本轮 514/429 次数：成功或手动刷新后归零，仅用于日志区分「本轮 / 累计」。 */
    fun roundThrottleCount(host: String): Int = budgets[normalize(host)]?.roundThrottleCountValue ?: 0

    /**
     * 见到 514/429：该 host 熔断 + 该资源负缓存 + 本轮/累计计数各 +1。
     *
     * 熔断是 **host 级**的：同域所有调用方（穿透、分红、净值、对账……）一起停手。
     */
    fun markThrottled(host: String, resourceKey: String, httpCode: Int = THROTTLE_HTTP_CODE) {
        val budget = budgetFor(host)
        val now = nowProvider()
        val blockMs = budget.policy.blockMs
        val negativeTtlMs = budget.policy.negativeTtlMs
        synchronized(budget.lock) {
            budget.throttleCountValue += 1
            budget.roundThrottleCountValue += 1
            // 已在熔断窗口内不续期（排队晚到/并发在途的重复 514 不得延长原截止时间）
            if (now >= budget.blockedUntilMillis) {
                budget.blockedUntilMillis = now + blockMs
            }
            budget.negativeUntil[resourceKey] = now + negativeTtlMs
            trimNegative(budget, now)
            AppLogger.w(
                "HTTP $httpCode 限流：host=${budget.host} 熔断 ${blockMs / 60_000} 分钟，" +
                    "resource=$resourceKey 本轮第 ${budget.roundThrottleCountValue} 次 / " +
                    "进程累计 ${budget.throttleCountValue} 次",
                TAG
            )
        }
    }

    /**
     * 该 host 的这个资源返回 200：清本轮计数并解除该资源负缓存。
     *
     * **进程累计不清零**（跳闸历史）；**不动熔断截止时刻**（在途请求的 200 不能提前解熔断）。
     */
    fun markOk(host: String, resourceKey: String) {
        val budget = budgets[normalize(host)] ?: return
        synchronized(budget.lock) {
            budget.roundThrottleCountValue = 0
            budget.negativeUntil.remove(resourceKey)
        }
    }

    /**
     * 用户手动刷新：解除该 host 的熔断遮挡与全部负缓存，本轮计数归零；进程累计保留。
     */
    fun resetForManualRefresh(host: String) {
        val budget = budgets[normalize(host)] ?: return
        val now = nowProvider()
        synchronized(budget.lock) {
            val wasBlocked = now < budget.blockedUntilMillis
            budget.blockedUntilMillis = 0L
            budget.negativeUntil.clear()
            budget.roundThrottleCountValue = 0
            if (wasBlocked) {
                AppLogger.i(
                    "手动刷新解除 host=${budget.host} 限流遮挡" +
                        "（进程累计 ${budget.throttleCountValue} 次），重新试探",
                    TAG
                )
            }
        }
    }

    /** 单测专用：只复位某个 host 的预算，不碰全局时钟/等待注入点。 */
    fun resetHostForTesting(host: String) {
        budgets.remove(normalize(host))
    }

    /** 单测专用：恢复出厂值（清空所有 host、令牌满桶、无熔断、无负缓存、计数归零）。 */
    fun resetForTesting() {
        budgets.clear()
        nowProvider = { System.currentTimeMillis() }
        sleeper = { delay(it) }
    }

    /** 按经过时间补令牌。首次调用只对表、不补（避免把开机以来的时间算成令牌）。 */
    private fun refill(budget: HostBudget, now: Long) {
        if (budget.lastRefillMillis == 0L) {
            budget.lastRefillMillis = now
            budget.tokens = budget.policy.burstCapacity
            return
        }
        val elapsed = now - budget.lastRefillMillis
        if (elapsed <= 0L) return
        budget.tokens = (budget.tokens +
            elapsed * budget.policy.permitsPerSecond / 1000.0)
            .coerceAtMost(budget.policy.burstCapacity)
        budget.lastRefillMillis = now
    }

    private fun nextTokenWaitMs(budget: HostBudget): Long {
        val rate = budget.policy.permitsPerSecond
        if (rate <= 0.0) return 1L
        return kotlin.math.ceil((1.0 - budget.tokens) / (rate / 1000.0))
            .toLong()
            .coerceAtLeast(1L)
    }

    /** 清掉已过期的负缓存；再超上限就删最旧的（LinkedHashMap 保持写入序）。 */
    private fun trimNegative(budget: HostBudget, now: Long) {
        val iterator = budget.negativeUntil.entries.iterator()
        while (iterator.hasNext()) {
            if (iterator.next().value <= now) iterator.remove()
        }
        while (budget.negativeUntil.size > MAX_NEGATIVE) {
            val oldest = budget.negativeUntil.keys.firstOrNull() ?: break
            budget.negativeUntil.remove(oldest)
        }
    }
}

/** 同一 host 上的请求优先级：交互型优先，后台批量让行。 */
internal enum class TrafficPriority { INTERACTIVE, BACKGROUND }
