package com.example.stockdiary.data.repository

import com.example.stockdiary.database.Dividend
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class DividendCleanupRunnerTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private class FakeStore(
        private val rows: MutableList<Dividend>
    ) : DividendCleanupStore {
        val deletedSymbols = mutableListOf<String>()

        override suspend fun getBySymbol(symbol: String): List<Dividend> =
            rows.filter { it.symbol == symbol }

        override suspend fun deleteNonManualBySymbol(symbol: String) {
            deletedSymbols.add(symbol)
            rows.removeAll { it.symbol == symbol && !it.isManual }
        }
    }

    private fun dividend(
        symbol: String,
        date: String,
        amount: Double,
        manual: Boolean = false
    ) = Dividend(
        symbol = symbol,
        name = "测试基金",
        amount = amount,
        date = date,
        isManual = manual
    )

    @Test
    fun `只删自动记录_手动记录保留_每个symbol各写备份`() = runBlocking {
        val rows = mutableListOf(
            dividend("sz161226", "2025-12-23", 0.59),
            dividend("sz161226", "2025-05-29", 0.14, manual = true),
            dividend("sz160719", "2025-12-30", 0.13)
        )
        val store = FakeStore(rows)
        val done = mutableSetOf<String>()
        val cleaned = mutableListOf<String>()

        val runner = DividendCleanupRunner(
            store = store,
            backupDir = tmp.root,
            isDone = { it in done },
            markDone = { done.add(it) },
            onCleaned = { cleaned.add(it) },
            now = { 123456789L }
        )
        runner.runIfNeeded()

        assertEquals(listOf("sz161226", "sz160719"), cleaned)
        assertEquals(1, rows.size)
        assertEquals("2025-05-29", rows[0].date)
        assertTrue(rows[0].isManual)
        assertEquals(DividendCleanupRunner.DEFAULT_TARGETS.toSet(), done)

        val backup161226 = File(tmp.root, "dividend_cleanup_sz161226_123456789.json")
        val backup160719 = File(tmp.root, "dividend_cleanup_sz160719_123456789.json")
        assertTrue(backup161226.exists())
        assertTrue(backup160719.exists())
        val json = JSONObject(backup161226.readText())
        assertEquals("sz161226", json.getString("symbol"))
        assertEquals(1, json.getInt("count"))
        assertEquals(1, json.getJSONArray("rows").length())
        assertEquals(1, JSONObject(backup160719.readText()).getInt("count"))
    }

    /**
     * 旧实现的回归点：全局守卫一旦被第一个 symbol 置位，第二个 symbol 就被整体跳过。
     * 现在两个 symbol 必须各自完成、各自有备份。
     */
    @Test
    fun `一个symbol完成不会跳过另一个symbol`() = runBlocking {
        val rows = mutableListOf(
            dividend("sz161226", "2025-12-23", 0.59),
            dividend("sz160719", "2025-12-30", 0.13)
        )
        val store = FakeStore(rows)
        val done = mutableSetOf<String>()

        val runner = DividendCleanupRunner(
            store = store,
            backupDir = tmp.root,
            isDone = { it in done },
            markDone = { done.add(it) },
            now = { 7L }
        )
        runner.runIfNeeded()

        assertTrue(rows.isEmpty())
        assertEquals(DividendCleanupRunner.DEFAULT_TARGETS.toSet(), done)
        assertTrue(store.deletedSymbols.containsAll(listOf("sz161226", "sz160719")))
    }

    @Test
    fun `第一个symbol备份失败_第二个symbol仍然清理`() = runBlocking {
        val rows = mutableListOf(
            dividend("sz161226", "2025-12-23", 0.59),
            dividend("sz160719", "2025-12-30", 0.13)
        )
        val store = FakeStore(rows)
        val done = mutableSetOf<String>()

        val runner = DividendCleanupRunner(
            store = store,
            backupDir = tmp.root,
            isDone = { it in done },
            markDone = { done.add(it) },
            writeBackup = { file, text ->
                if (file.name.contains("sz161226")) {
                    false
                } else {
                    file.writeText(text)
                    true
                }
            }
        )
        runner.runIfNeeded()

        assertEquals(1, rows.size)
        assertEquals("sz161226", rows[0].symbol)
        assertFalse(done.contains("sz161226"))
        assertTrue(done.contains("sz160719"))
        assertEquals(listOf("sz160719"), store.deletedSymbols)
    }

    @Test
    fun `没有自动记录时直接置该symbol守卫且不写备份`() = runBlocking {
        val rows = mutableListOf(
            dividend("sz161226", "2025-05-29", 0.14, manual = true)
        )
        val store = FakeStore(rows)
        val done = mutableSetOf<String>()

        val runner = DividendCleanupRunner(
            store = store,
            backupDir = tmp.root,
            isDone = { it in done },
            markDone = { done.add(it) },
            now = { 42L }
        )
        runner.runIfNeeded()

        assertEquals(DividendCleanupRunner.DEFAULT_TARGETS.toSet(), done)
        assertEquals(1, rows.size)
        assertFalse(File(tmp.root, "dividend_cleanup_sz161226_42.json").exists())
    }

    @Test
    fun `已完成的symbol幂等跳过_未完成的仍执行`() = runBlocking {
        val rows = mutableListOf(
            dividend("sz161226", "2025-12-23", 0.59),
            dividend("sz160719", "2025-12-30", 0.13)
        )
        val store = FakeStore(rows)
        val done = mutableSetOf("sz161226")

        val runner = DividendCleanupRunner(
            store = store,
            backupDir = tmp.root,
            isDone = { it in done },
            markDone = { done.add(it) }
        )
        runner.runIfNeeded()

        assertEquals(1, rows.size)
        assertEquals("sz161226", rows[0].symbol)
        assertFalse(store.deletedSymbols.contains("sz161226"))
        assertEquals(listOf("sz160719"), store.deletedSymbols)
    }

    /**
     * 2026-12-13 真机确认 sz161226 的 30 条污染记录仍在。
     * 按 symbol 独立守卫后，这个 symbol 必须被清掉，且不能因为同轮别的 symbol 先完成而被跳过。
     */
    @Test
    fun `sz161226的30条污染记录会被清掉`() = runBlocking {
        val rows = mutableListOf<Dividend>()
        repeat(30) { index ->
            rows.add(dividend("sz161226", "2025-01-${(index + 1).toString().padStart(2, '0')}", 0.1))
        }
        rows.add(dividend("sz161226", "2025-05-29", 0.14, manual = true))
        val store = FakeStore(rows)
        val done = mutableSetOf<String>()
        val cleaned = mutableListOf<String>()

        val runner = DividendCleanupRunner(
            store = store,
            backupDir = tmp.root,
            isDone = { it in done },
            markDone = { done.add(it) },
            onCleaned = { cleaned.add(it) },
            now = { 99L }
        )
        runner.runIfNeeded()

        assertEquals(1, rows.size)
        assertTrue(rows[0].isManual)
        assertEquals(listOf("sz161226"), cleaned)
        assertEquals(
            30,
            JSONObject(File(tmp.root, "dividend_cleanup_sz161226_99.json").readText())
                .getInt("count")
        )
    }

    /** 2026-12-13 新增的两个白名单 symbol：只删自动记录，手动记录保留，删后回调清簿记。 */
    @Test
    fun `163415与002301只删自动记录并回调清簿记`() = runBlocking {
        val rows = mutableListOf(
            dividend("fund_163415", "2025-12-01", 0.2),
            dividend("fund_163415", "2025-06-01", 0.1),
            dividend("fund_163415", "2025-03-01", 0.3, manual = true),
            dividend("fund_002301", "2025-11-11", 0.05)
        )
        val store = FakeStore(rows)
        val done = mutableSetOf<String>()
        val cleaned = mutableListOf<String>()

        val runner = DividendCleanupRunner(
            store = store,
            backupDir = tmp.root,
            isDone = { it in done },
            markDone = { done.add(it) },
            onCleaned = { cleaned.add(it) },
            now = { 2026L }
        )
        runner.runIfNeeded()

        assertEquals(listOf("fund_163415", "fund_002301"), cleaned)
        assertEquals(1, rows.size)
        assertEquals("2025-03-01", rows[0].date)
        assertTrue(rows[0].isManual)
        assertEquals(
            2,
            JSONObject(File(tmp.root, "dividend_cleanup_fund_163415_2026.json").readText())
                .getInt("count")
        )
        assertTrue(File(tmp.root, "dividend_cleanup_fund_002301_2026.json").exists())
    }

    /**
     * 2026-12-15 两批性质的护栏：名单必须同时含「串页污染」6 个与「对账确认多记」6 个，
     * 且一个都不多——名单无法自证，多写一个就是强删。
     */
    @Test
    fun `默认名单是两批共12个精确symbol_不含015598`() {
        assertEquals(
            listOf(
                // 第一批 2026-12-10：串页污染（页面属于别的基金）
                "sz161226", "fund_161226", "sz160719", "fund_160719",
                // 第二批 2026-12-13：同上的串页污染
                "fund_163415", "fund_002301",
                // 第三批 2026-12-15：净值恒等式对账确认的库里多记（不是串页）
                "fund_007460", "fund_008395", "fund_007467",
                "fund_006998", "fund_016038", "fund_006985"
            ),
            DividendCleanupRunner.DEFAULT_TARGETS
        )
        assertEquals(6, DividendCleanupRunner.RECONCILE_EXCESS_TARGETS.size)
        assertTrue(DividendCleanupRunner.DEFAULT_TARGETS.containsAll(
            DividendCleanupRunner.RECONCILE_EXCESS_TARGETS
        ))
        assertFalse(
            "015598 只能走「可信空结论」规则，不能被写死名单强删",
            "fund_015598" in DividendCleanupRunner.DEFAULT_TARGETS
        )
    }

    /**
     * 2026-12-15 的 6 只多记：条数按诊断日志（1/6/5/5/2/24，共 43 条）造，
     * 各自删干净、各自写备份、各自回调清簿记，备份 reason 与串页污染分开写。
     */
    @Test
    fun `对账确认的6只多记各写备份并回调清簿记`() = runBlocking {
        val counts = mapOf(
            "fund_007460" to 1,
            "fund_008395" to 6,
            "fund_007467" to 5,
            "fund_006998" to 5,
            "fund_016038" to 2,
            "fund_006985" to 24
        )
        val rows = mutableListOf<Dividend>()
        counts.forEach { (symbol, count) ->
            repeat(count) { index ->
                rows.add(dividend(symbol, "2025-01-${(index + 1).toString().padStart(2, '0')}", 0.05))
            }
        }
        // 其中一只带一条手动记录：手动记录必须留着
        rows.add(dividend("fund_006985", "2025-12-01", 0.30, manual = true))
        val store = FakeStore(rows)
        val done = mutableSetOf<String>()
        val cleaned = mutableListOf<String>()

        val runner = DividendCleanupRunner(
            store = store,
            backupDir = tmp.root,
            isDone = { it in done },
            markDone = { done.add(it) },
            onCleaned = { cleaned.add(it) },
            now = { 20261215L }
        )
        runner.runIfNeeded()

        assertEquals(counts.keys.toList(), cleaned)
        assertEquals(1, rows.size)
        assertTrue("手动记录必须保留", rows[0].isManual)
        assertEquals("fund_006985", rows[0].symbol)
        counts.forEach { (symbol, count) ->
            val json = JSONObject(
                File(tmp.root, "dividend_cleanup_${symbol}_20261215.json").readText()
            )
            assertEquals(count, json.getInt("count"))
            assertEquals(symbol, json.getString("symbol"))
            assertEquals(
                "备份 reason 必须与串页污染区分开",
                DividendCleanupRunner.cleanupReason(symbol),
                json.getString("reason")
            )
            assertTrue(
                "对账多记的 reason 不得写成污染: ${json.getString("reason")}",
                json.getString("reason").contains("reconcile excess")
            )
        }
        // 串页那批的 reason 保持原样，两类不混
        assertEquals(
            "sz161226 contaminated dividend cleanup",
            DividendCleanupRunner.cleanupReason("sz161226")
        )
        assertTrue(done.containsAll(DividendCleanupRunner.RECONCILE_EXCESS_TARGETS))
    }

    /** 幂等：第二轮 runIfNeeded 不得对已清过的 symbol 再删一次、也不再写新备份。 */
    @Test
    fun `多记清理幂等_第二轮不重复删也不写新备份`() = runBlocking {
        val rows = mutableListOf(
            dividend("fund_008395", "2025-01-01", 0.1),
            dividend("fund_006998", "2025-01-02", 0.2)
        )
        val store = FakeStore(rows)
        val done = mutableSetOf<String>()
        var clock = 1L

        val runner = DividendCleanupRunner(
            store = store,
            backupDir = tmp.root,
            isDone = { it in done },
            markDone = { done.add(it) },
            now = { clock }
        )
        runner.runIfNeeded()
        val firstPassBackups = tmp.root.listFiles { file -> file.name.startsWith("dividend_cleanup_fund_00") }
            ?.map { it.name }?.sorted().orEmpty()
        assertTrue(rows.isEmpty())
        assertEquals(listOf("fund_008395", "fund_006998"), store.deletedSymbols)

        clock = 2L
        runner.runIfNeeded()

        assertEquals("第二轮不得再删任何 symbol", listOf("fund_008395", "fund_006998"), store.deletedSymbols)
        val secondPassBackups = tmp.root.listFiles { file -> file.name.startsWith("dividend_cleanup_fund_00") }
            ?.map { it.name }?.sorted().orEmpty()
        assertEquals("第二轮不得写新备份", firstPassBackups, secondPassBackups)
    }

    /**
     * 015598（页面明确暂无分红、库里仍有 16 条自动记录）**不在**一次性清理名单里：
     * 它必须走「可信空结论」规则，不能被写死的名单强删。
     */
    @Test
    fun `非目标symbol的分红一条都不动`() = runBlocking {
        val rows = mutableListOf(
            dividend("fund_015598", "2024-09-23", 0.05),
            dividend("fund_015598", "2024-06-20", 0.08)
        )
        val store = FakeStore(rows)
        val done = mutableSetOf<String>()

        val runner = DividendCleanupRunner(
            store = store,
            backupDir = tmp.root,
            isDone = { it in done },
            markDone = { done.add(it) }
        )
        runner.runIfNeeded()

        assertEquals(2, rows.size)
        assertTrue(store.deletedSymbols.isEmpty())
        assertFalse(done.contains("fund_015598"))
    }
}
