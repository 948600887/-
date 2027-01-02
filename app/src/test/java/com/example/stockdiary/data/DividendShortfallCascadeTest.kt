package com.example.stockdiary.data

import android.content.Context
import com.example.stockdiary.data.dividend.DividendRecord
import com.example.stockdiary.data.repository.DividendIncompleteFetchException
import com.example.stockdiary.data.repository.DividendRepository
import com.example.stockdiary.data.repository.DividendSourceUnavailableException
import com.example.stockdiary.data.repository.SHORTFALL_RETRY_BACKOFF_MS
import com.example.stockdiary.data.repository.mergeDividendRecords
import com.example.stockdiary.data.repository.shouldReplaceRecordsOnFullRefresh
import com.example.stockdiary.network.AnnualDividendLookup
import com.example.stockdiary.network.FundDividendFetchOutcome
import com.example.stockdiary.network.FundDividendPageVerdict
import com.example.stockdiary.network.FuyaoFetchOutcome
import com.example.stockdiary.network.SinaFundDividendResult
import com.example.stockdiary.network.SourceIdentity
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import io.mockk.unmockkAll
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.concurrent.atomic.AtomicReference

/**
 * 分红 shortfall 条件并集回归（2027-01-02，「分红漏抓」结构性根因修复）。
 *
 * 钉死的契约：
 * - 主源（新浪基金 / 东财批量）非空但**少于库内自动记录** → 不再瀑布短路，继续问
 *   兜底源并按既有同日收敛口径合并（mergeDividendRecords，与批量
 *   distinctBy{exDividendDate} / writer 同日合并同一口径）；
 * - 主源 ≥ 库内 → 行为与从前一字不差：瀑布短路照旧，**零额外请求**（用可数的
 *   spyk 桩断言调用次数）；
 * - 兜底源也拿不到更多 → 抛 DividendIncompleteFetchException（抓不到就报失败，
 *   绝不返回比库内更少的记录）；可信空结论例外，writer 的「只 upsert 不删库」保留为纵深防御。
 *
 * 仿 ConvertibleBondRoutingTest 的 spyk 桩法：不碰 Room（storedAutoCount 直接传参）。
 */
class DividendShortfallCascadeTest {

    private val context = mockk<Context>(relaxed = true)
    private val repository = spyk(DividendRepository.getInstance(context))

    @After
    fun tearDown() = unmockkAll()

    private fun record(date: String, amount: String) = DividendRecord(
        exDividendDate = date,
        dividendPerShare = amount,
        announceDate = "",
        fiscalYear = date.take(4),
        paymentDate = null
    )

    private fun outcome(records: List<DividendRecord>) = FundDividendFetchOutcome(
        records = records,
        verdict = if (records.isEmpty()) {
            FundDividendPageVerdict.NO_DIVIDEND_DECLARED
        } else {
            FundDividendPageVerdict.HAS_RECORDS
        },
        identity = SourceIdentity.MATCH
    )

    // ------------------------------------------------------------------
    // 基金级联：主源少于库内 → 兜底并集
    // ------------------------------------------------------------------

    @Test
    fun `基金主源少于库内_并入年度库_凑够即提前收口不再问fhsp`() = runBlocking {
        val sina = listOf(
            record("2020-01-06", "1.0"),
            record("2021-01-08", "2.0"),
            record("2022-01-10", "3.0")
        )
        val annual = listOf(
            // 同日不同金额：按既有口径收敛为一条，金额以并入源（年度库）为准
            record("2022-01-10", "3.5"),
            record("2023-01-12", "4.0"),
            record("2024-01-15", "5.0")
        )
        coEvery { repository.fetchFromSinaFund("110011", false) } returns
            SinaFundDividendResult(sina, hasSplit = false)
        coEvery { repository.fetchFromEastmoneyAnnual("110011") } returns
            AnnualDividendLookup(annual, codeFound = true)
        val outcomeRef = AtomicReference<FundDividendFetchOutcome?>(null)

        val result = repository.fetchDividendData("fund_110011", null, outcomeRef, storedAutoCount = 5)

        // 并集去重：3 条主源 + 年度库 3 条，其中 1 条同日 → 5 条
        assertEquals(5, result.size)
        assertEquals(listOf("2020-01-06", "2021-01-08", "2022-01-10", "2023-01-12", "2024-01-15"),
            result.map { it.exDividendDate })
        // 同日收敛：金额取并入源的新值
        assertEquals("3.5", result.first { it.exDividendDate == "2022-01-10" }.dividendPerShare)
        // 凑够库内数（5 >= 5）提前收口：fhsp 一请求都不发
        coVerify(exactly = 1) { repository.fetchFromSinaFund("110011", false) }
        coVerify(exactly = 1) { repository.fetchFromEastmoneyAnnual("110011") }
        coVerify(exactly = 0) { repository.fetchFromFundApi(any()) }
        coVerify(exactly = 0) { repository.fetchFromFuyao(any(), any()) }
        // 结论回挂主源 verdict，供拆分/溯源簿记使用
        assertEquals(FundDividendPageVerdict.HAS_RECORDS, outcomeRef.get()?.verdict)
        assertEquals(5, outcomeRef.get()?.records?.size)
    }

    @Test
    fun `基金兜底源也拿不到更多_抛抓取不完整失败_绝不返回比库内更少`() = runBlocking {
        val sina = (1..5).map { record("202$it-01-06", "$it.0") }
        coEvery { repository.fetchFromSinaFund("110011", false) } returns
            SinaFundDividendResult(sina, hasSplit = false)
        coEvery { repository.fetchFromEastmoneyAnnual("110011") } returns
            AnnualDividendLookup(emptyList(), codeFound = true)
        coEvery { repository.fetchFromFundApi("110011") } returns outcome(sina)

        try {
            repository.fetchDividendData("fund_110011", null, null, storedAutoCount = 38)
            fail("兜底源也凑不够库内数（5 < 38）时必须报失败，不能返回残缺的 5 条")
        } catch (e: DividendIncompleteFetchException) {
            // 异常带上两侧条数，便于日志/测试核对
            assertEquals(5, e.fetchedCount)
            assertEquals(38, e.storedCount)
            assertTrue("必须继承 DividendSourceUnavailableException 走既有失败保留旧值路径",
                e is DividendSourceUnavailableException)
        }
        coVerify(exactly = 1) { repository.fetchFromEastmoneyAnnual("110011") }
        coVerify(exactly = 1) { repository.fetchFromFundApi("110011") }
        // 纵深防御仍在：writer 层「只 upsert 不删库」判定不因上层报失败而改变
        assertFalse(shouldReplaceRecordsOnFullRefresh(existingAutoRecordCount = 38, incomingValidRecordCount = 5))
    }

    @Test
    fun `基金fhsp未应答且并集仍少于库内_抛抓取不完整失败`() = runBlocking {
        val sina = (1..3).map { record("202$it-01-06", "$it.0") }
        val annual = listOf(record("2024-01-06", "4.0"))
        coEvery { repository.fetchFromSinaFund("110011", false) } returns
            SinaFundDividendResult(sina, hasSplit = false)
        coEvery { repository.fetchFromEastmoneyAnnual("110011") } returns
            AnnualDividendLookup(annual, codeFound = true)
        coEvery { repository.fetchFromFundApi("110011") } throws
            DividendSourceUnavailableException("fhsp 限流")

        try {
            repository.fetchDividendData("fund_110011", null, null, storedAutoCount = 38)
            fail("并集 4 条仍少于库内 38 条，必须报失败")
        } catch (e: DividendIncompleteFetchException) {
            assertEquals(4, e.fetchedCount)
            assertEquals(38, e.storedCount)
        }
        coVerify(exactly = 1) { repository.fetchFromSinaFund("110011", false) }
        coVerify(exactly = 1) { repository.fetchFromEastmoneyAnnual("110011") }
        coVerify(exactly = 1) { repository.fetchFromFundApi("110011") }
    }

    @Test
    fun `基金主源空_年度库非空但少于库内_抛抓取不完整失败`() = runBlocking {
        val annual = (1..5).map { record("202$it-01-06", "$it.0") }
        coEvery { repository.fetchFromSinaFund("110011", false) } returns
            SinaFundDividendResult(emptyList(), hasSplit = false)
        coEvery { repository.fetchFromEastmoneyAnnual("110011") } returns
            AnnualDividendLookup(annual, codeFound = true)

        try {
            // 非 shortfall 路径（主源空 → 年度库首个非空源）同样不能返回少于库内的结果
            repository.fetchDividendData("fund_110011", null, null, storedAutoCount = 38)
            fail("年度库 5 条 < 库内 38 条，必须报失败")
        } catch (e: DividendIncompleteFetchException) {
            assertEquals(5, e.fetchedCount)
            assertEquals(38, e.storedCount)
        }
    }

    @Test
    fun `基金可信空结论_库内有记录仍允许返回空_不按残缺失败`() = runBlocking {
        coEvery { repository.fetchFromSinaFund("110011", false) } returns
            SinaFundDividendResult(emptyList(), hasSplit = false)
        coEvery { repository.fetchFromEastmoneyAnnual("110011") } returns
            AnnualDividendLookup(emptyList(), codeFound = false)
        coEvery { repository.fundProfileExists("110011") } returns true
        val outcomeRef = AtomicReference<FundDividendFetchOutcome?>(null)

        val result = repository.fetchDividendData("fund_110011", null, outcomeRef, storedAutoCount = 38)

        // 页面明确无分红 + 确属本基金 = 可信空结论，仍走既有清空旧记录语义，不按失败处理
        assertTrue(result.isEmpty())
        assertEquals(FundDividendPageVerdict.NO_DIVIDEND_DECLARED, outcomeRef.get()?.verdict)
        assertTrue(outcomeRef.get()?.isTrustworthyEmpty == true)
    }

    @Test
    fun `股票兜底源也拿不到更多_抛抓取不完整失败`() = runBlocking {
        val prefetched = listOf(record("2020-06-01", "1.0"), record("2021-06-01", "2.0"))
        coEvery { repository.fetchFromEastmoney("000001") } returns prefetched
        coEvery { repository.fetchFromSina("000001", "sz") } returns emptyList()

        try {
            repository.fetchDividendData("sz000001", mapOf("sz000001" to prefetched), storedAutoCount = 10)
            fail("股票并集 2 条 < 库内 10 条，必须报失败")
        } catch (e: DividendIncompleteFetchException) {
            assertEquals(2, e.fetchedCount)
            assertEquals(10, e.storedCount)
        }
        coVerify(exactly = 1) { repository.fetchFromEastmoney("000001") }
        coVerify(exactly = 1) { repository.fetchFromSina("000001", "sz") }
    }

    // ------------------------------------------------------------------
    // P3 复查补缺：扶摇并入分支（此前零覆盖）
    // ------------------------------------------------------------------

    @Test
    fun `基金新浪少_年度库空_并入扶摇凑够即提前收口不再问fhsp`() = runBlocking {
        val sina = listOf(record("2020-01-06", "1.0"), record("2021-01-08", "2.0"))
        val fuyaoRecords = listOf(
            record("2022-01-10", "3.0"),
            record("2023-01-12", "4.0"),
            record("2024-01-15", "5.0")
        )
        coEvery { repository.fetchFromSinaFund("110011", false) } returns
            SinaFundDividendResult(sina, hasSplit = false)
        coEvery { repository.fetchFromEastmoneyAnnual("110011") } returns
            AnnualDividendLookup(emptyList(), codeFound = true)
        every { repository.isFuyaoConfigured() } returns true
        coEvery { repository.fetchFromFuyao("110011", false) } returns
            FuyaoFetchOutcome.Success(fuyaoRecords)
        val outcomeRef = AtomicReference<FundDividendFetchOutcome?>(null)

        val result = repository.fetchDividendData("fund_110011", null, outcomeRef, storedAutoCount = 5)

        // 新浪 2 条 + 扶摇 3 个新日期 = 5 条，凑够库内数提前收口：fhsp 一个请求都不发
        assertEquals(5, result.size)
        assertEquals(
            listOf("2020-01-06", "2021-01-08", "2022-01-10", "2023-01-12", "2024-01-15"),
            result.map { it.exDividendDate }
        )
        coVerify(exactly = 1) { repository.fetchFromFuyao("110011", false) }
        coVerify(exactly = 0) { repository.fetchFromFundApi(any()) }
        // 提前收口走 mergedOutcome：回挂主源 verdict，记录数 = 并集
        assertEquals(FundDividendPageVerdict.HAS_RECORDS, outcomeRef.get()?.verdict)
        assertEquals(5, outcomeRef.get()?.records?.size)
    }

    // ------------------------------------------------------------------
    // P3 复查补缺：early-stop 时 mergedOutcome 的拆分标记传播
    // ------------------------------------------------------------------

    @Test
    fun `基金early_stop时mergedOutcome传播hasSplit与splitDate`() = runBlocking {
        val sina = listOf(
            record("2020-01-06", "1.0"),
            record("2021-01-08", "2.0"),
            record("2022-01-10", "3.0")
        )
        val annual = listOf(
            record("2022-01-10", "3.5"),  // 同日 → 并集只多 1 个新日期
            record("2023-01-12", "4.0")
        )
        coEvery { repository.fetchFromSinaFund("110011", false) } returns
            SinaFundDividendResult(sina, hasSplit = true, splitDate = "2021-06-01")
        coEvery { repository.fetchFromEastmoneyAnnual("110011") } returns
            AnnualDividendLookup(annual, codeFound = true)
        val outcomeRef = AtomicReference<FundDividendFetchOutcome?>(null)

        // 并集 = 3 + 2 - 1 同日 = 4 条，凑够 storedAutoCount=4 提前收口（不问 fhsp/扶摇）
        repository.fetchDividendData("fund_110011", null, outcomeRef, storedAutoCount = 4)

        // mergedOutcome 必须带上主源（新浪）的拆分事实：置位标记与折算日簿记全靠它
        assertEquals(true, outcomeRef.get()?.hasSplit)
        assertEquals("2021-06-01", outcomeRef.get()?.splitDate)
        coVerify(exactly = 0) { repository.fetchFromFundApi(any()) }
        coVerify(exactly = 0) { repository.fetchFromFuyao(any(), any()) }
    }

    // ------------------------------------------------------------------
    // P2-5a：兜底穷尽防抖标记
    // ------------------------------------------------------------------

    @Test
    fun `基金穷尽后24h内再shortfall_按不shortfall处理零兜底请求`() = runBlocking {
        val sina = listOf(record("2020-01-06", "1.0"), record("2021-01-08", "2.0"))
        coEvery { repository.fetchFromSinaFund("110011", false) } returns
            SinaFundDividendResult(sina, hasSplit = false)

        // fake 时间：1 小时前刚穷尽过（24h 防抖窗内）
        try {
            repository.fetchDividendData(
                "fund_110011", null, null, storedAutoCount = 38,
                shortfallExhaustedAt = System.currentTimeMillis() - 3_600_000L
            )
            fail("防抖窗内跳过兜底后主源 2 条仍少于库内 38 条，必须报失败而不是返回残缺结果")
        } catch (e: DividendIncompleteFetchException) {
            assertEquals(2, e.fetchedCount)
            assertEquals(38, e.storedCount)
        }

        // 窗内不再重发兜底请求：年度库/扶摇/fhsp 一个都不问
        coVerify(exactly = 0) { repository.fetchFromEastmoneyAnnual(any()) }
        coVerify(exactly = 0) { repository.fetchFromFuyao(any(), any()) }
        coVerify(exactly = 0) { repository.fetchFromFundApi(any()) }
    }

    @Test
    fun `基金防抖窗过期_兜底恢复发起`() = runBlocking {
        val sina = listOf(record("2020-01-06", "1.0"), record("2021-01-08", "2.0"))
        coEvery { repository.fetchFromSinaFund("110011", false) } returns
            SinaFundDividendResult(sina, hasSplit = false)
        coEvery { repository.fetchFromEastmoneyAnnual("110011") } returns
            AnnualDividendLookup(emptyList(), codeFound = true)
        coEvery { repository.fetchFromFundApi("110011") } returns outcome(sina)

        try {
            repository.fetchDividendData(
                "fund_110011", null, null, storedAutoCount = 38,
                // fake 时间：刚好越过 24h 窗（或时钟回拨导致的未来时间戳同理）→ 窗过期
                shortfallExhaustedAt = System.currentTimeMillis() - SHORTFALL_RETRY_BACKOFF_MS - 1
            )
            fail("兜底问完仍 2 条 < 库内 38 条，必须报失败")
        } catch (e: DividendIncompleteFetchException) {
            assertEquals(2, e.fetchedCount)
            assertEquals(38, e.storedCount)
        }

        // 过期后允许再试：年度库兜底重新发起
        coVerify(exactly = 1) { repository.fetchFromEastmoneyAnnual("110011") }
    }

    // ------------------------------------------------------------------
    // P3 复查补缺：股票路径东财逐条异常
    // ------------------------------------------------------------------

    @Test
    fun `股票东财逐条未应答_兜底后仍不足库内_按抓取不完整失败`() = runBlocking {
        val prefetched = listOf(record("2020-06-01", "1.0"), record("2021-06-01", "2.0"))
        coEvery { repository.fetchFromEastmoney("000001") } throws
            DividendSourceUnavailableException("东财限流")
        // 逐条东财挂了之后仍不足 → 照常问新浪（返回空 = 没有新增）
        coEvery { repository.fetchFromSina("000001", "sz") } returns emptyList()

        try {
            repository.fetchDividendData(
                "sz000001",
                mapOf("sz000001" to prefetched),
                storedAutoCount = 10
            )
            fail("兜底后仍 2 条 < 库内 10 条，必须报失败而不是返回残缺结果")
        } catch (e: DividendIncompleteFetchException) {
            assertEquals(2, e.fetchedCount)
            assertEquals(10, e.storedCount)
        }
        coVerify(exactly = 1) { repository.fetchFromEastmoney("000001") }
        coVerify(exactly = 1) { repository.fetchFromSina("000001", "sz") }
    }

    @Test
    fun `基金主源不少于库内_瀑布短路照旧_零额外请求`() = runBlocking {
        val sina = (1..5).map { record("202$it-01-06", "$it.0") }
        coEvery { repository.fetchFromSinaFund("110011", false) } returns
            SinaFundDividendResult(sina, hasSplit = false)

        val result = repository.fetchDividendData("fund_110011", null, null, storedAutoCount = 5)

        assertEquals(sina, result)
        // 用可数的桩断言：判定不命中时后续源一个都不问
        coVerify(exactly = 0) { repository.fetchFromEastmoneyAnnual(any()) }
        coVerify(exactly = 0) { repository.fetchFromFundApi(any()) }
        coVerify(exactly = 0) { repository.fetchFromFuyao(any(), any()) }
    }

    @Test
    fun `基金默认不传库内数_行为与从前一致`() = runBlocking {
        val sina = listOf(record("2020-01-06", "1.0"))
        coEvery { repository.fetchFromSinaFund("110011", false) } returns
            SinaFundDividendResult(sina, hasSplit = false)

        val result = repository.fetchDividendData("fund_110011", null)

        assertEquals(sina, result)
        coVerify(exactly = 0) { repository.fetchFromEastmoneyAnnual(any()) }
        coVerify(exactly = 0) { repository.fetchFromFundApi(any()) }
    }

    // ------------------------------------------------------------------
    // 股票路径：东财批量预取 shortfall
    // ------------------------------------------------------------------

    @Test
    fun `股票批量预取少于库内_逐条东财补抓合并_凑够即不再问新浪`() = runBlocking {
        val prefetched = listOf(record("2020-06-01", "1.0"), record("2021-06-01", "2.0"))
        val perStock = prefetched.take(1) + listOf(
            record("2020-06-01", "1.2"),  // 同日 → 金额以逐条源为准
            record("2022-06-01", "3.0")
        ) + listOf("2017", "2018", "2019", "2023", "2024", "2025", "2026")
            .map { record("$it-06-01", "4.0") }
        // perStock: 1 条同日重叠 + 8 个新日期 = 9 个不同日期（并集加上主源的 2021 恰好 10 条）
        assertEquals(9, perStock.map { it.exDividendDate }.distinct().size)
        coEvery { repository.fetchFromEastmoney("000001") } returns perStock

        val result = repository.fetchDividendData(
            "sz000001",
            mapOf("sz000001" to prefetched),
            storedAutoCount = 10
        )

        // 并集凑够库内数（10 >= 10）→ 新浪兜底不发
        assertEquals(10, result.size)
        assertEquals("1.2", result.first { it.exDividendDate == "2020-06-01" }.dividendPerShare)
        coVerify(exactly = 1) { repository.fetchFromEastmoney("000001") }
        coVerify(exactly = 0) { repository.fetchFromSina(any(), any()) }
    }

    @Test
    fun `股票逐条补抓仍不足_再问新浪股票源合并`() = runBlocking {
        val prefetched = listOf(record("2020-06-01", "1.0"), record("2021-06-01", "2.0"))
        val perStock = listOf(record("2021-06-01", "2.2"), record("2022-06-01", "3.0"))
        val sinaRecords = (3..9).map { record("20$it-06-01", "$it.0") }
        coEvery { repository.fetchFromEastmoney("000001") } returns perStock
        coEvery { repository.fetchFromSina("000001", "sz") } returns sinaRecords

        val result = repository.fetchDividendData(
            "sz000001",
            mapOf("sz000001" to prefetched),
            storedAutoCount = 10
        )

        // 批量 2 + 逐条 1 新日期 + 新浪 7 新日期 = 10 条，凑够库内数
        assertEquals(10, result.size)
        coVerify(exactly = 1) { repository.fetchFromEastmoney("000001") }
        coVerify(exactly = 1) { repository.fetchFromSina("000001", "sz") }
    }

    @Test
    fun `股票批量预取不少于库内_直接短路返回零额外请求`() = runBlocking {
        val prefetched = listOf(record("2020-06-01", "1.0"), record("2021-06-01", "2.0"))

        val result = repository.fetchDividendData(
            "sz000001",
            mapOf("sz000001" to prefetched),
            storedAutoCount = 2
        )

        assertEquals(prefetched, result)
        coVerify(exactly = 0) { repository.fetchFromEastmoney(any()) }
        coVerify(exactly = 0) { repository.fetchFromSina(any(), any()) }
    }

    @Test
    fun `股票不传库内数_批量短路行为与从前一致`() = runBlocking {
        val prefetched = listOf(record("2020-06-01", "1.0"))

        val result = repository.fetchDividendData(
            "sz000001",
            mapOf("sz000001" to prefetched)
        )

        assertEquals(prefetched, result)
        coVerify(exactly = 0) { repository.fetchFromEastmoney(any()) }
        coVerify(exactly = 0) { repository.fetchFromSina(any(), any()) }
    }

    // ------------------------------------------------------------------
    // 合并口径本身（同日收敛不产生重复日）
    // ------------------------------------------------------------------

    @Test
    fun `并集合并_同日收敛不产生重复日`() {
        val primary = listOf(record("2020-01-06", "1.0"))
        val incoming = listOf(record("2020-01-06", "9.9"), record("2021-01-06", "2.0"))
        val merged = mergeDividendRecords(primary, incoming)
        assertEquals(2, merged.size)
        assertEquals("9.9", merged.first { it.exDividendDate == "2020-01-06" }.dividendPerShare)
    }
}
