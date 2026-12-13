package com.example.stockdiary.data

import android.content.Context
import com.example.stockdiary.data.dividend.DividendRecord
import com.example.stockdiary.data.repository.DividendRepository
import com.example.stockdiary.data.repository.DividendSourceUnavailableException
import com.example.stockdiary.network.AnnualDividendLookup
import com.example.stockdiary.network.FundDividendFetchOutcome
import com.example.stockdiary.network.FundDividendPageVerdict
import com.example.stockdiary.network.FuyaoFetchOutcome
import com.example.stockdiary.network.SinaFundDividendResult
import com.example.stockdiary.network.SourceIdentity
import java.util.concurrent.atomic.AtomicReference
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import io.mockk.unmockkAll
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 可转债分红路由回归（仿 [ReitDividendRoutingTest] 的 spyk 桩法）。
 *
 * 带市场前缀的可转债（sz127110）与场外基金号段 12xxxx 数学上重叠：
 * [com.example.stockdiary.utils.StockCodeManager.isOTCFund] 加了前缀感知之前它命中天天基金，
 * 查无此码 → 分红静默 0。修复后必须走东财批量 + 新浪股票口径；真场外基金（fund_110022）
 * 仍走天天基金，FundAPI 无数据也不做运行时猜源回退到股票源。
 *
 * 不碰 DB：[DividendRepository.fetchDividendData] 本身不读写 Room。
 */
class ConvertibleBondRoutingTest {

    private val context = mockk<Context>(relaxed = true)
    private val repository = spyk(DividendRepository.getInstance(context))

    @After
    fun tearDown() = unmockkAll()

    private fun record() = DividendRecord(
        exDividendDate = "2026-05-20",
        dividendPerShare = "1.5",
        announceDate = "2026-05-15",
        fiscalYear = "2026",
        paymentDate = "2026-05-22"
    )

    /** 天天基金源的完整结论：本用例只关心记录，页面归属按「匹配」的常规路径给出。 */
    private fun outcome(records: List<DividendRecord>) = FundDividendFetchOutcome(
        records = records,
        verdict = if (records.isEmpty()) {
            FundDividendPageVerdict.NO_DIVIDEND_DECLARED
        } else {
            FundDividendPageVerdict.HAS_RECORDS
        },
        identity = SourceIdentity.MATCH
    )

    @Test
    fun `可转债分红不触发天天基金_走东财批量加新浪`() = runBlocking {
        coEvery { repository.fetchFromSina("127110", "sz") } returns listOf(record())

        val result = repository.fetchDividendData(
            "sz127110",
            mapOf("sz127110" to emptyList())
        )

        assertEquals(listOf(record()), result)
        // 东财批量已应答空 → 不逐条重问；随后必须走新浪股票源
        coVerify(exactly = 1) { repository.fetchFromSina("127110", "sz") }
        // 核心回归：绝不能拿 127110 去问天天基金
        coVerify(exactly = 0) { repository.fetchFromFundApi(any()) }
        coVerify(exactly = 0) { repository.fetchFromFundApiForETF(any()) }
    }

    @Test
    fun `纯数字深市可转债分红也走股票源_不碰天天基金`() = runBlocking {
        // 手动录入纯数字 127110 归一后是 sz127110；这里连存量纯数字形态也一起钉住：
        // 放行 123/127/128 后 isOTCFund 为 false，绝不能回退到 FundAPI
        coEvery { repository.fetchFromSina("127110", "sz") } returns listOf(record())

        val result = repository.fetchDividendData(
            "127110",
            mapOf("127110" to emptyList())
        )

        assertEquals(listOf(record()), result)
        coVerify(exactly = 1) { repository.fetchFromSina("127110", "sz") }
        coVerify(exactly = 0) { repository.fetchFromFundApi(any()) }
        coVerify(exactly = 0) { repository.fetchFromFundApiForETF(any()) }
    }

    @Test
    fun `真场外基金分红优先走新浪基金源`() = runBlocking {
        // 39564cbd 钉死的三只真基金：fund_ 前缀与纯数字两态都不被转债放行影响。
        // 2026-12-13 起基金分红主源改为新浪基金 JSON，fhsp 降为最后一道。
        listOf("110022", "100038", "121003").forEach { code ->
            coEvery { repository.fetchFromSinaFund(code, false) } returns
                SinaFundDividendResult(listOf(record()), hasSplit = false)

            listOf("fund_$code", code).forEach { symbol ->
                assertEquals(symbol, listOf(record()), repository.fetchDividendData(symbol, null))
            }
            coVerify(exactly = 2) { repository.fetchFromSinaFund(code, false) }
        }
        coVerify(exactly = 0) { repository.fetchFromSina(any(), any()) }
        coVerify(exactly = 0) { repository.fetchFromFundApi(any()) }
        // 未配置扶摇时这一顺位必须完全不存在：零调用。
        coVerify(exactly = 0) { repository.fetchFromFuyao(any(), any()) }
    }

    @Test
    fun `新浪与年度库都没有时不回退股票源`() = runBlocking {
        // 存量被污染成 fund_127110 的条目：修数据（OtcSymbolRepair）而不是运行时换源。
        // 这里钉住「基金源没有数据也不触发股票兜底」，避免真场外基金被另一源的脏价覆盖。
        coEvery { repository.fetchFromSinaFund("127110", false) } returns
            SinaFundDividendResult(emptyList(), hasSplit = false)
        coEvery { repository.fetchFromEastmoneyAnnual("127110") } returns
            AnnualDividendLookup(emptyList(), codeFound = true)
        coEvery { repository.fetchFromFundApi("127110") } returns outcome(emptyList())

        val result = repository.fetchDividendData("fund_127110", null)

        assertEquals(emptyList<DividendRecord>(), result)
        coVerify(exactly = 1) { repository.fetchFromFundApi("127110") }
        coVerify(exactly = 0) { repository.fetchFromSina(any(), any()) }
    }

    @Test
    fun `新浪空加年度库无记录加档案存在_才给出可信空结论`() = runBlocking {
        coEvery { repository.fetchFromSinaFund("110011", false) } returns
            SinaFundDividendResult(emptyList(), hasSplit = false)
        coEvery { repository.fetchFromEastmoneyAnnual("110011") } returns
            AnnualDividendLookup(emptyList(), codeFound = false)
        coEvery { repository.fundProfileExists("110011") } returns true
        val outcomeRef = AtomicReference<FundDividendFetchOutcome?>(null)

        val result = repository.fetchDividendData("fund_110011", null, outcomeRef)

        assertEquals(emptyList<DividendRecord>(), result)
        assertEquals(true, outcomeRef.get()?.isTrustworthyEmpty)
        coVerify(exactly = 0) { repository.fetchFromFundApi(any()) }
    }

    @Test
    fun `配置扶摇且有记录_优先于fhsp`() = runBlocking {
        every { repository.isFuyaoConfigured() } returns true
        coEvery { repository.fetchFromSinaFund("110011", false) } returns
            SinaFundDividendResult(emptyList(), hasSplit = true)
        coEvery { repository.fetchFromEastmoneyAnnual("110011") } returns
            AnnualDividendLookup(emptyList(), codeFound = true)
        coEvery { repository.fetchFromFuyao("110011", false) } returns
            FuyaoFetchOutcome.Success(listOf(record()))

        val outcomeRef = AtomicReference<FundDividendFetchOutcome?>(null)
        val result = repository.fetchDividendData("fund_110011", null, outcomeRef)

        assertEquals(listOf(record()), result)
        assertEquals(true, outcomeRef.get()?.hasSplit)
        coVerify(exactly = 0) { repository.fetchFromFundApi(any()) }
    }

    @Test
    fun `扶摇空记录不能当可信空_继续落fhsp`() = runBlocking {
        every { repository.isFuyaoConfigured() } returns true
        coEvery { repository.fetchFromSinaFund("110011", false) } returns
            SinaFundDividendResult(emptyList(), hasSplit = false)
        coEvery { repository.fetchFromEastmoneyAnnual("110011") } returns
            AnnualDividendLookup(emptyList(), codeFound = true)
        coEvery { repository.fetchFromFuyao("110011", false) } returns
            FuyaoFetchOutcome.Success(emptyList())
        coEvery { repository.fetchFromFundApi("110011") } returns outcome(listOf(record()))

        val result = repository.fetchDividendData("fund_110011", null)

        assertEquals(listOf(record()), result)
        coVerify(exactly = 1) { repository.fetchFromFundApi("110011") }
    }

    @Test
    fun `扶摇未配置_零调用零提示`() = runBlocking {
        every { repository.isFuyaoConfigured() } returns false
        coEvery { repository.fetchFromSinaFund("110011", false) } returns
            SinaFundDividendResult(emptyList(), hasSplit = false)
        coEvery { repository.fetchFromEastmoneyAnnual("110011") } returns
            AnnualDividendLookup(emptyList(), codeFound = true)
        coEvery { repository.fetchFromFundApi("110011") } returns outcome(listOf(record()))

        val result = repository.fetchDividendData("fund_110011", null)

        assertEquals(listOf(record()), result)
        coVerify(exactly = 0) { repository.fetchFromFuyao(any(), any()) }
    }

    @Test
    fun `三条可信空条件缺一_不得把空结果写成结论`() = runBlocking {
        coEvery { repository.fetchFromSinaFund("110011", false) } returns
            SinaFundDividendResult(emptyList(), hasSplit = false)
        coEvery { repository.fetchFromEastmoneyAnnual("110011") } returns
            AnnualDividendLookup(emptyList(), codeFound = false)
        // 档案接口失败（未知），不能当作不存在
        coEvery { repository.fundProfileExists("110011") } returns null
        // fhsp 是 404 那种「无页面、无法确认身份」的空结论，也不可信
        coEvery { repository.fetchFromFundApi("110011") } returns FundDividendFetchOutcome(
            records = emptyList(),
            verdict = FundDividendPageVerdict.NO_DIVIDEND_DECLARED,
            identity = SourceIdentity.UNVERIFIABLE
        )

        var thrown: Throwable? = null
        try {
            repository.fetchDividendData("fund_110011", null)
        } catch (e: Throwable) {
            thrown = e
        }

        assertTrue(thrown is DividendSourceUnavailableException)
    }
}
