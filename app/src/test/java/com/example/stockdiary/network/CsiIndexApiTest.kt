package com.example.stockdiary.network

import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * 中证链路的三步取数（阶段 3）：档案页取「跟踪标的」→ 指数搜索换代码 → 权重 xls。
 *
 * 网络全部注入，只有**权重 xls 用真实文件**（`resources/csi/000300closeweight.xls`），
 * 因为最容易错的就是二进制解析；URL 编排与缓存语义用假响应钉住。
 */
class CsiIndexApiTest {

    /** 档案闸的假时钟：令牌桶 1 次/秒，单测不真的等（2026-12-21 起 jbgk 也过闸）。 */
    private var gateNow = 1_000_000L

    @Before
    fun setUp() {
        CsiIndexApi.resetForTesting()
        gateNow = 1_000_000L
        FundArchiveTrafficGate.nowProvider = { gateNow }
        FundArchiveTrafficGate.sleeper = { ms -> gateNow += ms }
    }

    @After
    fun tearDown() {
        CsiIndexApi.resetForTesting()
        FundArchiveTrafficGate.resetForTesting()
    }

    @Test
    fun `档案页跟踪标的经搜索映射到权重表`() = runBlocking {
        var profileCalls = 0
        var textCalls = 0
        var byteCalls = 0
        CsiIndexApi.profileFetcher = { _, url ->
            profileCalls++
            if (url.contains("jbgk_510300.html")) {
                "<table><tr><th>业绩比较基准</th><td>沪深300指数</td>" +
                    "<th>跟踪标的</th><td>沪深300指数</td></tr></table>"
            } else {
                null
            }
        }
        CsiIndexApi.textFetcher = { url ->
            textCalls++
            when {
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
        assertEquals("档案页走的是过闸的 profileFetcher", 1, profileCalls)
        assertEquals(1, textCalls)
        assertEquals(1, byteCalls)

        // 第二次全部命中 7 天内存缓存，不再回源
        CsiIndexApi.resolve("510300")
        assertEquals("缓存命中后不得再打搜索", 1, textCalls)
        assertEquals("缓存命中后不得再打档案页", 1, profileCalls)
        assertEquals(1, byteCalls)
    }

    @Test
    fun `取不到跟踪标的返回null且负缓存不反复回源`() = runBlocking {
        var profileCalls = 0
        CsiIndexApi.profileFetcher = { _, _ ->
            profileCalls++
            "<table><tr><th>基金类型</th><td>混合型</td></tr></table>"
        }
        CsiIndexApi.bytesFetcher = { null }

        assertNull(CsiIndexApi.resolve("110022"))
        assertNull(CsiIndexApi.resolve("110022"))
        assertEquals(1, profileCalls)
    }

    @Test
    fun `权重文件取不到时整条链路返回null`() = runBlocking {
        CsiIndexApi.profileFetcher = { _, _ ->
            "<table><tr><th>跟踪标的</th><td>中证500指数</td></tr></table>"
        }
        CsiIndexApi.textFetcher = { url ->
            when {
                url.contains("index-fuzzy-search") ->
                    """{"data":[{"indexCode":"000905","indexName":"中证500"}],"code":"200","success":true}"""
                else -> null
            }
        }
        CsiIndexApi.bytesFetcher = { null }

        assertNull(CsiIndexApi.resolve("510500"))
    }

    @Test
    fun `权重下载失败负缓存1小时_期间不再回源`() = runBlocking {
        var now = 1_000_000L
        CsiIndexApi.nowProvider = { now }
        var byteCalls = 0
        CsiIndexApi.profileFetcher = { _, _ ->
            "<table><tr><th>跟踪标的</th><td>中证500指数</td></tr></table>"
        }
        CsiIndexApi.textFetcher = { url ->
            when {
                url.contains("index-fuzzy-search") ->
                    """{"data":[{"indexCode":"000905","indexName":"中证500"}],"code":"200","success":true}"""
                else -> null
            }
        }
        CsiIndexApi.bytesFetcher = { byteCalls++; null }

        assertNull(CsiIndexApi.resolve("510500"))
        assertNull(CsiIndexApi.resolve("510500"))
        // 1 小时内同一个 404 不再回源（每次冷启动 9~12 次请求的根因）
        assertEquals(1, byteCalls)

        now += 61 * 60 * 1000L
        assertNull(CsiIndexApi.resolve("510500"))
        // 负缓存过期后允许重试，不会被一次临时故障锁一周
        assertEquals(2, byteCalls)
    }

    @Test
    fun `指数名匹配不到时不退化成搜索首条`() = runBlocking {
        var textCalls = 0
        var byteCalls = 0
        CsiIndexApi.profileFetcher = { _, _ ->
            "<table><tr><th>跟踪标的</th><td>沪深300指数</td></tr></table>"
        }
        CsiIndexApi.textFetcher = { url ->
            textCalls++
            when {
                url.contains("index-fuzzy-search") ->
                    """{"data":[{"indexCode":"000905","indexName":"中证500"},""" +
                        """{"indexCode":"000016","indexName":"上证50"}],"code":"200","success":true}"""
                else -> null
            }
        }
        CsiIndexApi.bytesFetcher = { byteCalls++; weightBytes() }

        // 搜索首条是中证500 —— 绝不能拿它去和沪深300的持仓比偏差
        assertNull(CsiIndexApi.resolve("510300"))
        assertNull(CsiIndexApi.resolve("510300"))
        assertEquals(0, byteCalls)
        // 负缓存生效：两次 resolve 只打一轮（两个候选各 1 次搜索）
        assertEquals(2, textCalls)
    }

    @Test
    fun `档案页取数不在主线程执行`() = runBlocking {
        // 12-19 真机三条 NetworkOnMainThreadException（jbgk_110008 / 004475 / 007467）：
        // 这条链路曾经挂在 viewModelScope 上直接跑阻塞式 OkHttp。现在入口自己切 IO，
        // 调用方在哪都行——这里钉住「注入的取数点确实不在测试主线程上跑」。
        val threads = java.util.Collections.synchronizedList(ArrayList<String>())
        CsiIndexApi.profileFetcher = { _, _ ->
            threads += Thread.currentThread().name
            "<table><tr><th>跟踪标的</th><td>沪深300指数</td></tr></table>"
        }
        CsiIndexApi.textFetcher = { _ ->
            """{"data":[{"indexCode":"000300","indexName":"沪深300"}],"code":"200","success":true}"""
        }
        CsiIndexApi.bytesFetcher = { weightBytes() }

        assertNotNull(CsiIndexApi.resolve("510300"))
        assertTrue("应当真的发起了档案页取数", threads.isNotEmpty())
        assertFalse(
            "档案页取数不得在主线程执行: $threads",
            threads.any { it == "main" || it.startsWith("Test worker") }
        )
    }

    @Test
    fun `档案闸熔断时jbgk直接短路_不再发请求`() = runBlocking {
        var profileCalls = 0
        CsiIndexApi.profileFetcher = { _, _ ->
            profileCalls++
            "<table><tr><th>跟踪标的</th><td>沪深300指数</td></tr></table>"
        }
        CsiIndexApi.bytesFetcher = { weightBytes() }

        // 别的基金刚撞上 514：整条档案路 45 分钟停用，jbgk 也必须跟着停。
        FundArchiveTrafficGate.markThrottled("fund_110022")

        assertNull(CsiIndexApi.resolve("510300"))
        assertEquals("闸熔断时不得再打 jbgk 档案页", 0, profileCalls)
    }

    @Test
    fun `jbgk 撞过514后写进负缓存_同一只不再发请求`() = runBlocking {
        var profileCalls = 0
        CsiIndexApi.profileFetcher = { _, _ ->
            profileCalls++
            "<table><tr><th>跟踪标的</th><td>沪深300指数</td></tr></table>"
        }
        CsiIndexApi.bytesFetcher = { weightBytes() }

        FundArchiveTrafficGate.markThrottled("510300")

        assertNull(CsiIndexApi.resolve("510300"))
        assertEquals(0, profileCalls)
        // 别只被全局熔断挡住：这里要的是「这只自己的负缓存」也生效。
        assertTrue(FundArchiveTrafficGate.negativeRemainingSeconds("510300") > 0)
    }

    @Test
    fun `搜索只返回包含候选名的相近指数时不接受_返回null`() = runBlocking {
        var byteCalls = 0
        CsiIndexApi.profileFetcher = { _, _ ->
            "<table><tr><th>跟踪标的</th><td>中证500指数</td></tr></table>"
        }
        CsiIndexApi.textFetcher = { url ->
            when {
                url.contains("index-fuzzy-search") ->
                    """{"data":[{"indexCode":"000905","indexName":"中证500成长"},""" +
                        """{"indexCode":"000906","indexName":"中证500等权重"}],"code":"200","success":true}"""
                else -> null
            }
        }
        CsiIndexApi.bytesFetcher = { byteCalls++; weightBytes() }

        // 精确同名（仅允许差尾部「指数」）不存在时宁可跳过对账，不能拿中证500成长顶替
        assertNull(CsiIndexApi.resolve("510500"))
        assertEquals(0, byteCalls)
    }

    @Test
    fun `权重下载临时失败不写负缓存_下一次仍会重试`() = runBlocking {
        // P3-09 回归：超时 / IO 等临时失败若写 1 小时负缓存，抖动一次对账提示就整小时消失
        var byteCalls = 0
        CsiIndexApi.profileFetcher = { _, _ ->
            "<table><tr><th>跟踪标的</th><td>中证500指数</td></tr></table>"
        }
        CsiIndexApi.textFetcher = { url ->
            when {
                url.contains("index-fuzzy-search") ->
                    """{"data":[{"indexCode":"000905","indexName":"中证500"}],"code":"200","success":true}"""
                else -> null
            }
        }
        CsiIndexApi.bytesFetcher = { byteCalls++; throw java.io.IOException("timeout") }

        assertNull(CsiIndexApi.resolve("510500"))
        assertNull(CsiIndexApi.resolve("510500"))
        assertEquals("临时失败不得写负缓存，第二次仍应重试", 2, byteCalls)
    }

    @Test
    fun `档案页临时失败不写负缓存_下一次仍会重试`() = runBlocking {
        var profileCalls = 0
        CsiIndexApi.profileFetcher = { _, _ -> profileCalls++; throw java.io.IOException("timeout") }
        CsiIndexApi.bytesFetcher = { weightBytes() }

        assertNull(CsiIndexApi.resolve("510300"))
        assertNull(CsiIndexApi.resolve("510300"))
        assertEquals("档案页临时失败不得写负缓存，第二次仍应回源", 2, profileCalls)
    }

    /** 真实权重文件（72,192 字节，300 只成分券，权重日期 20261130）。 */
    private fun weightBytes(): ByteArray =
        javaClass.classLoader!!.getResourceAsStream("csi/000300closeweight.xls")!!
            .use { it.readBytes() }
}
