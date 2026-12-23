package com.example.stockdiary.network

import org.jsoup.Jsoup
import org.jsoup.nodes.Element

/**
 * 天天基金「基金档案」持仓接口（`FundArchivesDatas.aspx?type=jjcc|zqcc`）的**纯解析**。
 *
 * ## 为什么换这个源
 *
 * 移动端 `FundMNInverstPosition` 只给季报前十大（宽基 ETF 覆盖率 9%~22%）。网页端档案
 * 接口同一只基金能给到**半年报 / 年报的全部持仓**（实测：510300 339 行 / 95.9%、
 * 510500 534 行 / 95.2%、512480 121 行 / 99.6%），季报也能给到明细行
 * （510300 40 行 / 28.0%、510500 78 行 / 19.5%），覆盖率直接翻数倍。
 *
 * ## 返回形态（2026-12-19 实测）
 *
 * 不是 JSON，是 JS 赋值 + HTML 表格：
 *
 * ```
 * var apidata={ content:"<div class='box'><div class='boxitem w790'><h4 class='t'>…
 *   …截止至：<font class='px12'>2025-12-31</font></label></h4>
 *   <table class='w782 comm tzxq'><thead>…</thead><tbody><tr><td>1</td>…
 *   　<td class='tor'>3.56%</td><td class='tor'>470.63</td><td class='tor'>380,479.67</td></tr>…
 * ",arryear:[2025,2024],curyear:2025};
 * ```
 *
 * 一次响应里可能有**多个报告期**（每个 `.boxitem` 一块，各自带自己的「截止至」日期）。
 * 但只有请求参数 `month` 对应的那一期给「全量/明细」，其它期一律只给前 10 行 ——
 * 所以「取覆盖率更高那份」必须在**同一份响应内**比较，跨期要靠多次请求。
 *
 * ## 列布局不统一，所以按「最后一个百分号单元格」取占比
 *
 * - A 股：序号 / 代码 / 名称 / 最新价 / 涨跌幅 / 相关资讯 / **占净值比例** / 持股数 / 市值（9 列）
 * - 跨境：序号 / 代码 / 名称 / 相关资讯 / **占净值比例** / 持股数 / 市值（7 列）
 * - 债券（zqcc）：序号 / 代码 / 名称 / **占净值比例** / 持仓市值（5 列）
 *
 * 按固定下标取会在三种布局间错位；而「涨跌幅」（第 5 列）也可能带 `%`，所以从**后往前**
 * 找第一个 `%` 单元格 —— 它一定落在占比列（市值列永远是纯数字/千分位）。
 *
 * ## 代码形态
 *
 * 代码单元格文本就是代码本体：A 股 `300308`、港股 `00700`、美股 `NVDA`。
 * 其 `href`（`//quote.eastmoney.com/unify/r/105.NVDA`）里的 `105` / `116` / `0` / `1`
 * 是东财的 marketid，作为 [FundHoldingParser.StockHolding.exchange] 交给归一键做市场提示
 * （116 = 港股），不在这里决定命名空间。
 */
object FundArchivesParser {

    /** 单份响应最多解析多少行：防止脏响应把内存打爆（正常半年报最多 1000 行）。 */
    private const val MAX_ROWS = 2000

    private val PERCENT_TEXT = Regex("""^-?\d+(?:\.\d+)?%$""")

    /** 一个报告期的解析结果。 */
    data class Period(
        val reportDate: String,
        val stocks: List<FundHoldingParser.StockHolding>,
        /** 债券行数（仅 zqcc 会 > 0）。 */
        val bondCount: Int = 0,
        /** 债券占比合计（百分数值，仅 zqcc 会 > 0）。 */
        val bondRatioPercent: Double = 0.0
    ) {
        /** 股票行里合法占比（`(0, 100]`）的合计，即这份快照能覆盖多少净值。 */
        val coveragePercent: Double
            get() = stocks.sumOf { row ->
                row.ratioPercent.takeIf { it > 0.0 && it <= FundHoldingParser.MAX_RATIO_PERCENT }
                    ?: 0.0
            }
    }

    /**
     * 股票档案的解析结果：报告期明细 + **接口是否回过报告期块**。
     *
     * 两者必须分开：`015299`（华夏纳指100联接）的 `jjcc` 有报告期块，但行全是 0.00%
     * 打新行，逐行丢弃后 [periods] 为空——这不等于「接口没回报告期」，更不等于
     * 「确认无股票敞口」。调用方用 [sawReportPeriods] 决定是否回落移动端。
     */
    data class StockArchive(
        val periods: List<Period>,
        val sawReportPeriods: Boolean
    )

    /**
     * 解析股票持仓（`type=jjcc`）。
     *
     * 业务层失败（响应不是档案格式、`content` 缺失）抛
     * [FundHoldingParser.FundHoldingParseException]（SOURCE 级）；`content` 为空
     * **不是**失败 —— 债券 ETF / 货币 ETF 的股票持仓就是空表（实测 511010 / 511990），
     * 返回空列表由调用方决定是否改问 `zqcc`。
     */
    fun parseStockArchive(raw: String, fundCode: String): StockArchive {
        val parsed = parse(raw, fundCode)
        return StockArchive(parsed.periods, parsed.sawReportPeriods)
    }

    /** 解析债券持仓（`type=zqcc`）：只统计行数与占比合计，不产出股票行。 */
    fun parseBondArchive(raw: String, fundCode: String): Period? {
        val periods = parse(raw, fundCode, bondOnly = true).periods
        return pickBest(periods)
    }

    /**
     * 在多个报告期里取**覆盖率更高**的那份；覆盖率相同取报告期更新的。
     *
     * 这是产品口径：「同一只基金在多份报告期里取覆盖率更高的那份」。覆盖率 0 的期
     * （只有表头 / 全部非法占比）不参与挑选，避免把「空表」当成有效快照。
     */
    fun pickBest(periods: List<Period>): Period? {
        val usable = periods.filter { it.coveragePercent > 0.0 || it.bondCount > 0 }
        if (usable.isEmpty()) return null
        return usable.maxWithOrNull(
            compareBy({ it.coveragePercent }, { it.reportDate })
        )
    }

    /**
     * 只接受**与请求报告期一致**的那一块（股票持仓用）。没有匹配期返回 null。
     *
     * ## 为什么必须按报告期过滤，不能直接 [pickBest]
     *
     * 一次响应里所有历史期都会出现，但**只有 `month` 对应的那一期给全量/明细**，
     * 其它期一律只给前 10 行（2026-12-19 实测 510300：请求 `month=6` 时 2026-06-30
     * 给 339 行 / 95.9%，2026-09-30 与 2026-03-31 各只给 10 行 / 约 22%）。
     *
     * 若直接取「覆盖率最高」的那份，在**请求期还没披露**时会退而取到别的期的前十大：
     * 例如 4 月初按计划请求上年年报（次年 4/30 才截止），接口只回三季报的 10 行（22%），
     * 于是这份「前十大」被当成 `SOURCE_ARCHIVE_FULL` 记入缓存——报告期是 2026-09-30，
     * 有效期却按全量算到 2027-08-31，覆盖率卡还把它数成「全量」。这是数据口径错误，
     * 不是覆盖率高低的问题。返回 null 后由调用方继续问下一期 / 回落移动端。
     *
     * 债券持仓（[parseBondArchive]）不走这里：债券表各期本来就都只有前 10 行，
     * 取最新一期只赚不亏，仍用 [pickBest]。
     */
    fun pickForQuery(periods: List<Period>, year: Int, month: Int): Period? {
        val matched = periods.filter { period ->
            val date = FundHoldingTtlPolicy.parseReportDate(period.reportDate) ?: return@filter false
            date.year == year && date.monthValue == month
        }
        return pickBest(matched)
    }

    /** 内部解析结果：报告期明细 + 是否出现过带日期的报告期块。 */
    private data class Parsed(
        val periods: List<Period>,
        val sawReportPeriods: Boolean
    )

    private fun parse(
        raw: String,
        fundCode: String,
        bondOnly: Boolean = false
    ): Parsed {
        if (raw.isBlank()) {
            throw FundHoldingParser.FundHoldingParseException(
                "档案响应为空: fundCode=$fundCode",
                FundHoldingParser.FailureKind.SOURCE
            )
        }
        val content = extractContent(raw, fundCode)
        if (content.isBlank()) return Parsed(emptyList(), sawReportPeriods = false)

        val document = Jsoup.parse("<html><body>$content</body></html>")
        val blocks = document.select("div.boxitem")
        val periods = ArrayList<Period>(blocks.size)
        if (blocks.isNotEmpty()) {
            var sawReportPeriods = false
            blocks.forEach { block ->
                if (block.selectFirst("font.px12")?.text()?.trim()?.isNotEmpty() == true) {
                    sawReportPeriods = true
                }
                parseBlock(block, fundCode, bondOnly)?.let(periods::add)
            }
            return Parsed(periods, sawReportPeriods)
        }
        // 兜底：没有 .boxitem 包装时按 table 逐个解析，日期取表格前最近的 font.px12。
        var sawReportPeriods = false
        document.select("table").forEach { table ->
            val date = table.previousElementSiblings()
                .firstOrNull { it.selectFirst("font.px12") != null }
                ?.selectFirst("font.px12")?.text()?.trim()
                ?: table.parent()?.selectFirst("font.px12")?.text()?.trim()
                ?: ""
            if (date.isNotEmpty()) sawReportPeriods = true
            parseTable(table, date, fundCode, bondOnly)?.let(periods::add)
        }
        return Parsed(periods, sawReportPeriods)
    }

    /**
     * 从表头找「占净值比例」列下标（0 基）。表头缺失或没有该列时返回 null，
     * 由调用方回退旧的从后往前扫描（兼容历史单位夹具）。
     */
    private fun ratioColumnIndex(table: Element): Int? {
        val headerRow = table.selectFirst("thead tr")
            ?: table.selectFirst("tr")?.takeIf { it.select("th").isNotEmpty() }
            ?: return null
        val headers = headerRow.select("th")
        if (headers.isEmpty()) return null
        // 归一掉空白后匹配「占净值比例」或「占净值」；避开「占净值比例」以外的百分数列。
        val index = headers.indexOfFirst { th ->
            val text = th.text().replace(Regex("\\s+"), "")
            text.contains("占净值")
        }
        return index.takeIf { it >= 0 }
    }

    private fun parseBlock(
        block: Element,
        fundCode: String,
        bondOnly: Boolean
    ): Period? {
        val date = block.selectFirst("font.px12")?.text()?.trim().orEmpty()
        val table = block.selectFirst("table") ?: return null
        return parseTable(table, date, fundCode, bondOnly)
    }

    private fun parseTable(
        table: Element,
        reportDate: String,
        fundCode: String,
        bondOnly: Boolean
    ): Period? {
        val rows = table.select("tbody tr").ifEmpty { table.select("tr") }
        if (rows.isEmpty()) return null
        // 优先按表头「占净值比例」列定位；表头缺失/不规范时才回退旧「从后往前找 %」。
        val ratioColumn = ratioColumnIndex(table)

        val stocks = ArrayList<FundHoldingParser.StockHolding>(rows.size)
        var bondCount = 0
        var bondRatioSum = 0.0

        rows.take(MAX_ROWS).forEach { row ->
            val cells = row.select("td")
            if (cells.size < 4) return@forEach
            val code = cells[1].text().trim()
            if (code.isEmpty()) return@forEach
            val name = cells[2].text().trim()
            // 表头声明了占比列就只认那一列（占比缺失时直接跳过该行，不能拿涨跌幅列的
            // 正百分数当权重）；没有表头时退回「从后往前找第一个 %」的兜底。
            val ratio = if (ratioColumn != null) {
                cells.getOrNull(ratioColumn)?.let { parsePercent(it.text()) }
                    ?: return@forEach
            } else {
                (cells.size - 1 downTo 3)
                    .asSequence()
                    .mapNotNull { index -> parsePercent(cells[index].text()) }
                    .firstOrNull()
                    ?: return@forEach
            }
            if (!ratio.isFinite() || ratio <= 0.0) return@forEach

            if (bondOnly) {
                bondCount++
                bondRatioSum += ratio.coerceAtMost(FundHoldingParser.MAX_RATIO_PERCENT)
                return@forEach
            }
            stocks += FundHoldingParser.StockHolding(
                code = code,
                name = name,
                ratioPercent = ratio,
                exchange = marketIdOf(row),
                indexCode = "",
                industry = ""
            )
        }

        if (stocks.isEmpty() && bondCount == 0) return null
        return Period(
            reportDate = reportDate,
            stocks = stocks,
            bondCount = bondCount,
            bondRatioPercent = bondRatioSum.coerceAtMost(100.0)
        )
    }

    /** `//quote.eastmoney.com/unify/r/105.NVDA` → `105`（东财 marketid，作为市场提示）。 */
    private fun marketIdOf(row: Element): String {
        val href = row.select("a[href]").firstOrNull { it.attr("href").contains("/unify/r/") }
            ?.attr("href")
            ?: return ""
        val tail = href.substringAfterLast("/unify/r/", "")
        if (tail.isEmpty()) return ""
        return tail.substringBefore('.').trim()
    }

    private fun parsePercent(text: String): Double? {
        val trimmed = text.trim()
        if (!PERCENT_TEXT.matches(trimmed)) return null
        return trimmed.removeSuffix("%").replace(",", "").toDoubleOrNull()
    }

    /**
     * 从 `var apidata={ content:"…",arryear:[…] }` 里取出 HTML 片段。
     *
     * 用逐字符扫描而不是正则：`content` 里全是 `'` 属性与 `//` 链接，正则的贪婪/非贪婪
     * 一旦判断错就会把后面的 `arryear` 一起吞掉；这里遇到**未转义的双引号**即结束，
     * 同时处理 `\"` / `\\` / `\n` 三种转义。
     */
    private fun extractContent(raw: String, fundCode: String): String {
        val key = raw.indexOf("content:")
        if (key < 0) {
            throw FundHoldingParser.FundHoldingParseException(
                "档案响应缺少 content 字段: fundCode=$fundCode",
                FundHoldingParser.FailureKind.SOURCE
            )
        }
        var index = raw.indexOf('"', key)
        if (index < 0) {
            throw FundHoldingParser.FundHoldingParseException(
                "档案响应 content 字段未闭合: fundCode=$fundCode",
                FundHoldingParser.FailureKind.SOURCE
            )
        }
        index++
        val builder = StringBuilder()
        while (index < raw.length) {
            val char = raw[index]
            if (char == '\\' && index + 1 < raw.length) {
                when (val next = raw[index + 1]) {
                    '"', '\\' -> builder.append(next)
                    'n' -> builder.append('\n')
                    't' -> builder.append('\t')
                    else -> {
                        builder.append(char)
                        builder.append(next)
                    }
                }
                index += 2
                continue
            }
            if (char == '"') return builder.toString()
            builder.append(char)
            index++
        }
        throw FundHoldingParser.FundHoldingParseException(
            "档案响应 content 字段未正常结束: fundCode=$fundCode",
            FundHoldingParser.FailureKind.SOURCE
        )
    }
}
