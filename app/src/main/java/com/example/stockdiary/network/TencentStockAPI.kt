package com.example.stockdiary.network

import com.example.stockdiary.common.APIEndpoints
import com.example.stockdiary.common.Result
import com.example.stockdiary.common.RoundSourceFailureScope
import com.example.stockdiary.common.Timeouts
import com.example.stockdiary.utils.AppLogger
import com.example.stockdiary.utils.FailureLogFormat
import com.example.stockdiary.utils.StockCodeManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.io.IOException

/**
 * 股票行情源接口。
 *
 * 实现：[SinaStockAPI]（新浪财经）、[TencentStockAPI]（腾讯财经）。
 * 由 `data/price/StockDataManager` 的多源容错链按用户偏好排序调用。
 */
interface StockAPI {
    suspend fun getStockData(stockCode: String): Result<SinaStockData>
}

/**
 * 腾讯财经API实现。
 *
 * 注意：本对象从已删除的 [StockAPIManager] 迁到这里——它是
 * `data/price/StockDataManager` 多源容错链的「腾讯」数据源，
 * 绝不可随入口归一被连带删除（那会让容错链少一条腿，
 * 且测试全绿也看不出来）。
 */
object TencentStockAPI : StockAPI {
    private const val TAG = "TencentStockAPI"
    private const val BASE_URL = "https://qt.gtimg.cn/q="

    /**
     * 解析所需的最小字段数。
     *
     * 下面**直接下标**取到的最大位置是 37（成交额），故门槛取 38。
     * 真实响应都是 50+ 字段；短于此说明响应不完整，按「字段数量不足」处理，
     * 而不是带着下标 3/4 的有效价格一路走到 fields[33] 才抛越界。
     */
    private const val MIN_FIELD_COUNT = 38

    private val client = NetworkClient.tencentClient.newBuilder()
        .addInterceptor { chain ->
            val request = chain.request().newBuilder()
                .addHeader("User-Agent", APIEndpoints.Headers.USER_AGENT_CHROME_123)
                .addHeader("Referer", "https://finance.qq.com")
                .build()
            chain.proceed(request)
        }
        .build()
    
    override suspend fun getStockData(stockCode: String): Result<SinaStockData> {
        return withContext(Dispatchers.IO) {
            val startedAt = System.currentTimeMillis()
            val roundId = RoundSourceFailureScope.currentRoundId()
            try {
                val formattedCode = formatStockCode(stockCode)
                val url = "${BASE_URL}$formattedCode"
                AppLogger.apiUrl("GET", url, TAG)
                
                val request = Request.Builder()
                    .url(url)
                    .build()
                
                if (HostTrafficGate.isBlocked(HostTrafficGate.HOST_TENCENT)) {
                    return@withContext Result.failure(IOException("腾讯行情同域流量闸熔断中"))
                }
                // 逐只价是后台高频只读：后台优先级、速率 6/s 与同步并发度一致。
                HostTrafficGate.acquire(HostTrafficGate.HOST_TENCENT, TrafficPriority.BACKGROUND)
                val response = client.newCall(request).awaitResponse(Timeouts.REQUEST_HARD_DEADLINE_MS)
                response.use {
                    if (!it.isSuccessful) {
                        if (it.code == HostTrafficGate.THROTTLE_HTTP_CODE ||
                            it.code == HostTrafficGate.TOO_MANY_REQUESTS_HTTP_CODE
                        ) {
                            HostTrafficGate.markThrottled(
                                HostTrafficGate.HOST_TENCENT,
                                "tencent:$formattedCode",
                                it.code
                            )
                        }
                        val errorMsg = "API响应错误: ${it.code} ${it.message}"
                        AppLogger.e(
                            FailureLogFormat.failureLine(
                                roundId, formattedCode, TAG, errorMsg,
                                System.currentTimeMillis() - startedAt
                            ),
                            tag = TAG
                        )
                        return@withContext Result.failure(IOException(errorMsg))
                    }

                    val responseBody = it.body
                    if (responseBody == null) {
                        AppLogger.e(
                            FailureLogFormat.failureLine(
                                roundId, formattedCode, TAG, "API返回空数据",
                                System.currentTimeMillis() - startedAt
                            ),
                            tag = TAG
                        )
                        return@withContext Result.failure(IOException("API返回空数据"))
                    }

                    val text = responseBody.use { body -> body.string() }
                    AppLogger.d("响应长度: ${text.length} | $formattedCode", TAG)

                    val suspended = booleanArrayOf(false)
                    val stockData = parseTencentData(text, formattedCode, suspended)
                    if (stockData != null) {
                        AppLogger.d("成功解析股票: ${stockData.name} (${stockData.code}), 价格: ${stockData.price}", TAG)
                        return@withContext Result.success(stockData)
                    } else if (suspended[0]) {
                        // 响应里有这只票但报价无效＝停牌。这不是数据源故障，
                        // 不能走「未获取到股票数据」那条会被累计失败次数的路径。
                        AppLogger.i(
                            FailureLogFormat.skipLine(
                                roundId, formattedCode, TAG, "无有效报价（疑似停牌）",
                                System.currentTimeMillis() - startedAt
                            ),
                            tag = TAG
                        )
                        return@withContext Result.failure(QuoteSuspendedException(formattedCode))
                    } else {
                        AppLogger.e(
                            FailureLogFormat.failureLine(
                                roundId, formattedCode, TAG, "未获取到股票数据，请检查股票代码",
                                System.currentTimeMillis() - startedAt
                            ),
                            tag = TAG
                        )
                        return@withContext Result.failure(IOException("未获取到股票数据，请检查股票代码"))
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLogger.e(
                    FailureLogFormat.failureLine(
                        roundId, stockCode, TAG, e.message,
                        System.currentTimeMillis() - startedAt
                    ),
                    e,
                    TAG
                )
                Result.failure(e)
            }
        }
    }
    
    /**
     * 格式化股票代码为腾讯格式
     */
    private fun formatStockCode(code: String): String {
        return StockCodeManager.normalizeSymbol(code)
    }
    
    /**
     * 解析腾讯财经返回的数据（已提为 internal 以可单测，见 TencentStockAPIParseTest）。
     *
     * 注意与 [SinaStockAPI.parseRealtimeData] 的差异：腾讯响应一次只取第一条
     * `v_xxx="..."` 匹配（[Regex.find] 而非 [Regex.findAll]），即批量响应只解析第一只。
     *
     * 腾讯API字段说明（以~分隔）：
     * 0: 未知 1: 股票名称 2: 股票代码 3: 当前价格 4: 昨收 5: 今开 6: 成交量(手)
     * 7: 外盘 8: 内盘 9: 买一价 10: 买一量 11: 买二价 12: 买二量 ... 19: 卖一价 20: 卖一量...
     * 29: 最近逐笔成交 30: 时间 31: 涨跌 32: 涨跌% 33: 最高价 34: 最低价 35: 价格/成交量(手)/成交额
     * 36: 成交量(手) 37: 成交额(万) 38: 换手率 39: 市盈率 40: 未知 41: 最高价 42: 最低价
     * 43: 振幅 44: 流通市值 45: 总市值 46: 市净率 47: 涨停价 48: 跌停价
     */
    internal fun parseTencentData(
        responseText: String,
        stockCode: String,
        suspended: BooleanArray = booleanArrayOf(false)
    ): SinaStockData? {
        try {
            // 腾讯API返回格式: v_sh600000="1~浦发银行~600000~9.99~10.00~9.98~..."
            // 变量名允许 `.`：美股类别股（腾讯 `usBRK.B`）的响应头就是 `v_usBRK.B="..."`。
            val pattern = Regex("v_([a-zA-Z0-9.$]+)=\"([^\"]*)\"")
            val matchResult = pattern.find(responseText)
            
            if (matchResult != null) {
                val code = matchResult.groupValues[1]
                if (SourceIdentityGuard.checkCode(stockCode, code) == SourceIdentity.MISMATCH) {
                    SourceIdentityGuard.record(
                        source = "tencent",
                        requestedCode = stockCode,
                        observedCode = code,
                        status = SourceIdentity.MISMATCH,
                        detail = "行情响应属于其他代码"
                    )
                    return null
                }
                val dataString = matchResult.groupValues[2]
                val fields = dataString.split("~")
                
                AppLogger.d("股票代码: $code, 字段数量: ${fields.size}", TAG)

                // 字段数门槛必须覆盖**我们实际直接取的最大下标**（37 = 成交额）。
                // 原门槛是 >= 11，短于 37 的响应会带着有效价格（下标 3/4）一路走到
                // fields[33] 才抛 IndexOutOfBounds，被外层 catch 吞成「未获取到股票数据」
                // —— 一只能取到价的白扔，还借异常做流程控制。抬高门槛后短响应走上面
                // 明确的「字段数量不足」分支，语义清晰、不依赖抛异常。
                if (fields.size >= MIN_FIELD_COUNT) {
                    val name = fields[1]
                    val price = fields[3].toDoubleOrNull() ?: 0.0
                    val open = fields[5].toDoubleOrNull() ?: 0.0
                    val prevClose = fields[4].toDoubleOrNull() ?: 0.0
                    val high = fields[33].toDoubleOrNull() ?: fields[5].toDoubleOrNull() ?: 0.0
                    val low = fields[34].toDoubleOrNull() ?: fields[6].toDoubleOrNull() ?: 0.0
                    val volume = fields[6].toLongOrNull() ?: 0L
                    val amount = fields[37].toDoubleOrNull() ?: fields[8].toDoubleOrNull() ?: 0.0
                    // 腾讯 A 股是紧凑时间戳（20261125161439），美股是
                    // "2026-11-24 16:00:01"。美股拆成日期/时间两段，避免界面把
                    // 整串日期时间同时当日期和当时间显示。
                    val rawDateTime = fields.getOrNull(30) ?: ""
                    val isUsCode = code.startsWith("us", ignoreCase = true)
                    val date = if (isUsCode && rawDateTime.contains(' ')) {
                        rawDateTime.substringBefore(' ')
                    } else {
                        rawDateTime
                    }
                    val time = if (isUsCode && rawDateTime.contains(' ')) {
                        rawDateTime.substringAfter(' ', "")
                    } else {
                        rawDateTime
                    }
                    
                    // 新增字段：市盈率、总市值、流通市值、换手率、市净率
                    val peRatio = fields.getOrNull(39)?.toDoubleOrNull() ?: 0.0  // 市盈率
                    val marketCap = fields.getOrNull(45)?.toDoubleOrNull() ?: 0.0  // 总市值(万)
                    val circulatingCap = fields.getOrNull(44)?.toDoubleOrNull() ?: 0.0  // 流通市值(万)
                    val turnoverRate = fields.getOrNull(38)?.toDoubleOrNull() ?: 0.0  // 换手率
                    val pbRatio = fields.getOrNull(46)?.toDoubleOrNull() ?: 0.0  // 市净率
                    val amplitude = fields.getOrNull(43)?.toDoubleOrNull() ?: 0.0  // 振幅
                    
                    // 停牌/集合竞价前：腾讯返回的现价是 0，昨收正常。
                    // 同 SinaStockAPI 的处理（见 SinaStockAPI.parseRealtimeData:415）：
                    // 拿 0 当现价会让市值归零并按 -100% 展示，这里退到昨收、涨跌记 0。
                    // 关键：change 必须用「回退后的价」反推，不能先拿原始 price 算再回退——
                    // 否则会出现「价格显示昨收、涨跌却 -100%」的自相矛盾（本就是这里的旧 bug）。
                    val hasValidPrice = price > 0
                    val effectivePrice = if (hasValidPrice) price else prevClose
                    if (effectivePrice <= 0) {
                        suspended[0] = true
                        // 停牌只在调用方落一行（带轮次/代码/源/耗时），这里不重复打印
                        return null
                    }

                    val change = if (hasValidPrice && prevClose > 0) price - prevClose else 0.0
                    val changePercent = if (hasValidPrice && prevClose > 0) (change / prevClose * 100) else 0.0

                    return SinaStockData(
                        code = code,
                        name = name,
                        open = open,
                        prevClose = prevClose,
                        price = effectivePrice,
                        high = high,
                        low = low,
                        volume = volume,
                        amount = amount,
                        date = date,
                        time = time,
                        change = change,
                        changePercent = changePercent,
                        peRatio = peRatio,
                        marketCap = marketCap,
                        circulatingCap = circulatingCap,
                        turnoverRate = turnoverRate,
                        pbRatio = pbRatio,
                        amplitude = amplitude
                    )
                } else {
                    AppLogger.d("字段数量不足: ${fields.size} | $stockCode", TAG)
                }
            } else {
                AppLogger.d("未匹配到股票数据: $stockCode", TAG)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.e("解析错误: $stockCode ${e.message}", e, TAG)
        }
        return null
    }
}
