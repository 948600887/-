package com.example.stockdiary.data.dividend

import com.example.stockdiary.common.MarketClock
import com.example.stockdiary.database.Asset
import com.example.stockdiary.database.AssetType
import com.example.stockdiary.database.perTenSharesToAmount
import com.example.stockdiary.data.price.ExchangeRateManager
import com.example.stockdiary.utils.totalValueCny
import java.time.LocalDate
import java.time.Year
import java.time.YearMonth
import java.time.temporal.ChronoUnit

/**
 * 「收息进度」计算器——借鉴同类股息 App 的头号卖点：
 * **今年已经收到多少股息 / 今年预计能收多少**，外加月度现金流节奏与下一笔除息倒计时。
 *
 * 设计原则（与全项目一致）：**只统计真实存在的分红记录，不编造数字**。
 * 某个月没有派息记录就是 0，绝不按平均值把柱子抹平。
 *
 * 口径说明（分子分母同一把日历尺，都是自然年，**且一律用除息日**）：
 * - 今年预计 = 今年已宣告（除息日在今年，含已排定未到账的）→ 按这些记录的金额合计；
 *   今年还没宣告的标的 → 退回 TTM（最近 12 个月）每十股分红 × 持仓数量 ÷ 10 预估，
 *   否则年初分母会是 0，进度条显得空。
 *   从前这里是纯 TTM，与按日历年统计的今年已收不同口径：
 *   进度条可能永远填不满，TTM 窗口横跨两年时还会算出「已收 > 预计」。
 * - 今年已收 = **除息日**落在「今年 1 月 1 日 ~ 今天」之间的记录 × 持仓数量 ÷ 10；
 *   另按日计提两类非现金收益：货币基金按「最新万份收益 × 已过天数」估算、银行存款按
 *   「年化利息 × 已过天数 ÷ 当年天数」计提（与分母都含存款/货基同源）。
 *   从前按**到账日/发放日**（缺失才退回除息日），与分母的除息日不是同一把尺子：
 *   「去年 12 月除息、今年 1 月发放」的跨年分红只进分子不进分母，
 *   于是算出「今年已收 > 今年预计」并弹出「请检查分红数据」的提示。
 *   现在分子分母同源：已收集合恒为预计集合的子集，已收不可能反超预计。
 * - 月度柱图**把全年预计完整拆进 12 个月**，与年度数字对账：
 *   - 今年已宣告的现金分红：按**除息日**归月（已过当月进 received，未来进 scheduled）；
 *   - 今年未宣告、分母走 TTM 退回的标的：把 TTM 窗口内每笔历史记录按「除息月份」
 *     排入今年同月的 scheduled（价格/份额用当前持仓，与分母同一算法）；
 *   - 货基与存款：按日收益/年化利息 × 当月已过天数进 received、剩余天数进 scheduled；
 *   - 完全没有分红记录/万份收益/利率的标的仍贡献 0，不留空月份。
 *   恒等式：Σ monthly.received = yearReceived，Σ (received + scheduled) = yearProjected。
 *   归月不再按到账日——按到账日归月会把跨年发放的那笔画进「今年某月」，与按除息日
 *   统计的分母错位。（日历页仍按到账日显示，那是另一处有意保留的口径，见
 *   `DividendData.cashDateOrNull`，勿混）
 * - 下一笔：优先数据源已排定的未来除息（**不限年份**，下一次除息就该显示）；
 *   没有才按历史同期推算，且**最后一次派息距今超过 12 个月就不再推算**（见 [STALE_MONTHS]）。
 *   倒计时也按除息日算，不再推算发放日（[NextPayout.payDate] 恒为 null，界面显示除息日）。
 *
 * 例外——货币基金：货基不发现金分红、没有除息记录，走不了上面这套口径，
 * 仍按「日收益 × 今年已过天数」估算今年已收、按「日收益 × 当年天数」估算今年预计
 * （见 [moneyFundIncome]，那里按日计息、与除息日无关）。
 */
object DividendProgressCalculator {

    /**
     * 新鲜度闸门：最后一次派息距今超过这个月数，就不再外推「下一笔」。
     *
     * 业界（Dividend Wealth 的 quality gate）会把陈旧的外推行直接丢掉——
     * 一只三年没分红的标的，拿 2023 年那次派息去预告今年的到账日是自欺欺人。
     * 定 12 个月是为了和预计口径的 TTM 退回保持一致：今年没有已宣告分红、
     * 只能拿近 12 个月预估时，**连 TTM 都统计不到的标的，就不该出现在预计里**。
     * 数据源自己排定的未来派息不受此限制（那是真数据，不是推算）。
     *
     * 判定用 `lastDate.isBefore(today - 12个月)`，与 `getTTMDividend` 的闭区间窗口对齐。
     */
    private const val STALE_MONTHS = 12L

    /**
     * 每万份收益的「万份」：货币基金按**每一万份**公布当天赚多少，
     * 故日收益 = 持有份额 × 每万份收益 ÷ 10000。
     */
    private const val COPIES_PER_UNIT = 10_000.0

    data class NextPayout(
        val assetName: String,
        val symbol: String?,
        /** yyyy-MM-dd，除息日：决定你有没有资格拿这笔钱 */
        val date: String,
        /**
         * yyyy-MM-dd，分红发放日——钱真正到账的日子。
         * 拿不到就是 null，此时界面退回显示 [date]（除息日）并注明。
         * 收息进度统一按除息日，本计算器恒传 null。
         */
        val payDate: String? = null,
        /** 距离**除息日**的天数（有 payDate 时按 payDate 算） */
        val daysUntil: Int,
        val amount: Double,
        /** true=按历史同期推算出的日期；false=数据源已排定的派息日 */
        val isEstimated: Boolean
    ) {
        /** 界面上要显示的日子：优先到账日，没有就是除息日 */
        val displayDate: String get() = payDate ?: date
    }

    data class MonthCash(
        val month: Int,
        /** 该月已除息/已计提金额：除息日已过的现金分红 + 货基/存款当月已过天数部分 */
        val received: Double,
        /** 该月待收金额：已排定未到除息日 + TTM 预估排布 + 货基/存款当月剩余天数部分 */
        val scheduled: Double
    )

    data class Progress(
        val yearReceived: Double,
        val yearProjected: Double,
        /** 今年已到账的笔数 */
        val receivedCount: Int,
        val nextPayout: NextPayout?,
        /** 固定 12 项，1 月在前 */
        val monthly: List<MonthCash>
    ) {
        /** 0 ~ 1，预计为 0 时返回 0（界面上按「无预计」处理） */
        val ratio: Double
            get() = if (yearProjected > 0) (yearReceived / yearProjected).coerceIn(0.0, 1.0) else 0.0

        val remaining: Double
            get() = (yearProjected - yearReceived).coerceAtLeast(0.0)

        val hasData: Boolean
            get() = yearProjected > 0 || yearReceived > 0
    }

    val EMPTY = Progress(
        yearReceived = 0.0,
        yearProjected = 0.0,
        receivedCount = 0,
        nextPayout = null,
        monthly = (1..12).map { MonthCash(it, 0.0, 0.0) }
    )

    fun calculate(
        assets: List<Asset>,
        recordsBySymbol: Map<String, List<DividendRecord>>,
        today: LocalDate = MarketClock.today(),
        /** symbol → 拆分/份额折算日（yyyy-MM-dd）；给了就只算折算日之后的记录 */
        splitDates: Map<String, String> = emptyMap()
    ): Progress {
        val year = today.year
        val yearStart = "$year-01-01"
        val yearEnd = "$year-12-31"
        val todayStr = today.toString()

        var yearReceived = 0.0
        var yearProjected = 0.0
        var receivedCount = 0
        val monthlyReceived = DoubleArray(13)
        val monthlyScheduled = DoubleArray(13)
        var next: NextPayout? = null

        // 显式标签：外层遍历资产、内层遍历分红记录，两个都叫 @forEach 会让 return@forEach 产生歧义
        assets.filter { it.type == AssetType.STOCK || it.type == AssetType.FUND }.forEach assetLoop@{ asset ->
            val symbol = asset.symbol ?: return@assetLoop
            val splitDate = splitDates[symbol]
            // 折算/拆分前的记录是旧份额口径：统一先过滤，避免与折算后的记录/当前份额混算
            val records = DividendYieldCalculator.filterRecordsAfterSplit(
                recordsBySymbol[symbol].orEmpty(),
                splitDate
            )

            // 货币基金不发现金分红，收益是每日「每万份收益」，必须在这里单独进收息进度：
            // 否则它会撞上下面「无分红记录 → 跳过」，今年预计里永远是 0。
            // moneyFundIncome 只负责往 yearReceived 与月度柱图填货基的「已收/待收」；
            // 它的 projected 不再累加到 yearProjected —— 今年预计统一在循环外由
            // naturalYearAnnualIncome 一次性算出（与 DividendIncomeLoader.totalAnnualIncome 同源），
            // 这里重复加会重复计入货基。
            val moneyFund = moneyFundIncome(asset, today, monthlyReceived, monthlyScheduled)
            yearReceived += moneyFund.received

            // 货基（mci>0）只走货基分支，与分母 naturalYearAnnualIncome 对齐：
            // 分母对货基只算「日收益 × 当年天数」、不累加现金分红；
            // 若该货基还带着今年现金分红记录，下面的现金循环会再算一次 → 双重计入，
            // 直接违反不变量 #1「已收 ≤ 今年预计」。命中即跳过现金循环。
            val isMoneyFund =
                asset.millionCopiesIncome != null && asset.millionCopiesIncome > 0.0 && asset.balance > 0.0
            if (isMoneyFund) return@assetLoop

            if (records.isEmpty()) return@assetLoop

            val balance = asset.balance

            // 今年未宣告 → 分母（naturalYearAnnualIncome）退回 TTM 预估；月柱必须把这部分
            // 也排进月份，否则「今年预计 3716、12 根月柱加起来只有 200 多」对不上账。
            // 排布依据不是平均摊平，而是 TTM 窗口内每笔历史记录各自的除息月份：去年几月派、
            // 就预估今年几月还有一笔（金额用当前持仓与当前汇率，与分母同一算法），计入
            // scheduled（预估/待收）。今年已宣告的标的由下方现金循环按实额归月，不重复排布。
            val declaredThisYear = records.any { record ->
                val exDate = record.exDividendDate.take(10)
                exDate.length == 10 && exDate >= yearStart && exDate <= yearEnd
            }
            if (!declaredThisYear) {
                DividendYieldCalculator.getTTMRecordsWithDates(records, today, splitDate).forEach { (exDate, perTenShares) ->
                    val amount = ExchangeRateManager.toCny(
                        perTenSharesToAmount(perTenShares, balance),
                        asset.currency
                    )
                    if (amount > 0.0) monthlyScheduled[exDate.monthValue] += amount
                }
            }

            // 「今年预计」的现金部分不再在这里累加：统一由循环外的 naturalYearAnnualIncome 负责，
            // 保证与 Dashboard/组合/日历/FIRE 的「年度收入」头条数字严格同源一致。
            // 下面「已排定未来派息」循环只填 yearReceived / 月度柱图 / nextPayout，不影响 yearProjected。

            // 已排定的未来除息：用于倒计时（数据源给的日期比推算更可信）
            // 二元组 = 除息日 / 金额。新口径不再用到账日，排序键就是除息日自身，
            // 不存在「拿 A 日期去比 B 日期」的错位。
            var earliestScheduled: Pair<String, Double>? = null

            records.forEach recordLoop@{ record ->
                val exDate = record.exDividendDate.take(10)
                if (exDate.length != 10) return@recordLoop
                // 折算成人民币：单笔分红按标的币种换算后再归月 / 计入已收
                val amount = ExchangeRateManager.toCny(record.amountFor(balance), asset.currency)

                // 归月与「已到账 / 待到账」一律按**除息日**算，与今年预计同源。
                // 从前按到账日（发放日）算：「去年 12 月除息、今年 1 月发放」的跨年分红
                // 会混进今年的已收，而分母（按除息日）根本不含它 → 算出「已收 > 预计」。
                // 3/28 除息、4/10 到账的那笔，现在归 3 月（除息日所在月）。
                //
                // 月份必须落在 1..12：monthlyReceived / monthlyScheduled 是 DoubleArray(13)
                // （合法下标 0..12，槽 0 闲置）。上游三个源都不做月份语义校验——基金电子
                // 对账单（FundEStatementParser）只查 10 字符+年份、基金快照（FundSnapshotParser）
                // 只查非空、东财分红详情 API 原样透传，QDII/银行理财 PDF 转 CSV 是现实的
                // 脏数据引入源。脏 exDate="2026-13-01" → month=13 →
                // monthlyReceived[13] / monthlyScheduled[13] 直接 IndexOutOfBoundsException，
                // 炸掉 Dashboard/组合/日历/FIRE/设置四个消费方；"2026-00-15" → month=0 虽不
                // 越界却会污染闲置槽 0。两者一并由 takeIf { it in 1..12 } 挡掉。
                // 选择静默跳过（return@recordLoop）而不是崩溃或记 0：一条上游脏数据不该让
                // 整个收息进度算不出来，记 0 又会把「这个月真的派了 0 元」和「数据脏」混为一谈。
                // 合法数据（1..12）走原路径，行为零变化。
                val month = exDate.substring(5, 7).toIntOrNull()?.takeIf { it in 1..12 } ?: return@recordLoop

                when {
                    exDate >= yearStart && exDate <= todayStr -> {
                        yearReceived += amount
                        receivedCount += 1
                        monthlyReceived[month] += amount
                    }
                    exDate > todayStr -> {
                        // 柱图只有今年 12 个月：跨年除息的那笔不画进今年的图
                        if (exDate.startsWith("$year-")) {
                            monthlyScheduled[month] += amount
                        }
                        // 「下一笔」找的是下一次除息什么时候发生，与年份无关——
                        // 年末排定、次年初除息的那笔恰恰最该显示。
                        // 排序键与比较对象同为除息日，避免挑错。
                        val es = earliestScheduled
                        if (es == null || exDate < es.first) {
                            earliestScheduled = Pair(exDate, amount)
                        }
                    }
                }
            }

            // payDate 恒为 null：收息进度按除息日，界面显示的就是 [date]（除息日）
            val candidate = earliestScheduled?.let { (date, amount) ->
                NextPayout(
                    assetName = asset.name,
                    symbol = symbol,
                    date = date,
                    payDate = null,
                    daysUntil = daysBetween(today, date),
                    amount = amount,
                    isEstimated = false
                )
            } ?: predictNext(asset.name, symbol, records, balance, asset.currency, today)

            val nxt = next
            if (candidate != null && candidate.daysUntil >= 0 &&
                (nxt == null || candidate.daysUntil < nxt.daysUntil)
            ) {
                next = candidate
            }
        }

        // 今年预计 = 自然年口径的年度收入（单一数据源）：与 DividendIncomeLoader.totalAnnualIncome
        // 同源，保证「收息进度今年预计」与「预计年度收入/年度分红/年收入」两个头条数字严格一致。
        // 银行存款利息按「已过天数」计提进分子（梦瑶口径决策：两边都含存款，头条不缩水）。
        //
        // 存款不像股票/基金那样有逐笔除息到账记录，利息是随时间连续累积的：
        // 不计提的话分子永远够不到含利息的分母（yearProjected 走 naturalYearAnnualIncome、含存款利息），
        // 进度条永远到不了 100%，与上面「分子分母同源」的注释自相矛盾。
        // 走 dayOfYear（含今天）而不是 Instancee 差值，避免跨年与时区口径又冒出来一套。
        //
        // 2027-01-01：与货基共用 allocateDailyIncome，把全年利息按「当月已过天数 → received、
        // 剩余天数 → scheduled」拆进 12 个月柱，月柱合计才等于全年存款利息（此前只加进
        // yearReceived、月柱一分不记，导致「已除息 2.78 vs 1 月已收 0.73」与全年月柱偏少）。
        //
        // **不进 receivedCount**：那是「派息笔数」，按日计提计入会把笔数冲到几百——
        // 与货基同处理（见 moneyFundIncome 的 KDoc：笔数只数真金到账的派息）。
        val depositAnnualInterest = assets
            .filter { it.type == AssetType.BANK_DEPOSIT }
            .sumOf { asset ->
                val rate = asset.interestRate ?: 0.0
                asset.totalValueCny * (rate / 100.0)
            }
        if (depositAnnualInterest != 0.0) {
            val daysInYear = Year.of(year).length()
            val depositDaily = depositAnnualInterest / daysInYear
            yearReceived += allocateDailyIncome(depositDaily, today, monthlyReceived, monthlyScheduled)
        }

        // 循环里只算过 yearReceived / 月度柱图 / nextPayout，yearProjected 在此一次性算出。
        // 分子已含上面按天数计提的存款利息，分母同龄含全年存款利息 → 两边同源，
        // 有息存款时进度条能正常走到 100%。
        yearProjected = naturalYearAnnualIncome(assets, recordsBySymbol, today, splitDates)

        return Progress(
            yearReceived = yearReceived,
            yearProjected = yearProjected,
            receivedCount = receivedCount,
            nextPayout = next,
            monthly = (1..12).map { MonthCash(it, monthlyReceived[it], monthlyScheduled[it]) }
        )
    }

    /**
     * 自然年口径的「年度收入」——**单一数据源**，同时喂给：
     * - [DividendIncomeLoader.IncomeResult.totalAnnualIncome]（驱动 Dashboard 预计年度收入、
     *   Portfolio 年度分红、Calendar 年收入、FIRE 月均）；
     * - [calculate] 的 [Progress.yearProjected]（收息进度「今年预计」）。
     *
     * 与收息进度的「今年预计」逐字节同源：同一把自然年尺子，保证这两个头条数字严格相等。
     *
     * 口径（自然年 = 除息日落在今年 1/1 ~ 12/31；与 [Progress.yearProjected] 完全一致）：
     * - 银行存款：年化利息 = totalValueCny × 利率/100（存款无现金分红，只有利息）；
     * - 股票/基金且为货币基金（[Asset.millionCopiesIncome] > 0）：日收益 × 当年天数
     *   （闰年 366、平年 365，与 [moneyFundIncome] 的 projected 同一公式，避免两处差 365/366）；
     * - 股票/基金非货基：今年已宣告（除息日 ≥ 今年 1/1）的记录实额 × 持仓累加；
     *   今年还没宣告的 → 退回 TTM（[DividendYieldCalculator.getTTMDividend]）每十股分红 × 持仓，
     *   否则年初分母会塌成 0，进度条显得空。
     * - 其它类型（虚拟货币、负债等）→ 0。
     *
     * 注意：货币基金「同时带分红记录」的极少见情况下只走货基分支（不重复累加现金），
     * 与 [calculate] 经本函数算出的 [Progress.yearProjected] 保持同源一致。
     */
    fun naturalYearAnnualIncome(
        assets: List<Asset>,
        recordsBySymbol: Map<String, List<DividendRecord>>,
        today: LocalDate,
        /** symbol → 拆分/份额折算日（yyyy-MM-dd）；给了就只算折算日之后的记录 */
        splitDates: Map<String, String> = emptyMap()
    ): Double {
        val year = today.year
        val yearStart = "$year-01-01"
        // 必须配上界：只写 >= yearStart 的话，「明年及以后」的除息记录也会被算进今年
        // （字符串比较下 "2027-03-15" >= "2026-01-01" 为真），与本函数 KDoc 声明的
        // 「除息日落在今年 1/1 ~ 12/31」口径不符；且那笔在跨年后会被重复计入两个年度。
        // 典型触发场景是年末排定、次年初除息的分红——恰恰是上面注释说「最该显示」的那类。
        val yearEnd = "$year-12-31"
        val daysInYear = Year.of(year).length()

        return assets.sumOf { asset ->
            when (asset.type) {
                AssetType.BANK_DEPOSIT -> {
                    // 存款：年化利息 = 本金（totalValue=balance）× 利率/100
                    val rate = asset.interestRate ?: 0.0
                    asset.totalValueCny * (rate / 100.0)
                }
                AssetType.STOCK, AssetType.FUND -> {
                    val balance = asset.balance
                    val mci = asset.millionCopiesIncome
                    // 货币基金：日收益 = 份额 × 每万份收益 ÷ 10000，年化 = 日收益 × 当年天数
                    if (mci != null && mci > 0.0 && balance > 0.0) {
                        val daily = ExchangeRateManager.toCny(balance * mci / COPIES_PER_UNIT, asset.currency)
                        daily * daysInYear
                    } else {
                        val symbol = asset.symbol ?: ""
                        val splitDate = splitDates[symbol]
                        // 折算日之前的记录不参与年度预计（旧份额口径）
                        val records = DividendYieldCalculator.filterRecordsAfterSplit(
                            recordsBySymbol[symbol].orEmpty(),
                            splitDate
                        )
                        // 今年已宣告（除息日 ≥ 今年 1/1，含已排定未到账）→ 这些记录实额 × 持仓
                        val thisYear = records.filter { record ->
                            val exDate = record.exDividendDate.take(10)
                            exDate.length == 10 && exDate >= yearStart && exDate <= yearEnd
                        }
                        if (thisYear.isNotEmpty()) {
                            thisYear.sumOf { record ->
                                ExchangeRateManager.toCny(record.amountFor(balance), asset.currency)
                            }
                        } else {
                            // 今年还没宣告 → 退回 TTM 每十股分红 × 持仓
                            ExchangeRateManager.toCny(
                                perTenSharesToAmount(
                                    DividendYieldCalculator.getTTMDividend(records, today, splitDate),
                                    balance
                                ),
                                asset.currency
                            )
                        }
                    }
                }
                else -> 0.0
            }
        }
    }

    private data class MoneyFundIncome(val projected: Double, val received: Double) {
        companion object {
            val ZERO = MoneyFundIncome(0.0, 0.0)
        }
    }

    /**
     * 货币基金（每万份收益）对收息进度的贡献。
     *
     * 货币基金不发现金分红，收益**每天**按份额派发：每万份收益
     * （[Asset.millionCopiesIncome]）= 每一万份当天赚多少，
     * 所以持有 balance 份的日收益 = balance × 万份收益 ÷ 10000。
     *
     * 与现金分红口径的差异（务必记住）：
     * - **今年预计** = 日收益 × 当年天数。前向预估，与现金分红的今年预计同为 estimate 性质。
     * - **今年已收** = 日收益 × 今年已过天数。**这是估算，不是真实到账记录**：
     *   我们只存了**最新**的万份收益，没有历史每日序列，只能拿最新值单点外推。
     *   用户已确认接受（否则货基已收恒为 0、进度条永远空着，反而更误导）。
     * - **月度柱图**：已过天数进 received、当年剩余天数进 scheduled，
     *   两段相加正好等于今年预计，柱图与「今年预计」不会打架。
     * - **不进 receivedCount**：那是「派息笔数」；货基按日计息，逐日计数会把笔数冲到几百。
     * - **不设 nextPayout**：货基按日结息，没有「下一笔」概念。
     *
     * 币种：与这个文件里现金分红的口径一致，**统一折算成人民币**（[asset.currency] → CNY），
     * 这样跨币种持仓（如美元货基）的收息进度才能和 A 股 / 人民币基金加总在同一把尺子上。
     * [perTenSharesToAmount] 本身不换，换算在调用处用 [ExchangeRateManager.toCny] 做。
     */
    private fun moneyFundIncome(
        asset: Asset,
        today: LocalDate,
        monthlyReceived: DoubleArray,
        monthlyScheduled: DoubleArray
    ): MoneyFundIncome {
        val mci = asset.millionCopiesIncome
        val balance = asset.balance
        if (mci == null || mci <= 0.0 || balance <= 0.0) return MoneyFundIncome.ZERO

        val daily = ExchangeRateManager.toCny(balance * mci / COPIES_PER_UNIT, asset.currency)
        val daysInYear = Year.of(today.year).length()
        val received = allocateDailyIncome(daily, today, monthlyReceived, monthlyScheduled)
        return MoneyFundIncome(projected = daily * daysInYear, received = received)
    }

    /**
     * 把「按日计提」的年化收益（货基日收益 / 存款日均利息）拆进 12 个月柱：
     * - 当月已过天数 → [monthlyReceived]（已除息 / 已计提）；
     * - 当月剩余天数 → [monthlyScheduled]（待收）；
     * 12 个月合计 = daily × 当年天数（闰年 366、平年 365）。
     *
     * 货基与存款共用这一份排布，保证「月柱合计 == 全年预计」对两类非现金收益同样成立。
     *
     * @return 已过天数对应的 received 合计（即今年已计提额）
     */
    private fun allocateDailyIncome(
        daily: Double,
        today: LocalDate,
        monthlyReceived: DoubleArray,
        monthlyScheduled: DoubleArray
    ): Double {
        val daysInYear = Year.of(today.year).length()
        val elapsed = today.dayOfYear.coerceIn(0, daysInYear)
        var remaining = elapsed
        var received = 0.0
        for (month in 1..12) {
            val dim = YearMonth.of(today.year, month).lengthOfMonth()
            val days = remaining.coerceAtMost(dim)
            if (days > 0) {
                val amount = daily * days
                monthlyReceived[month] += amount
                received += amount
                remaining -= days
                // 当月只过了一部分时，该月剩下的天数属未来 → 计入 scheduled
                val rest = dim - days
                if (rest > 0) monthlyScheduled[month] += daily * rest
            } else {
                monthlyScheduled[month] += daily * dim
            }
        }
        return received
    }

    /**
     * 按历史同期推算下一次派息。
     * `DividendIncomeCalculator.predictNextDividendDate` 只会套用「今年」，
     * 今年那个月已经过去时它会给出一个过去的日期 —— 这里补上跨年修正。
     */
    private fun predictNext(
        assetName: String,
        symbol: String,
        records: List<DividendRecord>,
        balance: Double,
        currency: String,
        today: LocalDate
    ): NextPayout? {
        val lastRecord = records.sortedByDescending { it.exDividendDate.take(10) }.firstOrNull()
            ?: return null

        // 新鲜度闸门：与 TTM 同一判定 —— 窗口是 [今天-12个月, 今天]，
        // 所以只有「严格早于 12 个月前」才算陈旧（边界那天 TTM 算得到，这里就还能推）
        // 这里不打印日志 —— 计算器保持纯函数，才好吃单测
        val lastDate = parseDate(lastRecord.exDividendDate.take(10)) ?: return null
        if (lastDate.isBefore(today.minusMonths(STALE_MONTHS))) return null

        // 透传 today：否则预测会退回用真实系统时钟，与这里的 TTM / 已收口径不一致
        val predicted = DividendIncomeCalculator.predictNextDividendDate(records, today) ?: return null
        val base = parseDate(predicted) ?: return null
        val date = if (!base.isBefore(today)) base else base.plusYears(1)

        val amount = ExchangeRateManager.toCny(lastRecord.amountFor(balance), currency)

        // payDate 恒为 null：收息进度统一按除息日，不再拿历史 ex→pay 间隔去推算发放日
        // （那是编造出来的日期，还会让倒计时与「今年已收」用上不同的尺子）
        return NextPayout(
            assetName = assetName,
            symbol = symbol,
            date = date.toString(),
            payDate = null,
            daysUntil = daysBetween(today, date.toString()),
            amount = amount,
            isEstimated = true
        )
    }

    private fun parseDate(value: String): LocalDate? = try {
        LocalDate.parse(value.take(10))
    } catch (e: Exception) {
        null
    }

    private fun daysBetween(from: LocalDate, to: String): Int {
        val target = parseDate(to) ?: return Int.MAX_VALUE
        return ChronoUnit.DAYS.between(from, target).toInt().coerceAtLeast(0)
    }
}
