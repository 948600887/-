package com.example.stockdiary.data.calculator

import com.example.stockdiary.utils.NameMatchText
import java.util.Locale

/**
 * QDII-FOF 境内底层基金的**首批人工核验映射**（名称 → 6 位基金代码）。
 *
 * ## 为什么不能自动猜
 *
 * 季报「前十名基金投资明细」只有基金名称、没有代码；东财的基金搜索接口（`fundsuggest`）
 * 与全量基金列表（`fundcode_search.js`）里场内 ETF 的简称与季报全称不同
 * （例：季报「华夏国证半导体芯片ETF」在东财简称「芯片ETF华夏」），按名称模糊匹配
 * 很容易把不同主题 / 不同公司的 ETF 配错——穿透金额会直接错到别的股票上。
 * 因此这里只收录**逐只人工核验过**的映射（代码取东财 `FundMNBasicInformation` 核对），
 * 未命中的底层基金只在基金层展示，绝不硬猜。
 *
 * 首批核验（2026-12-31，来自 501225 2026 年三季报）：
 * - 华夏国证半导体芯片ETF → 159995（东财简称「芯片ETF华夏」）
 * - 景顺长城中证芯片产业ETF → 159560（东财简称「芯片ETF景顺」）
 * - 国泰CES半导体芯片行业ETF → 512760（东财简称「芯片ETF国泰」）
 */
object QdiiUnderlyingFundResolver {

    private val VERIFIED_DOMESTIC_ETF_CODES: Map<String, String> = mapOf(
        "华夏国证半导体芯片ETF" to "159995",
        "景顺长城中证芯片产业ETF" to "159560",
        "国泰CES半导体芯片行业ETF" to "512760",
        // 2027-01-02 增补：013402（华夏恒生科技ETF发起式联接）2026Q3 季报前十名基金投资明细
        // 「华夏恒生科技ETF（QDII）」占比 94.39%，与季报 §2.1.1 目标基金主代码 513180 核对一致。
        "华夏恒生科技ETF（QDII）" to "513180"
    )

    /**
     * 版本号：映射表变更时 +1，让缓存里的旧解析结果重新读取（目前由调用方即时解析，
     * 保留常量供磁盘缓存/诊断记录追溯口径）。
     */
    const val RESOLVER_VERSION = 2

    /**
     * 按季报里的基金全称解析境内 ETF 代码；不是已核验名单返回 null。
     *
     * 只做名称规范化（去首尾空白、去所有空白、全角括号转半角、大小写不敏感），
     * 不做模糊匹配 / 编辑距离，宁可不穿透也不配错。
     */
    fun domesticFundCode(reportFundName: String): String? {
        val normalized = normalize(reportFundName)
        if (normalized.isEmpty()) return null
        return VERIFIED_DOMESTIC_ETF_CODES.entries
            .firstOrNull { normalize(it.key) == normalized }
            ?.value
    }

    private fun normalize(name: String): String = NameMatchText.simplify(name)
        .replace("（", "(")
        .replace("）", ")")
        .filterNot { it.isWhitespace() }
        // Locale.ROOT：默认 locale 的 uppercase 在土耳其语等环境下对 i/I 有特殊规则，
        // 会让同一输入在不同设备上归一出不同的键。
        .uppercase(Locale.ROOT)
}
