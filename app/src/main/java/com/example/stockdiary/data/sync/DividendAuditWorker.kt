package com.example.stockdiary.data.sync

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.example.stockdiary.common.DataMaintenanceGate
import com.example.stockdiary.common.MarketClock
import com.example.stockdiary.data.dividend.DividendRecord
import com.example.stockdiary.data.dividend.DividendReconcileDirection
import com.example.stockdiary.data.dividend.reconcileDividendRecords
import com.example.stockdiary.data.repository.DividendFetchStateStore
import com.example.stockdiary.data.repository.PriceSyncPreferencesManager
import com.example.stockdiary.database.Dividend
import com.example.stockdiary.database.StockDatabase
import com.example.stockdiary.network.FundAPI
import com.example.stockdiary.utils.AppLogger
import com.example.stockdiary.utils.StockCodeManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

/**
 * 分红对账（每周一次，**只告警、不自动删除**）。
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
 *
 * ## 孤儿记录（2026-12-10 起排除）
 *
 * 换标的不迁移历史（用户 2026-12-09 拍板），所以旧 symbol 下的分红会留在库里成为孤儿。
 * 对账只覆盖**当前资产 symbol 集合**下的记录：孤儿的差额对不上也没人需要处理，
 * 为它发净值请求、报不一致 WARN 纯属噪声（且在 5 分钟预算里白占名额）。
 * 只过滤读侧，不删数据。
 */
class DividendAuditWorker(
    context: Context,
    params: WorkerParameters
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        // F-01：清空数据/恢复备份期间不对账（读到的可能是半截状态）
        if (DataMaintenanceGate.isActive()) {
            AppLogger.i("数据维护中，跳过分红对账", TAG)
            return Result.success()
        }
        if (!PriceSyncPreferencesManager.getInstance(applicationContext).isAutoSyncEnabled()) {
            AppLogger.i("自动同步总开关已关闭，跳过分红对账", TAG)
            return Result.success()
        }

        return try {
            val db = StockDatabase.getInstance(applicationContext)
            val all = db.dividendDao().getAllSync()
            if (all.isEmpty()) {
                AppLogger.i("库里没有分红记录，跳过分红对账", TAG)
                return successResult()
            }

            // 只对账**当前资产**的分红（2026-12-10 口径对齐）。
            //
            // 换标的时用户已拍板「历史不迁移」，旧 symbol 下的分红原样留在库里，成为孤儿。
            // 孤儿不需要对账：它不进「我的」页笔数、也没有卡片会取它的价，
            // 每周为它白打一次净值请求、换季还可能每周报一条与用户无关的「不一致」WARN。
            // 这里只在**读侧**过滤，一行都不删、迁移策略不动（孤儿仍可被备份带出）。
            val currentSymbols = db.assetDao()
                .getAllAssetsSync()
                .mapNotNull { it.symbol }
                .toSet()
            val orphanCount = all.count { it.symbol !in currentSymbols }
            if (orphanCount > 0) {
                AppLogger.i(
                    "分红对账：忽略 $orphanCount 条孤儿分红（当前资产已无该 symbol，只跳过不删除）",
                    TAG
                )
            }
            val scoped = if (orphanCount == 0) all else all.filter { it.symbol in currentSymbols }
            if (scoped.isEmpty()) {
                AppLogger.i("当前资产下没有分红记录，跳过分红对账", TAG)
                return successResult()
            }

            val bySymbol = scoped.groupBy { it.symbol }
            val fundSymbols = bySymbol.keys.filter(::isFundLike)
            if (fundSymbols.isEmpty()) {
                AppLogger.i("库里没有基金类分红记录，跳过分红对账", TAG)
                return successResult()
            }

            val today = MarketClock.today()
            val startedAt = System.currentTimeMillis()
            val fetchStateStore = DividendFetchStateStore(applicationContext)
            var checked = 0
            var mismatched = 0
            var skipped = 0
            var splitSkipped = 0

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

                // 拆分/份额折算过的基金不适用「累计净值差 ≈ 分红之和」：折算前的名义
                // 每 10 份分红与折算后的净值差不同口径，强行对账只会长期误报（260101）。
                // 在发净值请求之前就跳过，既避免噪声也不浪费预算。
                if (fetchStateStore.hasSplit(symbol)) {
                    splitSkipped++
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
                        val directionText = when (reconciliation.direction) {
                            DividendReconcileDirection.RECORDS_MISSING -> "库里偏少，疑似分红漏抓/刷新滞后"
                            DividendReconcileDirection.RECORDS_EXCESS -> "库里偏多，疑似串页污染或拆分/折算口径"
                            DividendReconcileDirection.CONSISTENT -> "一致"
                        }
                        AppLogger.w(
                            "分红对账不一致[$symbol]：累计净值差=${"%.4f".format(reconciliation.expectedPerShare)}" +
                                "，记录累计=${"%.4f".format(reconciliation.actualPerShare)}" +
                                "（${reconciliation.recordCount} 条）" +
                                "，方向=$directionText" +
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
                    "（其中含拆分折算 $splitSkipped 只）" +
                    "（耗时 ${(System.currentTimeMillis() - startedAt) / 1000}s，只告警不自动删除）",
                TAG
            )
            successResult()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.e("分红对账异常: ${e.message}", e, TAG)
            Result.retry()
        }
    }

    /**
     * 对账完整跑完（含「确实没有可对账的记录」这类确定性结论）后落盘成功日期，
     * 供 [DividendAuditScheduler] 在下次启动时判断要不要追赶。
     * **自动同步总开关关闭的提前返回不算**：那是对账被有意停用，不是本周期已经跑过。
     */
    private fun successResult(): Result {
        DividendAuditScheduler.markSucceeded(applicationContext)
        return Result.success()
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
            val pure = StockCodeManager.fundRequestCode(symbol)
            return pure.takeIf { it.length == 6 && it.all(Char::isDigit) }
        }
    }
}
