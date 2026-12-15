package com.example.stockdiary.data.dividend

import android.content.Context
import com.example.stockdiary.database.Dividend
import com.example.stockdiary.database.DividendDao
import com.example.stockdiary.database.StockDatabase
import com.example.stockdiary.data.repository.DividendRepository
import com.example.stockdiary.utils.AppLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 一次性清理 2026-12 诊断中确认的污染分红。
 *
 * 背景：sz161226 / sz160719 的分红记录实际来自 009451 / 007161 等其它基金，
 * 且当前空结果策略会永久保留。这里只在升级后执行一次：
 * 只删 isManual=0 的自动记录，删前把完整行写入 filesDir 的 JSON 备份；
 * 备份失败就中止删除，绝不“没备份先删”。
 *
 * ## 守卫必须按 symbol 独立（2026-12-13）
 *
 * 旧实现只有一个全局布尔键：任一 symbol 处理完就置位，下一次 `runIfNeeded()`
 * 直接整体返回。真机上 sz160719 的 5 条被清掉后，sz161226 的 30 条污染记录
 * 因为守卫已置位再也没被碰过。现在每个 target 各有自己的完成键，互不阻塞：
 * 一个 symbol 备份失败只跳过它自己，其余 symbol 仍会继续清理。
 *
 * 旧全局键 [LEGACY_GLOBAL_KEY] 刻意**不迁移**：它正是漏掉 sz161226 的原因，
 * 迁移过来等于把 bug 固化。升级后每个 target 会各跑一次，已清过的只是空操作
 * （没有自动记录 → 直接置该 symbol 的完成键，不写备份、不删任何行）。
 *
 * ## 2026-12-13 追加 fund_163415 / fund_002301
 *
 * 这两个 symbol 的自动分红同样被确认是串页污染（页面属于别的基金）。白名单只写
 * 这两个**精确 symbol**，不扩大到号段或前缀：名单本身无法证明库里的行一定是污染，
 * 只能处理已经由诊断确认过的标的。
 *
 * ## 2026-12-15 追加 6 只：**对账确认的多记**，不是串页污染
 *
 * [RECONCILE_EXCESS_TARGETS] 这 6 只的成因与上面两批**不同类**，别混成一句「污染」：
 * 它们是净值恒等式对账确认的「库里多记」——`LJJZ - DWJZ` 与天天基金 fhsp 页面、
 * 新浪 `getJJFHAll` 两源**全历史之和**精确吻合到 4 位小数，而库里比它多出 43 条
 * （007460 1 条 / 008395 6 条 / 007467 5 条 / 006998 5 条 / 016038 2 条 /
 * 006985 24 条），这些行在两个权威源里都不存在。诊断日志证据：
 *
 * | symbol | 净值差 | 库里记录之和 | 条数 | 上游两源之和 |
 * |---|---|---|---|---|
 * | fund_007460 | 0.0000 | 0.0530 | 1 | 0.0000（页面「暂无分红信息」） |
 * | fund_008395 | 0.1323 | 0.6643 | 14 | 0.1323（8 行） |
 * | fund_007467 | 0.3550 | 0.3905 | 44 | 0.3550（39 行） |
 * | fund_006998 | 0.1928 | 0.2818 | 35 | 0.1928（30 行） |
 * | fund_016038 | 0.0550 | 0.2650 | 6 | 0.0550（4 行） |
 * | fund_006985 | 0.0660 | 0.3640 | 29 | 0.0660（5 行） |
 *
 * 五只（007460 之外的）拆分表都是「暂无拆分信息!」、新浪 `cf:[]` 为空，故**不是**
 * 拆分/折算口径；007460 确有 2021-10-22 的 1:2.0000 份额分拆，但它的 raw 拆分表
 * 写「暂无拆分信息!」（拆分行只在报告期分页里），因此从来没被 `hasSplit` 标记过。
 *
 * **这些行为什么一直清不掉**：天天基金页面返回的条数永远少于库里，仓库层
 * （`DividendRepository` 的 cache-bust 重抓 + `DividendWriter` 的残缺解析保护，
 * 见 [com.example.stockdiary.data.repository.shouldReplaceRecordsOnFullRefresh]）
 * 把「页面少于库」一律当成「页面残缺」，于是选择**保留旧值**，这 43 条每天
 * 复现 WARN、永不自愈。也就是说这里的删除不属于「页面自证污染」，而是**人工确认过的
 * 对账结论**，名单因此只列这 6 个精确 symbol。
 *
 * **清完能重建**（已核实，不是猜）：删后库里该 symbol 的自动记录为 0 →
 * `existingAutoCount = 0` → `shouldReplaceRecordsOnFullRefresh(0, N)` 返回 true
 * （N ≥ 0 恒成立，见 `DividendRepositoryCachePolicyTest` 的 `(0, 10) → true` 用例）
 * → 下一次全量刷新走「删旧插新」，把上游那 N 条原样写回来（8/39/30/4/5）；
 * 007460 上游就是 0 条，写不回来也没关系——对账在 `records.isEmpty()` 时直接返回 null，
 * 不会再报。同时 `DividendRepository.kt` 里「`data.size < existingAutoCount` 才 cache-bust
 * 重抓」的前提也随 existingAutoCount=0 消失，不必再为它多发一次 fhsp 请求。
 *
 * ## 清完必须把抓取簿记一起清掉
 *
 * 只删 Room 行不够：[DividendFetchStateStore] 里还留着「今天抓过」的时间戳，
 * 同一轮预取的 `tryGetFromCache` 会直接命中旧结论，刚删掉的分红要等 TTL 过期才会重建。
 * 所以删除成功后回调 [onCleaned]，由仓库层把该 symbol 的内存缓存与抓取/失败/溯源簿记
 * 一并清掉；拆分标记（历史事实）刻意保留。
 *
 * ## 015598 为什么不放进 [DEFAULT_TARGETS]
 *
 * 它属于「页面明确写暂无分红、但库里仍有 16 条自动记录」。这类只能用
 * [com.example.stockdiary.network.FundDividendFetchOutcome.isTrustworthyEmpty]
 * 那条规则处理（页面声明无分红 **且** 页面确属本基金才允许清空自动记录），
 * 不能靠一份写死的 symbol 名单强删——名单无法证明库里的 16 条一定是污染。
 * 本 Runner 只处理**已由诊断确认来源页属于别的基金**的 161226/160719。
 *
 * 挂点放在 [com.example.stockdiary.data.sync.DividendPrefetchWorker] 开头，
 * 避免改另一个会话正在编辑的 StockDiaryApplication。
 */
internal interface DividendCleanupStore {
    suspend fun getBySymbol(symbol: String): List<Dividend>
    suspend fun deleteNonManualBySymbol(symbol: String)
}

internal class DividendCleanupRunner(
    private val store: DividendCleanupStore,
    private val backupDir: File,
    private val isDone: (String) -> Boolean,
    private val markDone: (String) -> Unit,
    private val onCleaned: (String) -> Unit = {},
    private val now: () -> Long = { System.currentTimeMillis() },
    private val writeBackup: (File, String) -> Boolean = { file, text ->
        file.parentFile?.mkdirs()
        file.writeText(text)
        file.length() > 0L
    },
    private val targets: List<String> = DEFAULT_TARGETS
) {

    suspend fun runIfNeeded() = withContext(Dispatchers.IO) {
        targets.forEach { symbol ->
            try {
                cleanSymbolIfNeeded(symbol)
            } catch (e: Exception) {
                // 单个 symbol 失败不连坐其它 symbol：每个 target 的完成键各自独立，
                // 失败的那个保持未置位，下个周期只重试它自己。
                AppLogger.e("分红清理失败[$symbol]，下次启动重试: ${e.message}", e, TAG)
            }
        }
    }

    private suspend fun cleanSymbolIfNeeded(symbol: String) {
        if (isDone(symbol)) return

        val allRows = store.getBySymbol(symbol)
        val rows = allRows.filter { !it.isManual }
        val manualCount = allRows.size - rows.size
        if (rows.isEmpty()) {
            markDone(symbol)
            AppLogger.i(
                "分红清理: $symbol 已无自动分红记录（保留手动 $manualCount 条）",
                TAG
            )
            return
        }

        val backupFile = File(backupDir, "dividend_cleanup_${symbol}_${now()}.json")
        val backupText = buildBackupJson(symbol, rows)
        if (!writeBackup(backupFile, backupText)) {
            AppLogger.e(
                "分红清理: $symbol 备份写入失败，已中止该 symbol 的删除（下次启动重试）: " +
                    backupFile.absolutePath,
                null,
                TAG
            )
            return
        }

        store.deleteNonManualBySymbol(symbol)
        // 删除后立刻让该 symbol 的缓存与抓取簿记失效，同一轮预取才会真正重建。
        onCleaned(symbol)
        markDone(symbol)
        AppLogger.i(
            "分红清理完成: $symbol 删除 ${rows.size} 条自动记录，保留手动 $manualCount 条；" +
                "备份=${backupFile.absolutePath}",
            TAG
        )
    }

    private fun buildBackupJson(symbol: String, rows: List<Dividend>): String {
        val array = JSONArray()
        rows.forEach { row ->
            array.put(
                JSONObject()
                    .put("id", row.id)
                    .put("symbol", row.symbol)
                    .put("name", row.name)
                    .put("amount", row.amount)
                    .put("date", row.date)
                    .put("payDate", row.payDate ?: JSONObject.NULL)
                    .put("isManual", row.isManual)
            )
        }
        return JSONObject()
            .put("createdAt", now())
            .put("symbol", symbol)
            .put("reason", cleanupReason(symbol))
            .put("count", rows.size)
            .put("rows", array)
            .toString(2)
    }

    private class RoomCleanupStore(private val dao: DividendDao) : DividendCleanupStore {
        override suspend fun getBySymbol(symbol: String): List<Dividend> = dao.getBySymbol(symbol)
        override suspend fun deleteNonManualBySymbol(symbol: String) =
            dao.deleteNonManualBySymbol(symbol)
    }

    companion object {
        private const val TAG = "DividendCleanup"
        private const val PREFS = "dividend_cleanup_prefs"

        /**
         * 旧版全局键（一次性清理 v1）。**只保留名字供文档与排查识别，不再读取**：
         * 它一旦为 true 就会让 sz161226 永远跳过，正是本笔要修的 bug。
         */
        internal const val LEGACY_GLOBAL_KEY = "v1_sz161226_sz160719"

        /** 每个 symbol 自己的完成键前缀（v2）。 */
        internal const val SYMBOL_KEY_PREFIX = "v2_symbol_"

        internal fun symbolKey(symbol: String): String = SYMBOL_KEY_PREFIX + symbol

        /**
         * 2026-12-15 追加：净值恒等式对账确认的「库里多记」6 只（第二批，性质**不是**串页污染）。
         *
         * 判定依据、每只的净值差/库里之和/上游两源之和对照表，以及「清完为什么能重建」，
         * 都写在类 KDoc 的「2026-12-15 追加 6 只」一节里。
         *
         * 单独抽成一个常量是为了让备份 JSON 的 `reason` 按批次写清成因
         * （[cleanupReason]），也为了只钉这 6 个**精确 symbol**：对账只能证明
         * 「库里比净值差多」，证明不了别的标的也这样。
         */
        internal val RECONCILE_EXCESS_TARGETS = listOf(
            "fund_007460",
            "fund_008395",
            "fund_007467",
            "fund_006998",
            "fund_016038",
            "fund_006985"
        )

        internal val DEFAULT_TARGETS = listOf(
            "sz161226",
            "fund_161226",
            "sz160719",
            "fund_160719",
            // 2026-12-13 追加：同样确认过来源页属于别的基金
            "fund_163415",
            "fund_002301"
        ) + RECONCILE_EXCESS_TARGETS

        /**
         * 备份 JSON 的 `reason`：**按成因分开写**，两种批次不能共用一句「污染」。
         *
         * 串页污染 = 抓到的行来自别的基金的页面；多记 = 行在库里但两个权威源都没有
         * （净值差对不上）。事后翻备份只能靠这一行区分，混写等于把结论抹平。
         */
        internal fun cleanupReason(symbol: String): String =
            if (symbol in RECONCILE_EXCESS_TARGETS) {
                "$symbol reconcile excess dividend cleanup"
            } else {
                "$symbol contaminated dividend cleanup"
            }

        fun getInstance(context: Context): DividendCleanupRunner {
            val appContext = context.applicationContext
            val prefs = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val dao = StockDatabase.getInstance(appContext).dividendDao()
            return DividendCleanupRunner(
                store = RoomCleanupStore(dao),
                backupDir = appContext.filesDir,
                isDone = { symbol -> prefs.getBoolean(symbolKey(symbol), false) },
                markDone = { symbol ->
                    prefs.edit().putBoolean(symbolKey(symbol), true).apply()
                },
                onCleaned = { symbol ->
                    DividendRepository.getInstance(appContext).clearSymbolStateAfterCleanup(symbol)
                }
            )
        }
    }
}
