package com.example.stockdiary

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 冷启动「先补刷、再判快照」这条链的**结构**守护。
 *
 * ## 为什么需要读源码断言
 *
 * 这不是业务逻辑，是**启动编排**，没有返回值可以测：
 * - 把 `fillMissingSnapshots()` 挪回 `repairJob` → 全部 115 例单测 0 红（QA 实测过）；
 * - 把 `refreshPricesIfStale()` 整个删掉 → 37 例 0 红。
 *
 * 两个真正的后果都是「线上静默错值」：
 * ① 顺序反了（先按隔夜净值落点、再补刷）→ `closeSnapshotExistsToday` 变 true，
 *    补刷新拿到的当日净值再也覆盖不了当天那个点，永久固化旧值（用户实测差 ¥382 那类错）；
 * ② 补刷没了 → 21:30 被系统压掉的机型，晚上打开 App 永远只有昨天的净值。
 *
 * ## 为什么必须按块切分，而不是比全局下标
 *
 * 「把 fillMissingSnapshots 移回 repairJob、但排在 repairJob 末尾」这种变异，
 * 全局下标依然满足「refresh 在前、fill 在后」，只有**按 launch 块**判定才抓得住。
 * 所以这里先抹掉注释与字符串字面量（保留长度与下标），再做 `{` `}` 配对切块。
 */
class ColdStartRefreshOrderTest {

    private val source: String by lazy {
        File("src/main/java/com/example/stockdiary/StockDiaryApplication.kt").readText()
    }

    /** 抹掉注释与字符串字面量（换成空格，**长度与下标不变**，字符串模板里的 `{}` 不会干扰配对） */
    private fun sanitize(text: String): String {
        val out = StringBuilder(text.length)
        var i = 0
        while (i < text.length) {
            val c = text[i]
            when {
                // 行注释
                c == '/' && i + 1 < text.length && text[i + 1] == '/' -> {
                    while (i < text.length && text[i] != '\n') {
                        out.append(' '); i++
                    }
                }
                // 块注释
                c == '/' && i + 1 < text.length && text[i + 1] == '*' -> {
                    while (i < text.length &&
                        !(text[i] == '*' && i + 1 < text.length && text[i + 1] == '/')
                    ) {
                        out.append(if (text[i] == '\n') '\n' else ' '); i++
                    }
                    repeat(2) { if (i < text.length) { out.append(' '); i++ } }
                }
                // 三引号原始字符串
                c == '"' && text.startsWith("\"\"\"", i) -> {
                    out.append("   "); i += 3
                    while (i < text.length && !text.startsWith("\"\"\"", i)) {
                        out.append(if (text[i] == '\n') '\n' else ' '); i++
                    }
                    repeat(3) { if (i < text.length) { out.append(' '); i++ } }
                }
                // 普通字符串 / 字符字面量（含转义）
                c == '"' || c == '\'' -> {
                    val quote = c
                    out.append(' '); i++
                    while (i < text.length && text[i] != quote) {
                        if (text[i] == '\\' && i + 1 < text.length) {
                            out.append(' '); i++
                        }
                        out.append(if (text[i] == '\n') '\n' else ' '); i++
                    }
                    if (i < text.length) { out.append(' '); i++ }
                }
                else -> {
                    out.append(c); i++
                }
            }
        }
        return out.toString()
    }

    private val code: String by lazy { sanitize(source) }

    /**
     * 所有 `applicationScope.launch { … }` 块的区间（按出现顺序）。
     *
     * 必须先切块再判断「谁在谁里面」：`repairOtcSymbolForms()` 这类裸语句后面紧跟的
     * 花括号不属于它自己，只有「看它落在哪个 launch 块内」才是稳定的判据。
     */
    private val launchBlocks: List<IntRange> by lazy {
        val blocks = mutableListOf<IntRange>()
        var from = 0
        val marker = "applicationScope.launch"
        while (true) {
            val at = code.indexOf(marker, from)
            if (at < 0) break
            val open = code.indexOf('{', at)
            if (open < 0) break
            var depth = 0
            var i = open
            var end = -1
            while (i < code.length) {
                when (code[i]) {
                    '{' -> depth++
                    '}' -> {
                        depth--
                        if (depth == 0) {
                            end = i
                            break
                        }
                    }
                }
                i++
            }
            if (end < 0) break
            blocks.add(open..end)
            from = end + 1
        }
        blocks
    }

    private fun blockContaining(index: Int): IntRange? =
        if (index < 0) null else launchBlocks.firstOrNull { index in it }

    /** 全文件里某个调用的位置（抹注释/字符串后，避免命中 KDoc 里的同名文字） */
    private fun indexOfCall(name: String): Int = code.indexOf("$name()")

    private val refreshIdx: Int by lazy { indexOfCall("refreshPricesIfStale") }
    private val fillIdx: Int by lazy { indexOfCall("fillMissingSnapshots") }
    private val otcIdx: Int by lazy { indexOfCall("repairOtcSymbolForms") }

    private val coldStartBlock: IntRange? by lazy { blockContaining(refreshIdx) }
    private val fillBlock: IntRange? by lazy { blockContaining(fillIdx) }
    private val repairBlock: IntRange? by lazy { blockContaining(otcIdx) }

    // ---------- ① 顺序 ----------

    @Test
    fun `补刷在前_补快照在后`() {
        val refresh = refreshIdx
        val fill = fillIdx
        assertTrue("源码里找不到 refreshPricesIfStale() 调用——冷启动兜底被删了？", refresh >= 0)
        assertTrue("源码里找不到 fillMissingSnapshots() 调用", fill >= 0)
        assertTrue(
            "补刷必须排在补快照之前（先后端价格，快照落点才拿得到当日净值）",
            refresh < fill
        )
    }

    // ---------- ② 必须在同一个 launch 块内，且 repairJob 里不能有 ----------

    @Test
    fun `两步在同一个launch块内_且都不在repairJob里`() {
        val cold = coldStartBlock
        val fill = fillBlock
        val repair = repairBlock
        assertTrue("找不到包含 refreshPricesIfStale() 的 launch 块", cold != null)
        assertTrue("找不到包含 fillMissingSnapshots() 的块", fill != null)
        assertTrue("找不到 repairJob 块（repairOtcSymbolForms 所在）", repair != null)

        assertEquals(
            "补刷与补快照必须在**同一个** launch 块内（否则顺序无人保证）",
            cold, fill
        )
        assertFalse(
            "repairJob 块内不允许出现 fillMissingSnapshots()——" +
                "移回那里会重新引入「先落点、后补刷」的竞态",
            repair!!.contains(fill!!.first)
        )
    }

    // ---------- ③ 只允许一处调用 ----------

    @Test
    fun `fillMissingSnapshots只允许一处调用`() {
        val occurrences = Regex("""fillMissingSnapshots\(\)""").findAll(code).count()
        // 1 处声明（private suspend fun fillMissingSnapshots()）+ 1 处调用
        assertEquals(
            "fillMissingSnapshots() 应恰好 1 处调用（+1 处声明），实际出现 $occurrences 次；" +
                "「保险起见两处都调」会重新引入旧价落点后无法覆盖的竞态",
            2,
            occurrences
        )
        assertTrue(
            "声明不见了说明整个函数被删/改名",
            code.contains("private suspend fun fillMissingSnapshots()")
        )
    }

    // ---------- ④ 取消安全：finally + NonCancellable ----------

    /**
     * 退后台会取消这整条 launch（`AssetSyncManager` 把手动同步的调用方 Job 登记进
     * `manualSyncJobs`，`MainActivity.onStop` 一并取消）。没有 `finally` + `NonCancellable`，
     * 第 150 行重抛取消后第 151 行永不执行，当天补快照整段跳过——受影响最重的正是
     * 「开一下就走」的用户。这条断言是该修复唯一的结构守护。
     */
    @Test
    fun `补快照包在finally加NonCancellable里_退后台也能跑完`() {
        val cold = coldStartBlock
        assertTrue("找不到冷启动补刷链的 launch 块", cold != null)
        val body = code.substring(cold!!.first, cold.last + 1)

        assertTrue("补刷必须包在 try 里，否则取消时没有 finally 可走", body.contains("try"))
        assertTrue(
            "补快照必须放在 finally 里（取消也要执行）",
            body.contains("finally")
        )
        assertTrue(
            "finally 里必须用 withContext(NonCancellable) 包住补快照，" +
                "否则 Job 已取消时会立刻再抛 CancellationException",
            body.contains("withContext(NonCancellable)")
        )
        // 顺序：finally 出现在 fillMissingSnapshots 之前，说明它确实包住了那一步
        val finallyAt = body.indexOf("finally")
        val fillAt = body.indexOf("fillMissingSnapshots()")
        assertTrue("finally 必须在 fillMissingSnapshots() 之前", finallyAt in 0 until fillAt)
    }
}
