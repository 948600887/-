package com.example.stockdiary.ui.viewmodels

import androidx.lifecycle.viewModelScope
import com.example.stockdiary.common.Result
import com.example.stockdiary.data.repository.AssetRepository
import com.example.stockdiary.database.Asset
import com.example.stockdiary.database.AssetType
import com.example.stockdiary.network.FundHoldingLoader
import com.example.stockdiary.network.FundHoldingParser
import com.example.stockdiary.network.QdiiFundHoldings
import com.example.stockdiary.network.QdiiFundHoldingsLoader
import com.example.stockdiary.network.QdiiUnderlyingFund
import com.example.stockdiary.data.price.ExchangeRateManager
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * QDII 基金中基金一层基金穿透（VM 接入）：
 * 持仓快照是 QDII-FOF 形态时，自动补季报底层基金，并把已核验的境内 ETF
 * 继续走持仓源穿透到股票；普通基金不触发这条链路。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PortfolioLookthroughQdiiViewModelTest {

    private var vm: PortfolioLookthroughViewModel? = null

    @Before
    fun setUp() {
        ExchangeRateManager.resetForTesting()
    }

    @After
    fun tearDown() {
        runBlocking {
            withTimeoutOrNull(5_000) {
                vm?.viewModelScope?.coroutineContext?.job?.children?.forEach { it.join() }
            }
        }
        vm = null
        Dispatchers.resetMain()
        ExchangeRateManager.resetForTesting()
    }

    private fun qdiiSnapshot() = FundHoldingParser.Snapshot(
        fundCode = "501225",
        reportDate = "",
        stocks = emptyList(),
        bondCount = 0,
        fofCount = 0,
        fundType = "QDII-普通股票",
        fundInvestmentPercent = 93.73,
        source = FundHoldingParser.SOURCE_ARCHIVE_FULL,
        fetchedAt = 100L
    )

    private fun etfSnapshot() = FundHoldingParser.Snapshot(
        fundCode = "159560",
        reportDate = "2026-09-30",
        stocks = listOf(
            FundHoldingParser.StockHolding(
                code = "688981",
                name = "中芯国际",
                ratioPercent = 10.0,
                exchange = "1",
                indexCode = "",
                industry = "半导体"
            )
        ),
        bondCount = 0,
        fofCount = 0,
        coveragePercent = 10.0,
        source = FundHoldingParser.SOURCE_MOBILE,
        fetchedAt = 100L
    )

    @Test
    fun `QDII基金自动补季报底层基金并穿透境内ETF到股票`() = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        val asset = Asset(
            id = 1,
            name = "景顺长城全球半导体芯片(QDII-LOF)",
            type = AssetType.FUND,
            symbol = "sh501225",
            account = "测试账户",
            balance = 100.0,
            currentPrice = 10.0,
            currency = "CNY"
        )
        val repository = mockk<AssetRepository>()
        every { repository.getAllAssets() } returns flowOf(listOf(asset))

        val holdingCalls = mutableListOf<String>()
        val holdingLoader = object : FundHoldingLoader {
            override suspend fun getHoldings(
                fundCode: String,
                forceRefresh: Boolean,
                cacheOnly: Boolean
            ): Result<FundHoldingParser.Snapshot> {
                holdingCalls += "$fundCode|force=$forceRefresh|cacheOnly=$cacheOnly"
                val snapshot = when {
                    fundCode.endsWith("501225") -> qdiiSnapshot()
                    fundCode.endsWith("159560") -> etfSnapshot()
                    else -> null
                }
                return if (snapshot != null) {
                    Result.success(snapshot)
                } else {
                    Result.failure("无快照 $fundCode")
                }
            }

            override fun lastAttemptAt(fundCode: String): Long = 0L
        }
        var qdiiFetchCalls = 0
        var qdiiCacheOnlyCalls = 0
        val qdiiLoader = object : QdiiFundHoldingsLoader {
            override suspend fun getHoldings(
                fundCode: String,
                forceRefresh: Boolean,
                cacheOnly: Boolean
            ): Result<QdiiFundHoldings> {
                if (cacheOnly) {
                    qdiiCacheOnlyCalls++
                    return Result.failure("未命中")
                }
                qdiiFetchCalls++
                return Result.success(
                    QdiiFundHoldings(
                        fundCode = "501225",
                        reportDate = "2026-09-30",
                        funds = listOf(
                            QdiiUnderlyingFund(
                                name = "景顺长城中证芯片产业ETF",
                                ratioPercent = 6.64,
                                fundType = "股票型",
                                manager = "景顺长城基金"
                            )
                        ),
                        fetchedAt = 200L
                    )
                )
            }
        }

        val vm = PortfolioLookthroughViewModel(
            repository,
            holdingLoader,
            qdiiLoader,
            calculationDispatcher = Dispatchers.Unconfined
        ).also { vm = it }
        vm.onEnter()
        advanceUntilIdle()

        val result = vm.uiState.value.result
        assertEquals(1, result.qdiiLookthroughs.size)
        val lookthrough = result.qdiiLookthroughs.single()
        assertEquals("sh501225", lookthrough.fundKey)
        assertEquals(1, lookthrough.domesticPenetratedCount)
        assertTrue(lookthrough.funds.single().penetratedToStocks)
        val stock = result.exposures.first { it.key == "sh688981" }
        assertEquals("市值 1000 × 6.64% × 10% = 6.64", 6.64, stock.totalExposureCny, 1e-6)
        assertTrue(stock.sources.single().penetrationNote.orEmpty().contains("经 QDII 底层基金"))
        assertEquals(1, qdiiFetchCalls)
        assertTrue("首屏应先尝试读缓存", qdiiCacheOnlyCalls >= 1)
        assertTrue(
            "境内 ETF 应走持仓源取数",
            holdingCalls.any { it == "159560|force=false|cacheOnly=false" }
        )
    }
}
