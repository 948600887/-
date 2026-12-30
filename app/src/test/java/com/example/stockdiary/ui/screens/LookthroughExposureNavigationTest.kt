package com.example.stockdiary.ui.screens

import com.example.stockdiary.data.calculator.PortfolioLookthroughCalculator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 穿透页主列表的「搜索」与「快速滚动条」口径（2026-12-21）。
 *
 * 只钉两件用户可见的事：
 * 1. 搜索框能不能按代码 / 名称命中——`sh601988`、`NVDA`、`usNVDA` 三种写法都要命中同一个键，
 *    中文名称片段要能命中，清空要恢复全部，且**保持原有金额降序**；
 * 2. 滚动条拖动位置的换算——顶部 / 底部要真的落到第一项 / 最后一项，越界输入不能算出越界下标
 *    （`scrollToItem` 越界会抛），拇指高度不能比轨道还高。
 *
 * 不钉 Compose 布局本身（那要真机 / 截图），也不碰排序、代理合并、覆盖率与四项对账。
 */
class LookthroughExposureNavigationTest {

    private fun exposure(
        key: String,
        name: String,
        amount: Double = 1000.0,
        market: String = "A股"
    ): PortfolioLookthroughCalculator.UnderlyingExposure =
        PortfolioLookthroughCalculator.UnderlyingExposure(
            key = key,
            name = name,
            market = market,
            industry = "",
            totalExposureCny = amount,
            sources = emptyList(),
            directHoldingCny = 0.0,
            reportDate = ""
        )

    private val list = listOf(
        exposure("usNVDA", "英伟达", 9_000.0, "美股"),
        exposure("sh601988", "中国银行", 5_000.0),
        exposure("hk00700", "腾讯控股", 3_000.0),
        exposure("sh600036", "招商银行", 1_000.0)
    )

    // ---------- 一：搜索匹配 ----------

    @Test
    fun `空查询与纯空白查询原样返回全部且不做拷贝`() {
        assertSame(list, filterLookthroughExposures(list, ""))
        assertSame(list, filterLookthroughExposures(list, "   "))
        // 全角空格 U+3000 也要算空白（String.trim() 默认只去 ≤ U+0020）
        assertSame(list, filterLookthroughExposures(list, "\u3000"))
    }

    @Test
    fun `带市场前缀的代码与裸代码命中同一个键`() {
        assertEquals(listOf("sh601988"), keys("sh601988"))
        assertEquals(listOf("sh601988"), keys("601988"))
        assertEquals(listOf("sh601988"), keys("SH601988"))
    }

    @Test
    fun `美股 ticker 大小写与 us 前缀都能命中`() {
        assertEquals(listOf("usNVDA"), keys("NVDA"))
        assertEquals(listOf("usNVDA"), keys("nvda"))
        assertEquals(listOf("usNVDA"), keys("usNVDA"))
        assertEquals(listOf("usNVDA"), keys("usnvda"))
    }

    @Test
    fun `中文名称片段命中且不要求完整名称`() {
        assertEquals(listOf("sh600036"), keys("招商"))
        assertEquals(listOf("usNVDA"), keys("伟达"))
        // 名称与代码同时命中多行时按原顺序返回
        assertEquals(listOf("sh601988", "sh600036"), keys("银行"))
    }

    @Test
    fun `查询首尾空白被忽略`() {
        assertEquals(listOf("sh601988"), keys("  601988 "))
    }

    @Test
    fun `筛不到时返回空列表`() {
        assertTrue(filterLookthroughExposures(list, "sz000001").isEmpty())
    }

    @Test
    fun `只匹配代码与名称 不匹配市场与行业`() {
        val tencent = list.first { it.key == "hk00700" }
        assertFalse(matchesLookthroughQuery(tencent, "港股"))
        assertFalse(matchesLookthroughQuery(tencent, "互联网"))
        assertTrue(matchesLookthroughQuery(tencent, "腾讯"))
    }

    @Test
    fun `过滤保持原有金额降序`() {
        // 入参本身就是按金额降序混排的（代理 + 实盘），过滤后不得重排
        val filtered = filterLookthroughExposures(list, "0")
        assertEquals(
            listOf("sh601988", "hk00700", "sh600036"),
            filtered.map { it.key }
        )
        assertEquals(
            filtered.map { it.totalExposureCny }.sortedDescending(),
            filtered.map { it.totalExposureCny }
        )
    }

    // ---------- 二：快速滚动条换算 ----------

    @Test
    fun `拖动比例换算成下标 两端与中点`() {
        assertEquals(0, fastScrollIndexAt(0f, 501))
        assertEquals(500, fastScrollIndexAt(1f, 501))
        assertEquals(250, fastScrollIndexAt(0.5f, 501))
        assertEquals(0, fastScrollIndexAt(0.2f, 3))
        assertEquals(1, fastScrollIndexAt(0.5f, 3))
        assertEquals(2, fastScrollIndexAt(0.8f, 3))
    }

    @Test
    fun `越界比例与空列表不会给出越界下标`() {
        assertEquals(0, fastScrollIndexAt(-0.5f, 10))
        assertEquals(9, fastScrollIndexAt(2f, 10))
        assertEquals(0, fastScrollIndexAt(0.9f, 0))
        assertEquals(0, fastScrollIndexAt(0.9f, 1))
    }

    @Test
    fun `手指纵坐标换算成比例 两端对齐拇指中心`() {
        // 拇指 100px、轨道 1000px：手指在拇指中心处 = 顶部 / 底部
        assertEquals(0f, fastScrollFractionAt(50f, 1000f, 100f), 0.0001f)
        assertEquals(1f, fastScrollFractionAt(950f, 1000f, 100f), 0.0001f)
        assertEquals(0.5f, fastScrollFractionAt(500f, 1000f, 100f), 0.0001f)
    }

    @Test
    fun `手指超出轨道或轨道不可滑动时夹在 0 到 1`() {
        assertEquals(0f, fastScrollFractionAt(-80f, 1000f, 100f), 0.0001f)
        assertEquals(1f, fastScrollFractionAt(4000f, 1000f, 100f), 0.0001f)
        // 拇指占满轨道（内容不足一屏）时没有可滑动区间
        assertEquals(0f, fastScrollFractionAt(400f, 600f, 600f), 0.0001f)
        assertEquals(0f, fastScrollFractionAt(400f, 0f, 0f), 0.0001f)
    }

    @Test
    fun `拇指高度按可见比例并夹在最小高度与轨道之间`() {
        // 可见 10 / 共 500 → 2%，但不得细于最小高度 36
        assertEquals(36f, fastScrollThumbHeight(1000f, 10, 500, 36f), 0.0001f)
        // 可见 250 / 共 500 → 一半
        assertEquals(500f, fastScrollThumbHeight(1000f, 250, 500, 36f), 0.0001f)
        // 内容不足一屏 → 占满轨道，不能溢出
        assertEquals(1000f, fastScrollThumbHeight(1000f, 12, 12, 36f), 0.0001f)
        // 轨道高度还没量到 / 项数为 0 时兜底
        assertEquals(0f, fastScrollThumbHeight(0f, 10, 500, 36f), 0.0001f)
        assertEquals(1000f, fastScrollThumbHeight(1000f, 0, 0, 36f), 0.0001f)
    }

    @Test
    fun `滚动条几何按曝光区间算_前置与尾部卡片不参与`() {
        // 曝光从下标 1 开始、共 100 只；可见区里还有下标 0 的前置覆盖率卡。
        val atTop = fastScrollExposureGeometry(
            visibleItems = listOf(
                FastScrollItem(index = 0, offset = 0, size = 200),
                FastScrollItem(index = 1, offset = 200, size = 80)
            ),
            firstExposureIndex = 1,
            exposureCount = 100,
            viewportStartOffset = 0
        )
        assertEquals("顶部：首个曝光还没滑出视口 → 0", 0f, atTop.fraction, 0.0001f)
        assertEquals("可见曝光数只数曝光区间（不计前置卡）", 1, atTop.visibleExposureCount)

        // 滚到第 50 个曝光项滑出一半：下标 51（曝光序号 50）+ 0.5，共 100 项。
        val mid = fastScrollExposureGeometry(
            visibleItems = listOf(
                FastScrollItem(index = 51, offset = -50, size = 100),
                FastScrollItem(index = 52, offset = 50, size = 100),
                FastScrollItem(index = 53, offset = 150, size = 100),
                FastScrollItem(index = 54, offset = 250, size = 100)
            ),
            firstExposureIndex = 1,
            exposureCount = 100,
            viewportStartOffset = 0
        )
        assertEquals(50.5f / 99f, mid.fraction, 0.0001f)
        assertEquals(4, mid.visibleExposureCount)

        // 尾部卡片区域：可见项全在最后一个曝光之后 → 1。
        val footer = fastScrollExposureGeometry(
            visibleItems = listOf(
                FastScrollItem(index = 102, offset = 0, size = 200),
                FastScrollItem(index = 103, offset = 200, size = 200)
            ),
            firstExposureIndex = 1,
            exposureCount = 100,
            viewportStartOffset = 0
        )
        assertEquals(1f, footer.fraction, 0.0001f)
        assertEquals(1, footer.visibleExposureCount)
    }

    @Test
    fun `按下瞬间拇指位置与显示几何一致_不跳动`() {
        val geometry = fastScrollExposureGeometry(
            visibleItems = listOf(
                FastScrollItem(index = 51, offset = -50, size = 100),
                FastScrollItem(index = 52, offset = 50, size = 100),
                FastScrollItem(index = 53, offset = 150, size = 100)
            ),
            firstExposureIndex = 1,
            exposureCount = 100,
            viewportStartOffset = 0
        )
        val track = 1000f
        val minThumb = 36f
        val thumb = fastScrollThumbHeight(
            trackHeight = track,
            visibleCount = geometry.visibleExposureCount,
            totalCount = 100,
            minThumb = minThumb
        )
        val thumbTop = (track - thumb) * geometry.fraction
        val pressFraction = fastScrollFractionAt(thumbTop + thumb / 2f, track, thumb)
        val index = fastScrollIndexAt(pressFraction, 100)
        val dragFraction = index / 99f
        // 按下映射到最近一项，与当前显示位置的偏差不超过半项。
        assertEquals(geometry.fraction, dragFraction, 0.5f / 99f + 0.0001f)
    }

    private fun keys(query: String): List<String> =
        filterLookthroughExposures(list, query).map { it.key }
}
