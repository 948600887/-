package com.example.stockdiary.ui.viewmodels

import android.content.Context
import com.example.stockdiary.data.importer.BinanceCredentialsManager
import com.example.stockdiary.data.importer.BinanceImportService
import com.example.stockdiary.data.repository.AssetRepository
import io.mockk.coEvery
import io.mockk.mockk
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * 币安导入的重入守卫回归。
 *
 * ## 修的是什么
 * `fetch()` / `commit()` 原来把「进行中」标志（`fetching` / `step == COMMITTING`）放在
 * IO 协程**内部**才置位：从点击到协程被调度之间有一个窗口，极快双击会让两次调用都通过
 * 守卫——两次拉取 / 两次落库（NEW 行重复插入，持仓翻倍）。
 *
 * 修法是把占位挪到同步段（`launchIo` 之前）。本测试在**不推进任何调度**的情况下连点两次，
 * 断言底层只被调用一次：若占位仍在协程内，第二次点击会再起一个协程，计数变成 2。
 *
 * ## 调度
 * Main 用 [UnconfinedTestDispatcher]（与 ImportWizardCancellationTest 一致）；业务体在
 * `Dispatchers.IO` 真实线程上，用计数 + 有限轮询等待它落地。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class BinanceImportReentrancyTest {

    /** 暴露受保护的 `updateState` / `activeJob`，用于铺状态与收尾 */
    private class TestableBinanceVm(
        context: Context,
        repository: AssetRepository,
        service: BinanceImportService,
        credentialsManager: BinanceCredentialsManager
    ) : BinanceImportViewModel(context, repository, service, credentialsManager) {

        fun seedPreview(preview: BinanceImportService.Preview) {
            updateState { it.copy(step = Step.PREVIEW, preview = preview) }
        }

        fun seedCredentialWarning(warning: String) {
            updateState { it.copy(credentialWarning = warning) }
        }

        fun cancelJobForTest() {
            activeJob?.cancel()
        }
    }

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun newVm(
        service: BinanceImportService,
        credentialsManager: BinanceCredentialsManager = mockk(relaxed = true)
    ): TestableBinanceVm = TestableBinanceVm(
        context = mockk(relaxed = true),
        repository = mockk(relaxed = true),
        service = service,
        credentialsManager = credentialsManager
    )

    /** 实时轮询等 IO 上的协程落地（虚拟时钟推不动真实 IO 线程） */
    private fun waitUntil(timeoutMs: Long = 4000, cond: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (cond()) return true
            Thread.sleep(5)
        }
        return cond()
    }

    @Test
    fun `极快双击 fetch 只发起一次拉取`() {
        val calls = AtomicInteger()
        val service = mockk<BinanceImportService>(relaxed = true)
        coEvery { service.fetchAccount(any(), any()) } coAnswers {
            calls.incrementAndGet()
            awaitCancellation()
        }
        // init 会异步回填已存密钥：给一个哨兵值，等回填落定后再设真实 key，
        // 否则 IO 线程可能在 fetch() 之前把 apiKey 清空，使 fetch 命中空白守卫提前 return。
        val credentialsManager = mockk<BinanceCredentialsManager>(relaxed = true)
        coEvery { credentialsManager.getApiKey() } returns "PRESET_KEY"
        coEvery { credentialsManager.getApiSecret() } returns "PRESET_SECRET"
        val vm = newVm(service, credentialsManager)

        assertTrue(
            "init 异步回填密钥未完成，测试时序不可靠",
            waitUntil { vm.uiState.value.apiKey == "PRESET_KEY" }
        )
        vm.onApiKeyChange("k")
        vm.onApiSecretChange("s")

        vm.fetch()
        vm.fetch()

        assertTrue("第一次 fetch 应真正进入拉取", waitUntil { calls.get() >= 1 })
        // 给「若占位仍在协程内」的第二个协程留出落地时间
        Thread.sleep(300)
        assertEquals("双击不应发起第二次拉取（会在协程内重复请求/存密钥）", 1, calls.get())
        vm.cancelJobForTest()
    }

    @Test
    fun `极快双击 commit 只提交一次`() {
        val calls = AtomicInteger()
        val service = mockk<BinanceImportService>(relaxed = true)
        coEvery { service.commit(any(), any(), any()) } coAnswers {
            calls.incrementAndGet()
            awaitCancellation()
        }
        val vm = newVm(service)
        vm.seedPreview(BinanceImportService.Preview(items = emptyList()))

        vm.commit()
        vm.commit()

        assertTrue("第一次 commit 应真正进入落库", waitUntil { calls.get() >= 1 })
        Thread.sleep(300)
        assertEquals("双击不应提交两次（NEW 行会重复插入、持仓翻倍）", 1, calls.get())
        vm.cancelJobForTest()
    }

    @Test
    fun `reset 清掉上一轮的密钥保存告警`() {
        val vm = newVm(mockk(relaxed = true))
        vm.seedCredentialWarning("密钥没能保存到本机")

        vm.reset()

        assertNull(
            "credentialWarning 属于上一轮结论，重开弹窗不应再显示过期告警",
            vm.uiState.value.credentialWarning
        )
    }
}
