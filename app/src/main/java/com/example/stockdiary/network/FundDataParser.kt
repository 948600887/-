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
     * 从 JS 响应中提取 `var 名 = "值"` 里的字符串值（`js` 是 0.5~2MB 的整份文件）。
     *
     * 旧实现是 `Regex("""(\w+)\s*=\s*"([^"]+)"""")` + `findAll(...).find { 组1 == varName }`：
     * 每个 `xxx = "yyy"` 都要建一个 MatchResult、还要扫两遍整份文件，在 legacy 大文件上纯属浪费。
     * 这里改成**一次线性扫描**（与 [extractJsArrayBounds] 同款 indexOf 手法），语义与旧正则逐条对齐：
     * - 变量名必须**独立**：前一个字符不是 `\w`（`xfS_name` 里的 `fS_name` 不算），
     *   后一个字符也不能还是 `\w`（`fS_name2` 不等于 `fS_name`）；
     * - 名字之后是 `空白* = 空白*`（**恰好一个** `=`，所以 `x == "v"` 不算）；
     * - `=` 之后必须是 `"`，值取到下一个 `"` 且**非空**（`""` 不算匹配）；
     * - 取**第一个**满足条件的匹配，没有就返回 null。
     */
    fun extractJsVar(js: String, varName: String): String? {
        if (varName.isEmpty() || js.isEmpty()) return null
        var from = 0
        while (true) {
            val nameIdx = js.indexOf(varName, from)
            if (nameIdx < 0) return null
            from = nameIdx + 1
            // 前一个字符若是 \w：说明切在了某个更长标识符中间，不是独立变量名
            if (nameIdx > 0 && isJsWordChar(js[nameIdx - 1])) continue
            var i = nameIdx + varName.length
            // 变量名之后必须不是 \w，否则 fS_nameX 会被当成 fS_name
            if (i < js.length && isJsWordChar(js[i])) continue
            while (i < js.length && js[i].isWhitespace()) i++
            if (i >= js.length || js[i] != '=') continue
            i++
            while (i < js.length && js[i].isWhitespace()) i++
            if (i >= js.length || js[i] != '"') continue
            val valueStart = i + 1
            val valueEnd = js.indexOf('"', valueStart)
            // 找不到闭合引号（-1）或空串（valueEnd == valueStart）都不算匹配，继续往后找
            if (valueEnd <= valueStart) continue
            return js.substring(valueStart, valueEnd)
        }
    }

    /** 与 Java 正则里的 `\w` 完全一致（ASCII 字母/数字/下划线），别换成 Unicode 版的 isLetterOrDigit。 */
    private fun isJsWordChar(c: Char): Boolean =
        (c in 'a'..'z') || (c in 'A'..'Z') || (c in '0'..'9') || c == '_'
    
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
            // LMK 护栏扫尾（2026-12-31）：这里只拿**数组边界**（IntRange），不把整段
            // 0.5~2MB 的数组 `substring` 出来；正则只在最后一个 `{...}` 那一小段上跑。
            val trendBounds = extractJsArrayBounds(response, "Data_netWorthTrend")
            if (trendBounds != null) {
                // 空数组（`[]`）:边界是空区间，直接按「没有数据点」返回
                if (trendBounds.isEmpty()) return NawData()
                val lastItem = lastTrendObjectMatch(response, trendBounds)
                    ?: lastMatchInside(nawItemRegex, response, trendBounds)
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
        val bounds = extractJsArrayBounds(response, "Data_millionCopiesIncome") ?: return NawData()
        // 同样只取末尾最后一对，不把整段历史全部 match 进内存（边界而非整段 substring）
        val lastItem = if (bounds.isEmpty()) {
            null
        } else {
            lastMoneyPairMatch(response, bounds)
                ?: lastMatchInside(millionCopiesItemRegex, response, bounds)
        }
        val timestamp = lastItem?.groupValues?.getOrNull(1)?.toLongOrNull()
        // 万份收益只放行有限且非负的值；格式异常（超长数字→Infinity / 负数）按「无该字段」处理，
        // 落库侧 millionCopiesIncomeToPersist 仍会过滤 0，口径不变。
        val income = lastItem?.groupValues?.getOrNull(2)?.toDoubleOrNull()
            ?.takeIf { it.isFinite() && it >= 0.0 }
        val dateStr = timestamp?.let { formatTrendDate(it) }
        return NawData(naw = 1.0, equityReturn = null, date = dateStr, millionCopiesIncome = income)
    }

    /**
     * 取 JS 里 `var X = [...];` 这段数组字面量**内容的边界**（不含外层中括号）。
     *
     * 返回 `IntRange`（`open + 1 .. close - 1`，空数组时是 `first > last` 的空区间），
     * 而不是 `String`：`substring` 一整段 0.5~2MB 的数组本身就是峰值内存的一半（原实现
     * 就是这样），而下游只需要最后一个数据点。调用方拿到边界后自行在原串上按边界取小段
     * （见 [lastTrendObjectMatch] / [lastMatchInside]）。
     *
     * 与旧正则 `X\s*=\s*\[(.*?)\]\s*;` 等价（非贪婪取到第一个后面紧跟 `;` 的 `]`），
     * 但只用 indexOf 线性扫描，不对整个 0.5~2MB 文件跑正则。
     */
    private fun extractJsArrayBounds(response: String, varName: String): IntRange? {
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
                        // 边界而不是内容：不复制整段数组（空数组 `[]` 得到 first > last 的空区间）
                        return (open + 1)..(close - 1)
                    }
                    close = response.indexOf(']', close + 1)
                }
            }
            from = nameIdx + varName.length
        }
    }

    /**
     * 在走势数组的**边界内**定位最后一个 `{...}` 对象并匹配（避免整段历史进正则）。
     *
     * `lastIndexOf(..., bounds.last)` 直接限定在边界里往回找，只对那一个小段做 `substring`；
     * 最后一个 `{...}` 若不是合法数据点（脏数据 / 被截断），返回 null 交 [lastMatchInside] 兜底。
     */
    private fun lastTrendObjectMatch(response: String, bounds: IntRange): MatchResult? {
        val close = response.lastIndexOf('}', bounds.last)
        if (close < bounds.first) return null
        val open = response.lastIndexOf('{', close)
        if (open < bounds.first || open >= close) return null
        return nawItemRegex.find(response.substring(open, close + 1))
    }

    /** 在每万份收益数组的**边界内**定位最后一对 `[...]` 并匹配。 */
    private fun lastMoneyPairMatch(response: String, bounds: IntRange): MatchResult? {
        val close = response.lastIndexOf(']', bounds.last)
        if (close < bounds.first) return null
        val open = response.lastIndexOf('[', close)
        if (open < bounds.first || open >= close) return null
        return millionCopiesItemRegex.find(response.substring(open, close + 1))
    }

    /**
     * 兜底：尾部那个对象/对匹配不上时（脏数据、缺字段、被截断），在数组边界内从头扫一遍，
     * 取**最后一个**匹配。
     *
     * 关键约束：**不把整段数组物化出来**。正则拿到的是 [BoundedText]——一个只覆盖 `bounds`
     * 的零拷贝 `CharSequence` 视图（`get(i)` 直接读原串），扫的只是这一段，分配也只有每个
     * 匹配一个 MatchResult。旧实现这里是 `nawItemRegex.findAll(整段 content)`，而 content
     * 本身就是一份 0.5~2MB 的拷贝。
     */
    private fun lastMatchInside(regex: Regex, text: String, bounds: IntRange): MatchResult? =
        regex.findAll(BoundedText(text, bounds.first, bounds.last + 1)).lastOrNull()

    /**
     * `text[from until to)` 的**只读、零拷贝**视图。
     *
     * 只服务 [lastMatchInside] 的兜底正则：正则要一个 `CharSequence`，而 `substring` 会把
     * 0.5~2MB 的数组整段复制一份（LMK 的峰值就在这里）。这里 `get(i)` 直接读原串，不复制。
     */
    private class BoundedText(
        private val text: String,
        private val from: Int,
        private val to: Int
    ) : CharSequence {
        override val length: Int get() = to - from

        override fun get(index: Int): Char = text[from + index]

        override fun subSequence(startIndex: Int, endIndex: Int): CharSequence =
            text.substring(from + startIndex, from + endIndex)

        override fun toString(): String = text.substring(from, to)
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