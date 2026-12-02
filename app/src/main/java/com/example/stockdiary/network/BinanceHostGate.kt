package com.example.stockdiary.network

import com.example.stockdiary.common.BreakerPhase
import com.example.stockdiary.common.SyncLimits
import com.example.stockdiary.common.ThreeStateCircuitBreaker
import com.example.stockdiary.utils.AppLogger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger

/**
 * 熔断相位（标准三态断路器）。对外枚举保持原样，内部迁移委托
 * [ThreeStateCircuitBreaker]。
 */
internal enum class Phase { CLOSED, OPEN, HALF_OPEN }

/**
 * 失败类型：区分「瞬断」与「地区封锁」，二者计数与粘死策略不同。
 */
internal enum class FailureType { TRANSIENT, REGION_BLOCKED }

/**
 * 币安主机级熔断器（公开行情主机 data-api.binance.vision）——主机级粒度的薄策略适配器。
 *
 * 相位迁移机制由 [ThreeStateCircuitBreaker] 统一提供；本类保留主机级特有策略：
 * - **双计数**：[FAIL_THRESHOLD]（瞬断）与 [REGION_BLOCKED_FAIL_THRESHOLD]（451/403）；
 * - **地区封锁粘死**：一旦据此熔断即永久拒探测（进程内），灭掉「每 5 分钟空探 451」；
 * - **UI 镜像** [unavailable]：相位真正变化时发布，供卡片即时刷新标签；
 * - **blockCount**：只统计「从健康态判死」，探测失败重开不计入。
 *
 * 阈值铁律：[FAIL_THRESHOLD] 必须严格大于同步并发度 6，否则单波并发超时即误熔。
 */
internal object BinanceHostGate {
    private const val TAG = "BinanceHostGate"

    /** 触发熔断的连续网络级失败次数（必须 > 价格同步并发度 6）。 */
    const val FAIL_THRESHOLD = SyncLimits.FAIL_THRESHOLD

    /**
     * 地区封锁（451/403）**专用**的熔断阈值，取 2（不取 1）：
     * 粘死代价大，连续两条才判定是真封锁；单发仍只计数不熔断。
     */
    const val REGION_BLOCKED_FAIL_THRESHOLD = 2

    /** 熔断冷却时长（毫秒）。取 5 分钟，配合半开探测降低恢复成本。 */
    const val COOLDOWN_MS = 5 * 60 * 1000L

    /** 半开探测自愈截止（毫秒）。探测被取消未 resolve 时防止相位永久卡 HALF_OPEN。 */
    internal const val PROBE_TIMEOUT_MS = 30_000L

    private val totalFailures = AtomicInteger(0)
    private val regionFailures = AtomicInteger(0)

    /** 累计「从健康态判死」的次数（探测失败的重开不计入）。 */
    private val blockCount = AtomicInteger(0)

    /**
     * 粘性「地区封锁」标记（仅由 [FailureType.REGION_BLOCKED] 据此熔断时置位）。
     * 置位后 [tryAcquireProbe] 永久拒绝探测，直到进程重启 / [resetForTesting]。
     */
    @Volatile
    private var regionBlocked: Boolean = false

    private val _unavailable = MutableStateFlow(false)
    val unavailable: StateFlow<Boolean> = _unavailable.asStateFlow()

    private val core = ThreeStateCircuitBreaker(
        cooldownMs = COOLDOWN_MS,
        probeTimeoutMs = PROBE_TIMEOUT_MS,
        allowProbe = { !regionBlocked },
        onPhaseChanged = { publishPhase() }
    )

    private fun publishPhase() {
        _unavailable.value = core.phase() != BreakerPhase.CLOSED
    }

    /**
     * 请求闸门（带副作用，调用即可能消耗唯一的半开探测槽）。
     * ⚠️ 严禁在「非真正要发请求」的路径上调用；纯读可用性请用 [isUnavailable]。
     */
    fun tryAcquireProbe(now: Long): Boolean = core.tryAcquireProbe(now)

    /** 当前是否「暂不可达」（纯读、无副作用，供 UI 展示）。 */
    fun isUnavailable(): Boolean = core.isUnavailable()

    /** 是否已因地区封锁粘死（纯读、无副作用）。 */
    internal fun isRegionBlocked(): Boolean = regionBlocked

    /** 诊断用文案：CLOSED/OPEN/HALF_OPEN 三态映射。 */
    fun statusText(): String = when (core.phase()) {
        BreakerPhase.CLOSED -> "正常"
        BreakerPhase.OPEN -> "暂不可达(熔断中)"
        BreakerPhase.HALF_OPEN -> "暂不可达(探测中)"
    }

    /**
     * 记录一次网络级成功。
     * - HALF_OPEN（探测成功）→ 闭路，双计数清零，blockCount 不涨；
     * - OPEN / CLOSED → 只清连续失败总数，不解封、不碰地区封锁计数（沿用旧语义）。
     */
    fun onSuccess() {
        val closed = core.closeFromProbe()
        totalFailures.set(0)
        if (closed) {
            regionFailures.set(0)
            AppLogger.i("币安主机探测成功，熔断解除，恢复正常访问", TAG)
        }
    }

    /**
     * 记录一次网络级失败。
     *
     * @param type [FailureType.TRANSIENT] 偶发故障走标准三态；
     *   [FailureType.REGION_BLOCKED] 451/403 走独立小阈值，据此熔断即粘死。
     */
    fun onNetworkFailure(now: Long, type: FailureType = FailureType.TRANSIENT) {
        while (true) {
            if (core.reopenFromProbe(now)) {
                totalFailures.set(0)
                regionFailures.set(0)
                if (type == FailureType.REGION_BLOCKED) regionBlocked = true
                AppLogger.w(
                    "币安主机探测失败，重新熔断 ${COOLDOWN_MS / 1000} 秒" +
                        "（至 ${Instant.ofEpochMilli(core.blockedUntil())} 暂停访问）",
                    TAG
                )
                return
            }
            when (core.phase()) {
                BreakerPhase.OPEN -> {
                    // 冷却期：不顺延、不重复日志，只把计数压回阈值以下防越界
                    totalFailures.set(FAIL_THRESHOLD - 1)
                    regionFailures.set(REGION_BLOCKED_FAIL_THRESHOLD - 1)
                    if (type == FailureType.REGION_BLOCKED) regionBlocked = true
                    return
                }
                BreakerPhase.HALF_OPEN -> {
                    // 并发的探测迁移正在进行，重读相位再判定
                }
                BreakerPhase.CLOSED -> {
                    val total = totalFailures.incrementAndGet()
                    val region = if (type == FailureType.REGION_BLOCKED) {
                        regionFailures.incrementAndGet()
                    } else {
                        regionFailures.get()
                    }
                    val regionHit = type == FailureType.REGION_BLOCKED &&
                        region >= REGION_BLOCKED_FAIL_THRESHOLD
                    val transientHit = total >= FAIL_THRESHOLD
                    if (!regionHit && !transientHit) return

                    if (core.tryOpenIfClosed(now)) {
                        totalFailures.set(0)
                        regionFailures.set(0)
                        blockCount.incrementAndGet()
                        if (regionHit) regionBlocked = true
                        AppLogger.w(
                            "币安主机连续 $total 次网络级失败" +
                                "（其中地区封锁 $region 次），熔断 ${COOLDOWN_MS / 1000} 秒" +
                                "（至 ${Instant.ofEpochMilli(core.blockedUntil())} 暂停访问）",
                            TAG
                        )
                        return
                    }
                    // 并发下别的线程先熔断成功：重读相位，走 OPEN 的有界记账
                }
            }
        }
    }

    /** 测试专用复位（进程内 object，用例之间必须清状态）。 */
    internal fun resetForTesting() {
        core.reset()
        totalFailures.set(0)
        regionFailures.set(0)
        blockCount.set(0)
        regionBlocked = false
        publishPhase()
    }

    /** 测试专用读数：当前连续失败总数 */
    internal fun consecutiveFailuresForTesting(): Int = totalFailures.get()

    /** 测试专用读数：当前连续地区封锁计数 */
    internal fun consecutiveRegionFailuresForTesting(): Int = regionFailures.get()

    /** 测试专用读数：熔断截止时间戳（epoch ms） */
    internal fun blockedUntilForTesting(): Long = core.blockedUntil()

    /** 测试专用读数：累计熔断次数（半开探测失败的重开不计入） */
    internal fun blockCountForTesting(): Int = blockCount.get()

    /** 测试专用读数：当前相位，供三态迁移断言 */
    internal fun phaseForTesting(): Phase = when (core.phase()) {
        BreakerPhase.CLOSED -> Phase.CLOSED
        BreakerPhase.OPEN -> Phase.OPEN
        BreakerPhase.HALF_OPEN -> Phase.HALF_OPEN
    }

    /** 测试专用读数：是否处于粘性地区封锁 */
    internal fun regionBlockedForTesting(): Boolean = regionBlocked
}
