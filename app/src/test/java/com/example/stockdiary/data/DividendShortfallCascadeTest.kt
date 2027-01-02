package com.example.stockdiary.data

import android.content.Context
import com.example.stockdiary.data.dividend.DividendRecord
import com.example.stockdiary.data.repository.DividendRepository
import com.example.stockdiary.data.repository.DividendSourceUnavailableException
import com.example.stockdiary.data.repository.mergeDividendRecords
import com.example.stockdiary.data.repository.shouldReplaceRecordsOnFullRefresh
import com.example.stockdiary.network.AnnualDividendLookup
import com.example.stockdiary.network.FundDividendFetchOutcome
import com.example.stockdiary.network.FundDividendPageVerdict
import com.example.stockdiary.network.SinaFundDividendResult
import com.example.stockdiary.network.SourceIdentity
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.spyk
import io.mockk.unmockkAll
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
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
 * - 兜底源也拿不到更多 → 并集照常返回，且条数 < 库内时 writer 走既有
 *   「只 upsert 不删库」防线（shouldReplaceRecordsOnFullRefresh == false）。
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
    fun `基金兜底源也拿不到更多_返回并集且writer保持只补不删`() = runBlocking {
        val sina = (1..5).map { record("202$it-01-06", "$it.0") }
        coEvery { repository.fetchFromSinaFund("110011", false) } returns
            SinaFundDividendResult(sina, hasSplit = false)
        coEvery { repository.fetchFromEastmoneyAnnual("110011") } returns
            AnnualDividendLookup(emptyList(), codeFound = true)
        coEvery { repository.fetchFromFundApi("110011") } returns outcome(sina)

        val result = repository.fetchDividendData("fund_110011", null, null, storedAutoCount = 38)

        // 兜底源没有新增 → 并集 = 主源 5 条，照常返回（不抛未应答）
        assertEquals(5, result.size)
        coVerify(exactly = 1) { repository.fetchFromEastmoneyAnnual("110011") }
        coVerify(exactly = 1) { repository.fetchFromFundApi("110011") }
        // writer 防线核对：并集仍少于库内 → 只 upsert 不删库（漏掉的行至少被并集补进来，
        // 剩余差额留待后续源完整应答纠正，绝不会被残缺结果洗库）
        assertFalse(shouldReplaceRecordsOnFullRefresh(existingAutoRecordCount = 38, incomingValidRecordCount = result.size))
    }

    @Test
    fun `基金fhsp未应答_已合并的并集仍须返回而非抛未应答`() = runBlocking {
        val sina = (1..3).map { record("202$it-01-06", "$it.0") }
        val annual = listOf(record("2024-01-06", "4.0"))
        coEvery { repository.fetchFromSinaFund("110011", false) } returns
            SinaFundDividendResult(sina, hasSplit = false)
        coEvery { repository.fetchFromEastmoneyAnnual("110011") } returns
            AnnualDividendLookup(annual, codeFound = true)
        coEvery { repository.fetchFromFundApi("110011") } throws
            DividendSourceUnavailableException("fhsp 限流")

        val result = repository.fetchDividendData("fund_110011", null, null, storedAutoCount = 38)

        // 最后一道源未应答时，不能把主源+年度库的并集整个丢掉重抓
        assertEquals(4, result.size)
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
