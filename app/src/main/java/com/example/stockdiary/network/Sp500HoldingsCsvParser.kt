package com.example.stockdiary.network

import com.example.stockdiary.common.DateFormats
import com.example.stockdiary.utils.AppLogger
import com.example.stockdiary.utils.StockCodeManager
import java.text.SimpleDateFormat
import java.util.Locale

/**
 * 标普500 代理权重（iShares Core S&P 500 ETF，IVV）`latest-holdings.csv` 的**只读解析器**。
 *
 * ## 为什么用 IVV 的 csv 而不是指数官方权重
 *
 * 标普道琼斯不提供免登录的权重文件；IVV 与 SPY 跟踪同一指数，实测两地权重平均只差
 * 0.004pp。这份 csv 是**代理权重**，展示时必须写明「非指数官方权重」——它不等于指数
 * 官方口径，也不覆盖现金 / 期货 / 权证，所以权重合计只有 99.87%，**不能假设为 100%**。
 *
 * ## 实测口径（2026-12-20）
 *
 * - csv 前 9 行是元数据（首行标题、`Fund Holdings as of`、Inception Date 等），
 *   第 10 行才是表头；因此**按表头文字定位列**，不写死列下标；
 * - 只取 `Type == EQUITY`：现金、STIF、COLLATERAL、E-mini 期货、权证行的 `Type`
 *   都不是 EQUITY，直接过滤；
 * - 权重只认 `Market Weight`，**不用 `Notional Weight`**（后者把期货名义本金算进去）；
 * - 权重不是数值的行丢弃（SYY / HOLX 各有一行权重为 `-` 的重复行）；
 * - 按 ticker 去重（同一 ticker 只保留第一条数值行）；
 * - `BRK B` / `BF B` 这类带空格的类别股 ticker 归一成 `BRK.B` / `BF.B`
 *   （与自持 `usBRK.B` 同归一键，规则见 [StockCodeManager.canonicalUsTicker]）；
 *   只有识别不成美股 ticker 形态的行才丢弃并记数量；
 * - asOf 取文件里的 `Fund Holdings as of`，转成 `yyyy-MM-dd`（展示日期用它，不用抓取时刻）。
 *
 * 任何不认识的形态（表头缺失 / 无 EQUITY 行 / 权重合计异常）一律返回 null，由
 * [Sp500ProxyApi] 转成可见的失败状态——**绝不把解析失败当成 0 敞口静默吞掉**。
 */
object Sp500HoldingsCsvParser {

    private const val TAG = "Sp500Csv"

    /** 一条代理持仓。 */
    data class Holding(
        val ticker: String,
        val name: String,
        val weightPercent: Double
    )

    /** 解析结果。 */
    data class WeightTable(
        val asOfDate: String,
        val holdings: List<Holding>,
        /** 按 ticker 去重、类别股归一后的权重合计（实测 99.87，不是 100）。 */
        val totalWeightPercent: Double,
        /** 无法识别为美股 ticker 形态（1~5 字母或类别股 `X.B`）而丢弃的行数（正常 IVV 文件为 0）。 */
        val droppedTickerCount: Int
    )

    /** 权重合计上限：真实文件 99.87；超过 100 说明取错了列（如 Notional Weight）或文件损坏。 */
    private const val MAX_TOTAL_WEIGHT_PERCENT = 100.0

    /**
     * 解析 csv 文本；无法可靠解析时返回 null。
     *
     * @param text 完整响应体（UTF-8 文本）
     */
    fun parse(text: String): WeightTable? {
        if (text.isBlank()) return null
        val lines = text.removePrefix("\uFEFF").split('\n').map { it.trimEnd('\r') }

        // 按表头文字找表头行：必须同时出现 Ticker / Type / Market Weight 三列，
        // 这样列序变化（或元数据行数变化）都不影响定位。
        val headerIndex = lines.indexOfFirst { line ->
            val cells = parseLine(line).map { it.trim() }
            cells.any { it.equals("Ticker", ignoreCase = true) } &&
                cells.any { it.equals("Type", ignoreCase = true) } &&
                cells.any { it.equals("Market Weight", ignoreCase = true) }
        }
        if (headerIndex < 0) return null

        val header = parseLine(lines[headerIndex]).map { it.trim() }
        val tickerColumn = header.indexOfFirst { it.equals("Ticker", ignoreCase = true) }
        val nameColumn = header.indexOfFirst { it.equals("Name", ignoreCase = true) }
        val typeColumn = header.indexOfFirst { it.equals("Type", ignoreCase = true) }
        val weightColumn = header.indexOfFirst { it.equals("Market Weight", ignoreCase = true) }
        if (tickerColumn < 0 || typeColumn < 0 || weightColumn < 0) return null

        val asOfDate = parseAsOf(lines)
        if (asOfDate.isEmpty()) return null

        val requiredColumns = maxOf(tickerColumn, typeColumn, weightColumn)
        val byTicker = LinkedHashMap<String, Holding>()
        var droppedTickerCount = 0

        for (index in headerIndex + 1 until lines.size) {
            val cells = parseLine(lines[index])
            if (cells.size <= requiredColumns) continue
            if (!cells[typeColumn].trim().equals("EQUITY", ignoreCase = true)) continue

            val rawTicker = cells[tickerColumn].trim()
            if (rawTicker.isEmpty()) continue
            val weight = cells[weightColumn].trim().toDoubleOrNull() ?: continue
            if (!weight.isFinite() || weight <= 0.0 || weight > MAX_TOTAL_WEIGHT_PERCENT) continue

            // 类别股（BRK B / BF B）统一归一成点分大写 `BRK.B`：与穿透归一键 `usBRK.B` 同源，
            // 不硬造会和别的市场撞键的伪键；真正无法识别形态的 ticker 才丢弃并计数。
            val ticker = StockCodeManager.canonicalUsTicker(rawTicker)
            if (ticker == null) {
                droppedTickerCount += 1
                continue
            }
            if (byTicker.containsKey(ticker)) continue
            byTicker[ticker] = Holding(
                ticker = ticker,
                name = (cells.getOrNull(nameColumn)?.trim().orEmpty()).ifEmpty { ticker },
                weightPercent = weight
            )
        }

        if (byTicker.isEmpty()) return null
        val total = byTicker.values.sumOf { it.weightPercent }
        // > 100 只可能是取错了列或文件损坏：宁可整表判失败（页面给出可见状态），
        // 也不能让代理敞口超过代理市值（覆盖率 > 100%）。
        if (total <= 0.0 || total > MAX_TOTAL_WEIGHT_PERCENT + 1e-6) {
            AppLogger.w("标普500代理权重合计异常: %.4f%%（%d 只）".format(Locale.US, total, byTicker.size), TAG)
            return null
        }

        AppLogger.i(
            "标普500代理权重解析: asOf=$asOfDate 保留 ${byTicker.size} 只 合计 " +
                "%.2f%% 丢弃无法识别 ticker $droppedTickerCount 只".format(Locale.US, total),
            TAG
        )
        return WeightTable(
            asOfDate = asOfDate,
            holdings = byTicker.values.sortedByDescending { it.weightPercent },
            totalWeightPercent = total,
            droppedTickerCount = droppedTickerCount
        )
    }

    /** `Fund Holdings as of,"Dec 18, 2026"` → `2026-12-18`；解析不出返回空串。 */
    private fun parseAsOf(lines: List<String>): String {
        val line = lines.firstOrNull {
            it.startsWith("Fund Holdings as of", ignoreCase = true)
        } ?: return ""
        val raw = parseLine(line).getOrNull(1)?.trim().orEmpty()
        if (raw.isEmpty()) return ""
        // pattern 一律取自 DateFormats 口径源（P3-11：不再写字面量）；
        // 这里保留 SimpleDateFormat + Locale.US：月名字段必须按英文解析，
        // 且实例每次现建、只在调用栈内使用，无线程安全负担。
        val patterns = listOf(DateFormats.EN_SHORT_MONTH_DATE, DateFormats.EN_FULL_MONTH_DATE)
        patterns.forEach { pattern ->
            try {
                val format = SimpleDateFormat(pattern, Locale.US).apply { isLenient = false }
                val parsed = format.parse(raw) ?: return@forEach
                return SimpleDateFormat(DateFormats.ISO_DATE, Locale.US).format(parsed)
            } catch (e: Exception) {
                // 换下一种格式再试
            }
        }
        return ""
    }

    /**
     * 按 csv 规则拆一行：支持双引号包裹与 `""` 转义。
     *
     * 文件末尾是免责声明段落（含逗号与引号），拆出来的行长度不够或 Type 不是 EQUITY，
     * 会自然被过滤掉，不需要专门识别「数据区结束」。
     */
    private fun parseLine(line: String): List<String> {
        val out = ArrayList<String>(20)
        val builder = StringBuilder()
        var quoted = false
        var index = 0
        while (index < line.length) {
            val char = line[index]
            when {
                char == '"' -> {
                    if (quoted && index + 1 < line.length && line[index + 1] == '"') {
                        builder.append('"')
                        index += 1
                    } else {
                        quoted = !quoted
                    }
                }
                char == ',' && !quoted -> {
                    out += builder.toString()
                    builder.setLength(0)
                }
                else -> builder.append(char)
            }
            index += 1
        }
        out += builder.toString()
        return out
    }
}
