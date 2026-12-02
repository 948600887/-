package com.example.stockdiary.common

import java.util.concurrent.atomic.AtomicReference

/** 三态断路器的相位（与既有 [com.example.stockdiary.data.price.SourcePhase] / [com.example.stockdiary.network.Phase] 一一对应）。 */
internal enum class BreakerPhase { CLOSED, OPEN, HALF_OPEN }

/**
 * 泛型三态熔断**机制**：只统一相位迁移与 CAS 并发语义，不统一任何「粒度」。
 *
 * 阈值、计数口径（源级 / 主机级双计数 / 进程级）、冷却时长、探测超时、是否允许探测，
 * 全部由调用方（薄策略适配器）以参数或条件传入：
 * - [com.example.stockdiary.data.price.SourceCircuitBreaker]：源级，单计数 + 8 次阈值；
 * - [com.example.stockdiary.network.BinanceHostGate]：主机级，瞬断/地区封锁双计数、地区粘死；
 * - [com.example.stockdiary.network.FundAPI]：进程级一次性禁用（`allowProbe = false`）。
 *
 * 统一的是这四件事（此前三份实现各写一遍且语义漂移过）：
 * 1. `CLOSED -> OPEN` 由 `tryOpenIfClosed` 做 CAS，并发下只开一次；
 * 2. `OPEN` 冷却到期后**恰好一个**调用方转 `HALF_OPEN` 成为探测；
 * 3. 探测卡死（被取消未 resolve）超过 `probeTimeoutMs` 后自动重新武装；
 * 4. `HALF_OPEN` 成功闭路、失败立即重开冷却。
 *
 * @param cooldownMs OPEN 冷却时长
 * @param probeTimeoutMs HALF_OPEN 探测自愈截止
 * @param allowProbe 是否允许进入探测（进程级粘死 / 地区封锁粘死传 `{ false }`）
 * @param onPhaseChanged 相位真正变化后的回调（UI 镜像、日志用）
 */
internal class ThreeStateCircuitBreaker(
    private val cooldownMs: Long,
    private val probeTimeoutMs: Long,
    private val allowProbe: () -> Boolean = { true },
    private val onPhaseChanged: (BreakerPhase) -> Unit = {}
) {

    private data class Snapshot(
        val phase: BreakerPhase = BreakerPhase.CLOSED,
        val blockedUntil: Long = 0L,
        val probeUntil: Long = 0L
    )

    private val state = AtomicReference(Snapshot())

    /**
     * 请求闸门（带副作用）：这次是否放行，并可能在冷却到期时消耗唯一的半开探测名额。
     *
     * 与旧实现完全一致：CLOSED 放行；OPEN 冷却未到拒绝；OPEN 冷却已到 CAS 转 HALF_OPEN
     * 且只放行一个；HALF_OPEN 探测未卡死拒绝；HALF_OPEN 探测卡死则重新武装并放行。
     */
    fun tryAcquireProbe(now: Long): Boolean {
        if (!allowProbe()) return false
        while (true) {
            val s = state.get()
            when (s.phase) {
                BreakerPhase.CLOSED -> return true
                BreakerPhase.OPEN -> {
                    if (now < s.blockedUntil) return false
                    val probe = s.copy(phase = BreakerPhase.HALF_OPEN, probeUntil = now + probeTimeoutMs)
                    if (state.compareAndSet(s, probe)) {
                        onPhaseChanged(BreakerPhase.HALF_OPEN)
                        return true
                    }
                }
                BreakerPhase.HALF_OPEN -> {
                    if (now < s.probeUntil) return false
                    val rearmed = s.copy(probeUntil = now + probeTimeoutMs)
                    if (state.compareAndSet(s, rearmed)) return true
                }
            }
        }
    }

    /** 纯读：当前相位。 */
    fun phase(): BreakerPhase = state.get().phase

    /** 纯读：非 CLOSED 即「不可用」，不得驱动状态机。 */
    fun isUnavailable(): Boolean = state.get().phase != BreakerPhase.CLOSED

    /** 纯读：OPEN 冷却截止时间戳（epoch ms）。 */
    fun blockedUntil(): Long = state.get().blockedUntil

    /**
     * 探测成功 / 确定性应答：HALF_OPEN → CLOSED。
     *
     * @return true 表示本次真的完成了闭路迁移；非 HALF_OPEN 调用是纯 no-op。
     */
    fun closeFromProbe(): Boolean {
        while (true) {
            val s = state.get()
            if (s.phase != BreakerPhase.HALF_OPEN) return false
            if (state.compareAndSet(s, Snapshot())) {
                onPhaseChanged(BreakerPhase.CLOSED)
                return true
            }
        }
    }

    /**
     * 健康态下判定熔断：CLOSED → OPEN。
     *
     * @return true 表示本次真的完成了熔断迁移（并发下只有一个调用方会拿到 true）。
     */
    fun tryOpenIfClosed(now: Long): Boolean {
        while (true) {
            val s = state.get()
            if (s.phase != BreakerPhase.CLOSED) return false
            val opened = Snapshot(BreakerPhase.OPEN, now + cooldownMs, 0L)
            if (state.compareAndSet(s, opened)) {
                onPhaseChanged(BreakerPhase.OPEN)
                return true
            }
        }
    }

    /**
     * 探测失败：HALF_OPEN → OPEN，冷却从 `now` 重新起算。
     *
     * @return true 表示本次真的完成了「探测失败重开」；非 HALF_OPEN 调用是纯 no-op。
     */
    fun reopenFromProbe(now: Long): Boolean {
        while (true) {
            val s = state.get()
            if (s.phase != BreakerPhase.HALF_OPEN) return false
            val reopened = Snapshot(BreakerPhase.OPEN, now + cooldownMs, 0L)
            if (state.compareAndSet(s, reopened)) {
                onPhaseChanged(BreakerPhase.OPEN)
                return true
            }
        }
    }

    /** 复位到 CLOSED（测试 / 进程级重置用）。 */
    fun reset() {
        val old = state.getAndSet(Snapshot())
        if (old.phase != BreakerPhase.CLOSED) onPhaseChanged(BreakerPhase.CLOSED)
    }
}
