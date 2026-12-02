package com.example.stockdiary.data.price

import com.example.stockdiary.common.BreakerPhase
import com.example.stockdiary.common.SyncLimits
import com.example.stockdiary.common.ThreeStateCircuitBreaker
import com.example.stockdiary.utils.AppLogger
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger

/**
 * 数据源相位（标准三态断路器）——对外枚举保持原样，内部迁移委托
 * [ThreeStateCircuitBreaker]，本类只做**源级粒度**的策略适配。
 */
internal enum class SourcePhase { CLOSED, OPEN, HALF_OPEN }

/**
 * 单个数据源（新浪 / 腾讯 / 妙想）的三态断路器（源级粒度）。
 *
 * 相位迁移机制由 [ThreeStateCircuitBreaker] 统一提供；本类只保留源级特有的
 * 「连续源级失败计数 + 阈值 8」策略：
 * - 只有**源级**失败才喂 [onFailure]；符号级确定性失败与停牌由调用方分流，不计失败；
 * - 达到 [FAIL_THRESHOLD] 才熔禁，避免单波并发抖动误熔整源；
 * - HALF_OPEN 探测成功 / 拿到确定性应答即闭路；探测失败立即重开冷却。
 *
 * 阈值 3→5→8 的演进理由见 [FAIL_THRESHOLD] 的 KDoc（8 > 同步并发度 6）。
 */
internal class SourceCircuitBreaker {

    private val failures = AtomicInteger(0)

    private val core = ThreeStateCircuitBreaker(
        cooldownMs = COOLDOWN_MS,
        probeTimeoutMs = PROBE_TIMEOUT_MS
    )

    /**
     * 请求闸门（带副作用，调用即可能消耗唯一的半开探测槽）。
     * ⚠️ 判断「是否暂不可用」只应走纯读的 [isUnavailable]。
     */
    fun tryAcquireProbe(now: Long): Boolean = core.tryAcquireProbe(now)

    /** 当前是否「不可用」（纯读、无副作用，供状态展示）。非 CLOSED 即 true。 */
    fun isUnavailable(): Boolean = core.isUnavailable()

    /**
     * 记录一次**源级**成功（拿到有效价格）。
     * - HALF_OPEN（探测成功）→ 闭路，计数全清；
     * - 其它相位 → 仅把连续失败计数清零（沿用旧语义：成功即复位）。
     */
    fun onSuccess() {
        val closed = core.closeFromProbe()
        failures.set(0)
        if (closed) {
            AppLogger.i("数据源探测成功，熔断解除，恢复正常访问", "SourceBreaker")
        }
    }

    /**
     * 记录一次**确定性应答**：源正常作答，只是这个标的本身没有可用结果。
     *
     * 与 [onSuccess] 的区别：**不碰 CLOSED 下的连续失败计数**。唯一的副作用是
     * 释放半开探测槽——探测已拿到明确答案，说明源是活的，立即闭路。
     */
    fun onDeterministicAnswer() {
        if (core.closeFromProbe()) {
            failures.set(0)
            AppLogger.i("数据源探测获得确定性应答（标的级跳过），熔断解除", "SourceBreaker")
        }
    }

    /**
     * 记录一次**源级**失败（超时 / 连接失败 / 空返回 / 格式坏 / 无效价格）。
     *
     * - HALF_OPEN（探测失败）→ 立即重开冷却（不等计数到阈值）；
     * - OPEN（冷却期内迟来失败）→ 不顺延截止时间，把计数压回阈值以下防越界；
     * - CLOSED → 累计，达到 [FAIL_THRESHOLD] 时只熔禁一次、日志只打一条。
     */
    fun onFailure(now: Long) {
        while (true) {
            if (core.reopenFromProbe(now)) {
                failures.set(0)
                AppLogger.w(
                    "数据源探测失败，重新禁用 ${COOLDOWN_MS / 1000} 秒" +
                        "（至 ${Instant.ofEpochMilli(core.blockedUntil())}）",
                    "SourceBreaker"
                )
                return
            }
            when (core.phase()) {
                BreakerPhase.OPEN -> {
                    failures.set(FAIL_THRESHOLD - 1)
                    return
                }
                BreakerPhase.HALF_OPEN -> {
                    // 并发的探测迁移正在进行，重读相位再判定
                }
                BreakerPhase.CLOSED -> {
                    val count = failures.incrementAndGet()
                    if (count < FAIL_THRESHOLD) return
                    if (core.tryOpenIfClosed(now)) {
                        failures.set(0)
                        AppLogger.w(
                            "数据源连续 $count 次源级失败，临时禁用 ${COOLDOWN_MS / 1000} 秒" +
                                "（至 ${Instant.ofEpochMilli(core.blockedUntil())}）",
                            "SourceBreaker"
                        )
                        return
                    }
                    // 并发下别的线程先熔断成功：重读相位，走 OPEN 的有界记账
                }
            }
        }
    }

    /** 测试专用复位 */
    fun resetForTesting() {
        core.reset()
        failures.set(0)
    }

    /** 测试专用读数：当前连续源级失败计数 */
    fun failuresForTesting(): Int = failures.get()

    /** 测试专用读数：当前相位 */
    fun phaseForTesting(): SourcePhase = when (core.phase()) {
        BreakerPhase.CLOSED -> SourcePhase.CLOSED
        BreakerPhase.OPEN -> SourcePhase.OPEN
        BreakerPhase.HALF_OPEN -> SourcePhase.HALF_OPEN
    }

    /** 测试专用读数：禁用截止时间戳（epoch ms） */
    fun blockedUntilForTesting(): Long = core.blockedUntil()

    companion object {
        /**
         * 触发禁用的连续**源级**失败次数。
         *
         * 现 [com.example.stockdiary.data.sync.AssetSyncManager.MAX_CONCURRENT_SYNC] = 6，
         * 阈值必须严格大于并发度（取 8），否则单波 6 个同源标的超时即可误禁该源。
         */
        const val FAIL_THRESHOLD = SyncLimits.FAIL_THRESHOLD

        /** 禁用冷却时长（毫秒）。取 5 分钟，配合半开探测把恢复成本降到 1 个探测请求。 */
        const val COOLDOWN_MS = 5 * 60 * 1000L

        /** 半开探测自愈截止（毫秒）。与 BinanceHostGate 同值：防止相位永久卡 HALF_OPEN。 */
        const val PROBE_TIMEOUT_MS = 30_000L
    }
}
