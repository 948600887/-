package com.example.stockdiary.network

import org.json.JSONObject
import org.jsoup.Jsoup

/**
 * 证监会基金电子披露平台 XBRL 季报的**纯解析**（无 IO、不依赖网络）。
 *
 * 两步：
 * 1. [parseLatestQuarterlyReport]：解析 `advanced_search_xbrl.do` 返回的 DataTables JSON，
 *    取最新一期「第 X 季度报告」（返回 uploadInfoId 与报告期末）；
 * 2. [parseFundHoldings]：解析 `instance_html_view.do` 重定向后的 XBRL HTML，
 *    找「前十名基金投资明细」表并抽出基金名称 / 类型 / 管理人 / 公允价值 / 占净值比。
 *
 * ## 为什么用 XBRL HTML 而不是公告正文文本
 *
 * 东财公告正文接口给的是 PDF 抽取后的纯文本（列错位、基金名称跨行断成两三截），解析极易
 * 随排版漂移；证监会 XBRL 版是标准 `<table>`，表头/单元格结构稳定，列按表头文字定位，
 * 不依赖固定下标。
 *
 * ## 表识别与容错
 *
 * - 优先在全部表格里找表头同时含「基金名称」与「占基金资产净值比例」的表（股票/债券持仓
 *   表的表头分别是「股票名称」「债券名称」，不会命中）；
 * - 数据行逐列按表头定位；占比缺失/非数字/≤0/>100 的行直接跳过（不拆半截结果，但也不因
 *   一行脏数据把整份报告打死）；缺表返回空列表，由调用方判失败。
 */
object QdiiFundHoldingsParser {

    /** XBRL 榜单里的一条季报记录。 */
    data class XbrlReportRef(
        val uploadInfoId: Long,
        /** 报告期末（yyyy-MM-dd），由报告名称中的季度 + 报告年度推得 */
        val reportDate: String,
        val title: String,
        val uploadDate: String
    )

    /**
     * 解析 XBRL 公告榜 JSON，选最新一期季度报告；没有可用行返回 null。
     *
     * 榜单行字段（实网）：`reportDesp`（「第三季度报告」）、`reportYear`（「2026」）、
     * `uploadDate`（「2026-10-26」）、`uploadInfoId`（点击后 `instance_html_view.do` 用）。
     */
    fun parseLatestQuarterlyReport(json: String): XbrlReportRef? {
        if (json.isBlank()) return null
        val rows = try {
            JSONObject(json).optJSONArray("aaData") ?: return null
        } catch (e: Exception) {
            return null
        }
        val candidates = ArrayList<XbrlReportRef>(rows.length())
        for (index in 0 until rows.length()) {
            val row = rows.optJSONObject(index) ?: continue
            val desp = row.optString("reportDesp", "").trim()
            if (!desp.contains("季度报告")) continue
            val uploadInfoId = row.optLong("uploadInfoId", 0L)
            if (uploadInfoId <= 0L) continue
            val uploadDate = row.optString("uploadDate", "").trim()
            val year = row.optString("reportYear", "").trim()
                .takeIf { it.length == 4 && it.all { ch -> ch.isDigit() } }
                ?: uploadDate.take(4)
            val monthDay = quarterEndMonthDay(desp) ?: continue
            if (year.length != 4) continue
            candidates += XbrlReportRef(
                uploadInfoId = uploadInfoId,
                reportDate = "$year-$monthDay",
                title = row.optString("reportName", "").trim().ifEmpty { desp },
                uploadDate = uploadDate
            )
        }
        return candidates.maxWithOrNull(
            compareBy<XbrlReportRef> { it.reportDate }.thenBy { it.uploadDate }
        )
    }

    /**
     * 解析 XBRL 季报 HTML 里的「前十名基金投资明细」表。
     *
     * 列按表头文字定位（名称 / 占比 / 类型 / 管理人 / 公允价值），表缺失或没有有效行返回空列表。
     */
    fun parseFundHoldings(html: String): List<QdiiUnderlyingFund> {
        if (html.isBlank()) return emptyList()
        val document = Jsoup.parse(html)
        for (table in document.select("table")) {
            val headerRow = table.select("tr").firstOrNull() ?: continue
            val headers = headerRow.select("th, td").map { it.text().trim() }
            val nameIndex = headers.indexOfFirst { it.contains("基金名称") }
            val ratioIndex = headers.indexOfFirst {
                it.contains("占基金资产净值比例") || it.contains("占基金净值比例")
            }
            if (nameIndex < 0 || ratioIndex < 0) continue
            val typeIndex = headers.indexOfFirst { it.contains("基金类型") }
            val managerIndex = headers.indexOfFirst { it.contains("管理人") }
            val amountIndex = headers.indexOfFirst { it.contains("公允价值") }
            val funds = ArrayList<QdiiUnderlyingFund>()
            for (tr in table.select("tr").drop(1)) {
                val cells = tr.select("td").map { it.text().trim() }
                if (cells.size <= nameIndex || cells.size <= ratioIndex) continue
                val name = cells[nameIndex].trim()
                if (name.isEmpty()) continue
                val ratio = cells[ratioIndex]
                    .replace("%", "")
                    .replace(",", "")
                    .trim()
                    .toDoubleOrNull() ?: continue
                if (!ratio.isFinite() || ratio <= 0.0 ||
                    ratio > FundHoldingParser.MAX_RATIO_PERCENT
                ) {
                    continue
                }
                val amount = amountIndex.takeIf { it >= 0 && it < cells.size }
                    ?.let { idx ->
                        cells[idx].replace(",", "").trim().toDoubleOrNull()
                            ?.takeIf { value -> value.isFinite() && value >= 0.0 }
                    }
                funds += QdiiUnderlyingFund(
                    name = name,
                    ratioPercent = ratio,
                    fundType = typeIndex.takeIf { it >= 0 && it < cells.size }?.let { cells[it] }.orEmpty(),
                    manager = managerIndex.takeIf { it >= 0 && it < cells.size }?.let { cells[it] }.orEmpty(),
                    amountCny = amount
                )
            }
            if (funds.isNotEmpty()) return funds
        }
        return emptyList()
    }

    private fun quarterEndMonthDay(reportDesp: String): String? = when {
        reportDesp.contains("第一") -> "03-31"
        reportDesp.contains("第二") -> "06-30"
        reportDesp.contains("第三") -> "09-30"
        reportDesp.contains("第四") -> "12-31"
        else -> null
    }
}
