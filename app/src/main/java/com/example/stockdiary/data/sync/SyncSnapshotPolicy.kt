package com.example.stockdiary.data.sync

import android.content.Context
import com.example.stockdiary.common.DataMaintenanceGate
import com.example.stockdiary.common.DateFormats
import com.example.stockdiary.common.MarketClock
import com.example.stockdiary.common.TradingCalendar
import com.example.stockdiary.data.prefs.SnapshotFloorPointStore
import com.example.stockdiary.data.repository.AssetRepository
import com.example.stockdiary.data.repository.SnapshotRepository
import com.example.stockdiary.utils.AppLogger
import kotlinx.coroutines.CancellationException
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.format.DateTimeFormatter

/**
 * 同步成功后「要不要存当日快照」的判定 + 落盘动作。
 *
 * 后台 [PriceSyncWorker] 一直有「同步成功→覆盖当日快照」，手动刷新路径从前没有：
 * 用户点一次全量刷新，价格全更新了，但当日的快照曲线点还是旧的，要等下一轮后台
 * Worker 才补上。这里补齐**全量手动刷新**这条路径。
 *
 * ## 2026-12-18：刷新 / 导入链路**全时段**落点（用户拍板）
 *
 * 用户原话「以后只要资产或价格变动或点击刷新就保存快照」，经澄清确认：
 * [saveTodaySnapshotIfEligible] 与 [refreshTodaySnapshotAfterImport] 拆掉 15:00
 * 收盘闸门，15:00 前、周末、非交易日刷新 / 价格变动 / 导入都落当日快照。代价：
 * 午间 / 盘中价写进当日快照，15:00 后再刷会按同日覆盖变为收盘价（用户明确接受）。
 * 保留的护栏一个都没拆：完整性门槛（[snapshotSkipReason]：截断 / 全跳过 / 失败率
 * 过半）。冷启动补刷与 15:10 / 21:40 兜底仍守 15:00 闸门——[isSnapshotGateOpen] 因此保留，
 * 其 KDoc 列出了仍在用它的三条链路。
 *
 * ## 2026-12-19：手动刷新「只要不是空组合就落点」+ 每日保底点（用户口径：每天不能缺点）
 *
 * - **手动刷新**（首页 / 持仓页顶栏）是显式操作，完整性判定整体跳过：截断 / 全跳过 /
 *   失败率过半都放行，同一天里混了新旧价的微小误差用户明确接受。
 *   同日另拍板：**「手动修正优先」整体作废**——用户原话「我改了份额就记录啊，刷新的是价格
 *   又不是份额，价格就按刷新后的来」，所以手改点也照常被刷新/补偿/兜底覆盖。
 * - **自动链路**（默认 [SnapshotWriteOrigin.AUTO]）一行未放宽：收盘点仍由 21:30 补偿 /
 *   21:40 兜底按完整性判据决定。
 * - **每日保底点** [saveFloorSnapshotIfDayEmpty]：兜底时刻（21:40）过后当天仍一个点都没有时，
 *   用当时可用数据强制补一个，并在 [SnapshotFloorPointStore] 里标记为「保底点」以便与收盘点区分。
 *   只补「当天完全没点」，一天最多一次，非交易日也不会无节制造等值点。
 *
 * ## 2026-12-22：AUTO 链路也「15:00 前、价格确有更新就落点」（用户口径修正）
 *
 * 用户原话「价格变动就保存快照」「以最新最准确的数据为准」，明确**不再只限 15:00 之后**。
 * 现场：14:00 打开 App 触发冷启动补刷，价格已更新、首页数字变了，历史页仍显示
 * 「今日快照未保存」——因为冷启动链路的 15:00 闸门（[isSnapshotGateOpen]）把它挡在落点之前。
 * 现在：
 * - 自动链路（[SnapshotWriteOrigin.AUTO]，含后台 Worker / 冷启动 / 21:30 补偿 / 21:40 兜底 /
 *   导入后刷新）在 15:00 前**也** upsert 当天快照，同日仍只有一行（[AssetRepository.replaceSnapshotForDate]
 *   先删后插），覆盖已有的收盘点 / 手动刷新点 / 保底点（保底点标记随写入一起清掉）；
 * - 但只在**本轮确有价格更新**（`successCount > 0`）时写：纯缓存命中 / 零成功 / 空组合都不写，
 *   免得把同一个数反复固化；
 * - 15:00 后的收盘刷新、21:30 补偿、21:40 兜底与保底点逻辑**一个字都没改**（保底点仍只在
 *   「当天完全没点」时补）；
 * - 15:00 前落的是**盘中点**（timestamp < 15:00），`isClosePointSnapshot` 判为「还没有收盘点」，
 *   15:00 后的收盘刷新仍会按同日覆盖把它换成收盘价——这条不变式是「盘中落点」安全的前提。
 */

/** 与 [PriceSyncWorker] 同一日期格式（yyyy-MM-dd），别自创 */
private val SNAPSHOT_DATE_FORMATTER: DateTimeFormatter = DateFormats.ISO_DATE_FORMATTER

/**
 * 「冷启动补今日快照 / 15:10 兜底」链路的 15:00 收盘闸门：
 * **北京时间 15:00 之后**才落点，交易日与非交易日同一口径。
 *
 * ## 2026-12-18 起：刷新 / 导入链路已不看它
 *
 * 用户拍板「以后只要资产或价格变动或点击刷新就保存快照」——
 * [saveTodaySnapshotIfEligible] 与 [refreshTodaySnapshotAfterImport] 已拆掉本闸门，
 * 全时段（含 15:00 前、周末、非交易日）落点。本函数**仍保留**：后台兜底链路不是
 * 用户主动触发、且自带「价格 as-of 达到收盘口径」护栏（`hasPriceAfterMarketClose`），
 * 现有两个生产调用方：
 * - `CloseRefreshPolicy.coldStartSnapshotSkipReason`（15:10 / 21:40 兜底 Worker 准入）。
 * - 冷启动未补刷 / 取消 / 异常自 2026-12-22 起直接不落点，不再用库内旧价（午间缓存）
 *   走这条闸门补收盘点。
 * 这两条仍要防「早上打开 App 把隔夜价 / 午间价固化成当日净值」——写入后
 * timestamp ≥ 15:00 会被当成收盘点，挡住后续修正（¥382 那类事故）。
 * （2026-12-22 起 `StartupOrchestrator.fillMissingSnapshots` 不再有统一前置闸门，
 * 是否落点全交给 `coldStartSnapshotRoute` 按「本轮有没有价格更新」判。）
 *
 * 为什么兜底链路仍保留 15:00 这条门槛：
 * - 这些入口（15:10 / 21:40 Worker、冷启动**未补刷**分支）本轮没有重新取价，库里的价可能是
 *   上午的午间价或上一交易日的隔夜价；照旧当日覆盖，历史曲线一整天都停在这个假点上；
 * - 15:00 后写入的 timestamp 会被当成收盘点（`isClosePointSnapshot`），随后再想改就难了。
 * （补刷**成功**的冷启动 12-22 起不再受它约束：那一路本轮确实取了新价，15:00 前落的是
 * 盘中点，timestamp < 15:00，不会被当成收盘点。）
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
 * 边界是 **15:00 前一律提示，不区分交易日/非交易日**（用户 2026-12-18 明确保留）。
 * 它**不**代表刷新入口还守 15:00 闸门：刷新 / 导入 12-18 起已全时段落点；历史页
 * **手动保存**在 15:00 前仍要提醒「当前价可能不是收盘价」。盘中价与周末复用的上一个
 * 交易日价，保存后同样会被记成今日快照；周末提示文案里写清这一点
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
 * 「基金净值时效」子判据：**20:00 公布当日净值之后，只要还有基金停在 T-1，这一轮就不是
 * 完整的收盘口径**。
 *
 * ## ⚠️ 2026-12-16 起：快照链路**不再用**它了，只服务冷启动推进时间戳
 *
 * 用户（梦瑶）12-16 拍板：**只要刷新有变动就写当日快照，不管基金净值是不是 T-1**。
 * 快照判定 [isSyncResultCompleteForSnapshot] 因此去掉了这一条；本函数现在唯一的消费者是
 * `ColdStartRefreshPolicy.shouldAdvanceLastSyncTimeAfterColdStart`（「这一轮该拿的价
 * 拿到了没有 → 能不能推进 2 小时节流器」）。
 *
 * 别因为「快照侧不用了，这是个死函数」就删掉它——快照与节流器的**意图不同**：
 * 快照要的是「用户点了刷新就看得见」（宁可是混合日期点），节流器要的是「今晚还有没有
 * 必要再抓一次基金净值」（T-1 就还有必要，不能当成已完成）。删掉它会让 21:33 补到隔夜
 * 净值的那一轮推进时间戳，把 2 小时内的重试压掉。
 *
 * ## 为什么曾经单独抽出来（体检第 1 条）
 *
 * 这条条件此前有三份字面量副本：
 * 1. [isSyncResultCompleteForSnapshot]（共享函数）——12-16 已拆掉；
 * 2. `saveTodaySnapshotIfEligible` 内联重写一遍——12-16 已删（判定归共享函数）；
 * 3. `ColdStartRefreshPolicy.shouldAdvanceLastSyncTimeAfterColdStart` 里的一份
 *    —— 而**只有它漏了 [TradingCalendar.isTradingDay] 守卫**。
 *
 * 漏守卫的代价是真实可见的：周末 21:00 打开 App，场外基金本就是 T-1
 * （`staleFundNavCount > 0` 属正常），第 3 处据此拒绝推进 `lastSyncTimeMillis`，
 * 于是下一个进程启动在 2 小时内又跑一轮全量——正是 `ColdStartRefreshPolicy:96-97`
 * 自述要避免的场景。三份副本里错一份，整套单测仍全绿，因为每份都被各自的用例
 * 「按自己的口径」钉住。收成一个函数后，改条件只改这里。
 *
 * 口径（此处是唯一定义，别再写第二遍）：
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
 * 一轮同步结果是否足以落一张当日快照。
 *
 * 判据就是 [snapshotSkipReason] 的三条：**截断 / 全跳过 / 失败率过半**。本函数是
 * 「这一轮能否写当日快照」的**唯一入口**，下列入口全部经它（不许各自重写条件）：
 * - 每日兜底 [SnapshotWorker]；
 * - 冷启动 LEGACY 分支（[shouldWriteSnapshotAfterColdStartRefresh]）；
 * - 21:30 补偿与普通轮、以及手动刷新共用的 [saveTodaySnapshotIfEligible]；
 * - 导入后落点 [refreshTodaySnapshotAfterImport]；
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
 * 于是这一条被删掉：基金时效不再参与快照判定（[isFundNavStaleForSnapshot] 保留，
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
 * 只有 [isFundNavStaleForSnapshot]，那属于冷启动节流器。
 */
internal fun isSyncResultCompleteForSnapshot(
    result: SyncResult,
    @Suppress("UNUSED_PARAMETER") now: LocalDateTime = nowShanghai()
): Boolean = snapshotSkipReason(result) == SnapshotSkipReason.NONE

/**
 * 快照写入的触发来源。
 *
 * 只影响**日志归因**与「本轮全部跳过是否放行」，不落库、不加表列：Room v19 迁移无法
 * 离线验证（HANDOFF 的 A7 约束），所以快照行本身没有「来源」列；「是不是收盘点」仍只由
 * 既有口径（timestamp ≥ 当日 15:00，见 `shouldCreateCloseFallbackSnapshot` /
 * `todaySnapshotReplaceReason`）判定，本枚举不参与。
 */
enum class SnapshotWriteOrigin(val label: String) {
    /**
     * 机器重算：后台 Worker、冷启动补刷、21:30 补偿、21:40 兜底、导入后刷新。
     *
     * 完整性门槛原样生效（截断 / 全跳过 / 失败率过半都拦），且 2026-12-22 起还要求
     * **本轮确有价格更新**（`successCount > 0`）：纯缓存命中 / 零成功不重复写同日快照。
     * 15:00 前也落点（2026-12-22 用户口径，见本文件头）。
     */
    AUTO("自动链路"),

    /**
     * 用户手动点刷新（首页顶栏 / 持仓页顶栏，见 `TwoPhaseRefreshRunner`）。
     *
     * 与 [AUTO] 的**唯一**行为差异：完整性判定整体跳过——只要不是空组合就落点，
     * 截断 / 全跳过 / 失败率过半都放行（用户 2026-12-19 口径：当天不能缺点，
     * 同一天里混了新旧价的微小误差可接受）。
     * 非交易日落下的点是「用户刷新点」而不是收盘点，日志会写明交易日状态，
     * 且不参与「今晚已完成」标记（该标记只看收盘补偿轮自己的结果）。
     */
    MANUAL_REFRESH("手动刷新")
}

/**
 * 同步成功后按 [shouldSaveSnapshotAfterSync] 判定，合格则覆盖当日快照。
 *
 * 2026-12-18 用户拍板后本入口**全时段落点**（含 15:00 前、周末、非交易日），
 * 不再看 15:00 收盘闸门；保留完整性门槛（截断 / 全跳过 / 失败率过半）。
 *
 * 2026-12-19 起多一个例外：`origin = MANUAL_REFRESH` 时**只要不是空组合就落点**（用户口径：
 * 当天不能缺点，同一天里混了新旧价的微小误差可接受），完整性判定整体跳过。
 * 同日另拍板取消「手动修正优先」：手改只记当时的金额，刷新按用户当前份额 × 刷新价重算并覆盖。
 *
 * 2026-12-22 起自动链路（默认 [SnapshotWriteOrigin.AUTO]）多一道**反过来的**门槛：
 * 只有 `successCount > 0`（本轮确有价格更新）才写，零成功 / 纯缓存命中直接不写——
 * 15:00 前的闸门拆掉之后，「没更新也照样覆盖」会变成同日反复写同一个数。
 * 不写时补偿轮拿到 false，仍不会误记「今晚已完成」。
 *
 * 「同日覆盖、以最后一次为准」由 [AssetRepository.replaceSnapshotForDate] 内部事务保证
 * （先删同日旧快照、再插入），这里**不**自己造去重逻辑。
 *
 * 失败隔离：[AssetRepository.replaceSnapshotForDate] 抛异常只记一笔日志，绝不向上抛——
 * 快照是刷新的附属动作，不能搞崩刷新完成态 / UI / Snackbar。
 * P2-02（2026-12-31）：并发全量轮的「合并落点」闸门（`PriceSyncCoordinator.isFullSyncInProgress()`）
 * **只对 [SnapshotWriteOrigin.AUTO] 生效**；[SnapshotWriteOrigin.MANUAL_REFRESH] 不再被它拦
 * （手动轮自己的 sync 已结束，让位后若那轮后台全量也不写就无人补写，见方法内注释）。
 *
 * CancellationException 照旧重抛（项目铁律：取消不吞）。
 *
 * @param repository 资产仓库（VM 里现成的 container.assetRepository）
 * @param result 本轮同步结果，用于 [shouldSaveSnapshotAfterSync] 判定与跳过日志
 * @param tag 日志 tag（调用方 VM 名）
 * @param origin 触发来源；[SnapshotWriteOrigin.MANUAL_REFRESH] 会跳过整套完整性判定
 *   （只要不是空组合就落点），[SnapshotWriteOrigin.AUTO] 保留完整性门槛 + 「本轮确有
 *   价格更新（successCount > 0）」
 * @return 是否真的落了当日快照。补偿轮据此判断能不能写「今晚已完成」标记：
 *   同步有效但快照没落（失败率过半 / 落盘失败）时不能标记完成，否则今日快照会永久停在午间价。
 *   其它调用方（DashboardVM / PortfolioVM）忽略返回值，行为不变。
 */
suspend fun saveTodaySnapshotIfEligible(
    repository: AssetRepository,
    result: SyncResult,
    tag: String,
    now: LocalDateTime = nowShanghai(),
    origin: SnapshotWriteOrigin = SnapshotWriteOrigin.AUTO
): Boolean {
    // 2026-12-18 用户拍板「以后只要资产或价格变动或点击刷新就保存快照」：本入口
    // **全时段落点**（含 15:00 前、周末、非交易日），不再看 isSnapshotGateOpen——
    // 午间 / 盘中价写进当日快照，15:00 后再刷会按同日覆盖变为收盘价（用户明确接受）。
    // 冷启动 / 15:10 兜底自己的闸门仍在各自入口，不在此处。
    val today = now.toLocalDate().format(SNAPSHOT_DATE_FORMATTER)
    // F-01：清空数据/恢复备份期间不写当日快照（维护完由下一次刷新/兜底补）
    if (DataMaintenanceGate.isActive()) {
        AppLogger.i("数据维护中，跳过本次当日快照落点: $today", tag)
        return false
    }
    // 并发全量轮次：本轮收尾时若**另一轮**还在途，先不写中间态（库里价格才落了一半），
    // 由最后完成的那轮统一按最新价写一次，避免同一分钟先旧后新互相覆盖。
    //
    // ## P2-02（2026-12-31）：这道合并闸**只管自动链路**，手动刷新不再被它拦
    //
    // 原实现对所有来源一律 `return false`。现场：后台全量轮在途，用户点手动刷新（两者
    // 互不互斥）→ 手动轮先收尾，撞这道闸直接不写；那一轮后台全量若截断 / 失败率过半 /
    // 全跳过，它自己也不写 —— 于是**没有任何人补写**，价格已更新、首页已变，历史页今日点
    // 却仍是旧值（21:40 前显示「今日快照未保存」）。
    // 手动刷新这一轮自己的同步已经结束（12-19 口径：mix 新旧价的微小误差用户已接受），
    // 它没有任何理由把落点让给「还没结束的另一轮」。所以闸门按 origin 收口：
    // - [SnapshotWriteOrigin.AUTO]：保留原合并语义（该轮确实可能是半新半旧的中间态）；
    // - [SnapshotWriteOrigin.MANUAL_REFRESH]：不拦，本轮同步已完成即落。
    if (origin == SnapshotWriteOrigin.AUTO && PriceSyncCoordinator.isFullSyncInProgress()) {
        AppLogger.i(
            "另一轮全量同步进行中，合并本次快照落点（等该轮完成后统一写最新价）: $today",
            tag
        )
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
        // 按 origin 收口（M3）：手动刷新仍会落点，不能在这里说「跳过当日快照」，
        // 否则同一轮日志里先「跳过」后「已写」，排障的人只会更糊涂。
        if (origin == SnapshotWriteOrigin.MANUAL_REFRESH) {
            AppLogger.w(
                "[轮次#${result.roundId}] 失败率过半，但手动刷新按用户口径仍写当日快照：" +
                    "success=${result.successCount}, failed=${result.failedCount}, " +
                    "skipped=${result.skippedCount}",
                tag
            )
        } else {
            AppLogger.w(
                "[轮次#${result.roundId}] 失败率过半，跳过当日快照：" +
                    "success=${result.successCount}, failed=${result.failedCount}, " +
                    "skipped=${result.skippedCount}",
                tag
            )
        }
    }
    // 完整性判据收口：截断 / 全跳过 / 失败率过半一律不落点。
    // 与 [refreshTodaySnapshotAfterImport]、[SnapshotWorker]、冷启动成功分支共用
    // 同一个 [isSyncResultCompleteForSnapshot]，不再在这里重写一遍条件。
    //
    // 2026-12-16 起「20:00 后基金仍是 T-1」不再是落点门槛（用户拍板，见
    // [isSyncResultCompleteForSnapshot]）。它此前在这里还有一个 `skipReason == NONE` 的
    // 冗余 WARN 分支（「20:00 后仍有 N 只基金净值未更新到当日，跳过当日快照（不写混合日期点）」）
    // ——判据移除后那分支**永不成立**：`skipReason == NONE` 与 `isSyncResultCompleteForSnapshot`
    // 现在是同一个条件，进了外层 `if` 就不可能再满足内层。故整段删除，而不是留一条打不出来的
    // WARN 骗后来人「这里还有一道基金时效的闸」。仍在拦的只有上一条 FAILURE_RATE，排障信息未丢。
    //
    // 2026-12-19（用户口径 v2）：手动刷新是显式操作，**只要不是空组合**一律落点——
    // 连截断也不再拦（同一天里混了新旧价的微小误差可接受，长期记录里会被时间抹平）。
    // 仍然保留：空组合由 createSnapshot 返回 null 兜底、未知币种拒写。
    // 「手动修正优先」同日整体作废：刷新按用户当前份额/持仓 × 刷新价重算，手改点照样覆盖。
    // 自动链路（默认 AUTO）一行不放宽：截断 / 全跳过 / 失败率过半照旧拦。
    if (origin == SnapshotWriteOrigin.MANUAL_REFRESH) {
        AppLogger.i(
            "手动刷新写当日快照: $today（完整性判定按用户口径跳过；" +
                "success=${result.successCount}, failed=${result.failedCount}, " +
                "skipped=${result.skippedCount}, truncated=${result.truncatedByTimeLimit}，" +
                "交易日=${TradingCalendar.isTradingDay(now)}）",
            tag
        )
    } else if (!isSyncResultCompleteForSnapshot(result, now)) {
        return false
    } else if (result.successCount <= 0) {
        // 2026-12-22 用户口径：自动链路「只在**本轮价格确有更新**时写」。
        // 零成功（纯缓存命中 / 全跳过 / 空组合）说明库里价格一个都没变，重写只是把
        // 同一个数再固化一遍：历史页看不出任何变化，却会多一次同日先删后插。
        // 手动刷新不走这条（显式操作，12-19 口径「只要不是空组合就落点」）。
        //
        // 与 [snapshotSkipReason] 的分工：那里判的是「这一轮可不可信」（截断 / 全跳过 /
        // 失败率过半），全 0 极端仍按「无害覆盖」放行——那条语义服务的是资产变更后
        // 重算（`SnapshotRepository.refreshTodayAfterAssetChange`，改份额也要看得见），
        // 所以不能收进共享判据，只在本入口按来源收口。
        AppLogger.i(
            "本轮没有任何标的价格更新（纯缓存命中 / 零成功），不重复写当日快照: $today" +
                "（success=0, failed=${result.failedCount}, skipped=${result.skippedCount}）",
            tag
        )
        return false
    }
    return try {
        val snapshot = repository.replaceSnapshotForDate(today)
        if (snapshot != null) {
            // 来源不同、日志不同：手动刷新点（可能是截断/非交易日等值点）不得被误读成收盘点。
            if (origin == SnapshotWriteOrigin.MANUAL_REFRESH) {
                AppLogger.i(
                    "手动刷新已写当日快照（${origin.label}）: ${snapshot.date}, " +
                        "净资产: ¥${snapshot.netAssets}",
                    tag
                )
            } else {
                AppLogger.i("全量刷新后已刷新当日快照: ${snapshot.date}, 净资产: ¥${snapshot.netAssets}", tag)
            }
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
 * 截断、全跳过、失败率过半一律不落点。导入后的同步虽然只覆盖导入的标的，但此时库里的价格
 * 就是整张快照要用的价格；用同一口径否决，比拿「有成功就写」把混合价固化更安全。
 * （2026-12-16 起「20:00 后基金仍是 T-1」也不再否决落点，见
 * [isSyncResultCompleteForSnapshot] 的口径说明。）
 *
 * **这条 KDoc 此前是假的**：两处各自重写了一遍条件，谁也没调 [isSyncResultCompleteForSnapshot]。
 * 体检第 1 条把它收口成真正共用——本函数与 [saveTodaySnapshotIfEligible] 现在都直接调用它，
 * 改判据只需改那一处。两边剩下的差异只有各自的**前置条件**（本函数要求
 * `successCount > 0`；15:00 闸门 12-18 起两边都已拆掉，
 * 全时段落点），与完整性判据无关。
 *
 * ## P2-02（2026-12-31）：不再让位给「另一轮在途的全量同步」
 *
 * 原先本函数在 `PriceSyncCoordinator.isFullSyncInProgress()` 时直接 return。但它的前置条件
 * 已经要求「本轮 sync 完成」，让位之后只有「那一轮后台全量」会写——而它若截断 / 失败率过半 /
 * 全跳过同样不写，导入后的当日快照就永久缺一个点（首页已变、历史页仍是旧值）。
 * 现在按上面的硬约束照常落点，完整性仍走共享判据。
 *
 * ## 硬约束（调用方必须遵守）
 *
 * **调用方必须先完成 `PriceSyncCoordinator.sync`，并把该轮的 [SyncResult] 原样传入；
 * 未完成行情同步的导入入口不得调用本函数。** 少一次前置同步就调本函数，会用未取价的
 * 成交价（新建 Asset 无 `currentPrice` 时按 `purchasePrice` 估值）覆盖当日快照，且
 * `replaceSnapshotForDate` 会删当日全部旧快照并不可逆覆盖掉当天已有那个点。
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
    if (DataMaintenanceGate.isActive()) {
        AppLogger.i("数据维护中，跳过导入后的当日快照落点", tag)
        return
    }
    // P2-02（2026-12-31）：删掉原先「另一轮全量在途就合并」的提前 return。
    // 本函数的硬约束是「调用方必须先完成 PriceSyncCoordinator.sync 并把该轮结果原样传入」，
    // 所以走到这里时**本轮的取价早就结束了**，不存在「等它那轮结束才写到半新半旧的中间态」，
    // 拦下来只会让导入后的落点凭空消失（在途的后台全量若截断 / 失败率过半 / 全跳过也不写，
    // 那天就再没人补写）。完整性仍由下面的 [isSyncResultCompleteForSnapshot] 把守，
    // 12-19 口径已明确接受同一天里混合新旧价的微小误差。
    val today = now.toLocalDate().format(SNAPSHOT_DATE_FORMATTER)
    // 2026-12-18 起导入后刷新与 [saveTodaySnapshotIfEligible] 同一口径：拆掉 15:00 闸门，
    // 全时段（含上午导入拿到的午间价）落点，15:00 后再刷覆盖为收盘价；用户已确认接受
    // 午间价进当日快照。完整性门槛原样保留（「手动修正优先」12-19 起作废）。
    if (!isSyncResultCompleteForSnapshot(result, now)) {
        AppLogger.w(
            "导入后同步不完整（截断/全跳过/失败率过半），跳过当日快照：" +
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

/** 「每日保底点」的最早时刻：21:40（与每日兜底 Worker 同一时刻）。 */
internal val FLOOR_SNAPSHOT_TIME: LocalTime = LocalTime.of(21, 40)

/**
 * 现在是否已过「保底时刻」（北京时间 21:40）。
 *
 * 保底点只能在这个时刻之后补：此前 21:30 补偿 / 21:40 兜底还有机会给出真正的收盘点，
 * 抢在前面补会把主路径的结果顶掉。
 */
internal fun isFloorSnapshotWindow(now: LocalDateTime): Boolean =
    !now.toLocalTime().isBefore(FLOOR_SNAPSHOT_TIME)

/**
 * 该不该补「保底点」。纯判定，只有两个条件：
 * - 已过 [FLOOR_SNAPSHOT_TIME]；
 * - 今天**一个快照点都没有**（有任何一个点就不再补）。
 *
 * 「一天最多一次」由「当天已有任意点即不补」自然保证：补完当天就有点了，后续调用/重试
 * 全部返回 false。非交易日同样只会在整天无点时补一次，不会无节制造等值点。
 */
internal fun shouldSaveFloorSnapshot(now: LocalDateTime, hasSnapshotToday: Boolean): Boolean =
    !hasSnapshotToday && isFloorSnapshotWindow(now)

/**
 * 保底点是在什么场景下补的（只进日志，不影响判定）。
 *
 * 存在的意义是让 `grep 保底点` 时能直接看出「这次是兜底放弃、冷启动没落点、还是冷启动
 * 被取消/失败」——H1 之后取消轮也允许补，若不区分，日志里会误以为取消轮也正常写完了收盘点。
 */
enum class FloorSnapshotTrigger(val label: String) {
    /** 21:40 兜底 Worker 的「放弃」分支（含夜间重试上限）。 */
    WORKER_GIVE_UP("21:40兜底放弃"),

    /** 冷启动：本轮没有写出收盘点（不完整 / 判定不通过 / 早于 15:00）。 */
    COLD_START_NO_WRITE("冷启动未落点"),

    /** 冷启动：补刷被取消或抛异常（用户口径：宁可有点，误差可被时间抹平）。 */
    COLD_START_CANCELLED("冷启动取消/失败")
}

/**
 * 当天完全没有快照点时，用库内当时的可用数据强制补一个「保底点」。
 *
 * ## 为什么要有它（用户 2026-12-19 口径：每天不能缺点）
 *
 * 收盘点（21:30 补偿 / 21:40 兜底）仍是主路径，优先级不变；但两者都可能因为同步被截断、
 * 场外基金仍是 T-1、OEM 把 WorkManager 压掉而不落点，于是一整天没有点。长期记录里缺一天
 * 比一个略有偏差的点更糟，所以兜底时刻过后强制补一个：**不看完整性判据**（截断 / 全跳过 /
 * 失败率过半都不管），只要求「今天完全没点」。
 *
 * ## 时刻自己取（M4）
 *
 * 生产入口不接收 `now`：Worker 的 `doWork` 可能在 21:39 启动、21:45 才走到放弃分支，
 * 沿用开头那个 `now` 会得出「还没到 21:40」而放弃补点。判定必须用**调用这一刻**的时间，
 * 所以本函数内部调 [nowShanghai]；需要注入固定时刻的单测走 [saveFloorSnapshotAt]。
 *
 * ## 与收盘点怎么区分（H2）
 *
 * - 数据层：落成功后把日期写进 [SnapshotFloorPointStore]，任何后续写入都会清掉标记；
 * - 收盘判据 `isClosePointSnapshot` 会把「日期在集合里」的行当成**尚无收盘点**，
 *   所以真正的收盘数据仍然能覆盖它（21:30 补偿没有 close-exists 拦截，冷启动/兜底按此判据）；
 * - 日志：单独一条 WARN，带「非收盘点口径」、触发场景与净资产；
 * - 不参与「今晚已完成」标记：该标记只由收盘补偿轮按自己的结果写
 *   （[shouldMarkCloseRefreshComplete]），本函数不碰任何偏好。
 *
 * ## 边界
 *
 * - 空组合：`createSnapshot` 返回 null（它不会删除当天旧行），这里只记一条日志；
 * - 未知币种：`createSnapshot` 抛异常，这里吞掉记日志（保底点是附属动作，不能把
 *   Worker / 冷启动判失败）；
 * - 已有任何点（含用户手动刷新点、收盘点、更早的保底点）：直接返回 false，绝不覆盖；
 * - 取消轮（H1）：调用方在 `NonCancellable` 里调用本函数，显式传
 *   [FloorSnapshotTrigger.COLD_START_CANCELLED]，落下的仍然是保底点身份。
 *
 * @return 是否真的补上了保底点
 */
suspend fun saveFloorSnapshotIfDayEmpty(
    context: Context,
    repository: AssetRepository,
    snapshotRepository: SnapshotRepository,
    tag: String,
    trigger: FloorSnapshotTrigger = FloorSnapshotTrigger.WORKER_GIVE_UP
): Boolean = saveFloorSnapshotAt(
    now = nowShanghai(),
    context = context,
    repository = repository,
    snapshotRepository = snapshotRepository,
    tag = tag,
    trigger = trigger
)

/** [saveFloorSnapshotIfDayEmpty] 的可注入时刻版本（只给单测用；生产入口不暴露 `now`）。 */
internal suspend fun saveFloorSnapshotAt(
    now: LocalDateTime,
    context: Context,
    repository: AssetRepository,
    snapshotRepository: SnapshotRepository,
    tag: String,
    trigger: FloorSnapshotTrigger
): Boolean {
    val today = now.toLocalDate().format(SNAPSHOT_DATE_FORMATTER)
    if (DataMaintenanceGate.isActive()) {
        AppLogger.i("数据维护中，跳过补保底点: $today", tag)
        return false
    }
    // 读当天快照判「有没有点」。读失败按「有点」处理：不能在读不到库状态时盲写，
    // 否则可能把已有的收盘点顶掉（createSnapshot 是同日先删后插）。
    val existing = try {
        snapshotRepository.getSnapshotByDate(today)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        AppLogger.w("读取当日快照失败，放弃补保底点: ${e.message}", tag)
        return false
    }
    if (!shouldSaveFloorSnapshot(now, hasSnapshotToday = existing != null)) {
        return false
    }
    return try {
        val snapshot = repository.createSnapshot(today)
        if (snapshot == null) {
            AppLogger.w("补保底点跳过（${trigger.label}）：当天没有可计入的持仓: $today", tag)
            false
        } else {
            SnapshotFloorPointStore.getInstance(context).mark(today)
            AppLogger.w(
                "已补当日保底点（非收盘点口径，触发=${trigger.label}）: ${snapshot.date}, " +
                    "净资产: ¥${snapshot.netAssets}；今日此前无任何快照点，" +
                    "本点用当时库内可用价格强制落，可能含截断/基金T-1的旧价；" +
                    "后续真正的收盘点可以覆盖它",
                tag
            )
            true
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        AppLogger.e("补保底点失败（不影响当天其它流程）: ${e.message}", e, tag)
        false
    }
}
