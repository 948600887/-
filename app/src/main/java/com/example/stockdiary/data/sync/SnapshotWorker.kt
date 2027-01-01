package com.example.stockdiary.data.sync

import com.example.stockdiary.common.DataMaintenanceGate
import com.example.stockdiary.common.DateFormats
import com.example.stockdiary.data.price.isSyncResultCompleteForSnapshot
import com.example.stockdiary.common.nowShanghai
import com.example.stockdiary.data.prefs.SnapshotFloorPointStore
import com.example.stockdiary.data.repository.AssetRepository
import com.example.stockdiary.data.repository.PriceSyncPreferencesManager
import com.example.stockdiary.data.repository.SnapshotRepository
import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.example.stockdiary.database.AssetType
import com.example.stockdiary.utils.AppLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first

/**
 * 每日 21:40 兜底快照。
 *
 * 角色（P2-1）：
 * - **关闭自动价格同步**的用户：Worker 自己补一轮股票/基金（21:40 已过 20:00 净值公布点），
 *   拿到「收盘价 + 当日净值」后再落点；这类用户不再依赖 15:10（那时基金只能是 T-1），
 *   也不会因为没有后台轮次而整日没有快照。
 * - **开启自动同步**的用户：不在这里补刷（21:30 补偿是主路径），只复用最近一轮全量同步的
 *   完整性结果；若那一轮截断 / 全跳过 / 失败率过半，就不写混合点。
 *   （2026-12-16 起「20:00 后基金仍 T-1」不再拦落点，用户拍板：刷新有变动就写快照，
 *   混合日期点可接受，见 [isSyncResultCompleteForSnapshot]。）
 *
 * 准入与冷启动共用 [shouldCreateColdStartSnapshot]，先过共享的 [isSnapshotGateOpen]，
 * 再看：今天已有 15:00 后的收盘点 → 跳过；组合里有行情资产但从未同步过价 → 跳过；
 * 交易日要求 as-of 是今天，非交易日按用户拍板放宽；纯存款等仍按原行为落点。
 *
 * 另外空组合直接跳过：createSnapshot 对空组合同样返回 null，但在这里先拦一道，
 * 免得把「没什么可存」当成失败去 retry（retry 会退避重试，纯属浪费）。
 */
class SnapshotWorker(
    context: Context,
    params: WorkerParameters
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        // F-01：清空数据/恢复备份期间不补刷、不落快照、不补保底点
        if (DataMaintenanceGate.isActive()) {
            AppLogger.i("数据维护中，跳过本轮兜底快照", "SnapshotWorker")
            return Result.success()
        }
        return try {
            val now = nowShanghai()
            val todayDate = now.toLocalDate()
            val today = todayDate.format(DateFormats.ISO_DATE_FORMATTER)

            val repository = AssetRepository.getInstance(applicationContext)
            // 快照读走快照仓库本身（体检第 7 条：不再经 AssetRepository 的一行转发）
            val snapshotRepository = SnapshotRepository.getInstance(applicationContext)
            // 每日保底点：本次兜底若最终没写点，且当天仍一个点都没有，就补一个（一天最多一次）。
            // 只在「放弃」分支调用——21:40 之后的 Worker 重试仍要保留给出真正收盘点的机会。
            // M4：这里**不传 now**，让判定取「放弃这一刻」的时间（doWork 可能在 21:39 启动）。
            val floor: suspend () -> Unit = {
                saveFloorSnapshotIfDayEmpty(
                    context = applicationContext,
                    repository = repository,
                    snapshotRepository = snapshotRepository,
                    tag = "SnapshotWorker",
                    trigger = FloorSnapshotTrigger.WORKER_GIVE_UP
                )
            }
            val prefs = PriceSyncPreferencesManager.getInstance(applicationContext)
            val assets = repository.getAllAssets().first()
            // 与 createSnapshot 的判空口径完全一致：Asset.isDebt = 负债类型 或 负余额借币。
            // 只看 type.isLiability 会把「只有负余额加密」误判成有持仓，随后 createSnapshot
            // 返回 null，Worker 把它当失败去 Result.retry()，形成无意义的重试循环。
            if (assets.none { !it.isDebt }) {
                AppLogger.i("没有任何非债务持仓，跳过自动快照（不建 0 值快照）", "SnapshotWorker")
                return Result.success()
            }

            if (!prefs.isAutoSyncEnabled()) {
                // 关闭自动同步：21:40 自己补一次股票/基金。基金当日净值 20:00 后才公布，
                // 15:10 的兜底注定是 T-1；用户要的是「每天一个准确收盘点」。
                val priceAssets = assets.filter {
                    !it.isDebt && (it.type == AssetType.STOCK || it.type == AssetType.FUND)
                }
                if (priceAssets.isNotEmpty()) {
                    val result = try {
                        PriceSyncCoordinator.sync(
                            context = applicationContext,
                            repository = repository,
                            request = PriceSyncRequest(
                                scenario = SyncScenario.SNAPSHOT_NIGHT_REFRESH,
                                assets = priceAssets,
                                startTime = System.currentTimeMillis(),
                                timeLimitMs = NIGHT_SNAPSHOT_SYNC_TIME_LIMIT_MS
                            )
                        )
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        AppLogger.e("夜间快照补刷失败: ${e.message}", e, "SnapshotWorker")
                        return retryOrGiveUp("夜间快照补刷失败", floor)
                    }
                    if (!isSyncResultCompleteForSnapshot(result, now)) {
                        AppLogger.w(
                            "夜间快照补刷不完整（success=${result.successCount}, failed=${result.failedCount}, " +
                                "skipped=${result.skippedCount}, staleFundNav=${result.staleFundNavCount}），" +
                                "本轮不落点",
                            "SnapshotWorker"
                        )
                        return retryOrGiveUp("夜间快照补刷不完整", floor)
                    }
                    // 完整同步：推进节流器，避免用户紧接着打开 App 又触发一轮冷启动全量。
                    prefs.setLastSyncTimeMillis(System.currentTimeMillis())
                    AppLogger.i(
                        "夜间快照已补刷股票/基金：成功 ${result.successCount}，失败 ${result.failedCount}",
                        "SnapshotWorker"
                    )
                }
            } else {
                // 开启自动同步：不在这里补刷（21:30 补偿是主路径），只复用最近一轮全量结果。
                // 截断 / 全跳过 / 失败率过半时，绝不写混合点（12-16 起基金 T-1 不再拦）。
                // P2-04（2026-12-31）：只认今天那一轮；昨天的不完整记录不能跨日否决今晚的兜底落点。
                val lastFullSync = prefs.getLastFullSyncResult(todayDate)
                if (lastFullSync != null && !isSyncResultCompleteForSnapshot(lastFullSync, now)) {
                    AppLogger.i(
                        "最近一轮全量同步不完整（success=${lastFullSync.successCount}, " +
                            "failed=${lastFullSync.failedCount}, skipped=${lastFullSync.skippedCount}, " +
                            "staleFundNav=${lastFullSync.staleFundNavCount}），跳过夜间兜底快照",
                        "SnapshotWorker"
                    )
                    // 收盘点写不了，但「每天不能缺点」：兜底时刻已过且当天完全没点时补保底点。
                    floor()
                    return Result.success()
                }
            }

            val latestSnapshot = snapshotRepository.getLatestSnapshot()
            // 「今天已有收盘点」而不是「今天已有任意快照」：旧版午休价落下的点
            // （timestamp 早于 15:00）必须允许被今天收盘后的值覆盖。
            // H2：保底点也不算收盘点（timestamp 虽 ≥15:00，但它是强补的），
            // 否则 21:40 之后真正的收盘数据再也覆盖不进来。判据只此一份，见 isClosePointSnapshot。
            val closeSnapshotExistsToday = isClosePointSnapshot(
                snapshot = latestSnapshot,
                today = todayDate,
                floorPointDates = SnapshotFloorPointStore.getInstance(applicationContext).dates.value
            )

            // 与冷启动完全同一道准入，但把跳过原因拆成互斥的一条，排障时不用再猜
            // 是闸门没开、价格没到、还是今天已经有收盘点。
            val skipReason = coldStartSnapshotSkipReason(
                assets = assets,
                closeSnapshotExistsToday = closeSnapshotExistsToday,
                now = now,
                quoteAsOfDates = repository.getQuoteAsOfDates()
            )
            if (skipReason != ColdStartSnapshotSkipReason.NONE) {
                AppLogger.i(
                    "跳过 21:40 兜底快照：${describeColdStartSnapshotSkip(skipReason)}" +
                        "（$today，避免把午间价/隔夜价固化成当日净值）",
                    "SnapshotWorker"
                )
                // 收盘点不成立，但今天若一个点都没有，仍补一个可区分的保底点（每天不能缺点）。
                floor()
                return Result.success()
            }
            // 用户手改点不再有豁免（2026-12-19 裁决：刷新只改价格，份额是用户自己记的），
            // 兜底按当前持仓 × 当前价重算即可。
            val snapshot = repository.createSnapshot(today)
            if (snapshot != null) {
                AppLogger.i("收盘后兜底快照成功: ${snapshot.date}, 净资产: ¥${snapshot.netAssets}", "SnapshotWorker")
                Result.success()
            } else {
                AppLogger.w("兜底快照失败", "SnapshotWorker")
                Result.retry()
            }
        } catch (e: CancellationException) {
            // 存疑 1（2026-12-31）：维护期（恢复备份 / 清空数据）里的取消是**上游主动中止**，
            // 不是失败。原先一律重抛，WorkManager 会把这轮记成异常终态并按退避重试——
            // 用户刚恢复完备份，兜底快照又醒一次（还会去补保底点）。这里按成功收尾不重抛；
            // 闸未激活时照旧重抛（项目铁律：取消不吞，否则手动取消没法真正停下）。
            if (shouldSwallowCancellationDuringMaintenance()) {
                AppLogger.i(
                    "数据维护中，本轮兜底快照被取消按成功收尾（不重抛以免 WorkManager 记为异常）",
                    "SnapshotWorker"
                )
                return Result.success()
            }
            throw e
        } catch (e: Exception) {
            AppLogger.e("自动快照异常: ${e.message}", e, "SnapshotWorker")
            Result.retry()
        }
    }

    /** 夜间补刷失败/不完整：最多重试 [MAX_NIGHT_SNAPSHOT_RETRIES] 次，之后放行到下一天。 */
    private suspend fun retryOrGiveUp(reason: String, floor: suspend () -> Unit): Result =
        if (runAttemptCount < MAX_NIGHT_SNAPSHOT_RETRIES) {
            AppLogger.i("$reason，稍后重试（第 ${runAttemptCount + 1} 次）", "SnapshotWorker")
            Result.retry()
        } else {
            AppLogger.w("$reason，已达到夜间重试上限，今日不落点", "SnapshotWorker")
            // 最后一次机会也没成：当天若完全没有点，补一个保底点（非收盘点口径）。
            floor()
            Result.success()
        }

    companion object {
        const val WORK_NAME = "com.example.stockdiary.SnapshotWorker"

        /** 夜间补刷的时间预算：与 21:30 补偿同量级，避免长组合被看门狗砍断。 */
        private const val NIGHT_SNAPSHOT_SYNC_TIME_LIMIT_MS = 6 * 60 * 1000L

        /** 夜间补刷最多重试 2 次（WorkManager 退避），之后放行到下一天。 */
        private const val MAX_NIGHT_SNAPSHOT_RETRIES = 2
    }
}
