package com.example.stockdiary.data.backup

import com.example.stockdiary.database.AssetSnapshot
import com.example.stockdiary.database.AssetSnapshotDetail
import com.example.stockdiary.database.Dividend
import com.example.stockdiary.database.Transaction
import java.time.LocalDate
import java.time.format.DateTimeParseException

private val ISO_DATE = Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}")

/**
 * 严格校验 `yyyy-MM-dd` 且日历合法（`LocalDate.parse` 使用 ISO_LOCAL_DATE，STRICT，
 * `2026-02-30` 会被拒——不用 SMART 解析，避免宽松归一后把 2 月 30 号吞成 2 月 28 号）。
 *
 * 刻意提为**包内顶层函数**而不是留在 [BackupRestoreSanitizer] 里：[BackupCodec.decodePrefs] /
 * [BackupCodec.countSplitDates] 的折算日过滤必须与恢复清洗（[BackupRestoreSanitizer.cleanSplitDates]）
 * 逐条同口径——「decode 收下的条数 = 清洗后条数 = summaryOf 条数」三点一致，
 * 含日历非法日期的条目才不会出现「decode 收下、恢复回填时被丢」。抽成共享函数
 * 保证两处永远同步，同时 BackupCodec 不反向依赖 sanitizer object（不引入编码器→清洗器的方向）。
 */
internal fun isValidIsoDate(raw: String): Boolean {
    if (!ISO_DATE.matches(raw)) return false
    return try {
        LocalDate.parse(raw)
        true
    } catch (e: DateTimeParseException) {
        false
    }
}

/**
 * 备份恢复前的**事务外**数据清洗（纯内存映射，不碰 DAO）。
 *
 * ## 为什么需要它
 *
 * `BackupCodec.validatePayload` 只校验了主键/业务键重复与数值有限性：
 * - **不校验日期格式**：手工编辑过或旧版本导出的备份可以把 `2026-13-01`、`2026-02-30`
 *   这类日期写回 `asset_snapshots` / `dividend` / `transactions`。库里这些行不参与按日期
 *   的范围查询，还会让「快照表有脏日期」的旧病复发（2027-01-01 历史页 HST-03 才刚为此
 *   加过 SQL 兜底）。
 * - **不管引用一致性**：`asset_snapshot_details.snapshotId` 指向不存在的快照就是孤儿明细
 *   （`decode_孤儿snapshotId不强制拒绝` 的口径是「不因孤儿拒绝整包恢复」，但没有承诺
 *   要原样写回）；
 * - **不管同日多行**：`asset_snapshots.date` 只有普通索引（不是唯一索引），备份里同日
 *   多行会在恢复后重新制造「同一天两个点」，而启动去重 `repairDuplicateSnapshots`
 *   有一次性守卫，已经置位就不会再清。
 * 数据库层没有外键/CHECK（v18 不升版本，A7 硬禁 v19），只能在落库前把住。
 *
 * ## 口径
 *
 * - **日期**：必须是 `yyyy-MM-dd` 且为真实日历日（`LocalDate.parse` 走 ISO 严格解析，
 *   `2026-02-30` 会被拒——不用 SMART 解析，避免宽松归一后把 2 月 30 号吞成 2 月 28 号）。
 * - **快照**：日期非法的行丢弃；同一 `date` 多行只保留 `timestamp` 最大的一条
 *   （并列取 `id` 最大），与启动修复 [com.example.stockdiary.data.repository.AssetRepository.repairDuplicateSnapshots]
 *   的「保留最新」同口径。
 * - **明细**：只保留 `snapshotId` 落在清洗后快照集合里的行；原库就悬空的（孤儿）与挂在
 *   被丢弃快照上的分别计数。
 * - **分红**：`date` 非法整行丢弃；`payDate` 非空且非法只清空为 `null`（发放日本来就可空，
 *   没有理由为一列展示日期丢掉整笔分红）。
 * - **流水**：`date` 非法整行丢弃。**不按 `findDuplicate` 的五字段键去重**：那是导入期的
 *   去重规则（`symbol|type|quantity|price|date`，不含 `account/fee`），用户同一天同价同量
 *   的两笔真实分批成交是合法的，备份恢复按它去重会误删真实流水。
 *
 * ## 取舍
 *
 * 清洗是**丢弃/置空**而不是中止恢复：损坏的是个别行，整包拒绝会让用户连合法数据都恢复
 * 不了（与 `decode_孤儿snapshotId不强制拒绝` 同一取舍）。被丢掉的行数由 [Cleaned.summary]
 * 交给调用方写日志，不静默。
 */
internal object BackupRestoreSanitizer {

    /** 折算日清洗结果：保留下来的 symbol → 日期，以及被丢弃的非法条数。 */
    data class CleanedSplitDates(
        val splitDates: Map<String, String>,
        val droppedInvalidSplitDates: Int
    )

    /**
     * 清洗备份 `prefs.splitDates` 节（v3 起）：日期非法的条目丢弃并计数，**不整包拒绝**。
     *
     * 与四张表的日期口径一致（[isValidIsoDate]：严格 `yyyy-MM-dd` + 真实日历日）。
     * 不进 [Cleaned] / [cleanInPlace]：那两条路径原地改的是 Room 表列表，而折算日不落 Room，
     * 由恢复侧在清空抓取簿记之后直写 SharedPreferences，故单独成函数、在调用点写回前清洗。
     * 丢弃的条目不补：缺失即「这只基金按未折算处理」，下次抓取到拆分详情时会重新记下。
     */
    fun cleanSplitDates(splitDates: Map<String, String>): CleanedSplitDates {
        if (splitDates.isEmpty()) return CleanedSplitDates(splitDates, 0)
        val kept = LinkedHashMap<String, String>()
        var dropped = 0
        for ((symbol, date) in splitDates) {
            if (!symbol.isBlank() && isValidIsoDate(date)) {
                kept[symbol] = date
            } else {
                dropped++
            }
        }
        return CleanedSplitDates(kept, dropped)
    }

    /**
     * 清洗结果：四张表清洗后的列表 + 各类丢弃计数（用于日志）。
     */
    data class Cleaned(
        val snapshots: List<AssetSnapshot>,
        val snapshotDetails: List<AssetSnapshotDetail>,
        val dividends: List<Dividend>,
        val transactions: List<Transaction>,
        val droppedInvalidSnapshotDates: Int,
        val droppedDuplicateSnapshots: Int,
        val droppedOrphanDetails: Int,
        val droppedDetailsOfDiscardedSnapshots: Int,
        val droppedInvalidDividendDates: Int,
        val clearedInvalidPayDates: Int,
        val droppedInvalidTransactionDates: Int,
    ) {
        /** 被整行丢弃的行数合计（不含仅清空发放日的） */
        val totalDropped: Int
            get() = droppedInvalidSnapshotDates + droppedDuplicateSnapshots +
                droppedOrphanDetails + droppedDetailsOfDiscardedSnapshots +
                droppedInvalidDividendDates + droppedInvalidTransactionDates

        /** 是否有任何改动（含只清空了发放日的） */
        val changed: Boolean
            get() = totalDropped > 0 || clearedInvalidPayDates > 0

        /** 只列非零项，日志一行可读；全零时返回「无」。 */
        fun summary(): String {
            val parts = ArrayList<String>(7)
            if (droppedInvalidSnapshotDates > 0) parts += "快照日期非法 $droppedInvalidSnapshotDates 行"
            if (droppedDuplicateSnapshots > 0) parts += "同日重复快照 $droppedDuplicateSnapshots 行"
            if (droppedOrphanDetails > 0) parts += "孤儿快照明细 $droppedOrphanDetails 行"
            if (droppedDetailsOfDiscardedSnapshots > 0) {
                parts += "随被丢弃快照丢弃的明细 $droppedDetailsOfDiscardedSnapshots 行"
            }
            if (droppedInvalidDividendDates > 0) parts += "分红日期非法 $droppedInvalidDividendDates 行"
            if (clearedInvalidPayDates > 0) parts += "分红发放日非法已置空 $clearedInvalidPayDates 行"
            if (droppedInvalidTransactionDates > 0) parts += "流水日期非法 $droppedInvalidTransactionDates 行"
            return if (parts.isEmpty()) "无" else parts.joinToString("、")
        }
    }

    /**
     * 原地清洗（省掉 `cleaned` 列表与 `payload` 原列表并存的内存放大）。
     *
     * `BackupCodec.decode` 返回的四张表都是 [ArrayList]；满足该前提时就地压缩/替换元素，
     * 不分配第二份列表，也不复制未改动的行对象（仅非法 payDate 行 copy 一次）。
     * 非 ArrayList（例如单测里 `listOf(...)` 构造的载荷）回退到 [clean] 保持纯函数语义。
     */
    fun cleanInPlace(payload: BackupPayload): Cleaned {
        val snapshots = payload.snapshots
        val snapshotDetails = payload.snapshotDetails
        val dividends = payload.dividends
        val transactions = payload.transactions
        if (snapshots !is ArrayList<*> ||
            snapshotDetails !is ArrayList<*> ||
            dividends !is ArrayList<*> ||
            transactions !is ArrayList<*>
        ) {
            return clean(snapshots, snapshotDetails, dividends, transactions)
        }
        @Suppress("UNCHECKED_CAST")
        val snapshotList = snapshots as ArrayList<AssetSnapshot>
        @Suppress("UNCHECKED_CAST")
        val detailList = snapshotDetails as ArrayList<AssetSnapshotDetail>
        @Suppress("UNCHECKED_CAST")
        val dividendList = dividends as ArrayList<Dividend>
        @Suppress("UNCHECKED_CAST")
        val transactionList = transactions as ArrayList<Transaction>

        val originalSnapshotIds = snapshotList.mapTo(HashSet()) { it.id }
        // ---- 快照：原地去非法日期 + 同 date 去重 ----
        var droppedInvalidSnapshotDates = 0
        val winnerByDate = HashMap<String, AssetSnapshot>()
        for (snapshot in snapshotList) {
            if (!isValidIsoDate(snapshot.date)) {
                droppedInvalidSnapshotDates++
                continue
            }
            val current = winnerByDate[snapshot.date]
            if (current == null ||
                snapshot.timestamp > current.timestamp ||
                (snapshot.timestamp == current.timestamp && snapshot.id > current.id)
            ) {
                winnerByDate[snapshot.date] = snapshot
            }
        }
        var droppedDuplicateSnapshots = 0
        var write = 0
        for (read in snapshotList.indices) {
            val snapshot = snapshotList[read]
            if (!isValidIsoDate(snapshot.date)) continue
            if (winnerByDate[snapshot.date] === snapshot) {
                snapshotList[write++] = snapshot
            } else {
                droppedDuplicateSnapshots++
            }
        }
        while (snapshotList.size > write) snapshotList.removeAt(snapshotList.size - 1)

        // ---- 明细：原地过滤（保留挂载在保留快照上的行）----
        val keptSnapshotIds = HashSet<Long>(snapshotList.size)
        for (i in 0 until snapshotList.size) keptSnapshotIds.add(snapshotList[i].id)
        var droppedOrphanDetails = 0
        var droppedDetailsOfDiscardedSnapshots = 0
        write = 0
        for (read in detailList.indices) {
            val detail = detailList[read]
            if (detail.snapshotId in keptSnapshotIds) {
                detailList[write++] = detail
            } else if (detail.snapshotId !in originalSnapshotIds) {
                droppedOrphanDetails++
            } else {
                droppedDetailsOfDiscardedSnapshots++
            }
        }
        while (detailList.size > write) detailList.removeAt(detailList.size - 1)

        // ---- 分红：原地过滤 + payDate 非法置空 ----
        var droppedInvalidDividendDates = 0
        var clearedInvalidPayDates = 0
        write = 0
        for (read in dividendList.indices) {
            val dividend = dividendList[read]
            if (!isValidIsoDate(dividend.date)) {
                droppedInvalidDividendDates++
                continue
            }
            val payDate = dividend.payDate
            if (payDate != null && payDate.isNotBlank() && !isValidIsoDate(payDate)) {
                clearedInvalidPayDates++
                dividendList[write++] = dividend.copy(payDate = null)
            } else {
                dividendList[write++] = dividend
            }
        }
        while (dividendList.size > write) dividendList.removeAt(dividendList.size - 1)

        // ---- 流水：原地过滤（不按 findDuplicate 五字段去重）----
        var droppedInvalidTransactionDates = 0
        write = 0
        for (read in transactionList.indices) {
            val transaction = transactionList[read]
            if (isValidIsoDate(transaction.date)) {
                transactionList[write++] = transaction
            } else {
                droppedInvalidTransactionDates++
            }
        }
        while (transactionList.size > write) transactionList.removeAt(transactionList.size - 1)

        return Cleaned(
            snapshots = snapshotList,
            snapshotDetails = detailList,
            dividends = dividendList,
            transactions = transactionList,
            droppedInvalidSnapshotDates = droppedInvalidSnapshotDates,
            droppedDuplicateSnapshots = droppedDuplicateSnapshots,
            droppedOrphanDetails = droppedOrphanDetails,
            droppedDetailsOfDiscardedSnapshots = droppedDetailsOfDiscardedSnapshots,
            droppedInvalidDividendDates = droppedInvalidDividendDates,
            clearedInvalidPayDates = clearedInvalidPayDates,
            droppedInvalidTransactionDates = droppedInvalidTransactionDates
        )
    }

    fun clean(
        snapshots: List<AssetSnapshot>,
        snapshotDetails: List<AssetSnapshotDetail>,
        dividends: List<Dividend>,
        transactions: List<Transaction>,
    ): Cleaned {
        // ---- 快照：先丢非法日期，再同 date 去重（保留 timestamp 最大，并列取 id 最大）----
        val validSnapshots = snapshots.filter { isValidIsoDate(it.date) }
        val droppedInvalidSnapshotDates = snapshots.size - validSnapshots.size

        val winnerByDate = HashMap<String, AssetSnapshot>()
        for (snapshot in validSnapshots) {
            val current = winnerByDate[snapshot.date]
            if (current == null ||
                snapshot.timestamp > current.timestamp ||
                (snapshot.timestamp == current.timestamp && snapshot.id > current.id)
            ) {
                winnerByDate[snapshot.date] = snapshot
            }
        }
        // 用引用判等（列表里的实例是同一对象），保留胜出行的原始次序
        val keptSnapshots = validSnapshots.filter { winnerByDate[it.date] === it }
        val droppedDuplicateSnapshots = validSnapshots.size - keptSnapshots.size

        // ---- 明细：只留挂在保留快照上的；孤儿与挂在被丢弃快照上的分开计数 ----
        val originalSnapshotIds = snapshots.mapTo(HashSet()) { it.id }
        val keptSnapshotIds = keptSnapshots.mapTo(HashSet()) { it.id }
        val keptDetails = snapshotDetails.filter { it.snapshotId in keptSnapshotIds }
        val droppedOrphanDetails = snapshotDetails.count { it.snapshotId !in originalSnapshotIds }
        val droppedDetailsOfDiscardedSnapshots =
            snapshotDetails.size - keptDetails.size - droppedOrphanDetails

        // ---- 分红：date 非法丢弃；payDate 非空且非法只置空 ----
        var droppedInvalidDividendDates = 0
        var clearedInvalidPayDates = 0
        val keptDividends = dividends.mapNotNull { dividend ->
            if (!isValidIsoDate(dividend.date)) {
                droppedInvalidDividendDates++
                return@mapNotNull null
            }
            val payDate = dividend.payDate
            if (payDate != null && payDate.isNotBlank() && !isValidIsoDate(payDate)) {
                clearedInvalidPayDates++
                dividend.copy(payDate = null)
            } else {
                dividend
            }
        }

        // ---- 流水：date 非法丢弃；不按 findDuplicate 五字段去重 ----
        val keptTransactions = transactions.filter { isValidIsoDate(it.date) }
        val droppedInvalidTransactionDates = transactions.size - keptTransactions.size

        return Cleaned(
            snapshots = keptSnapshots,
            snapshotDetails = keptDetails,
            dividends = keptDividends,
            transactions = keptTransactions,
            droppedInvalidSnapshotDates = droppedInvalidSnapshotDates,
            droppedDuplicateSnapshots = droppedDuplicateSnapshots,
            droppedOrphanDetails = droppedOrphanDetails,
            droppedDetailsOfDiscardedSnapshots = droppedDetailsOfDiscardedSnapshots,
            droppedInvalidDividendDates = droppedInvalidDividendDates,
            clearedInvalidPayDates = clearedInvalidPayDates,
            droppedInvalidTransactionDates = droppedInvalidTransactionDates,
        )
    }
}
