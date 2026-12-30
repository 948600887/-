package com.example.stockdiary.network

import com.example.stockdiary.data.export.writeAtomically
import com.example.stockdiary.utils.AppLogger
import org.json.JSONObject
import java.io.File

/**
 * 「上次尝试抓取某只基金」的时刻表（`filesDir/lookthrough/attempts.json`）。
 *
 * ## 为什么需要它（2026-12-21 真机日志）
 *
 * 增量补抓的轮转游标原本**只活在进程里**：`PortfolioHoldingAPI` 缓存里没有快照的基金
 * （抓失败的、限流回落的——后者按设计不落盘）排序时拿不到 `fetchedAt`，只能按市值降序，
 * 于是每次进程重启都从「市值最大的 15 只」重新开始。12-21 真机 140 次抓取只覆盖 110 只
 * 唯一标的，19:28 那轮的 15 只与 11:01 那轮 15/15 完全重合，就是这条路径。
 *
 * 落盘快照的 `fetchedAt` 能覆盖「抓到过」的基金，但覆盖不了「抓过但没成功」的那批，
 * 而后者恰恰是最该被排到后面、别每轮都重试的。所以这里单独记一张
 * `归一键 → 上次尝试时刻` 的小表：
 * - **成功 / 失败都记**，游标因此永远推进（一只持续失败的基金不会卡住整轮）；
 * - 跨进程保留，重启后按「最久没尝试」接着补，不从市值头部从头再来；
 * - 只用于排序，不参与 TTL、快照、净资产；「清空缓存」时整表清掉。
 *
 * ## 边界
 *
 * - 文件损坏 / 版本不符 → 当作空表（不删文件，下一次 `record` 会覆盖）；
 * - 上限 [MAX_ENTRIES] 条，超限淘汰**时刻最旧**的（换过基金也不会让文件无限长）；
 * - 读写在调用方的 IO 上下文里发生（[FundHoldingAPI] 的 `ensureDiskLoaded` 与回源段），
 *   本类自己不做线程切换；[warmUp] 用于在 IO 上下文预加载，加载完成后 [lastAttemptAt]
 *   只读内存、可由任意线程调用；若未 [warmUp] 就首次调用 [lastAttemptAt] / [record]，
 *   那次调用会同步读一次盘。
 */
internal class FundHoldingAttemptLedger(filesDir: File) {

    private val dir = File(filesDir, DIR_NAME)
    private val file = File(dir, FILE_NAME)

    private val lock = Any()

    /** 归一键 → 上次尝试时刻（epoch ms）。 */
    private val attempts = LinkedHashMap<String, Long>()

    private var loaded = false

    /**
     * 读回整表（IO 上下文里调用一次）。
     *
     * 预加载之后 [lastAttemptAt] 只碰内存；未预加载时 [lastAttemptAt] / [record] 的首次
     * 调用也会同步读盘（[ensureLoaded] 懒加载），所以生产路径在 IO 上下文先调本方法。
     */
    fun warmUp() {
        synchronized(lock) { ensureLoaded() }
    }

    /** 上次尝试时刻；0 = 从未尝试（或还没加载）。 */
    fun lastAttemptAt(key: String): Long = synchronized(lock) {
        ensureLoaded()
        attempts[key] ?: 0L
    }

    /** 记一次尝试（成功 / 失败都记），并立刻落盘——进程随时可能被杀。 */
    fun record(key: String, atMillis: Long) {
        if (key.isBlank()) return
        synchronized(lock) {
            ensureLoaded()
            attempts[key] = atMillis
            trim()
            persist()
        }
    }

    /** 删除整张表（「清空缓存」联动）。 */
    fun clear() {
        synchronized(lock) {
            attempts.clear()
            loaded = true
            try {
                file.delete()
            } catch (e: Exception) {
                AppLogger.w("持仓尝试记录清理失败: ${e.message}", TAG)
            }
        }
    }

    /** 当前记录条数（单测 / 诊断用）。 */
    fun count(): Int = synchronized(lock) {
        ensureLoaded()
        attempts.size
    }

    private fun ensureLoaded() {
        if (loaded) return
        loaded = true
        if (!file.isFile || file.length() > MAX_FILE_BYTES) return
        try {
            val root = JSONObject(file.readText())
            if (root.optInt("v", -1) != VERSION) return
            val body = root.optJSONObject("attempts") ?: return
            body.keys().forEach { rawKey ->
                val key = rawKey.trim()
                val at = body.optLong(rawKey, 0L)
                if (key.isNotEmpty() && at > 0L) attempts[key] = at
            }
        } catch (e: Exception) {
            // 坏文件不删：下一次 record 会整体覆盖；这里只降级为空表。
            AppLogger.w("持仓尝试记录读取失败，本轮按空表排序: ${e.message}", TAG)
            attempts.clear()
        }
    }

    private fun persist() {
        try {
            if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) {
                AppLogger.w("持仓尝试记录目录创建失败: ${dir.absolutePath}", TAG)
                return
            }
            val body = JSONObject()
            attempts.forEach { (key, at) -> body.put(key, at) }
            val root = JSONObject().put("v", VERSION).put("attempts", body)
            writeAtomically(file, root.toString())
        } catch (e: Exception) {
            AppLogger.w("持仓尝试记录写入失败: ${e.message}", TAG)
        }
    }

    /** 超上限时淘汰时刻最旧的（`LinkedHashMap` 保持写入序，不能直接删头部）。 */
    private fun trim() {
        if (attempts.size <= MAX_ENTRIES) return
        val overflow = attempts.size - MAX_ENTRIES
        val oldest = attempts.entries.sortedBy { it.value }.take(overflow).map { it.key }
        oldest.forEach { attempts.remove(it) }
    }

    private companion object {
        const val TAG = "FundHoldingAttempt"
        const val DIR_NAME = "lookthrough"
        const val FILE_NAME = "attempts.json"

        /** 格式版本：字段语义变了才 +1；不符时按空表处理，不影响持仓快照本身。 */
        const val VERSION = 1

        /** 上限：覆盖 109 只基金 + 32 个目标 ETF + 余量，超限淘汰最旧的。 */
        const val MAX_ENTRIES = 256

        /** 单文件上限：256 条约 10KB，1MB 只用来挡脏文件。 */
        const val MAX_FILE_BYTES = 1024L * 1024
    }
}
