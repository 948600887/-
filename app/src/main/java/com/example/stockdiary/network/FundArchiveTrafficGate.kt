package com.example.stockdiary.network

/**
 * 东财基金档案链路（`fundf10.eastmoney.com`）的流量闸**门面**。
 *
 * ## 历史
 *
 * 2026-12-19 线上事故后，档案 `FundArchivesDatas.aspx` + 移动端 `FundMNInverstPosition`
 * 共用一个 1 次/秒令牌桶、514 熔断 45 分钟、单只基金负缓存 45 分钟、514 计数分「本轮 /
 * 进程累计」。2026-12-30 起底层状态迁到 [HostTrafficGate]：**同一 host 的所有调用方**
 * （档案 jjcc/zqcc、移动端持仓、画像、中证 jbgk、fhsp 分红）共享同一只桶与同一套熔断，
 * 不再各自维护一份互不相识的预算。
 *
 * 本对象保留原有方法签名与常量，供既有编排层与单测无缝调用；所有状态读写都委托给
 * [HostTrafficGate.HOST_FUND_F10]。口径不变：
 *
 * 1. **令牌桶 1 次/秒、桶容量 1**（[PERMITS_PER_SECOND]）；
 * 2. **514 熔断 45 分钟**（[BLOCK_MS]）；
 * 3. **单只基金负缓存 45 分钟**（[NEGATIVE_TTL_MS]，与熔断同量级同起点）；
 * 4. **514 计数分「本轮 / 进程累计」**，累计只增不减。
 *
 * 状态全在内存，进程重启即清零；不落库、不参与快照与净资产。
 */
internal object FundArchiveTrafficGate {

    const val TAG = "FundArchiveGate"

    /** 档案接口的业务拒绝码：不是标准限流码，东财用它表示「请求过密」。 */
    const val THROTTLE_HTTP_CODE = HostTrafficGate.THROTTLE_HTTP_CODE

    /** 令牌桶速率：每秒 1 次。与 fhsp 分红、jbgk 等同一 host 调用方共享。 */
    const val PERMITS_PER_SECOND = 1.0

    /** 514 后的档案停用时长：45 分钟。 */
    const val BLOCK_MS = 45 * 60 * 1000L

    /** 单只基金被 514 拒后的负缓存时长：45 分钟，与 [BLOCK_MS] 同量级同起点。 */
    const val NEGATIVE_TTL_MS = BLOCK_MS

    /** 档案接口返回 514；编排层据此立即短路到移动端。 */
    class ThrottledException(message: String) : Exception(message)

    /** 时钟注入点：转发给 [HostTrafficGate]，单测用它推进时间。 */
    var nowProvider: () -> Long
        get() = HostTrafficGate.nowProvider
        set(value) {
            HostTrafficGate.nowProvider = value
        }

    /** 等待注入点：转发给 [HostTrafficGate]，单测用假等待零耗时推进。 */
    var sleeper: suspend (Long) -> Unit
        get() = HostTrafficGate.sleeper
        set(value) {
            HostTrafficGate.sleeper = value
        }

    /** 档案接口当前是否被 514 熔断。 */
    fun isBlocked(): Boolean = HostTrafficGate.isBlocked(HostTrafficGate.HOST_FUND_F10)

    /** 熔断截止时刻（epoch ms），0 表示从未熔断。 */
    fun blockedUntil(): Long = HostTrafficGate.blockedUntil(HostTrafficGate.HOST_FUND_F10)

    /** 熔断剩余秒数（向上取整）；0 = 当前没被熔断。 */
    fun remainingCooldownSeconds(): Long =
        HostTrafficGate.remainingCooldownSeconds(HostTrafficGate.HOST_FUND_F10)

    /** 这只基金自己还差多少毫秒解禁负缓存；0 = 没有负缓存。 */
    fun negativeRemainingSeconds(code: String): Long =
        HostTrafficGate.negativeRemainingSeconds(HostTrafficGate.HOST_FUND_F10, code)

    /** 514 进程累计计数：只增不减。 */
    fun throttleCount(): Int = HostTrafficGate.throttleCount(HostTrafficGate.HOST_FUND_F10)

    /** 本轮 514 次数：档案 200 或手动刷新后归零。 */
    fun roundThrottleCount(): Int =
        HostTrafficGate.roundThrottleCount(HostTrafficGate.HOST_FUND_F10)

    /** 这只基金现在能不能打档案接口：熔断期内、或命中它自己的负缓存，都不行。 */
    fun canUseArchive(code: String): Boolean =
        HostTrafficGate.canUse(HostTrafficGate.HOST_FUND_F10, code)

    /** 取一枚令牌；不够就挂起到够为止（与同 host 其它链路共享）。熔断中抛 [ThrottledException]。 */
    suspend fun acquire() {
        try {
            HostTrafficGate.acquire(HostTrafficGate.HOST_FUND_F10, TrafficPriority.INTERACTIVE)
        } catch (e: HostTrafficGate.ThrottledException) {
            throw ThrottledException(e.message ?: "档案同域流量闸熔断中")
        }
    }

    /** 见到 514：host 熔断 45 分钟 + 该基金负缓存 45 分钟 + 本轮/累计计数各 +1。 */
    fun markThrottled(code: String) {
        HostTrafficGate.markThrottled(HostTrafficGate.HOST_FUND_F10, code, THROTTLE_HTTP_CODE)
    }

    /** 档案接口返回 200：清掉本轮计数并解除该基金负缓存；不清进程累计、不动熔断截止。 */
    fun markArchiveOk(code: String) {
        HostTrafficGate.markOk(HostTrafficGate.HOST_FUND_F10, code)
    }

    /** 用户手动刷新入口：解除熔断遮挡与全部负缓存，本轮计数归零；进程累计保留。 */
    fun resetForManualRefresh() {
        HostTrafficGate.resetForManualRefresh(HostTrafficGate.HOST_FUND_F10)
    }

    /** 单测专用：恢复出厂值（转发给 HostTrafficGate）。 */
    fun resetForTesting() {
        HostTrafficGate.resetForTesting()
    }
}
