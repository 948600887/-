package com.example.stockdiary.network

import com.example.stockdiary.common.DateFormats
import com.example.stockdiary.common.MarketClock
import com.example.stockdiary.utils.AppLogger
import java.time.Instant
import java.time.ZonedDateTime
import kotlinx.coroutines.CancellationException

/**
 * 天天基金数据解析器：从 pingzhongdata JS 响应中提取基金名称、净值和回报率。
 * 由 FundAPI 使用（原 EnhancedFundAPI 兼容壳已删除，解析逻辑只此一份）。
 */
object FundDataParser {
    private const val TAG = "FundDataParser"
    
    /** 预编译正则：提取 JS 变量值，如 var fS_name = "xxx" */
    private val jsVarRegex = Regex("""(\w+)\s*=\s*"([^"]+)"""")
    
    /**
     * 预编译正则：匹配单个净值数据点。
     * `equityReturn` 允许缺失或为 `null`（字段可选）：旧正则强制数值会让整条记录不匹配，
     * `matches.last()` 取到上一条，净值日期悄悄回退一天。
     */
    private val nawItemRegex = Regex(
        """\{[^}]*"x":(\d+)[^}]*"y":([0-9.]+)(?:[^}]*"equityReturn":([0-9.\-]+))?[^}]*\}"""
    )
    
    /** 预编译正则：匹配单条 [时间戳, 每万份收益] */
    private val millionCopiesItemRegex = Regex("""\[(\d+),([0-9.]+)\]""")
    
    /** 日期格式化：时间戳 → yyyy-MM-dd */
    private val dateFormatter = DateFormats.ISO_DATE_FORMATTER
    
    data class NawData(
        val naw: Double = 0.0,
        val equityReturn: Double? = null,
        val date: String? = null,
        val millionCopiesIncome: Double? = null
    )
    
    /**
     * 从 JS 响应中提取指定变量值
     */
    fun extractJsVar(js: String, varName: String): String? {
        return jsVarRegex.findAll(js).find { match ->
            match.groupValues[1] == varName
        }?.groupValues?.get(2)
    }
    
    /**
     * 解析净值数据，获取最新净值。
     *
     * 优先从 Data_netWorthTrend 取最后一条记录（普通开放式基金）。
     * 当该走势缺失时（货币基金只有每万份收益走势），回退到货币基金解析路径。
     */
    fun parseNawData(response: String): NawData {
        return try {
            // 只在定位到 Data_netWorthTrend 数组后，从**末尾**取最后一个对象再匹配：
            // 完整历史有几千个点（0.5~2MB 的 JS），旧实现 findAll(...).toList() 会把
            // 整段历史全部匹配进内存（Android 上是 ICU 正则实现，大文件峰值极高；
            // 2026-12-31 22:35 的 LMK 就发生在两个最大 legacy 文件的解析期间）。
            // 我们只需要最后一条「最新净值」，不需要把历史全部物化。
            val trendContent = extractJsArrayContent(response, "Data_netWorthTrend")
            if (trendContent != null) {
                val lastItem = lastTrendObjectMatch(trendContent)
                    ?: nawItemRegex.findAll(trendContent).lastOrNull()
                    ?: return NawData()
                val timestamp = lastItem.groupValues[1].toLongOrNull() ?: return NawData()
                // 超长数字会被 toDoubleOrNull 解析成 Infinity：净值只接受有限值，否则按解析失败返回 0.0
                val naw = lastItem.groupValues[2].toDoubleOrNull()?.takeIf { it.isFinite() } ?: 0.0
                val equityReturn = lastItem.groupValues.getOrNull(3)?.toDoubleOrNull()
                    ?.takeIf { it.isFinite() }
                val dateStr = formatTrendDate(timestamp)
                AppLogger.d("最新净值: $naw, 日期: $dateStr, 回报: $equityReturn", TAG)
                NawData(naw = naw, equityReturn = equityReturn, date = dateStr)
            } else {
                parseMoneyFundNaw(response)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.e("解析净值数据失败: ${e.message}", e, TAG)
            NawData()
        }
    }

    /**
     * 货币基金解析路径：没有 Data_netWorthTrend，只有每万份收益走势，
     * 单位净值恒为 1.0000。日期取每万份收益走势最后一条的时间戳。
     */
    private fun parseMoneyFundNaw(response: String): NawData {
        // 货币基金没有 Data_netWorthTrend，只有每万份收益走势；单位净值恒为 1.0000。
        val content = extractJsArrayContent(response, "Data_millionCopiesIncome") ?: return NawData()
        // 同样只取末尾最后一对，不把整段历史全部 match 进内存
        val lastItem = lastMoneyPairMatch(content)
            ?: millionCopiesItemRegex.findAll(content).lastOrNull()
        val timestamp = lastItem?.groupValues?.getOrNull(1)?.toLongOrNull()
        // 万份收益只放行有限且非负的值；格式异常（超长数字→Infinity / 负数）按「无该字段」处理，
        // 落库侧 millionCopiesIncomeToPersist 仍会过滤 0，口径不变。
        val income = lastItem?.groupValues?.getOrNull(2)?.toDoubleOrNull()
            ?.takeIf { it.isFinite() && it >= 0.0 }
        val dateStr = timestamp?.let { formatTrendDate(it) }
        return NawData(naw = 1.0, equityReturn = null, date = dateStr, millionCopiesIncome = income)
    }

    /**
     * 取 JS 里 `var X = [...];` 的数组字面量内容（不含外层中括号）。
     *
     * 与旧正则 `X\s*=\s*\[(.*?)\]\s*;` 等价（非贪婪取到第一个后面紧跟 `;` 的 `]`），
     * 但只用 indexOf 线性扫描，不对整个 0.5~2MB 文件跑正则。
     */
    private fun extractJsArrayContent(response: String, varName: String): String? {
        var from = 0
        while (true) {
            val nameIdx = response.indexOf(varName, from)
            if (nameIdx < 0) return null
            var i = nameIdx + varName.length
            var sawEquals = false
            while (i < response.length && (response[i].isWhitespace() || response[i] == '=')) {
                if (response[i] == '=') sawEquals = true
                i++
            }
            if (sawEquals && i < response.length && response[i] == '[') {
                val open = i
                var close = response.indexOf(']', open + 1)
                while (close >= 0) {
                    var j = close + 1
                    while (j < response.length && response[j].isWhitespace()) j++
                    if (j < response.length && response[j] == ';') {
                        return response.substring(open + 1, close)
                    }
                    close = response.indexOf(']', close + 1)
                }
            }
            from = nameIdx + varName.length
        }
    }

    /** 从走势数组内容里只摘出最后一个 `{...}` 对象并匹配（避免整段历史进正则）。 */
    private fun lastTrendObjectMatch(content: String): MatchResult? {
        val close = content.lastIndexOf('}')
        if (close < 0) return null
        val open = content.lastIndexOf('{', close)
        if (open < 0 || open >= close) return null
        return nawItemRegex.find(content.substring(open, close + 1))
    }

    /** 从每万份收益数组内容里只摘出最后一对 `[...]` 并匹配。 */
    private fun lastMoneyPairMatch(content: String): MatchResult? {
        val close = content.lastIndexOf(']')
        if (close < 0) return null
        val open = content.lastIndexOf('[', close)
        if (open < 0 || open >= close) return null
        return millionCopiesItemRegex.find(content.substring(open, close + 1))
    }

    /**
     * 将毫秒时间戳格式化为 yyyy-MM-dd；任何异常都返回 null，交由上层处理。
     */
    private fun formatTrendDate(timestamp: Long): String? {
        return try {
            val instant = Instant.ofEpochMilli(timestamp)
            // 净值日期是行情键型日期：按北京时间还原，避免设备时区把同一净值归到前一天
            ZonedDateTime.ofInstant(instant, MarketClock.zone).toLocalDate().format(dateFormatter)
        } catch (e: Exception) {
            null
        }
    }
}