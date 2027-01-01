package com.example.stockdiary.ui.viewmodels

import com.example.stockdiary.data.repository.AssetRepository
import com.example.stockdiary.data.repository.DividendRepository
import com.example.stockdiary.data.sync.PriceSyncCoordinator
import com.example.stockdiary.database.Asset
import com.example.stockdiary.database.AssetType
import com.example.stockdiary.di.AppContainer
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.slot
import io.mockk.unmockkObject
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test

/**
 * AssetDetailViewModel 单测，聚焦 [AssetDetailViewModel.adjustPosition] 的三分支路由：
 * - delta>0  -> addOrUpdateStockAsset（加仓）
 * - delta<0  -> sellStockAsset（减仓）
 * - delta==0 -> updateAsset（只改成本价，不再误走减仓写零流水）
 *
 * 注意：adjustPosition 与 getAssetById 都是 suspend，调用与录桩都需 coroutine 上下文。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AssetDetailViewModelTest {

    companion object {
        private val mainDispatcher = UnconfinedTestDispatcher()

        @BeforeClass
        @JvmStatic
        fun setupMain() {
            Dispatchers.setMain(mainDispatcher)
        }

        @AfterClass
        @JvmStatic
        fun resetMainDispatcher() {
            Dispatchers.resetMain()
        }
    }

    private val assetRepo = mockk<AssetRepository>(relaxed = true)
    private val divRepo = mockk<DividendRepository>(relaxed = true)
    private val container = mockk<AppContainer>(relaxed = true)

    private fun buildVm(assetId: Long = 1L, current: Asset? = null): AssetDetailViewModel {
        every { container.assetRepository } returns assetRepo
        every { container.dividendRepository } returns divRepo
        every { container.applicationContext } returns mockk(relaxed = true)
        if (current != null) {
            // getAssetById 是 suspend，录桩要用 coEvery（every 的录制 lambda 不在 coroutine 中）
            coEvery { assetRepo.getAssetById(assetId) } returns current
        }
        return AssetDetailViewModel(assetRepo, divRepo, mockk(relaxed = true), assetId).also {
            // P3-13：VM 的 init 不再自动加载（加载入口收口到页面 LaunchedEffect），
            // 测试里用同样的入口把首屏数据读进 state（Main 是 UnconfinedTestDispatcher，立即跑完）。
            it.loadAssetData()
        }
    }

    private val current = Asset(
        id = 1,
        name = "茅台",
        type = AssetType.STOCK,
        symbol = "sh600519",
        account = "a",
        balance = 100.0,
        purchasePrice = 1000.0,
        currentPrice = 1100.0
    )

    @Test
    fun `delta 大于 0 走加仓 addOrUpdateStockAsset`() {
        val vm = buildVm(current = current)
        val updated = current.copy(balance = 150.0, purchasePrice = 1050.0) // delta = +50

        runBlocking { vm.adjustPosition(updated, 1100.0) }

        val balanceSlot = slot<Double>()
        val priceSlot = slot<Double>()
        coVerify {
            assetRepo.addOrUpdateStockAsset(
                any(), any(), capture(balanceSlot), capture(priceSlot),
                any(), any(), any(), any(), any(), any(), any(), any()
            )
        }
        // 加仓数量必须是增量 delta，而不是新余额
        assertEquals(50.0, balanceSlot.captured, 0.0001)
        assertEquals("成交价必须原样传给仓储用于加权成本和流水", 1100.0, priceSlot.captured, 0.0001)
        coVerify(exactly = 0) { assetRepo.sellStockAsset(any(), any(), any(), any()) }
        coVerify(exactly = 0) { assetRepo.updateAsset(any()) }
    }

    @Test
    fun `加仓显式填价走用户输入价写流水与成本`() {
        val vm = buildVm(current = current)
        val updated = current.copy(balance = 150.0, purchasePrice = 1066.67) // delta = +50

        runBlocking { vm.adjustPosition(updated, 1200.0) }

        coVerify {
            assetRepo.addOrUpdateStockAsset(
                any(), any(), eq(50.0), eq(1200.0),
                any(), any(), any(), any(), any(), any(), any(), any()
            )
        }
    }

    @Test
    fun `delta 小于 0 走减仓 sellStockAsset`() {
        val vm = buildVm(current = current)
        val updated = current.copy(balance = 80.0) // delta = -20

        runBlocking { vm.adjustPosition(updated, 1100.0) }

        coVerify { assetRepo.sellStockAsset(eq(current), eq(20.0), eq(0.0), eq(1100.0)) }
        coVerify(exactly = 0) { assetRepo.addOrUpdateStockAsset(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) }
        coVerify(exactly = 0) { assetRepo.updateAsset(any()) }
    }

    @Test
    fun `减仓显式填价走用户输入价不再落库 currentPrice`() {
        val vm = buildVm(current = current)
        val updated = current.copy(balance = 80.0)

        runBlocking { vm.adjustPosition(updated, 1234.5) }

        coVerify { assetRepo.sellStockAsset(eq(current), eq(20.0), eq(0.0), eq(1234.5)) }
    }

    @Test
    fun `delta 等于 0 只改成本价走 updateAsset`() {
        val vm = buildVm(current = current)
        val updated = current.copy(purchasePrice = 1234.0) // balance 不变，只改成本

        runBlocking { vm.adjustPosition(updated, 1100.0) }

        coVerify { assetRepo.updateAsset(eq(updated)) }
        coVerify(exactly = 0) { assetRepo.addOrUpdateStockAsset(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) }
        coVerify(exactly = 0) { assetRepo.sellStockAsset(any(), any(), any(), any()) }
    }

    @Test
    fun `当前资产为空时 adjustPosition 直接返回不崩溃`() {
        // 不传 current：buildVm 里 loadAssetData 后 getAssetById 返回 null，uiState.asset 为空
        coEvery { assetRepo.getAssetById(any()) } returns null
        val vm = buildVm()

        runBlocking { vm.adjustPosition(current.copy(balance = 150.0), 1100.0) }

        coVerify(exactly = 0) { assetRepo.addOrUpdateStockAsset(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) }
        coVerify(exactly = 0) { assetRepo.sellStockAsset(any(), any(), any(), any()) }
        coVerify(exactly = 0) { assetRepo.updateAsset(any()) }
    }

    @Test
    fun `P2-08 错误页重试先切回 loading 并清错误文案_等待期间可见进度`() = runBlocking {
        coEvery { assetRepo.getAssetById(1L) } throws IllegalStateException("db down")
        val vm = buildVm()
        assertNull("加载失败时不应有资产", vm.uiState.value.asset)
        assertEquals("加载失败，请稍后重试", vm.uiState.value.errorMessage)
        assertFalse(vm.uiState.value.isLoading)

        // 重试：这一次读库挂起，模拟错误页点「重试」后的等待期
        val gate = CompletableDeferred<Unit>()
        coEvery { assetRepo.getAssetById(1L) } coAnswers {
            gate.await()
            current
        }
        vm.loadAssetData()
        assertTrue("重试等待期必须置 isLoading，否则按钮点了没有任何反馈", vm.uiState.value.isLoading)
        assertNull("重试开始时应先清掉旧错误文案", vm.uiState.value.errorMessage)

        gate.complete(Unit)
        assertTrue(
            "重试成功后应回到有资产、无错误、非 loading",
            waitUntil {
                vm.uiState.value.asset == current &&
                    vm.uiState.value.errorMessage == null &&
                    !vm.uiState.value.isLoading
            }
        )
    }

    private fun waitUntil(timeoutMs: Long = 2000, cond: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (cond()) return true
            Thread.sleep(5)
        }
        return cond()
    }

    @Test
    fun `R02 刷新同步失败写 refreshError 且等加载完成才写_不占用页面级 errorMessage`() = runBlocking {
        val vm = buildVm(current = current)
        mockkObject(PriceSyncCoordinator)
        try {
            coEvery { PriceSyncCoordinator.sync(any(), any(), any()) } throws RuntimeException("network down")
            // refreshData 里的加载先挂起，确认同步错误不会提前写进去再被加载清掉
            val gate = CompletableDeferred<Unit>()
            coEvery { assetRepo.getAssetById(1L) } coAnswers {
                gate.await()
                current
            }

            vm.refreshData()
            Thread.sleep(50)
            assertNull("加载未完成前不能先写 refreshError（否则会被随后的加载清掉）", vm.uiState.value.refreshError)
            assertNull("同步失败不得占用页面级 errorMessage（会把整页换成错误页）", vm.uiState.value.errorMessage)

            gate.complete(Unit)
            assertTrue(
                "加载完成后应写入刷新失败提示",
                waitUntil { vm.uiState.value.refreshError != null && !vm.uiState.value.isRefreshing }
            )
            assertEquals("价格同步失败: network down", vm.uiState.value.refreshError)
            assertNull("同步失败后页面级 errorMessage 仍应为空", vm.uiState.value.errorMessage)
            assertEquals("资产内容应仍保留", current, vm.uiState.value.asset)
            assertFalse(vm.uiState.value.isRefreshing)
        } finally {
            unmockkObject(PriceSyncCoordinator)
        }
    }
}
