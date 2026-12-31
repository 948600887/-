package com.example.stockdiary.network

import com.example.stockdiary.data.export.writeAtomically
import com.example.stockdiary.utils.AppLogger
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale

/**
 * 标普500 代理权重（IVV 持仓表）的**磁盘层**：一个 JSON 文件，把 asOf 一起存下来。
 *
 * ## 为什么落盘
 *
 * 权重表是低频派生数据（每天一份、约 96KB），但它是**唯一的标普500 代理口径**；
 * 冷启动 / 断网时若只能回源，页面就只剩一行「取数失败」。落盘后：
 * - 7 天内的文件直接复用（asOf 随文件一起存，展示的日期永远来自文件本身，不是抓取时刻）；
 * - 超过 7 天由 [Sp500ProxyApi] 强制回源，避免把一份过期权重长期当成当前口径。
 *
 * 不碰 Room、不改库版本（A7 锁 v18）。坏文件读不出来就删掉并回源，绝不让一页打不开。
 */
internal class Sp500ProxyDiskStore(filesDir: File) {

    private val file = File(File(filesDir, DIR_NAME), FILE_NAME)

    /** 读回落盘快照；不存在 / 版本不符 / 内容非法都返回 null（顺手删坏文件）。 */
    fun load(): Sp500ProxyApi.Snapshot? {
        if (!file.isFile || file.length() <= 0L || file.length() > MAX_FILE_BYTES) return null
        return try {
            val root = JSONObject(file.readText())
            if (root.optInt("v", -1) != VERSION) {
                file.delete()
                return null
            }
            val asOf = root.optString("asOfDate").trim()
            val fetchedAt = root.optLong("fetchedAt", 0L)
            if (asOf.isEmpty() || fetchedAt <= 0L) {
                file.delete()
                return null
            }
            val rows = root.optJSONArray("holdings") ?: JSONArray()
            val holdings = ArrayList<Sp500HoldingsCsvParser.Holding>(rows.length())
            for (index in 0 until rows.length()) {
                val row = rows.optJSONObject(index) ?: continue
                val ticker = row.optString("ticker").trim()
                val weight = row.optDouble("weightPercent", 0.0)
                if (ticker.isEmpty() || !weight.isFinite() || weight <= 0.0) continue
                holdings += Sp500HoldingsCsvParser.Holding(
                    ticker = ticker,
                    name = row.optString("name"),
                    weightPercent = weight
                )
            }
            if (holdings.isEmpty()) {
                file.delete()
                return null
            }
            // 与 Sp500HoldingsCsvParser 的合计上限 ≤100 对称：磁盘文件被手改 / 损坏后
            // 合计超过 100 会让代理敞口大于代理市值（覆盖率 >100%），整表判坏并回源。
            val totalWeight = holdings.sumOf { it.weightPercent }
            if (totalWeight <= 0.0 || totalWeight > MAX_TOTAL_WEIGHT_PERCENT + 1e-6) {
                AppLogger.w(
                    "标普500代理权重磁盘缓存合计异常: %.4f%%（%d 只）"
                        .format(Locale.US, totalWeight, holdings.size),
                    TAG
                )
                file.delete()
                return null
            }
            Sp500ProxyApi.Snapshot(
                holdings = holdings,
                asOfDate = asOf,
                fetchedAt = fetchedAt,
                source = root.optString("source").ifBlank { Sp500ProxyApi.SOURCE_LABEL },
                fromCache = true
            )
        } catch (e: Exception) {
            AppLogger.w("标普500代理权重缓存损坏，已删除: ${e.message}", TAG)
            file.delete()
            null
        }
    }

    /** 写盘；任何异常都吞掉并记一行 WARN（磁盘写失败不能影响本次展示）。 */
    fun save(snapshot: Sp500ProxyApi.Snapshot) {
        try {
            val dir = file.parentFile
            if (dir != null && !dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) {
                AppLogger.w("标普500代理权重缓存目录创建失败: ${dir.absolutePath}", TAG)
                return
            }
            val rows = JSONArray()
            snapshot.holdings.forEach { holding ->
                rows.put(
                    JSONObject()
                        .put("ticker", holding.ticker)
                        .put("name", holding.name)
                        .put("weightPercent", holding.weightPercent)
                )
            }
            val root = JSONObject()
                .put("v", VERSION)
                .put("asOfDate", snapshot.asOfDate)
                .put("fetchedAt", snapshot.fetchedAt)
                .put("source", snapshot.source)
                .put("holdings", rows)
            writeAtomically(file, root.toString())
        } catch (e: Exception) {
            AppLogger.w("标普500代理权重缓存写入失败: ${e.message}", TAG)
        }
    }

    /** 删除缓存（与「清空缓存」联动）。 */
    fun clear() {
        try {
            file.delete()
        } catch (e: Exception) {
            AppLogger.w("标普500代理权重缓存清理失败: ${e.message}", TAG)
        }
    }

    private companion object {
        const val TAG = "Sp500ProxyDisk"
        const val DIR_NAME = "lookthrough"
        const val FILE_NAME = "sp500_proxy_weights.json"

        /**
         * 格式版本：字段增删改时 +1，旧文件整体丢弃并回源。
         * v2：类别股（BRK.B / BF.B）已进代理表；v1 文件少这两只，让旧缓存失效重抓。
         */
        const val VERSION = 2

        /** 单文件上限：503 行约 30~40KB，4MB 只用来挡脏文件。 */
        const val MAX_FILE_BYTES = 4L * 1024 * 1024

        /** 权重合计上限：与 [Sp500HoldingsCsvParser] 的 ≤100 对称。 */
        const val MAX_TOTAL_WEIGHT_PERCENT = 100.0
    }
}
