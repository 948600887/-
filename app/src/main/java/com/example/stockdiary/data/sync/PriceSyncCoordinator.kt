package com.example.stockdiary.data.sync

import android.content.Context
import com.example.stockdiary.data.price.SyncResult
import com.example.stockdiary.data.price.snapshotSkipReason
import com.example.stockdiary.data.repository.AssetRepository
import com.example.stockdiary.data.repository.PriceSyncPreferencesManager
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * 统一同步入口的薄协调器（G4）。
 *
 * 做三件事：**场景归一化** + **委托给 [AssetSyncManager.syncAllAssets]** +
 * **记录最近一轮全组合同步的完整性快照**。
 * - `forceRefresh` 完全由 [PriceSyncRequest.scenario] 推导（见 [deriveForceRefresh]）；
 * - `syncTrigger` 取 [SyncScenario.triggerLabel]，与 7 个调用方原先散落的文案对齐；
 * - 只有**全组合**场景才把 [SyncResult] 摘要写进 [PriceSyncPreferencesManager]，
 *   供没有本轮结果的兜底落点（每日快照 Worker / 冷启动 LEGACY）复用
 *   [snapshotSkipReason]；详情页、批量、导入这类局部同步不写，避免用局部失败率
 *   否决整张快照。分红 / 重排 / 快照 / 通知仍在调用方里，这里不接管。
 *
 * 本对象是「把散落的 `syncAllAssets` 调用点收敛到一个入口」的开关层；运行时行为与原先
 * 直接调用 `syncAllAssets` 完全一致（9 参逐一对齐），可整批 revert 回滚。
 */
object PriceSyncCoordinator {

    /** 进行中的全量同步轮数：用于把并发轮的旧快照写入合并到最后一轮，不再同分钟互覆盖。 */
    private val activeFullSyncCount = AtomicInteger(0)

    /** 是否有一轮全量同步正在进行（快照落点据此避免用库内半新半旧价抢先写一版）。 */
    internal fun isFullSyncInProgress(): Boolean = activeFullSyncCount.get() > 0

    /**
     * **仅测试用**接缝：在「已有一轮全量同步在途」的状态下执行 [block]，结束后恢复计数。
     *
     * P2-02 的回归点正是 `isFullSyncInProgress() == true` 这一刻（手动刷新 / 导入落点曾经被
     * 它吞掉）。计数是私有 `AtomicInteger`，JVM 单测里没有办法通过真实 `sync`（要 Context +
     * Room + 网络）造出这个前置状态，所以开一个 internal 接缝——与
     * `PriceLineage.resetForTesting` / `StockDataManager.seedCacheForTesting` 同一手法。
     * 只影响进程内计数，不参与任何生产判定。
     */
    internal suspend fun <T> withSimulatedFullSyncInProgressForTesting(block: suspend () -> T): T {
        activeFullSyncCount.incrementAndGet()
        try {
            return block()
        } finally {
            activeFullSyncCount.decrementAndGet()
        }
    }

    /**
     * 最近一次写入的「全量同步结果」的完成时间（单调闸门）。
     *
     * 旧轮被取消/看门狗截断后若比新轮晚收尾，不能用更旧的 SyncResult 覆盖
     * [PriceSyncPreferencesManager.setLastFullSyncResult] —— 否则快照兜底会拿旧轮的
     * 失败率/截断标记否决新轮已经完成的有效同步。
     */
    private val lastFullSyncRecordedAt = AtomicLong(0L)
    private val fullSyncRecordLock = Any()

    /**
     * 发起一轮同步：把请求归一化后原样委托给 [AssetSyncManager.syncAllAssets]。
     *
     * @return 底层同步引擎的 [SyncResult]
     */
    suspend fun sync(
        context: Context,
        repository: AssetRepository,
        request: PriceSyncRequest
    ): SyncResult {
        val forceRefresh = deriveForceRefresh(request.scenario)
        val syncTrigger = request.scenario.triggerLabel
        val isFullSync = request.scenario.recordsAsLastFullSync
        if (isFullSync) activeFullSyncCount.incrementAndGet()
        try {
            val result = AssetSyncManager.syncAllAssets(
                context = context,
                repository = repository,
                assets = request.assets,
                onProgress = request.onProgress,
                forceRefresh = forceRefresh,
                startTime = request.startTime,
                timeLimitMs = request.timeLimitMs,
                correctNames = request.correctNames,
                syncTrigger = syncTrigger
            )
            if (result.successCount > 0) {
                // 血缘必须由真正产出价格的这一轮自己落账；失败不能影响同步结果本身。
                runCatching {
                    val completedAt = result.roundCompletedAtMillis
                        .takeIf { it > 0L } ?: System.currentTimeMillis()
                    PriceSyncPreferencesManager.getInstance(context).recordPriceRound(
                        roundId = result.roundId,
                        completedAtMillis = completedAt,
                        successCount = result.successCount,
                        updatedAssetIds = result.succeededAssetIds
                    )
                }.onFailure {
                    com.example.stockdiary.utils.AppLogger.w(
                        "记录价格轮次血缘失败（快照 priceRound 退回旧口径）: ${it.message}",
                        "PriceSyncCoordinator"
                    )
                }
            }
            if (isFullSync) {
                val completedAt = result.roundCompletedAtMillis
                    .takeIf { it > 0L } ?: System.currentTimeMillis()
                val shouldRecord = synchronized(fullSyncRecordLock) {
                    if (completedAt < lastFullSyncRecordedAt.get()) {
                        false
                    } else {
                        lastFullSyncRecordedAt.set(completedAt)
                        true
                    }
                }
                if (shouldRecord) {
                    // 记录失败绝不能影响同步结果本身：兜底落点最坏退回旧口径。
                    runCatching {
                        PriceSyncPreferencesManager.getInstance(context)
                            .setLastFullSyncResult(result, completedAtMillis = completedAt)
                    }.onFailure {
                        com.example.stockdiary.utils.AppLogger.w(
                            "记录最近全量同步结果失败（兜底落点退回旧口径）: ${it.message}",
                            "PriceSyncCoordinator"
                        )
                    }
                } else {
                    com.example.stockdiary.utils.AppLogger.i(
                        "旧全量轮次晚于更新轮次收尾，跳过覆盖最近全量同步结果 [轮次#${result.roundId}]",
                        "PriceSyncCoordinator"
                    )
                }
            }
            return result
        } finally {
            if (isFullSync) activeFullSyncCount.decrementAndGet()
        }
    }

    /**
     * 哪些场景代表「整组合」同步、其完整性可以否决兜底快照落点。
     *
     * 排除 ASSET_DETAIL_REFRESH / PORTFOLIO_BATCH_REFRESH / HOLDING_SNAPSHOT_IMPORT /
     * BINANCE_IMPORT_BACKFILL：它们只同步局部标的，失败率不代表整张快照的可信度。
     */
    private val SyncScenario.recordsAsLastFullSync: Boolean
        get() = when (this) {
            SyncScenario.BACKGROUND_PERIODIC,
            SyncScenario.CLOSE_REFRESH_COMPENSATION,
            SyncScenario.COLD_START_STALE_REFRESH,
            SyncScenario.DASHBOARD_FULL_REFRESH,
            SyncScenario.PORTFOLIO_FULL_REFRESH,
            SyncScenario.SNAPSHOT_NIGHT_REFRESH -> true
            else -> false
        }

    /**
     * 由场景推导 `forceRefresh`。
     *
     * 仅 [SyncScenario.BACKGROUND_PERIODIC] 与 [SyncScenario.BINANCE_IMPORT_BACKFILL]
     * 为 `false`：
     * - 后台周期同步：分红走「24h TTL + 空结果 7 天」分层，股票仍按自身 TTL 自然刷新，
     *   不应每次强制重抓（见 [AssetSyncManager.syncAllAssets] 的后台调用点注释）；
     * - 币安导入回填：是对已落库持仓的补价，同样无需强制。
     * 其余场景（手动刷新 / 详情 / 持仓 / 快照保存 / **冷启动补刷**）一律 `true`，保证用户
     * 点刷新（或打开 App 触发兜底）拿到的是新价；冷启动补刷尤其不能为 `false`——
     * 非 force 的基金取价会因净值 TTL 还在有效期内直接跳过，那正是它要补救的现象。
     */
    internal fun deriveForceRefresh(scenario: SyncScenario): Boolean = when (scenario) {
        SyncScenario.BACKGROUND_PERIODIC,
        SyncScenario.BINANCE_IMPORT_BACKFILL -> false
        else -> true
    }
}
