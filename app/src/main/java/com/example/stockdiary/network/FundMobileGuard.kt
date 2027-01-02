package com.example.stockdiary.network

import com.example.stockdiary.utils.AppLogger

/**
 * 东财移动端（`fundmobapi`）**出口 IP 配额限流**的进程内防护（2027-01-01 真机诊断）。
 *
 * ## 背景：限流后返回的是「别人的数据」而不是错误
 *
 * 实测同一出口 IP 在 60 秒内请求 30 个不同 FCODE：前 16 个正常，从第 17 个起
 * `FundMNBasicInformation` 一律返回 161226（国投瑞银白银期货）的数据（HTTP 200、
 * `ErrCode=0`、FSRQ 还是旧的 12-29）；`FundMNInverstPosition` 则对任何 FCODE 都回
 * **同一份固定 10 只股票**（中国动力 9.88%、潍柴动力 9.75%、东方电气 9.51%…），
 * 且 payload 里没有基金代码，无法自证身份。
 *
 * 净值、画像、档案接口的响应带 `FCODE`，能直接判身份；移动端持仓没有身份字段，
 * 只能靠两个信号在进程内拦：
 *
 * 1. **串号静默窗**：任一同域接口（净值 / 画像 / 档案存在性）已发现「返回其他基金」，
 *    说明该出口 IP 正处于限流串号窗口。窗口内**直接丢弃**全部移动端持仓回落响应
 *    （连第一只也不采信，避免「固定包」里第一份被写成合法快照）。
 * 2. **跨基金同指纹判伪**：同一份持仓指纹（报告期 + 股票代码与占比 + 债券/FOF 计数 +
 *    目标 ETF）在 [DUPLICATE_WINDOW_MS] 内先后出现在两只不同基金上。限流固定包必然如此；
 *    A/C 份额等共享同一组合的基金也会如此，所以命中后由调用方再用带 `FCODE` 的轻量
 *    档案接口自证一次身份，一致才放行（见 `FundHoldingAPI.fetchFromMobile`）。
 *
 * 两个状态都是**进程内**的：重启即清零，不跨进程固化——限流恢复后应自动可用。
 * 测试可驱动 `now` 参数或调用 [resetForTesting]。
 */
internal object FundMobileGuard {

    private const val TAG = "FundMobileGuard"

    /** 串号静默窗：从最近一次身份不符起算，窗口内不采信任何移动端持仓回落响应。 */
    const val QUARANTINE_MS = 15 * 60 * 1000L

    /** 跨基金同指纹判伪的时间窗。 */
    const val DUPLICATE_WINDOW_MS = 30 * 60 * 1000L

    private const val MAX_ENTRIES = 64

    private data class Entry(val fcode: String, val observedAt: Long)

    @Volatile
    private var mismatchAt: Long = Long.MIN_VALUE

    private val lock = Any()
    private val recent = LinkedHashMap<String, Entry>()

    /**
     * 记录一次「响应属于其他基金」（净值 / 画像 / 档案存在性任一基金码接口）。
     *
     * 原子语义：`isQuarantined` 判断与窗口写入在同一个锁临界区内完成——并发首撞时
     * 恰好只有一个线程开新窗（返回 true），不会各自刷新把窗口起点向后滑。
     *
     * **窗内不后滑**：已处于静默窗内时**不刷新** [mismatchAt]（窗口仍以首次开窗时刻
     * 起算，不延长、不重置），也**不再打 WARN**——只有窗口状态由关转开的那一次才记。
     *
     * 返回 true 表示本次新进入静默窗（只在窗口状态由关转开时打一行 WARN，避免刷屏）。
     */
    fun markIdentityMismatch(
        source: String,
        requestedCode: String,
        observedCode: String?,
        now: Long = System.currentTimeMillis()
    ): Boolean {
        synchronized(lock) {
            val wasQuarantined = isQuarantined(now)
            if (!wasQuarantined) {
                // 只有开新窗才写时间戳：窗内重复上报不后滑（窗口不向后延长），
                // 且只在由关转开时打一次 WARN。
                mismatchAt = now
                AppLogger.w(
                    "东财移动端限流串号（$source requested=$requestedCode " +
                        "observed=${observedCode ?: "-"}），进入 ${QUARANTINE_MS / 1000}s " +
                        "移动端持仓静默窗：窗口内的移动端回落响应一律丢弃",
                    TAG
                )
            }
            return !wasQuarantined
        }
    }

    /** 当前是否处于串号静默窗。 */
    fun isQuarantined(now: Long = System.currentTimeMillis()): Boolean {
        val at = mismatchAt
        if (at == Long.MIN_VALUE) return false
        return now - at in 0 until QUARANTINE_MS
    }

    /** 静默窗剩余毫秒数（不在窗口内返回 0）。 */
    fun quarantineRemainingMs(now: Long = System.currentTimeMillis()): Long {
        val at = mismatchAt
        if (at == Long.MIN_VALUE) return 0L
        return (at + QUARANTINE_MS - now).coerceAtLeast(0L)
    }

    /**
     * 记下本次移动端持仓响应的指纹；若同一指纹在窗口内已经属于**另一个**基金代码，
     * 返回那次的基金码（调用方据此自证身份）。同一基金重复抓取不算重复。
     */
    fun recordAndFindDuplicate(
        fcode: String,
        snapshot: FundHoldingParser.Snapshot,
        now: Long = System.currentTimeMillis()
    ): String? {
        // 空 / 无明细响应不参与：合法「尚未披露」对多只基金同形，不能当固定包。
        if (!snapshot.hasHoldings) return null
        val fp = fingerprint(snapshot)
        synchronized(lock) {
            prune(now)
            val prev = recent[fp]
            recent[fp] = Entry(fcode, now)
            if (prev != null && prev.fcode != fcode &&
                now - prev.observedAt in 0..DUPLICATE_WINDOW_MS
            ) {
                return prev.fcode
            }
        }
        return null
    }

    /** 持仓指纹：只取能区分组合的字段，不含请求基金码（不能自证身份）。 */
    internal fun fingerprint(snapshot: FundHoldingParser.Snapshot): String = buildString {
        append(snapshot.reportDate).append('|')
        append(snapshot.bondCount).append('|').append(snapshot.fofCount).append('|')
        append(snapshot.bondRatioPercent).append('|').append(snapshot.fofRatioPercent).append('|')
        append(snapshot.etfCode).append('|')
        snapshot.stocks
            .sortedWith(compareBy({ it.code }, { it.ratioPercent }))
            .forEach { append(it.code).append(':').append(it.ratioPercent).append(',') }
    }

    internal fun resetForTesting() {
        // mismatchAt 的读写都已纳入 lock 临界区，复位也走同一把锁，保持内存可见性一致
        synchronized(lock) { mismatchAt = Long.MIN_VALUE }
        synchronized(lock) { recent.clear() }
    }

    private fun prune(now: Long) {
        val iterator = recent.entries.iterator()
        while (iterator.hasNext()) {
            val at = iterator.next().value.observedAt
            if (now < at || now - at > DUPLICATE_WINDOW_MS) iterator.remove()
        }
        while (recent.size > MAX_ENTRIES) {
            val oldest = recent.entries.iterator()
            if (!oldest.hasNext()) break
            oldest.next()
            oldest.remove()
        }
    }
}
