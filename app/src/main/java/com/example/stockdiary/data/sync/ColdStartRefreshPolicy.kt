package com.example.stockdiary.data.sync

import com.example.stockdiary.common.TradingCalendar
import com.example.stockdiary.common.nowShanghai
import com.example.stockdiary.data.price.SyncResult
import com.example.stockdiary.data.price.isSyncResultCompleteForSnapshot
import com.example.stockdiary.data.price.snapshotSkipReason
import com.example.stockdiary.data.repository.PriceSyncPreferencesManager
import com.example.stockdiary.database.Asset
import java.time.Instant
import java.time.LocalDateTime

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
 * 20:00 后基金仍为 T-1 时的补刷最小间隔。
 *
 * 2 小时节流器保护的是「频繁开关 App 不反复全量」；但 20:00 净值公布后，
 * 上一轮 19:xx 的结果天然是 T-1，若仍死守 2 小时，用户 20:30/21:00 打开 App
 * 依旧看到隔夜净值（原 bug 的残余窗口）。这里在「已知上一轮基金 stale」
 * 的前提下允许提前补刷，但保留 10 分钟下限，避免快速前后台切换变成请求风暴。
 */
internal const val STALE_FUND_NAV_RETRY_MS = 10 * 60 * 1000L

/**
 * 冷启动这一刻要不要补一轮价格同步。纯函数，JVM 单测可直接钉死边界。
 *
 * @param lastSyncMillis 上次**成功**同步的持久化时间戳（`PriceSyncPreferencesManager`），
 *        0 表示从未同步过
 * @param nowMillis 当前时间戳，默认取系统时钟；显式传入是为了单测
 * @param thresholdMs 过期阈值，默认 [STALE_ON_COLD_START_MS]
 * @param lastSyncFundNavStale 上一轮全量同步结束时是否仍有基金停在 T-1
 *        （读 `PriceSyncPreferencesManager.getLastFullSyncResult()`）
 * @param forceForYesterdayCloseCatchUp 「昨晚收盘补偿未成功完成」的强制补刷标记
 *        （判定见 [shouldForceRefreshForYesterday]，由调用方读 prefs 后传入——
 *        本函数保持纯函数，不直接读存储）。true 时**无视 2 小时阈值**返回 true：
 *        只豁免「要不要刷新」，不改变刷新什么（仍走既有 ColdStartCatchUpChain
 *        补昨日/补缺失逻辑），跨天后的净值缺口由既有落点口径处理。
 *
 * 口径：
 * - **从未同步过 → true**：没有任何可用的新数据，打开就该补；
 * - **恰好等于阈值 → true**（`>=`）：避免「差 1 毫秒就不补」这种在边界上抖动的行为；
 * - **时间戳在未来 → true**：设备时钟被改过（或时区/时间被手动设置）时数据的新鲜度不可判，
 *   宁可补一轮；
 * - **20:00 后且上一轮基金仍是 T-1 → 距上次满 [STALE_FUND_NAV_RETRY_MS] 即可补**
 *   （P2-3）：这是 2 小时阈值与「净值 20:00 才公布」之间留下的残余窗口。
 *
 * ## 注意：这个判定在「恰好等于阈值」与「未来时间戳」两处**不是单调的**
 *
 * `now-1ms → false` 而 `now+1ms → true`：时间戳一旦落到未来，判定从「不补」跳回「补」。
 * 这不是笔误，是时钟回拨的自愈入口——若改成单调（未来时间戳一律不补），
 * 用户把系统时间往前调过之后，这个判定会永久返回 false，兜底彻底失效。
 *
 * ## 「补完就自愈」是有条件的，别读成无条件
 *
 * 写回 `lastSyncTimeMillis` 的条件见 [shouldAdvanceLastSyncTimeAfterColdStart]：
 * - **至少一个标的成功且本轮完整** → 时间戳推进，自愈完成；
 * - **全失败 / 被截断 / 20:00 后基金仍停在 T-1** → 时间戳不动，下一次冷启动（新进程）
 *   会再补一轮，避免「股票成功、基金全失败」把当晚的净值补刷压掉 2 小时。
 *   行为上等价于「从未同步过」，是有意的重试语义，不是 bug。
 */
internal fun shouldRefreshOnColdStart(
    lastSyncMillis: Long,
    nowMillis: Long = System.currentTimeMillis(),
    thresholdMs: Long = STALE_ON_COLD_START_MS,
    lastSyncFundNavStale: Boolean = false,
    forceForYesterdayCloseCatchUp: Boolean = false
): Boolean {
    // 昨晚收盘补偿未成功完成（如被 Doze 整段压掉且当晚用户没再打开 App）：
    // 次日打开时 2 小时阈值可能因昨晚推进过 lastSyncTime 而判「新鲜」，但这层新鲜
    // 掩盖的是「昨日净值从未落进来」。此处只豁免刷新门槛，取价/落点仍走既有口径。
    if (forceForYesterdayCloseCatchUp) return true
    if (lastSyncMillis <= 0L) return true
    if (thresholdMs <= 0L) return true
    val elapsed = nowMillis - lastSyncMillis
    // 负数 = 上次同步时间戳落在未来：时钟被改过，新鲜度不可判，补一轮。
    // 补刷成功（successCount > 0）才会把时间戳写回当前时钟，届时判定恢复正常；
    // 若那一轮全失败，下次冷启动会再来一次 —— 这是有意的重试语义。
    if (elapsed < 0L) return true
    if (elapsed >= thresholdMs) return true
    // 20:00 后上一轮仍是 T-1：允许用更短的 10 分钟下限提前补刷，
    // 否则 19:59 推进的时间戳会把 20:00–21:59 的再次打开全部压掉。
    if (lastSyncFundNavStale && elapsed >= STALE_FUND_NAV_RETRY_MS) {
        val nowAtShanghai = Instant.ofEpochMilli(nowMillis).atZone(SHANGHAI_ZONE).toLocalDateTime()
        // 只在交易日放宽：周末/长假没有「今天的净值」可等，stale 是正常状态，
        // 放开放宽会把「每 10 分钟一次全量」带到整晚。
        if (nowAtShanghai.hour >= FUND_NAV_PUBLISH_HOUR &&
            TradingCalendar.isTradingDay(nowAtShanghai)
        ) {
            return true
        }
    }
    return false
}

/**
 * 「昨天（上一个**自然日**，不是交易日口径的上一交易日）收盘补偿未成功完成」的判定。
 *
 * 解决的边缘：21:30 补偿被 Doze/OEM 后台管理整段压掉 → 15 分钟重试链同样被压 →
 * 当晚用户完全没打开 App → 次日打开时 [shouldRefreshOnColdStart] 的 2 小时阈值
 * 可能因昨晚推进过 `lastSyncTimeMillis` 而判「数据新鲜」，昨日净值缺口被永远跳过
 * （`shouldAttemptCloseRefresh` 是同日口径，跨天后昨晚的补偿**再也不会发生**）。
 * 此时冷启动应无视阈值强制补一轮。纯函数，JVM 单测可直接钉死边界。
 *
 * ## 「未成功完成」的判定口径（从现有字段语义反推）
 *
 * 补偿**成功**时 `PriceSyncPreferencesManager.applySyncRoundFinish(Completed)` 会
 * **同时**写 `lastCloseRefreshTimeMillis` 并**清空** attempt 日期/计数
 * （[PriceSyncPreferencesManager.clearCloseRefreshAttempts] 同款）；补偿**尝试**时
 * `recordCloseRefreshAttempt` 记 `AttemptDate=当天, AttemptCount+1`。因此：
 *
 * - **`AttemptDate == 昨天` 本身就蕴含「昨晚没有成功完成」**（成功会清掉它）；
 * - 防御分支：`lastCloseRefreshTimeMillis` 已落在昨天 15:00 之后 → 视为已完成，
 *   不强制（兼容异常/旧版本残留数据）；
 * - **`AttemptCount >= [MAX_CLOSE_REFRESH_RETRIES]` 才触发**（「≥2 轮尝试且未成功」口径，
 *   不是「重试已耗尽」——MAX=2、一夜最多 3 轮（21:30 主轮 + 2 次 15 分钟重试），
 *   count=2 既可能是「重试链按上限放弃」，也可能是「第 3 轮被 Doze 压掉」；两种成因
 *   都无法区分，但都意味着昨晚缺口真实存在，往「触发次日强制补」的方向是安全的）。
 *   **局限（有意的取舍，见单测）**：昨晚只跑了 1 次尝试就被 Doze 压掉
 *   （count = 1，连 15 分钟重试都没起来）时不触发——无法区分「源限流后按上限放弃」
 *   与「第一次就被压掉」，取保守侧避免把正常失败也升级成次日强制全量。
 *   若后续要覆盖这一档，需要新增显式「补偿完成日」字段，不在本函数范围内。
 * - **`AttemptDate == 今天` → 不触发**：当晚的 21:30/重试链还在跑，冷启动别抢跑
 *   （否则会与 Worker 的补偿轮并发打全量，514 风险）。
 * - **昨天不是交易日 → 不触发**：非交易日本来就没有 21:30 补偿
 *   （`shouldAttemptCloseRefresh` 与 `shouldPreScheduleForCompensation` 都先判交易日），
 *   没有「未完成的补偿」可言。注意这里判的是**自然日的昨天**是否交易日：
 *   周六打开时昨天是周五（交易日，可触发）；周日打开时昨天是周六（不触发），
 *   周五的缺口已由周六的触发覆盖过。
 *   **隐含假设（周六用户开过 App，见单测）**：「已由周六覆盖」成立的前提是周六真的
 *   有人打开过 App。若周六周日都不开，周五缺口不会被本判定补上——只能靠正常
 *   2 小时阈值兜底（下次打开距上次同步早超 2 小时，会补到最新价）；但在
 *   「昨日点只补今天」的不变式下，历史点不回填，周五/周六的净值曲线会留下空洞，
 *   这是接受的代价，不是 bug。
 *
 * @param attemptDate 补偿尝试日期（yyyy-MM-dd，北京时间语义），null = 无残留尝试
 * @param attemptCount 与 [attemptDate] 配套的当晚尝试次数
 * @param lastCloseRefreshTimeMillis 上一次**成功**收盘补偿的时间戳（0 = 从未成功过）
 * @param isYesterdayTradingDay 昨天是否交易日，默认按 [TradingCalendar] 判定；
 *        显式注入是为了单测钉死周末/节假日分支
 */
internal fun shouldForceRefreshForYesterday(
    now: LocalDateTime,
    attemptDate: String?,
    attemptCount: Int,
    lastCloseRefreshTimeMillis: Long,
    isYesterdayTradingDay: Boolean = TradingCalendar.isTradingDay(now.toLocalDate().minusDays(1))
): Boolean {
    if (!isYesterdayTradingDay) return false
    val yesterday = now.toLocalDate().minusDays(1)
    if (attemptDate != yesterday.toString()) return false
    // 已有昨天 15:00 之后的成功补偿时间戳 → 视为完成（正常路径下 attempt 已被清空，
    // 这条是兼容残留数据的防御）
    if (lastCloseRefreshTimeMillis >= closeTimeMillis(yesterday)) return false
    return attemptCount >= MAX_CLOSE_REFRESH_RETRIES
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
 * [ColdStartRefreshOutcome.NotAttempted] 时若传入了**最近一轮全量同步结果**
 * （[lastFullSyncResult]），同样复用 [isSyncResultCompleteForSnapshot]：
 * 「数据新鲜」不等于「上一轮完整」——截断轮也会推进时间戳，冷启动会误判为新鲜。
 * 没传/从未同步过时保持旧口径（按 as-of 判定）。
 *
 * 后台进程拉起的场景不由这里处理：补刷链只从首个 Activity 的 onStart 启动
 * （见 `StockDiaryApplication.startColdStartCatchUp`），后台进程根本不会调用到这里。
 */
internal fun shouldWriteSnapshotAfterColdStartRefresh(
    outcome: ColdStartRefreshOutcome,
    lastFullSyncResult: SyncResult? = null,
    now: LocalDateTime = nowShanghai()
): Boolean =
    when (outcome) {
        ColdStartRefreshOutcome.NotAttempted ->
            lastFullSyncResult == null || isSyncResultCompleteForSnapshot(lastFullSyncResult, now)
        ColdStartRefreshOutcome.Cancelled,
        ColdStartRefreshOutcome.Failed -> false
        is ColdStartRefreshOutcome.Completed ->
            isSyncResultCompleteForSnapshot(outcome.result, now)
    }

/** 场外基金当日净值最早公布的小时（北京时间）：20:00 前拿到 T-1 净值属正常。 */
internal const val FUND_NAV_PUBLISH_HOUR = 20

/**
 * 冷启动补刷结束后要不要推进全局 `lastSyncTimeMillis`（2 小时节流器）。
 *
 * 旧口径只看 `successCount > 0`，会把「股票全部成功、基金全部还是 T-1 / 被跳过」
 * 也当成完成：当晚 21:30 补偿被 OEM 压掉时，用户 21:33 打开 App 补到的仍是隔夜净值，
 * 而时间戳已推进，2 小时内再打开也不会重试。
 *
 * 新口径：
 * - `successCount <= 0` → 不推进（全失败语义不变）；
 * - 本轮被截断 → 不推进（后半段标的根本没轮到）；
 * - **20:00 之后**仍有基金停在 T-1（[SyncResult.staleFundNavCount] > 0）→ 不推进。
 *   20:00 之前基金本来就没出当日净值，此时 stale 是正常现象，不能据此拒绝推进，
 *   否则白天每次打开都会重复全量。
 *
 * 重复请求的边界：冷启动每进程只触发一次（见 `startColdStartCatchUp`），
 * 所以「不推进」的代价最多是**下一次进程启动**再跑一轮，而不是同一进程内循环；
 * 且只发生在 20:00~24:00 的晚间窗口。跨过午夜后基金进入新一天的 T-1，
 * 时间条件不再命中，会正常推进，避免整夜反复请求。
 *
 * ## 为什么这里也必须有交易日守卫（体检第 1 条）
 *
 * 本条此前自己写了一份 `now.hour >= FUND_NAV_PUBLISH_HOUR && staleFundNavCount > 0`，
 * **漏了 `TradingCalendar.isTradingDay`**，而共享的 [isSyncResultCompleteForSnapshot]
 * 有这道守卫。后果：周末 21:00 打开 App，场外基金本就是 T-1（周末没有当日净值），
 * 本条据此拒绝推进 `lastSyncTimeMillis` → 下一个进程启动在 2 小时内又跑一轮全量，
 * 与上面 `shouldRefreshOnColdStart` 的 `:96-97`（「周末 stale 是正常状态，别放开放宽」）
 * 自述的取舍正好相反。现在改调 [isFundNavStaleForSnapshot]，三份副本收成一份。
 *
 * ## 为什么不能直接改成 `return isSyncResultCompleteForSnapshot(result, now)`
 *
 * 两个函数的**意图不同**，合并会改行为。分叉**有三处**，三处都是刻意的，都有单测钉住
 * （`ColdStartRefreshPolicyTest` 的「与快照判据刻意不同义」两例 + 12-16 的基金时效反转例）：
 *
 * | 情形 | 本条（推进时间戳） | [isSyncResultCompleteForSnapshot]（能否落快照） |
 * |---|---|---|
 * | 1 成 3 败（失败率过半） | **true**（拿到了 1 份有效价，时间戳该推进） | **false**（不足一半，会固化假尖峰） |
 * | 全 0 空轮（success=0 / failed=0 / skipped=0） | **false**（一份价都没拿到） | **true**（无害覆盖：本来就是同一批价） |
 * | 交易日 20:00 后基金仍 T-1 | **false**（当日净值还没拿到，今晚还要再试） | **true**（12-16 起用户拍板照落快照，接受混合日期点） |
 *
 * - **失败率过半**：本条只管「这一轮有没有真的把该拿的价拿到」。若也否决失败率过半，
 *   一次 1 成 3 败的补刷就永远不推进时间戳 → 变成「每次开 App 都全量」。
 *   快照侧必须否决，否则「少数新价 + 多数旧价」会被固化成净值曲线上的假尖峰。
 * - **全 0 空轮**：本条要求至少一份有效价（`successCount <= 0` → 不推进，否则空轮也会
 *   把 2 小时节流推掉、当晚不再重试）；快照侧按既有「无害覆盖」语义放行（全退市组合
 *   一个都没同步、但也没失败，覆盖一次同日快照无害）。
 * - **20:00 后基金 T-1**：本条要它 `false`——「今晚基金还没拿到当日净值」正是要保留重试
 *   的理由（21:33 补到隔夜净值那一轮若推进了时间戳，2 小时内的下一次打开就被压掉）；
 *   快照侧 2026-12-16 起不再看它（用户拍板：刷新有变动就落点，混合日期点可接受）。
 *   所以 [isFundNavStaleForSnapshot] 现在只剩本条一个消费者，**别删**。
 *
 * 所以 [isFundNavStaleForSnapshot] 这条子判据从前两边共用（体检第 1 条收口），12-16 起
 * 快照侧退出、只剩本条，其余各自保留。**看到这两处「重复」不要去合并**：合并任一处都会
 * 静默改行为，而上面的表格就是防止这件事发生的护栏——把本条改成
 * `return isSyncResultCompleteForSnapshot(...)` 会让「1 成 3 败」那一格从 true 变 false、
 * 让「全 0 空轮」那一格从 false 变 true、让「20:00 后基金 T-1」那一格从 false 变 true，
 * 三个用例会立刻红。
 */
internal fun shouldAdvanceLastSyncTimeAfterColdStart(
    result: SyncResult,
    now: LocalDateTime = nowShanghai()
): Boolean {
    if (result.successCount <= 0) return false
    if (result.truncatedByTimeLimit) return false
    // 20:00 后（且是交易日）仍有基金停在 T-1 → 这一轮不算把该拿的价拿到。
    // 判据是 [isFundNavStaleForSnapshot]（12-16 起快照侧已不用它，本条是唯一消费者）。
    if (isFundNavStaleForSnapshot(result, now)) return false
    return true
}

/** 冷启动链路补今日快照的落点方式 */
internal enum class ColdStartSnapshotRoute {
    /** 本轮补刷完成：交给 [saveTodaySnapshotIfEligible]，允许覆盖 15:10 兜底点 */
    SYNC_RESULT,

    /** 不该补（本轮未取价 / 无价格更新 / 完整性不足，或 15:00 后的价格还没达到收盘口径） */
    SKIP
}

/**
 * 冷启动链路补今日快照的落点决策（M1）。
 *
 * 为什么补刷成功时不能继续走 [todaySnapshotReplaceReason]：那里把「今天已有 15:00
 * 后的点」当成收盘点并拒绝覆盖，但 15:10 兜底点可能混着前一日净值；晚间补刷成功
 * 后正是要用新净值覆盖它。[saveTodaySnapshotIfEligible] 没有 close-exists 拦截，
 * 但仍保留截断、失败率过半的保护，是这里唯一正确的落点。
 *
 * ## 2026-12-22 用户口径：AUTO 链路 15:00 前也落点（「价格变动就保存快照」）
 *
 * 用户原话「任何一次刷新，只要本轮价格确有更新，就要写当天快照（覆盖同日旧值）」
 * 「以最新最准确的数据为准」。此前 [isSnapshotGateOpen] 挡在最前面，14:00 打开 App
 * 触发的冷启动补刷已经把价更新进库、首页数字变了，历史页却仍是「今日快照未保存」。
 * 现在分两段：
 * - **15:00 前**：本轮确有价格更新就直接落点。落下来的是**盘中点**（timestamp < 15:00），
 *   [isClosePointSnapshot] 判定为「还没有收盘点」，15:00 后的收盘刷新 / 21:30 补偿 /
 *   21:40 兜底仍会按同日覆盖把它换成收盘价——因此这里**不再**要求「as-of 达到收盘口径」
 *   （那条在 14:00 必然否决，等于把 15:00 闸门换个地方留住）。
 * - **15:00 后**：口径一字未动，仍要求 [shouldCreateCloseFallbackSnapshot] 的
 *   「有价达到收盘口径」（close-exists 固定 false），防隔夜价冒充收盘点（¥382 那类事故）。
 *
 * 两段共同的「不写」条件：
 * - **本轮零成功**（`successCount <= 0`：纯缓存命中 / 全跳过 / 空组合）：库里价格没变，
 *   重写只是同值覆盖，用户看到的仍是同一个数；
 * - 完整性不足（取消 / 异常 / 截断 / 失败率过半，见 [shouldWriteSnapshotAfterColdStartRefresh]）。
 *
 * 未补刷（[ColdStartRefreshOutcome.NotAttempted]）、取消、异常一律 **不落点**：
 * 这几种情形本轮没有产出任何新价，库里的价可能是几小时前的午间值。2026-12-22 真机
 * 现场就是 15:46 冷启动误走 LEGACY，把 13:50 的午间价写成当天「收盘点」，直到
 * 15:47 手动刷新才纠正。落点价格必须来自刚刚完成的这次刷新，旧缓存不写。
 */
internal fun coldStartSnapshotRoute(
    outcome: ColdStartRefreshOutcome,
    assets: List<Asset>,
    closeSnapshotExistsToday: Boolean,
    now: LocalDateTime,
    quoteAsOfDates: Map<String, String> = emptyMap(),
    lastFullSyncResult: SyncResult? = null
): ColdStartSnapshotRoute {
    if (outcome !is ColdStartRefreshOutcome.Completed) {
        // 未补刷 / 取消 / 异常：本轮没有产出新价，禁止拿库内旧价（尤其午间缓存）
        // 在 15:00 后写成收盘点。保底点由 21:40 兜底链路按既有口径负责。
        return ColdStartSnapshotRoute.SKIP
    }
    // 本轮确实同步过：先过「有没有价格更新」与完整性两道，再分盘中 / 收盘两段判。
    if (outcome.result.successCount <= 0) return ColdStartSnapshotRoute.SKIP
    if (!shouldWriteSnapshotAfterColdStartRefresh(outcome, lastFullSyncResult, now)) {
        return ColdStartSnapshotRoute.SKIP
    }
    if (!isSnapshotGateOpen(now)) {
        // 15:00 前：落盘中点（会被后续收盘点覆盖），只要求组合里有可计入的持仓。
        return if (assets.any { !it.isDebt }) {
            ColdStartSnapshotRoute.SYNC_RESULT
        } else {
            ColdStartSnapshotRoute.SKIP
        }
    }
    return if (shouldCreateCloseFallbackSnapshot(
            assets,
            closeSnapshotExistsToday = false,
            now = now,
            quoteAsOfDates = quoteAsOfDates
        )
    ) ColdStartSnapshotRoute.SYNC_RESULT else ColdStartSnapshotRoute.SKIP
}
