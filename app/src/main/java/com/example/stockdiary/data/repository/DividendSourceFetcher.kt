package com.example.stockdiary.data.repository

import android.content.Context
import com.example.stockdiary.data.dividend.DividendRecord
import com.example.stockdiary.network.DividendService
import com.example.stockdiary.data.dividend.FuyaoCredentialsManager
import com.example.stockdiary.network.AnnualDividendLookup
import com.example.stockdiary.network.EastmoneyDividendApiService
import com.example.stockdiary.network.EastmoneyFundDividendAnnualApiService
import com.example.stockdiary.network.FundDividendApiService
import com.example.stockdiary.network.FundDividendFetchOutcome
import com.example.stockdiary.network.FuyaoDividendApiService
import com.example.stockdiary.network.FuyaoFetchOutcome
import com.example.stockdiary.network.SinaFundDividendApiService
import com.example.stockdiary.network.SinaFundDividendResult
import com.example.stockdiary.utils.AppLogger
import java.io.IOException
import kotlinx.coroutines.CancellationException

/**
 * 「数据源没应答」的信号 —— 与「问过了，确实没有分红」是两回事，不能混。
 *
 * 分红抓取的失败与空结果在 List 上完全同形（都是 emptyList），一旦把「没问到」
 * 记成「没有」，冷启动的只读缓存路径会把它当有效结论复用 7 天：
 * 预计分红 / 收息进度 / 日历全显示 0，**且界面没有任何错误提示**。
 * 所以每个数据源失败时抛本异常而不是返回 emptyList，由调用方汇总后决定
 * 这是不是真的「没有分红」。
 */
internal open class DividendSourceUnavailableException(message: String) : IOException(message)

/**
 * 分红抓取「不完整」的失败信号：数据源有应答，但最终有效记录数**少于库内已有自动记录数**。
 *
 * 2027-01-02 口径（用户拍板）：抓不到就报失败，绝不返回比库内更少的记录。
 * 残缺结果若当成功返回，上层会写 `markFetched` 把「这只已经抓过」固化 24h，
 * 并把残缺集合当成基线，漏掉的行永远补不回来；所以统一抛本异常，由
 * [DividendRepository.getDividendsBySymbol] 按失败处理（记失败退避、不写库、不写负缓存、保留旧值）。
 *
 * 继承 [DividendSourceUnavailableException] 使既有「失败 → markFailed + 保留旧值」路径
 * 原样复用，同时让测试与日志能区分「源全没应答」与「应答了但结果残缺」。
 */
internal class DividendIncompleteFetchException(
    val symbol: String,
    val fetchedCount: Int,
    val storedCount: Int
) : DividendSourceUnavailableException(
    "分红抓取不完整[$symbol]: 有效记录($fetchedCount)少于库内已有自动记录($storedCount)，按失败处理并保留旧值"
)

/**
 * 三个分红数据源的适配层（东财 / 新浪 / 天天基金）。
 *
 * 从 [DividendRepository] 外提：这里只负责「调接口并把应答映射成 [DividendRecord]」，
 * 不决定先问谁、批量还是逐条、失败后怎么退避 —— 那是编排层的事。
 * 所有失败一律转成 [DividendSourceUnavailableException]，语义与改造前一致。
 */
internal class DividendSourceFetcher(
    private val eastmoneyApi: EastmoneyDividendApiService,
    private val context: Context
) {
    private val sinaService = DividendService()
    private val fundDividendApi = FundDividendApiService()
    private val sinaFundDividendApi = SinaFundDividendApiService()
    private val annualDividendApi = EastmoneyFundDividendAnnualApiService()
    private val fuyaoDividendApi = FuyaoDividendApiService {
        FuyaoCredentialsManager.getInstance(context).loadApiKey()
    }

    /** 扶摇只有用户自己配置了 Key 才参与分红链；未配置时调用方必须完全跳过。 */
    fun isFuyaoConfigured(): Boolean =
        FuyaoCredentialsManager.getInstance(context).hasApiKey()

    /**
     * 扶摇分红（第三顺位，仅分红）。
     *
     * 返回的是三态结局：有记录 / 限流或退避 / 失败。**空记录也绝不能被上层当成
     * 「确实没分红」**（已知 110011 整只缺失），只能继续回落 fhsp。
     */
    suspend fun fetchFromFuyao(
        fundCode: String,
        onExchange: Boolean
    ): FuyaoFetchOutcome = fuyaoDividendApi.fetchDividendHistory(fundCode, onExchange)

    /**
     * 新浪基金分红 JSON（基金分红链第一顺位）。
     *
     * 失败一律转 [DividendSourceUnavailableException]；成功但空列表是**有效应答**，
     * 由仓库层结合基金档案与年度库判断能否当「确实没分红」。
     */
    suspend fun fetchFromSinaFund(
        fundCode: String,
        onExchange: Boolean
    ): SinaFundDividendResult {
        return try {
            val result = sinaFundDividendApi.fetchDividendHistory(fundCode, onExchange)
            result.getOrNull() ?: throw DividendSourceUnavailableException("新浪基金分红接口未应答[$fundCode]")
        } catch (e: CancellationException) {
            throw e
        } catch (e: DividendSourceUnavailableException) {
            throw e
        } catch (e: Exception) {
            AppLogger.w("新浪基金分红获取失败[$fundCode]: ${e.message}", "DividendRepository")
            throw DividendSourceUnavailableException("新浪基金分红获取失败[$fundCode]")
        }
    }

    /** 东财年度分红库（第二顺位 / 对账）。失败转源未应答。 */
    suspend fun fetchFromEastmoneyAnnual(fundCode: String): AnnualDividendLookup {
        return try {
            val result = annualDividendApi.findDividendHistory(fundCode)
            result.getOrNull()
                ?: throw DividendSourceUnavailableException("东财年度分红库未应答[$fundCode]")
        } catch (e: CancellationException) {
            throw e
        } catch (e: DividendSourceUnavailableException) {
            throw e
        } catch (e: Exception) {
            AppLogger.w("东财年度分红库查询失败[$fundCode]: ${e.message}", "DividendRepository")
            throw DividendSourceUnavailableException("东财年度分红库查询失败[$fundCode]")
        }
    }

    /** 基金档案是否存在；网络失败返回 null（未知），绝不当作「不存在」。 */
    suspend fun fundProfileExists(fundCode: String): Boolean? =
        sinaFundDividendApi.fundExists(fundCode)

    suspend fun fetchFromEastmoney(stockCode: String): List<DividendRecord> {
        return try {
            val result = eastmoneyApi.getDividendHistory(stockCode)
            if (result.isSuccess) {
                val dividendDataList = result.getOrNull() ?: emptyList()
                dividendDataList.map { divData ->
                    DividendRecord(
                        exDividendDate = divData.date,
                        dividendPerShare = divData.dividendPerShare.toString(),
                        announceDate = divData.reportDate ?: "",
                        fiscalYear = divData.date.take(4),
                        paymentDate = divData.paymentDate
                    )
                }
            } else {
                throw DividendSourceUnavailableException("东方财富分红接口未应答[$stockCode]")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: DividendSourceUnavailableException) {
            throw e
        } catch (e: Exception) {
            AppLogger.w("东方财富分红数据获取失败: ${e.message}", "DividendRepository")
            throw DividendSourceUnavailableException("东方财富分红数据获取失败[$stockCode]")
        }
    }

    suspend fun fetchFromFundApiForETF(fundCode: String): FundDividendFetchOutcome {
        return try {
            val result = fundDividendApi.getFundDividendHistoryOutcome(fundCode)
            if (result.isSuccess) {
                result.getOrNull() ?: throw DividendSourceUnavailableException(
                    "天天基金分红接口无结论(ETF)[$fundCode]"
                )
            } else {
                throw DividendSourceUnavailableException("天天基金分红接口未应答(ETF)[$fundCode]")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: DividendSourceUnavailableException) {
            throw e
        } catch (e: Exception) {
            AppLogger.w("ETF天天基金接口获取失败[${fundCode}]: ${e.message}", "DividendRepository")
            throw DividendSourceUnavailableException("天天基金分红获取失败(ETF)[$fundCode]")
        }
    }

    suspend fun fetchFromSina(stockCode: String, market: String): List<DividendRecord> {
        return try {
            val result = sinaService.fetchDividendData(stockCode, market)
            if (result.isSuccess) {
                result.getOrNull() ?: emptyList()
            } else {
                throw DividendSourceUnavailableException("新浪分红接口未应答[$stockCode]")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: DividendSourceUnavailableException) {
            throw e
        } catch (e: Exception) {
            AppLogger.w("新浪分红数据获取失败: ${e.message}", "DividendRepository")
            throw DividendSourceUnavailableException("新浪分红数据获取失败[$stockCode]")
        }
    }

    /** 带缓存破坏参数重抓一次，专用于「解析条数明显少于库里」的场外基金。 */
    suspend fun fetchFromFundApiFresh(fundCode: String): FundDividendFetchOutcome {
        return try {
            AppLogger.d("天天基金分红数据 cache-bust 重抓: $fundCode", "DividendRepository")
            val result = fundDividendApi.getFundDividendHistoryOutcome(fundCode, cacheBust = true)
            if (result.isSuccess) {
                result.getOrNull() ?: throw DividendSourceUnavailableException(
                    "天天基金分红接口无结论(cache-bust)[$fundCode]"
                )
            } else {
                throw DividendSourceUnavailableException("天天基金分红接口未应答(cache-bust)[$fundCode]")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: DividendSourceUnavailableException) {
            throw e
        } catch (e: Exception) {
            AppLogger.w("天天基金分红数据 cache-bust 重抓失败: ${e.message}", "DividendRepository")
            throw DividendSourceUnavailableException("天天基金分红数据获取失败(cache-bust)[$fundCode]")
        }
    }

    suspend fun fetchFromFundApi(fundCode: String): FundDividendFetchOutcome {
        return try {
            AppLogger.d("天天基金分红数据获取: $fundCode", "DividendRepository")
            val result = fundDividendApi.getFundDividendHistoryOutcome(fundCode)
            if (result.isSuccess) {
                result.getOrNull() ?: throw DividendSourceUnavailableException(
                    "天天基金分红接口无结论[$fundCode]"
                )
            } else {
                throw DividendSourceUnavailableException("天天基金分红接口未应答[$fundCode]")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: DividendSourceUnavailableException) {
            throw e
        } catch (e: Exception) {
            AppLogger.w("天天基金分红数据获取失败: ${e.message}", "DividendRepository")
            throw DividendSourceUnavailableException("天天基金分红数据获取失败[$fundCode]")
        }
    }
}
