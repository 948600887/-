package com.example.stockdiary.data.price

import com.example.stockdiary.common.nowShanghai
import java.time.LocalDateTime

/**
 * 「一轮同步结果能否落当日快照」的纯判定，从 data.sync/SyncSnapshotPolicy.kt 上移。
 *
 * 2027-01-01 迁到 data.price：repository 层（SnapshotRepository.refreshTodayAfterAssetChange）
 * 是它的生产调用方之一，留在 data.sync 会造成 repository → sync 的反向依赖
 * （与 SyncResultTypes 同步落点；common 曾因依赖问题被否）。判定与实现一字未改，
 * 只依赖 [SyncResult]（同包）与 common 的 nowShanghai，不含任何同步编排细节。
 */

/** 当日快照被跳过的原因（供日志归因与单测，[NONE] 表示可以存） */
internal enum class SnapshotSkipReason { NONE, TRUNCATED, NO_EFFECTIVE_UPDATE, FAILURE_RATE }

/**
 * 把「不存快照」逐条归因，判定与 [com.example.stockdiary.data.sync.shouldSaveSnapshotAfterSync]
 * 共用同一套分支。
 *
 * 抽出来的原因只有一条：**失败率过半**这条分支从前静默返回，日志里完全看不出
 * 「今天为什么没有快照」。判定与日志若各写一遍条件，日后调整门槛必然漂移，
 * 所以让两边都走这里。
 */
internal fun snapshotSkipReason(result: SyncResult): SnapshotSkipReason {
    if (result.truncatedByTimeLimit) return SnapshotSkipReason.TRUNCATED
    // 仅当「有跳过且零成功」时跳过；skipped 为空的全 0 极端保持原语义（保存）。
    if (result.successCount == 0 && result.skippedCount > 0) return SnapshotSkipReason.NO_EFFECTIVE_UPDATE
    // 大面积失败时不落点：把「少数新价 + 多数旧价」固化成当日净值，会让净值曲线
    // 出现一个用户无法解释的假尖峰/凹陷 —— 他只会以为当天真的这样，无从发现是同步失败。
    // 门槛取「成功不足一半」：1 成 1 败（50%）仍落点（信息量够用）；3 只成功 1 只（33%）
    // 则不落，那种比例已接近噪声。skipped 不计入分母 —— 它是刻意跳过（如加密未开自动同步），
    // 不代表「应该同步却没同步」。
    val attempted = result.successCount + result.failedCount
    if (attempted > 0 && result.successCount * 2 < attempted) return SnapshotSkipReason.FAILURE_RATE
    return SnapshotSkipReason.NONE
}

/**
 * 一轮同步结果是否足以落一张当日快照。
 *
 * 判据就是 [snapshotSkipReason] 的三条：**截断 / 全跳过 / 失败率过半**。本函数是
 * 「这一轮能否写当日快照」的**唯一入口**，下列入口全部经它（不许各自重写条件）：
 * - 每日兜底 `SnapshotWorker`；
 * - 冷启动 LEGACY 分支（`shouldWriteSnapshotAfterColdStartRefresh`）；
 * - 21:30 补偿与普通轮、以及手动刷新共用的
 *   [com.example.stockdiary.data.sync.saveTodaySnapshotIfEligible]；
 * - 导入后落点 [com.example.stockdiary.data.sync.refreshTodaySnapshotAfterImport]；
 * - 资产变更后刷新（`SnapshotRepository.refreshTodayAfterAssetChange`）。
 *
 * ## 2026-12-16：取消了「20:00 后基金仍是 T-1 不落点」（用户梦瑶拍板）
 *
 * 旧口径在此处还有第四条 `if (isFundNavStaleForSnapshot(result, now)) return false`：
 * 20:00 之后只要还有基金停在 T-1，就判这一轮不完整、不落快照，理由是「别把
 * 股票收盘价 + 昨天净值写成一张混合日期点」。
 *
 * 现场（12-16 晚间，证据在 `diag_20261216.txt`）：
 * - 20:00:45 后台轮先把当日快照写成 272520.76；
 * - 20:00:58 用户手动点刷新 → 20:00:59 轮次 `#17993731` 完成：262 个资产、
 *   成功 239 / 失败 0 / 跳过 23（其中 **21 只基金** `基金净值未更新`，即 T-1）；
 * - 20:00:59.806 旧判据打出
 *   `[WARN/DashboardVM] 20:00 后仍有 21 只基金净值未更新到当日，跳过当日快照`；
 * - 结果：首页已显示新价 272518.79，历史页仍停在 20:00:45 的 272520.76——
 *   「点了刷新，快照没更新，历史页还是旧数」，这就是她报的原始 bug。
 *
 * 她的新口径：**只要刷新有变动就落快照，不管基金净值是不是以前的价格（T-1）**。
 * 于是这一条被删掉：基金时效不再参与快照判定（`isFundNavStaleForSnapshot` 保留，
 * 只服务 `ColdStartRefreshPolicy.shouldAdvanceLastSyncTimeAfterColdStart` 的节流器推进）。
 *
 * ### 代价（已知并明确接受）
 *
 * 20:00 后落下来的当日点是**混合日期点**：股票/加密货币是今天的价，场外基金仍是最近一个
 * 交易日的净值。净值公布前 T-1 是常态，公布后仍 T-1 说明这一轮没抓到当日净值，这个点会
 * 偏低/偏高一点。补偿在后面：下一轮真拿到当日净值时会照常覆盖（同日先删后插、以最晚
 * 为准），曲线当天的点也随之修正。用户要的是「刷新了就得看得见」，不是「宁可留缺口也不
 * 写混合点」——这条取舍优先于旧理由。
 *
 * ### 保留的保护（一条都没拆）
 *
 * 截断 / 全跳过 / 失败率过半仍在 [snapshotSkipReason]：前者说的是「这一轮只同步了一部分
 * 标的」，后者说「一个价都没更新」，失败率过半说「多数是旧价、少数是新价，会固化假尖峰」。
 * 它们判的是**这一轮可不可信**，与「价格旧不旧」是两件事，用户否定的是后者。
 *
 * ### 关于 [now]
 *
 * 判定现在与时刻无关（基金时效已移出），[now] 不参与计算，保留只为不动 6 处调用点与
 * 既有单测的签名。**不要**顺手往这里塞任何时间条件：需要「20:00 后」「交易日」这类判断的
 * 只有 `isFundNavStaleForSnapshot`，那属于冷启动节流器。
 */
internal fun isSyncResultCompleteForSnapshot(
    result: SyncResult,
    @Suppress("UNUSED_PARAMETER") now: LocalDateTime = nowShanghai()
): Boolean = snapshotSkipReason(result) == SnapshotSkipReason.NONE
