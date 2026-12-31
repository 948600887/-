package com.example.stockdiary.data.price

import com.example.stockdiary.common.Result
import com.example.stockdiary.network.EastmoneySkillApi
import com.example.stockdiary.network.model.StockData
import com.example.stockdiary.utils.AppLogger
import com.example.stockdiary.utils.StockCodeManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import kotlinx.coroutines.CancellationException

/**
 * 妙想Skill数据源实现
 * 东方财富官方AI增强数据接口
 */
class SkillDataSource : StockDataSource {
    
    companion object {
        private const val TAG = "SkillDataSource"
    }
    
    override suspend fun getStockData(symbol: String): Result<StockData> = withContext(Dispatchers.IO) {
        try {
            // 进程级退避窗口内直接短路：不再向妙想Skill主机发请求；即便外层被 StockDataManager 的
            // executeWithRetry 包着，重试也会再次命中本短路——零网络、零重试堆叠（P7）
            if (EastmoneySkillApi.isSkillHostBlocked()) {
                AppLogger.w("妙想Skill主机退避中，跳过 $symbol", TAG)
                return@withContext Result.failure(Exception("妙想Skill主机退避中，稍后自动重试"))
            }
            when (val result = EastmoneySkillApi.queryStock("$symbol 最新行情")) {
                is Result.Success -> {
                    val stockData = parseStockData(result.data, symbol)
                    if (stockData != null) {
                        Result.success(stockData)
                    } else {
                        Result.failure("解析股票数据失败")
                    }
                }
                is Result.Error -> {
                    // describeError 兜底：message 为 null 时日志不能出现裸 "null"
                    val reason = describeError(result)
                    AppLogger.e("妙想Skill获取股票数据失败: $reason", Exception(reason), TAG)
                    Result.failure(Exception(reason))
                }
                else -> Result.failure("未知状态")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.e("妙想Skill获取股票数据异常: ${e.message}", e, TAG)
            Result.failure(e)
        }
    }
    
    override suspend fun getStockDataBatch(symbols: List<String>): Result<List<StockData>> = withContext(Dispatchers.IO) {
        try {
            // 与 getStockData 同一道退避短路：批量路径在退避窗口内同样零网络（P7）
            if (EastmoneySkillApi.isSkillHostBlocked()) {
                AppLogger.w("妙想Skill主机退避中，跳过批量获取(${symbols.size} 只)", TAG)
                return@withContext Result.failure(Exception("妙想Skill主机退避中，稍后自动重试"))
            }
            val results = mutableListOf<StockData>()
            val errors = mutableListOf<String>()
            
            for (symbol in symbols) {
                when (val result = EastmoneySkillApi.queryStock("$symbol 最新行情")) {
                    is Result.Success -> {
                        parseStockData(result.data, symbol)?.let { results.add(it) }
                    }
                    is Result.Error -> {
                        errors.add("$symbol: ${describeError(result)}")
                    }
                    else -> {
                        errors.add("$symbol: 未知状态")
                    }
                }
            }
            
            if (results.isNotEmpty()) {
                Result.success(results)
            } else {
                Result.failure("批量获取失败: ${errors.joinToString("; ")}")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.e("妙想Skill批量获取股票数据异常: ${e.message}", e, TAG)
            Result.failure(e)
        }
    }
    
    override fun getSourceName(): String = "妙想Skill"

    /**
     * 把 [Result.Error] 翻成可读的失败原因。
     *
     * Result.Error.message 是可空的：EastmoneySkillApi 抛了异常但没带文案时，
     * 直接插值会得到裸 "null"——诊断日志里一片「妙想Skill获取股票数据失败: null」，
     * 完全看不出失败原因。兜底顺序：显式 message → 异常 message →
     * 异常类名 + 安装提示。只改文案展示，不改失败判定。
     */
    private fun describeError(error: Result.Error): String {
        error.message?.takeIf { it.isNotBlank() }?.let { return it }
        error.exception.message?.takeIf { it.isNotBlank() }?.let { return it }
        return "未知错误（${error.exception.javaClass.name}），请检查妙想 Skill 是否已安装并运行"
    }
    
    override suspend fun isAvailable(): Boolean = withContext(Dispatchers.IO) {
        try {
            EastmoneySkillApi.queryStock("上证指数最新行情")
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            false
        }
    }
    
    private fun parseStockData(jsonString: String, fallbackSymbol: String): StockData? {
        return try {
            val json = JSONObject(jsonString)
            val dataObj = if (json.has("data")) {
                json.getJSONObject("data")
            } else {
                json
            }
            
            // 提取股票代码
            val code = dataObj.optString("code", 
                dataObj.optString("symbol", fallbackSymbol))
            
            // 处理市场前缀
            val symbol = StockCodeManager.normalizeSymbol(code)
            
            val price = dataObj.optDouble("price", 0.0)
            if (!price.isFinite() || price <= 0.0) {
                // 妙想返回文本里没有 price 字段时 optDouble 默认给 0.0。这里不能把它当成一条成功数据，
                // 否则 0 价会一路写进三级缓存、把持仓市值算成 0。
                AppLogger.w("妙想Skill未返回有效价格: $symbol price=$price", TAG)
                return null
            }

            // 昨收缺失时留 null，不填 0.0：填 0 会被缓存层当成「昨收 0」推算涨跌
            val prevClose = listOf("previousClose", "prevClose").firstNotNullOfOrNull { key ->
                dataObj.optDouble(key, Double.NaN).takeIf { it.isFinite() && it > 0.0 }
            }
            StockData(
                code = symbol,
                name = dataObj.optString("name", ""),
                price = price,
                // 妙想返回的文本不保证带涨跌字段：解析不到就留 null，
                // 由使用方按「无涨跌信息」处理，不拿 0.0 冒充持平
                change = null,
                changePercent = null,
                open = dataObj.optDouble("open", 0.0),
                high = dataObj.optDouble("high", 0.0),
                low = dataObj.optDouble("low", 0.0),
                volume = dataObj.optLong("volume", 0L),
                amount = dataObj.optDouble("amount", 0.0),
                yesterdayClose = prevClose,
                timestamp = System.currentTimeMillis()
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.e("解析妙想Skill股票数据失败: ${e.message}", e, TAG)
            null
        }
    }
}
