package com.example.stockdiary.ui.screens

import com.example.stockdiary.data.calculator.PortfolioLookthroughCalculator
import kotlin.math.roundToInt

/**
 * 穿透页主列表的两个导航能力（搜索 + 右侧快速滚动条）里**只跟几何与字符串有关**的部分。
 *
 * 抽成纯函数是为了能被 JVM 单测钉住：搜索框的匹配口径、拇指高度、拖动落点换算
 * 全都不依赖 Compose，换布局 / 换手势实现时这些口径不该跟着漂。
 *
 * 两者都**不碰数据**：入参是已经算好的敞口列表，返回值只是「显示哪几行 / 跳到第几行」，
 * 排序口径、代理与实盘的合并规则、覆盖率与四项对账一律不参与。
 */

/**
 * 单行是否命中搜索词（[trimmedQuery] 已由调用方 trim 过一次）。
 *
 * 只匹配两个字段，且都是**子串 + 大小写不敏感**：
 * - 归一键 [PortfolioLookthroughCalculator.UnderlyingExposure.key]（`sh601988` / `usNVDA` /
 *   `hk00700`）——`601988`、`NVDA`、`usNVDA` 三种写法都能命中，因为它们是同一个键的子串；
 * - 名称 [PortfolioLookthroughCalculator.UnderlyingExposure.name]（中文名称片段，如「招商」）。
 *
 * 空查询返回 true（等价于「清空即恢复全部」）。刻意不匹配市场、行业、来源基金名：
 * 这页要解决的是「往下翻太久」，输入市场 / 行业去筛不是用户表达过的需求。
 */
internal fun matchesLookthroughQuery(
    exposure: PortfolioLookthroughCalculator.UnderlyingExposure,
    trimmedQuery: String
): Boolean {
    if (trimmedQuery.isEmpty()) return true
    return exposure.key.contains(trimmedQuery, ignoreCase = true) ||
        exposure.name.contains(trimmedQuery, ignoreCase = true)
}

/**
 * 按搜索词过滤主列表，**保持原有顺序**（即按金额降序），不做二次排序 / 分组。
 *
 * `trim { it.isWhitespace() }` 既去首尾空格，也覆盖全角空格 U+3000 等 Unicode 空白
 * （默认 `trim()` 只去 ≤ U+0020）；查询为空白时原样返回入参，连拷贝都不做。
 */
internal fun filterLookthroughExposures(
    exposures: List<PortfolioLookthroughCalculator.UnderlyingExposure>,
    rawQuery: String
): List<PortfolioLookthroughCalculator.UnderlyingExposure> {
    val query = rawQuery.trim { it.isWhitespace() }
    if (query.isEmpty()) return exposures
    return exposures.filter { matchesLookthroughQuery(it, query) }
}

/**
 * 拖动落点 → 列表下标。
 *
 * [fraction] 是「手指在可滑动区间里的位置」（0 = 顶部，1 = 底部），
 * 四舍五入到最近的一项；只有一项或空列表时恒为 0，越界值先夹到 0..1，
 * 保证调用方不会拿到越界下标（`scrollToItem` 越界会抛异常）。
 */
internal fun fastScrollIndexAt(fraction: Float, itemCount: Int): Int {
    if (itemCount <= 1) return 0
    val clamped = fraction.coerceIn(0f, 1f)
    return (clamped * (itemCount - 1)).roundToInt().coerceIn(0, itemCount - 1)
}

/**
 * 手指纵坐标 → 可滑动区间内的比例。
 *
 * 拇指中心对齐手指（`y - thumbHeight / 2`），可滑动区间是「轨道高度 − 拇指高度」——
 * 直接用轨道高度会让拇指顶部永远够不到最后一项。拇指占满轨道（内容不足一屏）时恒为 0。
 */
internal fun fastScrollFractionAt(y: Float, trackHeight: Float, thumbHeight: Float): Float {
    if (trackHeight <= 0f) return 0f
    val usable = trackHeight - thumbHeight
    if (usable <= 0f) return 0f
    return ((y - thumbHeight / 2f) / usable).coerceIn(0f, 1f)
}

/**
 * 拇指像素高度：按「可见项数 / 总项数」等比，夹在 [minThumb]..轨道高度之间。
 *
 * 夹下限是为了还能用手指按住（内容很长时按比例会细到几像素）；
 * 夹上限是内容不足一屏时不让拇指溢出轨道。
 */
internal fun fastScrollThumbHeight(
    trackHeight: Float,
    visibleCount: Int,
    totalCount: Int,
    minThumb: Float
): Float {
    if (trackHeight <= 0f) return 0f
    val ratio = if (totalCount <= 0) 1f else (visibleCount.toFloat() / totalCount).coerceIn(0f, 1f)
    val floor = minThumb.coerceAtMost(trackHeight)
    return (trackHeight * ratio).coerceIn(floor, trackHeight)
}
