package com.example.stockdiary.ui.viewmodels

import com.example.stockdiary.data.importer.BrokerageImportService
import com.example.stockdiary.data.importer.HoldingSnapshotService
import com.example.stockdiary.data.importer.ImageTextRecognizer
import com.example.stockdiary.data.repository.AssetRepository
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.unmockkAll
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * ImportWizardViewModel 公共基类与两个零引用具体 VM 的构造/状态初始化用例。
 *
 * 只验证纯状态机与协程模板，不启动 OCR / 网络 / 真机。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ImportWizardViewModelTest {

    companion object {
        private val mainDispatcher = UnconfinedTestDispatcher()

        @BeforeClass
        @JvmStatic
        fun setUpMain() {
            Dispatchers.setMain(mainDispatcher)
        }

        @AfterClass
        @JvmStatic
        fun tearDownMain() {
            Dispatchers.resetMain()
        }
    }

    @After
    fun tearDown() {
        unmockkAll()
    }

    /** 纯测试子类：只暴露基类受保护 API。 */
    private class TestWizardVm(initial: Int = 0) : ImportWizardViewModel<Int>(initial) {
        fun set(value: Int) = updateState { value }
        fun runIo(
            onError: (Exception) -> Unit = {},
            onCancel: () -> Unit = {},
            block: suspend () -> Unit
        ) = launchIo(
            logTag = "TestWizard",
            logMessage = { e -> "failed: ${e.message}" },
            onError = onError,
            onCancel = onCancel,
            block = block
        )
        suspend fun knownAccounts(repo: AssetRepository): List<String> = loadKnownAccounts(repo)
        fun cancel() = cancelActiveJob()
    }

    @Test
    fun `基类状态流以初始状态启动并可更新`() {
        val vm = TestWizardVm(initial = 42)
        assertEquals(42, vm.uiState.value)

        vm.set(7)
        assertEquals(7, vm.uiState.value)
    }

    private fun waitUntil(timeoutMs: Long = 3000, cond: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (cond()) return true
            Thread.sleep(5)
        }
        return cond()
    }

    @Test
    fun `launchIo 普通异常写日志并回调 onError 不穿透`() {
        val vm = TestWizardVm()
        val errors = mutableListOf<Exception>()

        vm.runIo(onError = { errors += it }) { throw IOException("parse boom") }

        assertTrue("onError 应在 IO 线程回调", waitUntil { errors.isNotEmpty() })
        assertEquals("parse boom", errors.single().message)
    }

    @Test
    fun `launchIo 取消时先复位再原样重抛`() {
        val vm = TestWizardVm()
        var cancelled = 0
        val errors = mutableListOf<Exception>()

        vm.runIo(onError = { errors += it }, onCancel = { cancelled++ }) {
            throw CancellationException("cancelled")
        }

        assertTrue("onCancel 应复位进度态", waitUntil { cancelled == 1 })
        assertTrue("取消不得落入 onError", errors.isEmpty())
    }

    @Test
    fun `launchIo 新任务取消旧任务且旧任务回调按代际作废`() {
        val vm = TestWizardVm()
        val started = CountDownLatch(1)
        val secondDone = CountDownLatch(1)
        val events = mutableListOf<String>()

        vm.runIo(onCancel = { events += "first-cancel" }, onError = { events += "first-error" }) {
            started.countDown()
            awaitCancellation()
        }
        assertTrue(started.await(3, TimeUnit.SECONDS))

        // 启动第二轮：cancelActiveJob 先递增代际再取消旧任务
        vm.runIo(onCancel = { events += "second-cancel" }) {
            events += "second-body"
            secondDone.countDown()
        }
        assertTrue(secondDone.await(3, TimeUnit.SECONDS))
        // 给旧任务取消回调一点时间；若代际作废失效会记录 first-cancel
        Thread.sleep(100)

        assertFalse("旧协程被取消后不得再触发 onCancel/onError", events.any { it.startsWith("first-") })
        assertTrue(events.contains("second-body"))
    }

    @Test
    fun `loadKnownAccounts 读取并过滤空白账户名`() {
        val repo = mockk<AssetRepository>()
        coEvery { repo.getAllAccounts() } returns listOf("默认", " ", "币安", "")
        val vm = TestWizardVm()

        val accounts = kotlinx.coroutines.runBlocking { vm.knownAccounts(repo) }

        assertEquals(listOf("默认", "币安"), accounts)
    }

    @Test
    fun `loadKnownAccounts 查询异常降级为空列表不穿透`() {
        val repo = mockk<AssetRepository>()
        coEvery { repo.getAllAccounts() } throws IOException("db locked")
        val vm = TestWizardVm()

        val accounts = kotlinx.coroutines.runBlocking { vm.knownAccounts(repo) }

        assertTrue(accounts.isEmpty())
    }

    @Test
    fun `ImportBrokerageViewModel 状态初始化默认值`() {
        val service = mockk<BrokerageImportService>()
        val vm = ImportBrokerageViewModel(service)

        val state = vm.uiState.value
        assertEquals(ImportBrokerageViewModel.Step.SELECT_FILE, state.step)
        assertEquals("GBK", state.charsetName)
        assertEquals(null, state.error)
        assertTrue(state.transactions.isEmpty())
        assertTrue(state.suggestions.isEmpty())
        assertFalse(state.committing)
        assertTrue(vm.supportedCharsets.isNotEmpty())
        assertEquals(9, vm.mappingFields.size)
    }

    @Test
    fun `HoldingSnapshotViewModel 构造后预填已知账户并保持初始步骤`() {
        val context = mockk<android.content.Context>()
        val repository = mockk<AssetRepository>()
        val service = mockk<HoldingSnapshotService>()
        val recognizer = mockk<ImageTextRecognizer>()
        coEvery { repository.getAllAccounts() } returns listOf("默认账户", " ", "币安账户")

        val vm = HoldingSnapshotViewModel(
            context = context,
            repository = repository,
            service = service,
            recognizer = recognizer,
            source = HoldingSnapshotViewModel.Source.STOCK_SNAPSHOT
        )

        assertTrue(waitUntil { vm.uiState.value.knownAccounts.isNotEmpty() })
        val state = vm.uiState.value
        assertEquals(HoldingSnapshotViewModel.Step.SELECT_IMAGE, state.step)
        assertEquals(listOf("默认账户", "币安账户"), state.knownAccounts)
        assertEquals("默认账户", state.account)
        assertFalse(state.recognizing)
        assertFalse(state.syncing)
    }

    @Test
    fun `HoldingSnapshotViewModel 账户回填较晚时仍能先进入初始状态`() {
        val repository = mockk<AssetRepository>()
        val gate = CompletableDeferred<Unit>()
        coEvery { repository.getAllAccounts() } coAnswers {
            gate.await()
            listOf("默认账户")
        }
        val vm = HoldingSnapshotViewModel(
            context = mockk(),
            repository = repository,
            service = mockk(),
            recognizer = mockk(),
            source = HoldingSnapshotViewModel.Source.FUND_EXPORT
        )
        // 初始 account 为空，后台回填尚未完成时直接断言步骤与来源态可用
        assertEquals(HoldingSnapshotViewModel.Step.SELECT_IMAGE, vm.uiState.value.step)
        gate.complete(Unit)
        assertTrue(waitUntil { vm.uiState.value.knownAccounts.isNotEmpty() })
        assertEquals("默认账户", vm.uiState.value.account)
    }
}
