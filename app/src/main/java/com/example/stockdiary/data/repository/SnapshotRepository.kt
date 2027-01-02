package com.example.stockdiary.data.repository

import android.content.Context
import androidx.room.withTransaction
import com.example.stockdiary.common.DataMaintenanceGate
import com.example.stockdiary.common.MarketClock
import com.example.stockdiary.common.TradingCalendar
import com.example.stockdiary.data.calculator.SnapshotAmountEditor
import com.example.stockdiary.data.calculator.SnapshotAmountInput
import com.example.stockdiary.data.prefs.SnapshotFloorPointStore
import com.example.stockdiary.data.price.PriceRoundLineage
import com.example.stockdiary.data.price.isSyncResultCompleteForSnapshot
import com.example.stockdiary.common.nowShanghai
import com.example.stockdiary.database.Asset
import com.example.stockdiary.database.AssetSnapshot
import com.example.stockdiary.database.StockDatabase
import com.example.stockdiary.utils.AppLogger
import com.example.stockdiary.data.price.ExchangeRateManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/**
 * 快照读写仓库。
 *
 * 从 [AssetRepository] 拆出来的理由：资产仓库同时背着「持仓 CRUD / 导入 / 分红 / 七个启动修复 /
 * 快照读写」五件事，文件一度超过千行；快照这块的写入顺序（先判空再删同日旧行）、
 * 未知币种拒绝都有独立语义，混在资产仓库里改一处要通读全文。
 *
 * [AssetRepository] 保留同名方法作为门面，调用点（ViewModel / Worker）无需改动。
 *
 * ## 日志 tag（体检第 7 条）
 *
 * 本类所有 [AppLogger] 调用的 tag 都是 `SnapshotRepository`。拆分时（4ff0117）6 处 tag
 * 被原样拷成资产仓库的名字，属于迁移遗漏：查过 git 历史，没有任何一笔提交说过
 * 「刻意沿用旧 tag 以兼容历史日志」，也没有单测依赖它。tag 错位的代价是排查手段失效——
 * `HANDOFF` 强调诊断靠 grep 日志，改动快照写入时 grep 资产仓库的 tag 会把快照仓库与
 * 资产仓库（持仓 CRUD / 导入 / 分红）的日志混在一起，下一次「为什么今天没有快照」就会读错类。
 *
 * 因此**按类名打 tag**，不要再改回旧名；4ff0117 之前的老日志里出现 `AssetRepository`
 * 是快照日志，读历史日志时注意这条时间分界。
 */
class SnapshotRepository private constructor(
    private val context: Context
) {
    private val db: StockDatabase
        get() = StockDatabase.getInstance(context)

    private val snapshotDao get() = db.snapshotDao()

    /**
     * 「同一时刻只允许一个入口落点」的写闸。
     *
     * 后台 Worker 与冷启动补刷曾在 2 秒内各写一次同日快照：两次都先读到「当天无行/旧行」，
     * 再各自 delete + insert，虽然最终仍是一行，但会多一次无意义的整行重写，且两次
     * 计算依据可能不同（一次用了新一轮价格、一次用了旧价）。这里把 [createSnapshot]
     * 串行化，只保证**落点入口互斥**，不改变落点日期、判空、时间戳与手动标记语义。
     */
    private val snapshotWriteMutex = Mutex()

    /**
     * 手动新增/编辑/删除资产成功后，刷新「今天」这一条快照。
     *
     * ## ⚠️ 时区口径：[now] 必须是北京时间（Asia/Shanghai）语义
     *
     * 即 `nowShanghai()` 的结果，**不是设备本地时间、不是 UTC**。快照 `date` 是键型日期，
     * `today` 直接由它推导；传进一个按 UTC（或纽约/伦敦）取的 `LocalDateTime`，
     * 北京时间 00:30 就会被归到前一天，当日点写到昨天上去。
     * 单测注入时同理：`LocalDateTime.of(2026, 12, 7, 0, 30)` 的语义就是「北京时间 12-07 00:30」。
     *
     * ## 盘中点（2026-12-11 用户拍板）
     *
     * 这条路径**不再看 15:00 收盘闸门**：资产一变就立刻落点，用户在盘中就能在历史页/
     * 日历上看到与首页数字一致的点。这么做的理由是「**一天一个点、以最晚为准**」——
     * 快照同日只保留一行，盘中点只是当天的临时值，15:00 之后的收盘点会用
     * [createSnapshot]（同日先删后插）把它覆盖掉；21:30 补偿轮与 21:40 兜底同样能覆盖，
     * 因为盘中点的 timestamp 早于当日 15:00，`closeSnapshotExistsToday` 判据不成立。
     *
     * 盘中点不需要任何「来源标记」：盘中、收盘、保底都只是同一天的一行，谁最后写谁生效。
     *
     * ## 2026-12-18 起：刷新 / 导入也全时段落点，仍守 15:00 闸门的只剩冷启动 / 兜底
     *
     * 用户 12-18 拍板「资产或价格变动或点击刷新就保存快照」：`saveTodaySnapshotIfEligible` /
     * `refreshTodaySnapshotAfterImport` 已与本路径一样拆掉 15:00 闸门（全时段落点，午间价
     * 进当日快照、15:00 后再刷会覆盖为收盘价）。仍保留闸门的是
     * [com.example.stockdiary.data.sync.SnapshotWorker] / 冷启动（`shouldCreateColdStartSnapshot`）/
     * `StartupOrchestrator.fillMissingSnapshots` —— 它们不是用户主动触发，靠
     * 「有价 as-of 达到收盘口径」防隔夜价冒充收盘点（`isSnapshotGateOpen` 因此保留）。
     *
     * 保留的保护（一个都不拆）：
     * - 最近一轮**全量同步不完整**时不重写（P1-2c）：截断 / 全跳过 / 失败率过半，
     *   不能用「部分新价 + 部分旧价」把已有金额顶掉；
     *   （2026-12-16 起「20:00 后基金仍 T-1」不再算不完整，见 [isSyncResultCompleteForSnapshot]。）
     * - **时间戳**判据（L3 口径）：没有当日快照，或快照 timestamp 早于 [modifiedAtMillis]
     *   → 保存一次（旧点没反映这次变更）；快照不早于本次修改 → 已是最新，不重复保存。
     *
     * 「手动修正优先」已于 2026-12-19 整体作废（见 [updateSnapshotAmounts] 的说明）：
     * 任何刷新都按「用户当前份额/持仓 × 刷新后的价格」重算，所以本路径和同步/导入/冷启动/
     * 21:30 补偿一样，都不再看手改标记。
     *
     * createSnapshot 对空组合返回 null 且不删旧行，因此清空最后一笔资产不会抹掉已有快照。
     * 快照是附属动作：刷新失败只记日志，不能把资产保存/删除本身打成失败。
     *
     * @param modifiedAtMillis 本次资产变更的时间（默认取调用时刻）
     * @param now 当前时刻，**必须已是北京时间（Asia/Shanghai）语义**；默认取 `nowShanghai()`，
     *   单测注入以钉住盘中/收盘/跨零点边界
     */
    suspend fun refreshTodayAfterAssetChange(
        modifiedAtMillis: Long = System.currentTimeMillis(),
        now: LocalDateTime = nowShanghai()
    ) {
        try {
            // 快照 date 是键型日期，统一按北京时间（出国/跨零点也归北京这一日）。
            // 从注入的 [now] 推导而不是另取一次 todayKey()：日期与判定用的时刻必须是同一瞬间，
            // 否则跨零点那一刻可能出现「按今天判、写到昨天」的错位。
            val today = now.toLocalDate().format(DateTimeFormatter.ISO_LOCAL_DATE)
            // 表过期保守兜底：内置休市表未覆盖当前年份时不写快照（宁可不出点，也不造错误点）。
            if (TradingCalendar.isCalendarExpired(now.toLocalDate())) {
                AppLogger.w(
                    "交易日历内置表未覆盖 ${now.year} 年（表过期），资产变更后不写当日快照: $today",
                    "SnapshotRepository"
                )
                return
            }
            // 数据维护期（恢复备份 / 清空所有数据）内拒绝自动快照写入：否则在途刷新/导入收尾
            // 会把旧持仓的新快照写进刚替换/刚清空的库。
            if (DataMaintenanceGate.isActive()) {
                AppLogger.i("数据维护中，资产变更后不写当日快照: $today", "SnapshotRepository")
                return
            }
            // 最近一轮全组合同步不完整时，资产变更也不重写：宁可保留旧点，
            // 也不拿「部分新价 + 部分旧价」覆盖。
            // P2-04（2026-12-31）：只认**今天**那一轮。昨天的不完整记录不能跨日否决今天的
            // 资产变更快照（首页数字已变、历史页今日点不动，纯加密/存款组合能一直卡到手动刷新）。
            val lastFullSync = runCatching {
                PriceSyncPreferencesManager.getInstance(context).getLastFullSyncResult(now.toLocalDate())
            }.getOrNull()
            if (lastFullSync != null && !isSyncResultCompleteForSnapshot(lastFullSync, now)) {
                AppLogger.i(
                    "最近一轮全量同步不完整（截断/全跳过/失败率过半），" +
                        "资产变更后不重写当日快照: $today",
                    "SnapshotRepository"
                )
                return
            }
            val existing = snapshotDao.getSnapshotByDate(today)
            if (existing != null && existing.timestamp >= modifiedAtMillis) {
                AppLogger.i(
                    "今日快照已反映最新持仓（快照 ${existing.timestamp} >= 变更 $modifiedAtMillis），" +
                        "不重复保存: $today",
                    "SnapshotRepository"
                )
                return
            }
            createSnapshot(today)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.e("刷新当日快照失败（不影响资产变更）: ${e.message}", e, "SnapshotRepository")
        }
    }

    /**
     * 创建快照。如果指定日期已存在快照，则先删除**全部**同日旧行再插入新快照，
     * 保证 `asset_snapshots.date` 唯一。
     *
     * @return 新建的快照；当天没有任何可计入的持仓时返回 null（主动跳过，不删旧行）
     */
    suspend fun createSnapshot(date: String): AssetSnapshot? = snapshotWriteMutex.withLock {
        val startedAt = System.nanoTime()
        if (DataMaintenanceGate.isActive()) {
            AppLogger.i("数据维护中，放弃创建快照（不删已有行）: $date", "SnapshotRepository")
            return@withLock null
        }
        val prefs = runCatching { PriceSyncPreferencesManager.getInstance(context) }.getOrNull()
        // 血缘只认「真正产出当前库内价格的同步轮次」；0/缺失时退回旧口径（老用户升级）。
        val priceRound = runCatching { prefs?.getLastPriceRound() }.getOrNull()
            ?.takeIf { it.completedAtMillis > 0L }
        val lastWriteLineage = runCatching { prefs?.getLastSnapshotWriteLineage() }.getOrNull()
            ?.takeIf { it.date.isNotBlank() && it.roundAtMillis > 0L }
        var committed = false
        var committedAssetCount = 0
        val created = try {
            db.withTransaction {
                // 事务内再确认一次：锁外检查到真正写库之间维护期可能刚开始。
                if (DataMaintenanceGate.isActive()) {
                    AppLogger.i("数据维护中，跳过创建快照: $date", "SnapshotRepository")
                    return@withTransaction null
                }
                // 先取持仓、确认非空，才删同日旧行。
                //
                // 顺序反过来的后果很隐蔽：从前是先 deleteSnapshotsByDate 再判空，而这里的
                // return@withTransaction null 只是让 lambda 正常返回、**不会回滚事务**，删除照旧提交
                // —— 于是清仓后点「保存快照」，当天原本正常的快照被静默抹掉，用户只看到
                // 「创建快照失败」，历史曲线白白少一个点。
                val assets = db.assetDao().getAllAssetsSync()
                // 用 isDebt 而不是 type.isLiability：后者只看类型，而「余额为负的加密借币」
                // 是 CRYPTO 类型 + balance<0，也算负债。只按类型判的话，组合里只剩负余额残行时
                // 守卫仍认为「有资产」→ 落一条 totalAssets=0 / netAssets<0 的假快照，
                // 而快照汇总本身用的是 isDebt —— 两套口径会让最大回撤被打成 100%。
                if (assets.none { !it.isDebt }) {
                    AppLogger.i("无持仓，跳过创建快照（不删当天已有行）: $date", "SnapshotRepository")
                    return@withTransaction null
                }
                // 未知币种一旦落库，历史里就会固化一份按 1:1 猜出来的假账。
                // 保存前整体拒绝（手动保存会把这个异常原文弹给用户；自动快照只记日志），
                // 绝不按 1:1 估算后写入。日志/异常都必须写清**哪只资产 × 哪个币种**，
                // 否则用户只知道「有币种没汇率」，得逐个资产翻。
                val unknownAssets = assets
                    .filterNot { ExchangeRateManager.isKnownCurrency((it.currency ?: "").uppercase()) }
                if (unknownAssets.isNotEmpty()) {
                    val detail = unknownAssets.joinToString("、") { asset ->
                        "${asset.name}(代码=${asset.symbol?.ifBlank { "无" } ?: "无"}, 币种=${asset.currency ?: "空"})"
                    }
                    val currencies = unknownAssets
                        .map { (it.currency ?: "空").uppercase() }
                        .distinct()
                    AppLogger.e(
                        "未知币种拒绝落点（不写半截快照）: $date，资产: $detail；" +
                            "币种: ${currencies.joinToString("、")}",
                        tag = "SnapshotRepository"
                    )
                    throw IllegalStateException(
                        "币种 ${currencies.joinToString("、")} 没有可用汇率（$detail），" +
                            "请先在设置中确认币种或改为人民币"
                    )
                }
                val existingToday = snapshotDao.getSnapshotByDate(date)
                val previousSnapshot = snapshotDao.getLatestSnapshot()
                // v19 新增：把写入快照时生效的 USD/CNY 汇率冻结进快照（历史快照保持 null）。
                val snapshot = AssetSnapshot.fromAssets(
                    assets,
                    date,
                    previousSnapshot,
                    exchangeRate = ExchangeRateManager.getRate("USD")
                )
                val existingIsFloorPoint = runCatching {
                    SnapshotFloorPointStore.getInstance(context).isFloorPoint(date)
                }.getOrDefault(false)
                if (priceRound != null && lastWriteLineage != null && lastWriteLineage.date == date) {
                    // 旧轮次不得覆盖新轮次已经写入的今日点（并发轮/迟到收尾的旧价写入）。
                    if (priceRound.completedAtMillis < lastWriteLineage.roundAtMillis) {
                        AppLogger.w(
                            "快照写入跳过（旧价格轮次不覆盖新轮次）: date=$date " +
                                "priceRound=${priceRound.completedAtMillis} " +
                                "已写轮次=${lastWriteLineage.roundAtMillis}",
                            "SnapshotRepository"
                        )
                        return@withTransaction existingToday
                    }
                    // 同一价格轮次且金额未变：合并重复触发，不再同日先删后插一遍。
                    // 保底点例外：必须让真正的收盘写入覆盖它并清掉保底身份，不能因金额相同跳过。
                    if (!existingIsFloorPoint &&
                        priceRound.completedAtMillis == lastWriteLineage.roundAtMillis &&
                        priceRound.roundId == lastWriteLineage.roundId &&
                        existingToday != null &&
                        sameSnapshotAmounts(existingToday, snapshot)
                    ) {
                        AppLogger.i(
                            "快照写入跳过（同一价格轮次且金额未变，合并重复写入）: date=$date " +
                                "priceRound=${priceRound.completedAtMillis} roundId=${priceRound.roundId}",
                            "SnapshotRepository"
                        )
                        return@withTransaction existingToday
                    }
                }
                // F-05：先清旧明细再删旧表头。旧行删除后其 snapshotId 不再存在，
                // 明细若留下就成孤儿（旧明细挂在新快照之外，备份/恢复也会原样带着）。
                snapshotDao.deleteSnapshotDetailsByDate(date)
                snapshotDao.deleteSnapshotsByDate(date)
                val snapshotId = snapshotDao.insertSnapshot(snapshot)
                committed = true
                committedAssetCount = assets.count { !it.isDebt }
                // 快照写入上下文：只记金额无法回答「这个点是拿哪一轮价格算的、
                // 有几只只能用旧价」。这些都能从内存态/偏好直接取，不额外查库/发请求：
                // - priceRound = 真正产出这批价格的同步轮次完成时刻（0 = 还没跑过，属冷启动首落点）
                // - roundId = 对应同步轮次，能直接对上 `轮次#xxxx` 日志
                // - staleAssets = 本轮没取到新价、只能沿用旧价的行情资产数（与新增成功数区分）
                // - currencies = 组合里出现的币种数（>1 说明含汇率折算）
                // - skipped = 上一轮被跳过标的的原因归集（Top 3，够判断「为什么少了几只」）
                // 同一日期口径（P2-04）：这是「今天这张快照是用哪一轮的价算的」的日志归因，
                // 隔夜那轮与它无关，传快照自身的日期免得跨零点错位。
                val snapshotDate = runCatching { LocalDate.parse(date) }.getOrNull()
                val lastFullSync = runCatching {
                    prefs?.getLastFullSyncResult(snapshotDate ?: MarketClock.today())
                }.getOrNull()
                val skippedText = lastFullSync?.skippedByReason
                    ?.entries
                    ?.sortedByDescending { it.value }
                    ?.take(3)
                    ?.joinToString(",") { "${it.key}=${it.value}" }
                    ?.ifBlank { "none" }
                    ?: "unknown"
                val priceRoundMillis = priceRound?.completedAtMillis
                    ?: (prefs?.getLastSyncTimeMillis() ?: 0L)
                val staleAssets = countStalePriceAssets(assets, priceRound)
                AppLogger.i(
                    "快照写入 date=$date net=${snapshot.netAssets} total=${snapshot.totalAssets} " +
                        "assets=${assets.count { !it.isDebt }} " +
                        "currencies=${assets.map { (it.currency ?: "CNY").uppercase() }.distinct().size} " +
                        "priceRound=$priceRoundMillis roundId=${priceRound?.roundId ?: 0} " +
                        "staleAssets=$staleAssets skipped=$skippedText",
                    "SnapshotRepository"
                )
                snapshot.copy(id = snapshotId)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // 真正的失败必须抛出去，不能吞成 null：调用方把 null 解释为「当天没有持仓」，
            // 磁盘满/DB 锁等异常会被误报成「没有持仓，未保存快照」，用户按提示反复重试也没用。
            // null 的语义从此只有一个：确实没有可计入的持仓，主动跳过。
            AppLogger.e("Failed to create snapshot: ${e.message}", e)
            throw e
        }
        if (committed) {
            // 这一行已被一次新的写入替换，不再是当初那个「当天完全没点、用当时可用数据强补」的
            // 保底点（补保底点自身的 mark 在写入之后才打）。
            created?.let {
                SnapshotFloorPointStore.getInstance(context).clear(date)
                priceRound?.let { round ->
                    runCatching {
                        prefs?.recordSnapshotWriteLineage(date, round.roundId, round.completedAtMillis)
                    }
                }
                val elapsedMs = (System.nanoTime() - startedAt) / 1_000_000
                AppLogger.i(
                    "createSnapshot 完成：date=$date 写入快照 1 行，资产 $committedAssetCount 只，耗时 ${elapsedMs}ms",
                    "SnapshotRepository"
                )
            }
        }
        created
    }

    /** 同一价格轮次重复触发时，比较除主键/时间戳外的金额列是否完全一致。 */
    private fun sameSnapshotAmounts(a: AssetSnapshot, b: AssetSnapshot): Boolean =
        a.date == b.date &&
            a.totalAssets == b.totalAssets &&
            a.totalLiabilities == b.totalLiabilities &&
            a.netAssets == b.netAssets &&
            a.totalCost == b.totalCost &&
            a.totalProfit == b.totalProfit &&
            a.yieldRate == b.yieldRate &&
            a.stockValue == b.stockValue &&
            a.fundValue == b.fundValue &&
            a.cryptoValue == b.cryptoValue &&
            a.bankDepositValue == b.bankDepositValue &&
            a.stockCost == b.stockCost &&
            a.fundCost == b.fundCost &&
            a.cryptoCost == b.cryptoCost &&
            a.bankDepositCost == b.bankDepositCost

    /**
     * 快照编辑：直接改写某一天的五个分类金额并重算总资产/净资产。
     *
     * 只改金额与汇总字段，`date`/`timestamp`/历史成本列原样保留（快照日期不可改）。
     * 与旧值完全一致时直接返回 false，不写库。
     *
     * **不再写「手动修正」标记**（2026-12-19 用户裁决）：手改只是把这一天当时的金额记下来，
     * 之后任何刷新（手动 / 导入 / 冷启动 / 21:30 / 21:40）都会按「用户当前份额/持仓 ×
     * 刷新后的价格」重算并覆盖它——用户原话「我改了份额就记录啊，刷新的是价格又不是份额，
     * 价格就按刷新后的来」。所以这里不需要、也不该再拦机器重算。
     *
     * @return 是否真的写入了一行
     */
    suspend fun updateSnapshotAmounts(date: String, input: SnapshotAmountInput): Boolean {
        if (DataMaintenanceGate.isActive()) {
            AppLogger.i("数据维护中，拒绝编辑快照金额: $date", "SnapshotRepository")
            return false
        }
        val snapshot = snapshotDao.getSnapshotByDate(date) ?: return false
        val updated = SnapshotAmountEditor.apply(snapshot, input)
        if (updated == snapshot) return false
        // F-05：金额是用户自己改的口径，库里的逐资产明细仍是旧值；表头与明细同事务处理，
        // 清掉该日明细，避免「明细小计 ≠ 表头合计」的错误小计继续被备份/恢复带出。
        db.withTransaction {
            snapshotDao.updateSnapshot(updated)
            snapshotDao.deleteSnapshotDetailsByDate(date)
        }
        // 用户把这天的金额改成自己的口径后，它就不再是「保底点」，标记必须一起清掉，
        // 否则历史页会把一个手改过的点显示成机器强补的保底点。
        SnapshotFloorPointStore.getInstance(context).clear(date)
        AppLogger.i(
            "Snapshot edited: $date, totalAssets=${updated.totalAssets}, netAssets=${updated.netAssets}",
            "SnapshotRepository"
        )
        return true
    }

    /** 语义与 createSnapshot 相同，保留别名供价格同步调用 */
    suspend fun replaceSnapshotForDate(date: String): AssetSnapshot? = createSnapshot(date)

    suspend fun getLatestSnapshot(): AssetSnapshot? = snapshotDao.getLatestSnapshot()

    suspend fun getSnapshotByDate(date: String): AssetSnapshot? = snapshotDao.getSnapshotByDate(date)

    fun getAllSnapshots(): Flow<List<AssetSnapshot>> = snapshotDao.getAllSnapshots()

    fun getSnapshotsInDateRange(startDate: String, endDate: String): Flow<List<AssetSnapshot>> =
        snapshotDao.getSnapshotsInDateRange(startDate, endDate)

    fun getSnapshotBeforeDate(startDate: String): Flow<AssetSnapshot?> =
        snapshotDao.getSnapshotBeforeDate(startDate)

    fun getInvalidDateSnapshots(): Flow<List<AssetSnapshot>> =
        snapshotDao.getInvalidDateSnapshots()

    fun getSnapshotCountFlow(): Flow<Int> = snapshotDao.getSnapshotCountFlow()

    fun getSnapshotMaxTimestampFlow(): Flow<Long?> = snapshotDao.getSnapshotMaxTimestampFlow()

    suspend fun getSnapshotsPage(limit: Int, offset: Int): List<AssetSnapshot> =
        snapshotDao.getSnapshotsPaged(offset = offset, limit = limit)

    fun getSnapshotsSince(startTime: Long): Flow<List<AssetSnapshot>> =
        snapshotDao.getSnapshotsSince(startTime)

    suspend fun getAllSnapshotsSync(): List<AssetSnapshot> = snapshotDao.getAllSnapshotsSync()

    suspend fun getSnapshotsSinceSync(startTime: Long): List<AssetSnapshot> =
        snapshotDao.getSnapshotsSinceSync(startTime)

    fun getRecentSnapshots(limit: Int): Flow<List<AssetSnapshot>> =
        snapshotDao.getRecentSnapshots(limit)

    suspend fun deleteSnapshot(snapshot: AssetSnapshot) {
        db.withTransaction {
            snapshotDao.deleteSnapshotDetailsBySnapshotId(snapshot.id)
            snapshotDao.deleteSnapshot(snapshot)
        }
    }

    suspend fun deleteSnapshotsByDate(date: String) {
        // F-05：明细按 snapshotId 挂在表头下，删表头不删明细会留下孤儿行。
        // 先删明细再删表头（明细查询依赖 asset_snapshots 里的行），同事务保证原子。
        db.withTransaction {
            snapshotDao.deleteSnapshotDetailsByDate(date)
            snapshotDao.deleteSnapshotsByDate(date)
        }
        // 行没了，保底点身份也必须一起消失：否则下次同一天再补保底点会因「已是保底点」
        // 被排除在收盘点之外，而库里其实一行都没有（M2 清理路径 ①）。
        SnapshotFloorPointStore.getInstance(context).clear(date)
    }

    companion object {
        @Volatile
        private var instance: SnapshotRepository? = null

        fun getInstance(context: Context): SnapshotRepository {
            return instance ?: synchronized(this) {
                instance ?: SnapshotRepository(context.applicationContext).also { instance = it }
            }
        }
    }
}

/**
 * 快照里「本轮没取到新价、只能沿用旧价」的行情资产数（写入日志 `staleAssets=N`）。
 *
 * 存款/负债没有行情不算 stale；有行情资产按本轮成功落库的资产 id 求差集。
 * 血缘缺失（老用户升级 / 还没成功同步过）时无法证明任何一只是新价，全部按旧价计。
 */
internal fun countStalePriceAssets(assets: List<Asset>, priceRound: PriceRoundLineage?): Int {
    val priceSynced = assets.filter { !it.isDebt && it.type.isPriceSynced }
    if (priceSynced.isEmpty()) return 0
    if (priceRound == null || priceRound.successCount <= 0) return priceSynced.size
    if (priceRound.updatedAssetIds.isNotEmpty()) {
        return priceSynced.count { it.id !in priceRound.updatedAssetIds }
    }
    return (priceSynced.size - priceRound.successCount).coerceAtLeast(0)
}
