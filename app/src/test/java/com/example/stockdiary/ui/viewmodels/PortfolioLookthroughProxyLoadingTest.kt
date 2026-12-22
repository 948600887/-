package com.example.stockdiary.ui.viewmodels

import androidx.lifecycle.viewModelScope
import com.example.stockdiary.data.repository.AssetRepository
import com.example.stockdiary.database.Asset
import com.example.stockdiary.database.AssetType
import com.example.stockdiary.network.FundHoldingLoader
import com.example.stockdiary.network.FundHoldingParser
import com.example.stockdiary.network.Sp500ProxyApi
import com.example.stockdiary.utils.ExchangeRateManager
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * 代理权重任务被取消后 `proxyLoading` 不得残留为 true（2026-12-22）。
 *
 * 旧实现只在代理协程正常回来时把 `proxyLoading` 置 false；新一轮刷新 cancel 旧 `proxyJob`
 * 后，被取消的协程走不到那行 update，于是页面一直显示「代理权重获取中…」。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PortfolioLookthroughProxyLoadingTest {

    private var vm: PortfolioLookthroughViewModel? = null
    private var gate: CompletableDeferred<Unit>? = null

    @Before
    fun setUp() {
        ExchangeRateManager.resetForTesting()
        Sp500ProxyApi.resetForTesting()
    }

    @After
    fun tearDown() {
        gate?.complete(Unit)
        runBlocking {
            withTimeoutOrNull(5_000) {
                vm?.viewModelScope?.coroutineContext?.job?.children?.forEach { child ->
                    child.join()
                }
            }
        }
        vm = null
        gate = null
        Sp500ProxyApi.resetForTesting()
        Dispatchers.resetMain()
        ExchangeRateManager.resetForTesting()
    }

    @Test
    fun `取消旧proxyJob后proxyLoading立即复位且不再残留`() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val proxyGate = CompletableDeferred<Unit>()
        gate = proxyGate
        Sp500ProxyApi.textFetcher = {
            proxyGate.await()
            null
        }

        var assets = listOf(fundAsset(), proxyAsset())
        val repository = mockk<AssetRepository>()
        every { repository.getAllAssets() } answers { flowOf(assets) }

        val loader = object : FundHoldingLoader {
            override suspend fun getHoldings(
                fundCode: String,
                forceRefresh: Boolean,
                cacheOnly: Boolean
            ) = com.example.stockdiary.common.Result.success(
                FundHoldingParser.Snapshot(
                    fundCode = fundCode,
                    reportDate = "2026-06-30",
                    stocks = listOf(
                        FundHoldingParser.StockHolding(
                            code = "600519",
                            name = "贵州茅台",
                            ratioPercent = 9.96,
                            exchange = "1",
                            indexCode = "",
                            industry = "食品饮料"
                        )
                    ),
                    bondCount = 0,
                    fofCount = 0,
                    fetchedAt = 1_000L,
                    coveragePercent = 92.0,
                    source = FundHoldingParser.SOURCE_MOBILE
                )
            )
        }
        val vm = PortfolioLookthroughViewModel(repository, loader).also { vm = it }

        // 第一轮：缓存全新鲜无补抓，但持有 SPY → 代理任务发起并卡在下载上。
        vm.onEnter()
        advanceUntilIdle()
        assertTrue("代理权重任务应处于获取中", vm.uiState.value.proxyLoading)

        // 第二轮：把代理资产去掉再手动刷新 —— 取消旧 proxyJob 的同一时刻必须复位 proxyLoading。
        assets = listOf(fundAsset())
        vm.refresh(forceRefresh = true)
        assertFalse(
            "取消旧 proxyJob 后必须立即复位 proxyLoading，不能等被取消的协程回来",
            vm.uiState.value.proxyLoading
        )
        advanceUntilIdle()
        assertFalse("新一轮没有代理资产时也不得残留", vm.uiState.value.proxyLoading)
    }

    private fun fundAsset() = Asset(
        id = 1,
        name = "测试基金",
        type = AssetType.FUND,
        symbol = "fund_110022",
        account = "测试账户",
        balance = 100.0,
        currentPrice = 1.0,
        currency = "CNY"
    )

    private fun proxyAsset() = Asset(
        id = 2,
        name = "SPY",
        type = AssetType.CRYPTO,
        symbol = "SPY",
        account = "币安",
        balance = 1.0,
        currentPrice = 500.0,
        currency = "USD"
    )
}
