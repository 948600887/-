package com.example.stockdiary.data.sync

import com.example.stockdiary.common.DateFormats
import com.example.stockdiary.common.MarketClock
import com.example.stockdiary.common.TradingCalendar
import com.example.stockdiary.data.repository.AssetRepository
import com.example.stockdiary.utils.AppLogger
import kotlinx.coroutines.CancellationException
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/**
 * 同步成功后「要不要存当日快照」的判定 + 落盘动作。
 *
 * 后台 [PriceSyncWorker] 一直有「同步成功→覆盖当日快照」，手动刷新路径从前没有：
 * 用户点一次全量刷新，价格全更新了，但当日的快照曲线点还是旧的，要等下一轮后台
 * Worker 才补上。这里补齐**全量手动刷新**这条路径。
 */

/** 与 [PriceSyncWorker] 同一日期格式（yyyy-MM-dd），别自创 */
private val SNAPSHOT_DATE_FORMATTER: DateTimeFormatter = DateFormats.ISO_DATE_FORMATTER

/**
 * 当日快照闸门：**北京时间 15:00 之后**才落点，交易日与非交易日同一口径。
 *
 * 为什么保留 15:00 这条门槛：
 * - 午休（11:30–13:00）那轮同步拿到的是上午的午间价，若照旧覆盖当日快照，
 *   历史曲线一整天都停在这个假点上；
 * - 15:00 前冷启动/手动保存拿到的还可能是上一交易日的隔夜价。
 *
 * 为什么不再要求「今天是交易日」：用户 2026-12-04 拍板「周末进入也要保存一次、
 * 点刷新也要保存，保存规则跟工作日一样」。周末/节假日 15:00 后落点用的是最近一次
 * 同步到的价（A 股通常是上一个交易日的收盘价），曲线会出现等值点——这是已接受的
 * 取舍，由 HANDOFF 记录。21:30 的基金补偿轮仍只对交易日触发
 * （[shouldAttemptCloseRefresh]），那是「取价」而非「落点」，两者互不影响。
 *
 * 纯函数，[now] 由调用方注入，JVM 单测可直接钉住 14:59 / 15:00 与周末边界。
 */
internal fun isSnapshotGateOpen(now: LocalDateTime = nowShanghai()): Boolean =
    !now.toLocalTime().isBefore(MarketClock.marketCloseTime)

/**
 * 历史页手动保存快照前是否需要提示「当前价可能不是今日收盘价」。
 *
 * 与落点闸门同一口径：**15:00 前一律提示，不区分交易日/非交易日**。盘中价与周末
 * 复用的上一个交易日价，保存后同样会被记成今日快照；周末提示文案里写清这一点
 * （见 `HistorySaveSnapshotDialog`）。提示只在用户点保存时出现一次，不生成常驻标签，
 * 也不计算「几分钟前」这类相对时间。
 */
internal fun shouldWarnIntradaySnapshot(now: LocalDateTime = nowShanghai()): Boolean =
    now.toLocalTime().isBefore(MarketClock.marketCloseTime)

/**
 * 纯判定：这次同步成功后该不该覆盖当日快照。
 *
 * 门槛与后台 [PriceSyncWorker] 对齐（`successCount > 0 || failedCount == 0`），
 * 再加用户拍板的「**截断不存**」：[SyncResult.truncatedByTimeLimit] 说明这一轮只同步了
 * 一部分标的（被时间预算砍断），此时存快照会把「部分新价 + 部分旧价」固化成当日快照，
 * 污染历史净值曲线——宁可这轮不存，等下次完整刷新或后台 Worker 补。
 *
 * 阶段 0 新增「**全跳过不存**」：`successCount == 0 && skippedCount > 0` 时这一轮
 * 一个价格都没更新（全被熔断/退市/停牌/过期缓存跳过），覆盖当日快照只是把上一轮
 * 的旧价再固化一次、还会让人以为今天刷新过，没有任何收益。
 *
 * 边界（逐条有单测钉死）：
 * - `truncatedByTimeLimit = true` → false（截断不存，优先级最高，即便全 0 也不存）；
 * - `successCount == 0 && skippedCount > 0` → false（全跳过：本轮无有效更新）；
 * - `successCount == 0 && failedCount > 0` → false（整轮全失败，没什么可存）；
 * - `successCount > 0` → true（有标的更新成功，值得固化，伴随跳过也照存）；
 * - `failedCount == 0` → true（含全 0 的极端：全退市组合一个都没同步、但也没失败、
 *   **skipped 也为空**，覆盖一次同日快照无害——本来就是同一批价）。
 */
fun shouldSaveSnapshotAfterSync(result: SyncResult): Boolean =
    snapshotSkipReason(result) == SnapshotSkipReason.NONE

/** 当日快照被跳过的原因（供日志归因与单测，[NONE] 表示可以存） */
internal enum class SnapshotSkipReason { NONE, TRUNCATED, NO_EFFECTIVE_UPDATE, FAILURE_RATE }

/**
 * 把「不存快照」逐条归因，判定与 [shouldSaveSnapshotAfterSync] 共用同一套分支。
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
 * 「基金净值时效」这一条子判据的**唯一定义**：20:00 公布当日净值之后，只要还有基金停在
 * T-1，这一轮就不是完整的收盘口径。
 *
 * ## 为什么单独抽出来（这是体检第 1 条的根因）
 *
 * 这条条件此前有三份字面量副本：
 * 1. [isSyncResultCompleteForSnapshot]（共享函数）；
 * 2. `saveTodaySnapshotIfEligible` 内联重写一遍；
 * 3. `ColdStartRefreshPolicy.shouldAdvanceLastSyncTimeAfterColdStart` 里的一份
 *    —— 而**只有它漏了 [TradingCalendar.isTradingDay] 守卫**。
 *
 * 漏守卫的代价是真实可见的：周末 21:00 打开 App，场外基金本就是 T-1
 * （`staleFundNavCount > 0` 属正常），第 3 处据此拒绝推进 `lastSyncTimeMillis`，
 * 于是下一个进程启动在 2 小时内又跑一轮全量——正是 `ColdStartRefreshPolicy:96-97`
 * 自述要避免的场景。三份副本里错一份，整套单测仍全绿，因为每份都被各自的用例
 * 「按自己的口径」钉住。收成一个函数后，改条件只改这里。
 *
 * 口径（三处必须一致，别再各写一遍）：
 * - **20:00 前** stale 属正常（当日净值本来就没出），不能据此否决白天临时点；
 * - **非交易日**（周末/长假）stale 也是正常——手里就是最近交易日的净值，照常放行。
 */
internal fun isFundNavStaleForSnapshot(
    result: SyncResult,
    now: LocalDateTime
): Boolean =
    TradingCalendar.isTradingDay(now) &&
        now.hour >= FUND_NAV_PUBLISH_HOUR &&
        result.staleFundNavCount > 0

/**
 * 一轮同步结果是否足以支撑一张「准确」的当日快照。
 *
 * 在 [snapshotSkipReason]（截断 / 全跳过 / 失败率过半）之外补一条**基金净值时效**
 * （[isFundNavStaleForSnapshot]）。该判定是「这一轮能否支撑准确当日快照」的**唯一入口**，
 * 供三条没有本轮结果、或需要额外收紧的落点复用：
 * - 每日兜底 [SnapshotWorker]；
 * - 冷启动 LEGACY 分支（数据新鲜、未补刷，但上一轮可能是截断/半旧）；
 * - 21:30 补偿与普通轮共用的 [saveTodaySnapshotIfEligible]；
 * - 导入后落点 [refreshTodaySnapshotAfterImport]。
 *
 * 失败率过半的**归因日志**不在这里发（纯函数不打日志），由调用方在拿到
 * [SnapshotSkipReason.FAILURE_RATE] 时自己补 WARN——判定收口了，排障信息不能跟着丢。
 */
internal fun isSyncResultCompleteForSnapshot(
    result: SyncResult,
    now: LocalDateTime = nowShanghai()
): Boolean {
    if (snapshotSkipReason(result) != SnapshotSkipReason.NONE) return false
    if (isFundNavStaleForSnapshot(result, now)) return false
    return true
}

/**
 * 同步成功后按 [shouldSaveSnapshotAfterSync] 判定，合格则覆盖当日快照。
 *
 * 「同日覆盖、以最后一次为准」由 [AssetRepository.replaceSnapshotForDate] 内部事务保证
 * （先删同日旧快照、再插入），这里**不**自己造去重逻辑。
 *
 * 失败隔离：[AssetRepository.replaceSnapshotForDate] 抛异常只记一笔日志，绝不向上抛——
 * 快照是刷新的附属动作，不能搞崩刷新完成态 / UI / Snackbar。
 * CancellationException 照旧重抛（项目铁律：取消不吞）。
 *
 * @param repository 资产仓库（VM 里现成的 container.assetRepository）
 * @param result 本轮同步结果，用于 [shouldSaveSnapshotAfterSync] 判定与跳过日志
 * @param tag 日志 tag（调用方 VM 名）
 * @return 是否真的落了当日快照。补偿轮据此判断能不能写「今晚已完成」标记：
 *   同步有效但快照没落（失败率过半 / 落盘失败）时不能标记完成，否则今日快照会永久停在午间价。
 *   其它调用方（DashboardVM / PortfolioVM）忽略返回值，行为不变。
 */
suspend fun saveTodaySnapshotIfEligible(
    repository: AssetRepository,
    result: SyncResult,
    tag: String,
    now: LocalDateTime = nowShanghai()
): Boolean {
    // 收盘闸门：只挡 15:00 前；15:00 后交易日与周末同一规则落点（周末用最近一次同步的价）。
    // 补偿轮在 21:30 后，天然满足；15:00–21:30 之间允许落临时点，供历史页/日历当天有数据可看。
    val today = now.toLocalDate().format(SNAPSHOT_DATE_FORMATTER)
    if (!isSnapshotGateOpen(now)) {
        AppLogger.i("未到 15:00（北京时间），本轮不写当日快照（避免午间价/隔夜价伪装收盘价）", tag)
        return false
    }
    // 手动修正优先于任何机器重算：createSnapshot 覆盖成功后必须清标记（旧修正已不成立），
    // 所以一旦覆盖，用户改过的金额与「手动修正」标签都不可恢复。冷启动链路早就有这道保护，
    // 同步/刷新链路漏了——后台 21:30 补偿或用户点一次刷新就能把刚改的今日点顶掉。
    if (repository.isSnapshotManuallyAdjusted(today)) {
        AppLogger.i("今日快照已被手动修正，本轮不覆盖（保留用户金额）: $today", tag)
        return false
    }
    val skipReason = snapshotSkipReason(result)
    // 失败率过半（或全失败）是唯一「本该有快照却没有」的静默分支：补一条 WARN，
    // 带上轮次与三项计数，事后能从日志判断当天净值为什么停在前一天，
    // 而不是只能猜「是不是刷新根本没跑」。
    //
    // 注意：这条 WARN 的**触发条件**必须留在这里（用 skipReason 读归因），
    // 不能因为完整性判定收口到 [isSyncResultCompleteForSnapshot] 就把它删掉——
    // 共享函数是纯函数、不打日志，排障依赖的 roundId + 三项计数只能由调用方输出。
    if (skipReason == SnapshotSkipReason.FAILURE_RATE) {
        AppLogger.w(
            "[轮次#${result.roundId}] 失败率过半，跳过当日快照：" +
                "success=${result.successCount}, failed=${result.failedCount}, " +
                "skipped=${result.skippedCount}",
            tag
        )
    }
    // 完整性判据收口：截断 / 全跳过 / 失败率过半 / 20:00 后基金仍是 T-1 一律不落点。
    // 与 [refreshTodaySnapshotAfterImport]、[SnapshotWorker]、冷启动 LEGACY 分支共用
    // 同一个 [isSyncResultCompleteForSnapshot]，不再在这里重写一遍条件。
    if (!isSyncResultCompleteForSnapshot(result, now)) {
        // 基金净值时效这一条（共享判据里的第二条）只有在此前没有任何 skipReason 时才成立，
        // 此时补一条带计数的 WARN，与 FAILURE_RATE 那条互斥、不重复输出。
        if (skipReason == SnapshotSkipReason.NONE) {
            // 20:00 后基金仍是 T-1：写下去就是「股票收盘价 + 旧净值」的混合点。
            // 无论补偿轮还是普通轮，都宁可留缺口等下一轮，也不固化一张假收盘点。
            AppLogger.w(
                "[轮次#${result.roundId}] 20:00 后仍有 ${result.staleFundNavCount} 只基金净值未更新到当日，" +
                    "跳过当日快照（不写混合日期点）",
                tag
            )
        }
        return false
    }
    return try {
        val snapshot = repository.replaceSnapshotForDate(today)
        if (snapshot != null) {
            AppLogger.i("全量刷新后已刷新当日快照: ${snapshot.date}, 净资产: ¥${snapshot.netAssets}", tag)
            true
        } else {
            AppLogger.w("全量刷新后刷新当日快照失败（不影响刷新结果）", tag)
            false
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        AppLogger.e("刷新当日快照失败（不影响刷新结果）: ${e.message}", e, tag)
        false
    }
}

/**
 * 导入落库（+ 导入后行情同步）之后刷新当日快照。
 *
 * 为什么需要它：导入改变了资产集合，首页/持仓/日历都会随 Room 自动更新，但历史页只读快照，
 * 不写的话「今天」这个点还停在导入前。导入后的同步（[SyncResult.successCount] > 0）已经给新资产补了价，
 * 此刻库里的资产/价格与页面显示完全一致，是写快照最合适的时机。
 *
 * 与 [saveTodaySnapshotIfEligible] 共用同一套完整性判据（[isSyncResultCompleteForSnapshot]）：
 * 截断、全跳过、失败率过半、20:00 后基金仍是 T-1 一律不落点。导入后的同步虽然只覆盖
 * 导入的标的，但此时库里的价格就是整张快照要用的价格；用同一口径否决，比拿「有成功就写」
 * 把混合价固化更安全。
 *
 * **这条 KDoc 此前是假的**：两处各自重写了一遍条件，谁也没调 [isSyncResultCompleteForSnapshot]。
 * 体检第 1 条把它收口成真正共用——本函数与 [saveTodaySnapshotIfEligible] 现在都直接调用它，
 * 改判据只需改那一处。两边剩下的差异只有各自的**前置条件**（本函数要求
 * `successCount > 0`，落点闸门与手动修正标记也各自先判），与完整性判据无关。
 *
 * ## 硬约束（调用方必须遵守）
 *
 * **调用方必须先完成 `PriceSyncCoordinator.sync`，并把该轮的 [SyncResult] 原样传入；
 * 未完成行情同步的导入入口不得调用本函数。** 少一次前置同步就调本函数，会用未取价的
 * 成交价（新建 Asset 无 `currentPrice` 时按 `purchasePrice` 估值）覆盖当日快照，且
 * `replaceSnapshotForDate` 会删当日全部旧快照并不可逆清掉当日手动调整记录。
 * 合规调用见 `HoldingSnapshotViewModel` / `BinanceImportViewModel`（都先 `sync` 再刷）；
 * 交割单导入入口刻意不补前置同步，因此**不调用**本函数，快照交给后台 Worker / 手动刷新补。
 */
suspend fun refreshTodaySnapshotAfterImport(
    repository: AssetRepository,
    result: SyncResult,
    tag: String,
    now: LocalDateTime = nowShanghai()
) {
    if (result.successCount <= 0) return
    val today = now.toLocalDate().format(SNAPSHOT_DATE_FORMATTER)
    // 导入不是「收盘后刷新」的例外：上午导入只能拿到午间价。周末 15:00 后按用户拍板的
    // 同一规则落点。与手动刷新/后台轮共用同一闸门，避免一个入口把其它链路口径冲掉。
    if (!isSnapshotGateOpen(now)) {
        AppLogger.i("未到 15:00（北京时间），导入后不写当日快照（避免午间价/隔夜价伪装收盘价）", tag)
        return
    }
    if (repository.isSnapshotManuallyAdjusted(today)) {
        AppLogger.i("今日快照已被手动修正，导入后不覆盖（保留用户金额）: $today", tag)
        return
    }
    if (!isSyncResultCompleteForSnapshot(result, now)) {
        AppLogger.w(
            "导入后同步不完整（截断/全跳过/失败率过半/基金仍 T-1），跳过当日快照：" +
                "success=${result.successCount}, failed=${result.failedCount}, " +
                "skipped=${result.skippedCount}, staleFundNav=${result.staleFundNavCount}",
            tag
        )
        return
    }
    try {
        // 与 [saveTodaySnapshotIfEligible] 同一时区口径：按 Asia/Shanghai 取今天，
        // 否则用户在境外（设备时区非北京时间）导入时，快照会落到设备时区的日期上。
        val snapshot = repository.replaceSnapshotForDate(today)
        if (snapshot != null) {
            AppLogger.i("导入后已刷新当日快照: ${snapshot.date}, 净资产: ¥${snapshot.netAssets}", tag)
        } else {
            AppLogger.w("导入后刷新当日快照失败（不影响导入结果）", tag)
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        AppLogger.e("导入后刷新当日快照失败（不影响导入结果）: ${e.message}", e, tag)
    }
}
