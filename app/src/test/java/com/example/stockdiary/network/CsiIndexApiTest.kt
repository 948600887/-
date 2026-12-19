package com.example.stockdiary.network

import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

/**
 * 中证链路的三步取数（阶段 3）：档案页取「跟踪标的」→ 指数搜索换代码 → 权重 xls。
 *
 * 网络全部注入，只有**权重 xls 用真实文件**（`resources/csi/000300closeweight.xls`），
 * 因为最容易错的就是二进制解析；URL 编排与缓存语义用假响应钉住。
 */
class CsiIndexApiTest {

    @Before
    fun setUp() {
        CsiIndexApi.resetForTesting()
    }

    @After
    fun tearDown() {
        CsiIndexApi.resetForTesting()
    }

    @Test
    fun `档案页跟踪标的经搜索映射到权重表`() = runBlocking {
        var textCalls = 0
        var byteCalls = 0
        CsiIndexApi.textFetcher = { url ->
            textCalls++
            when {
                url.contains("jbgk_510300.html") ->
                    "<table><tr><th>业绩比较基准</th><td>沪深300指数</td>" +
                        "<th>跟踪标的</th><td>沪深300指数</td></tr></table>"
                url.contains("index-fuzzy-search") ->
                    """{"data":[{"indexCode":"000300","indexName":"沪深300"}],"total":1,"code":"200","success":true}"""
                else -> null
            }
        }
        CsiIndexApi.bytesFetcher = { url ->
            byteCalls++
            if (url.endsWith("000300closeweight.xls")) weightBytes() else null
        }

        val resolution = CsiIndexApi.resolve("510300")

        assertNotNull(resolution)
        assertEquals("000300", resolution!!.index.indexCode)
        assertEquals("沪深300", resolution.index.indexName)
        assertEquals(300, resolution.table.constituents.size)
        assertEquals("20261130", resolution.table.weightDate)
        assertEquals(2, textCalls)
        assertEquals(1, byteCalls)

        // 第二次全部命中 7 天内存缓存，不再回源
        CsiIndexApi.resolve("510300")
        assertEquals(2, textCalls)
        assertEquals(1, byteCalls)
    }

    @Test
    fun `取不到跟踪标的返回null且负缓存不反复回源`() = runBlocking {
        var textCalls = 0
        CsiIndexApi.textFetcher = { _ ->
            textCalls++
            "<table><tr><th>基金类型</th><td>混合型</td></tr></table>"
        }
        CsiIndexApi.bytesFetcher = { null }

        assertNull(CsiIndexApi.resolve("110022"))
        assertNull(CsiIndexApi.resolve("110022"))
        assertEquals(1, textCalls)
    }

    @Test
    fun `权重文件取不到时整条链路返回null`() = runBlocking {
        CsiIndexApi.textFetcher = { url ->
            when {
                url.contains("jbgk_") ->
                    "<table><tr><th>跟踪标的</th><td>中证500指数</td></tr></table>"
                url.contains("index-fuzzy-search") ->
                    """{"data":[{"indexCode":"000905","indexName":"中证500"}],"code":"200","success":true}"""
                else -> null
            }
        }
        CsiIndexApi.bytesFetcher = { null }

        assertNull(CsiIndexApi.resolve("510500"))
    }

    /** 真实权重文件（72,192 字节，300 只成分券，权重日期 20261130）。 */
    private fun weightBytes(): ByteArray =
        javaClass.classLoader!!.getResourceAsStream("csi/000300closeweight.xls")!!
            .use { it.readBytes() }
}
