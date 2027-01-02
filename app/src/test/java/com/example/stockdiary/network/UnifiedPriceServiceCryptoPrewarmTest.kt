package com.example.stockdiary.network

import com.example.stockdiary.network.model.AssetPrice
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.net.URLDecoder
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import com.example.stockdiary.common.RoundSourceFailureScope
import com.example.stockdiary.common.PriceLineageRecorder
import com.example.stockdiary.common.SourceIds
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * [UnifiedPriceService.prewarmCryptoPrices] 加密货币批量预取的契约回归。
 *
 * ## 为什么钉这些
 *
 * 真机诊断（20261026_230142）：每轮同步为每个加密标的各发一次 `?symbol=XXXUSDT`，
 * 单轮约 **129 次**币安请求；稳态单请求仅 152ms，慢请求全是网络等待——瓶颈是
 * **请求数 × 并发度 6**。批量端点把 129 次压到 2~3 次，是这个头号耗时源最直接的提速点。
 *
 * 钉死四件事：
 * 1. N 个标的**只发 1 次**批量请求，稳定币 / LD 稳定币壳按 1.0 且**不进**请求；
 * 2. 原始 code 必须保留（LDBNB 不能被写成底层 BNBUSDT），否则资产代码被改写；
 * 3. 交易对数超一片上限时**分片**发送，每片都走 `symbols` 参数；
 * 4. **一次预取只记一次熔断成败**——若按片内标的数量记账，一次批量超时就把阈值（8）打满，
 *    整机误熔（真机已实锤过「一波并发超时凑满阈值 → 跳过 130 个」的误熔）。
 * 5. 批量失败时对应 code **不进 map**，回落逐标的 [UnifiedPriceService.getCryptoPrice] 仍能取到价。
 *
 * 全部走假 OkHttp [okhttp3.Interceptor]（不出网），与 UnifiedPriceServiceTest 同套路。
 * [BinanceHostGate] 是进程内 object，`@Before`/`@After` 复位保证不污染别的测试类。
 */
class UnifiedPriceServiceCryptoPrewarmTest {

    private val requestCount = AtomicInteger(0)
    private val lastUrl = AtomicReference<String>("")

    @Before
    fun setUp() {
        BinanceHostGate.resetForTesting()
        // 预取会双写门面 60s 缓存：不清的话下一条用例可能直接命中上一条的价，
        // 假 client 根本没被调用，断言「发了几次请求」就变成假绿
        UnifiedPriceService.clearPriceCacheForTesting()
        // 黑名单是 object 单例字段，跨用例共享：不清会让上一个用例登记的坏码污染下一个
        UnifiedPriceService.clearNonTradableForTesting()
        // 源统计同样跨用例共享：每个用例从「本轮零观测」开始
        UnifiedPriceService.resetSourceStats()
        requestCount.set(0)
        lastUrl.set("")
    }

    @After
    fun tearDown() {
        // 与 @Before 对称：熔断状态与价格缓存都不能漏给后续测试类
        BinanceHostGate.resetForTesting()
        UnifiedPriceService.clearPriceCacheForTesting()
        UnifiedPriceService.clearNonTradableForTesting()
        UnifiedPriceService.resetSourceStats()
    }

    // ---------- 1. 请求数：N 个标的 1 次请求 ----------

    @Test
    fun `N个标的只发1次批量请求_稳定币与LD稳定币壳按1_0且不进请求`() = runBlocking {
        val client = recordingClient { req ->
            respond(200, tickers("BTCUSDT" to "67000", "ETHUSDT" to "3000", "BNBUSDT" to "600"), req)
        }

        val map = UnifiedPriceService.prewarmCryptoPrices(
            listOf("BTC", "ETH", "USDT", "LDUSDT", "LDBNB"),
            forceRefresh = true,
            client = client
        ).getOrNull()!!

        assertEquals("5 个标的（3 个需查价 + 2 个锚定 1.0）应只发 1 次批量请求", 1, requestCount.get())
        assertEquals(5, map.size)
        assertEquals(67000.0, priceOf(map, "BTC"), 1e-9)
        assertEquals(3000.0, priceOf(map, "ETH"), 1e-9)
        // LDBNB 按底层 BNB 1:1 计价
        assertEquals(600.0, priceOf(map, "LDBNB"), 1e-9)
        // 稳定币 + LD 稳定币壳锚定 1 美元
        assertEquals(1.0, priceOf(map, "USDT"), 1e-9)
        assertEquals(1.0, priceOf(map, "LDUSDT"), 1e-9)
        // 原始 code 必须保留：绝不能把资产代码改成底层交易对
        assertEquals("LDBNB", codeOf(map, "LDBNB"))
        assertEquals("BTC", codeOf(map, "BTC"))

        val decoded = URLDecoder.decode(lastUrl.get(), "UTF-8")
        assertTrue("批量请求必须带 symbols 参数: $decoded", decoded.contains("symbols="))
        assertTrue(
            "稳定币与 LD 稳定币壳不得进请求（只应有 3 个交易对）: $decoded",
            decoded.contains("""["BTCUSDT","ETHUSDT","BNBUSDT"]""")
        )
    }

    // ---------- 1b. 借币后缀 / 旧 ticker 归一 ----------

    @Test
    fun `借币后缀与旧ticker归一_USDT按1_0不进请求_旧ticker按新交易对取价`() = runBlocking {
        val client = recordingClient { req ->
            respond(
                200,
                tickers("USDCUSDT" to "1.0001", "1MBABYDOGEUSDT" to "0.0000001"),
                req
            )
        }

        val map = UnifiedPriceService.prewarmCryptoPrices(
            listOf(
                "USDT#collateral", "USDT#loan",
                "USDCUSDT#collateral",
                "1MBBDOGE", "1MBABYDOGE"
            ),
            forceRefresh = true,
            client = client
        ).getOrNull()!!

        assertEquals("只应发 1 次批量请求", 1, requestCount.get())
        // USDT 抵押/负债：`#` 被剥掉后按稳定币 1.0 计，不进批量请求
        assertEquals(1.0, priceOf(map, "USDT#collateral"), 1e-9)
        assertEquals(1.0, priceOf(map, "USDT#loan"), 1e-9)
        // 结果 code 保留原始后缀（负债/抵押行的库内唯一键）
        assertEquals("USDT#COLLATERAL", codeOf(map, "USDT#collateral"))
        // 既有能成功的抵押行口径不变：仍按 USDCUSDT 查价
        assertEquals(1.0001, priceOf(map, "USDCUSDT#collateral"), 1e-9)
        // 旧 ticker 归一到 1MBABYDOGEUSDT，新旧持仓拿同一个市价
        assertEquals(0.0000001, priceOf(map, "1MBBDOGE"), 1e-9)
        assertEquals(0.0000001, priceOf(map, "1MBABYDOGE"), 1e-9)
        assertEquals("1MBBDOGE", codeOf(map, "1MBBDOGE"))

        val decoded = URLDecoder.decode(lastUrl.get(), "UTF-8")
        val asked = symbolsOf(lastUrl.get())
        assertEquals("只请求 USDCUSDT 与 1MBABYDOGEUSDT 两个交易对", 2, asked.size)
        assertTrue("应请求 USDCUSDT: $decoded", "USDCUSDT" in asked)
        assertTrue("旧 ticker 应请求新的 1MBABYDOGEUSDT: $decoded", "1MBABYDOGEUSDT" in asked)
        assertFalse("URL 里绝不能出现 #（会被当 fragment 截断）: $decoded", decoded.contains("#"))
    }

    // ---------- 2. 分片 ----------

    @Test
    fun `超过单片上限的交易对分成多次请求_每片都走symbols参数`() = runBlocking {
        // 70 个交易对 > 单片上限 60 → 2 片（60 + 10）
        val codes = (1..70).map { "TOK$it" }
        val client = recordingClient { req -> respond(200, "[]", req) }

        UnifiedPriceService.prewarmCryptoPrices(codes, forceRefresh = true, client = client)

        assertEquals("70 个交易对应按单片上限分成 2 次请求", 2, requestCount.get())
        assertTrue(
            "每片都必须用 symbols 批量参数: ${URLDecoder.decode(lastUrl.get(), "UTF-8")}",
            URLDecoder.decode(lastUrl.get(), "UTF-8").contains("symbols=")
        )
    }

    // ---------- 3. 熔断记账：一次预取只记一次 ----------

    @Test
    fun `批量451只记一次失败_不按标的数量记账`() = runBlocking {
        // 关键回归：10 个标的若按标的记账会累计 10 次 ≥ 阈值 8 → 一次批量 451 就误熔整机；
        // 只记一次则仍是 CLOSED、计数 1（与单只 getCryptoPrice 的 451 口径完全一致）。
        val codes = (1..10).map { "TOK$it" }
        val client = recordingClient { req ->
            respond(451, """{"code":0,"msg":"Service unavailable from a restricted location."}""", req)
        }

        val map = UnifiedPriceService.prewarmCryptoPrices(codes, forceRefresh = true, client = client)
            .getOrNull()!!

        assertTrue("批量 451 时这些 code 应回落逐标的，不进 map", map.isEmpty())
        assertEquals(1, requestCount.get())
        assertEquals("10 个标的的一次批量 451 只能记 1 次失败", Phase.CLOSED, BinanceHostGate.phaseForTesting())
        assertEquals(1, BinanceHostGate.consecutiveFailuresForTesting())
    }

    @Test
    fun `连续批量451达阈值后粘死_冷却过期也不再探测`() = runBlocking {
        // 451 是地区封锁：达阈值熔断后打粘性标记，此后**永久**拒探测，
        // 灭掉旧实现「每 5 分钟空探一次、无限循环」的问题。
        val codes = (1..3).map { "TOK$it" }
        val client = recordingClient { req ->
            respond(451, """{"code":0,"msg":"Service unavailable from a restricted location."}""", req)
        }

        repeat(BinanceHostGate.FAIL_THRESHOLD) {
            UnifiedPriceService.prewarmCryptoPrices(codes, forceRefresh = true, client = client)
        }

        assertEquals(Phase.OPEN, BinanceHostGate.phaseForTesting())
        assertTrue("451 地区封锁达阈值熔断后必须打粘性标记", BinanceHostGate.regionBlockedForTesting())
        assertEquals("一轮批量只记一次，累计 8 轮才熔断一次", 1, BinanceHostGate.blockCountForTesting())
        val longAfter = System.currentTimeMillis() + BinanceHostGate.COOLDOWN_MS * 100
        assertFalse(
            "地区封锁粘死后，冷却过期也不该再对币安发探测请求",
            BinanceHostGate.tryAcquireProbe(longAfter)
        )
    }

    @Test
    fun `批量网络异常只记一次TRANSIENT_不按标的数量打满阈值`() = runBlocking {
        // 关键回归：10 个标的若按标的记账会累计 10 次 ≥ 阈值 8 → 一次批量超时就误熔整机；
        // 只记一次则仍是 CLOSED、计数 1（这正是「一次批量 = 一次主机探测」的钉死点）。
        val codes = (1..10).map { "TOK$it" }
        val client = recordingClient { _ -> throw IOException("模拟连接失败") }

        val map = UnifiedPriceService.prewarmCryptoPrices(codes, forceRefresh = true, client = client)
            .getOrNull()!!

        assertTrue("批量网络异常时这些 code 应回落逐标的，不进 map", map.isEmpty())
        assertEquals(1, requestCount.get())
        assertEquals("10 个标的的一次批量超时不能打满阈值 8", Phase.CLOSED, BinanceHostGate.phaseForTesting())
        assertEquals("一次预取只能记 1 次网络失败", 1, BinanceHostGate.consecutiveFailuresForTesting())
    }

    // ---------- 4. 失败回落 ----------

    @Test
    fun `批量500时该批不进map_且逐标的getCryptoPrice仍能取到价`() = runBlocking {
        val client = recordingClient { req ->
            if (req.url.toString().contains("symbols=")) {
                // 批量端点挂了
                respond(500, "", req)
            } else {
                // 单只端点正常
                respond(
                    200,
                    """{"symbol":"BTCUSDT","lastPrice":"67000.0","priceChange":"1.0",""" +
                        """"priceChangePercent":"2.0","highPrice":"68000","lowPrice":"66000","volume":"100.5"}""",
                    req
                )
            }
        }

        val map = UnifiedPriceService.prewarmCryptoPrices(
            listOf("BTC"),
            forceRefresh = true,
            client = client
        ).getOrNull()!!

        assertTrue("批量 500 时不应把 BTC 塞进 map（让它回落逐标的）", map.isEmpty())

        // 回落路径必须完好：批量失败不代表取价失败
        val single = UnifiedPriceService.getCryptoPrice("BTC", client = client)
        assertTrue("批量失败后逐标的 getCryptoPrice 必须仍能取到价", single.isSuccess)
        assertEquals(67000.0, single.getOrNull()!!.price, 1e-9)
    }

    @Test
    fun `分片失败后逐只补价成功也计入源统计`() = runBlocking {
        // 回归：批量分片失败后逐只 getCryptoPrice 拿到 2xx，若不计成功，
        // 健康面板会出现「有价、0 成功」的自相矛盾口径。逐只补价与批量预取必须同口径。
        val client = recordingClient { req ->
            if (req.url.toString().contains("symbols=")) {
                respond(500, "", req)
            } else {
                val sym = req.url.toString().substringAfter("symbol=").substringBefore("&")
                respond(200, singleTicker(sym, "67000"), req)
            }
        }

        val map = UnifiedPriceService.prewarmCryptoPrices(
            listOf("BTC"),
            forceRefresh = true,
            client = client
        ).getOrNull()!!
        assertTrue("批量 500 时不应把 BTC 塞进 map（回落逐标的）", map.isEmpty())
        assertEquals(
            "批量失败只记源级失败、不能虚增成功",
            0,
            UnifiedPriceService.cryptoSourceStatsSnapshot().single().success
        )

        val single = UnifiedPriceService.getCryptoPrice("BTC", client = client)
        assertTrue("逐只补价应成功", single.isSuccess)

        val stat = UnifiedPriceService.cryptoSourceStatsSnapshot().single()
        assertEquals("逐只补价成功必须计入 success", 1, stat.success)
        assertEquals("批量 500 的源级失败仍保留", 1, stat.sourceLevelFailure)
    }

    // ---------- 5. 整片 400：切小重试一层 ----------

    @Test
    fun `整片400时切成子片重试_合法标的仍从子片拿到价`() = runBlocking {
        // 10 个合法 + 1 个非法（放最后，使其单独落在一个子片里）。
        // 币安对「含任一非法 symbol」的整批直接 400：若不重试，10 个合法标的会被这一个
        // 坏码拖累、全部回落逐标的；切小重试后它们照常拿到价。
        val valid = (1..10).map { "TOK$it" }
        val invalidCode = "LDSHIB2"            // 库里存的 symbol（理财壳 + 填错的码）
        val invalidPair = "SHIB2USDT"          // 归一化后实际要查的交易对
        val client = recordingClient { req ->
            val asked = symbolsOf(req.url.toString())
            if (invalidPair in asked) {
                respond(400, """{"code":-1121,"msg":"Invalid symbol."}""", req)
            } else {
                respond(200, tickers(*asked.map { it to "100" }.toTypedArray()), req)
            }
        }

        val map = UnifiedPriceService.prewarmCryptoPrices(
            valid + invalidCode,
            forceRefresh = true,
            client = client
        ).getOrNull()!!

        // 10 个合法标的全部从子片拿到价（不再被整片拖累）
        assertEquals(10, map.size)
        valid.forEach { assertEquals("$it 应拿到价", 100.0, priceOf(map, it), 1e-9) }
        assertTrue("非法 symbol 不应进 map（回落逐标的）", invalidCode !in map)
        // 1 次整片 + 2 次子片（10 + 1）
        assertEquals("整片 400 应切成 2 个子片重试：共 3 次请求", 3, requestCount.get())
    }

    @Test
    fun `重试切小后逐对隔离有预算硬上限_请求数不爆炸`() = runBlocking {
        // 60 个**全部非法**的 symbol：整片 400 → 切 6 个子片 → 子片仍 400 时逐对隔离，
        // 但隔离探测总预算固定为 CRYPTO_BATCH_ISOLATION_MAX_PROBES（12），
        // 请求数硬上限 = 1 + ⌈60/10⌉ + 12 = 19；绝不能递归二分炸到上百次。
        val codes = (1..60).map { "BAD$it" }
        val client = recordingClient { req -> respond(400, """{"code":-1121,"msg":"Invalid symbol."}""", req) }

        val map = UnifiedPriceService.prewarmCryptoPrices(codes, forceRefresh = true, client = client)
            .getOrNull()!!

        assertTrue("全部非法时不应有任何标的进 map", map.isEmpty())
        // 常量声明在 object UnifiedPriceService 内部，跨文件引用必须带对象限定名
        val retrySize = UnifiedPriceService.CRYPTO_BATCH_RETRY_SYMBOLS
        val probeCap = UnifiedPriceService.CRYPTO_BATCH_ISOLATION_MAX_PROBES
        val upperBound = 1 + (codes.size + retrySize - 1) / retrySize + probeCap
        val actual = requestCount.get()
        assertEquals("1 次整片 + 6 次子片 + 12 次隔离探测", upperBound, actual)
        assertTrue("请求数不得超过硬上限：实际 $actual > $upperBound", actual <= upperBound)
    }

    @Test
    fun `代币化美股永续形态SPYUSDT_批量前直接剔除不再进请求`() = runBlocking {
        val client = recordingClient { req ->
            val asked = symbolsOf(req.url.toString())
            assertTrue("SPYUSDT 不得进批量: $asked", "SPYUSDT" !in asked)
            respond(200, tickers(*asked.map { it to "100" }.toTypedArray()), req)
        }

        val map = UnifiedPriceService.prewarmCryptoPrices(
            listOf("BTC", "SPYUSDT"),
            forceRefresh = true,
            client = client
        ).getOrThrow()

        assertEquals("批量只应请求 BTCUSDT", listOf("BTCUSDT"), symbolsOf(lastUrl.get()))
        assertEquals("只发 1 次整片请求，不再因 SPYUSDT 触发整片 400", 1, requestCount.get())
        assertTrue("BTC 正常拿到价", "BTC" in map)
        assertFalse("SPYUSDT 不进批量结果（回落逐标的）", "SPYUSDT" in map)
    }

    @Test
    fun `批内孤立确认的坏交易对立即拉黑_下一轮批量前过滤只发合法片`() = runBlocking {
        val valid = (1..10).map { "TOK$it" }
        val invalidCode = "LDSHIB2"
        val invalidPair = "SHIB2USDT"
        val client = recordingClient { req ->
            val asked = symbolsOf(req.url.toString())
            if (invalidPair in asked) {
                respond(400, """{"code":-1121,"msg":"Invalid symbol."}""", req)
            } else {
                respond(200, tickers(*asked.map { it to "100" }.toTypedArray()), req)
            }
        }

        val first = UnifiedPriceService.prewarmCryptoPrices(
            valid + invalidCode,
            forceRefresh = true,
            client = client
        ).getOrThrow()
        assertEquals("首轮合法标的仍从子片拿到价", 10, first.size)
        assertTrue("首轮坏码不进 map", invalidCode !in first)
        assertTrue(
            "批内单符号 400 应立即登记坏交易对",
            invalidPair in UnifiedPriceService.nonTradablePairsForTesting()
        )

        requestCount.set(0)
        lastUrl.set("")
        val second = UnifiedPriceService.prewarmCryptoPrices(
            valid + invalidCode,
            forceRefresh = true,
            client = client
        ).getOrThrow()
        assertEquals("次轮 10 个合法标的照常拿价", 10, second.size)
        assertTrue("次轮坏码仍不进 map", invalidCode !in second)
        assertTrue(
            "次轮批量不应再含 $invalidPair: ${symbolsOf(lastUrl.get())}",
            invalidPair !in symbolsOf(lastUrl.get())
        )
        assertEquals("次轮无坏码，只发 1 次整片请求", 1, requestCount.get())
    }

    // ---------- 5b. 整片超时：同样切小重试一层（附代价闸门） ----------

    /**
     * 真机依据（2026-12-13 12:15 一轮）：145 个加密标的切成 60/60/25 三片，
     * 两个 60 片各自 `InterruptedIOException: timeout`（20s），25 片正常返回，
     * 最终靠回落逐标的拿满 145 个价、耗时 40.5s —— 病根是**片大**而不是主机不可达。
     *
     * 钉死：整片超时也按 [UnifiedPriceService.CRYPTO_BATCH_RETRY_SYMBOLS] 切小重试一层，
     * 子片拿到价就进 map（不必再回落 60 次逐标的请求）。
     */
    @Test
    fun `整片超时_按10个一片切小重试_子片拿到的价照常进map`() = runBlocking {
        val codes = (1..60).map { "TOK$it" }
        val retrySize = UnifiedPriceService.CRYPTO_BATCH_RETRY_SYMBOLS
        val client = recordingClient { req ->
            val asked = symbolsOf(req.url.toString())
            if (asked.size > retrySize) {
                // 整片（60 个交易对）超时：与真机 InterruptedIOException("timeout") 同形
                throw InterruptedIOException("timeout")
            }
            respond(200, tickers(*asked.map { it to "100" }.toTypedArray()), req)
        }

        val map = UnifiedPriceService.prewarmCryptoPrices(
            codes,
            forceRefresh = true,
            client = client
        ).getOrNull()!!

        assertEquals("切小重试后 60 个标的都应拿到价", 60, map.size)
        assertEquals("请求数应为 1 次整片 + 6 个子片", 1 + 60 / retrySize, requestCount.get())
        val stat = UnifiedPriceService.cryptoSourceStatsSnapshot().single()
        assertEquals("子片回填的 60 个都算成功", 60, stat.success)
        assertEquals("切小重试救回来就不该再记源级失败", 0, stat.sourceLevelFailure)
        assertEquals("整片超时，已切小重试", stat.degradedReason)
        assertEquals("最终取到价，整片不算失败分片", 0, stat.batchFailedShards)
    }

    /**
     * 代价闸门：子片**也**超时 → 主机此刻真的慢，立刻收手。
     *
     * 若照 400 的写法继续切完，一次预取要烧 1 次整片 + 6 个子片 = 7 × callTimeout(20s)
     * ≈ 140s，把整轮同步推过 70s 手动预算线。这里钉死「只多花 1 次」。
     */
    @Test
    fun `整片超时后子片也超时_立即收手不烧完剩余子片`() = runBlocking {
        val codes = (1..60).map { "TOK$it" }
        val client = recordingClient { _ -> throw InterruptedIOException("timeout") }

        val map = UnifiedPriceService.prewarmCryptoPrices(
            codes,
            forceRefresh = true,
            client = client
        ).getOrNull()!!

        assertTrue("全部超时时这些 code 应回落逐标的，不进 map", map.isEmpty())
        assertEquals("1 次整片 + 1 个子片即收手（不得烧完 6 个子片）", 2, requestCount.get())
        assertEquals("一次预取仍只记 1 次网络失败", 1, BinanceHostGate.consecutiveFailuresForTesting())
        assertEquals(Phase.CLOSED, BinanceHostGate.phaseForTesting())
    }

    /**
     * 代价闸门（不切的一侧）：剩余预算 < 20s 本地闸门时，**不**为超时切小。
     *
     * 超时型的切小是投机的——拿剩余预算去赌会把整轮推过时间预算线（真机 70s 手动预算，
     * 越过 ~83s 会被系统 LMK 静默击毙）。预算不够就直接回落逐标的，那里有逐标的预算闸门。
     *
     * 回归（2027-01-02）：闸门曾用 [com.example.stockdiary.common.Timeouts.CALL_MS]，
     * 该值上调到 35s（> 30s 硬截止）后闸门恒假、超时切小永久死亡；现钉独立常量
     * [UnifiedPriceService.CRYPTO_SPLIT_MIN_BUDGET_MS] = 20s，与硬截止解耦。
     */
    @Test
    fun `剩余预算不足一次调用时_整片超时不再切小`() = runBlocking {
        val codes = (1..60).map { "TOK$it" }
        val client = recordingClient { _ -> throw InterruptedIOException("timeout") }

        UnifiedPriceService.prewarmCryptoPrices(
            codes,
            forceRefresh = true,
            client = client,
            deadlineMs = System.currentTimeMillis() + 1000
        ).getOrNull()!!

        assertEquals("预算不够切小：只发整片 1 次，直接回落逐标的", 1, requestCount.get())
    }

    /**
     * 预算剩 15s（< 20s 闸门）：即便够「理论上一次调用」也不切——剩余预算要留出
     * 逐标的回落与后续分片的余量，直接回落逐标的。
     */
    @Test
    fun `剩余预算15秒低于20秒闸门_整片超时不切小`() = runBlocking {
        val codes = (1..60).map { "TOK$it" }
        val client = recordingClient { _ -> throw InterruptedIOException("timeout") }

        UnifiedPriceService.prewarmCryptoPrices(
            codes,
            forceRefresh = true,
            client = client,
            deadlineMs = System.currentTimeMillis() + 15_000
        ).getOrNull()!!

        assertEquals("15s < 20s 闸门：只发整片 1 次，不切小", 1, requestCount.get())
    }

    /**
     * 预算剩 25s（≥ 20s 闸门）：切小路径**必须仍然活着**。
     *
     * 回归（2027-01-02）：闸门用 Timeouts.CALL_MS 时，35s > 30s 轮预算颗粒度，
     * 本场景（预算充足）也会被恒假闸门拦下、永久退化成逐标的。钉死：预算够就切，
     * 6 个子片救回的价照常进 map。
     */
    @Test
    fun `剩余预算25秒达到20秒闸门_整片超时照常切小`() = runBlocking {
        val codes = (1..60).map { "TOK$it" }
        val retrySize = UnifiedPriceService.CRYPTO_BATCH_RETRY_SYMBOLS
        val client = recordingClient { req ->
            val asked = symbolsOf(req.url.toString())
            if (asked.size > retrySize) {
                throw InterruptedIOException("timeout")
            }
            respond(200, tickers(*asked.map { it to "100" }.toTypedArray()), req)
        }

        val map = UnifiedPriceService.prewarmCryptoPrices(
            codes,
            forceRefresh = true,
            client = client,
            deadlineMs = System.currentTimeMillis() + 25_000
        ).getOrNull()!!

        assertEquals("25s ≥ 20s 闸门：应切小并救回全部 60 个标的", 60, map.size)
        assertEquals("请求数应为 1 次整片 + 6 个子片", 1 + 60 / retrySize, requestCount.get())
    }

    @Test
    fun `只有超时值得切小重试_连接失败与其它异常都不切`() {
        assertTrue(isBatchTimeoutWorthSplitting(InterruptedIOException("timeout")))
        // SocketTimeoutException 是 InterruptedIOException 的子类
        assertTrue(isBatchTimeoutWorthSplitting(SocketTimeoutException("timeout")))
        assertFalse(isBatchTimeoutWorthSplitting(IOException("failed to connect to /1.2.3.4")))
        assertFalse(isBatchTimeoutWorthSplitting(IllegalStateException("boom")))
    }

    // ---------- 6. 不可交易黑名单：首轮脏、次轮整片不再被坏码拖累 ----------

    @Test
    fun `已知不可交易LD理财_逐只确认后次轮批量不再含坏码交易对`() = runBlocking {
        // 真实痛点（诊断 20261026/1029）：LDSHIB2 底层 SHIB2USDT 在币安无盘，每轮都触发
        // 批量整片 400 → 切小重试 → 逐只白打网络。加黑名单后：首轮脏、逐只回落确认不可交易、
        // 次轮起坏码被剔除，批量整片能成功，不再每轮烧「整片 400 + 切小 + 逐只」。
        val badCode = "LDSHIB2"
        val badPair = "SHIB2USDT"
        val goodCodes = listOf("BTC", "ETH")

        val client = recordingClient { req ->
            val url = req.url.toString()
            if (url.contains("symbols=")) {
                val asked = symbolsOf(url)
                if (badPair in asked) respond(400, """{"code":-1121,"msg":"Invalid symbol."}""", req)
                else respond(200, tickers(*asked.map { it to "100" }.toTypedArray()), req)
            } else {
                val sym = url.substringAfter("symbol=").substringBefore("&")
                if (sym == badPair) respond(400, """{"code":-1121,"msg":"Invalid symbol."}""", req)
                else respond(200, singleTicker(sym, "100"), req)
            }
        }

        // 首轮：坏码进批量 → 整片 400（含坏码）→ 切小 → 子片仍 400 → 不进 map（回落）
        val first = UnifiedPriceService.prewarmCryptoPrices(
            goodCodes + badCode, forceRefresh = true, client = client
        ).getOrThrow()
        assertTrue("首轮坏码不应进 map（回落逐只）", badCode !in first)

        // 逐只回落确认不可交易 → 入黑名单（LD 底层 400 无效符号分支）
        val single = UnifiedPriceService.getCryptoPrice(badCode, client = client)
        assertTrue(
            "坏码应判不可交易（NonTradableAssetException）",
            single.isFailure && single.exceptionOrNull() is NonTradableAssetException
        )

        // 次轮：坏码被黑名单剔除，批量不再含坏码交易对 → 整片 200 成功
        requestCount.set(0); lastUrl.set("")
        val second = UnifiedPriceService.prewarmCryptoPrices(
            goodCodes + badCode, forceRefresh = true, client = client
        ).getOrThrow()
        assertTrue("次轮正常码应进 map", goodCodes.all { it in second })
        assertTrue("次轮坏码仍不进 map", badCode !in second)
        val secondBatch = symbolsOf(lastUrl.get())
        assertTrue(
            "次轮批量不应再含坏码交易对 $badPair（优化生效，整片不再 400）: $secondBatch",
            badPair !in secondBatch
        )
        assertEquals("次轮只需 1 次整片请求（无整片 400、无切小）", 1, requestCount.get())
    }

    @Test
    fun `黑名单命中时getCryptoPrice入口短路_不再发网络请求`() = runBlocking {
        // 先逐只确认一次（底层 400 无效符号 → 入黑名单）
        val confirmClient = recordingClient { req ->
            val sym = req.url.toString().substringAfter("symbol=").substringBefore("&")
            if (sym == "SHIB2USDT") respond(400, """{"code":-1121,"msg":"Invalid symbol."}""", req)
            else respond(200, singleTicker(sym, "100"), req)
        }
        UnifiedPriceService.getCryptoPrice("LDSHIB2", client = confirmClient)

        // 次轮用「永远 200」的 client，断言命中黑名单后根本不调用它（请求数 0）
        val neverHit = recordingClient { req -> respond(200, singleTicker("ANY", "1"), req) }
        requestCount.set(0)
        val r = UnifiedPriceService.getCryptoPrice("LDSHIB2", client = neverHit)
        assertEquals("黑名单命中应直接短路，不再发网络请求", 0, requestCount.get())
        assertTrue(
            "黑名单命中应直接返回不可交易",
            r.isFailure && r.exceptionOrNull() is NonTradableAssetException
        )
    }

    // ---------- 7. 源统计：分片结果 / 熔断归类 / 成败计数 ----------

    @Test
    fun `批量成功_记录成功数分片结果主机与耗时`() = runBlocking {
        val client = recordingClient { req ->
            Thread.sleep(5)
            respond(200, tickers("BTCUSDT" to "67000", "ETHUSDT" to "3000"), req)
        }

        val map = UnifiedPriceService.prewarmCryptoPrices(
            listOf("BTC", "ETH", "USDT"),
            forceRefresh = true,
            client = client
        ).getOrThrow()
        assertEquals("稳定币锚定 1.0 也进 map，但不算批量成功", 3, map.size)

        val stat = UnifiedPriceService.cryptoSourceStatsSnapshot().single()
        assertEquals("币安-镜像", stat.source)
        assertEquals("data-api.binance.vision", stat.host)
        assertEquals("只按批量实际回填的 code 数计成功（USDT 未发请求不计数）", 2, stat.success)
        assertEquals(0, stat.sourceLevelFailure)
        assertEquals(0, stat.symbolLevelFailure)
        assertEquals(1, stat.batchShards)
        assertEquals(0, stat.batchFailedShards)
        assertTrue("耗时必须被记录", stat.durationMs >= 5)
        assertNull(stat.degradedReason)
    }

    /**
     * 诊断（2026-11-12 起）：币安的源统计行从轮次汇总里消失、146 个加密资产没有价格血缘。
     *
     * 根因是批量预取在 `RoundSourceFailureScope` 之外调用 → `currentRoundId()` 取 0
     * → 统计写进 0 号桶；而批量命中的价走 `getPrice` 的 batchResult 短路，
     * 不经过逐标的血缘上报。这里把预取放进轮次上下文，钉死两件事：
     * 1. 统计记到本轮（0 号桶读不到）；
     * 2. 批量回填的每个 code 都补上了本轮血缘。
     */
    @Test
    fun `轮次上下文内的批量成功_统计记到本轮且按code补血缘`() = runBlocking {
        val roundId = 4242
        PriceLineageRecorder.resetForTesting()
        try {
            val client = recordingClient { req ->
                respond(200, tickers("BTCUSDT" to "67000", "ETHUSDT" to "3000"), req)
            }

            val map = withContext(RoundSourceFailureScope(roundId)) {
                UnifiedPriceService.prewarmCryptoPrices(
                    listOf("BTC", "ETH", "USDT"),
                    forceRefresh = true,
                    client = client
                ).getOrThrow()
            }
            assertEquals(3, map.size)

            assertTrue(
                "统计不得再落进 0 号桶（那正是轮次汇总读不到的原因）",
                UnifiedPriceService.cryptoSourceStatsSnapshot(0).isEmpty()
            )
            val stat = UnifiedPriceService.cryptoSourceStatsSnapshot(roundId).single()
            assertEquals("批量实际回填 2 个，稳定币锚定价不计成功", 2, stat.success)
            assertEquals(1, stat.batchShards)

            val lineage = PriceLineageRecorder.snapshot()
            assertEquals("批量成功回填的 code 都应补上血缘", setOf("BTC", "ETH", "USDT"), lineage.keys)
            lineage.values.forEach { record ->
                assertEquals("血缘必须归属本轮", roundId, record.roundId)
                assertEquals("来源应为币安", SourceIds.BINANCE, record.sourceId)
            }
        } finally {
            PriceLineageRecorder.resetForTesting()
            UnifiedPriceService.discardSourceStats(roundId)
        }
    }

    @Test
    fun `批量451_记源级失败与地区封锁降级原因`() = runBlocking {
        val codes = (1..10).map { "TOK$it" }
        val client = recordingClient { req ->
            respond(451, """{"code":0,"msg":"Service unavailable from a restricted location."}""", req)
        }

        UnifiedPriceService.prewarmCryptoPrices(codes, forceRefresh = true, client = client)

        val stat = UnifiedPriceService.cryptoSourceStatsSnapshot().single()
        assertEquals(0, stat.success)
        assertEquals("整片失败按受影响交易对数记源级失败", 10, stat.sourceLevelFailure)
        assertEquals("HTTP 451 地区封锁", stat.lastFailureReason)
        assertEquals(1, stat.batchShards)
        assertEquals(1, stat.batchFailedShards)
        // 第一次 451 还没到粘死阈值（2），归类为「熔断中」而不是「粘死」
        assertEquals("HTTP 451/403 地区封锁，主机熔断中", stat.degradedReason)
    }

    @Test
    fun `451粘死后的下一轮_不发请求且归类为粘死`() = runBlocking {
        val codes = (1..3).map { "TOK$it" }
        val regionBlockedClient = recordingClient { req ->
            respond(451, """{"code":0,"msg":"Service unavailable from a restricted location."}""", req)
        }

        // 连续两轮 451 达到地区封锁阈值 → 粘死
        repeat(BinanceHostGate.REGION_BLOCKED_FAIL_THRESHOLD) {
            UnifiedPriceService.prewarmCryptoPrices(codes, forceRefresh = true, client = regionBlockedClient)
        }
        assertTrue(BinanceHostGate.regionBlockedForTesting())

        // 新的一轮：本轮统计清零，闸门应直接拒绝，一个请求都不发
        UnifiedPriceService.resetSourceStats()
        requestCount.set(0)
        val neverHit = recordingClient { req -> respond(200, tickers("BTCUSDT" to "1"), req) }
        UnifiedPriceService.prewarmCryptoPrices(codes, forceRefresh = true, client = neverHit)

        assertEquals("粘死后本轮不应再发任何请求", 0, requestCount.get())
        val stat = UnifiedPriceService.cryptoSourceStatsSnapshot().single()
        assertEquals(0, stat.success)
        assertEquals("没发请求就不能虚增源级失败", 0, stat.sourceLevelFailure)
        assertEquals("HTTP 451/403 地区封锁，主机熔断粘死，本轮未请求", stat.degradedReason)
        assertNull("没有批量请求时不用 0 占位", stat.batchShards)
        assertNull(stat.batchFailedShards)
    }

    @Test
    fun `整片400切小重试_记录符号级失败与降级原因`() = runBlocking {
        val valid = (1..10).map { "TOK$it" }
        val invalidCode = "LDSHIB2"
        val invalidPair = "SHIB2USDT"
        val client = recordingClient { req ->
            val asked = symbolsOf(req.url.toString())
            if (invalidPair in asked) {
                respond(400, """{"code":-1121,"msg":"Invalid symbol."}""", req)
            } else {
                respond(200, tickers(*asked.map { it to "100" }.toTypedArray()), req)
            }
        }

        UnifiedPriceService.prewarmCryptoPrices(
            valid + invalidCode,
            forceRefresh = true,
            client = client
        )

        val stat = UnifiedPriceService.cryptoSourceStatsSnapshot().single()
        assertEquals("切小重试拿到的 10 个合法标的不算失败", 10, stat.success)
        assertEquals("整片 400 不是源故障", 0, stat.sourceLevelFailure)
        assertEquals("只有坏码所在的子片记符号级失败", 1, stat.symbolLevelFailure)
        assertEquals("整片 400（无效交易对），已切小重试", stat.degradedReason)
        assertEquals(1, stat.batchShards)
        assertEquals("10 个合法标的最终拿到价，整片不算最终失败", 0, stat.batchFailedShards)
    }

    @Test
    fun `批量500_记录源级失败原因与失败分片`() = runBlocking {
        val client = recordingClient { req -> respond(500, "", req) }

        UnifiedPriceService.prewarmCryptoPrices(listOf("BTC"), forceRefresh = true, client = client)

        val stat = UnifiedPriceService.cryptoSourceStatsSnapshot().single()
        assertEquals(0, stat.success)
        assertEquals(1, stat.sourceLevelFailure)
        assertEquals("HTTP 500 服务端异常", stat.lastFailureReason)
        assertEquals(1, stat.batchShards)
        assertEquals(1, stat.batchFailedShards)
        // 5xx 按瞬断计 1 次（未达阈值仍 CLOSED），不应产生「已熔断」的降级原因
        assertNull(stat.degradedReason)
    }

    @Test
    fun `批量整片429记一次瞬断_逐只429达阈值后熔断短路不再打满全部标的`() = runBlocking {
        // P2-06 回归：整片 429 此前 type=null 不喂闸，逐只 429 也不记账 →
        // 分片失败后 100+ 只标的全部回落逐只、把限流窗口越拉越长。
        val codes = (1..12).map { "TOK$it" }
        val client = recordingClient { req ->
            respond(429, """{"code":-1003,"msg":"Too many requests"}""", req)
        }

        val map = UnifiedPriceService.prewarmCryptoPrices(
            codes, forceRefresh = true, client = client
        ).getOrNull()!!
        assertTrue("整片 429 时这些 code 不进 map（回落逐只）", map.isEmpty())
        assertEquals("一次预取只记一次瞬断", 1, BinanceHostGate.consecutiveFailuresForTesting())
        assertEquals(Phase.CLOSED, BinanceHostGate.phaseForTesting())

        val failures = codes.map { code -> UnifiedPriceService.getCryptoPrice(code, client = client) }
        assertTrue("429 风暴下逐只回落应全部失败", failures.none { it.isSuccess })
        assertEquals("逐只 429 累计到阈值应熔断", Phase.OPEN, BinanceHostGate.phaseForTesting())
        assertEquals(
            "逐只 429 最多再发 FAIL_THRESHOLD-1 次即短路，不是把 12 只全打完",
            1 + BinanceHostGate.FAIL_THRESHOLD - 1,
            requestCount.get()
        )
    }

    @Test
    fun `批量整片5xx也按瞬断计一次_单次未达阈值不熔断`() = runBlocking {
        val client = recordingClient { req -> respond(503, "", req) }

        UnifiedPriceService.prewarmCryptoPrices(
            listOf("BTC", "ETH"),
            forceRefresh = true,
            client = client
        )

        assertEquals("整片 503 记 1 次瞬断", 1, BinanceHostGate.consecutiveFailuresForTesting())
        assertEquals("1 次未达阈值 8，仍是 CLOSED", Phase.CLOSED, BinanceHostGate.phaseForTesting())
        assertEquals("5xx 不切小重试", 1, requestCount.get())
    }

    @Test
    fun `并发轮次隔离_加密批量的统计按roundId分开且reset只清本轮`() = runBlocking {
        // 回归：cryptoStats 从前是进程级单份、每轮开头 reset()。手动轮与后台 Worker
        // 并发时统计会互相清零/串数。现在每轮一份，快照只读指定轮。
        UnifiedPriceService.resetSourceStats(1)
        UnifiedPriceService.resetSourceStats(2)
        val client = recordingClient { req ->
            respond(200, tickers(*symbolsOf(req.url.toString()).map { it to "100" }.toTypedArray()), req)
        }

        withContext(RoundSourceFailureScope(1)) {
            UnifiedPriceService.prewarmCryptoPrices(
                listOf("BTC", "ETH"), forceRefresh = true, client = client
            )
        }
        withContext(RoundSourceFailureScope(2)) {
            UnifiedPriceService.prewarmCryptoPrices(
                listOf("BTC", "ETH", "BNB"), forceRefresh = true, client = client
            )
        }

        assertEquals(
            "round 1 只统计自己的 2 个成功",
            2,
            UnifiedPriceService.cryptoSourceStatsSnapshot(1).single().success
        )
        assertEquals(
            "round 2 只统计自己的 3 个成功",
            3,
            UnifiedPriceService.cryptoSourceStatsSnapshot(2).single().success
        )

        // reset 只清目标轮次：并发中的另一轮必须完整保留
        UnifiedPriceService.resetSourceStats(1)
        assertTrue(
            "reset(1) 后 round 1 应为空",
            UnifiedPriceService.cryptoSourceStatsSnapshot(1).isEmpty()
        )
        assertEquals(
            "reset(1) 不能清空并发中的 round 2",
            3,
            UnifiedPriceService.cryptoSourceStatsSnapshot(2).single().success
        )

        UnifiedPriceService.discardSourceStats(1)
        UnifiedPriceService.discardSourceStats(2)
    }

    /** 从批量请求 URL 里解出本次请求的 symbols 列表 */
    private fun symbolsOf(url: String): List<String> {
        val decoded = URLDecoder.decode(url, "UTF-8")
        val json = decoded.substringAfter("symbols=", "").substringBefore("&")
        return Regex("\"([A-Za-z0-9]+)\"").findAll(json).map { it.groupValues[1] }.toList()
    }

    // ---------- helpers ----------

    /** 记录请求次数与最后一次 URL 的假客户端 */
    @Test
    fun `批量响应里lastPrice为0或负数的标的丢弃_不写进结果且不拖累同片其它标的`() = runBlocking {
        val client = recordingClient { req ->
            respond(
                200,
                tickers("BTCUSDT" to "67000", "ETHUSDT" to "0", "BNBUSDT" to "-1", "SOLUSDT" to "150"),
                req
            )
        }

        val map = UnifiedPriceService.prewarmCryptoPrices(
            listOf("BTC", "ETH", "BNB", "SOL"),
            forceRefresh = true,
            client = client
        ).getOrNull()!!

        assertEquals(67000.0, priceOf(map, "BTC"), 1e-9)
        assertEquals(150.0, priceOf(map, "SOL"), 1e-9)
        assertFalse("lastPrice=0 不能作为有效报价写进结果", map.containsKey("ETH"))
        assertFalse("负价不能作为有效报价写进结果", map.containsKey("BNB"))
        assertEquals("非正价格不应触发切小重试", 1, requestCount.get())
    }

    private fun recordingClient(handle: (Request) -> Response): OkHttpClient =
        OkHttpClient.Builder().addInterceptor { chain ->
            requestCount.incrementAndGet()
            lastUrl.set(chain.request().url.toString())
            handle(chain.request())
        }.build()

    private fun respond(code: Int, body: String, request: Request): Response =
        Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message(if (code == 200) "OK" else "err")
            .body(body.toResponseBody("application/json".toMediaType()))
            .build()

    /** 币安批量行情响应体：JSON 数组，字段值是字符串数字（与真实接口一致） */
    private fun tickers(vararg symbolPrice: Pair<String, String>): String =
        symbolPrice.joinToString(",", prefix = "[", postfix = "]") { (symbol, price) ->
            """{"symbol":"$symbol","lastPrice":"$price","priceChange":"1.5",""" +
                """"priceChangePercent":"2.5","highPrice":"$price","lowPrice":"$price","volume":"1234.5"}"""
        }

    /** 币安单只行情响应体（与批量元素同字段，单对象而非数组） */
    private fun singleTicker(symbol: String, price: String): String =
        """{"symbol":"$symbol","lastPrice":"$price","priceChange":"1.5",""" +
            """"priceChangePercent":"2.5","highPrice":"$price","lowPrice":"$price","volume":"1234.5"}"""

    private fun priceOf(map: Map<String, AssetPrice>, code: String): Double =
        (map[code] as AssetPrice.Crypto).data.price

    private fun codeOf(map: Map<String, AssetPrice>, code: String): String =
        (map[code] as AssetPrice.Crypto).data.code
}
