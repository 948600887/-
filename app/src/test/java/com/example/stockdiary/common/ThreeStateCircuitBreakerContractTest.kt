package com.example.stockdiary.common

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [ThreeStateCircuitBreaker] 的**表驱动**相位迁移契约。
 *
 * 三份旧实现（源级 / 主机级 / 进程级）曾各写一套状态机，语义漂移过多次。
 * 这份测试把「机制」钉死；阈值、计数、冷却、是否允许探测等粒度差异由各适配器
 * 自己的测试覆盖，不在这里重复。
 */
class ThreeStateCircuitBreakerContractTest {

    private val base = 1_700_000_000_000L
    private val cooldown = 5 * 60 * 1000L
    private val probeTimeout = 30_000L

    private data class Step(
        val from: BreakerPhase,
        val action: String,
        val nowOffset: Long,
        val expectResult: Boolean,
        val expectPhase: BreakerPhase
    )

    private fun newCore(allowProbe: () -> Boolean = { true }) = ThreeStateCircuitBreaker(
        cooldownMs = cooldown,
        probeTimeoutMs = probeTimeout,
        allowProbe = allowProbe
    )

    private fun coreAt(phase: BreakerPhase, allowProbe: () -> Boolean = { true }): ThreeStateCircuitBreaker =
        newCore(allowProbe).also { core ->
            when (phase) {
                BreakerPhase.CLOSED -> Unit
                BreakerPhase.OPEN -> core.tryOpenIfClosed(base)
                BreakerPhase.HALF_OPEN -> {
                    core.tryOpenIfClosed(base)
                    check(core.tryAcquireProbe(base + cooldown))
                }
            }
        }

    /**
     * 表驱动：给定起始相位 + 动作 + 时间点，断言动作返回值与动作后的相位。
     *
     * 动作语义：
     * - `probe`：调用 `tryAcquireProbe(now)`；
     * - `close`：调用 `closeFromProbe()`；
     * - `reopen`：调用 `reopenFromProbe(now)`。
     */
    @Test
    fun `相位迁移表`() {
        val cases = listOf(
            // CLOSED：全放行
            Step(BreakerPhase.CLOSED, "probe", 0, true, BreakerPhase.CLOSED),
            // OPEN：冷却未到拒绝；冷却恰好到只放一个探测
            Step(BreakerPhase.OPEN, "probe", 0, false, BreakerPhase.OPEN),
            Step(BreakerPhase.OPEN, "probe", cooldown - 1, false, BreakerPhase.OPEN),
            Step(BreakerPhase.OPEN, "probe", cooldown, true, BreakerPhase.HALF_OPEN),
            // HALF_OPEN：探测窗口内拒绝；超时后重新武装
            Step(BreakerPhase.HALF_OPEN, "probe", cooldown, false, BreakerPhase.HALF_OPEN),
            Step(BreakerPhase.HALF_OPEN, "probe", cooldown + probeTimeout - 1, false, BreakerPhase.HALF_OPEN),
            Step(BreakerPhase.HALF_OPEN, "probe", cooldown + probeTimeout, true, BreakerPhase.HALF_OPEN),
            // HALF_OPEN：成功闭路 / 失败重开
            Step(BreakerPhase.HALF_OPEN, "close", 0, true, BreakerPhase.CLOSED),
            Step(BreakerPhase.HALF_OPEN, "reopen", cooldown + 1_000, true, BreakerPhase.OPEN),
            // 非 HALF_OPEN 下的 close / reopen 是纯 no-op
            Step(BreakerPhase.CLOSED, "close", 0, false, BreakerPhase.CLOSED),
            Step(BreakerPhase.OPEN, "close", 0, false, BreakerPhase.OPEN),
            Step(BreakerPhase.CLOSED, "reopen", 0, false, BreakerPhase.CLOSED),
            Step(BreakerPhase.OPEN, "reopen", 0, false, BreakerPhase.OPEN)
        )

        cases.forEach { case ->
            val core = coreAt(case.from)
            val now = base + case.nowOffset
            val result = when (case.action) {
                "probe" -> core.tryAcquireProbe(now)
                "close" -> core.closeFromProbe()
                "reopen" -> core.reopenFromProbe(now)
                else -> error("未知动作 ${case.action}")
            }
            val label = "${case.from} + ${case.action}@+${case.nowOffset}"
            assertEquals("$label 返回值", case.expectResult, result)
            assertEquals("$label 动作后相位", case.expectPhase, core.phase())
        }
    }

    @Test
    fun `探测失败重开冷却_冷却截止按失败时刻重新起算`() {
        val core = coreAt(BreakerPhase.HALF_OPEN)
        val failAt = base + cooldown + 1_000
        assertTrue(core.reopenFromProbe(failAt))
        assertEquals(failAt + cooldown, core.blockedUntil())
        assertFalse(core.tryAcquireProbe(failAt))
        assertTrue(core.tryAcquireProbe(failAt + cooldown))
    }

    @Test
    fun `allowProbe=false 时冷却到期也永久拒绝探测`() {
        val core = coreAt(BreakerPhase.OPEN, allowProbe = { false })
        assertFalse(core.tryAcquireProbe(base + cooldown))
        assertFalse(core.tryAcquireProbe(base + cooldown * 100))
        assertEquals(BreakerPhase.OPEN, core.phase())
        assertTrue(core.isUnavailable())
    }

    @Test
    fun `相位变化回调只在真正迁移时触发`() {
        val changes = mutableListOf<BreakerPhase>()
        val core = ThreeStateCircuitBreaker(
            cooldownMs = cooldown,
            probeTimeoutMs = probeTimeout,
            onPhaseChanged = { changes += it }
        )
        // CLOSED 放行不触发
        assertTrue(core.tryAcquireProbe(base))
        assertTrue(changes.isEmpty())

        assertTrue(core.tryOpenIfClosed(base))
        assertEquals(listOf(BreakerPhase.OPEN), changes)

        assertTrue(core.tryAcquireProbe(base + cooldown))
        assertEquals(listOf(BreakerPhase.OPEN, BreakerPhase.HALF_OPEN), changes)

        assertTrue(core.closeFromProbe())
        assertEquals(listOf(BreakerPhase.OPEN, BreakerPhase.HALF_OPEN, BreakerPhase.CLOSED), changes)
    }

    @Test
    fun `并发 tryOpenIfClosed 只有一个成功`() {
        val core = newCore()
        val threads = 16
        val startGate = CountDownLatch(1)
        val doneGate = CountDownLatch(threads)
        val opened = AtomicInteger(0)
        val pool = Executors.newFixedThreadPool(threads)
        try {
            repeat(threads) {
                pool.execute {
                    startGate.await()
                    try {
                        if (core.tryOpenIfClosed(base)) opened.incrementAndGet()
                    } finally {
                        doneGate.countDown()
                    }
                }
            }
            startGate.countDown()
            assertTrue(doneGate.await(10, TimeUnit.SECONDS))
        } finally {
            pool.shutdown()
        }
        assertEquals(1, opened.get())
        assertEquals(BreakerPhase.OPEN, core.phase())
        assertEquals(base + cooldown, core.blockedUntil())
    }

    @Test
    fun `冷却结束后并发探测只有一个名额`() {
        val core = coreAt(BreakerPhase.OPEN)
        val threads = 16
        val startGate = CountDownLatch(1)
        val doneGate = CountDownLatch(threads)
        val probes = AtomicInteger(0)
        val pool = Executors.newFixedThreadPool(threads)
        try {
            repeat(threads) {
                pool.execute {
                    startGate.await()
                    try {
                        if (core.tryAcquireProbe(base + cooldown)) probes.incrementAndGet()
                    } finally {
                        doneGate.countDown()
                    }
                }
            }
            startGate.countDown()
            assertTrue(doneGate.await(10, TimeUnit.SECONDS))
        } finally {
            pool.shutdown()
        }
        assertEquals(1, probes.get())
        assertEquals(BreakerPhase.HALF_OPEN, core.phase())
    }
}
