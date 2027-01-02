package com.example.stockdiary.network

import com.example.stockdiary.data.export.writeAtomically
import com.example.stockdiary.utils.AppLogger
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 持仓快照的**磁盘层**：一只基金一个 JSON 文件，进程被杀后可直接复用。
 *
 * ## 为什么是文件而不是 Room
 *
 * 持仓是**可重抓的派生数据**，不是用户资产；为它建表就要走 v19 迁移，而门禁明确锁死
 * 「本机无 adb，v19 迁移无法真机端到端验证」。文件方案不碰 DB 版本，且「清空缓存」
 * 能整目录删掉，代价最小。
 *
 * ## 布局与语义
 *
 * - 目录：`filesDir/lookthrough/holdings/<安全化归一键>.json`；
 * - 一只一个文件：一轮抓取里只重写变化的基金，不会为 109 只重写 3~5MB 单文件；
 * - 每个文件带 [VERSION]，读回时版本不符 / JSON 损坏 / 字段非法 → **删掉该文件并跳过**
 *   （静默回源），绝不因为一个坏文件让整页打不开；
 * - 只存「持仓构成」：来源、报告期、持仓行、ETF 代码、联接持有目标 ETF 的比例、
 *   抓取时刻与 `archiveThrottled`。**不存** `isFromCache`（纯内存态）；
 *   `archiveThrottled` 字段仍保留序列化能力，但 [FundHoldingAPI] **不再把限流回落快照写盘**
 *   （2026-12-20）：它是 3 小时短 TTL 的临时产物，落盘后重启就脱离 TTL 上下文，会把
 *   一次 514 固化成「这只基金本来只有前十大」。旧版本已写盘的这类文件，读回时由
 *   [FundHoldingAPI] 跳过。
 *
 * 有效期判定不在这里：[FundHoldingAPI] 读回时用快照自己的 `fetchedAt` + 报告期，
 * 交给 [FundHoldingTtlPolicy] 按披露窗口判，避免「磁盘层按天、内存层按季」两套口径。
 */
internal class FundHoldingDiskStore(filesDir: File) {

    private val dir = File(filesDir, DIR_NAME)

    /** 读回全部可解析的快照：归一键 → 快照。坏文件顺手删除。 */
    fun loadAll(): Map<String, FundHoldingParser.Snapshot> {
        val files = dir.listFiles { file -> file.isFile && file.name.endsWith(SUFFIX) }
            ?: return emptyMap()
        if (files.isEmpty()) return emptyMap()

        val out = LinkedHashMap<String, FundHoldingParser.Snapshot>(files.size)
        files.forEach { file ->
            val parsed = try {
                readOne(file)
            } catch (e: Exception) {
                null
            }
            if (parsed == null) {
                // 损坏 / 版本不符 / 超限：自愈删除，下次回源重写。
                file.delete()
            } else {
                out[parsed.first] = parsed.second
            }
        }
        return out
    }

    /** 写一只基金；任何异常都吞掉并记一行 WARN（磁盘写失败不能影响本次结果）。 */
    fun save(key: String, snapshot: FundHoldingParser.Snapshot) {
        try {
            // 6 路并发首抓会同时到这里：`mkdirs()` 在目录已被别人创建时返回 false，
            // 只判返回值会把「目录已存在」当成失败并直接跳过写入（首轮丢好几只）。
            if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) {
                AppLogger.w("持仓磁盘缓存目录创建失败: ${dir.absolutePath}", TAG)
                return
            }
            val root = JSONObject()
                .put("v", VERSION)
                .put("key", key)
                .put("snapshot", toJson(snapshot))
            writeAtomically(File(dir, fileNameOf(key)), root.toString())
        } catch (e: Exception) {
            AppLogger.w("持仓磁盘缓存写入失败: $key ${e.message}", TAG)
        }
    }

    /** 删除整目录（与「清空缓存」联动）。 */
    fun clear() {
        try {
            dir.deleteRecursively()
        } catch (e: Exception) {
            AppLogger.w("持仓磁盘缓存清理失败: ${e.message}", TAG)
        }
    }

    /** 当前缓存文件数（单测 / 诊断用）。 */
    fun fileCount(): Int =
        dir.listFiles { file -> file.isFile && file.name.endsWith(SUFFIX) }?.size ?: 0

    private fun readOne(file: File): Pair<String, FundHoldingParser.Snapshot>? {
        if (file.length() > MAX_FILE_BYTES) return null
        val root = JSONObject(file.readText())
        if (root.optInt("v", -1) != VERSION) return null
        val key = root.optString("key").trim()
        val body = root.optJSONObject("snapshot") ?: return null
        if (key.isEmpty()) return null
        return key to fromJson(body)
    }

    private fun toJson(snapshot: FundHoldingParser.Snapshot): JSONObject {
        val stocks = JSONArray()
        snapshot.stocks.forEach { stock ->
            stocks.put(
                JSONObject()
                    .put("code", stock.code)
                    .put("name", stock.name)
                    .put("ratioPercent", stock.ratioPercent)
                    .put("exchange", stock.exchange)
                    .put("indexCode", stock.indexCode)
                    .put("industry", stock.industry)
            )
        }
        return JSONObject()
            .put("fundCode", snapshot.fundCode)
            .put("reportDate", snapshot.reportDate)
            .put("stocks", stocks)
            .put("bondCount", snapshot.bondCount)
            .put("fofCount", snapshot.fofCount)
            .put("bondRatioPercent", snapshot.bondRatioPercent)
            .put("fofRatioPercent", snapshot.fofRatioPercent)
            .put("etfCode", snapshot.etfCode)
            .put("etfName", snapshot.etfName)
            .put("etfRatioPercent", snapshot.etfRatioPercent)
            .put("fundType", snapshot.fundType)
            .put("fundTypeCode", snapshot.fundTypeCode)
            .put("indexCode", snapshot.indexCode)
            .put("fundInvestmentPercent", snapshot.fundInvestmentPercent)
            .put("fetchedAt", snapshot.fetchedAt)
            .put("coveragePercent", snapshot.coveragePercent)
            .put("source", snapshot.source)
            // 字段保留只为兼容旧文件；新写入不会来自限流回落快照（API 层已跳过）。
            .put("archiveThrottled", snapshot.archiveThrottled)
            .put("enrichmentVersion", snapshot.enrichmentVersion)
    }

    private fun fromJson(body: JSONObject): FundHoldingParser.Snapshot {
        val rows = body.optJSONArray("stocks")
        val stocks = ArrayList<FundHoldingParser.StockHolding>(rows?.length() ?: 0)
        for (index in 0 until (rows?.length() ?: 0)) {
            val row = rows?.optJSONObject(index) ?: continue
            val code = row.optString("code").trim()
            if (code.isEmpty()) continue
            stocks += FundHoldingParser.StockHolding(
                code = code,
                name = row.optString("name"),
                ratioPercent = row.optDouble("ratioPercent", 0.0),
                exchange = row.optString("exchange"),
                indexCode = row.optString("indexCode"),
                industry = row.optString("industry")
            )
        }
        return FundHoldingParser.Snapshot(
            fundCode = body.optString("fundCode"),
            reportDate = body.optString("reportDate"),
            stocks = stocks,
            bondCount = body.optInt("bondCount", 0),
            fofCount = body.optInt("fofCount", 0),
            bondRatioPercent = body.optDouble("bondRatioPercent", 0.0),
            fofRatioPercent = body.optDouble("fofRatioPercent", 0.0),
            etfCode = body.optString("etfCode"),
            etfName = body.optString("etfName"),
            etfRatioPercent = body.optDouble("etfRatioPercent", 0.0),
            fundType = body.optString("fundType"),
            fundTypeCode = body.optString("fundTypeCode"),
            indexCode = body.optString("indexCode"),
            fundInvestmentPercent = body.optDouble("fundInvestmentPercent", 0.0),
            fetchedAt = body.optLong("fetchedAt", 0L),
            coveragePercent = body.optDouble("coveragePercent", 0.0),
            source = body.optString("source").ifBlank { FundHoldingParser.SOURCE_MOBILE },
            archiveThrottled = body.optBoolean("archiveThrottled", false),
            // 旧磁盘文件没有该可选字段：缺省为 0，只有旧「空档案」快照会据此判一次过期自愈
            //（见 FundHoldingTtlPolicy / FundHoldingParser.ENRICHMENT_VERSION），其它旧快照不受影响。
            enrichmentVersion = body.optInt("enrichmentVersion", 0)
        )
    }

    /** 归一键 → 文件名。基金键只含字母数字和 `_ . -`，其余字符统一替换，避免路径穿越。 */
    private fun fileNameOf(key: String): String {
        val safe = key.map { ch ->
            if (ch.isLetterOrDigit() || ch == '_' || ch == '-' || ch == '.') ch else '_'
        }.joinToString("")
        return safe + SUFFIX
    }

    private companion object {
        const val TAG = "FundHoldingDisk"
        const val DIR_NAME = "lookthrough/holdings"
        const val SUFFIX = ".json"

        /**
         * 格式版本：字段增删改时必须 +1，旧文件会被整体丢弃并回源。
         *
         * v2（2026-12-19）：新增 `etfRatioPercent`（联接基金持有目标 ETF 的比例）。
         * 旧快照读回后比例为 0 = 未取得，会一直走「不缩放」口径直到下次回源——
         * 而全量快照 TTL 长达半年，等于这次修复对老用户永远不生效，因此必须换代重抓一次。
         *
         * v3（2026-12-20）：新增 `fundType` / `indexCode` / `fundInvestmentPercent`
         * （指数/联接与 QDII 基金中基金的归因依据）。同上：旧全量快照会一直缺画像，
         * 必须换代重抓一次，否则新状态对老用户永远不生效。
         *
         * 2026-12-22 新增的 `fundTypeCode`（`FUNDTYPE`，货币基金判据）是**可选增强字段**，
         * 按约束不再动 VERSION：旧文件读回为空串，计算层另有 `Asset.millionCopiesIncome`
         * 兜底识别货币基金，下次回源自然补齐。
         */
        const val VERSION = 3

        /** 单文件上限：全量快照约 500 行、实测 20~30KB，8MB 只用来挡脏文件。 */
        const val MAX_FILE_BYTES = 8L * 1024 * 1024
    }
}
