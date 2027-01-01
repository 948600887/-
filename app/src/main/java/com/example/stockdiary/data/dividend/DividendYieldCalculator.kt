package com.example.stockdiary.data.dividend

import com.example.stockdiary.common.DateFormats
import com.example.stockdiary.common.MarketClock
import java.time.LocalDate
import kotlinx.coroutines.CancellationException

/**
 * `@Deprecated` 的统一说明：**产品代码零调用，只有单测覆盖**。
 *
 * 与 DividendIncomeCalculator.kt 的同名常量同款：这几个方法是「收息佬」FIRE 指标体系
 * 剩下的部分，界面从未接入，但单测拿它们钉住了 TTM 窗口与按年聚合的口径
 * （`DividendYieldCalculatorTest`）。直接删等于顺手削掉覆盖，所以保留方法本体、
 * 只让 IDE 把误接线的地方划掉。
 *
 * 为什么需要这个常量而不是每处写一遍字符串：`@Deprecated` 的参数必须是编译期常量，
 * 且这几个方法将来一起下线时，改一处即可让所有调用点的提示同步更新。
 */
private const val ONLY_TEST_COVERED = "零产品调用，仅测试覆盖；误接线请改用 DividendIncomeLoader"

/**
 * 股息率计算器
 * 用于计算股票的TTM股息率和静态股息率
 */
object DividendYieldCalculator {
    
    /**
     * 计算TTM股息率（最近12个月）
     * @param dividends 分红历史记录列表
     * @param currentPrice 当前股价
     * @return TTM股息率百分比
     *
     * 零产品调用，仅测试覆盖。
     */
    @Deprecated(ONLY_TEST_COVERED)
    fun calculateTTMDividendYield(
        dividends: List<DividendRecord>,
        currentPrice: Double,
        today: LocalDate = MarketClock.today()
    ): Double {
        if (currentPrice <= 0 || dividends.isEmpty()) return 0.0

        // 窗口 [今天-12个月, 今天] 闭区间，与 getTTMDividend 同口径：
        // 下界含边界（正好 12 个月前那天也算在 TTM 内，isAfter 严格大于会漏掉它）；
        // 上界必须卡住——未来除息日还没发生，不能算进 TTM 收益率（存疑 5）。
        val twelveMonthsAgo = today.minusMonths(12)

        val recentDividends = dividends.filter { dividend ->
            try {
                val date = parseDate(dividend.exDividendDate)
                date != null && !date.isBefore(twelveMonthsAgo) && !date.isAfter(today)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                false
            }
        }
        
        val totalDividendPerTenShares = recentDividends.sumOf {
            dividend -> dividend.dividendPerShare.toDoubleOrNull() ?: 0.0
        }
        
        // 股息率 = (每十股分红 ÷ 10 ÷ 股价) × 100%
        return (totalDividendPerTenShares / 10.0 / currentPrice) * 100
    }
    
    /**
     * 计算静态股息率（上一年度）
     * @param lastYearDividend 上一年度每十股分红
     * @param currentPrice 当前股价
     * @return 静态股息率百分比
     *
     * 零产品调用，仅测试覆盖。
     */
    @Deprecated(ONLY_TEST_COVERED)
    fun calculateStaticDividendYield(
        lastYearDividend: Double,
        currentPrice: Double
    ): Double {
        if (currentPrice <= 0 || lastYearDividend <= 0) return 0.0
        return (lastYearDividend / 10.0 / currentPrice) * 100
    }
    
    /**
     * 最近 12 个月（TTM）窗口内的分红记录及其解析后的除息日与每十股金额。
     *
     * 窗口是 **[今天-12个月, 今天]** 闭区间（含边界、不含未来），日期解析沿用
     * [parseDate] 的多格式口径。抽取成独立函数是为了让 [getTTMDividend] 与首页
     * 「全年收息节奏」的预估排布共用**同一份筛选结果**——两处各写一遍过滤条件，
     * 一旦漂移就会出现「预计 3716、月柱加起来只有 200 多」的对不上账。
     *
     * @return `(除息日, 每十股分红)`；无法解析日期或不在窗口内的记录被跳过
     */
    fun getTTMRecordsWithDates(
        dividends: List<DividendRecord>,
        today: LocalDate = MarketClock.today(),
        splitDate: String? = null
    ): List<Pair<LocalDate, Double>> {
        if (dividends.isEmpty()) return emptyList()
        val twelveMonthsAgo = today.minusMonths(12)
        val splitBoundary = parseSplitDate(splitDate)
        return dividends.mapNotNull { dividend ->
            try {
                val date = parseDate(dividend.exDividendDate)
                // 折算日之前的记录是旧份额口径，不能拿来给当前份额预估（只要折算日后的记录）
                val afterSplit = splitBoundary == null || (date != null && !date.isBefore(splitBoundary))
                if (date != null && !date.isBefore(twelveMonthsAgo) && !date.isAfter(today) && afterSplit) {
                    date to (dividend.dividendPerShare.toDoubleOrNull() ?: 0.0)
                } else {
                    null
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            }
        }
    }

    /**
     * 只保留折算日（含当天）之后的分红记录；没有折算日时原样返回。
     *
     * 折算/拆分前的「每十份派息」是旧份额口径，与折算后的份额不可相加，也不能乘以
     * 折算后的当前持仓。TTM、年度预计、今年已收等按当前持仓回算的路径都要先过这道闸。
     * 无法解析除息日的记录在存在折算日时直接跳过（无法判断是否在折算日之后）。
     */
    fun filterRecordsAfterSplit(
        dividends: List<DividendRecord>,
        splitDate: String?
    ): List<DividendRecord> {
        val boundary = parseSplitDate(splitDate) ?: return dividends
        return dividends.filter { dividend ->
            val date = parseDate(dividend.exDividendDate)
            date != null && !date.isBefore(boundary)
        }
    }

    private fun parseSplitDate(splitDate: String?): LocalDate? {
        if (splitDate.isNullOrBlank()) return null
        return parseDate(splitDate.take(10))
    }

    /**
     * 获取最近12个月（TTM）的年度分红总额（每十股）
     * 正确处理一年内多次分红的情况，将所有 TTM 内的分红累加
     *
     * 窗口是 **[今天-12个月, 今天]** 闭区间：正好落在边界那天要算进去，
     * 用 isAfter 严格大于会把那天漏掉一天。
     */
    fun getTTMDividend(
        dividends: List<DividendRecord>,
        today: LocalDate = MarketClock.today(),
        splitDate: String? = null
    ): Double {
        return getTTMRecordsWithDates(dividends, today, splitDate).sumOf { it.second }
    }

    /**
     * 「今年已宣告优先、无则 TTM」的每十股分红，与首页收息进度的口径同源
     * （[com.example.stockdiary.data.dividend.DividendProgressCalculator.naturalYearAnnualIncome]
     * 对股票/基金非货基就是这套逻辑）。
     *
     * 口径：
     * - 除息日落在今年 1/1 ~ 12/31 的记录实额（每十股）累加 → 今年已宣告；
     * - 今年还没有任何宣告（含月初、或今年尚未排定）→ 退回 TTM（[getTTMDividend]），
     *   否则年初「今年已宣告」为 0，会显得这支股票今年一分都不分，反而误导。
     *
     * 资产详情页用这一把尺子，保证单资产卡片上「预计每十股分红」与首页「今年预计」
     * 严格同源、逐资产相等。
     */
    fun getDeclaredOrTTMPerTenShares(
        dividends: List<DividendRecord>,
        today: LocalDate = MarketClock.today(),
        splitDate: String? = null
    ): Double {
        if (dividends.isEmpty()) return 0.0
        val year = today.year
        val yearStart = "$year-01-01"
        val yearEnd = "$year-12-31"
        // 折算日之前的记录是旧份额口径，不参与今年已宣告合计与 TTM 退回
        val effective = filterRecordsAfterSplit(dividends, splitDate)
        // 必须配上界：只写 >= yearStart 会把「明年及以后除息」也算进今年
        // （字符串比较下 "2027-03-15" >= "2026-01-01" 为真），跨年后重复计入两个年度。
        val thisYear = effective.filter { dividend ->
            val exDate = dividend.exDividendDate.take(10)
            exDate.length == 10 && exDate >= yearStart && exDate <= yearEnd
        }
        if (thisYear.isNotEmpty()) {
            return thisYear.sumOf { it.dividendPerShare.toDoubleOrNull() ?: 0.0 }
        }
        return getTTMDividend(effective, today)
    }

    /**
     * 获取上一年度分红
     * @param dividends 分红历史记录列表
     * @return 上一年度每股分红，如无则取最近一年的分红
     *
     * 零产品调用，仅测试覆盖。
     */
    @Deprecated(ONLY_TEST_COVERED)
    fun getLastYearDividend(dividends: List<DividendRecord>): Double {
        if (dividends.isEmpty()) return 0.0
        
        val currentYear = MarketClock.today().year
        val lastYear = currentYear - 1
        
        // 先尝试获取上一年度的分红
        val lastYearDividend = dividends
            .filter { dividend ->
                try {
                    val date = parseDate(dividend.exDividendDate)
                    val year = getYearFromDate(date)
                    year == lastYear
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    false
                }
            }
            .sumOf { it.dividendPerShare.toDoubleOrNull() ?: 0.0 }
        
        if (lastYearDividend > 0) {
            return lastYearDividend
        }
        
        // 如果上一年没有分红，使用最近一年的分红数据
        val yearlyDividends = dividends.groupBy { dividend ->
            try {
                val date = parseDate(dividend.exDividendDate)
                getYearFromDate(date)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                0
            }
        }.filterKeys { it > 0 }
        
        if (yearlyDividends.isEmpty()) return 0.0
        
        val mostRecentYear = yearlyDividends.keys.maxOrNull() ?: 0
        return yearlyDividends[mostRecentYear]?.sumOf { it.dividendPerShare.toDoubleOrNull() ?: 0.0 } ?: 0.0
    }
    
    /**
     * 计算平均年化股息率
     * @param dividends 分红历史记录列表
     * @param currentPrice 当前股价
     * @return 平均年化股息率百分比
     *
     * 零产品调用，仅测试覆盖。
     */
    @Deprecated(ONLY_TEST_COVERED)
    fun calculateAvgDividendYield(
        dividends: List<DividendRecord>,
        currentPrice: Double
    ): Double {
        if (currentPrice <= 0 || dividends.isEmpty()) return 0.0
        
        // 按年份分组计算每年分红
        val yearlyDividends = dividends.groupBy { dividend ->
            try {
                getYearFromDate(parseDate(dividend.exDividendDate))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                0
            }
        }
        
        // 过滤掉无效年份（0）的数据
        val validYearlyDividends = yearlyDividends.filterKeys { it > 0 }
        if (validYearlyDividends.isEmpty()) return 0.0
        
        val avgYearlyDividend = validYearlyDividends.values
            .map { yearDividends -> 
                yearDividends.sumOf { dividend ->
                    dividend.dividendPerShare.toDoubleOrNull() ?: 0.0
                }
            }
            .average()
        
        return (avgYearlyDividend / 10.0 / currentPrice) * 100
    }
    
    /**
     * 解析日期字符串
     */
    private fun parseDate(dateStr: String): LocalDate? {
        if (dateStr.isBlank()) return null
        
        val formats = listOf(
            DateFormats.ISO_DATE_FORMATTER,
            DateFormats.SLASH_DATE_FORMATTER,
            DateFormats.CN_DATE_FORMATTER,
            DateFormats.COMPACT_DATE_FORMATTER
        )
        
        for (format in formats) {
            try {
                return LocalDate.parse(dateStr, format)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // 尝试下一种格式
            }
        }
        
        return null
    }
    
    /**
     * 从日期获取年份
     */
    private fun getYearFromDate(date: LocalDate?): Int {
        return date?.year ?: 0
    }
}

