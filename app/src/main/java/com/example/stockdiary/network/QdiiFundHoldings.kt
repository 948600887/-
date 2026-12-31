package com.example.stockdiary.network

import com.example.stockdiary.common.Result

/**
 * QDII 基金中基金（QDII-FOF）**一层基金穿透**的数据模型。
 *
 * 数据来源是基金季报「前十名基金投资明细」（证监会基金电子披露平台 XBRL 版），
 * 只有底层基金名称、类型、管理人、公允价值与占净值比；季报不提供底层基金的股票持仓，
 * 也不提供基金代码，所以：
 * - 这一层只能展示「这只 QDII 持有哪些基金/ETF、各占多少净值」；
 * - 境外基金/ETF 到此为止（不再往下拆到股票）；
 * - 境内 ETF 若能在 [QdiiFundHoldingsApi] 侧按人工核验的名称映射到基金代码，可再走
 *   现有持仓源穿透到股票（见 `QdiiUnderlyingFundResolver`）。
 */
data class QdiiUnderlyingFund(
    val name: String,
    /** 占本基金净值的百分数值（季报「占基金资产净值比例（%）」列） */
    val ratioPercent: Double,
    val fundType: String = "",
    val manager: String = "",
    /** 季报「公允价值（元）」列，缺失/非法为 null */
    val amountCny: Double? = null
)

/** 一只 QDII-FOF 的最新季报底层基金持仓（带报告期与抓取时刻）。 */
data class QdiiFundHoldings(
    /** 6 位纯数字基金代码（请求码） */
    val fundCode: String,
    /** 季报报告期末（yyyy-MM-dd），由季报标题「第 X 季度报告 + 年份」推得 */
    val reportDate: String,
    val funds: List<QdiiUnderlyingFund>,
    val reportTitle: String = "",
    val fetchedAt: Long = System.currentTimeMillis(),
    /** 命中内存/磁盘缓存时为 true；解析器/网络本身恒为 false */
    val isFromCache: Boolean = false
)

/** 取数契约：生产实现 [QdiiFundHoldingsApi]；单测可注入假实现。 */
interface QdiiFundHoldingsLoader {
    suspend fun getHoldings(
        fundCode: String,
        forceRefresh: Boolean = false,
        cacheOnly: Boolean = false
    ): Result<QdiiFundHoldings>
}
