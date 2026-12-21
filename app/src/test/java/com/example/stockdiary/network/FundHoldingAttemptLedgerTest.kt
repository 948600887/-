package com.example.stockdiary.network

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * 轮转游标的落盘层：进程重启后仍能接着「最久没尝试」的补（2026-12-21）。
 *
 * 真机证据：12-21 共 140 次抓取只覆盖 110 只唯一标的，19:28 那轮 15 只与 11:01 那轮
 * 15/15 完全重合——游标只活在进程里，重启就从头开始。这里钉住四件事：
 * 记录可跨实例读回、坏文件降级为空表、超上限淘汰最旧、「清空缓存」整表消失。
 */
class FundHoldingAttemptLedgerTest {

    private val root: File = Files.createTempDirectory("attempt-ledger").toFile()

    @After
    fun tearDown() {
        root.deleteRecursively()
    }

    @Test
    fun `记录可被新实例读回_等价于进程重启`() {
        val first = FundHoldingAttemptLedger(root)
        first.record("fund_110022", 1_700_000_000_000L)
        first.record("sh501225", 1_700_000_009_000L)

        // 新实例 = 进程重启：游标必须还在，否则重启后立刻又从市值头部重来。
        val second = FundHoldingAttemptLedger(root)
        second.warmUp()
        assertEquals(1_700_000_000_000L, second.lastAttemptAt("fund_110022"))
        assertEquals(1_700_000_009_000L, second.lastAttemptAt("sh501225"))
        assertEquals("从未尝试的是 0，排最前", 0L, second.lastAttemptAt("fund_999999"))
    }

    @Test
    fun `同一条记录后写覆盖前写`() {
        val ledger = FundHoldingAttemptLedger(root)
        ledger.record("fund_110022", 1_000L)
        ledger.record("fund_110022", 2_000L)
        assertEquals(2_000L, FundHoldingAttemptLedger(root).lastAttemptAt("fund_110022"))
    }

    @Test
    fun `坏文件降级为空表且不抛异常`() {
        val dir = File(root, "lookthrough")
        assertTrue(dir.mkdirs())
        File(dir, "attempts.json").writeText("{不是合法 JSON")

        val ledger = FundHoldingAttemptLedger(root)
        ledger.warmUp()
        assertEquals(0L, ledger.lastAttemptAt("fund_110022"))
        // 坏文件不删，但下一次记录能整体覆盖它
        ledger.record("fund_110022", 5_000L)
        assertEquals(5_000L, FundHoldingAttemptLedger(root).lastAttemptAt("fund_110022"))
    }

    @Test
    fun `版本不符按空表处理`() {
        val dir = File(root, "lookthrough")
        assertTrue(dir.mkdirs())
        File(dir, "attempts.json")
            .writeText("""{"v":99,"attempts":{"fund_110022":12345}}""")

        val ledger = FundHoldingAttemptLedger(root)
        ledger.warmUp()
        assertEquals(0L, ledger.lastAttemptAt("fund_110022"))
    }

    @Test
    fun `超上限淘汰时刻最旧的`() {
        val ledger = FundHoldingAttemptLedger(root)
        // 写 300 条：时刻递增，最旧的 44 条应被淘汰。
        repeat(300) { index -> ledger.record("fund_${"%06d".format(index)}", 1_000L + index) }
        assertEquals(256, ledger.count())
        assertEquals("最旧的那条已淘汰", 0L, ledger.lastAttemptAt("fund_000000"))
        assertEquals("最新的那条仍在", 1_299L, ledger.lastAttemptAt("fund_000299"))
    }

    @Test
    fun `清空缓存整表消失`() {
        val ledger = FundHoldingAttemptLedger(root)
        ledger.record("fund_110022", 9_000L)
        ledger.clear()
        assertEquals(0, ledger.count())
        assertEquals(0L, FundHoldingAttemptLedger(root).lastAttemptAt("fund_110022"))
    }
}
