package com.example.stockdiary.data.sync

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.example.stockdiary.data.dividend.DividendRecord
import com.example.stockdiary.data.dividend.reconcileDividendRecords
import com.example.stockdiary.database.Dividend
import com.example.stockdiary.database.StockDatabase
import com.example.stockdiary.network.FundAPI
import com.example.stockdiary.utils.AppLogger
import com.example.stockdiary.utils.StockCodeManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

/**
 * 分红对账（每日一次，**只告警、不自动删除**）。
 *
 * 用「累计净值 - 单位净值 ≈ 历史每份分红之和」这条恒等式，把库里的分红记录和
 * 基金自己的净值口径对一遍：一旦某只基金的差额明显大于/小于记录之和，就说明
 * 记录可能被串页污染或漏抓，打 WARN 留痕。
 *
 * ## 为什么只告警
 *
 * 对账看到的是「结果不自洽」，但**不能据此判断该删哪一边**（净值可能滞后、
 * 分红可能刚除息、记录也可能稍多）。自动删除一旦误判就会再次造成用户可见的收入缩水，
 * 所以这里只负责发现并记录，处置交给人工确认后的批量纠错（侧车指纹）。
 *
 * ## 成本
 *
 * 只查「库里确实有分红记录」的基金，且用轻量净值接口（约 2.5KB/只）；
 * 单轮预算 [RUN_BUDGET_MS]，请求之间留 [POLITE_INTERVAL_MS] 间隔。
 */
class DividendAuditWorker(
    context: Context,
    params: WorkerParameters
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        if (!PriceSyncPreferencesManager.getInstance(applicationContext).isAutoSyncEnabled()) {
            AppLogger.i("自动同步总开关已关闭，跳过分红对账", TAG)
            return Result.success()
        }

        return try {
            val all = StockDatabase.getInstance(applicationContext)
                .dividendDao()
                .getAllSync()
            if (all.isEmpty()) {
                AppLogger.i("库里没有分红记录，跳过分红对账", TAG)
                return Result.success()
            }

            val bySymbol = all.groupBy { it.symbol }
            val fundSymbols = bySymbol.keys.filter(::isFundLike)
            if (fundSymbols.isEmpty()) {
                AppLogger.i("库里没有基金类分红记录，跳过分红对账", TAG)
                return Result.success()
            }

            val today = MarketClock.today()
            val startedAt = System.currentTimeMillis()
            var checked = 0
            var mismatched = 0
            var skipped = 0

            AppLogger.i("分红对账开始：${fundSymbols.size} 只基金，预算 ${RUN_BUDGET_MS / 1000}s", TAG)

            for (symbol in fundSymbols) {
                if (System.currentTimeMillis() - startedAt > RUN_BUDGET_MS) {
                    AppLogger.i("分红对账达到时间预算，剩余标的下轮继续", TAG)
                    break
                }
                val pureCode = pureFundCode(symbol)
                if (pureCode == null) {
                    skipped++
                    continue
                }

                val info = try {
                    // 直连轻量净值源（不走 5 分钟缓存），确保拿到当天最新的 DWJZ/LJJZ
                    FundAPI.getFundInfo(pureCode)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    AppLogger.d("分红对账取净值失败[$symbol]: ${e.message}", TAG)
                    null
                }

                if (info == null) {
                    skipped++
                    delay(POLITE_INTERVAL_MS)
                    continue
                }

                val reconciliation = reconcileDividendRecords(
                    symbol = symbol,
                    dwjz = info.price,
                    ljjz = info.cumulativeNav,
                    navDate = info.date,
                    isMoneyFund = info.millionCopiesIncome != null,
                    records = bySymbol[symbol].orEmpty().map { it.toDividendRecord() },
                    today = today
                )
                if (reconciliation == null) {
                    skipped++
                } else {
                    checked++
                    if (!reconciliation.consistent) {
                        mismatched++
                        AppLogger.w(
                            "分红对账不一致[$symbol]：累计净值差=${"%.4f".format(reconciliation.expectedPerShare)}" +
                                "，记录累计=${"%.4f".format(reconciliation.actualPerShare)}" +
                                "，容差=${"%.4f".format(reconciliation.tolerance)}" +
                                "（净值日=${reconciliation.navDate}，只告警不自动删除）",
                            TAG
                        )
                    }
                }
                delay(POLITE_INTERVAL_MS)
            }

            AppLogger.i(
                "分红对账结束：检查 $checked 只、不一致 $mismatched 只、跳过 $skipped 只" +
                    "（耗时 ${(System.currentTimeMillis() - startedAt) / 1000}s，只告警不自动删除）",
                TAG
            )
            Result.success()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.e("分红对账异常: ${e.message}", e, TAG)
            Result.retry()
        }
    }

    private fun Dividend.toDividendRecord(): DividendRecord = DividendRecord(
        exDividendDate = date,
        dividendPerShare = amount.toString(),
        announceDate = "",
        fiscalYear = date.take(4),
        paymentDate = payDate
    )

    companion object {
        const val WORK_NAME = "com.example.stockdiary.DividendAuditWorker"

        /** 单轮预算 5 分钟：WorkManager 单次后台执行上限约 10 分钟，留足收尾余量。 */
        const val RUN_BUDGET_MS = 5 * 60_000L

        /** 两次净值请求之间的间隔，避免对轻量接口形成突发流量。 */
        const val POLITE_INTERVAL_MS = 300L

        private const val TAG = "DividendAuditWorker"

        /** 只对基金类标的对账：场外基金 / 场内基金 / LOF（股票没有 LJJZ 口径）。 */
        private fun isFundLike(symbol: String): Boolean {
            if (StockCodeManager.isOTCFund(symbol)) return true
            if (StockCodeManager.hasFundPrefix(symbol)) return true
            val pure = pureFundCode(symbol) ?: return false
            return when (StockCodeManager.classifyCode(pure)) {
                StockCodeManager.CodeCategory.EXCHANGE_FUND,
                StockCodeManager.CodeCategory.LOF -> true
                else -> false
            }
        }

        /** 去掉 fund_/sh/sz 前缀后的 6 位纯数字代码；非 6 位数字返回 null。 */
        private fun pureFundCode(symbol: String): String? {
            val pure = StockCodeManager.extractPureCode(StockCodeManager.stripFundPrefix(symbol))
            return pure.takeIf { it.length == 6 && it.all(Char::isDigit) }
        }
    }
}
