package com.example.stockdiary.data

import android.content.Context
import com.example.stockdiary.data.price.StockDataManager
import com.example.stockdiary.data.repository.AssetRepository
import com.example.stockdiary.data.repository.DividendRepository
import com.example.stockdiary.data.sync.AssetSyncManager
import com.example.stockdiary.database.Asset
import com.example.stockdiary.database.AssetType
import com.example.stockdiary.network.UnifiedPriceService
import com.example.stockdiary.network.model.AssetPrice
import com.example.stockdiary.network.model.FundData
import io.mockk.coEvery
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkAll
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Test

/**
 * 轮末源统计桶的回收（P3-03）。
 *
 * ## 为什么值得单测
 *
 * 三处 `discardSourceStats(roundId)` 原先写在 `withHeartbeat { … }` **之后**：取消
 * （退后台 / 看门狗超时 / 维护期）或异常时它们永不执行，本轮的价格源统计桶就留在
 * 进程字典里（一轮一个，直到进程结束）。现在整段包进 `try/finally`，这里两个方向都钉：
 * 1. 被取消的轮次**也要**清理（这一条在改造前必红）；
 * 2. 正常收尾时**只清一次**，且仍在「取快照」之后（先删再取会让汇总变空）。
 *
 * 测法与 [AssetSyncManagerPrefetchNonBlockingTest] 一致：全场外基金（`fund_` + OTC 代码），
 * 桩掉门面的 getPrice / 分红仓库 / 股票管理器，整条链路不碰 Room 与网络。
 */
class AssetSyncManagerSourceStatsCleanupTest {

    companion object {
        @BeforeClass
        @JvmStatic
        fun setupMain() {
            Dispatchers.setMain(Dispatchers.Unconfined)
        }

        @AfterClass
        @JvmStatic
        fun resetMainDispatcher() {
            Dispatchers.resetMain()
        }
    }

    private val context = mockk<Context>(relaxed = true)
    private val repository = mockk<AssetRepository>(relaxed = true)
    private val stockDataManager = mockk<StockDataManager>(relaxed = true)
    private val dividendRepository = mockk<DividendRepository>(relaxed = true)

    @Before
    fun setUp() {
        AssetSyncManager.resetForTesting()
        mockkObject(StockDataManager.Companion)
        every { StockDataManager.getInstance(any()) } returns stockDataManager
        every { stockDataManager.sourceStatsSnapshot(any()) } returns emptyList()
        every { stockDataManager.isNetworkAvailableNow() } returns true
        mockkObject(DividendRepository.Companion)
        every { DividendRepository.getInstance(any()) } returns dividendRepository
        mockkObject(UnifiedPriceService)
        every { UnifiedPriceService.resetSourceStats() } returns Unit
        every { UnifiedPriceService.cryptoSourceStatsSnapshot() } returns emptyList()
    }

    @After
    fun tearDown() {
        AssetSyncManager.resetForTesting()
        unmockkAll()
    }

    private fun fundAsset(symbol: String) = Asset(
        name = "基金-$symbol",
        type = AssetType.FUND,
        symbol = symbol,
        account = "默认",
        balance = 100.0
    )

    private fun fundPrice() = AssetPrice.Fund(
        FundData(code = "010001", name = "测试基金", price = 1.5, change = 0.01, changePercent = 0.67)
    )

    @Test
    fun `轮次被取消时源统计桶仍被清理`() = runBlocking {
        val priceEntered = CompletableDeferred<Unit>()
        val priceGate = CompletableDeferred<Unit>()
        coEvery { UnifiedPriceService.getPrice(any(), AssetType.FUND, any()) } coAnswers {
            priceEntered.complete(Unit)
            priceGate.await()
            Result.success(fundPrice())
        }

        val job = launch {
            AssetSyncManager.syncAllAssets(
                context, repository, listOf(fundAsset("fund_010001")), {}, forceRefresh = true
            )
        }
        withTimeout(3_000) { priceEntered.await() }
        delay(50)
        // 退后台 / 看门狗 / 维护期都会走到这里
        job.cancelAndJoin()

        verify(exactly = 1) { stockDataManager.discardSourceStats(any()) }
        verify(exactly = 1) { UnifiedPriceService.discardSourceStats(any()) }
        Unit
    }

    @Test
    fun `正常收尾只清理一次_且发生在取统计快照之后`() = runBlocking {
        coEvery { UnifiedPriceService.getPrice(any(), AssetType.FUND, any()) } returns
            Result.success(fundPrice())

        val result = AssetSyncManager.syncAllAssets(
            context, repository, listOf(fundAsset("fund_010001")), {}, forceRefresh = true
        )
        assertEquals("正常轮的统计/返回值不受 finally 影响", 1, result.successCount)

        // 先取快照、再丢桶：顺序反了（先删再取）汇总会变空，所以这里钉顺序
        coVerifyOrder {
            stockDataManager.sourceStatsSnapshot(any())
            stockDataManager.discardSourceStats(any())
        }
        verify(exactly = 1) { stockDataManager.discardSourceStats(any()) }
        verify(exactly = 1) { UnifiedPriceService.discardSourceStats(any()) }
        Unit
    }
}
