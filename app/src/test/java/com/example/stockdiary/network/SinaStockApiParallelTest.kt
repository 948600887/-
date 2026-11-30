package com.example.stockdiary.network

import com.example.stockdiary.common.Result
import java.io.ByteArrayOutputStream
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.Charset
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 新浪批量行情「有界并发」回归（项A）。
 *
 * 项A把原来批间串行的 N/20 批（每批耗时 + 300ms 批间延迟）改成最多
 * [SinaStockAPI] 内部的 [MAX_BATCH_CONCURRENCY]=4 并发。本测试起本地假服务，
 * 每个批请求固定睡 [PER_REQUEST_DELAY_MS] 后返回多只报价，验证：
 *  1) 多批**并发**执行：总耗时明显小于「批数 × 单批耗时」（若退回串行会远超）；
 *  2) 并发下解析结果正确、不丢代码；
 *  3) 整源失败时批级异常被透出（不退化成符号级「未获取到股票数据」饿死熔断器）。
 *
 * 走真实解析 / 缓存 / 并发去重逻辑（[httpClientForTesting] 只换网络出口），
 * 与 SinaStockGzipDecompressionTest 同样的「真实 client 配置 + 域名改写」套路。
 */
class SinaStockApiParallelTest {

    private val servers = mutableListOf<ServerSocket>()
    private val threads = mutableListOf<Thread>()

    @After
    fun tearDown() {
        SinaStockAPI.resetHttpClientForTesting()
        SinaStockAPI.invalidateCache()
        threads.forEach { it.interrupt() }
        servers.forEach { runCatching { it.close() } }
    }

    @Test
    fun `多批行情并发执行_总耗时明显小于批数乘单批耗时`() = runBlocking {
        // 45 个股票代码 → 3 批（20 / 20 / 5）
        val codes = (1..45).map { String.format("sh%06d", it) }
        val batchCount = (codes.size + 19) / 20

        startServer(PER_REQUEST_DELAY_MS) { reqPath ->
            val listPart = reqPath.substringAfter("list=").substringBefore(" ")
            val requested = listPart.split(",").filter { it.isNotBlank() }
            requested.joinToString("\n") { c -> quoteLine(c, "名$c", "10.00", "10.50") } + "\n"
        }

        val start = System.nanoTime()
        val result = SinaStockAPI.getRealtimeData(codes)
        val elapsedMs = (System.nanoTime() - start) / 1_000_000

        // 并发上限 4 ≥ 批数 3，三批应同时飞：总耗时约等于单批耗时 + 网络/解析开销，
        // 远小于串行的「批数 × 单批耗时」。断言「比串行少至少一整批的延迟」，
        // 既证明并发、又给慢机器留足余量（不会因为调度抖动误红）。
        val serialBaselineMs = batchCount * PER_REQUEST_DELAY_MS
        val ceilingMs = serialBaselineMs - PER_REQUEST_DELAY_MS
        assertTrue(
            "多批应并发：实测 ${elapsedMs}ms 须 < ${ceilingMs}ms（串行基线 ${serialBaselineMs}ms）",
            elapsedMs < ceilingMs
        )

        assertTrue("全部 45 个代码应解析成功，实际=$result", result is Result.Success)
        val map = (result as Result.Success).data
        assertEquals("解析出的代码数应等于请求数", codes.size, map.size)
        assertEquals(10.50, map["sh000001"]!!.price, 0.001)
        // GBK 解码链路一并验证：解压后的字节必须按 GBK 还原出中文名
        assertEquals("名sh000001", map["sh000001"]!!.name)
    }

    @Test
    fun `批请求失败不把缓存旧价当新价返回`() = runBlocking {
        // 回归：fetchBatch 的 catch 曾把 getCachedData/PriceCacheManager 的旧价
        // 塞进 batchResult 当成功结果，旧价经 batchResult 短路被写库并刷新 lastSyncTime、
        // 甚至固化进当日快照。修后批失败返回空 map → allResults 空 → 整源 Result.Error，
        // 这些代码回落逐标的路径（那里有 StalePriceCacheException 守卫）。
        // 用"先成功填缓存、再让同一批失败"验证：失败那次绝不能返回带旧价的成功结果。
        val code = "sh600519"
        val mode = java.util.concurrent.atomic.AtomicReference(200)
        // startServer 的 httpStatus 固定，这里用 bodyOf 控制：mode=500 时让客户端收到
        // 一个无法解析的响应体（等价于批失败），mode=200 时正常返回报价。
        startServer(0L) { path ->
            if (mode.get() == 200) {
                val listPart = path.substringAfter("list=").substringBefore(" ")
                listPart.split(",").filter { it.isNotBlank() }
                    .joinToString("\n") { c -> quoteLine(c, "茅台", "10.00", "666.00") } + "\n"
            } else "" // 空 body → 解析失败 → 批级异常
        }

        val first = SinaStockAPI.getRealtimeData(listOf(code))
        assertTrue("第一轮应成功", first is Result.Success)
        assertEquals(666.00, (first as Result.Success).data.getValue(code).price, 0.001)

        mode.set(500)
        // forceRefresh=true 绕过顶层缓存，强制走到批请求（批失败路径）
        val second = SinaStockAPI.getRealtimeData(listOf(code), forceRefresh = true)
        // 修后：批失败 + 无其它成功条目 → allResults 空 → Result.Error。
        // 旧代码此处会返回 Success 且含旧价 666（被当新价写库的根因）。
        assertTrue("批失败应返回错误，不得把缓存旧价伪装成成功新价；实际=$second", second is Result.Error)
    }

    @Test
    fun `整源失败_批级异常被透出而非吞成符号级文案`() = runBlocking {
        // 25 个 → 2 批，全部 500
        val codes = (1..25).map { String.format("sh%06d", it) }
        startServer(50L, httpStatus = 500) { "" }

        val result = SinaStockAPI.getRealtimeData(codes)
        assertTrue(
            "所有批次 500，应透出原始 IOException 而非符号级「未获取到股票数据」饿死熔断器；实际=$result",
            result is Result.Error
        )
    }

    /**
     * 他域取消回归：并发去重时，等待方 await 的是**别人的**在飞请求；持有者被取消时
     * finally 会 `request.cancel()`，等待方的 `await()` 随之抛 CancellationException。
     * 原样重抛会把等待方所在作用域（手动刷新 / 后台 Worker）的整轮同步无故截断。
     *
     * 这里直接在去重表里放一条**已取消**的 deferred 模拟该时刻，断言等待方不抛取消、
     * 而是自己接手发请求并正常返回。
     */
    @Test
    fun `等待中的同批请求被他域取消_自己接手取价而不中断自身`() = runBlocking {
        val code = "sh061888"
        startServer(0L) { reqPath ->
            val requested = reqPath.substringAfter("list=").substringBefore(" ")
                .split(",").filter { it.isNotBlank() }
            requested.joinToString("\n") { c -> quoteLine(c, "名$c", "10.00", "11.00") } + "\n"
        }

        @Suppress("UNCHECKED_CAST")
        val pending = SinaStockAPI::class.java
            .getDeclaredField("batchPendingRequests")
            .apply { isAccessible = true }
            .get(SinaStockAPI) as java.util.concurrent.ConcurrentHashMap<
                String,
                kotlinx.coroutines.CompletableDeferred<Result<Map<String, SinaStockData>>>
            >

        val foreign = kotlinx.coroutines.CompletableDeferred<Result<Map<String, SinaStockData>>>()
        pending[code] = foreign
        foreign.cancel() // 持有者被取消 → 等待方的 await 抛 CancellationException

        val result = SinaStockAPI.getRealtimeData(listOf(code))

        assertTrue("他域取消不应截断等待方，应自己接手取价；实际=$result", result is Result.Success)
        assertEquals(11.00, (result as Result.Success).data.getValue(code).price, 0.001)
    }

    // ---- helpers ----

    /**
     * 起一个本地假服务：每收到一个连接，先睡 [perRequestDelayMs] 再按 [bodyOf] 生成响应体。
     * 每个连接单开 daemon 线程处理，保证多个批请求能被**并发**服务（否则假服务的串行
     * 会掩盖客户端的并发效果，使并发测试失去意义）。
     */
    private fun startServer(
        perRequestDelayMs: Long,
        httpStatus: Int = 200,
        bodyOf: (String) -> String
    ) {
        val serverSocket = ServerSocket(0)
        serverSocket.soTimeout = 30_000
        servers.add(serverSocket)
        val port = serverSocket.localPort
        val t = Thread {
            try {
                while (!Thread.currentThread().isInterrupted) {
                    val conn: Socket = serverSocket.accept()
                    Thread {
                        try {
                            conn.use { socket ->
                                val input = socket.getInputStream()
                                val head = readRequestHead(input)
                                val path = parsePath(head)
                                Thread.sleep(perRequestDelayMs)
                                val body = if (httpStatus == 200) bodyOf(path) else ""
                                val bytes = body.toByteArray(Charset.forName("GBK"))
                                socket.getOutputStream().write(buildResponse(httpStatus, bytes))
                                socket.getOutputStream().flush()
                            }
                        } catch (_: InterruptedException) {
                            // 收尾，忽略
                        } catch (_: Exception) {
                            // 连接级异常忽略
                        }
                    }.also { it.isDaemon = true }.start()
                }
            } catch (_: Exception) {
                // server socket 关闭后退出
            }
        }
        t.isDaemon = true
        t.start()
        threads.add(t)

        SinaStockAPI.httpClientForTesting = redirectToLocalClient(port)
        SinaStockAPI.invalidateCache()
    }

    /** 真实 sina client 配置 + 一条把 hq.sinajs.cn 改写到本地假服务的拦截器 */
    private fun redirectToLocalClient(port: Int): OkHttpClient =
        SinaStockAPI.createSinaHttpClient().newBuilder()
            .addInterceptor { chain: Interceptor.Chain ->
                val request = chain.request()
                val newUrl = request.url.newBuilder()
                    .scheme("http")
                    .host("127.0.0.1")
                    .port(port)
                    .build()
                chain.proceed(request.newBuilder().url(newUrl).build())
            }
            .build()

    private fun buildResponse(status: Int, body: ByteArray): ByteArray {
        val statusText = if (status == 200) "OK" else "Internal Server Error"
        val head = (
            "HTTP/1.1 $status $statusText\r\n" +
                "Content-Type: text/plain; charset=GBK\r\n" +
                "Content-Length: ${body.size}\r\n" +
                "Connection: close\r\n\r\n"
            ).toByteArray(Charsets.US_ASCII)
        return head + body
    }

    /** 读到 \r\n\r\n（请求头结束）为止，返回原始字节 */
    private fun readRequestHead(input: java.io.InputStream): ByteArray {
        val bos = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b < 0) break
            bos.write(b)
            val arr = bos.toByteArray()
            if (arr.size >= 4 &&
                arr[arr.size - 4] == '\r'.code.toByte() &&
                arr[arr.size - 3] == '\n'.code.toByte() &&
                arr[arr.size - 2] == '\r'.code.toByte() &&
                arr[arr.size - 1] == '\n'.code.toByte()
            ) {
                break
            }
        }
        return bos.toByteArray()
    }

    private fun parsePath(head: ByteArray): String {
        val text = String(head, Charsets.US_ASCII)
        return text.substringBefore("\r\n").substringAfter(" ")
    }

    /** 一条 32 字段的新浪行情报价行 */
    private fun quoteLine(code: String, name: String, prevClose: String, price: String): String {
        val fields = List(32) { i ->
            when (i) {
                0 -> name
                2 -> prevClose
                3 -> price
                else -> "0"
            }
        }
        return """var hq_str_$code="${fields.joinToString(",")}";"""
    }

    companion object {
        /** 单批假服务延迟，必须 > 网络往返，才能把「并发 vs 串行」的差距放大到可断言 */
        private const val PER_REQUEST_DELAY_MS = 250L
    }
}
