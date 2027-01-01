package com.example.stockdiary.data.dividend

import com.example.stockdiary.database.Asset
import com.example.stockdiary.common.MarketClock
import com.example.stockdiary.data.price.ExchangeRateManager
import com.example.stockdiary.utils.totalValueCny
import com.example.stockdiary.utils.sumTotalValueCny
import com.example.stockdiary.utils.excludingDebts
import java.time.LocalDate
import java.time.Year
import kotlinx.coroutines.CancellationException

/**
 * `@Deprecated` 的统一说明：**产品代码零调用，只有单测覆盖**。
 *
 * 这几个方法是「收息佬」FIRE 指标体系剩下的部分：界面从未接入，但单测拿它们钉住了
 * 多币种折算口径（`MultiCurrencyAmountTest` / `DividendIncomeCalculatorTest` 里共 13 处断言）。
 * 直接删等于顺手削掉覆盖，所以保留方法本体、只让 IDE 把误接线的地方划掉。
 *
 * 为什么需要这个常量而不是每处写一遍字符串：`@Deprecated` 的参数必须是编译期常量，
 * 且这 5 个方法将来一起下线时，改一处即可让所有调用点的提示同步更新。
 */
private const val ONLY_TEST_COVERED = "零产品调用，仅测试覆盖；误接线请改用 DividendIncomeLoader"

/**
 * 指定日期所在自然年的天数（闰年 366、平年 365）。
 *
 * 抽出来是为了让闰年分支**可测**：只暴露 `daysInCurrentYear()` 的话，测试只能在
 * 当前年份上断言「实现调用了同一个函数」，平年跑 CI 时把实现改回常量 365 也照样通过。
 */
fun daysInYear(date: LocalDate): Int = Year.of(date.year).length()

/**
 * 当前自然年天数（闰年 366、平年 365），与 [DividendProgressCalculator] 的自然年口径保持一致。
 */
fun daysInCurrentYear(): Int = daysInYear(MarketClock.today())

/**
 * 分红/利息收入所依赖的**汇率版本**（R5）。
 *
 * [ExchangeRateManager.toCny] 把所有分红与存款利息折成人民币，汇率变了分子就变，
 * 但 [dividendInputFingerprint] / [DividendIncomeLoader.computeDataHash] /
 * [DividendIncomeUseCase.requestKey] 原先都不含汇率 —— 界面会一直摆旧收入，
 * 直到跨日或分红记录变化才一次性跳到新值。
 *
 * **按日、不按每次刷新**：汇率一天刷新 10 次（实测 USD 6.6699→6.6745，+0.07%），
 * 若把瞬时 rate 或刷新次数计入指纹，一天要失效十次，重开「重新抓到不同 records」的抖动窗口。
 * 按日只需每天首帧重算一次，既修陈旧值又不放大抖动。年份已隐含在日期串里。
 *
 * 刻意**不含** price / currentPrice / lastSyncTime：现价不参与收入计算，加进去会让每次
 * 行情同步都触发重算（见 [DividendIncomeLoader.computeDataHash] 的口径说明）。
 */
fun exchangeRateVersion(): String = MarketClock.todayKey()

/**
 * 分红/利息收入的**输入指纹**：委托 [DividendIncomeSignature.holdings]。
 *
 * 保留这个函数名是为了不动调用点（首页/持仓页的 remember key、持久化缓存指纹）；
 * 具体字段与口径见 DividendIncomeSignature。
 */
fun dividendInputFingerprint(assets: List<Asset>): String =
    DividendIncomeSignature.holdings(assets)

/**
 * 分红记录的**内容摘要**：委托 [DividendIncomeSignature.records]，
 * 输出稳定 SHA-256 摘要而不是 `hashCode()`（后者是 32 位、可能碰撞）。
 */
fun recordsDigest(recordsBySymbol: Map<String, List<DividendRecord>>): String =
    DividendIncomeSignature.digest(DividendIncomeSignature.records(recordsBySymbol))

/**
 * 股息收益计算器
 * 类似"收息佬"的核心功能：计算持仓股息收入、FIRE覆盖率等
 */
object DividendIncomeCalculator {

    /** 每万份收益的「万份」：日收益 = 持有份额 × 每万份收益 ÷ 10000 */
    private const val COPIES_PER_UNIT = 10_000.0

    /** 年化用的天数：取当前自然年天数（闰年 366、平年 365），与 DividendProgressCalculator 的自然年口径保持一致。 */
    private val DAYS_PER_YEAR: Double
        get() = daysInCurrentYear().toDouble()

    /**
     * 计算单个资产的年化收入（分红+利息）。
     *
     * 返回值统一为**人民币口径**：利息随本金币种而来、每股分红随标的币种而来，
     * 组合层要把它们相加再除以总资产，分子分母不同币种的话比值毫无意义。
     */
    fun calculateAnnualIncome(asset: com.example.stockdiary.database.Asset, dividendPerShare: Double = 0.0): Double {
        return if (asset.type == com.example.stockdiary.database.AssetType.BANK_DEPOSIT) {
            // 银行存款：计算利息
            val rate = asset.interestRate ?: 0.0
            asset.totalValueCny * (rate / 100)
        } else {
            // 股票/基金：计算分红（dividendPerShare 为每十股分红）
            if (asset.type != com.example.stockdiary.database.AssetType.STOCK && asset.type != com.example.stockdiary.database.AssetType.FUND) {
                0.0
            } else {
                // 货币基金：不派「每十股分红」，收益是每日「每万份收益」。
                // 年化 = 日收益（份额 × 万份收益 ÷ 10000）× 365。
                // 这条必须加，否则「年化收入 / 年度分红」与收息进度的「全年预计」
                // 会对同一只货基给出两个不同的数，同一屏上自相矛盾。
                val mci = asset.millionCopiesIncome
                if (mci != null && mci > 0.0) {
                    asset.balance * ExchangeRateManager.toCny(mci, asset.currency) /
                        COPIES_PER_UNIT * DAYS_PER_YEAR
                } else {
                    // 每股分红与标的同币种，折成人民币后再乘份额
                    asset.balance * ExchangeRateManager.toCny(dividendPerShare, asset.currency) / 10.0
                }
            }
        }
    }

    /**
     * 计算整个组合的年化总收入（分红+利息）
     */
    @Deprecated(ONLY_TEST_COVERED)
    fun calculateTotalAnnualIncome(
        assets: List<com.example.stockdiary.database.Asset>,
        dividendsBySymbol: Map<String, Double> = emptyMap()
    ): Double {
        return assets.sumOf { asset ->
            if (asset.type == com.example.stockdiary.database.AssetType.BANK_DEPOSIT) {
                calculateAnnualIncome(asset)
            } else {
                val dividendPerShare = asset.symbol?.let { dividendsBySymbol[it] } ?: 0.0
                calculateAnnualIncome(asset, dividendPerShare)
            }
        }
    }

    /**
     * 计算组合的年化收入率（分红 + 利息）占总资产的比例。
     * 注：App 已去掉成本概念，这里不是「收益率」，是「收入率」。
     */
    @Deprecated(ONLY_TEST_COVERED)
    fun calculatePortfolioYield(
        assets: List<com.example.stockdiary.database.Asset>,
        dividendsBySymbol: Map<String, Double> = emptyMap()
    ): Double {
        val totalValue = assets.excludingDebts().sumTotalValueCny()
        if (totalValue <= 0) return 0.0
        val totalIncome = calculateTotalAnnualIncome(assets, dividendsBySymbol)
        return (totalIncome / totalValue) * 100
    }

    /**
     * 计算整个账户的加权平均股息率
     * @param holdings 持仓列表（资产+每十股分红）
     * @return 加权平均股息率
     */
    @Deprecated(ONLY_TEST_COVERED)
    fun calculatePortfolioDividendYield(
        holdings: List<HoldingDividendInfo>
    ): Double {
        if (holdings.isEmpty()) return 0.0

        val totalValue = holdings.sumOf { it.asset.totalValueCny }
        if (totalValue <= 0) return 0.0

        val totalDividendIncome = holdings.sumOf { 
            it.asset.balance * ExchangeRateManager.toCny(it.annualDividendPerShare, it.asset.currency) / 10.0 
        }

        return (totalDividendIncome / totalValue) * 100
    }

    /**
     * 计算年度总股息收入
     */
    @Deprecated(ONLY_TEST_COVERED)
    fun calculateTotalAnnualDividend(holdings: List<HoldingDividendInfo>): Double {
        return holdings.sumOf { 
            it.asset.balance * ExchangeRateManager.toCny(it.annualDividendPerShare, it.asset.currency) / 10.0 
        }
    }

    /**
     * 计算月度平均股息收入
     */
    @Deprecated(ONLY_TEST_COVERED)
    fun calculateMonthlyAverageDividend(holdings: List<HoldingDividendInfo>): Double {
        return calculateTotalAnnualDividend(holdings) / 12
    }

    /**
     * 获取下一个分红日期（基于历史分红记录）
     */
    /**
     * @param today 参考「今天」。默认取真实当前日期；调用方若已有统一的 today
     *        （如 [DividendProgressCalculator]），务必透传，否则预测结果会依赖真实系统时钟，
     *        既无法单测，也会和调用方自己的口径不一致。
     */
    fun predictNextDividendDate(
        historicalDividends: List<DividendRecord>,
        today: LocalDate = MarketClock.today()
    ): String? {
        if (historicalDividends.isEmpty()) return null

        // 按日期排序
        val sortedDividends = historicalDividends.sortedByDescending { it.exDividendDate }
        val lastDividend = sortedDividends.firstOrNull() ?: return null

        // 简单预测：如果上次分红在6个月内，预测明年同期；否则预测今年同期
        val currentYear = today.year
        
        // 解析上次分红日期
        val lastDate = try {
            val parts = lastDividend.exDividendDate.split("-")
            if (parts.size >= 3) {
                val month = parts[1].toInt()
                val day = parts[2].toInt()
                Pair(month, day)
            } else null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }

        return lastDate?.let { (month, day) ->
            // 存疑 4（2026-12-31）：原先直接拼 "$currentYear-MM-DD"。2/29 在平年拼出
            // "2027-02-29" 这种不存在的日期字符串，下游按 LocalDate.parse 解析会抛异常
            // （预测日直接消失）。用 LocalDate.of 校验并负回退：闰日遇平年取 2/28；
            // 月/日本身超出范围（脏记录）返回 null，不再产假日期。
            try {
                LocalDate.of(currentYear, month, day).toString()
            } catch (e: java.time.DateTimeException) {
                if (month == 2 && day == 29) LocalDate.of(currentYear, 2, 28).toString() else null
            }
        }
    }
}

/**
 * 持仓股息信息
 *
 * 零产品调用，仅测试覆盖。
 */
@Deprecated(ONLY_TEST_COVERED)
data class HoldingDividendInfo(
    val asset: Asset,
    val annualDividendPerShare: Double,  // 年度每十股分红
    val dividendYieldByCost: Double,     // 基于成本的股息率
    val dividendYieldByPrice: Double,    // 基于当前价的股息率
    val lastDividendDate: String? = null,
    val nextEstimatedDividendDate: String? = null
)


