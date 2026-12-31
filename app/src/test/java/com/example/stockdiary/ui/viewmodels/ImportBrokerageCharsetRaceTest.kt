package com.example.stockdiary.ui.viewmodels

import android.net.Uri
import com.example.stockdiary.data.importer.BrokerageImportService
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test
import java.nio.charset.Charset

/**
 * P2-09（2026-12-31）回归：交割单导入切编码后立刻点「下一步」，
 * 不能拿旧编码的 parseResult 生成预览（预览乱码并可一路写库）。
 *
 * 现场：changeCharset 无进度态且不禁用下一步；applyMapping 同步读旧 parseResult 写 PREVIEW；
 * changeCharset 返回只覆盖 parseResult、不改 step 也不重算 transactions。
 * 修复：切编码同步段置 `reparsing=true`；UI 禁用下一步；applyMapping 遇到 reparsing 直接忽略；
 * launchIo 启动新 IO 前取消旧任务并作废其回调（同基类）。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ImportBrokerageCharsetRaceTest {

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

    private fun parseResult(charsetName: String) = BrokerageImportService.ParseResult(
        csv = BrokerageImportService.ParsedCsv(
            headers = listOf("日期", "代码", "名称", "方向", "数量", "价格"),
            rows = listOf(listOf("2026-01-05", "600519", "贵州茅台", "买入", "100", "1500"))
        ),
        charset = Charset.forName(charsetName),
        mapping = BrokerageImportService.ColumnMapping(
            dateCol = 0, symbolCol = 1, nameCol = 2, typeCol = 3, quantityCol = 4, priceCol = 5
        )
    )

    private fun waitUntil(timeoutMs: Long = 4000, cond: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (cond()) return true
            Thread.sleep(5)
        }
        return cond()
    }

    @Test
    fun `P2-09 切编码重解析未完成时下一步被拒绝_不拿旧解析结果生成预览`() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val service = mockk<BrokerageImportService>(relaxed = true)
        val uri: Uri = mockk(relaxed = true)
        coEvery { service.parse(uri) } returns parseResult("GBK")
        coEvery { service.reparse(uri, any()) } coAnswers {
            gate.await()
            parseResult("UTF-8")
        }

        val vm = ImportBrokerageViewModel(service)
        vm.onFileSelected(uri)
        assertTrue(
            "首次解析应落 MAPPING 并带 parseResult",
            waitUntil {
                vm.uiState.value.step == ImportBrokerageViewModel.Step.MAPPING &&
                    vm.uiState.value.parseResult != null
            }
        )

        vm.changeCharset("UTF-8")
        assertTrue("切编码后同步段应立刻置 reparsing（UI 据此禁用下一步）", vm.uiState.value.reparsing)

        // 重解析还挂在 IO 上：点「下一步」必须被忽略（既不能进预览，也不能拿旧 parseResult 跑 mapRows）
        vm.applyMapping()
        assertEquals(
            "重解析未完成时不得进入 PREVIEW",
            ImportBrokerageViewModel.Step.MAPPING,
            vm.uiState.value.step
        )
        coVerify(exactly = 0) { service.mapRows(any()) }

        gate.complete(Unit)
        assertTrue(
            "重解析完成后应清除 reparsing 并换上 UTF-8 结果",
            waitUntil { !vm.uiState.value.reparsing && vm.uiState.value.charsetName == "UTF-8" }
        )

        vm.applyMapping()
        assertTrue(
            "重解析完成后可正常进预览",
            waitUntil { vm.uiState.value.step == ImportBrokerageViewModel.Step.PREVIEW }
        )
        coVerify(exactly = 1) { service.mapRows(match { it.charset.name() == "UTF-8" }) }
    }
}
