package com.example.stockdiary.data.dividend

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
        var deletedCallback = false

        val runner = DividendCleanupRunner(
            store = store,
            backupDir = tmp.root,
            isDone = { it in done },
            markDone = { done.add(it) },
            onDeleted = { deletedCallback = true },
            now = { 123456789L }
        )
        runner.runIfNeeded()

        assertTrue(deletedCallback)
        assertEquals(1, rows.size)
        assertEquals("2025-05-29", rows[0].date)
        assertTrue(rows[0].isManual)
        assertEquals(setOf("sz161226", "fund_161226", "sz160719", "fund_160719"), done)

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
        assertEquals(setOf("sz161226", "fund_161226", "sz160719", "fund_160719"), done)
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

        assertEquals(setOf("sz161226", "fund_161226", "sz160719", "fund_160719"), done)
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
