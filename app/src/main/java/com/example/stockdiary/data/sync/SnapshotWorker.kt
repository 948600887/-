package com.example.stockdiary.data.sync

import com.example.stockdiary.common.DateFormats
import com.example.stockdiary.data.repository.AssetRepository
import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.example.stockdiary.utils.AppLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first

/**
 * 每日 15:10 兜底快照。
 *
 * 只服务「关闭自动价格同步」的用户：他们当天在收盘后手动刷过价，但没有其他链路落点。
 * 准入与冷启动共用 [shouldCreateColdStartSnapshot]，先过共享的 [isSnapshotGateOpen]
 * （已过 15:00；周末与交易日同一规则），再看：
 * - 今天已有 15:00 后的收盘点 → 跳过（不重复覆盖）；
 * - 组合里有行情资产但从未同步过价 → 跳过；交易日还要求 as-of 是今天（午间/隔夜旧价
 *   不落点），非交易日按用户拍板放宽为「刷过价即可」，周末记的是上一个交易日的价；
 * - 纯存款等静态资产没有「收盘价」概念，仍按原行为落点。
 *
 * 另外空组合直接跳过：createSnapshot 对空组合同样返回 null，但在这里先拦一道，
 * 免得把「没什么可存」当成失败去 retry（retry 会退避重试，纯属浪费）。
 */
class SnapshotWorker(
    context: Context,
    params: WorkerParameters
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        return try {
            val now = nowShanghai()
            val todayDate = now.toLocalDate()
            val today = todayDate.format(DateFormats.ISO_DATE_FORMATTER)

            val repository = AssetRepository.getInstance(applicationContext)
            val latestSnapshot = repository.getLatestSnapshot()

            // 「今天已有收盘点」而不是「今天已有任意快照」：旧版午休价落下的点
            // （timestamp 早于 15:00）必须允许被今天收盘后的值覆盖。
            val closeSnapshotExistsToday = latestSnapshot != null &&
                latestSnapshot.date == today &&
                latestSnapshot.timestamp >= closeTimeMillis(todayDate)

            val assets = repository.getAllAssets().first()
            // 与 createSnapshot 的判空口径完全一致：Asset.isDebt = 负债类型 或 负余额借币。
            // 只看 type.isLiability 会把「只有负余额加密」误判成有持仓，随后 createSnapshot
            // 返回 null，Worker 把它当失败去 Result.retry()，形成无意义的重试循环。
            if (assets.none { !it.isDebt }) {
                AppLogger.i("没有任何非债务持仓，跳过自动快照（不建 0 值快照）", "SnapshotWorker")
                return Result.success()
            }
            // 与冷启动完全同一道准入：15:00 前、今天已有收盘点、或组合里没有可用价才跳过。
            // 周末也按用户拍板的同一规则落点（用的是最近一次同步到的价）。
            if (!shouldCreateColdStartSnapshot(
                    assets,
                    closeSnapshotExistsToday,
                    now,
                    repository.getQuoteAsOfDates()
                )
            ) {
                AppLogger.i(
                    "未到 15:00、组合里没有已同步的行情价，或今天已有收盘点，跳过 15:10 兜底快照" +
                        "（避免把午间价/隔夜价固化成当日净值）",
                    "SnapshotWorker"
                )
                return Result.success()
            }
            // 用户手动修正优先：15:10 兜底与后台补偿一样是机器重算，覆盖会清掉修正标记，
            // 金额不可恢复。要重存请走历史页的显式「保存快照」。
            if (repository.isSnapshotManuallyAdjusted(today)) {
                AppLogger.i("今日快照已被手动修正，跳过 15:10 兜底覆盖: $today", "SnapshotWorker")
                return Result.success()
            }

            val snapshot = repository.createSnapshot(today)
            if (snapshot != null) {
                AppLogger.i("收盘后兜底快照成功: ${snapshot.date}, 净资产: ¥${snapshot.netAssets}", "SnapshotWorker")
                Result.success()
            } else {
                AppLogger.w("兜底快照失败", "SnapshotWorker")
                Result.retry()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.e("自动快照异常: ${e.message}", e, "SnapshotWorker")
            Result.retry()
        }
    }

    companion object {
        const val WORK_NAME = "com.example.stockdiary.SnapshotWorker"
    }
}
