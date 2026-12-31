package com.example.stockdiary.network

import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 按 host 共享限速的契约测试（2026-12-30）。
 *
 * 钉住四件事：
 * 1. **同域共享**：同一 host 上不同链路（档案 / 分红 / 净值 / 价格……）共用一只令牌桶；
 * 2. **跨域隔离**：一个 host 的令牌耗尽或熔断，不影响另一个 host 的令牌与可用性；
 * 3. **熔断对同域所有调用方生效**：任一调用方撞 514/429，同 host 的其它资源键一起被挡；
 * 4. **优先级与可取消**：交互型请求优先拿令牌，后台批量让行；取消等待不泄漏等待者计数。
 */
class HostTrafficGateContractTest {

    private var now = 1_000_000L
    private var sleptMs = 0L

    @Before
    fun setUp() {
        HostTrafficGate.resetForTesting()
        now = 1_000_000L
        sleptMs = 0L
        HostTrafficGate.nowProvider = { now }
        HostTrafficGate.sleeper = { ms ->
            sleptMs += ms
            now += ms
        }
    }

    @After
    fun tearDown() {
        HostTrafficGate.resetForTesting()
    }

    @Test
    fun `同域共享_档案门面与分红净值等调用方共用同一只令牌桶`() = runBlocking {
        // 档案门面取走唯一一枚令牌（1 次/秒、桶容量 1）
        FundArchiveTrafficGate.acquire()
        assertEquals(0L, sleptMs)

        // 同 host 的其它调用方（例如净值/分红）必须等同一只桶补令牌，而不是另开预算
        HostTrafficGate.acquire(HostTrafficGate.HOST_FUND_F10, TrafficPriority.BACKGROUND)
        assertEquals(1_000L, sleptMs)
        HostTrafficGate.acquire(HostTrafficGate.HOST_FUND_F10, TrafficPriority.BACKGROUND)
        assertEquals(2_000L, sleptMs)
    }

    @Test
    fun `跨域隔离_一个host耗尽令牌不影响另一个host`() = runBlocking {
        HostTrafficGate.acquire(HostTrafficGate.HOST_FUND_F10)
        HostTrafficGate.acquire(HostTrafficGate.HOST_FUND_F10)
        assertEquals("同 host 第二次才等待", 1_000L, sleptMs)

        // 另一个 host 有独立令牌桶，立即放行、不增加等待
        HostTrafficGate.acquire(HostTrafficGate.HOST_SINA_HQ, TrafficPriority.BACKGROUND)
        HostTrafficGate.acquire(HostTrafficGate.HOST_TENCENT, TrafficPriority.BACKGROUND)
        assertEquals("跨域不得被前一个 host 的等待拖住", 1_000L, sleptMs)
    }

    @Test
    fun `熔断对同域所有调用方生效_跨域不受牵连`() {
        // 档案链路撞 514
        FundArchiveTrafficGate.markThrottled("sh510300")

        assertTrue(HostTrafficGate.isBlocked(HostTrafficGate.HOST_FUND_F10))
        assertTrue(FundArchiveTrafficGate.isBlocked())
        // 同 host 的其它资源键（如 fhsp 分红、jbgk）一起被挡
        assertFalse(HostTrafficGate.canUse(HostTrafficGate.HOST_FUND_F10, "fhsp:110011"))
        assertFalse(HostTrafficGate.canUse(HostTrafficGate.HOST_FUND_F10, "jbgk:510300"))
        assertFalse(FundArchiveTrafficGate.canUseArchive("fund_110022"))

        // 不同 host 完全不受影响
        assertFalse(HostTrafficGate.isBlocked(HostTrafficGate.HOST_FUND_MOBILE))
        assertTrue(HostTrafficGate.canUse(HostTrafficGate.HOST_FUND_MOBILE, "mobile:510300"))
        assertTrue(HostTrafficGate.canUse(HostTrafficGate.HOST_SINA_HQ, "sina-batch:sh600519"))

        // 同 host 另一个调用方再撞一次，计数是同一套（本轮 / 进程累计都 +1）
        HostTrafficGate.markThrottled(
            HostTrafficGate.HOST_FUND_F10,
            "fhsp:110011",
            HostTrafficGate.TOO_MANY_REQUESTS_HTTP_CODE
        )
        assertEquals(2, FundArchiveTrafficGate.throttleCount())
        assertEquals(2, FundArchiveTrafficGate.roundThrottleCount())
        assertEquals(2, HostTrafficGate.throttleCount(HostTrafficGate.HOST_FUND_F10))
    }

    @Test
    fun `负缓存按资源键记录_熔断与负缓存同量级同起点`() {
        HostTrafficGate.markThrottled(HostTrafficGate.HOST_FUND_F10, "sh510300")

        now += FundArchiveTrafficGate.BLOCK_MS - 1
        // 熔断未到期：所有资源都不可用
        assertFalse(HostTrafficGate.canUse(HostTrafficGate.HOST_FUND_F10, "sh510300"))
        assertFalse(HostTrafficGate.canUse(HostTrafficGate.HOST_FUND_F10, "fund_110022"))

        now += 1
        // 同时到期：被拒的那只与其它基金一起恢复
        assertFalse(HostTrafficGate.isBlocked(HostTrafficGate.HOST_FUND_F10))
        assertTrue(HostTrafficGate.canUse(HostTrafficGate.HOST_FUND_F10, "sh510300"))
        assertTrue(HostTrafficGate.canUse(HostTrafficGate.HOST_FUND_F10, "fund_110022"))
    }

    @Test
    fun `手动刷新解除熔断与负缓存_进程累计保留`() {
        HostTrafficGate.markThrottled(HostTrafficGate.HOST_FUND_F10, "sh510300")
        HostTrafficGate.markThrottled(HostTrafficGate.HOST_FUND_F10, "fund_110022")
        assertEquals(2, HostTrafficGate.throttleCount(HostTrafficGate.HOST_FUND_F10))

        HostTrafficGate.resetForManualRefresh(HostTrafficGate.HOST_FUND_F10)

        assertFalse(HostTrafficGate.isBlocked(HostTrafficGate.HOST_FUND_F10))
        assertTrue(HostTrafficGate.canUse(HostTrafficGate.HOST_FUND_F10, "sh510300"))
        assertEquals(0, HostTrafficGate.roundThrottleCount(HostTrafficGate.HOST_FUND_F10))
        assertEquals(2, HostTrafficGate.throttleCount(HostTrafficGate.HOST_FUND_F10))
    }

    @Test
    fun `优先级_交互型请求优先于后台批量`() = runBlocking {
        // 真实时间推进 + 假时钟：让两个等待者有机会同时挂在同一只桶上
        HostTrafficGate.sleeper = { ms ->
            sleptMs += ms
            now += ms
            delay(20)
        }
        // 先耗尽唯一一枚令牌
        HostTrafficGate.acquire(HostTrafficGate.HOST_FUND_F10, TrafficPriority.INTERACTIVE)

        val order = CopyOnWriteArrayList<String>()
        val interactive = launch {
            HostTrafficGate.acquire(HostTrafficGate.HOST_FUND_F10, TrafficPriority.INTERACTIVE)
            order.add("interactive")
        }
        // 等交互请求先登记为等待者
        delay(5)
        val background = launch {
            HostTrafficGate.acquire(HostTrafficGate.HOST_FUND_F10, TrafficPriority.BACKGROUND)
            order.add("background")
        }

        withTimeout(5_000) {
            interactive.join()
            background.join()
        }
        assertEquals("交互型必须先拿到令牌", listOf("interactive", "background"), order)
    }

    @Test
    fun `取消等待会注销等待者_不饿死后台请求`() = runBlocking {
        // 让等待真实挂起以便取消
        HostTrafficGate.sleeper = { ms ->
            now += ms
            delay(ms)
        }
        HostTrafficGate.acquire(HostTrafficGate.HOST_FUND_F10, TrafficPriority.INTERACTIVE)
        val waiter = launch {
            HostTrafficGate.acquire(HostTrafficGate.HOST_FUND_F10, TrafficPriority.INTERACTIVE)
        }
        delay(50)
        waiter.cancelAndJoin()
        assertTrue(waiter.isCancelled)

        // 取消后交互等待者计数必须归零；令牌补足后后台请求应能立刻拿到
        HostTrafficGate.sleeper = { ms ->
            now += ms
            yield()
        }
        now += 1_000L
        withTimeout(1_000) {
            HostTrafficGate.acquire(HostTrafficGate.HOST_FUND_F10, TrafficPriority.BACKGROUND)
        }
    }

    @Test
    fun `档案514后同域分红链路直接短路_不再另算一份预算`() = runBlocking {
        FundArchiveTrafficGate.markThrottled("sh510300")

        // 不注入客户端：若它真的去发网络请求，测试会因无网络环境失败；
        // 这里断言的是同域熔断让 fhsp 在入口就短路。
        val result = FundDividendApiService().getFundDividendHistory("110011")

        assertTrue("同域熔断期间分红链路必须直接失败", result.isFailure)
    }

    @Test
    fun `档案门面常量口径未被推翻`() {
        assertEquals(1.0, FundArchiveTrafficGate.PERMITS_PER_SECOND, 1e-9)
        assertEquals(45 * 60 * 1000L, FundArchiveTrafficGate.BLOCK_MS)
        assertEquals(FundArchiveTrafficGate.BLOCK_MS, FundArchiveTrafficGate.NEGATIVE_TTL_MS)
        assertEquals(514, FundArchiveTrafficGate.THROTTLE_HTTP_CODE)
    }

    @Test
    fun `熔断中acquire直接抛ThrottledException且不等待`() = runBlocking {
        HostTrafficGate.markThrottled(HostTrafficGate.HOST_SINA_HQ, "sina:batch", 514)

        var thrown: HostTrafficGate.ThrottledException? = null
        try {
            HostTrafficGate.acquire(HostTrafficGate.HOST_SINA_HQ, TrafficPriority.BACKGROUND)
        } catch (e: HostTrafficGate.ThrottledException) {
            thrown = e
        }
        assertTrue("熔断期内必须短路而不是等到有令牌后照发", thrown != null)
        assertEquals("熔断短路不应进入令牌等待", 0L, sleptMs)
    }

    @Test
    fun `排队等令牌期间同域被熔断_醒来后抛异常不再发请求`() = runBlocking {
        // 先用掉唯一令牌（1 次/秒、桶容量 1）
        HostTrafficGate.acquire(HostTrafficGate.HOST_FUND_F10, TrafficPriority.BACKGROUND)

        // 第二个请求进入等待；等待期间同域另一个请求撞上 514 开启熔断
        HostTrafficGate.sleeper = { ms ->
            sleptMs += ms
            now += ms
            HostTrafficGate.markThrottled(HostTrafficGate.HOST_FUND_F10, "other-fund", 514)
        }

        var thrown: HostTrafficGate.ThrottledException? = null
        try {
            HostTrafficGate.acquire(HostTrafficGate.HOST_FUND_F10, TrafficPriority.BACKGROUND)
        } catch (e: HostTrafficGate.ThrottledException) {
            thrown = e
        }
        assertTrue("等令牌醒来后必须复查熔断并抛异常，不得继续发请求", thrown != null)
        assertEquals("只等待了一次补令牌周期", 1_000L, sleptMs)
    }

    @Test
    fun `熔断窗口内重复markThrottled不延长原截止时间`() {
        HostTrafficGate.markThrottled(HostTrafficGate.HOST_SINA_HQ, "a", 514)
        val first = HostTrafficGate.blockedUntil(HostTrafficGate.HOST_SINA_HQ)
        now += 5_000L
        HostTrafficGate.markThrottled(HostTrafficGate.HOST_SINA_HQ, "b", 514)
        assertEquals(
            "排队晚到的重复 514 不能反复续期熔断窗口",
            first,
            HostTrafficGate.blockedUntil(HostTrafficGate.HOST_SINA_HQ)
        )
    }
}
