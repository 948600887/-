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
    fun `只删自动记录_手动记录保留_备份包含被删行`() = runBlocking {
        val rows = mutableListOf(
            dividend("sz161226", "2025-12-23", 0.59),
            dividend("sz161226", "2025-05-29", 0.14, manual = true),
            dividend("sz160719", "2025-12-30", 0.13)
        )
        val store = FakeStore(rows)
        var done = false
        var deletedCallback = false

        val runner = DividendCleanupRunner(
            store = store,
            backupDir = tmp.root,
            isDone = { done },
            markDone = { done = true },
            onDeleted = { deletedCallback = true },
            now = { 123456789L }
        )
        runner.runIfNeeded()

        assertTrue(done)
        assertTrue(deletedCallback)
        assertEquals(1, rows.size)
        assertEquals("2025-05-29", rows[0].date)
        assertTrue(rows[0].isManual)

        val backup = File(tmp.root, "dividend_cleanup_123456789.json")
        assertTrue(backup.exists())
        val json = JSONObject(backup.readText())
        assertEquals(2, json.getInt("count"))
        assertEquals(2, json.getJSONArray("rows").length())
    }

    @Test
    fun `备份失败中止删除且不置守卫`() = runBlocking {
        val rows = mutableListOf(dividend("sz161226", "2025-12-23", 0.59))
        val store = FakeStore(rows)
        var done = false

        val runner = DividendCleanupRunner(
            store = store,
            backupDir = tmp.root,
            isDone = { done },
            markDone = { done = true },
            writeBackup = { _, _ -> false }
        )
        runner.runIfNeeded()

        assertFalse(done)
        assertEquals(1, rows.size)
        assertTrue(store.deletedSymbols.isEmpty())
    }

    @Test
    fun `没有自动记录时直接置守卫且不写备份`() = runBlocking {
        val rows = mutableListOf(
            dividend("sz161226", "2025-05-29", 0.14, manual = true)
        )
        val store = FakeStore(rows)
        var done = false

        val runner = DividendCleanupRunner(
            store = store,
            backupDir = tmp.root,
            isDone = { done },
            markDone = { done = true },
            now = { 42L }
        )
        runner.runIfNeeded()

        assertTrue(done)
        assertEquals(1, rows.size)
        assertFalse(File(tmp.root, "dividend_cleanup_42.json").exists())
    }

    @Test
    fun `已执行过则幂等跳过`() = runBlocking {
        val rows = mutableListOf(dividend("sz161226", "2025-12-23", 0.59))
        val store = FakeStore(rows)
        var markCalls = 0

        val runner = DividendCleanupRunner(
            store = store,
            backupDir = tmp.root,
            isDone = { true },
            markDone = { markCalls++ }
        )
        runner.runIfNeeded()

        assertEquals(1, rows.size)
        assertEquals(0, markCalls)
        assertTrue(store.deletedSymbols.isEmpty())
    }
}
