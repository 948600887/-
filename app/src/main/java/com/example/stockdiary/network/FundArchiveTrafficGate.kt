package com.example.stockdiary.network

import com.example.stockdiary.utils.AppLogger
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * 东财基金接口（档案 `FundArchivesDatas.aspx` + 移动端 `FundMNInverstPosition`）的
 * **全局流量闸**。
 *
 * ## 为什么需要它（2026-12-19 线上事故）
 *
 * 109 只基金 × 2~3 个报告期候选在 6 路并发下 5 秒打了 273 次请求，被东财按 IP
 * 反爬：15:59:51.903~15:59:56.924 全是 `514 GET ... (0B)`，当天没有一次档案 200。
 * 514 属于「继续打只会更糟」的源级拒绝，必须**立即停手**，而不是每只基金都重试一遍。
 *
 * ## 四道闸（2026-12-20 收紧）
 *
 * 1. **令牌桶 1 次/秒、桶容量 1**（[PERMITS_PER_SECOND]）：档案与移动端回落**共用**
 *    这只桶，串行 + 匀速，不再允许瞬间并出 4 个（那正是 514 的触发条件）；
 * 2. **514 熔断 45 分钟**（[BLOCK_MS]）：源的真实惩罚是小时级，10 分钟解禁后整批再冲
 *    只会二次撞墙。熔断期内所有基金直接跳过档案、走移动端回落——[canUseArchive]
 *    就是给编排层判这个的；
 * 3. **单只基金负缓存 45 分钟**（[NEGATIVE_TTL_MS]）：与熔断**同量级**。若负缓存比熔断
 *    长，解禁后上一轮那几只仍被跳过，可用集合会一轮轮单调缩小；
 * 4. **514 计数分「本轮 / 进程累计」**（[roundThrottleCount] / [throttleCount]）：
 *    进程累计**只增不减**（档案 200 也不清零），否则日志会系统性低估跳闸次数；
 *    本轮计数在档案 200 或手动刷新时归零。
 *
 * 状态全在内存，进程重启即清零；不落库、不参与快照与净资产。
 * 时间与等待都可注入（[nowProvider] / [sleeper]），单测不真的等。
 *
 * ## 并发（2026-12-19 补）
 *
 * 这些状态**不是**只被一个协程访问：编排层虽然已收成单路，但档案/移动端回落/补
 * ETFCODE 仍可能由不同协程交错调用。因此：
 * - 简单标量（熔断截止、514 计数）用 `@Volatile` 保证可见性；
 * - 负缓存 `LinkedHashMap` 不是线程安全的，读写与 [trimNegative] 的遍历全部收进
 *   [lock]；`markThrottled` 遍历时另一个线程 `remove` 会抛
 *   `ConcurrentModificationException`，那会让正在收尾的抓取协程直接崩掉。
 * 令牌桶本身只有 [acquire] 访问，仍用协程 [mutex]（其中不再触碰上面的状态，无锁序问题）。
 */
internal object FundArchiveTrafficGate {

    const val TAG = "FundArchiveGate"

    /** 档案接口的业务拒绝码：不是标准限流码，东财用它表示「请求过密」。 */
    const val THROTTLE_HTTP_CODE = 514

    /** 令牌桶速率：每秒 1 次。档案与移动端回落共用（2026-12-20 从 4 收紧）。 */
    const val PERMITS_PER_SECOND = 1.0

    /** 桶容量：只留 1 枚，禁止瞬间并出多个请求（2026-12-20 从 4 收紧）。 */
    private const val BURST_CAPACITY = 1.0

    /** 514 后的档案停用时长：45 分钟（源的真实惩罚是小时级，10 分钟不够）。 */
    const val BLOCK_MS = 45 * 60 * 1000L

    /**
     * 单只基金被 514 拒后的负缓存时长：45 分钟，与 [BLOCK_MS] **同量级同起点**。
     *
     * 两者同时到期，解禁后上一轮被拒的基金不会被继续跳过；若负缓存更长，
     * 每轮都会「全局解禁但上一轮那几只仍不可用」，可用集合单调缩小。
     */
    const val NEGATIVE_TTL_MS = BLOCK_MS

    /** 负缓存上限：覆盖当前 109 只规模并留余量，超限按写入时间淘汰最旧。 */
    private const val MAX_NEGATIVE = 256

    /** 档案接口返回 514；编排层据此立即短路到移动端。 */
    class ThrottledException(message: String) : Exception(message)

    private val mutex = Mutex()

    /** 负缓存 / 熔断截止 / 计数的互斥锁（见文件头「并发」）。 */
    private val lock = Any()

    private var tokens = BURST_CAPACITY
    private var lastRefillMillis = 0L

    @Volatile
    private var blockedUntilMillis = 0L

    @Volatile
    private var throttleCountValue = 0

    /** 本轮 514 次数：档案 200 / 手动刷新时归零，只用于日志看清「这波打了几次」。 */
    @Volatile
    private var roundThrottleCountValue = 0

    private val negativeUntil = LinkedHashMap<String, Long>()

    /** 时钟注入点：只影响令牌补充与熔断判定，单测用它推进时间。 */
    @Volatile
    var nowProvider: () -> Long = { System.currentTimeMillis() }

    /**
     * 等待注入点：默认 `delay`。单测替换成「推进假时钟」即可零耗时地跑完限速逻辑。
     *
     * 不用 `Thread.sleep`：调用方本来就跑在协程里，阻塞线程会占用 Dispatchers.IO 的额度。
     */
    @Volatile
    var sleeper: suspend (Long) -> Unit = { delay(it) }

    /** 档案接口当前是否被 514 熔断。 */
    fun isBlocked(): Boolean = nowProvider() < blockedUntilMillis

    /** 熔断截止时刻（epoch ms），0 表示从未熔断。 */
    fun blockedUntil(): Long = blockedUntilMillis

    /**
     * 熔断剩余秒数（向上取整）；0 = 当前没被熔断。
     *
     * 只给「档案请求一行」的埋点用（2026-12-21）：日志里能看到「这次被短路时还剩多久」，
     * 不必再靠时间戳自己减。
     */
    fun remainingCooldownSeconds(): Long {
        val remaining = blockedUntilMillis - nowProvider()
        if (remaining <= 0L) return 0L
        return (remaining + 999L) / 1000L
    }

    /** 这只基金自己还差多少毫秒解禁负缓存；0 = 没有负缓存。 */
    fun negativeRemainingSeconds(code: String): Long {
        val now = nowProvider()
        val until = synchronized(lock) { negativeUntil[code] } ?: return 0L
        val remaining = until - now
        if (remaining <= 0L) return 0L
        return (remaining + 999L) / 1000L
    }

    /**
     * 514 **进程累计**计数：只增不减，档案 200 也不清零。
     *
     * 旧实现见到 200 就归零，日志里的「累计 N 次」永远只反映最后一次 200 之后的一小段，
     * 系统性低估跳闸次数（2026-12-20 修正）。要看「这波」用 [roundThrottleCount]。
     */
    fun throttleCount(): Int = throttleCountValue

    /** 本轮 514 次数：档案 200 或手动刷新后归零，仅用于日志区分「本轮 / 累计」。 */
    fun roundThrottleCount(): Int = roundThrottleCountValue

    /**
     * 这只基金现在能不能打档案接口：熔断期内、或命中它自己的 514 负缓存，都不行。
     *
     * 编排层在**每只基金开始前**判一次：不允许就直接走移动端，并把快照标成
     * `archiveThrottled=true`（覆盖率卡的「其中 N 只因限流回落」靠它）。
     */
    fun canUseArchive(code: String): Boolean {
        val now = nowProvider()
        if (now < blockedUntilMillis) return false
        synchronized(lock) {
            val until = negativeUntil[code] ?: return true
            if (now < until) return false
            negativeUntil.remove(code)
            return true
        }
    }

    /** 取一枚令牌；不够就挂起到够为止。 */
    suspend fun acquire() {
        while (true) {
            val waitMs = mutex.withLock {
                val now = nowProvider()
                refill(now)
                if (tokens >= 1.0) {
                    tokens -= 1.0
                    0L
                } else {
                    // 补足到 1 枚还差多少毫秒；至少 1ms，避免 0ms 空转。
                    kotlin.math.ceil((1.0 - tokens) / (PERMITS_PER_SECOND / 1000.0))
                        .toLong()
                        .coerceAtLeast(1L)
                }
            }
            if (waitMs <= 0L) return
            sleeper(waitMs)
        }
    }

    /** 见到 514：熔断 45 分钟 + 该基金负缓存 45 分钟 + 本轮/累计计数各 +1。 */
    fun markThrottled(code: String) {
        val now = nowProvider()
        synchronized(lock) {
            throttleCountValue += 1
            roundThrottleCountValue += 1
            blockedUntilMillis = now + BLOCK_MS
            negativeUntil[code] = now + NEGATIVE_TTL_MS
            trimNegative(now)
            AppLogger.w(
                "档案接口 HTTP $THROTTLE_HTTP_CODE，停用档案 ${BLOCK_MS / 60_000} 分钟，" +
                    "本轮回落移动端: code=$code 本轮第 $roundThrottleCountValue 次 / " +
                    "进程累计 $throttleCountValue 次",
                TAG
            )
        }
    }

    /**
     * 档案接口返回 200：清掉本轮 514 计数并解除该基金的负缓存。
     *
     * **进程累计计数不清零**：那是跳闸历史，不是当前状态；清零会让日志低估。
     * **不动熔断截止时刻**：514 之后仍可能有在途请求返回 200，若顺手解开熔断，
     * 其余基金就会接着打——「当轮立即停用」等于没做。等 [BLOCK_MS] 自然到期。
     */
    fun markArchiveOk(code: String) {
        synchronized(lock) {
            roundThrottleCountValue = 0
            negativeUntil.remove(code)
        }
    }

    /**
     * 用户手动刷新入口：解除熔断遮挡与全部负缓存，本轮计数归零。
     *
     * 只由 `FundHoldingAPI.onManualRefresh()` 在**一轮刷新的开头**调一次——
     * 每只基金各调一次会把「刚撞上的 514」立刻抹掉，整批 109 只又会轮流去撞墙。
     * 进程累计 514 次数故意保留，便于复盘「这个进程一共被限流几次」。
     */
    fun resetForManualRefresh() {
        val now = nowProvider()
        synchronized(lock) {
            val wasBlocked = now < blockedUntilMillis
            blockedUntilMillis = 0L
            negativeUntil.clear()
            roundThrottleCountValue = 0
            if (wasBlocked) {
                AppLogger.i(
                    "手动刷新解除档案限流遮挡（进程累计 514 $throttleCountValue 次），本轮重新试探档案",
                    TAG
                )
            }
        }
    }

    /** 单测专用：恢复出厂值（令牌满桶、无熔断、无负缓存、计数归零）。 */
    fun resetForTesting() {
        synchronized(lock) {
            throttleCountValue = 0
            roundThrottleCountValue = 0
            blockedUntilMillis = 0L
            negativeUntil.clear()
        }
        tokens = BURST_CAPACITY
        lastRefillMillis = 0L
        nowProvider = { System.currentTimeMillis() }
        sleeper = { delay(it) }
    }

    /** 按经过时间补令牌。首次调用只对表、不补（否则会把开机以来的时间算成令牌）。 */
    private fun refill(now: Long) {
        if (lastRefillMillis == 0L) {
            lastRefillMillis = now
            tokens = BURST_CAPACITY
            return
        }
        val elapsed = now - lastRefillMillis
        if (elapsed <= 0L) return
        tokens = (tokens + elapsed * PERMITS_PER_SECOND / 1000.0).coerceAtMost(BURST_CAPACITY)
        lastRefillMillis = now
    }

    /** 清掉已过期的负缓存；再超上限就删最旧的（LinkedHashMap 保持写入序）。 */
    private fun trimNegative(now: Long) {
        val iterator = negativeUntil.entries.iterator()
        while (iterator.hasNext()) {
            if (iterator.next().value <= now) iterator.remove()
        }
        while (negativeUntil.size > MAX_NEGATIVE) {
            val oldest = negativeUntil.keys.firstOrNull() ?: break
            negativeUntil.remove(oldest)
        }
    }
}
