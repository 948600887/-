package com.example.stockdiary.network

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * 持仓磁盘层回归：一只一个 JSON、坏文件自愈、版本不符丢弃、清缓存整目录删除。
 *
 * 落盘的目的只有一个——**进程被杀后不用整批重抓**；所以最关键的断言是
 * 「归一键与抓取时刻原样读回」以及「损坏文件不会拖垮整次加载」。
 */
class FundHoldingDiskStoreTest {

    private val root: File = Files.createTempDirectory("fund-holdings").toFile()
    private val store = FundHoldingDiskStore(root)

    @After
    fun tearDown() {
        root.deleteRecursively()
    }

    private fun snapshot(
        code: String,
        reportDate: String = "2026-06-30",
        source: String = FundHoldingParser.SOURCE_ARCHIVE_FULL
    ) = FundHoldingParser.Snapshot(
        fundCode = code,
        reportDate = reportDate,
        stocks = listOf(
            FundHoldingParser.StockHolding(
                code = "600519",
                name = "贵州茅台",
                ratioPercent = 3.09,
                exchange = "1",
                indexCode = "BK0477",
                industry = "食品饮料"
            )
        ),
        bondCount = 2,
        fofCount = 1,
        bondRatioPercent = 24.59,
        fofRatioPercent = 3.0,
        etfCode = "510300",
        etfName = "沪深300ETF",
        etfRatioPercent = 90.23,
        fundType = "指数型-海外股票",
        indexCode = "NDX100",
        fundInvestmentPercent = 94.67,
        fetchedAt = 1_766_000_000_000L,
        coveragePercent = 6.65,
        source = source
    )

    @Test
    fun `保存后按归一键原样读回`() {
        store.save("sh510300", snapshot("510300"))
        store.save("fund_012350", snapshot("012350", source = FundHoldingParser.SOURCE_ARCHIVE_QUARTER))

        val loaded = store.loadAll()

        assertEquals(2, loaded.size)
        val full = loaded.getValue("sh510300")
        assertEquals("510300", full.fundCode)
        assertEquals("2026-06-30", full.reportDate)
        assertEquals(3.09, full.stocks.single().ratioPercent, 1e-6)
        assertEquals("食品饮料", full.stocks.single().industry)
        assertEquals(2, full.bondCount)
        assertEquals(1, full.fofCount)
        assertEquals(24.59, full.bondRatioPercent, 1e-6)
        assertEquals(3.0, full.fofRatioPercent, 1e-6)
        assertEquals("510300", full.etfCode)
        assertEquals(90.23, full.etfRatioPercent, 1e-6)
        assertEquals("指数型-海外股票", full.fundType)
        assertEquals("NDX100", full.indexCode)
        assertEquals(94.67, full.fundInvestmentPercent, 1e-6)
        assertEquals(1_766_000_000_000L, full.fetchedAt)
        assertEquals(6.65, full.coveragePercent, 1e-6)
        assertEquals(FundHoldingParser.SOURCE_ARCHIVE_FULL, full.source)
        assertEquals(FundHoldingParser.ENRICHMENT_VERSION, full.enrichmentVersion)
    }

    @Test
    fun `旧磁盘文件缺enrichmentVersion读成0_其余字段照常兼容`() {
        // 旧版本写出的 v3 文件没有 enrichmentVersion 字段：读回必须为 0（交给 TTL 策略
        // 判断旧空档案快照自愈），其它字段（fundTypeCode 等）保持兼容。
        store.save("fund_013402", snapshot("013402").copy(fundTypeCode = "QDII", enrichmentVersion = 1))
        val file = File(root, "lookthrough/holdings/fund_013402.json")
        val legacyJson = file.readText()
            .replace("\"enrichmentVersion\":1,", "")
            .replace(",\"enrichmentVersion\":1", "")
        assertFalse("前置：夹具应已移除 enrichmentVersion 字段", legacyJson.contains("enrichmentVersion"))
        file.writeText(legacyJson)

        val loaded = store.loadAll().getValue("fund_013402")

        assertEquals(0, loaded.enrichmentVersion)
        assertEquals("QDII", loaded.fundTypeCode)
        assertEquals(94.67, loaded.fundInvestmentPercent, 1e-6)
    }

    @Test
    fun `限流标记字段仍可序列化_但API层不再写这类快照`() {
        store.save("fund_110022", snapshot("110022").copy(archiveThrottled = true))

        val loaded = store.loadAll().getValue("fund_110022")

        // 存储层保留字段只为兼容旧文件（v2 及更早曾把它当跨进程属性）；
        // 2026-12-20 起 FundHoldingAPI 不把限流回落快照写盘，读回时也直接跳过。
        assertTrue(loaded.archiveThrottled)
        assertEquals(90.23, loaded.etfRatioPercent, 1e-6)
    }

    @Test
    fun `损坏文件被删除且不影响其它条目`() {
        store.save("fund_110022", snapshot("110022"))
        val broken = File(root, "lookthrough/holdings/broken.json")
        broken.parentFile.mkdirs()
        broken.writeText("{not-json")

        val loaded = store.loadAll()

        assertEquals(1, loaded.size)
        assertTrue(loaded.containsKey("fund_110022"))
        assertFalse(broken.exists())
    }

    @Test
    fun `版本号不符的文件被丢弃`() {
        store.save("fund_110022", snapshot("110022"))
        val file = File(root, "lookthrough/holdings/fund_110022.json")
        file.writeText(file.readText().replace("\"v\":3", "\"v\":999"))

        assertTrue(store.loadAll().isEmpty())
        assertFalse(file.exists())
    }

    @Test
    fun `清缓存删掉整个目录`() {
        store.save("fund_110022", snapshot("110022"))
        assertEquals(1, store.fileCount())

        store.clear()

        assertEquals(0, store.fileCount())
        assertTrue(store.loadAll().isEmpty())
    }

    @Test
    fun `不同市场前缀不会互相覆盖`() {
        store.save("sh510300", snapshot("510300"))
        store.save("sz510300", snapshot("510300", source = FundHoldingParser.SOURCE_ARCHIVE_QUARTER))

        val loaded = store.loadAll()

        assertEquals(2, loaded.size)
        assertEquals(
            FundHoldingParser.SOURCE_ARCHIVE_QUARTER,
            loaded.getValue("sz510300").source
        )
    }

    /**
     * 并发首写回归：6 路抓取会同时 `save`，而目录还没创建。
     * `mkdirs()` 在「目录已被别人创建」时返回 false，旧实现把这条当成创建失败直接跳过写入，
     * 首轮会静默丢掉几只基金的落盘。
     */
    @Test
    fun `并发首写不会因为目录已被别人创建而丢文件`() {
        val threads = (1..8).map { index ->
            Thread { store.save("fund_00000$index", snapshot("00000$index")) }
        }
        threads.forEach { it.start() }
        threads.forEach { it.join(10_000) }

        assertTrue(threads.none { it.isAlive })
        assertEquals(8, store.fileCount())
    }
}
