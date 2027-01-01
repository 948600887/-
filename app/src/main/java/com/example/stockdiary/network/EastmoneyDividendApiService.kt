package com.example.stockdiary.network

import com.example.stockdiary.common.APIEndpoints
import com.example.stockdiary.common.Timeouts
import com.example.stockdiary.data.dividend.DividendData
import com.example.stockdiary.data.dividend.DividendDateValidator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.example.stockdiary.utils.AppLogger
import android.content.Context
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.IOException
import java.net.URLEncoder
import com.example.stockdiary.network.NetworkClient
import com.example.stockdiary.utils.StockCodeManager
import com.example.stockdiary.utils.getLatest
import kotlinx.coroutines.CancellationException

/** 东财分红分页上限：20 页 × 500 条远超正常分红历史，防止异常 pages 导致无限翻页。 */
private const val MAX_DIVIDEND_PAGES = 20

/**
 * 东方财富股票分红API服务
 * 使用 datacenter-web.eastmoney.com 接口获取股票分红数据
 */
class EastmoneyDividendApiService(private val context: Context) {
    
    internal var client: OkHttpClient = NetworkClient.fundClient

    /**
     * 「主机不可达」退避窗口（毫秒时间戳）：datacenter-web.eastmoney.com 的 DNS
     * 解析失败是确定性故障，批量接口撞到之后回退成逐只重试，每只都会再等满一个超时
     * 然后同样失败——实测整轮同步因此被拖到 40~60 秒，结果全是失败。
     *
     * ## 作用域是**实例**，不是「进程级」
     *
     * 本类是 `class` 而非 `object`，所以这个窗口跟着 service 实例走；实例数取决于持有方
     * （`DividendRepository.kt:37` 用 `by lazy` 持有一个），"进程级"的说法**不准确**，
     * 不要据此推断「一处置位全进程短路」。同名的进程级状态是
     * `EastmoneySkillApi.skillHostBlockedUntil`（那边才是 `object`），两者别混。
     * 与下方 [resetForTesting] 的说明保持一致。
     *
     * 与天天基金（fundf10，见 FundDividendApiService.hostUnreachableUntil）**分开记**：
     * 两个域名虽同属东财，但可能只有一个不通，共用窗口会误伤还能用的那个。
     */
    @Volatile
    internal var hostUnreachableUntil: Long = 0L

    /**
     * 测试专用复位：清掉「主机不可达」退避窗口，让下一次请求重新真正发出。
     *
     * ## 为什么需要它（体检第 9 条）
     *
     * 同族的 8 处熔断/退避状态都有 `resetForTesting()`（`BinanceHostGate`、`SourceCircuitBreaker`、
     * `StockDataManager`、`FundAPI`、`FundDividendApiService`），只有这里与
     * `EastmoneySkillApi.skillHostBlockedUntil` 没有。缺它的后果不是「测试少一条」，
     * 而是**一条用例把东财标成主机不可达之后，后续所有用例在退避窗口内静默短路**——
     * 只能靠进程重启恢复。配合 `maxParallelForks = 1`（串行），临床表现就是项目里
     * 反复出现的「偶发协程污染 / 重跑即绿」。
     *
     * 本字段是**实例**字段（本类是 `class`），所以只在多个用例共享同一个 service 实例时才
     * 会串味；仍然提供统一复位钩子，避免以后有人把它提成 `object` 或缓存实例时无声踩坑。
     *
     * 只复位窗口时间戳，**不动退避时长**（`hostUnreachableBackoffMs`）与任何判定逻辑。
     */
    internal fun resetForTesting() {
        hostUnreachableUntil = 0L
        HostTrafficGate.resetHostForTesting(HostTrafficGate.HOST_DATACENTER)
    }

    private val hostUnreachableBackoffMs = 60_000L
    
    suspend fun getDividendHistory(stockCode: String): Result<List<DividendData>> {
        val code = StockCodeManager.extractDigits(stockCode)
        return fetchBySecurityCode(code, code)
    }
    
    /**
     * 获取分红历史（支持指定市场前缀）
     * @param stockCode 股票代码
     * @param marketPrefix 市场前缀，如 "SH" 或 "SZ"，用于ETF等需要带市场的代码
     */
    suspend fun getDividendHistory(stockCode: String, marketPrefix: String?): Result<List<DividendData>> {
        val code = StockCodeManager.extractDigits(stockCode)
        val securityCode = if (marketPrefix != null) {
            // 东财 SECURITY_CODE 的标准形态是「市场前缀+代码」（如 SH510050），**不带点**。
            // 带点的 SH.510050 在这个 filter 上可能一条都匹配不到 —— 返回空被当成"确实没分红"，
            // 分红被静默丢掉且不会被失败计数捕获。这里统一拼成无点形态。
            "$marketPrefix$code"
        } else {
            code
        }
        return fetchBySecurityCode(securityCode, code)
    }
    
    /**
     * 获取分红历史（直接指定 SECURITY_CODE 格式）
     * @param securityCode 完整的 SECURITY_CODE 值，如 "SH.510050", "SH510050", "510050.SH"
     */
    suspend fun getDividendHistoryBySecurityCode(securityCode: String): Result<List<DividendData>> {
        return fetchBySecurityCode(securityCode, securityCode)
    }
    
    private suspend fun fetchBySecurityCode(securityCode: String, refererCode: String): Result<List<DividendData>> {
        return withContext(Dispatchers.IO) {
            // 主机不可达退避：DNS 都解析不了时，逐只重试只会让每只都白等一个超时
            if (System.currentTimeMillis() < hostUnreachableUntil) {
                AppLogger.w("东财主机不可达退避中，跳过 $securityCode 本次抓取", "EastmoneyDividend")
                return@withContext Result.failure(Exception("东财主机不可达退避中，跳过"))
            }
            if (HostTrafficGate.isBlocked(HostTrafficGate.HOST_DATACENTER)) {
                AppLogger.w("东财数据中心同域流量闸熔断中，跳过 $securityCode", "EastmoneyDividend")
                return@withContext Result.failure(Exception("东财数据中心同域流量闸熔断中，跳过"))
            }
            try {
                val allDividendList = mutableListOf<DividendData>()
                var currentPage = 1
                var totalPages = 1
                
                while (currentPage <= totalPages) {
                    if (HostTrafficGate.isBlocked(HostTrafficGate.HOST_DATACENTER)) {
                        return@withContext Result.failure(Exception("东财数据中心同域流量闸熔断中，跳过"))
                    }
                    HostTrafficGate.acquire(
                        HostTrafficGate.HOST_DATACENTER,
                        TrafficPriority.BACKGROUND
                    )
                    val baseUrl = "https://datacenter-web.eastmoney.com/api/data/v1/get"
                    val filter = "(SECURITY_CODE=\"${securityCode}\")"
                    val url = "$baseUrl?reportName=RPT_SHAREBONUS_DET&columns=ALL&filter=${URLEncoder.encode(filter, "UTF-8")}&pageNumber=$currentPage&pageSize=50&sortColumns=EX_DIVIDEND_DATE&sortTypes=-1&source=WEB&client=WEB"
                    
                    AppLogger.apiUrl("GET", url, "EastmoneyDividend")
                    
                    val request = Request.Builder()
                        .url(url)
                        .header("User-Agent", APIEndpoints.Headers.USER_AGENT_CHROME_120)
                        .header("Accept", "application/json")
                        .header("Referer", "https://emweb.securities.eastmoney.com/PC_HSF10/Dividend/index?type=web&code=$refererCode")
                        .build()
                    
                    val response = client.newCall(request).awaitResponse(Timeouts.REQUEST_HARD_DEADLINE_MS)
                    // use：body 读取抛异常（连接中断 / 解压失败）时也必须关闭连接，
                    // 原先是 string() 之后再 close()，异常路径会漏关、把连接池拖垮。
                    // readTextLimited：不信任声明长度、边读边计数，超 16MB 当本次失败——
                    // 一次异常响应就能把整个进程压到 OOM（Error，catch(Exception) 接不住）。
                    val responseText = response.use { resp ->
                        if (!resp.isSuccessful) {
                            val httpCode = resp.code
                            if (httpCode == HostTrafficGate.THROTTLE_HTTP_CODE ||
                                httpCode == HostTrafficGate.TOO_MANY_REQUESTS_HTTP_CODE
                            ) {
                                HostTrafficGate.markThrottled(
                                    HostTrafficGate.HOST_DATACENTER,
                                    "dividend:$securityCode",
                                    httpCode
                                )
                            }
                            // 非 2xx 一律当「源未应答」。绝不能落成「成功且无分红」：
                            // 上层据此写 markFetched + 7 天负缓存，一次接口抽风就让这只票停更一周。
                            AppLogger.w("HTTP $httpCode，按源未应答处理", "EastmoneyDividend")
                            return@withContext Result.failure(IOException("东财分红接口 HTTP $httpCode"))
                        }
                        ResponseBodyLimits.readTextLimited(resp.body)
                    }

                    if (responseText == null) {
                        AppLogger.w("响应体为空或超过读取上限，按源未应答处理", "EastmoneyDividend")
                        return@withContext Result.failure(IOException("东财分红接口响应体为空或超限"))
                    }

                    if (responseText.isEmpty()) {
                        AppLogger.w("响应为空，按源未应答处理", "EastmoneyDividend")
                        return@withContext Result.failure(IOException("东财分红接口返回空响应"))
                    }
                    
                    if (currentPage == 1) {
                        AppLogger.d("响应: ${responseText.take(500)}", "EastmoneyDividend")
                    }
                    
                    val jsonData = JSONObject(responseText)
                    val resultCode = jsonData.optInt("code", -1)
                    
                    if (resultCode != 0) {
                        AppLogger.w("API返回错误码: $resultCode, 消息: ${jsonData.optString("message")}", "EastmoneyDividend")
                        return@withContext Result.failure(IOException("东财分红接口错误码 $resultCode"))
                    }
                    
                    val result = jsonData.optJSONObject("result")
                    if (result == null) {
                        AppLogger.w("无result字段，按源未应答处理", "EastmoneyDividend")
                        return@withContext Result.failure(IOException("东财分红接口缺 result 字段"))
                    }
                    
                    // 分页上限兜底：服务端若忽略 pageNumber / 返回异常大 pages，无上限循环会反复
                    // 请求同一全量数据并堆出重复项。20 页 × 500 条远超正常分红历史。
                    totalPages = result.optInt("pages", 1).coerceIn(1, MAX_DIVIDEND_PAGES)
                    val data = result.optJSONArray("data")
                    
                    if (data == null || data.length() == 0) {
                        AppLogger.d("无分红数据", "EastmoneyDividend")
                        break
                    }
                    
                    for (i in 0 until data.length()) {
                        // 单行非对象不能拖垮整批（否则整块失败退回逐只查询，请求数放大）
                        val item = data.optJSONObject(i) ?: continue
                        mapDividendItem(item, securityCode)?.let { allDividendList.add(it) }
                    }
                    
                    currentPage++
                }
                
                allDividendList.sortByDescending { it.date }
                
                AppLogger.d("解析到 ${allDividendList.size} 条分红数据", "EastmoneyDividend")
                Result.success(allDividendList)
                
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLogger.e("获取分红数据失败: ${e.message}", e, "EastmoneyDividend")
                // DNS 解析失败是确定性故障：本轮后续标的必然同样失败，整段时间内短路跳过，
                // 把「标的数 × 一个超时」的纯等待压成一次
                if (isHostUnreachable(e)) {
                    hostUnreachableUntil = System.currentTimeMillis() + hostUnreachableBackoffMs
                    AppLogger.w("东财主机不可达（DNS 解析失败），本轮退避 60s", "EastmoneyDividend")
                }
                Result.failure(e)
            }
        }
    }
    
    /**
     * 把接口返回的一条记录映射成 [DividendData]。
     *
     * 抽出来是为了让批量查询与逐条查询共用同一套字段口径 ——
     * 两份映射逻辑迟早会因为一边改了另一边没改而给出不同结果，
     * 而这种事在分红金额上错一位就是一个数量级。
     *
     * @param ticker 回填给 [DividendData.ticker] 的代码。逐条查询时是**请求用的**代码，
     *              批量查询时必须是**接口返回的** SECURITY_CODE（可能带市场后缀），
     *              否则调用方没法把结果发回给对应的标的。
     */
    internal fun mapDividendItem(item: JSONObject, ticker: String): DividendData? {
        // 除息日过语义校验：trim + 取前 10 字符（接口给的是 "2023-12-19 00:00:00"）+
        // 真实日历日期。脏日期（2026-13-01 等）直接丢弃整条，不带进分红管线——
        // 它曾让消费端 month=13 炸 IndexOutOfBounds（见 DividendDateValidator 注释）。
        val exDate = DividendDateValidator.normalizeOrNull(item.optString("EX_DIVIDEND_DATE", ""))
            ?: return null
        val pretaxBonus = item.optDouble("PRETAX_BONUS_RMB", -1.0)
        val noticeDate = item.optString("PLAN_NOTICE_DATE", "")
        val assignProgress = item.optString("ASSIGN_PROGRESS", "")

        if (pretaxBonus <= 0 ||
            (!assignProgress.contains("实施") && !assignProgress.contains("完毕"))) {
            return null
        }
        // 东方财富 PRETAX_BONUS_RMB 实际为每十股分红（如 10派280.2423元），
        // 与应用内 dividendPerShare（每十股分红）单位一致，无需转换
        return DividendData(
            ticker = ticker,
            date = exDate,
            dividend = 0.0,
            dividendPerShare = pretaxBonus,
            reportDate = if (noticeDate.isNotEmpty()) noticeDate.take(10) else ""
        )
    }

    /**
     * 一次查多个标的的分红历史。
     *
     * 东财这个接口的 filter 支持 `SECURITY_CODE in ("a","b",…)`，所以不必一个代码一个请求：
     * 实测一次请求带 6 个代码（含 ETF 的三种代码格式变体）返回 57 条记录。
     * 一次全量抓取 59 个代码 + ETF 的格式重试，逐条要 100 多个请求，合并后 1~2 个。
     *
     * **返回值的 [DividendData.ticker] 是接口给的 SECURITY_CODE**（可能带 `.SH` 之类的后缀），
     * 调用方要靠它把结果发回给对应标的，不能假设等于请求时传的代码。
     *
     * @param securityCodes 完整 SECURITY_CODE 列表；调用方负责把同一标的的多种格式都放进来
     */
    suspend fun getDividendHistoryBySecurityCodes(securityCodes: List<String>): Result<List<DividendData>> {
        if (securityCodes.isEmpty()) return Result.success(emptyList())
        return withContext(Dispatchers.IO) {
            // 批量是本轮第一个打的东财请求：它若已因主机不可达退避，整批直接跳过
            if (System.currentTimeMillis() < hostUnreachableUntil) {
                AppLogger.w("东财主机不可达退避中，跳过批量抓取", "EastmoneyDividendBatch")
                return@withContext Result.failure(Exception("东财主机不可达退避中，跳过"))
            }
            if (HostTrafficGate.isBlocked(HostTrafficGate.HOST_DATACENTER)) {
                AppLogger.w("东财数据中心同域流量闸熔断中，跳过批量抓取", "EastmoneyDividendBatch")
                return@withContext Result.failure(Exception("东财数据中心同域流量闸熔断中，跳过"))
            }
            try {
                val allDividendList = mutableListOf<DividendData>()
                var currentPage = 1
                var totalPages = 1

                while (currentPage <= totalPages) {
                    if (HostTrafficGate.isBlocked(HostTrafficGate.HOST_DATACENTER)) {
                        return@withContext Result.failure(Exception("东财数据中心同域流量闸熔断中，跳过"))
                    }
                    HostTrafficGate.acquire(
                        HostTrafficGate.HOST_DATACENTER,
                        TrafficPriority.BACKGROUND
                    )
                    val quoted = securityCodes.joinToString(",") { "\"$it\"" }
                    val filter = "(SECURITY_CODE in ($quoted))"
                    val url = "https://datacenter-web.eastmoney.com/api/data/v1/get" +
                        "?reportName=RPT_SHAREBONUS_DET&columns=ALL" +
                        "&filter=${URLEncoder.encode(filter, "UTF-8")}" +
                        "&pageNumber=$currentPage&pageSize=500" +
                        "&sortColumns=EX_DIVIDEND_DATE&sortTypes=-1&source=WEB&client=WEB"

                    AppLogger.apiUrl("GET", url, "EastmoneyDividendBatch")

                    val request = Request.Builder()
                        .url(url)
                        .header("User-Agent", APIEndpoints.Headers.USER_AGENT_CHROME_120)
                        .header("Accept", "application/json")
                        .header("Referer", "https://emweb.securities.eastmoney.com/PC_HSF10/Dividend/index?type=web&code=${securityCodes.first()}")
                        .build()

                    val response = client.newCall(request).awaitResponse(Timeouts.REQUEST_HARD_DEADLINE_MS)
                    // 同逐条路径：use 保证读取异常时也关连接，readTextLimited 给读取封顶
                    val responseText = response.use { resp ->
                        if (!resp.isSuccessful) {
                            val httpCode = resp.code
                            if (httpCode == HostTrafficGate.THROTTLE_HTTP_CODE ||
                                httpCode == HostTrafficGate.TOO_MANY_REQUESTS_HTTP_CODE
                            ) {
                                HostTrafficGate.markThrottled(
                                    HostTrafficGate.HOST_DATACENTER,
                                    "dividend-batch",
                                    httpCode
                                )
                            }
                            // 非 2xx 一律当「源未应答」。绝不能落成「成功且无分红」：
                            // 上层据此写 markFetched + 7 天负缓存，一次接口抽风就让这只票停更一周。
                            AppLogger.w("HTTP $httpCode，按源未应答处理", "EastmoneyDividend")
                            return@withContext Result.failure(IOException("东财分红接口 HTTP $httpCode"))
                        }
                        ResponseBodyLimits.readTextLimited(resp.body)
                    }

                    // 以下三类异常响应（空体/超限、业务错误码、缺 result）必须按「源未应答」
                    // 返回 failure：绝不能 break 后包装成 success(空/部分列表)，否则
                    // DividendBatchPrefetcher 会把整块标成「已问过且没有」跳过逐条回落，
                    // 上层还可能据此写 7 天负缓存；翻页中途出错也不能把前几页当完整历史。
                    if (responseText == null) {
                        AppLogger.w("批量响应体为空或超过读取上限，按源未应答处理", "EastmoneyDividendBatch")
                        return@withContext Result.failure(IOException("东财批量分红接口响应体为空或超限"))
                    }

                    if (responseText.isEmpty()) {
                        AppLogger.w("批量响应为空，按源未应答处理", "EastmoneyDividendBatch")
                        return@withContext Result.failure(IOException("东财批量分红接口返回空响应"))
                    }

                    val jsonData = JSONObject(responseText)
                    if (jsonData.optInt("code", -1) != 0) {
                        AppLogger.w(
                            "批量API返回错误码: ${jsonData.optInt("code", -1)}, 消息: ${jsonData.optString("message")}",
                            "EastmoneyDividendBatch"
                        )
                        return@withContext Result.failure(
                            IOException("东财批量分红接口错误码 ${jsonData.optInt("code", -1)}")
                        )
                    }

                    val result = jsonData.optJSONObject("result")
                    if (result == null) {
                        AppLogger.w("批量无result字段，按源未应答处理", "EastmoneyDividendBatch")
                        return@withContext Result.failure(IOException("东财批量分红接口缺 result 字段"))
                    }

                    totalPages = result.optInt("pages", 1).coerceIn(1, MAX_DIVIDEND_PAGES)
                    val data = result.optJSONArray("data")
                    if (data == null || data.length() == 0) {
                        AppLogger.d("批量无分红数据", "EastmoneyDividendBatch")
                        break
                    }

                    for (i in 0 until data.length()) {
                        // ticker 用**接口返回的** SECURITY_CODE，不是请求时传的 ——
                        // 同一个标的可能靠三种格式之一命中，只有用它才能对回去
                        val item = data.optJSONObject(i) ?: continue
                        val returnedCode = item.optString("SECURITY_CODE", "")
                        if (returnedCode.isNotBlank()) {
                            mapDividendItem(item, returnedCode)?.let { allDividendList.add(it) }
                        }
                    }

                    currentPage++
                }

                allDividendList.sortByDescending { it.date }
                AppLogger.d("批量解析到 ${allDividendList.size} 条分红数据", "EastmoneyDividendBatch")
                Result.success(allDividendList)

            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLogger.e("批量获取分红数据失败: ${e.message}", e, "EastmoneyDividendBatch")
                // 批量失败后调用方会回退成逐只重试。DNS 不可达时那批重试必然全部同样失败，
                // 先设上退避窗口，让逐只在入口就短路，整轮只付出一次超时代价
                if (isHostUnreachable(e)) {
                    hostUnreachableUntil = System.currentTimeMillis() + hostUnreachableBackoffMs
                    AppLogger.w("东财主机不可达（DNS 解析失败），本轮退避 60s，逐只回退将直接跳过", "EastmoneyDividendBatch")
                }
                Result.failure(e)
            }
        }
    }

    suspend fun getLatestDividend(stockCode: String): Result<List<DividendData>> {
        val result = getDividendHistory(stockCode)
        return if (result.isSuccess) {
            val allDividends = result.getOrNull() ?: emptyList()
            val latest = allDividends.getLatest()
            Result.success(latest)
        } else {
            result
        }
    }
}