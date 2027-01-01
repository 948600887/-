package com.example.stockdiary.network

import com.example.stockdiary.data.dividend.DividendHtmlParser
import com.example.stockdiary.data.dividend.DividendDateValidator
import com.example.stockdiary.data.dividend.DividendRecord
import com.example.stockdiary.common.APIEndpoints
import com.example.stockdiary.common.Timeouts
import com.example.stockdiary.network.NetworkClient
import com.example.stockdiary.utils.AppLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import okhttp3.OkHttpClient
import okhttp3.Request
import org.jsoup.HttpStatusException
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import kotlinx.coroutines.CancellationException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * 分红页 HTML 的抓取端口（OkHttp 路径失败后的那一次「Jsoup 兜底」）。
 *
 * ## 为什么要抽这一层
 *
 * 从前这里直接静态调 `Jsoup.connect(url).get()`：生产语义正确，但**不可注入**，于是
 * `FundDividendApiServiceTest` 只能靠「先让假 OkHttp 客户端应答」把降级分支绕过去 ——
 * 单测的 KDoc 自认「一旦走到 Jsoup 就会打真实网络」。这等于把一条真实线路留在了
 * 单测里：跑测试时联网、CI 上不联网就红。
 *
 * ## 契约
 *
 * - 返回 `null` 表示「页面不存在」：与 OkHttp 路径的 404 同义，按「无分红」处理；
 * - 抛异常表示「这次没拿到」：沿用原 try/catch 分支（限流 / DNS / 通用失败各走各的窗口）；
 * - 生产默认实现 [JsoupHtmlFetcher] 就是原来那段 Jsoup 调用，**行为等价**：同样的
 *   UA / referrer / 超时，仍然抛 [HttpStatusException]，404 仍走原分支。
 */
internal fun interface HtmlFetcher {
    suspend fun fetch(url: String): Document?
}

/** 生产实现：直接调 Jsoup（阻塞调用，由上层 `withContext(Dispatchers.IO)` 承载）。 */
internal object JsoupHtmlFetcher : HtmlFetcher {

    override suspend fun fetch(url: String): Document? =
        Jsoup.connect(url)
            .userAgent(APIEndpoints.Headers.USER_AGENT)
            .referrer("https://fundf10.eastmoney.com/")
            .timeout(Timeouts.READ_MS)
            .get()
}

/**
 * 场外基金分红API服务
 * 使用天天基金分红配股页面获取基金分红数据
 */
class FundDividendApiService {

    companion object {
        private const val TAG = "FundDividendApi"
        private const val FHSP_URL = "https://fundf10.eastmoney.com/fhsp_{code}.html"
        // 天天基金页面可能给出"每份"或"每10份"两种单位，统一转换为"每10份"
        private const val MAX_DIVIDEND_PER_TEN_SHARES = 100.0

        /**
         * 进程级限流退避窗口（毫秒时间戳）。一旦被天天基金以 514/429 限流，
         * 在此时间戳之前，所有场外基金分红抓取统一短路跳过，不再对同一个被限流的主机
         * 用 OkHttp 或 Jsoup 反复猛打——那只会拉长封禁窗口。
         */
        @Volatile
        internal var rateLimitedUntil: Long = 0L

        /**
         * 跨进程退避持久化后端（可选）。null 时退避仅存内存（测试与无 Context 场景）。
         * 由持有 Context 的 [com.example.stockdiary.data.repository.DividendRepository]
         * 在构造时注入一个 SharedPreferences 实现，使进程重启 / 冷启动后仍能记得上一轮
         * 撞过的限流退避窗口，避免「进程被系统回收 → 内存退避全丢 → 冷启动又打一波 514」
         * 的放大器（诊断报告反复出现的根因之一）。
         */
        internal var backoffStore: OtcBackoffStore? = null

        private const val KEY_RATE_LIMITED = "rateLimitedUntil"
        private const val KEY_HOST_UNREACHABLE = "hostUnreachableUntil"

        /** 当前生效的限流退避截止时刻：内存与持久化取更晚者。 */
        internal fun currentRateLimitedUntil(): Long {
            val persisted = backoffStore?.get(KEY_RATE_LIMITED) ?: 0L
            return if (rateLimitedUntil > persisted) rateLimitedUntil else persisted
        }

        /** 当前生效的主机不可达退避截止时刻：内存与持久化取更晚者。 */
        internal fun currentHostUnreachableUntil(): Long {
            val persisted = backoffStore?.get(KEY_HOST_UNREACHABLE) ?: 0L
            return if (hostUnreachableUntil > persisted) hostUnreachableUntil else persisted
        }

        /** 写入限流退避截止时刻（内存 + 持久化，若已注入）。 */
        internal fun storeRateLimitedUntil(v: Long) {
            rateLimitedUntil = v
            backoffStore?.set(KEY_RATE_LIMITED, v)
        }

        /** 写入主机不可达退避截止时刻（内存 + 持久化，若已注入）。 */
        internal fun storeHostUnreachableUntil(v: Long) {
            hostUnreachableUntil = v
            backoffStore?.set(KEY_HOST_UNREACHABLE, v)
        }

        /** 限流后强制退避时长（60 秒），覆盖绝大多数天天基金限流窗口。 */
        private const val RATE_LIMIT_BACKOFF_MS = 60_000L

        /**
         * 进程级「主机不可达」退避窗口（毫秒时间戳）。
         *
         * DNS 解析失败（UnknownHostException）是**确定性**故障：同一主机的后续请求必然
         * 同样失败，重试纯属浪费。而本函数失败后还会用 Jsoup 对**同一个 URL** 再抓一遍，
         * 于是网络不通时每只基金要等满两个超时——实测 240 个资产的组合里，场外基金分红
         * 抓取把整轮同步拖到 40~60 秒，结果还全是失败。撞到一次就整段时间短路跳过，
         * 把无效等待从「标的数 × 2 个超时」压到「一次」。
         */
        @Volatile
        internal var hostUnreachableUntil: Long = 0L

        /** 主机不可达后的退避时长（60 秒）：够覆盖一次网络切换恢复，又不至于长时间拒绝重试。 */
        private const val HOST_UNREACHABLE_BACKOFF_MS = 60_000L

        /**
         * 本轮是否撞过天天基金限流（514/429）。
         *
         * 与 [rateLimitedUntil]（进程级退避窗口，撞了就别再打）分开：
         * 这里只是「打过且被限」的一个**只增信号**，供 Repository 比对轮次开始/结束时的值，
         * 判断「这一轮」是否撞过，再由 ViewModel 在刷新收尾时弹一个非阻塞 Snackbar
         * 「今天部分分红可能因限流没抓全」。
         *
         * 为什么不用 Boolean：资产页刷新与日历预取可能并发，两轮各把共享 flag 清零，
         * 会把对方刚置位的信号抹掉（先结束那轮提示丢失）。改成长整型计数后，
         * 每轮只做前后差值比较，互不清零。
         */
        private val otcRateLimitEpoch = java.util.concurrent.atomic.AtomicLong(0L)

        /** 当前限流信号值（只增）；调用方在轮次开始/结束各取一次做差。 */
        internal val otcRateLimitSignal: Long get() = otcRateLimitEpoch.get()

        /** 记录一次限流（514/429）。 */
        internal fun markOtcRateLimitHit() {
            otcRateLimitEpoch.incrementAndGet()
        }

        // ---- 天天基金 fhsp 整源熔断（通用失败：5xx / 超时 / 反爬空页 / 解析失败）----
        // 与上面两个「确定性单一原因」的短退避（rateLimitedUntil=514/429、hostUnreachableUntil=DNS）
        // 正交：这里处理「整个 fhsp 源在抖/挂」的通用情况——靠连续**通用失败**计数触发，
        // 指数退避 + 抖动。触发后整段时间内所有基金统一跳过「真实抓取」，避免对已经不健康的源
        // 反复猛打、把无效等待从「标的数 × 2 次超时」进一步压到「一次」，并给源喘息恢复的机会。
        // 514/429 与 DNS 由各自窗口处理、不计入本熔断（它们是确定的单一原因，已短退避）。
        private const val FHSP_FAIL_THRESHOLD = 5
        private const val FHSP_BACKOFF_BASE_MS = 30_000L       // 首档退避 30s
        private const val FHSP_BACKOFF_MAX_MS = 10 * 60_000L   // 上限 10min

        /** fhsp 整源熔断相位：CLOSED 放行 / OPEN 冷却短路（无需半开探测，靠真实取价成功自愈）。 */
        internal enum class FhspPhase { CLOSED, OPEN }
        private data class FhspGateState(val phase: FhspPhase, val blockedUntil: Long)

        /** fhsp 整源熔断状态（整包 CAS，防并发越界）。 */
        private val fhspState = AtomicReference(FhspGateState(FhspPhase.CLOSED, 0L))
        /** 连续通用失败计数（CLOSED 下累计；达阈值才熔断，OPEN 下仅作有界记账）。 */
        internal val fhspConsecutiveFailures = AtomicInteger(0)
        /** 已熔断次数（指数退避档位：第 n 次熔断退避 ≈ base×2^(n-1)）。 */
        internal val fhspBackoffHits = AtomicInteger(0)
        /** 诊断读数与供 Repository 读取的公开窗口（与 rateLimitedUntil 同风格）。 */
        @Volatile
        internal var fhspBlockedUntil: Long = 0L

        // 两档并发闸门：健康档 2 并发（刻意低于同步总闸 MAX_CONCURRENT_SYNC=6，避免 fhsp 自成一波
        // 把总闸占满、饿死其它源）；降级档串行（Mutex）——刚从熔断恢复或正处于退避时，把对 fhsp
        // 的并发压到 1，给源喘息。（旧注释引用的 AssetSyncManager.FUND_MAX_CONCURRENT_SYNC 常量已废弃，
        // 现 fundmobapi 用轻量档 4 / pingzhongdata 用 legacy 档 2 分档，见 AssetSyncManager.kt。）
        private val fhspHealthySemaphore = Semaphore(2)
        private val fhspDegradedMutex = Mutex()
        /** 降级标记：熔断触发后置 true（并发档切到串行），真实取价成功自愈后置 false。 */
        @Volatile
        internal var fhspDegraded: Boolean = false

        /** fhsp 整源熔断闸门：OPEN 且冷却未到 → true（调用方据此跳过真实抓取）。 */
        internal fun fhspIsBlocked(now: Long): Boolean {
            val s = fhspState.get()
            return s.phase == FhspPhase.OPEN && now < s.blockedUntil
        }

        /**
         * 记录一次 fhsp 通用失败：连续达 [FHSP_FAIL_THRESHOLD] 即熔断；冷却过期后的「探测失败」
         * 会重新熔断并把退避档位 +1（指数增长，30s×2^(n-1)，封顶 [FHSP_BACKOFF_MAX_MS]），
         * 再叠加最多 +30% 抖动平摊重试风暴。一次真正的成功（[fhspOnSuccess]）会清零档位，
         * 所以「源已恢复」不背惩罚，只有「反复失败」才会把退避越拉越长。
         */
        internal fun fhspOnFailure(now: Long) {
            while (true) {
                val s = fhspState.get()
                when (s.phase) {
                    FhspPhase.OPEN -> {
                        if (now < s.blockedUntil) {
                            // 冷却仍在进行：不顺延、仅把计数记一下（有界），返回
                            fhspConsecutiveFailures.incrementAndGet()
                            return
                        }
                        // 冷却已过期却仍是 OPEN = 冷却结束后的那次抓取（探测）失败：
                        // 重新熔断，退避档位 +1（指数增长），给源更长的喘息。
                        val hits = fhspBackoffHits.incrementAndGet()
                        val shift = (hits - 1).coerceAtMost(31)
                        // 用 Long 运算防止 shl 在 shift 较大时溢出 Int 变负
                        // （负 exp 会让 blockedUntil 落到过去、熔断冷却形同虚设）；coerceAtMost 只钳上界。
                        val exp = (FHSP_BACKOFF_BASE_MS.toLong() shl shift).coerceAtMost(FHSP_BACKOFF_MAX_MS.toLong()).toInt()
                        val jitter = (Math.random() * exp * 0.3).toLong()  // 最多 +30% 抖动
                        val backoff = exp + jitter
                        val reopened = FhspGateState(FhspPhase.OPEN, now + backoff)
                        if (fhspState.compareAndSet(s, reopened)) {
                            fhspBlockedUntil = reopened.blockedUntil
                            fhspDegraded = true
                            AppLogger.w(
                                "天天基金(fhsp)冷却后探测仍失败，重新熔断 ${backoff / 1000} 秒" +
                                    "（档位 $hits，暂停抓取）",
                                TAG
                            )
                            return
                        }
                        // CAS 失败，重读重试
                    }
                    FhspPhase.CLOSED -> {
                        val consecutive = fhspConsecutiveFailures.incrementAndGet()
                        if (consecutive < FHSP_FAIL_THRESHOLD) return
                        // 达阈值：首次熔断，退避档位从 1 起（指数增长），+ 抖动
                        val hits = fhspBackoffHits.incrementAndGet()
                        val shift = (hits - 1).coerceAtMost(31)
                        // 用 Long 运算防止 shl 在 shift 较大时溢出 Int 变负
                        // （负 exp 会让 blockedUntil 落到过去、熔断冷却形同虚设）；coerceAtMost 只钳上界。
                        val exp = (FHSP_BACKOFF_BASE_MS.toLong() shl shift).coerceAtMost(FHSP_BACKOFF_MAX_MS.toLong()).toInt()
                        val jitter = (Math.random() * exp * 0.3).toLong()  // 最多 +30% 抖动
                        val backoff = exp + jitter
                        val opened = FhspGateState(FhspPhase.OPEN, now + backoff)
                        if (fhspState.compareAndSet(s, opened)) {
                            fhspBlockedUntil = opened.blockedUntil
                            fhspDegraded = true
                            AppLogger.w(
                                "天天基金(fhsp)连续 $consecutive 次通用失败，整源熔断 ${backoff / 1000} 秒" +
                                    "（暂停抓取，至冷却结束自愈）",
                                TAG
                            )
                            return
                        }
                        // CAS 失败，重读重试
                    }
                }
            }
        }

        /** 记录一次 fhsp 真实成功：清零计数与退避档位，解除熔断与降级，恢复正常两档并发。 */
        internal fun fhspOnSuccess() {
            if (fhspState.get().phase == FhspPhase.OPEN || fhspConsecutiveFailures.get() != 0) {
                AppLogger.i("天天基金(fhsp)恢复，整源熔断解除", TAG)
            }
            fhspConsecutiveFailures.set(0)
            fhspBackoffHits.set(0)
            fhspState.set(FhspGateState(FhspPhase.CLOSED, 0L))
            fhspDegraded = false
        }

        /** 测试专用读数：当前 fhsp 熔断相位 */
        internal fun fhspPhaseForTesting(): FhspPhase = fhspState.get().phase
        /** 测试专用读数：当前是否处于整源熔断 OPEN（冷却中） */
        internal fun fhspIsOpenForTesting(): Boolean = fhspState.get().phase == FhspPhase.OPEN
        /** 测试专用读数：当前连续通用失败计数 */
        internal fun fhspConsecutiveForTesting(): Int = fhspConsecutiveFailures.get()
        /** 测试专用读数：已熔断次数（退避档位） */
        internal fun fhspBackoffHitsForTesting(): Int = fhspBackoffHits.get()

        /** 测试专用复位：清 fhsp 整源熔断状态，防漏给别的测试类（与 resetForTesting 同惯例）。 */
        internal fun fhspResetForTesting() {
            fhspState.set(FhspGateState(FhspPhase.CLOSED, 0L))
            fhspConsecutiveFailures.set(0)
            fhspBackoffHits.set(0)
            fhspBlockedUntil = 0L
            fhspDegraded = false
        }

        // ======================================================================
        // 匀速闸门：把真实 fhsp 请求的节奏从「突发」改成「均匀串行」
        // ======================================================================

        /**
         * 两次真实 fhsp 请求之间的最小间隔（毫秒）。
         *
         * 2026-11-13 真机诊断（goldvault_diagnostics_20261113_160149）：16:01:18.442
         * → 16:01:20.656 的 2.2 秒内打出 32 个请求（约 14.5 QPS，且日志里 GET 成对
         * 同毫秒出现 = 突发），第 32 个左右开始收到 514。社区实测东财风控的保守口径是
         * 「每秒 ≤5 次为高风险线，建议串行 + ≥1s 间隔（QPS ≤2）」，且明确「多个请求
         * 毫秒级同时到达更像突发流量，比均匀节奏更容易触发限流」。
         *
         * 昨天把外层并发 8→2 没能让 514 下降（7 次/轮 → 6 次/轮），因为真实 HTTP
         * 并发本就由 [fhspHealthySemaphore] 限死在 2；**节奏与总量**才是瓶颈。
         * 所以这里给「真实发请求」加全局匀速闸门，而不是继续压并发。
         *
         * 位置刻意放在**内层闸门之后、真实发请求之前**：批量预取命中的标的根本走不到
         * 这里，不会被无谓拖慢一个间隔；所有调用点（手动刷新 / 日历页 / 单标的查询）
         * 统一生效。取消（切后台）时 [delay] 抛 CancellationException，上层
         * `getDividendsBySymbol` 有专门的 `catch (CancellationException) { throw e }`，
         * 不会被误记成抓取失败 / 写进失败退避。
         */
        internal const val OTC_POLITE_INTERVAL_MS = 1000L

        @Volatile
        internal var lastOtcRequestAt: Long = 0L

        private val politeGate = Mutex()

        /** 纯函数：距上次真实请求还差多少毫秒才允许发下一个（便于 JVM 单测钉死边界）。 */
        internal fun computePoliteDelay(lastRequestAt: Long, now: Long, intervalMs: Long): Long {
            if (lastRequestAt <= 0L || intervalMs <= 0L) return 0L
            val elapsed = now - lastRequestAt
            // 系统时钟回拨（elapsed < 0）时按「满一整个间隔」等，宁可保守也不放大请求量
            if (elapsed < 0L) return intervalMs
            return (intervalMs - elapsed).coerceAtLeast(0L)
        }

        /** 测试复位：避免用例之间互相污染节流窗口与同域流量闸。 */
        internal fun resetPoliteGateForTesting() {
            lastOtcRequestAt = 0L
            HostTrafficGate.resetHostForTesting(HostTrafficGate.HOST_FUND_F10)
        }

        /**
         * 全局匀速闸门：串行化真实 fhsp 请求，消除毫秒级突发。
         *
         * 2026-12-30 起与档案/移动端等 `fundf10.eastmoney.com` 调用方**共用**同域令牌桶
         * （[HostTrafficGate]）；原有 1 秒间隔保留为兼容口径，实际节奏由共享桶统一裁决。
         */
        internal suspend fun awaitPoliteInterval() {
            politeGate.withLock {
                val waitMs = computePoliteDelay(
                    lastRequestAt = lastOtcRequestAt,
                    now = System.currentTimeMillis(),
                    intervalMs = OTC_POLITE_INTERVAL_MS
                )
                if (waitMs > 0L) delay(waitMs)
                HostTrafficGate.acquire(HostTrafficGate.HOST_FUND_F10, TrafficPriority.INTERACTIVE)
                lastOtcRequestAt = System.currentTimeMillis()
            }
        }
    }

    // 复用统一客户端：通过 defaultClient.newBuilder() 派生，共享底层 ConnectionPool/Dispatcher
    // （连接池复用，避免每 API 类各建一个连接池的浪费）；defaultClient 不带 BaseUrlInterceptor，
    // 不会干扰天天基金 fhsp 页面的完整 https URL 请求。仅保留基金页面所需的长超时。
    // 超时统一走全局标准（common/APIConfig.kt 的 Timeouts），与 NetworkClient / EastmoneySkillApi 保持一致，
    // 避免各客户端各自硬编码、出现与全局策略不一致的魔数。
    internal var client: OkHttpClient = NetworkClient.defaultClient.newBuilder()
        .connectTimeout(Timeouts.CONNECT_MS.toLong(), java.util.concurrent.TimeUnit.MILLISECONDS)
        .readTimeout(Timeouts.READ_MS.toLong(), java.util.concurrent.TimeUnit.MILLISECONDS)
        .build()

    /**
     * OkHttp 路径失败后那一次 HTML 兜底的抓取端口。
     *
     * 生产值是 [JsoupHtmlFetcher]（就是原来那段 Jsoup 调用）；**仅单测**会替换成假实现，
     * 用来在不联网的前提下覆盖「降级到 HTML 抓取」这条分支（含 5xx / 空页 / 404）。
     * 与 [client] 同样是 internal var：单测直接赋值，不引入构造参数（否则公开构造器会
     * 暴露 internal 类型）。
     */
    internal var htmlFetcher: HtmlFetcher = JsoupHtmlFetcher

    /**
     * 获取场外基金分红历史
     * @param fundCode 纯数字基金代码，如 "110011"
     *
     * 编排：先做三道「顶部短路」——514/429 限流退避、DNS 主机不可达退避、整源熔断（fhsp）
     * 三者任一命中即直接失败、绝不发起网络请求（详见各自说明）；通过后才进入两档并发闸门，
     * 把真实抓取（[fetchFundDividendInner]）的并发控在「健康 2 / 降级串行」两档，最后按抓取
     * 成败精确记账整源熔断（成功→自愈，通用失败→累计触发）。
     *
     * 这一层只负责「解析可疑 → 带缓存破坏参数重抓一次」的决策，**在受闸门的那次抓取返回之后**
     * 才发起重试（原因见下方注释与 [fetchFundDividendWithGates]）。
     */
    suspend fun getFundDividendHistory(
        fundCode: String,
        cacheBust: Boolean = false
    ): Result<List<DividendRecord>> =
        getFundDividendHistoryOutcome(fundCode, cacheBust).map { it.records }

    /**
     * 与 [getFundDividendHistory] 同一条抓取链路，但把页面结论与身份校验结果一并返回。
     *
     * 仓库层据此只在「页面明确声明暂无分红 **且** 页面确属本基金」时才清空旧自动记录；
     * 其余空结果（解析可疑 / 反爬页 / 身份不符 / 无法确认）一律保留旧值。
     */
    internal suspend fun getFundDividendHistoryOutcome(
        fundCode: String,
        cacheBust: Boolean = false
    ): Result<FundDividendFetchOutcome> = withContext(Dispatchers.IO) {
        val first = fetchFundDividendWithGates(fundCode, cacheBust)
        // 页面级截断/空解析：用缓存破坏参数重抓一次。天天基金/CDN 偶尔会把
        // 只有前几行的残缺页当 200 返回；同 URL 再抓多半还是同一份缓存，
        // 加时间戳才能拿到完整页。只重试一次，避免放大请求量。
        //
        // **重试必须发生在并发 permit 释放之后**：Kotlin 的 `return expr` 先求值 expr、
        // 再跑 finally，从前写成「在 try 块里 `return@withContext getFundDividendHistory(...)`」，
        // 递归发生时 permit 仍被本协程持有——
        //  · 降级档 [fhspDegradedMutex] 是不可重入的 kotlinx Mutex，递归 lock() 永久挂起、
        //    finally 永不执行 → 必然死锁（调用方 [DividendSourceFetcher] 三处都没有
        //    withTimeout，卡住就是整轮分红预取停摆）；
        //  · 健康档 [fhspHealthySemaphore] 只有 2 个 permit，单只侥幸能返回，两只同时命中
        //    解析可疑就会各吃 2 个 permit 互等。
        // 现在把「一次受闸门的抓取」抽成 [fetchFundDividendWithGates]，它在自己内部
        // acquire/release 配对，返回时 permit 一定已释放；重试只是再走一遍完整入口
        // （三道退避复查 + 匀速闸门 + 并发档），设计意图不被绕过，也没有第二层持锁。
        // 递归深度天然为 1：cacheBust = true 的这次不再重试。
        if (!cacheBust && first.exceptionOrNull() is SuspiciousFundDividendParseException) {
            AppLogger.w("分红页解析可疑，带缓存破坏参数重试一次: $fundCode", TAG)
            return@withContext fetchFundDividendWithGates(fundCode, cacheBust = true)
        }
        first
    }

    /**
     * 一次「走完入口闸门」的抓取：三道顶部短路 → 两档并发闸门 → 内层三道复查 → 匀速闸门
     * → [fetchFundDividendInner]。
     *
     * 契约：acquire 与 release 在本函数内 `try/finally` 就地配对，**返回时并发 permit 一定
     * 已释放**。这正是 [getFundDividendHistory] 能安全地在返回后发起 cache-bust 重试的前提
     * （从前持锁递归会死锁，见那里的注释）。
     *
     * `useDegraded` 在取快照后即固定：中途即便降级标记翻转也不影响本次已选定的闸门，
     * 避免半途切换死锁。
     */
    private suspend fun fetchFundDividendWithGates(
        fundCode: String,
        cacheBust: Boolean
    ): Result<FundDividendFetchOutcome> {
        val now = System.currentTimeMillis()
        // 进程级限流退避：一旦被天天基金 514/429 限流，整段时间内所有基金统一跳过，
        // 不再对同一个被限流的主机用 OkHttp 或 Jsoup 反复猛打（只会拉长封禁窗口）。
        if (now < currentRateLimitedUntil()) {
            AppLogger.w("天天基金限流退避中，跳过 $fundCode 本次抓取", TAG)
            return Result.failure(Exception("天天基金限流退避中，跳过"))
        }
        // 主机不可达退避：DNS 都解析不了时，后续每只基金都会走同样的失败路径，
        // 不短路就是「标的数 × 2 个超时」的纯等待
        if (now < currentHostUnreachableUntil()) {
            AppLogger.w("天天基金主机不可达退避中，跳过 $fundCode 本次抓取", TAG)
            return Result.failure(Exception("天天基金主机不可达退避中，跳过"))
        }
        // 整源熔断（fhsp 通用失败累计触发，指数退避）：整个 fhsp 源在抖/挂时统一短路，
        // 不再对已经不健康的源反复猛打。自愈由真实取价成功驱动（见 fetchFundDividendInner）。
        if (fhspIsBlocked(now)) {
            AppLogger.w("天天基金(fhsp)整源熔断冷却中，跳过 $fundCode 本次抓取", TAG)
            return Result.failure(Exception("天天基金整源熔断冷却中，跳过"))
        }
        // 同域流量闸（fundf10）：档案 / jbgk / fhsp 共用一套 514/429 熔断；任一方撞上，
        // 同域所有调用方一起停手，不再各算各的预算。
        if (HostTrafficGate.isBlocked(HostTrafficGate.HOST_FUND_F10)) {
            AppLogger.w(
                "天天基金同域流量闸熔断中（剩 ${HostTrafficGate.remainingCooldownSeconds(HostTrafficGate.HOST_FUND_F10)}s），跳过 $fundCode 本次抓取",
                TAG
            )
            return Result.failure(Exception("天天基金同域流量闸熔断中，跳过"))
        }

        // 两档并发闸门：降级（刚从熔断恢复/退避中）串行（Mutex），健康档 2 并发（Semaphore）。
        // 取快照决定用哪档——中途即便标记翻转也不影响本次已选定的闸门，避免半途切换死锁。
        val useDegraded = fhspDegraded
        if (useDegraded) fhspDegradedMutex.lock() else fhspHealthySemaphore.acquire()
        try {
            // 内层闸门之后、真实发请求之前再确认一次退避窗口：已通过入口检查、但在
            // fhspHealthySemaphore(2) 上排队等待的并发请求，若在排队期间被同批另一个请求
            // 设置的退避窗口覆盖，此刻应短路而非补发 HTTP —— 否则「并发首发浪涌」无法被
            // 退避真正拦住（实测 8 并发时一波就打出多个 514，根因在这里：入口检查只做一次，
            // 排队请求拿到内层 permit 后不再复核就直接发）。三道窗口逐一复核。
            val nowInner = System.currentTimeMillis()
            if (nowInner < currentRateLimitedUntil()) {
                AppLogger.w("天天基金限流退避中(内层复查)，跳过 $fundCode 本次抓取", TAG)
                return Result.failure(Exception("天天基金限流退避中，跳过"))
            }
            if (nowInner < currentHostUnreachableUntil()) {
                AppLogger.w("天天基金主机不可达退避中(内层复查)，跳过 $fundCode 本次抓取", TAG)
                return Result.failure(Exception("天天基金主机不可达退避中，跳过"))
            }
            if (fhspIsBlocked(nowInner)) {
                AppLogger.w("天天基金(fhsp)整源熔断冷却中(内层复查)，跳过 $fundCode 本次抓取", TAG)
                return Result.failure(Exception("天天基金整源熔断冷却中，跳过"))
            }
            if (HostTrafficGate.isBlocked(HostTrafficGate.HOST_FUND_F10)) {
                AppLogger.w("天天基金同域流量闸熔断中(内层复查)，跳过 $fundCode 本次抓取", TAG)
                return Result.failure(Exception("天天基金同域流量闸熔断中，跳过"))
            }
            // 匀速闸门放在三道退避复查之后：退避命中的请求直接短路，不会白等一个间隔；
            // 只有真正要发 HTTP 的请求才在这里按全局间隔排队（见 OTC_POLITE_INTERVAL_MS）。
            // 等令牌期间同域被 514/429 熔断时 acquire 抛 ThrottledException：跳过本次，不发请求。
            try {
                awaitPoliteInterval()
            } catch (e: HostTrafficGate.ThrottledException) {
                AppLogger.w("天天基金同域流量闸熔断中（等令牌后复查），跳过 $fundCode 本次抓取", TAG)
                return Result.failure(Exception("天天基金同域流量闸熔断中，跳过"))
            }
            // 只做一次抓取就走：解析可疑的重试由 [getFundDividendHistory] 在本函数返回
            // （permit 已释放）之后发起 —— 绝不能在这里递归，否则持锁重入必死锁。
            return fetchFundDividendInner(fundCode, cacheBust)
        } finally {
            if (useDegraded) fhspDegradedMutex.unlock() else fhspHealthySemaphore.release()
        }
    }

    /**
     * 真实抓取逻辑（OkHttp + Jsoup 兜底），不含顶部短路与并发闸门（由 [fetchFundDividendWithGates] 负责）。
     *
     * 整源熔断记账在此按返回路径精确落位：
     * - HAS_RECORDS / NO_DIVIDEND_DECLARED → [fhspOnSuccess] 自愈；
     * - SUSPICIOUS_EMPTY_PARSE（有表头但解析结果残缺）→ 直接失败且**不计入**整源熔断
     *   （解析问题不是源健康问题，否则一轮几十个空页面会把整源静默屏蔽）；
     * - 特定短退避（514/429、DNS）由各自窗口处理、不计入本熔断；
     * - 其余通用失败（5xx 落到反爬页、超时、非分红页）→ 累计触发整源熔断。
     */
    private suspend fun fetchFundDividendInner(
        fundCode: String,
        cacheBust: Boolean = false
    ): Result<FundDividendFetchOutcome> {
        val baseUrl = FHSP_URL.replace("{code}", fundCode)
        val url = if (cacheBust) {
            "$baseUrl?t=${System.currentTimeMillis()}"
        } else {
            baseUrl
        }

        // 第一次尝试：使用 OkHttp
        try {
            AppLogger.apiUrl("GET", url, TAG)
            val request = Request.Builder()
                .url(url)
                .addHeader("User-Agent", APIEndpoints.Headers.USER_AGENT)
                .addHeader("Referer", "https://fundf10.eastmoney.com/")
                .addHeader("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                .build()

            client.newCall(request).awaitResponse(Timeouts.REQUEST_HARD_DEADLINE_MS).use { response ->
                AppLogger.d("天天基金响应: code=${response.code}, isSuccessful=${response.isSuccessful}, contentType=${response.header("Content-Type")}", TAG)
                if (response.isSuccessful) {
                    // 限量读：反爬页/异常服务端可能返回超大 HTML（拦截器只能拦声明了
                    // Content-Length 的）。超限按「源未应答」处理，绝不能当成空页面 →
                    // 那会被上层写成「确实没有分红」并加 7 天负缓存。
                    val html = ResponseBodyLimits.readTextLimited(response.body)
                        ?: return Result.failure(
                            java.io.IOException("天天基金响应体过大，按源未应答处理: $fundCode")
                        )
                    AppLogger.d("天天基金HTML长度: ${html.length}, 是否包含分红表格: ${html.contains("每10份分红") || html.contains("每份分红")}", TAG)
                    val parsed = parseDividendHtmlDetailed(html, fundCode)
                    val records = parsed.records
                    AppLogger.d("OkHttp 解析到 ${records.size} 条基金分红记录", TAG)

                    // 身份明确不符：直接失败，绝不进入 parse 可疑重抓（同一个错页再抓一次没有意义）。
                    if (parsed.identity == SourceIdentity.MISMATCH) {
                        return rejectUnusableIdentity(parsed, fundCode)!!
                    }

                    // **请求成功就是拿到答案了** —— 但「0 条」不再一律等于「确实没有分红」。
                    //
                    // 以前这里写成「解析到非空才返回」，于是「这只基金确实没有分红」
                    // 被当成失败，掉到下面用 Jsoup 把**同一个 URL** 再抓一遍。
                    // 实测：一次全量抓取里 525 次抓回 0 条、只有 77 次有数据（87% 是空的），
                    // 而这些空页面上明写着「暂无分红信息!」—— 第二遍必然也是 0。
                    //
                    // 真机诊断又暴露了反向问题：HTML 200 / 41KB / 含「每10份分红」表头，
                    // 却解析出 0 条（表头索引失败、日期/金额校验失败、页面改版）。
                    // 旧逻辑只要 [isRealDividendPage] 为真就把空列表当成功返回，
                    // Repository 随即写 7 天负缓存并删掉库里旧分红记录 ——
                    // 用户点一次刷新，年化收入当场缩水，下次抓全了又涨回来。
                    // 现在由 [classifyFundDividendPage] 三态区分，判据见其 KDoc。
                    val verdict = classifyFundDividendPage(html, records.size, parsed.expectedRowCount)
                    when (verdict) {
                        FundDividendPageVerdict.HAS_RECORDS,
                        FundDividendPageVerdict.NO_DIVIDEND_DECLARED -> {
                            // 有记录或明确空结论，都必须先确认页面属于请求基金；
                            // UNVERIFIABLE（如 title 缺失）同样不写新数据，保留旧值。
                            rejectUnusableIdentity(parsed, fundCode)?.let { return it }
                            fhspOnSuccess()
                            return Result.success(parsed.toFetchOutcome(verdict))
                        }
                        FundDividendPageVerdict.SUSPICIOUS_EMPTY_PARSE -> {
                            val message = fundDividendSuspiciousMessage(
                                fundCode, records.size, parsed.expectedRowCount
                            )
                            AppLogger.w(
                                "$message，按解析可疑处理（保留旧分红记录）: html长度=${html.length}",
                                TAG
                            )
                            // 不计入整源熔断：这是解析问题，不是源健康问题。
                            // 自定义异常让上层识别为「可 cache-bust 重试」，而不是普通源失败。
                            return Result.failure(SuspiciousFundDividendParseException(message))
                        }
                        FundDividendPageVerdict.NOT_A_DIVIDEND_PAGE -> {
                            // 唯一还值得换 Jsoup 重试的情况：拿到的根本不是分红页（反爬页/错误页）
                            AppLogger.w("天天基金返回的页面不像分红页（可能是反爬页），换 Jsoup 重试", TAG)
                        }
                    }
                } else {
                    AppLogger.w("OkHttp HTTP 请求失败: ${response.code}", TAG)
                    // 404 = 该基金代码在天天基金没有 fhsp 页（确定性结论，非源健康度问题）：
                    // 不重试 Jsoup（同 URL 必再 404），也不计入整源熔断，直接按无分红返回。
                    if (response.code == 404) {
                        AppLogger.w("天天基金 fhsp 页不存在(404)，按无分红处理: $url", TAG)
                        // 没有页面就无从确认归属，identity 记为 UNVERIFIABLE：
                        // 这类空结论不能用来清空旧自动记录。
                        return Result.success(pageMissingOutcome())
                    }
                    // 限流（514/429）：设置退避窗口并直接失败，绝不再用 Jsoup 对同一个被限流
                    // 主机补刀——那只会让限流窗口更久。其它非 2xx 仍保留降级到 Jsoup 的机会。
                    // 注意：514/429 由 rateLimitedUntil 单独处理，**不计入整源熔断**（见 fhspOnFailure）。
                    if (response.code == 514 || response.code == 429) {
                        storeRateLimitedUntil(System.currentTimeMillis() + RATE_LIMIT_BACKOFF_MS)
                        markOtcRateLimitHit()
                        HostTrafficGate.markThrottled(
                            HostTrafficGate.HOST_FUND_F10,
                            "fhsp:$fundCode",
                            response.code
                        )
                        AppLogger.w("天天基金限流（${response.code}），本周期退避，不再用 Jsoup 兜底猛打", TAG)
                        return Result.failure(Exception("天天基金限流（${response.code}），本周期退避"))
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.w("OkHttp 获取天天基金分红失败: ${e.message}", TAG)
            // DNS 解析失败是确定性故障：下面 Jsoup 打的是同一个主机、必然同样失败，
            // 再补一遍等于让每只基金都白等第二个超时。设退避窗口并直接失败。
            // DNS 由 hostUnreachableUntil 单独处理，**不计入整源熔断**。
            if (isHostUnreachable(e)) {
                storeHostUnreachableUntil(System.currentTimeMillis() + HOST_UNREACHABLE_BACKOFF_MS)
                AppLogger.w("天天基金主机不可达（DNS 解析失败），本轮退避 60s，不再用 Jsoup 兜底", TAG)
                return Result.failure(e)
            }
        }

        // 第二次尝试：用可注入的 [HtmlFetcher] 抓 HTML 作为备用（生产实现是 Jsoup）
        try {
            AppLogger.d("尝试使用 HTML 兜底获取天天基金分红: $url", TAG)
            val doc = htmlFetcher.fetch(url)
            if (doc == null) {
                // 端口约定 null = 页面不存在，与 OkHttp 路径的 404 同义
                AppLogger.w("天天基金 fhsp 页不存在(404, HTML 兜底)，按无分红处理: $url", TAG)
                return Result.success(pageMissingOutcome())
            }
            val html = doc.html()
            AppLogger.d("Jsoup HTML长度: ${html.length}, 是否包含分红表格: ${html.contains("每10份分红") || html.contains("每份分红")}", TAG)
            val parsed = parseDividendHtmlDetailed(html, fundCode)
            val records = parsed.records
            AppLogger.d("Jsoup 解析到 ${records.size} 条基金分红记录", TAG)
            if (parsed.identity == SourceIdentity.MISMATCH) {
                return rejectUnusableIdentity(parsed, fundCode)!!
            }
            // 与 OkHttp 路径完全同一套三态判定：只有「有记录」或「页面明确声明暂无分红」
            // 才算成功答案。降级到 Jsoup 后仍解析出 0 条且没有空态提示，同样按解析可疑
            // 返回失败（保留旧记录），绝不能把空列表固化成「确实无分红」。
            val verdict = classifyFundDividendPage(html, records.size, parsed.expectedRowCount)
            when (verdict) {
                FundDividendPageVerdict.HAS_RECORDS,
                FundDividendPageVerdict.NO_DIVIDEND_DECLARED -> {
                    rejectUnusableIdentity(parsed, fundCode)?.let { return it }
                    fhspOnSuccess()
                    return Result.success(parsed.toFetchOutcome(verdict))
                }
                FundDividendPageVerdict.SUSPICIOUS_EMPTY_PARSE -> {
                    val message = fundDividendSuspiciousMessage(
                        fundCode, records.size, parsed.expectedRowCount, fromJsoup = true
                    )
                    AppLogger.w(
                        "$message，按解析可疑处理（保留旧分红记录）: html长度=${html.length}",
                        TAG
                    )
                    return Result.failure(SuspiciousFundDividendParseException(message))
                }
                FundDividendPageVerdict.NOT_A_DIVIDEND_PAGE -> Unit
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: HttpStatusException) {
            // 404：页不存在，确定性无数据，不重试、不计入熔断。
            if (e.statusCode == 404) {
                AppLogger.w("天天基金 fhsp 页不存在(404, Jsoup)，按无分红处理: $url", TAG)
                return Result.success(pageMissingOutcome())
            }
            // 限流（514/429）：同样设置退避窗口并直接失败，不再继续走最终的兜底失败逻辑
            // 或重复对限流主机发请求。其它 HttpStatusException（如 503）仍按普通异常处理。
            // 514/429 由 rateLimitedUntil 单独处理，**不计入整源熔断**。
            if (e.statusCode == 514 || e.statusCode == 429) {
                storeRateLimitedUntil(System.currentTimeMillis() + RATE_LIMIT_BACKOFF_MS)
                markOtcRateLimitHit()
                HostTrafficGate.markThrottled(
                    HostTrafficGate.HOST_FUND_F10,
                    "fhsp:$fundCode",
                    e.statusCode
                )
                AppLogger.w("天天基金限流（${e.statusCode}），本周期退避，不再用 Jsoup 兜底猛打", TAG)
                return Result.failure(Exception("天天基金限流（${e.statusCode}），本周期退避"))
            }
            AppLogger.e("HTML 兜底获取天天基金分红失败（${e.statusCode}）: ${e.message}", e, TAG)
        } catch (e: Exception) {
            AppLogger.e("HTML 兜底获取天天基金分红失败: ${e.message}", e, TAG)
        }

        // 落到这里 = 通用失败（5xx 落到反爬页 / 超时 / 解析全空等）：累计触发整源熔断
        // （非 514/429、非 DNS——那两类由各自窗口短退避）。
        fhspOnFailure(System.currentTimeMillis())
        return Result.failure(Exception("无法获取天天基金分红数据"))
    }

    /** 兼容入口：只要记录列表（既有单测与调用方继续用它）。 */
    internal fun parseDividendHtml(html: String, fundCode: String): List<DividendRecord> =
        parseDividendHtmlDetailed(html, fundCode).records

    /**
     * 身份不可用（MISMATCH / UNVERIFIABLE）时统一失败：保留旧分红记录，不写新数据。
     * MISMATCH 已在解析入口计数；这里只补记 UNVERIFIABLE，避免重复告警。
     */
    private fun rejectUnusableIdentity(
        parsed: FundDividendParseResult,
        fundCode: String
    ): Result<FundDividendFetchOutcome>? {
        if (parsed.identity == SourceIdentity.MATCH) return null
        if (parsed.identity == SourceIdentity.UNVERIFIABLE) {
            SourceIdentityGuard.record(
                source = SOURCE_EASTMONEY_FHSP,
                requestedCode = fundCode,
                observedCode = parsed.observedCode,
                status = parsed.identity,
                detail = "页面标题=${parsed.pageTitle?.take(80) ?: "-"}"
            )
        }
        val reason = if (parsed.identity == SourceIdentity.MISMATCH) {
            "页面属于其他基金（observed=${parsed.observedCode ?: "-"}）"
        } else {
            "页面身份无法确认"
        }
        return Result.failure(FundDividendIdentityException("分红页身份校验失败: $fundCode $reason"))
    }

    /**
     * 解析天天基金分红配股HTML页面
     * 表头示例：年份 | 权益登记日 | 除息日 | 每10份分红 | 分红发放日
     *
     * 同时给出**所有真正产出记录的分红表**的数据行数之和作为 A16 残缺判定的分母。
     * 2026-12 起不再遇到第一张表就 `break`：天天基金把同一只基金的分红拆成多张表时，
     * 后面的表会继续读取，避免首抓只拿一部分却被记为完整、24h 内不再重抓。
     * 分母只累加「产出了新记录」的表，并对 (除息日, 每份分红, 发放日) 去重，
     * 防止同一张表重复出现时把分母翻倍、把完整解析误判成残缺。
     */
    internal fun parseDividendHtmlDetailed(
        html: String,
        fundCode: String
    ): FundDividendParseResult {
        val identityCheck = SourceIdentityGuard.checkFundPage(html, fundCode)
        if (identityCheck.status == SourceIdentity.MISMATCH) {
            SourceIdentityGuard.record(
                source = SOURCE_EASTMONEY_FHSP,
                requestedCode = fundCode,
                observedCode = identityCheck.observedCode,
                status = identityCheck.status,
                detail = identityCheck.detail
            )
            return FundDividendParseResult(
                records = emptyList(),
                expectedRowCount = 0,
                identity = identityCheck.status,
                observedCode = identityCheck.observedCode,
                pageTitle = identityCheck.pageTitle,
                pageFingerprint = SourceIdentityGuard.fingerprint(
                    source = SOURCE_EASTMONEY_FHSP,
                    requestedCode = fundCode,
                    observedCode = identityCheck.observedCode,
                    title = identityCheck.pageTitle,
                    rowCount = 0,
                    firstDate = null,
                    lastDate = null
                )
            )
        }

        val records = mutableListOf<DividendRecord>()
        // 所有真正产出记录的分红表的数据行数之和；多表拆分页也能给出正确分母。
        var expectedRowCount = 0
        val seenRecordKeys = mutableSetOf<String>()
        var hasSplit = false
        var splitDate: String? = null

        try {
            val doc = Jsoup.parse(html)
            hasSplit = detectFundShareSplit(doc)
            splitDate = detectFundShareSplitDate(doc)
            val tables = doc.select("table")

            for (table in tables) {
                val tableText = table.text()
                if (!tableText.contains("权益登记日") &&
                    !tableText.contains("除息日") &&
                    !tableText.contains("分红")) {
                    continue
                }

                val headerIndices = parseFundDividendHeaders(table)
                if (headerIndices.exDateIndex < 0 || headerIndices.dividendIndex < 0) {
                    AppLogger.d("未识别到分红表头，尝试下一表格", TAG)
                    continue
                }
                val headerUnit = parseHeaderDividendUnit(table)

                val recordsBeforeTable = records.size
                val rows = table.select("tr")
                for (i in 1 until rows.size) {
                    val row = rows[i]
                    val cells = row.select("td")
                    if (cells.size <= maxOf(headerIndices.exDateIndex, headerIndices.dividendIndex)) continue

                    try {
                        val rawExDate = cells.getOrNull(headerIndices.exDateIndex)?.text()?.trim() ?: ""
                        val regDate = cells.getOrNull(headerIndices.regDateIndex)?.text()?.trim() ?: ""
                        val dividendText = cells.getOrNull(headerIndices.dividendIndex)?.text()?.trim() ?: ""

                        // 除息日过语义校验：除了原来的形态正则，再加真实日历校验，
                        // 挡掉 2026-13-01 / 2026-02-30 这类脏日期——它曾让消费端
                        // month=13 炸 IndexOutOfBounds（见 DividendDateValidator 注释）。
                        // 归一后恒为 10 字符 yyyy-MM-dd，下游可直接当合法日期用。
                        val exDate = DividendDateValidator.normalizeOrNull(rawExDate) ?: continue

                        val dividendPerShare = parseFundDividendAmount(dividendText, headerUnit)
                        if (dividendPerShare > 0 && dividendPerShare <= MAX_DIVIDEND_PER_TEN_SHARES) {
                            val fiscalYear = exDate.substring(0, 4)
                            val paymentDate = parsePayDate(cells, headerIndices.payDateIndex)
                            val key = "$exDate|$dividendPerShare|$paymentDate"
                            if (seenRecordKeys.add(key)) {
                                records.add(
                                    DividendRecord(
                                        exDividendDate = exDate,
                                        dividendPerShare = dividendPerShare.toString(),
                                        announceDate = regDate,
                                        fiscalYear = fiscalYear,
                                        // 钱真正到账的日子，比除息日通常晚 1~4 周
                                        paymentDate = paymentDate
                                    )
                                )
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        AppLogger.w("解析基金分红行失败: ${e.message}", TAG)
                        continue
                    }
                }

                if (records.size > recordsBeforeTable) {
                    // 只统计真正产出新记录的表，避免「同一张表重复出现」把分母翻倍。
                    // 不再 break：天天基金把分红拆成多张表时，后续表也要读。
                    expectedRowCount += countDividendDataRows(table)
                }
            }

            // 兜底：按行查找包含"每10份派"或"每份派"的分红数据
            if (records.isEmpty()) {
                val allRows = doc.select("tr")
                for (row in allRows) {
                    val cells = row.select("td")
                    if (cells.size < 3) continue

                    var date = ""
                    var dividendText = ""

                    for (cell in cells) {
                        val text = cell.text().trim()
                        // 兜底路径与主路径用同一把尺子：形态 + 真实日历双重校验，
                        // 脏日期（2026-13-01 等）连备选资格都不该有
                        val normalized = DividendDateValidator.normalizeOrNull(text)
                        if (normalized != null) {
                            date = normalized
                        }
                        if (text.contains("每10份派") || text.contains("每份派")) {
                            dividendText = text
                        }
                    }

                    if (date.isNotEmpty() && dividendText.isNotEmpty()) {
                        val dividendPerShare = parseFundDividendAmount(dividendText)
                        if (dividendPerShare > 0 && dividendPerShare <= MAX_DIVIDEND_PER_TEN_SHARES) {
                            val fiscalYear = if (date.length >= 4) date.substring(0, 4) else ""
                            val key = "$date|$dividendPerShare|"
                            if (seenRecordKeys.add(key)) {
                                records.add(
                                    DividendRecord(
                                        exDividendDate = date,
                                        dividendPerShare = dividendPerShare.toString(),
                                        announceDate = "",
                                        fiscalYear = fiscalYear
                                    )
                                )
                            }
                        }
                    }
                }
            }

            records.sortByDescending { it.exDividendDate }

        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.e("HTML解析异常: ${e.message}", e, TAG)
        }

        // 兜底逐行扫产出记录时没有「表」可作分母：把预期至少记成已有条数，
        // 避免把兜底解析成功的结果误判成残缺
        if (expectedRowCount == 0 && records.isNotEmpty()) expectedRowCount = records.size

        val sorted = records.sortedByDescending { it.exDividendDate }
        val fingerprint = SourceIdentityGuard.fingerprint(
            source = SOURCE_EASTMONEY_FHSP,
            requestedCode = fundCode,
            observedCode = identityCheck.observedCode,
            title = identityCheck.pageTitle,
            rowCount = sorted.size,
            firstDate = sorted.firstOrNull()?.exDividendDate,
            lastDate = sorted.lastOrNull()?.exDividendDate
        )
        return FundDividendParseResult(
            records = records,
            expectedRowCount = expectedRowCount,
            identity = identityCheck.status,
            observedCode = identityCheck.observedCode,
            pageTitle = identityCheck.pageTitle,
            pageFingerprint = fingerprint,
            hasSplit = hasSplit,
            splitDate = splitDate
        )
    }

    private data class FundDividendHeaderIndices(
        val exDateIndex: Int,
        val regDateIndex: Int,
        val dividendIndex: Int,
        val payDateIndex: Int
    )

    /** 分红金额列的单位；表头与单元格都无法判定时返回 null，由调用方跳过该行并 WARN。 */
    internal enum class DividendAmountUnit { PER_SHARE, PER_TEN_SHARES }

    private fun parseHeaderDividendUnit(table: org.jsoup.nodes.Element): DividendAmountUnit? {
        val rows = table.select("tr")
        val headerRow = rows.firstOrNull { row ->
            val text = row.text()
            text.contains("除息日") || text.contains("权益登记日") || text.contains("分红发放日") ||
                text.contains("每10份分红") || text.contains("每份分红") || text.contains("每 10 份")
        } ?: return null
        // 表头列单位示例：「每10份分红」「每份分红」「每10份派」「每份派」。
        // 只从表头行文本判定，避免把数据行里的「每10份派现金…」误当整列单位。
        return detectDividendUnit(headerRow.text())
    }

    internal fun detectDividendUnit(text: String): DividendAmountUnit? = when {
        Regex("每\\s*10\\s*份").containsMatchIn(text) -> DividendAmountUnit.PER_TEN_SHARES
        Regex("每\\s*份").containsMatchIn(text) -> DividendAmountUnit.PER_SHARE
        else -> null
    }

    private fun parseFundDividendHeaders(table: org.jsoup.nodes.Element): FundDividendHeaderIndices {
        // 顺序敏感：payDate 必须先于 dividend，否则「分红发放日」会被泛化的「分红」抢走该列。
        // 与旧 when 分支顺序（除息日→权益登记日→分红发放日→分红）保持一致。
        val idx = DividendHtmlParser.resolveHeaderIndices(
            table,
            listOf(
                DividendHtmlParser.ColumnSpec("exDate", listOf("除息日"), 2),
                DividendHtmlParser.ColumnSpec("regDate", listOf("权益登记日"), 1),
                DividendHtmlParser.ColumnSpec("payDate", listOf("分红发放日", "派息日"), 4),
                DividendHtmlParser.ColumnSpec(
                    "dividend",
                    listOf("每10份分红", "每份分红", "每10份派", "每份派", "分红"),
                    3
                )
            )
        )
        val exDateIndex = idx["exDate"] ?: -1
        val regDateIndex = idx["regDate"] ?: -1
        val dividendIndex = idx["dividend"] ?: -1
        val payDateIndex = idx["payDate"] ?: -1

        if (exDateIndex < 0) AppLogger.d("未识别除息日列，使用默认索引 2", TAG)
        if (dividendIndex < 0) AppLogger.d("未识别分红金额列，使用默认索引 3", TAG)
        if (payDateIndex < 0) AppLogger.d("未识别分红发放日列，使用默认索引 4", TAG)

        return FundDividendHeaderIndices(exDateIndex, regDateIndex, dividendIndex, payDateIndex)
    }

    /** 取「分红发放日」单元格文本，格式不对就当没有 */
    private fun parsePayDate(cells: org.jsoup.select.Elements, index: Int): String? {
        if (index < 0) return null
        val text = cells.getOrNull(index)?.text()?.trim().orEmpty()
        return if (text.matches(Regex("\\d{4}-\\d{2}-\\d{2}"))) text else null
    }

    /**
     * 解析天天基金分红金额文本，统一转换为"每10份"单位
     * 支持："每10份派现金0.2000元" -> 0.2，"每份派现金0.0200元" -> 0.2
     * 注意：不能简单提取所有数字，否则会误把"每10份"中的"10"也当作金额一部分。
     *
     * 单位口径：单元格自带单位词时以单元格为准；没有单位词时采用表头解析出的
     * [headerUnit]（权威依据）；两者都无法判定时返回 0.0 并 WARN（调用方会跳过该行），
     * 绝不默认按每10份猜测。
     */
    internal fun parseFundDividendAmount(
        text: String,
        headerUnit: DividendAmountUnit? = null
    ): Double {
        if (text.isBlank()) return 0.0

        // 标准格式：每10份派现金0.2000元 / 每份派现金0.0200元（允许「派 0.2」「派现金人民币0.2」）
        val match = Regex("派(?:现金)?\\s*(?:人民币)?\\s*([0-9]+(?:\\.[0-9]+)?)").find(text)
        val numericValue = if (match != null) {
            match.groupValues[1].toDoubleOrNull() ?: 0.0
        } else {
            // 兜底：先剔除单位词（每10份/每份/现金/人民币/分红/派/元/空白）再取第一个数值。
            // 旧实现拼全文所有数字，会把「每10份」里的 10 拼成 100.2000 → 超 100 上限整行丢弃。
            AppLogger.w("无法按标准格式解析分红金额: $text，尝试兜底提取", TAG)
            val cleaned = text.replace(
                Regex("每\\s*10\\s*份|每\\s*份|人民币|现金|分红|派|元|\\s+"),
                ""
            )
            Regex("[0-9]+(?:\\.[0-9]+)?").find(cleaned)?.value?.toDoubleOrNull() ?: 0.0
        }

        if (numericValue <= 0) return 0.0

        val unit = detectDividendUnit(text) ?: headerUnit
        if (unit == null) {
            AppLogger.w("无法判定分红单位（单元格与表头均无单位词），跳过该行: $text", TAG)
            return 0.0
        }
        return when (unit) {
            DividendAmountUnit.PER_TEN_SHARES -> numericValue
            DividendAmountUnit.PER_SHARE -> numericValue * 10.0
        }
    }
}

/**
 * 分红页解析结果：记录列表 + [FundDividendApiService.parseDividendHtmlDetailed] 实际读取的
 * 那张表的数据行数（A16 残缺判定的分母，口径与解析器的 `break` 位置严格一致）。
 */
internal data class FundDividendParseResult(
    val records: List<DividendRecord>,
    val expectedRowCount: Int,
    val identity: SourceIdentity = SourceIdentity.UNVERIFIABLE,
    val observedCode: String? = null,
    val pageTitle: String? = null,
    val pageFingerprint: String? = null,
    /**
     * 本页「拆分详情」里有真实折算记录。拆分/份额折算后，
     * `累计净值 - 单位净值` 不再是「名义每份分红之和」的同口径量，
     * 对账必须跳过（否则 260101 这类 2007 年 1:2.1307 折算的基金会长期误报）。
     */
    val hasSplit: Boolean = false,
    /**
     * 「拆分详情」表里最近一次拆分/份额折算日（yyyy-MM-dd）。
     * 折算日之前的记录是旧份额口径，TTM/年度预计只算折算日之后的记录。
     */
    val splitDate: String? = null
)

/**
 * 天天基金 fhsp 页面这一**源**的溯源标识（[FundDividendFetchOutcome.source] 的默认值）。
 *
 * 收成具名常量是因为它不只是日志/溯源用的标签：`DividendRepository` 判「要不要为
 * 空结论再做一次 cache-bust 重抓」时要拿它比对 —— 空结论**本来就是 fhsp 自己给的**
 * 就没必要再问同一个源一次（详见 [DividendRepository] 里那段 cache-bust 的注释）。
 * 散字符串一旦拼错就会静默退化成「每次都重抓」，所以只有这一份。
 */
internal const val SOURCE_EASTMONEY_FHSP = "eastmoney_fhsp"

/**
 * 一次场外基金分红抓取的完整结论：记录 + 页面结论 + 页面归属。
 *
 * 仓库层只在 [isTrustworthyEmpty] 为真时清空旧自动记录；其余空结果一律保留旧值，
 * 避免反爬页 / 解析残缺 / 串页把已有分红洗掉。
 */
internal data class FundDividendFetchOutcome(
    val records: List<DividendRecord>,
    val verdict: FundDividendPageVerdict,
    val identity: SourceIdentity,
    val observedCode: String? = null,
    val pageTitle: String? = null,
    val pageFingerprint: String? = null,
    val source: String = SOURCE_EASTMONEY_FHSP,
    val hasSplit: Boolean = false,
    val splitDate: String? = null
) {
    /**
     * 可信空结论：页面明确声明「暂无分红信息」**且**页面确属请求的基金。
     *
     * 只有这种情况允许清空旧自动记录；身份无法确认（404 无页面、title 缺失）也不行，
     * 因为「拿不到页面」与「页面说没有」是两回事。
     */
    val isTrustworthyEmpty: Boolean
        get() = records.isEmpty() &&
            verdict == FundDividendPageVerdict.NO_DIVIDEND_DECLARED &&
            identity == SourceIdentity.MATCH
}

/** 把解析结果带上本次页面结论，转成可传播到仓库层的抓取结论。 */
internal fun FundDividendParseResult.toFetchOutcome(
    verdict: FundDividendPageVerdict
): FundDividendFetchOutcome = FundDividendFetchOutcome(
    records = records,
    verdict = verdict,
    identity = identity,
    observedCode = observedCode,
    pageTitle = pageTitle,
    pageFingerprint = pageFingerprint,
    hasSplit = hasSplit,
    splitDate = splitDate
)

/** 404（该基金在天天基金没有 fhsp 页）：能确定「没有数据」，但无从确认页面归属。 */
internal fun pageMissingOutcome(): FundDividendFetchOutcome = FundDividendFetchOutcome(
    records = emptyList(),
    verdict = FundDividendPageVerdict.NO_DIVIDEND_DECLARED,
    identity = SourceIdentity.UNVERIFIABLE
)

/** 页面明确属于另一只基金（或无法确认身份），不能把记录写进当前 symbol。 */
internal class FundDividendIdentityException(message: String) : java.io.IOException(message)

/** 分红页解析可疑（截断/空解析），用于触发一次 cache-bust 重抓，而不是直接当成源故障。 */
internal class SuspiciousFundDividendParseException(message: String) : java.io.IOException(message)

/**
 * A16 解析可疑的统一文案：必须同时给出「实际解析 N 条」与「预期 M 条」，
 * 不能笼统写成「0 条」——残缺解析常常是「解出 2 条、实际 10 行」，
 * 旧文案会把排障方向直接带偏。
 */
internal fun fundDividendSuspiciousMessage(
    fundCode: String,
    actualRecordCount: Int,
    expectedRowCount: Int,
    fromJsoup: Boolean = false
): String = buildString {
    append("分红页解析可疑[$fundCode]：实际解析 $actualRecordCount 条 / 预期 $expectedRowCount 条")
    if (fromJsoup) append("（Jsoup 兜底）")
}

/**
 * 判断这页是不是**真的分红页**（而不是反爬页 / 错误页）。
 *
 * 判据是「有没有分红表的表头」，**不是**「有没有数据行」：
 * 一只从没分过红的基金，页面上照样是
 * 「年份 | 权益登记日 | 除息日 | 每10份分红 | 分红发放日」表头 + 一行「暂无分红信息!」
 * —— **表头在、数据不在**。表头在就说明拿对了页面，此时 0 条是真实答案，
 * 不该再抓一遍（以前就因为这里判错，87% 的空标的都被抓了第二遍，
 * 还把接口往 HTTP 514 限流上撞）；表头不在才说明拿到了反爬页，值得换条路重试。
 *
 * 两个关键词都收：极端情况下页面可能只渲染出表头、或只渲染出空提示。
 * 放在文件级而不是类里，是为了能直接 JVM 单测（不用构造带 OkHttp 客户端的实例）。
 */
internal fun isRealDividendPage(html: String): Boolean =
    html.contains("权益登记日") || html.contains("暂无分红信息")

/**
 * 页面「拆分详情」里是否有真实折算记录。
 *
 * 天天基金的无拆分基金也会渲染拆分表，但表体是「暂无拆分信息!」；有拆分的基金
 * 则是 `拆分折算日 | 拆分类型 | 拆分折算比例` 的真实数据行（如 260101 的
 * 2007-03-19 份额折算 1:2.1307）。先按表头锁定拆分表，再用空态提示排除。
 *
 * 拆分/份额折算会重述份额，折算前的「每 10 份分红」与折算后的净值差不再同一口径，
 * 分红对账的恒等式不成立；识别出来后由对账侧跳过（不是删数据）。
 */
internal fun detectFundShareSplit(doc: org.jsoup.nodes.Document): Boolean =
    doc.select("table").any { table ->
        val text = table.text()
        val looksLikeSplitTable = text.contains("拆分折算比例") ||
            text.contains("拆分类型") ||
            text.contains("拆分折算日")
        looksLikeSplitTable && !text.contains("暂无拆分信息")
    }

/** 字符串入口，便于 JVM 单测直接喂 HTML。 */
internal fun hasFundShareSplit(html: String): Boolean =
    runCatching { detectFundShareSplit(Jsoup.parse(html)) }.getOrDefault(false)

/**
 * 从拆分详情表里取出最近一次拆分/份额折算日（yyyy-MM-dd）。
 *
 * 表头固定含「拆分折算日」，数据行形如 `2007 | 2007-03-19 | 份额折算 | 1:2.1307`。
 * 只认带表头且不含「暂无拆分信息」的表；取所有可解析日期中最晚的一条（多次折算取最近）。
 */
internal fun detectFundShareSplitDate(doc: org.jsoup.nodes.Document): String? {
    var latest: String? = null
    val dateRegex = Regex("\\d{4}-\\d{2}-\\d{2}")
    doc.select("table").forEach { table ->
        val text = table.text()
        if (!text.contains("拆分折算日") || text.contains("暂无拆分信息")) return@forEach
        table.select("tr").forEach { row ->
            row.select("td").forEach { cell ->
                val match = dateRegex.find(cell.text())?.value ?: return@forEach
                val currentLatest = latest
                if (currentLatest == null || match > currentLatest) latest = match
            }
        }
    }
    return latest
}

/**
 * 分红页 + 解析结果的三态判定（R1：区分「确实无分红」与「解析可疑的 0 条」）。
 *
 * [isRealDividendPage] 只回答「拿到的页面对不对」，语义保持不变（现有回归单测依赖它）。
 * 但「页面是对的」不等于「0 条就是答案」：真机诊断里一轮刷新出现 79 次
 * 「HTTP 200 / HTML ~41KB / 含『每10份分红』表头 / 解析到 0 条」，
 * 成因可能是表头索引失败、[DividendDateValidator] 日期校验丢弃、金额解析失败或页面改版。
 * 旧逻辑一律 `Result.success(emptyList())`，[DividendRepository] 随即删旧记录并写 7 天
 * 负缓存，年化收入在点刷新后当场缩水，下次抓全又涨回来 —— 正是用户报告的「跳动巨大」。
 *
 * 取舍：只有页面明确写着「暂无分红信息」才认空结论；解析可疑按失败处理（源未应答、
 * 保留旧记录、不计入整源熔断）。代价是真正停止分红但页面没写空态提示的标的会
 * 多保留一段旧值，本轮以「宁可保守、不可误删」为准，KDoc 明示、不实现完整 TTL 机制。
 *
 * 与 [isRealDividendPage] 一样放文件级，便于 JVM 单测直接覆盖四类 HTML。
 */
internal enum class FundDividendPageVerdict {
    /** 解析到至少一条记录，正常返回。 */
    HAS_RECORDS,

    /** 页面明确声明「暂无分红信息」，空列表是真实答案，可以写负缓存。 */
    NO_DIVIDEND_DECLARED,

    /** 真分红页有表头，但一条都没解析出来且没有空态提示 —— 解析可疑，必须保留旧记录。 */
    SUSPICIOUS_EMPTY_PARSE,

    /** 根本不是分红页（反爬/错误页），值得换条路重试。 */
    NOT_A_DIVIDEND_PAGE
}

internal fun classifyFundDividendPage(html: String, recordCount: Int, expectedRowCount: Int = 0): FundDividendPageVerdict {
    if (!isRealDividendPage(html)) return FundDividendPageVerdict.NOT_A_DIVIDEND_PAGE
    if (recordCount > 0) {
        // A16（阻断）残缺解析判定：页面分红表实际有 `expectedRowCount` 个数据行，却只解析出
        // 远少于它的 `recordCount`（不到一半），说明这次解析大概率不完整（表头索引失败 /
        // 日期或金额校验批量丢弃 / 页面改版），绝不能当成「确实有记录」就放行去洗库 ——
        // 必须按解析可疑处理，让上层走失败、保留旧记录。
        // 阈值取「小于一半」：正常完整页即便 countDividendDataRows 多算一两行（汇总行等）
        // 也不会误伤；真正残缺（10 行只解出 2 行）必然命中。默认 expectedRowCount=0 时
        // 不触发，行为退化为从前（既有的纯函数单测不传该参数，完全不受影响）。
        if (expectedRowCount > recordCount * 2) {
            return FundDividendPageVerdict.SUSPICIOUS_EMPTY_PARSE
        }
        return FundDividendPageVerdict.HAS_RECORDS
    }
    if (html.contains("暂无分红信息")) return FundDividendPageVerdict.NO_DIVIDEND_DECLARED
    return FundDividendPageVerdict.SUSPICIOUS_EMPTY_PARSE
}

/**
 * 统计**单张**分红表里「数据行」的数量（不含表头），供 [classifyFundDividendPage] 的
 * A16 残缺解析判定使用。
 *
 * 只数含 `<td>` 且含 4 位年份的 `<tr>`，过滤掉「共 1 页」这类汇总行与 `<th>` 表头行——
 * 否则会把汇总行也算进去，导致完整页被误判成残缺。解析异常时返回 0（保守：不算残缺）。
 *
 * **必须传入解析器实际读取的那张 table**（见 [FundDividendApiService.parseDividendHtmlDetailed]）：
 * 对整页多表求和会让「分红被拆成多张表」的页面分母虚高，把完整解析误判成残缺。
 */
internal fun countDividendDataRows(table: org.jsoup.nodes.Element): Int {
    return try {
        var count = 0
        for (row in table.select("tr")) {
            val cells = row.select("td")
            if (cells.isEmpty()) continue
            if (cells.any { it.text().contains(Regex("\\d{4}")) }) count++
        }
        count
    } catch (e: Exception) { 0 }
}

/**
 * 判断异常是不是「主机不可达」（DNS 解析失败）。
 *
 * 只看 UnknownHostException：它是**确定性**故障（同一个域名解析不了，重试也解析不了），
 * 值得整轮退避。超时/连接重置这类**偶发**故障不在此列——它们下一只可能就成了，
 * 整轮短路会白白牺牲正常的标的，所以刻意不收。
 *
 * OkHttp 会把真实原因包在 IOException 的 cause 链里，故要沿 cause 找一层。
 * 与 isRealDividendPage 一样放文件级，便于 JVM 单测。
 */
internal fun isHostUnreachable(e: Throwable): Boolean {
    var cur: Throwable? = e
    var depth = 0
    while (cur != null && depth < 5) {
        if (cur is java.net.UnknownHostException) return true
        cur = cur.cause
        depth++
    }
    return false
}

/**
 * 场外基金退避窗口的持久化后端。只负责几个时间戳的读写，不碰业务。
 *
 * 由 data 层用 SharedPreferences 实现并注入 [FundDividendApiService.backoffStore]，
 * 使限流(514/429)与主机不可达(DNS)两个**确定性短退避窗口**跨进程存活，
 * 避免「进程被系统回收 → 内存退避全丢 → 冷启动 / 刚重启又打一波 514」的放大器。
 * 整源熔断(fhsp)是动态状态机、已有自愈，不在此持久化（跨进程持久化反而可能误判已恢复的源）。
 *
 * 默认 null 时退避仅存内存，便于无 Context 的单元测试（既有测试直接读写内存字段，
 * 完全不受此接口影响）。
 */
internal interface OtcBackoffStore {
    /** 读取某窗口的截止时间戳（绝对毫秒）；不存在返回 0L。 */
    fun get(key: String): Long
    /** 写入某窗口的截止时间戳（绝对毫秒）。 */
    fun set(key: String, value: Long)
}
