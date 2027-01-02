package com.example.stockdiary.data.repository

import android.content.Context
import com.example.stockdiary.data.dividend.DividendRecord
import com.example.stockdiary.database.Dividend
import com.example.stockdiary.database.DividendDao
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.test.runTest
import org.junit.Test

/**
 * A16（阻断）「残缺解析洗库」的**写入侧集成**回归。
 *
 * 此前只有 [shouldReplaceRecordsOnFullRefresh] 的纯函数级用例，
 * 「[DividendWriter.saveInternal] 真的在删库前调用了它」这条路径**零断言**——
 * 把 `DividendWriter.kt` 里 `replaceAllowed = shouldReplaceRecordsOnFullRefresh(...)`
 * 改成 `replaceAllowed = true`，纯函数用例照样全绿，而残缺解析会重新开始洗库
 * （库里 10 条自动记录被 2 条残缺结果替换，年化收入当场缩水，正是用户原始
 * 「刷新跳动」的残留根因）。
 *
 * 这两例就是那个缺口的钉子：
 * - 负向：残缺（库里 10 条 / 本次解析 2 条）→ `deleteNonManualBySymbol` **零调用**，
 *   只走 upsert 保留旧记录，且内存缓存**不**被残缺集合污染；
 * - 正向：条数正常（10 条 / 10 条）→ `deleteNonManualBySymbol` **确实调用一次**，
 *   缓存也照常更新。
 *
 * 只有负向断言是不够的——把整个删库调用删掉也能过；正负两例合起来才钉得住守卫。
 *
 * 纯 JVM：DAO / 内存缓存用 mockk，事务执行器注入 `{ it() }`（不进 Room、不用 Robolectric）。
 */
class DividendWriterDeleteGuardTest {

    private val symbol = "sh600519"

    /** 库里已有的自动分红记录（amount > 0 且 isManual = false 才计入 existingAutoCount） */
    private fun existingAutoRecords(count: Int): List<Dividend> = List(count) { i ->
        Dividend(
            id = i + 1,
            symbol = symbol,
            name = "贵州茅台",
            amount = 20.0 + i,
            date = "2019-06-${(i + 1).toString().padStart(2, '0')}",
            isManual = false
        )
    }

    /** 本次解析到的分红记录（金额取正常区间，不会被异常值过滤掉） */
    private fun parsedRecords(count: Int): List<DividendRecord> = List(count) { i ->
        DividendRecord(
            exDividendDate = "2024-06-${(i + 1).toString().padStart(2, '0')}",
            dividendPerShare = "21.${i}",
            announceDate = "2024-05-20",
            fiscalYear = "2024"
        )
    }

    @Test
    fun `全量刷新残缺解析_绝不删库且只做upsert保留旧记录`() = runTest {
        val dao = mockk<DividendDao>(relaxed = true)
        val cache = mockk<DividendMemoryCache>(relaxed = true)
        coEvery { dao.getBySymbol(symbol) } returns existingAutoRecords(10)
        coEvery { dao.getAllBySymbolAndDate(symbol, any()) } returns emptyList()

        val writer = DividendWriter(
            context = mockk<Context>(relaxed = true),
            dao = dao,
            cache = cache,
            transactionRunner = { it() }
        )

        // 全量刷新 + 只解析到 2 条（残缺）
        writer.saveFromFetch(symbol, parsedRecords(2), isIncremental = false)

        coVerify(exactly = 0) { dao.deleteNonManualBySymbol(any()) }
        coVerify(exactly = 1) { dao.insertAll(any()) }
        // 残缺集合也不许进内存缓存：否则 24h 内 UI 会直接读到「只解析到一部分」的列表
        verify(exactly = 0) { cache.put(any(), any()) }
    }

    @Test
    fun `全量刷新解析条数正常_确实删除旧自动记录_缓存留给仓库最终 merged 数据写`() = runTest {
        val dao = mockk<DividendDao>(relaxed = true)
        val cache = mockk<DividendMemoryCache>(relaxed = true)
        coEvery { dao.getBySymbol(symbol) } returns existingAutoRecords(10)
        coEvery { dao.getAllBySymbolAndDate(symbol, any()) } returns emptyList()

        val writer = DividendWriter(
            context = mockk<Context>(relaxed = true),
            dao = dao,
            cache = cache,
            transactionRunner = { it() }
        )

        // 全量刷新 + 解析到 10 条（完整）：与库里条数持平，允许替换
        writer.saveFromFetch(symbol, parsedRecords(10), isIncremental = false)

        coVerify(exactly = 1) { dao.deleteNonManualBySymbol(symbol) }
        coVerify(exactly = 1) { dao.insertAll(any()) }
        // Writer 不再写缓存：避免并发读者读到写窄的中间态，缓存由 Repository 在 mergedData 上写一次
        verify(exactly = 0) { cache.put(any(), any()) }
    }

    @Test
    fun `增量遇到已存在的自动记录_按源字段合并更新金额与到账日`() = runTest {
        val dao = mockk<DividendDao>(relaxed = true)
        val cache = mockk<DividendMemoryCache>(relaxed = true)
        val day = com.example.stockdiary.common.MarketClock.today().minusMonths(2).toString()
        val nextDay = com.example.stockdiary.common.MarketClock.today().minusMonths(2).plusDays(1).toString()
        val existing = Dividend(
            id = 7,
            symbol = symbol,
            name = "贵州茅台",
            amount = 20.0,
            date = day,
            payDate = "2025-06-25",
            isManual = false
        )
        coEvery { dao.getAllBySymbolAndDate(symbol, day) } returns listOf(existing)
        coEvery { dao.getAllBySymbolAndDate(symbol, nextDay) } returns emptyList()
        val incoming = listOf(
            DividendRecord(
                exDividendDate = day,
                dividendPerShare = "21.5",
                announceDate = "2025-06-10",
                fiscalYear = "2025",
                paymentDate = "2025-06-28"
            ),
            DividendRecord(
                exDividendDate = nextDay,
                dividendPerShare = "10.0",
                announceDate = "2025-06-11",
                fiscalYear = "2025",
                paymentDate = null
            )
        )
        val writer = DividendWriter(
            context = mockk<Context>(relaxed = true),
            dao = dao,
            cache = cache,
            transactionRunner = { it() }
        )

        writer.saveFromFetch(symbol, incoming, isIncremental = true)

        coVerify(exactly = 1) {
            dao.update(match {
                it.id == 7 && it.amount == 21.5 && it.payDate == "2025-06-28" &&
                    it.symbol == symbol && !it.isManual
            })
        }
        coVerify(exactly = 1) { dao.insertAll(match { it.size == 1 && it[0].date == nextDay }) }
        verify(exactly = 0) { cache.put(any(), any()) }
    }

    @Test
    fun `增量遇到已存在的自动记录_源未给到账日时保留原到账日`() = runTest {
        val dao = mockk<DividendDao>(relaxed = true)
        val cache = mockk<DividendMemoryCache>(relaxed = true)
        val day = com.example.stockdiary.common.MarketClock.today().minusMonths(2).toString()
        val existing = Dividend(
            id = 8,
            symbol = symbol,
            name = "贵州茅台",
            amount = 20.0,
            date = day,
            payDate = "2025-06-25"
        )
        coEvery { dao.getAllBySymbolAndDate(symbol, day) } returns listOf(existing)
        val writer = DividendWriter(
            context = mockk<Context>(relaxed = true),
            dao = dao,
            cache = cache,
            transactionRunner = { it() }
        )

        writer.saveFromFetch(
            symbol,
            listOf(
                DividendRecord(
                    exDividendDate = day,
                    dividendPerShare = "22.0",
                    announceDate = "",
                    fiscalYear = "2025",
                    paymentDate = null
                )
            ),
            isIncremental = true
        )

        coVerify(exactly = 1) {
            dao.update(match { it.id == 8 && it.amount == 22.0 && it.payDate == "2025-06-25" })
        }
    }

    @Test
    fun `增量遇到已存在的手动记录_保留用户修正不覆盖`() = runTest {
        val dao = mockk<DividendDao>(relaxed = true)
        val cache = mockk<DividendMemoryCache>(relaxed = true)
        val day = com.example.stockdiary.common.MarketClock.today().minusMonths(2).toString()
        val manual = Dividend(
            id = 9,
            symbol = symbol,
            name = "贵州茅台",
            amount = 99.0,
            date = day,
            payDate = "2025-06-30",
            isManual = true
        )
        coEvery { dao.getAllBySymbolAndDate(symbol, day) } returns listOf(manual)
        val writer = DividendWriter(
            context = mockk<Context>(relaxed = true),
            dao = dao,
            cache = cache,
            transactionRunner = { it() }
        )

        writer.saveFromFetch(
            symbol,
            listOf(
                DividendRecord(
                    exDividendDate = day,
                    dividendPerShare = "21.0",
                    announceDate = "",
                    fiscalYear = "2025",
                    paymentDate = "2025-06-28"
                )
            ),
            isIncremental = true
        )

        coVerify(exactly = 0) { dao.update(any()) }
        coVerify(exactly = 0) { dao.insertAll(any()) }
    }

    @Test
    fun `同日手动与自动并存_自动源既不覆盖也不追加重复行`() = runTest {
        val dao = mockk<DividendDao>(relaxed = true)
        val cache = mockk<DividendMemoryCache>(relaxed = true)
        val day = com.example.stockdiary.common.MarketClock.today().minusMonths(2).toString()
        val manual = Dividend(
            id = 10, symbol = symbol, name = "贵州茅台", amount = 99.0,
            date = day, payDate = "2025-06-30", isManual = true
        )
        val auto = Dividend(
            id = 11, symbol = symbol, name = "贵州茅台", amount = 20.0,
            date = day, payDate = "2025-06-25", isManual = false
        )
        // DAO 查询按 isManual DESC, id ASC 返回：手动在前
        coEvery { dao.getAllBySymbolAndDate(symbol, day) } returns listOf(manual, auto)
        val writer = DividendWriter(
            context = mockk<Context>(relaxed = true),
            dao = dao,
            cache = cache,
            transactionRunner = { it() }
        )

        writer.saveFromFetch(
            symbol,
            listOf(
                DividendRecord(
                    exDividendDate = day, dividendPerShare = "21.0",
                    announceDate = "", fiscalYear = "2025", paymentDate = "2025-06-28"
                )
            ),
            isIncremental = true
        )

        coVerify(exactly = 0) { dao.update(any()) }
        coVerify(exactly = 0) { dao.insertAll(any()) }
    }

    @Test
    fun `同日多笔自动记录_源更正固定在id最小的那条`() = runTest {
        val dao = mockk<DividendDao>(relaxed = true)
        val cache = mockk<DividendMemoryCache>(relaxed = true)
        val day = com.example.stockdiary.common.MarketClock.today().minusMonths(2).toString()
        val firstAuto = Dividend(
            id = 5, symbol = symbol, name = "贵州茅台", amount = 20.0,
            date = day, payDate = "2025-06-25", isManual = false
        )
        val secondAuto = Dividend(
            id = 9, symbol = symbol, name = "贵州茅台", amount = 30.0,
            date = day, payDate = "2025-06-25", isManual = false
        )
        coEvery { dao.getAllBySymbolAndDate(symbol, day) } returns listOf(firstAuto, secondAuto)
        val writer = DividendWriter(
            context = mockk<Context>(relaxed = true),
            dao = dao,
            cache = cache,
            transactionRunner = { it() }
        )

        writer.saveFromFetch(
            symbol,
            listOf(
                DividendRecord(
                    exDividendDate = day, dividendPerShare = "21.5",
                    announceDate = "", fiscalYear = "2025", paymentDate = "2025-06-28"
                )
            ),
            isIncremental = true
        )

        coVerify(exactly = 1) {
            dao.update(match { it.id == 5 && it.amount == 21.5 && it.payDate == "2025-06-28" })
        }
        coVerify(exactly = 0) { dao.insertAll(any()) }
    }

    @Test
    fun `手动保存同日已有手动记录_优先覆盖手动行而不是自动行`() = runTest {
        val dao = mockk<DividendDao>(relaxed = true)
        val cache = mockk<DividendMemoryCache>(relaxed = true)
        val day = com.example.stockdiary.common.MarketClock.today().minusMonths(2).toString()
        val manual = Dividend(
            id = 10, symbol = symbol, name = "贵州茅台", amount = 99.0,
            date = day, payDate = "2025-06-30", isManual = true
        )
        val auto = Dividend(
            id = 11, symbol = symbol, name = "贵州茅台", amount = 20.0,
            date = day, payDate = "2025-06-25", isManual = false
        )
        coEvery { dao.getAllBySymbolAndDate(symbol, day) } returns listOf(manual, auto)
        val writer = DividendWriter(
            context = mockk<Context>(relaxed = true),
            dao = dao,
            cache = cache,
            transactionRunner = { it() }
        )

        val savedId = writer.saveManualDividend(
            Dividend(symbol = symbol, name = "贵州茅台", amount = 120.0, date = day, payDate = "2025-07-01")
        )

        org.junit.Assert.assertEquals(10L, savedId)
        coVerify(exactly = 1) { dao.update(match { it.id == 10 && it.amount == 120.0 && it.isManual }) }
        coVerify(exactly = 0) { dao.insert(any()) }
    }
}
