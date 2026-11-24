package com.example.stockdiary.ui.screens.settings.components

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [filterLogLines] 的过滤语义回归。
 *
 * 这段逻辑从「组合期的 `remember { text.split('\n').filter { ... } }`」搬进了
 * `Dispatchers.IO`（详见 [LogViewerDialog] 里的 `LaunchedEffect`）。搬家本身没法在 JVM 单测里
 * 断言线程，所以这里钉住的是**搬完之后语义没变**：级别 / 关键词 / 轮次三级过滤的
 * 顺序、短路条件、大小写与 trim 口径、无匹配时为空列表。
 *
 * 主线程耗时那条不靠测试守，靠 `filterLogLines` 是纯函数 + 唯一调用点在
 * `withContext(Dispatchers.IO)` 里（grep 一句就能确认）。
 */
class LogViewerFilterTest {

    /** 一段混合日志：环境头 / 无级别前缀的轮次行 / 各档 level 的行 */
    private val text = """
        === 环境信息 ===
        版本 1.0.0
        [2024-01-01 10:00:00][INFO/Sync] 开始同步 [轮次#1]
        [2024-01-01 10:00:01][WARN/Sync] 部分失败 [轮次#1]
        [2024-01-01 10:00:02][ERROR/Sync] 全部失败 [轮次#1]
        [2024-01-01 11:00:00][INFO/Sync] 开始同步 [轮次#2]
        [2024-01-01 11:00:01][ERROR/Price] 行情失败 [轮次#2]
        ---------- 崩溃 ----------
    """.trimIndent()

    private val all = LogLevelFilter.ALL

    private fun filter(
        levelFilter: LogLevelFilter = all,
        keyword: String = "",
        roundId: Int? = null,
        source: String = text
    ): List<String> = filterLogLines(source, levelFilter, keyword, roundId)

    @Test
    fun `默认全部可见_顺序与原文一致`() {
        val lines = filter()
        // split('\n') 不丢行、不排序、不改内容
        assertEquals(text.split('\n'), lines)
    }

    @Test
    fun `级别过滤只砍低于阈值的行_无级别前缀的行始终保留`() {
        val warnAndUp = filter(levelFilter = LogLevelFilter.WARN)
        // INFO 行被砍，但是「=== 环境信息 ===」「版本」「崩溃段」这些没有 [LEVEL/TAG] 前缀的行必须留着
        assertEquals(
            listOf(
                "=== 环境信息 ===",
                "版本 1.0.0",
                "[2024-01-01 10:00:01][WARN/Sync] 部分失败 [轮次#1]",
                "[2024-01-01 10:00:02][ERROR/Sync] 全部失败 [轮次#1]",
                "[2024-01-01 11:00:01][ERROR/Price] 行情失败 [轮次#2]",
                "---------- 崩溃 ----------"
            ),
            warnAndUp
        )

        val onlyError = filter(levelFilter = LogLevelFilter.ERROR)
        assertEquals(2, onlyError.count { it.contains("[ERROR/") })
        assertEquals(0, onlyError.count { it.contains("[INFO/") })
        assertEquals(0, onlyError.count { it.contains("[WARN/") })
        assertTrue("环境头不能被级别过滤误删", onlyError.contains("=== 环境信息 ==="))
    }

    @Test
    fun `关键词忽略大小写且空格已trim由调用方处理_空串表示不过滤`() {
        // 关键词由调用方 trim 后传入（snapshotFlow { keyword.trim() }），空串 = 不过滤
        assertEquals(filter().size, filter(keyword = "").size)
        // 大写关键词也要命中日志里的小写 tag
        assertEquals(1, filter(keyword = "price").size)
        assertEquals(1, filter(keyword = "PRICE").size)
        // 命中「轮次#1」的三行
        assertEquals(3, filter(keyword = "[轮次#1]").size)
        // 无匹配 → 空列表（界面显示空 LazyColumn，与改造前一致）
    }

    @Test
    fun `无匹配时返回空列表`() {
        assertEquals(emptyList<String>(), filter(keyword = "绝不存在的关键词"))
    }

    @Test
    fun `轮次过滤只留该轮的行_null表示全部轮次`() {
        val round1 = filter(roundId = 1)
        assertEquals(3, round1.size)
        assertTrue(round1.all { it.contains("[轮次#1]") })

        val round2 = filter(roundId = 2)
        assertEquals(2, round2.size)
        assertTrue(round2.all { it.contains("[轮次#2]") })

        // null = 全部轮次，一视同仁（不是「只剩没轮次的行」）
        assertEquals(filter().size, filter(roundId = null).size)
    }

    @Test
    fun `三级条件同时生效_先级别再关键词再轮次`() {
        // 级别 WARN+ 且关键词 sync 且轮次 1 → 只有那条 WARN（ERROR 那行的 tag 是 Sync，
        // 也会命中 sync，所以预期两条：WARN/Sync 与 ERROR/Sync）
        val lines = filter(levelFilter = LogLevelFilter.WARN, keyword = "sync", roundId = 1)
        assertEquals(
            listOf(
                "[2024-01-01 10:00:01][WARN/Sync] 部分失败 [轮次#1]",
                "[2024-01-01 10:00:02][ERROR/Sync] 全部失败 [轮次#1]"
            ),
            lines
        )
        // 轮次 2 的 ERROR/Price 被轮次条件排除
        assertTrue(lines.none { it.contains("[轮次#2]") })
    }

    @Test
    fun `空正文只得到一行空行_与改造前的 split 行为一致`() {
        // `"".split('\n')` 在 Kotlin 里是 `[""]`（一行空串），从前的
        // `text.orEmpty().split('\n').filter { ... }` 也是这个结果 —— 等于渲染一行空行。
        // 这里刻意不改语义（改了就与「过滤条件没变」的承诺不符），只把行为钉住。
        // 真正「没有正文」的情况（text == null，还在读文件）由调用方直接置空列表，不走本函数。
        assertEquals(listOf(""), filter(source = ""))
    }
}
