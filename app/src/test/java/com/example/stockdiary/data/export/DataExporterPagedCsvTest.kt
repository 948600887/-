package com.example.stockdiary.data.export

import com.example.stockdiary.database.Asset
import com.example.stockdiary.database.AssetSnapshot
import com.example.stockdiary.database.AssetType
import com.example.stockdiary.database.Dividend
import com.example.stockdiary.database.Transaction
import com.example.stockdiary.data.price.ExchangeRateManager
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.StringWriter
import java.nio.file.Files
import java.time.LocalDateTime

/**
 * 分页版导出必须与既有列表版逐字节一致（含跨 500 行分页边界的汇总累计）。
 */
class DataExporterPagedCsvTest {

    private val stock = Asset(
        id = 1, name = "长江电力", type = AssetType.STOCK, symbol = "600900",
        account = "默认", balance = 1000.0, purchasePrice = 20.0, currentPrice = 30.0
    )

    @Before
    fun setUp() {
        ExchangeRateManager.resetForTesting()
    }

    @After
    fun tearDown() {
        ExchangeRateManager.resetForTesting()
    }

    private fun manyTransactions(count: Int): List<Transaction> =
        (0 until count).map { i ->
            Transaction(
                symbol = "600900", name = "长江电力", type = if (i % 3 == 0) "SELL" else "BUY",
                quantity = 1.0 + (i % 7), price = 10.0 + (i % 5), date = "2026-12-31", fee = 1.5
            )
        }

    private fun manyDividends(count: Int): List<Dividend> =
        (0 until count).map { i ->
            Dividend(
                symbol = "600900", name = "长江电力", amount = 0.5 + (i % 4) * 0.1,
                date = "2026-12-31", payDate = "2027-01-05"
            )
        }

    @Test
    fun `交易分页写501行与列表版逐字节一致且跨页累计正确`() = runBlocking {
        val txs = manyTransactions(501)
        val expected = CsvContent.transactions(listOf(stock), txs)
        val writer = StringWriter()
        val offsets = mutableListOf<Int>()
        CsvContent.writeTransactionsPaged(writer, listOf(stock)) { offset, limit ->
            offsets += offset
            if (offset >= txs.size) emptyList() else txs.subList(offset, minOf(offset + limit, txs.size))
        }
        assertEquals(expected, writer.toString())
        assertEquals(listOf(0, EXPORT_PAGE_SIZE), offsets)
    }

    @Test
    fun `分红分页写501行与列表版逐字节一致`() = runBlocking {
        val dividends = manyDividends(501)
        val expected = CsvContent.dividends(dividends, listOf(stock))
        val writer = StringWriter()
        CsvContent.writeDividendsPaged(writer, listOf(stock)) { offset, limit ->
            if (offset >= dividends.size) emptyList()
            else dividends.subList(offset, minOf(offset + limit, dividends.size))
        }
        assertEquals(expected, writer.toString())
    }

    @Test
    fun `综合对账单分页版与列表版逐字节一致`() = runBlocking {
        val txs = manyTransactions(501)
        val dividends = manyDividends(3)
        val snapshots = listOf(
            AssetSnapshot(
                date = "2026-12-31", timestamp = 1L,
                totalAssets = 30000.0, totalLiabilities = 0.0, netAssets = 30000.0
            )
        )
        val fixedAt = LocalDateTime.of(2027, 1, 1, 9, 0)
        val expected = CsvContent.statement(listOf(stock), txs, snapshots, dividends, fixedAt)
        val writer = StringWriter()
        CsvContent.writeStatementPaged(
            writer, listOf(stock), snapshots,
            { offset, limit ->
                if (offset >= txs.size) emptyList()
                else txs.subList(offset, minOf(offset + limit, txs.size))
            },
            { offset, limit ->
                if (offset >= dividends.size) emptyList()
                else dividends.subList(offset, minOf(offset + limit, dividends.size))
            },
            fixedAt
        )
        assertEquals(expected, writer.toString())
    }

    @Test
    fun `流式导出写入UTF8 BOM并原子替换目标_不遗留临时文件`() = runBlocking {
        val dir = Files.createTempDirectory("paged-export").toFile()
        try {
            val target = File(dir, "out.csv")
            target.writeText("old-content")
            writeCsvFileStreaming(target) { w ->
                w.write("a,b\n")
                w.write("1,2\n")
            }
            val bytes = target.readBytes()
            assertEquals("UTF-8 BOM", 0xEF.toByte(), bytes[0])
            assertEquals(0xBB.toByte(), bytes[1])
            assertEquals(0xBF.toByte(), bytes[2])
            assertEquals("a,b\n1,2\n", String(bytes, 3, bytes.size - 3, Charsets.UTF_8))
            assertTrue(
                "不应遗留临时文件",
                dir.listFiles().orEmpty().none { it.name.endsWith(EXPORT_TEMP_SUFFIX) }
            )
        } finally {
            dir.deleteRecursively()
        }
    }
}
