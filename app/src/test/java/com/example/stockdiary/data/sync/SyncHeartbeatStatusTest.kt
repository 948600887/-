package com.example.stockdiary.data.sync

import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 同步心跳 status 文案（P2-11）。
 *
 * ## 为什么值得单测
 *
 * 原来的拼接写法是：
 * ```
 * "已完成 c/t" + "，进行中 n 个" + if (doing.isNotEmpty()) "（$doing）" else "" + "，${heapSummary()}"
 * ```
 * Kotlin 里 `if … else …` 的优先级让 **else 分支吞掉了后面的 `+ 堆摘要`**——`doing` 非空时
 * （也就是几乎每一轮真实刷新）堆摘要整段消失，`e5ed9ef3` 新加的 LMK 观测基本失效；而
 * `doing` 为空时输出又正常，随手一测看不出来。这里把两个分支都钉死：**都必须带堆摘要**。
 */
class SyncHeartbeatStatusTest {

    private val heap = "堆 40MB/96MB（42%）"

    @Test
    fun `doing非空时也要带堆摘要`() {
        val text = buildSyncHeartbeatStatus(
            completed = 12,
            total = 240,
            inFlightCount = 3,
            doing = "贵州茅台、招商银行、110022",
            heapSummary = heap
        )

        assertTrue("在途摘要要在：$text", text.contains("（贵州茅台、招商银行、110022）"))
        assertTrue("doing 非空时堆摘要不得被 else 分支吞掉：$text", text.contains(heap))
        assertTrue("已完成/总数不能变：$text", text.contains("已完成 12/240"))
        assertTrue("在途数不能变：$text", text.contains("，进行中 3 个"))
    }

    @Test
    fun `doing为空时也要带堆摘要且没有空括号`() {
        val text = buildSyncHeartbeatStatus(
            completed = 0,
            total = 0,
            inFlightCount = 0,
            doing = "",
            heapSummary = heap
        )

        assertTrue("doing 为空时堆摘要要在：$text", text.contains(heap))
        assertTrue("不许出现空的「（）」：$text", !text.contains("（）"))
        assertTrue(text.contains("已完成 0/0"))
        assertTrue(text.contains("，进行中 0 个"))
    }

    @Test
    fun `文案与改造前逐字一致_只有堆摘要那一段被修好`() {
        // 旧写法在 doing 为空时输出是对的：把它当作格式基准，确认修完仍然是同一串
        val text = buildSyncHeartbeatStatus(
            completed = 5,
            total = 9,
            inFlightCount = 2,
            doing = "",
            heapSummary = heap
        )
        assertTrue(
            "格式应保持「已完成 c/t，进行中 n 个，堆摘要」：$text",
            text == "已完成 5/9，进行中 2 个，$heap"
        )
    }
}
