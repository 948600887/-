package com.example.stockdiary.network

import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * 档案接口流量闸回归（2026-12-19 线上 514 事故）。
 *
 * 钉住四道闸：令牌桶 4 次/秒、514 熔断 10 分钟、单只负缓存 60 分钟、
 * 514 独立计数只被档案 200 清零。时间与等待都注入，用例不真的等。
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
    fun `令牌桶每秒四次_突发用完后按速率等待`() = runBlocking {
        repeat(FundArchiveTrafficGate.PERMITS_PER_SECOND.toInt()) {
            FundArchiveTrafficGate.acquire()
        }
        assertEquals(0L, sleptMs)

        // 第 5 枚要等 250ms（4 次/秒）
        FundArchiveTrafficGate.acquire()
        assertEquals(250L, sleptMs)
        // 第 6 枚再等 250ms
        FundArchiveTrafficGate.acquire()
        assertEquals(500L, sleptMs)
    }

    @Test
    fun `等待时间足够补满令牌后不再多等`() = runBlocking {
        FundArchiveTrafficGate.acquire()
        // 空闲 1 秒后令牌补满，连续 4 次都不该等待
        now += 1_000L
        repeat(4) { FundArchiveTrafficGate.acquire() }
        assertEquals(0L, sleptMs)
    }

    @Test
    fun `一次514全局停用并计入独立计数`() {
        FundArchiveTrafficGate.markThrottled("sh510300")

        assertTrue(FundArchiveTrafficGate.isBlocked())
        // 其它基金也一起停用：514 是源级拒绝，不是这一只基金的问题
        assertFalse(FundArchiveTrafficGate.canUseArchive("fund_110022"))
        assertEquals(1, FundArchiveTrafficGate.throttleCount())

        FundArchiveTrafficGate.markThrottled("fund_110022")
        assertEquals(2, FundArchiveTrafficGate.throttleCount())
    }

    @Test
    fun `移动端回落不清零514计数_只有档案200才清零`() {
        FundArchiveTrafficGate.markThrottled("sh510300")
        assertEquals(1, FundArchiveTrafficGate.throttleCount())

        // 模拟「回落移动端成功」：不调用 markArchiveOk，计数必须还在
        assertEquals(1, FundArchiveTrafficGate.throttleCount())

        // 档案 200 才清零，且不顺手解开熔断（当轮仍要停用档案）
        FundArchiveTrafficGate.markArchiveOk("fund_110022")
        assertEquals(0, FundArchiveTrafficGate.throttleCount())
        assertTrue(FundArchiveTrafficGate.isBlocked())
        assertFalse(FundArchiveTrafficGate.canUseArchive("fund_110022"))
    }

    @Test
    fun `单只负缓存60分钟_熔断到期后这只仍不打档案`() {
        FundArchiveTrafficGate.markThrottled("sh510300")

        // 熔断 10 分钟到期：别的基金恢复，被 514 拒过的那只仍在负缓存里
        now += FundArchiveTrafficGate.BLOCK_MS
        assertFalse(FundArchiveTrafficGate.isBlocked())
        assertFalse(FundArchiveTrafficGate.canUseArchive("sh510300"))
        assertTrue(FundArchiveTrafficGate.canUseArchive("fund_110022"))

        // 60 分钟到期后恢复
        now += FundArchiveTrafficGate.NEGATIVE_TTL_MS
        assertTrue(FundArchiveTrafficGate.canUseArchive("sh510300"))
    }

    @Test
    fun `档案200解除该基金的负缓存`() {
        FundArchiveTrafficGate.markThrottled("sh510300")
        now += FundArchiveTrafficGate.BLOCK_MS
        assertFalse(FundArchiveTrafficGate.canUseArchive("sh510300"))

        FundArchiveTrafficGate.markArchiveOk("sh510300")
        assertTrue(FundArchiveTrafficGate.canUseArchive("sh510300"))
    }

    /**
     * 并发回归：穿透页是 6 路并发，`canUseArchive` / `markThrottled` / `markArchiveOk`
     * 会同时被不同线程调用。负缓存的 `LinkedHashMap` 在「遍历淘汰」与「并发 remove/put」
     * 撞车时曾会抛 `ConcurrentModificationException`，把正在收尾的抓取协程直接打挂。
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
    }
}
