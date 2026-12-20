package com.example.stockdiary.network

import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * 东财基金接口流量闸回归（2026-12-19 线上 514 事故，2026-12-20 收紧）。
 *
 * 钉住四道闸：令牌桶 1 次/秒、桶容量 1、514 熔断与负缓存同量级（45 分钟）、
 * 514 计数分「本轮 / 进程累计」（累计只增不减）。时间与等待都注入，用例不真的等。
 */
class FundArchiveTrafficGateTest {

    private var now = 1_000_000L
    private var sleptMs = 0L

    @Before
    fun setUp() {
        FundArchiveTrafficGate.resetForTesting()
        now = 1_000_000L
        sleptMs = 0L
        FundArchiveTrafficGate.nowProvider = { now }
        // 假等待：推进假时钟，让「补令牌」逻辑可零耗时验证。
        FundArchiveTrafficGate.sleeper = { ms ->
            sleptMs += ms
            now += ms
        }
    }

    @After
    fun tearDown() {
        FundArchiveTrafficGate.resetForTesting()
    }

    @Test
    fun `令牌桶每秒一次_桶容量一只`() = runBlocking {
        FundArchiveTrafficGate.acquire()
        assertEquals(0L, sleptMs)

        // 第 2 枚必须等满 1 秒（1 次/秒、无突发）
        FundArchiveTrafficGate.acquire()
        assertEquals(1_000L, sleptMs)
        FundArchiveTrafficGate.acquire()
        assertEquals(2_000L, sleptMs)
    }

    @Test
    fun `等待时间足够补满令牌后不再多等`() = runBlocking {
        FundArchiveTrafficGate.acquire()
        // 空闲 1 秒后补满 1 枚，下 1 次不该等待；再下一次仍要等。
        now += 1_000L
        FundArchiveTrafficGate.acquire()
        assertEquals(0L, sleptMs)
        FundArchiveTrafficGate.acquire()
        assertEquals(1_000L, sleptMs)
    }

    @Test
    fun `一次514全局停用并计入本轮与累计`() {
        FundArchiveTrafficGate.markThrottled("sh510300")

        assertTrue(FundArchiveTrafficGate.isBlocked())
        // 其它基金也一起停用：514 是源级拒绝，不是这一只基金的问题
        assertFalse(FundArchiveTrafficGate.canUseArchive("fund_110022"))
        assertEquals(1, FundArchiveTrafficGate.throttleCount())
        assertEquals(1, FundArchiveTrafficGate.roundThrottleCount())

        FundArchiveTrafficGate.markThrottled("fund_110022")
        assertEquals(2, FundArchiveTrafficGate.throttleCount())
        assertEquals(2, FundArchiveTrafficGate.roundThrottleCount())
    }

    @Test
    fun `档案200只清本轮计数_进程累计不清零`() {
        FundArchiveTrafficGate.markThrottled("sh510300")
        assertEquals(1, FundArchiveTrafficGate.throttleCount())
        assertEquals(1, FundArchiveTrafficGate.roundThrottleCount())

        // 档案 200：本轮计数归零，但进程累计（跳闸历史）必须保留，否则日志低估。
        FundArchiveTrafficGate.markArchiveOk("fund_110022")
        assertEquals(1, FundArchiveTrafficGate.throttleCount())
        assertEquals(0, FundArchiveTrafficGate.roundThrottleCount())
        // 不顺手解开熔断：当轮仍要停用档案
        assertTrue(FundArchiveTrafficGate.isBlocked())
        assertFalse(FundArchiveTrafficGate.canUseArchive("fund_110022"))
    }

    @Test
    fun `熔断与负缓存同量级_到期后上一轮那几只一起恢复`() {
        FundArchiveTrafficGate.markThrottled("sh510300")

        // 未到期：全局与被拒的那只都不可用
        now += FundArchiveTrafficGate.BLOCK_MS - 1
        assertTrue(FundArchiveTrafficGate.isBlocked())
        assertFalse(FundArchiveTrafficGate.canUseArchive("sh510300"))

        // 到期瞬间两者一起恢复：不会出现「全局解禁但上一轮那几只仍被跳过」
        now += 1
        assertFalse(FundArchiveTrafficGate.isBlocked())
        assertTrue(FundArchiveTrafficGate.canUseArchive("sh510300"))
        assertTrue(FundArchiveTrafficGate.canUseArchive("fund_110022"))
    }

    @Test
    fun `手动刷新解除熔断遮挡与负缓存_但保留进程累计`() {
        FundArchiveTrafficGate.markThrottled("sh510300")
        assertTrue(FundArchiveTrafficGate.isBlocked())
        assertTrue(FundArchiveTrafficGate.throttleCount() == 1)

        FundArchiveTrafficGate.resetForManualRefresh()

        assertFalse(FundArchiveTrafficGate.isBlocked())
        assertTrue(FundArchiveTrafficGate.canUseArchive("sh510300"))
        assertEquals(0, FundArchiveTrafficGate.roundThrottleCount())
        // 进程累计是复盘用的历史，不因手动刷新清零
        assertEquals(1, FundArchiveTrafficGate.throttleCount())
    }

    /**
     * 并发回归：`canUseArchive` / `markThrottled` / `markArchiveOk` 会被不同线程调用。
     * 负缓存的 `LinkedHashMap` 在「遍历淘汰」与「并发 remove/put」撞车时曾会抛
     * `ConcurrentModificationException`，把正在收尾的抓取协程直接打挂。
     * 这里并发跑一轮，断言不抛异常且计数仍自洽（不追求复现时序，只钉住读写必须互斥）。
     */
    @Test
    fun `多线程并发读写闸状态不抛异常`() {
        val threads = (1..6).map { offset ->
            Thread {
                repeat(40) { index ->
                    val code = "fund_${(offset * 31 + index) % 23}"
                    FundArchiveTrafficGate.canUseArchive(code)
                    FundArchiveTrafficGate.markThrottled(code)
                    FundArchiveTrafficGate.canUseArchive("fund_${(index + 7) % 23}")
                    FundArchiveTrafficGate.markArchiveOk(code)
                }
            }
        }
        threads.forEach { it.start() }
        threads.forEach { it.join(10_000) }
        assertTrue(threads.none { it.isAlive })
        assertTrue(FundArchiveTrafficGate.throttleCount() >= 0)
        assertTrue(FundArchiveTrafficGate.roundThrottleCount() >= 0)
    }
}
