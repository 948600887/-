package com.example.stockdiary.data.sync

/**
 * 冷启动「数据过期就补一轮」的判定。
 *
 * ## 为什么需要它（这是设备侧限制，代码改不了系统行为）
 *
 * 2026-12-04 真机实测：21:33 打开 App 看到净资产 ¥271234.49，手动刷新后变 ¥270851.15（差 ¥382）。
 * 日志证据：15:07 / 19:10 两轮后台同步都跑过，但 19:10 那轮基金的 `navDate` 还是前一天的
 * （当日净值 20:00 才公布）；**21:30 那轮完全没有执行**（没有任何 `PriceSyncWorker` 记录），
 * 尽管调度日志 20:35 写着「下一轮提前到 21:30」——OPPO 的后台管理把 WorkManager 压了。
 * 用户直到 21:47 手动刷新（`forceRefresh=true`）才拿到当天净值。
 *
 * 系统限制改不了，所以加**前台兜底**：用户主动打开 App 时，如果手上的数据已经过期，
 * 就趁这次前台机会补一轮。代价是「打开 App 即有网络请求」，阈值因此取得不激进。
 *
 * ## 为什么阈值是 2 小时
 *
 * - 后台周期在非交易时段本来就是 4 小时一轮，2 小时意味着「明显比正常节奏更旧」才补；
 * - 场外基金净值 20:00 后才公布，晚上打开 App 时距 19:10 那轮可能只有 1~2 小时，
 *   阈值大于 2 小时会把「刚跨过净值公布时刻」这段最常见的痛点漏掉；
 * - 阈值太小时，用户频繁开关 App 会每次都触发一轮全量网络请求，
 *   在限流（514）面前属于主动制造风险。
 *
 * 与交易时段无关：要解决的恰恰是**非交易时段**（晚间净值公布后）打开 App 看不到新数据。
 */

/** 冷启动补刷的过期阈值：距上次成功同步超过 2 小时 */
internal const val STALE_ON_COLD_START_MS = 2 * 60 * 60 * 1000L

/**
 * 冷启动这一刻要不要补一轮价格同步。纯函数，JVM 单测可直接钉死边界。
 *
 * @param lastSyncMillis 上次**成功**同步的持久化时间戳（`PriceSyncPreferencesManager`），
 *        0 表示从未同步过
 * @param nowMillis 当前时间戳，默认取系统时钟；显式传入是为了单测
 * @param thresholdMs 过期阈值，默认 [STALE_ON_COLD_START_MS]
 *
 * 口径：
 * - **从未同步过 → true**：没有任何可用的新数据，打开就该补；
 * - **恰好等于阈值 → true**（`>=`）：避免「差 1 毫秒就不补」这种在边界上抖动的行为；
 * - **时间戳在未来 → true**：设备时钟被改过（或时区/时间被手动设置）时数据的新鲜度不可判，
 *   宁可补一轮。
 *
 * ## 注意：这个判定在「恰好等于阈值」与「未来时间戳」两处**不是单调的**
 *
 * `now-1ms → false` 而 `now+1ms → true`：时间戳一旦落到未来，判定从「不补」跳回「补」。
 * 这不是笔误，是时钟回拨的自愈入口——若改成单调（未来时间戳一律不补），
 * 用户把系统时间往前调过之后，这个判定会永久返回 false，兜底彻底失效。
 *
 * ## 「补完就自愈」是有条件的，别读成无条件
 *
 * 写回 `lastSyncTimeMillis` 的条件是 `successCount > 0`（见
 * `StockDiaryApplication.refreshPricesIfStale`）。所以：
 * - **至少一个标的成功** → 时间戳推进到今天，自愈完成；
 * - **全失败**（离线 / 源 514 / 所有标的失败）→ 时间戳不动，**每次冷启动都会再刷一轮全量**，
 *   直到某一轮有成功。行为上等价于「从未同步过」，是有意的重试语义，不是 bug。
 */
internal fun shouldRefreshOnColdStart(
    lastSyncMillis: Long,
    nowMillis: Long = System.currentTimeMillis(),
    thresholdMs: Long = STALE_ON_COLD_START_MS
): Boolean {
    if (lastSyncMillis <= 0L) return true
    if (thresholdMs <= 0L) return true
    val elapsed = nowMillis - lastSyncMillis
    // 负数 = 上次同步时间戳落在未来：时钟被改过，新鲜度不可判，补一轮。
    // 补刷成功（successCount > 0）才会把时间戳写回当前时钟，届时判定恢复正常；
    // 若那一轮全失败，下次冷启动会再来一次 —— 这是有意的重试语义。
    if (elapsed < 0L) return true
    return elapsed >= thresholdMs
}

/**
 * 一轮冷启动补刷的结束状态，用来把「本轮到底完不完整」传给快照判定。
 *
 * 为什么不能只返回 [SyncResult]：被取消时根本没有结果对象（CancellationException 直接向上抛），
 * 「未触发」也不是同步结果。快照写入必须能区分这几种情况，否则只能像从前那样
 * 「无论补刷结果如何都补一条」，把部分新价 + 部分旧价固化成当日净值。
 */
internal sealed interface ColdStartRefreshOutcome {

    /** 未触发补刷（未到阈值、空库）：不涉及本轮完整性，快照判定沿用原口径。 */
    data object NotAttempted : ColdStartRefreshOutcome

    /** 完成了一轮（含截断），能否补快照由 [SyncResult] 判定。 */
    data class Completed(val result: SyncResult) : ColdStartRefreshOutcome

    /** 补刷被取消（用户退后台）：本轮视为未完成。 */
    data object Cancelled : ColdStartRefreshOutcome

    /** 补刷抛异常：本轮视为未完成。 */
    data object Failed : ColdStartRefreshOutcome
}

/**
 * 冷启动链路是否允许补写今日快照。
 *
 * 复用 [snapshotSkipReason] 的同一套判据（截断 / 全跳过 / 失败率过半），并补上
 * 「根本没有完整结果」的情况：
 * - **取消 / 异常 → 不写**：价格是逐条增量落库的，取消时库内是「部分新价 + 部分旧价」，
 *   写下去会把混合价固化成当日净值；且写入后 timestamp ≥ 15:00，会被当成收盘点挡住后续修正。
 *
 * [ColdStartRefreshOutcome.NotAttempted] 保持原语义（未到阈值/空库时仍按旧口径判断），
 * 因为那两种情况与「本轮同步是否完整」无关。
 *
 * 后台进程拉起的场景不由这里处理：补刷链只从首个 Activity 的 onStart 启动
 * （见 `StockDiaryApplication.startColdStartCatchUp`），后台进程根本不会调用到这里。
 */
internal fun shouldWriteSnapshotAfterColdStartRefresh(outcome: ColdStartRefreshOutcome): Boolean =
    when (outcome) {
        ColdStartRefreshOutcome.NotAttempted -> true
        ColdStartRefreshOutcome.Cancelled,
        ColdStartRefreshOutcome.Failed -> false
        is ColdStartRefreshOutcome.Completed ->
            snapshotSkipReason(outcome.result) == SnapshotSkipReason.NONE
    }
