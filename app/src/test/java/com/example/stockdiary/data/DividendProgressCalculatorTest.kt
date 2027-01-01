package com.example.stockdiary.data

import com.example.stockdiary.data.dividend.DividendProgressCalculator
import com.example.stockdiary.data.dividend.DividendRecord
import com.example.stockdiary.database.Asset
import com.example.stockdiary.database.AssetType
import com.example.stockdiary.data.price.ExchangeRateManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

class DividendProgressCalculatorTest {

    /**
     * 固定「今天」= 2026-06-15。
     *
     * 从前这里是 `LocalDate.now()`，于是**整类的结论随运行日期漂移**：`月度柱图区分已到账与待到账`
     * 就因为 `today.plusDays(20)` 跨年而 2026-12-12 起必红（柱图只归今年 12 个月）。同仓同一个
     * commit，12-11 跑是绿的、12-12 跑是红的——这种红灯跟「谁改了什么」毫无关系，最容易被误判成新 bug。
     *
     * 选 06-15 是量出来的，不是拍的。本类有几条**硬编码月份**的记录给「今天」划了窗口，
     * 两个方向我都实跑验证过：
     * - 下界 **04-10**：`dateIn(4, 10)`（`进度比例与剩余额计算正确且不超过100%` 要求它已到账）、
     *   `dateIn(1, 15)`、`dateIn(1, 10)` 也都要求已过。把 today 改成 01-05 实测红 3 例
     *   （300→0、isEstimated true→false、500→0）。
     * - 上界 **12-11**：`$year-12-20` 必须仍是「还没到」（`今年已收只统计今年1月1日到今天之间的派息`
     *   靠它当「未到」样本）⇒ 须 < 12-20；再叠加 `today.plusDays(20)` 不跨年 ⇒ 须 ≤ 12-11。
     *   把 today 改成 12-20 实测红 1 例（已收 300→500，那笔从「未到」翻成「已到账」）。
     *
     * 于是可行窗口是 **[04-10, 12-11]**，06-15 距下界 66 天、距上界 179 天，是窗口里离**两个年边界**
     * 都最远的位置——跨年/年末逻辑碰不到它。挑 15 号而非月初月末，是因为任何月份都有 15 日，
     * `minusMonths(n)` 不会像 31 号那样被钳到相邻月。它仍落在 2026 年，所以本类所有 `$year` 拼出的
     * 日期串与原先**一字不差**——这也是钉死 `today` 可以不改任何一条期望值的原因（本笔 diff 里
     * 期望值一行未动）。与 `月度柱图` 用例内那个自带的 fixedToday 取同一天，全文件只剩一个基准日期。
     *
     * 本类不得再引入系统时钟。新增用例若需要另一个「今天」，照 [moneyFundToday] 的做法自带一个
     * 固定注入值，不要改这里，也不要写 `LocalDate.now()`。
     */
    private val today: LocalDate = LocalDate.of(2026, 6, 15)
    private val year: Int = today.year

    private fun asset(name: String, symbol: String, balance: Double) = Asset(
        name = name,
        type = AssetType.STOCK,
        symbol = symbol,
        account = "默认",
        balance = balance
    )

    private fun record(date: String, perTenShares: Double) = DividendRecord(
        exDividendDate = date,
        dividendPerShare = perTenShares.toString(),
        announceDate = date,
        fiscalYear = date.take(4)
    )

    private fun dateIn(month: Int, day: Int): String =
        "$year-${month.toString().padStart(2, '0')}-${day.toString().padStart(2, '0')}"

    // ===== 货币基金（每万份收益）=====

    /**
     * 固定「今天」= 2026-03-01。2026 不是闰年（365 天），3/1 是当年第 60 天。
     * 于是 10000 份 × 每万份收益 1.0 → 日收益 1.0 元：
     * 全年预计 = 1 × 365 = 365，今年已收 = 1 × 60 = 60。
     * 用固定日期而不是 LocalDate.now()，用例才不会跑着跑着就漂。
     */
    private val moneyFundToday: LocalDate = LocalDate.of(2026, 3, 1)

    private fun moneyFundAsset(
        name: String,
        symbol: String,
        balance: Double,
        millionCopiesIncome: Double
    ) = Asset(
        name = name,
        type = AssetType.FUND,
        symbol = symbol,
        account = "默认",
        balance = balance,
        millionCopiesIncome = millionCopiesIncome
    )

    private fun plainFund(name: String, symbol: String, balance: Double) = Asset(
        name = name,
        type = AssetType.FUND,
        symbol = symbol,
        account = "默认",
        balance = balance
    )

    @Test
    fun `今年已收只统计今年1月1日到今天之间的派息`() {
        val assets = listOf(asset("长江电力", "600900", 1000.0))
        val records = mapOf(
            "600900" to listOf(
                record("${year - 1}-06-20", 5.0),   // 去年，不算
                record(dateIn(1, 15), 3.0),          // 今年已过，算
                record(dateIn(12, 20), 2.0)          // 今年未到，不算已收
            )
        )
        val progress = DividendProgressCalculator.calculate(assets, records, today)

        // 每十股 3 元 × 1000 股 ÷ 10 = 300
        assertEquals(300.0, progress.yearReceived, 0.001)
        assertEquals(1, progress.receivedCount)
    }

    @Test
    fun `今年预计按今年已宣告分红的金额合计`() {
        val assets = listOf(asset("长江电力", "600900", 2000.0))
        val records = mapOf(
            "600900" to listOf(record(dateIn(3, 10), 4.0))
        )
        val progress = DividendProgressCalculator.calculate(assets, records, today)

        // 今年有宣告 → 按宣告金额合计，不再走 TTM：
        // 每十股 4 元 × 2000 股 ÷ 10 = 800
        assertEquals(800.0, progress.yearProjected, 0.001)
    }

    /**
     * 月度柱图区分已到账与待到账。
     *
     * **本用例曾经用类级的 `today = LocalDate.now()` 去推 past/future 日期，2026-12-12 起必红**：
     * 那天 `today.plusDays(20)` 跨到次年（2027-01-01），而 [DividendProgressCalculator] 的柱图
     * **只归今年 12 个月**（`if (exDate.startsWith("$year-"))`，见其注释「跨年除息的那笔不画进
     * 今年的图」），次年那笔不进 `monthlyScheduled` → expected 600 实得 0。
     * 同一个 commit 在 12-11 跑是绿的、12-12 跑红：**门禁结论会随日历漂移**。
     *
     * 所以这里把「今天」钉死成常量——本用例不得再引入系统时钟。
     * （本文件 [:42-45] 早写过「用固定日期而不是 LocalDate.now()，用例才不会跑着跑着就漂」，
     * 但只有那一条遵守了，所以把教训写在出事的这一条旁边。）
     */
    @Test
    fun `月度柱图区分已到账与待到账`() {
        val fixedToday = LocalDate.of(2026, 6, 15)
        val pastDate = LocalDate.of(2026, 5, 26)      // 早于 fixedToday → 已到账
        val futureDate = LocalDate.of(2026, 7, 5)     // 晚于 fixedToday → 待到账
        val assets = listOf(asset("长江电力", "600900", 1000.0))
        val records = mapOf(
            "600900" to listOf(
                record(pastDate.toString(), 2.0),
                record(futureDate.toString(), 6.0)
            )
        )
        val progress = DividendProgressCalculator.calculate(assets, records, fixedToday)

        val past = progress.monthly[pastDate.monthValue - 1]
        val future = progress.monthly[futureDate.monthValue - 1]
        assertEquals(200.0, past.received, 0.001)
        assertEquals(0.0, past.scheduled, 0.001)
        assertEquals(0.0, future.received, 0.001)
        assertEquals(600.0, future.scheduled, 0.001)
    }

    @Test
    fun `下一笔优先取已排定的派息日而不是推算值`() {
        val scheduledDate = today.plusDays(12)
        val assets = listOf(asset("长江电力", "600900", 1000.0))
        val records = mapOf(
            "600900" to listOf(
                record(dateIn(2, 1), 5.0),
                record(scheduledDate.toString(), 3.0)
            )
        )
        val progress = DividendProgressCalculator.calculate(assets, records, today)

        val next = progress.nextPayout
        assertEquals(scheduledDate.toString(), next?.date)
        assertFalse(next?.isEstimated ?: true)
        assertEquals(300.0, next?.amount ?: 0.0, 0.001)
        assertEquals(12, next?.daysUntil)
    }

    @Test
    fun `推算的下一笔不会给出已经过去的日期`() {
        // 历史派息都在今年 1 月，今天肯定已经过了 1 月 → 推算必须跨到明年
        val assets = listOf(asset("长江电力", "600900", 1000.0))
        val records = mapOf(
            "600900" to listOf(record(dateIn(1, 10), 5.0))
        )
        val progress = DividendProgressCalculator.calculate(assets, records, today)

        val next = progress.nextPayout
        assertEquals(true, next?.isEstimated)
        assertTrue(next!!.date >= today.toString())
        assertTrue(next.daysUntil >= 0)
    }

    @Test
    fun `没有分红记录时不编造数据`() {
        val assets = listOf(asset("长江电力", "600900", 1000.0))
        val progress = DividendProgressCalculator.calculate(assets, emptyMap(), today)

        assertEquals(0.0, progress.yearReceived, 0.001)
        assertEquals(0.0, progress.yearProjected, 0.001)
        assertNull(progress.nextPayout)
        assertFalse(progress.hasData)
        assertEquals(0.0, progress.ratio, 0.001)
        assertTrue(progress.monthly.all { it.received == 0.0 && it.scheduled == 0.0 })
    }

    @Test
    fun `进度比例与剩余额计算正确且不超过100%`() {
        val assets = listOf(asset("长江电力", "600900", 1000.0))
        val records = mapOf(
            "600900" to listOf(record(dateIn(4, 10), 5.0))  // 预计 500，且这笔已到账
        )
        val progress = DividendProgressCalculator.calculate(assets, records, today)

        assertEquals(500.0, progress.yearReceived, 0.001)
        assertEquals(500.0, progress.yearProjected, 0.001)
        assertEquals(1.0, progress.ratio, 0.001)
        assertEquals(0.0, progress.remaining, 0.001)
    }

    @Test
    fun `超过12个月没派息的标的不推算下一笔`() {
        // 510210 的真实场景：最后一次派息在 2023 年，2026 年早已过了两年多
        val staleDate = today.minusMonths(34)
        val assets = listOf(asset("综指ETF", "sh510210", 1000.0))
        val records = mapOf("sh510210" to listOf(record(staleDate.toString(), 0.63)))

        val progress = DividendProgressCalculator.calculate(assets, records, today)

        assertNull(progress.nextPayout)
    }

    @Test
    fun `正好12个月仍在TTM窗口内，闸门不杀它`() {
        // TTM 窗口是闭区间 [今天-12个月, 今天]，边界那天必须算进去；
        // 新鲜度闸门用同一把尺子，所以边界那天也还能推算下一笔。
        // 注意 edgeDate 在**去年** → 今年无已宣告分红，预计走的是 TTM 退回分支
        // （自然年口径下今年没有宣告时才退回 TTM，否则年初分母会是 0），
        // 边界那天仍算进 TTM → 预计 500。
        val edgeDate = today.minusMonths(12)
        val assets = listOf(asset("长江电力", "600900", 1000.0))
        val records = mapOf("600900" to listOf(record(edgeDate.toString(), 5.0)))

        val progress = DividendProgressCalculator.calculate(assets, records, today)

        assertEquals(500.0, progress.yearProjected, 0.001)
        assertNotNull(progress.nextPayout)
    }

    @Test
    fun `早于12个月哪怕只早一天也会被闸门拦下`() {
        val justStale = today.minusMonths(12).minusDays(1)
        val assets = listOf(asset("长江电力", "600900", 1000.0))
        val records = mapOf("600900" to listOf(record(justStale.toString(), 5.0)))

        val progress = DividendProgressCalculator.calculate(assets, records, today)

        // justStale 在去年 → 今年无已宣告分红，预计走 TTM 退回分支；
        // 它又比 12 个月窗口早一天，TTM 也统计不到 → 预计 0
        assertEquals(0.0, progress.yearProjected, 0.001)
        assertNull(progress.nextPayout)
    }

    @Test
    fun `11个月前刚派息的标的仍然推算下一笔`() {
        val recentDate = today.minusMonths(11)
        val assets = listOf(asset("长江电力", "600900", 1000.0))
        val records = mapOf("600900" to listOf(record(recentDate.toString(), 5.0)))

        val progress = DividendProgressCalculator.calculate(assets, records, today)

        val next = progress.nextPayout
        assertNotNull(next)
        assertTrue(next!!.isEstimated)
        assertTrue(next.date >= today.toString())
    }

    @Test
    fun `新鲜度闸门不拦数据源已排定的未来派息`() {
        // 数据源明确给出未来某天要派息，这是真数据不是推算，闸门不该误杀
        val scheduledDate = today.plusDays(20)
        val assets = listOf(asset("长江电力", "600900", 1000.0))
        val records = mapOf(
            "600900" to listOf(
                record(today.minusMonths(30).toString(), 5.0), // 很久没派了
                record(scheduledDate.toString(), 3.0)          // 但已经排定了下一笔
            )
        )

        val progress = DividendProgressCalculator.calculate(assets, records, today)

        val next = progress.nextPayout
        assertEquals(scheduledDate.toString(), next?.date)
        assertFalse(next?.isEstimated ?: true)
    }

    @Test
    fun `下一笔按除息日显示与倒计时而不是到账日`() {
        // 收息进度统一按除息日：即便数据源给了发放日（晚 5 天），
        // 显示的也是除息日、倒计时也按除息日算（与「今年已收/预计」同一把尺子）
        val exDate = today.plusDays(10)
        val payDate = exDate.plusDays(5)
        val assets = listOf(asset("长江电力", "600900", 1000.0))
        val records = mapOf(
            "600900" to listOf(
                record(exDate.toString(), 5.0).copy(paymentDate = payDate.toString())
            )
        )

        val progress = DividendProgressCalculator.calculate(assets, records, today)

        val next = progress.nextPayout
        assertEquals(exDate.toString(), next?.date)          // 除息日
        assertNull(next?.payDate)                             // 不再带推算/透传的到账日
        assertEquals(exDate.toString(), next?.displayDate)    // 界面显示除息日
        assertEquals(10, next?.daysUntil)                     // 倒计时按除息日算
    }

    @Test
    fun `推算下一笔时按推算出的除息日倒计时且不再编造发放日`() {
        // 历史上除息 → 到账隔了 7 天，但收息进度统一按除息日：
        // 推算出的那笔不再带 payDate（不给用户一个编造的发放日），
        // daysUntil 严格等于「今天 → 推算出的除息日」的天数
        val lastEx = today.minusMonths(4)
        val lastPay = lastEx.plusDays(7)
        val assets = listOf(asset("长江电力", "600900", 1000.0))
        val records = mapOf(
            "600900" to listOf(
                record(lastEx.toString(), 5.0).copy(paymentDate = lastPay.toString())
            )
        )

        val progress = DividendProgressCalculator.calculate(assets, records, today)

        val next = progress.nextPayout
        assertNotNull(next)
        assertTrue(next!!.isEstimated)
        assertNull(next.payDate)                       // 不再沿用历史 ex→pay 间隔推算发放日
        assertEquals(next.date, next.displayDate)      // 界面显示的就是推算出的除息日
        assertEquals(
            java.time.temporal.ChronoUnit.DAYS
                .between(today, java.time.LocalDate.parse(next.date))
                .toInt(),
            next.daysUntil
        )
        assertTrue(next.daysUntil >= 0)
    }

    @Test
    fun `银行存款利息计入今年预计但不产生下一笔`() {
        // 自然年口径下，银行存款利息是「年度收入」的一部分（与 Dashboard/组合/日历/FIRE 的
        // totalAnnualIncome 同源，经 naturalYearAnnualIncome 算出），因此会进 yearProjected、
        // 让 hasData 为真；但存款没有除息日，不产生「下一笔」倒计时。
        val deposit = Asset(
            name = "定期存款",
            type = AssetType.BANK_DEPOSIT,
            symbol = null,
            account = "银行",
            balance = 100_000.0,
            interestRate = 3.0
        )
        val progress = DividendProgressCalculator.calculate(listOf(deposit), emptyMap(), today)

        // 利息 = 本金 100000 × 3% = 3000，计入今年预计
        assertEquals(3000.0, progress.yearProjected, 0.001)
        assertTrue(progress.hasData)
        assertNull(progress.nextPayout)
    }

    // 下面三个用例用固定的 10/14 作「今天」：前后挪十几天都不会跨年，
    // 避免用例在年末运行时因跨年而失效。
    private val midYear: LocalDate = LocalDate.of(year, 10, 14)

    @Test
    fun `跨月到账的分红归到除息日所在月而不是到账日所在月`() {
        // 3/28 除息、4/10 到账：收息进度按除息日，柱子画在 3 月。
        // （从前按到账日归月画在 4 月，与按除息日统计的分母不同源，会算出「已收 > 预计」）
        val assets = listOf(asset("红利LOF", "sh510880", 1000.0))
        val records = mapOf(
            "sh510880" to listOf(
                record("$year-03-28", 2.0).copy(paymentDate = "$year-04-10")
            )
        )

        val progress = DividendProgressCalculator.calculate(assets, records, midYear)

        // 每十股 2 元 × 1000 份 ÷ 10 = 200
        assertEquals(200.0, progress.yearReceived, 0.001)
        assertEquals(200.0, progress.monthly[2].received, 0.001) // 3 月：200（除息日所在月）
        assertEquals(0.0, progress.monthly[3].received, 0.001)   // 4 月：空的
    }

    @Test
    fun `已除息即使钱还没到账也算已收`() {
        // 10/04 除息、10/29 到账：今天 10/14 已过除息日 → 按新口径算已收。
        // （从前按到账日，这笔算「待到账」；正是跨年那笔只进分子不进分母的同一处错位）
        val assets = listOf(asset("红利LOF", "sh510880", 1000.0))
        val records = mapOf(
            "sh510880" to listOf(
                record("$year-10-04", 2.0).copy(paymentDate = "$year-10-29")
            )
        )

        val progress = DividendProgressCalculator.calculate(assets, records, midYear)

        assertEquals(200.0, progress.yearReceived, 0.001)        // 已除息 → 已收
        assertEquals(1, progress.receivedCount)
        assertEquals(200.0, progress.monthly[9].received, 0.001) // 10 月已收：200
        assertEquals(0.0, progress.monthly[9].scheduled, 0.001)  // 10 月待到账：0
        assertTrue(progress.yearReceived <= progress.yearProjected + 0.001)
    }

    @Test
    fun `年末排定的派息仍算下一笔且画进今年12月的柱图`() {
        // 12/20 除息（次年 1/10 才到账）：按除息日归月 → 画进今年 12 月；
        // 同时它是下一次除息的日子，必须作为「下一笔」显示（数据源排定的真数据）
        val assets = listOf(asset("红利LOF", "sh510880", 1000.0))
        val records = mapOf(
            "sh510880" to listOf(
                record("$year-12-20", 2.0).copy(paymentDate = "${year + 1}-01-10")
            )
        )

        val progress = DividendProgressCalculator.calculate(assets, records, midYear)

        val next = progress.nextPayout
        assertNotNull(next)
        assertEquals("$year-12-20", next?.date)               // 除息日
        assertEquals("$year-12-20", next?.displayDate)        // 界面显示的也是除息日
        assertFalse(next?.isEstimated ?: true)                // 排定的，不是推算
        assertEquals(0.0, progress.monthly[0].scheduled, 0.001)  // 今年 1 月柱图：不画
        assertEquals(200.0, progress.monthly[11].scheduled, 0.001) // 今年 12 月柱图：200
    }

    @Test
    fun `货币基金_全年预计等于日收益乘当年天数`() {
        val assets = listOf(moneyFundAsset("汇添富货币A", "519518", 10_000.0, 1.0))
        val progress = DividendProgressCalculator.calculate(assets, emptyMap(), moneyFundToday)

        // 10000 份 × 每万份 1 元 ÷ 10000 = 1 元/天；2026 年 365 天
        assertEquals(365.0, progress.yearProjected, 0.001)
    }

    @Test
    fun `货币基金_今年已收按已过天数估算`() {
        val assets = listOf(moneyFundAsset("汇添富货币A", "519518", 10_000.0, 1.0))
        val progress = DividendProgressCalculator.calculate(assets, emptyMap(), moneyFundToday)

        // 2026-03-01 是当年第 60 天 → 1 元/天 × 60 = 60。
        // 这是估算：我们只存最新的万份收益，没有历史每日序列，只能单点外推。
        assertEquals(60.0, progress.yearReceived, 0.001)
    }

    @Test
    fun `货币基金_月度柱图已过进已收剩余进待到账`() {
        val assets = listOf(moneyFundAsset("汇添富货币A", "519518", 10_000.0, 1.0))
        val progress = DividendProgressCalculator.calculate(assets, emptyMap(), moneyFundToday)

        val monthly = progress.monthly
        assertEquals(31.0, monthly[0].received, 0.001)  // 1 月整月
        assertEquals(28.0, monthly[1].received, 0.001)  // 2 月整月
        assertEquals(1.0, monthly[2].received, 0.001)   // 3 月只过了 1 天
        assertEquals(30.0, monthly[2].scheduled, 0.001) // 3 月剩下 30 天算待到账

        // 已收 + 待到账 = 全年预计，柱图与「全年预计」不打架
        assertEquals(365.0, monthly.sumOf { it.received + it.scheduled }, 0.001)
        assertEquals(60.0, monthly.sumOf { it.received }, 0.001)
    }

    @Test
    fun `货币基金_不增加已到账笔数`() {
        // 「已到账笔数」按笔算；货基按日计息，逐日计数会把笔数冲到几百
        val assets = listOf(moneyFundAsset("汇添富货币A", "519518", 10_000.0, 1.0))
        val progress = DividendProgressCalculator.calculate(assets, emptyMap(), moneyFundToday)

        assertEquals(0, progress.receivedCount)
    }

    @Test
    fun `货币基金_多只持仓累加`() {
        val assets = listOf(
            moneyFundAsset("汇添富货币A", "519518", 10_000.0, 1.0),   // 日收益 1 元
            moneyFundAsset("长城收益宝A", "004972", 20_000.0, 1.0)    // 日收益 2 元
        )
        val progress = DividendProgressCalculator.calculate(assets, emptyMap(), moneyFundToday)

        assertEquals(1095.0, progress.yearProjected, 0.001)  // (1+2) × 365
        assertEquals(180.0, progress.yearReceived, 0.001)    // (1+2) × 60
    }

    @Test
    fun `货币基金_份额为零时不计入`() {
        val assets = listOf(moneyFundAsset("汇添富货币A", "519518", 0.0, 1.0))
        val progress = DividendProgressCalculator.calculate(assets, emptyMap(), moneyFundToday)

        assertEquals(0.0, progress.yearProjected, 0.001)
        assertEquals(0.0, progress.yearReceived, 0.001)
    }

    @Test
    fun `普通基金_没有万份收益时仍不计入收息进度`() {
        // 普通基金既无万份收益又无分红记录 → 与改之前行为完全一致（0）
        val assets = listOf(plainFund("某某混合", "000001", 1000.0))
        val progress = DividendProgressCalculator.calculate(assets, emptyMap(), moneyFundToday)

        assertEquals(0.0, progress.yearProjected, 0.001)
        assertEquals(0.0, progress.yearReceived, 0.001)
        assertFalse(progress.hasData)
    }

    @Test
    fun `货币基金_与现金分红资产混合时两者都计入`() {
        val assets = listOf(
            moneyFundAsset("汇添富货币A", "519518", 10_000.0, 1.0), // 预计 365 / 已收 60
            Asset(name = "长江电力", type = AssetType.STOCK, symbol = "600900", account = "默认", balance = 1000.0)
        )
        val records = mapOf("600900" to listOf(record("2026-01-15", 3.0)))

        val progress = DividendProgressCalculator.calculate(assets, records, moneyFundToday)

        // 股票：每十股 3 元 × 1000 ÷ 10 = 300（已到账，1 笔）
        // 货基：365 / 60
        assertEquals(665.0, progress.yearProjected, 0.001)
        assertEquals(360.0, progress.yearReceived, 0.001)   // 300 + 60
        assertEquals(1, progress.receivedCount)             // 只有股票那 1 笔
    }

    @Test
    fun `货币基金带今年现金分红记录时不双重计入`() {
        // 货基：10000 份、每万份收益 1.0 → 日收益 1.0 元；
        // moneyFundToday = 2026-03-01（当年第 60 天，平年 365 天）
        // 今年已收 = 1×60 = 60，今年预计 = 1×365 = 365。
        // 同时给它一条今年 6/15 除息、每十份 1.0 的现金记录（折合 1000 元）。
        // 修复前：现金循环会再 +1000 → 已收 1060 > 预计 365，违反不变量 #1「已收 ≤ 预计」；
        // 修复后：命中货基分支即跳过现金循环，已收 60 ≤ 预计 365。
        val fund = moneyFundAsset("某货基", "000001", 10_000.0, 1.0)
        val records = mapOf("000001" to listOf(record("2026-06-15", 1.0)))
        val progress = DividendProgressCalculator.calculate(
            assets = listOf(fund),
            recordsBySymbol = records,
            today = moneyFundToday
        )
        assertTrue(
            "货基带现金记录时不应双重计入：已收 ${progress.yearReceived} 应 ≤ 预计 ${progress.yearProjected}",
            progress.yearReceived <= progress.yearProjected
        )
    }

    // ===== 今年预计 = 自然年口径（分子分母同一把日历尺）=====
    //
    // 改之前分母是纯 TTM（滚动 12 个月），与按日历年统计的今年已收不同口径：
    // 进度条可能永远填不满，TTM 窗口横跨两年时还会算出「已收 > 预计」。
    // 现在：今年已宣告（除息日在今年）→ 按宣告金额合计；今年未宣告 → 退回 TTM。
    // 下面几个用例固定用 midYear（10/14）作「今天」，断言不随运行日期漂移。

    @Test
    fun `今年预计只含今年已宣告的分红不含去年那笔TTM记录`() {
        // 去年 11/20 那笔落在 TTM 窗口 [去年-10-14, 今年-10-14] 内：
        // 改之前按纯 TTM 它会被算进预计（5+3=8 元/十股 → 800）；
        // 现在分母是自然年，只有今年 4/10 宣告的那笔算数 → 300
        val assets = listOf(asset("长江电力", "600900", 1000.0))
        val records = mapOf(
            "600900" to listOf(
                record("${year - 1}-11-20", 5.0),
                record(dateIn(4, 10), 3.0)
            )
        )

        val progress = DividendProgressCalculator.calculate(assets, records, midYear)

        // 每十股 3 元 × 1000 股 ÷ 10 = 300，去年那笔的 500 不计入
        assertEquals(300.0, progress.yearProjected, 0.001)
    }

    @Test
    fun `今年无宣告时预计退回TTM而不是变成0`() {
        // 唯一一笔在去年 11/20（TTM 窗口内）：今年还没宣告 → 退回 TTM 预估，
        // 否则年初分母是 0，进度条显得空
        val assets = listOf(asset("长江电力", "600900", 1000.0))
        val records = mapOf(
            "600900" to listOf(record("${year - 1}-11-20", 5.0))
        )

        val progress = DividendProgressCalculator.calculate(assets, records, midYear)

        // TTM = 5 元/十股 → 5 / 10 × 1000 = 500
        assertEquals(500.0, progress.yearProjected, 0.001)
    }

    @Test
    fun `混合多标的时预计各走各的分支再累加`() {
        // 600900 今年有宣告 → 走自然年分支；000001 今年没有 → 走 TTM 退回分支
        val assets = listOf(
            asset("长江电力", "600900", 1000.0),
            asset("某红利ETF", "000001", 2000.0)
        )
        val records = mapOf(
            "600900" to listOf(record(dateIn(4, 10), 3.0)),       // 今年宣告 → 3/10×1000 = 300
            "000001" to listOf(record("${year - 1}-11-20", 5.0))  // 今年无宣告 → TTM 5/10×2000 = 1000
        )

        val progress = DividendProgressCalculator.calculate(assets, records, midYear)

        assertEquals(1300.0, progress.yearProjected, 0.001)
    }

    @Test
    fun `12月除息次年到账的分红计入今年预计但不计入今年已收`() {
        // 12/20 除息、次年 1/10 到账：宣告发生在今年 → 计入今年预计；
        // 钱还没到账 → 不计入今年已收（进度不到 100%，符合预期）
        val assets = listOf(asset("红利LOF", "sh510880", 1000.0))
        val records = mapOf(
            "sh510880" to listOf(
                record("$year-12-20", 2.0).copy(paymentDate = "${year + 1}-01-10")
            )
        )

        val progress = DividendProgressCalculator.calculate(assets, records, midYear)

        // 每十股 2 元 × 1000 份 ÷ 10 = 200
        assertEquals(200.0, progress.yearProjected, 0.001)
        // 12/20 还没到（今天 10/14）→ 未收，画进 12 月的「待到账」柱
        assertEquals(0.0, progress.yearReceived, 0.001)
        assertEquals(0, progress.receivedCount)
        assertEquals(0.0, progress.ratio, 0.001)
        assertEquals(200.0, progress.monthly[11].scheduled, 0.001)
        assertEquals(0.0, progress.monthly[0].received, 0.001)   // 次年 1 月到账 ≠ 今年 1 月
    }

    @Test
    fun `今年已宣告且全部到账时进度不会超额`() {
        // 今年宣告的两笔都已到账：已收 = 预计 = 500，分子不会超过分母
        // （改之前 TTM 横跨两年时这里会出现「已收 > 预计」）
        val assets = listOf(asset("长江电力", "600900", 1000.0))
        val records = mapOf(
            "600900" to listOf(
                record(dateIn(2, 10), 3.0).copy(paymentDate = dateIn(2, 20)),
                record(dateIn(5, 10), 2.0).copy(paymentDate = dateIn(5, 20))
            )
        )

        val progress = DividendProgressCalculator.calculate(assets, records, midYear)

        assertEquals(500.0, progress.yearProjected, 0.001)
        assertEquals(500.0, progress.yearReceived, 0.001)
        assertEquals(2, progress.receivedCount)
        assertEquals(1.0, progress.ratio, 0.001)
        assertEquals(0.0, progress.remaining, 0.001)
        assertTrue(progress.yearReceived <= progress.yearProjected + 0.001)
    }

    // ===== 跨年分红不再让「今年已收」反超「今年预计」（核心契约）=====
    //
    // 症状：除息在去年、发放日拖到今年的跨年分红，旧口径按发放日 → 只进分子（已收）、
    // 不进分母（预计按除息日）→ 仪表盘出现「已收 > 预计」并弹「请检查分红数据」。
    // 新口径分子分母都用除息日：已收集合恒为预计集合的子集。

    @Test
    fun `去年除息今年发放的跨年分红不计入今年已收且已收不超过预计`() {
        // 去年 12/20 除息、今年 1/10 发放：这笔按除息日属于**去年**，
        // 既不计入今年已收、也不画进今年的柱图。
        // 同标的今年 6/10 还有一笔已宣告 → 预计走**实额分支**（不是 TTM），
        // 跨年那笔不会漏进分母，于是已收 300 ≤ 预计 300。
        val assets = listOf(asset("红利LOF", "sh510880", 1000.0))
        val records = mapOf(
            "sh510880" to listOf(
                record("${year - 1}-12-20", 2.0).copy(paymentDate = "$year-01-10"), // 跨年那笔
                record(dateIn(6, 10), 3.0)                                          // 今年已宣告
            )
        )

        val progress = DividendProgressCalculator.calculate(assets, records, midYear)

        // 预计：只有今年除息那笔 3/10 × 1000 = 300（跨年那笔的 200 不在今年）
        assertEquals(300.0, progress.yearProjected, 0.001)
        // 已收：6/10 已过 → 300；跨年那笔的 200 不再混进来（旧口径会混 → 500 > 300）
        assertEquals(300.0, progress.yearReceived, 0.001)
        assertEquals(1, progress.receivedCount)
        // 核心契约：分子恒为分母的子集
        assertTrue(progress.yearReceived <= progress.yearProjected + 0.001)
        // 柱图：跨年那笔不画进今年任何一个月（尤其不是今年 1 月）
        assertEquals(0.0, progress.monthly[0].received, 0.001)
        assertEquals(0.0, progress.monthly[11].received, 0.001)
        assertEquals(300.0, progress.monthly[5].received, 0.001) // 6 月那笔
    }

    @Test
    fun `只有跨年分红时已收为0预计退回TTM也不会超额`() {
        // 极端情形：标的今年根本没宣告，只有那笔跨年分红。
        // 旧口径已收 200、预计走 TTM 也是 200（勉强不超额）；但只要 TTM 窗口
        // 再窄一点就会出现「已收 > 预计」。新口径已收恒为 0。
        val assets = listOf(asset("红利LOF", "sh510880", 1000.0))
        val records = mapOf(
            "sh510880" to listOf(
                record("${year - 1}-12-20", 2.0).copy(paymentDate = "$year-01-10")
            )
        )

        val progress = DividendProgressCalculator.calculate(assets, records, midYear)

        assertEquals(0.0, progress.yearReceived, 0.001)
        assertEquals(0, progress.receivedCount)
        // 今年无已宣告 → 退回 TTM：去年 12/20 落在 [去年-10-14, 今年-10-14] 内 → 200
        assertEquals(200.0, progress.yearProjected, 0.001)
        assertTrue(progress.yearReceived <= progress.yearProjected + 0.001)
        assertEquals(0.0, progress.ratio, 0.001)
    }

    // ===== 多币种折算（calc-P1-1 回归）=====
    //
    // 外币持仓（如美股/港币基金）的分红金额必须按标的币种换成人民币后再汇总，
    // 否则会把美元金额当人民币数值直接相加，钱数被严重低估。
    // 这里用默认汇率表 USD=7.25：每十股派 10 美元 × 100 股 ÷ 10 = 100 美元 → 折 725 人民币。

    @Test
    fun `外币持仓的分红金额按汇率折算成人民币后再汇总`() {
        ExchangeRateManager.resetForTesting()
        try {
            val usdAsset = Asset(
                name = "Apple",
                type = AssetType.STOCK,
                symbol = "AAPL",
                account = "美股",
                balance = 100.0,
                currency = "USD"
            )
            val records = mapOf("AAPL" to listOf(record(dateIn(1, 15), 10.0)))
            // 用固定的 midYear（10/14）作「今天」：dateIn(1,15) 必在其前，断言不随运行日期漂移
            val progress = DividendProgressCalculator.calculate(listOf(usdAsset), records, midYear)

            // 今年已宣告 → 预计走自然年分支；1/15 已过 → 已收同数。
            // 100 美元 × 7.25 = 725 人民币，而不是把 100 当人民币（少算 625）
            assertEquals(725.0, progress.yearProjected, 0.001)
            assertEquals(725.0, progress.yearReceived, 0.001)
            assertEquals(1, progress.receivedCount)
        } finally {
            ExchangeRateManager.resetForTesting()
        }
    }

    @Test
    fun `多币种与人民币持仓混合时各自换汇后加总`() {
        ExchangeRateManager.resetForTesting()
        try {
            val cnyAsset = asset("长江电力", "600900", 1000.0) // 每十股 3 元 → 300 人民币
            val usdAsset = Asset(
                name = "Apple", type = AssetType.STOCK, symbol = "AAPL",
                account = "美股", balance = 100.0, currency = "USD"
            ) // 每十股 10 美元 → 100 美元 × 7.25 = 725 人民币
            val records = mapOf(
                "600900" to listOf(record(dateIn(4, 10), 3.0)),
                "AAPL" to listOf(record(dateIn(5, 10), 10.0))
            )
            val progress = DividendProgressCalculator.calculate(listOf(cnyAsset, usdAsset), records, midYear)

            // 300 + 725 = 1025 人民币，而非 300 + 100 = 400（后者把美元当人民币）
            assertEquals(1025.0, progress.yearProjected, 0.001)
            assertEquals(1025.0, progress.yearReceived, 0.001)
            assertEquals(2, progress.receivedCount)
        } finally {
            ExchangeRateManager.resetForTesting()
        }
    }

    // ===== 归月数组下标越界防护（P2 回归）=====
    //
    // 根因：exDate.substring(5, 7) 解析出的 month 无范围校验，而 monthlyReceived /
    // monthlyScheduled 是 DoubleArray(13)（合法下标 0..12，槽 0 闲置）。
    // 上游三个源都不做月份语义校验（基金电子对账单只查 10 字符+年份、基金快照只查
    // 非空、东财分红详情 API 原样透传），QDII/银行理财 PDF 转 CSV 会引入
    // "<年>-13-01" / "<年>-00-15" 这类脏日期：month=13 → 数组越界
    // IndexOutOfBoundsException，炸掉 Dashboard/组合/日历/FIRE/设置四个消费方。
    // 修复：month 加 takeIf { it in 1..12 } 守卫，脏记录静默跳过（return@recordLoop）。

    @Test
    fun `分红记录月份为13的脏数据不会炸掉归月且被静默跳过`() {
        // "2026-13-01"：month=13。字符串比较下它恒大于任何真实"今天"
        // （"13" > "10"），修复前走 exDate > todayStr 分支 → monthlyScheduled[13]
        // 越界崩溃。修复后由 1..12 守卫挡掉，静默跳过。
        val assets = listOf(asset("长江电力", "600900", 1000.0))
        val records = mapOf(
            "600900" to listOf(
                record("$year-13-01", 5.0),   // 脏数据：月份 13
                record(dateIn(3, 10), 3.0)    // 合法记录作对照
            )
        )

        // 能走到这里即证明没抛 IndexOutOfBoundsException
        val progress = DividendProgressCalculator.calculate(assets, records, midYear)

        // 脏记录被跳过：已收只有 3 月那笔 300，笔数 1
        assertEquals(300.0, progress.yearReceived, 0.001)
        assertEquals(1, progress.receivedCount)
        assertEquals(300.0, progress.monthly[2].received, 0.001)
        // 脏记录不进任何月度槽（除 3 月那笔，其余月已收与待到账皆为 0）
        assertTrue(
            progress.monthly.filterIndexed { i, _ -> i != 2 }
                .all { it.received == 0.0 && it.scheduled == 0.0 }
        )
    }

    @Test
    fun `分红记录月份为00的脏数据不会污染归月数组`() {
        // "2026-00-15"：month=0。字符串比较下它恒小于年初（"00" < "01"）与任何
        // 真实今天，修复前侥幸两个分支都进不去；修复后由守卫显式跳过，
        // 绝不写进闲置槽 0（monthly 只暴露 1..12，槽 0 不可见也不该被写）。
        val assets = listOf(asset("长江电力", "600900", 1000.0))
        val records = mapOf("600900" to listOf(record("$year-00-15", 5.0)))

        val progress = DividendProgressCalculator.calculate(assets, records, midYear)

        assertEquals(0.0, progress.yearReceived, 0.001)
        assertEquals(0, progress.receivedCount)
        assertTrue(progress.monthly.all { it.received == 0.0 && it.scheduled == 0.0 })
    }

    @Test
    fun `守卫只挡脏月份_1月和12月边界记录仍正确归月`() {
        // 对照：takeIf { it in 1..12 } 不能误伤正常路径——取区间两端（1 月、12 月）
        // 各一笔合法记录，照旧归月、照旧计已收/待到账
        val assets = listOf(asset("红利LOF", "sh510880", 1000.0))
        val records = mapOf(
            "sh510880" to listOf(
                record(dateIn(1, 15), 1.0),
                record(dateIn(12, 20), 2.0)
            )
        )

        val progress = DividendProgressCalculator.calculate(assets, records, midYear)

        // 每十股 1 元 × 1000 ÷ 10 = 100（1 月，已过 midYear 10/14 → 已收）
        assertEquals(100.0, progress.yearReceived, 0.001)
        assertEquals(1, progress.receivedCount)
        assertEquals(100.0, progress.monthly[0].received, 0.001)
        assertEquals(0.0, progress.monthly[0].scheduled, 0.001)
        // 每十股 2 元 × 1000 ÷ 10 = 200（12 月，未到 → 待到账柱）
        assertEquals(0.0, progress.monthly[11].received, 0.001)
        assertEquals(200.0, progress.monthly[11].scheduled, 0.001)
    }

    // ===== 2027-01-01：月柱与年度数字对账 =====
    // 用户现场：今天 2027-01-01，收息进度「今年已除息 ¥2.78」，收息节奏「1 月已收 ¥0.73 ·
    // 待收 ¥21.87」，全年预计 ¥3716.11 而 12 根月柱加起来只有两百多。根因两条：
    // ① 银行存款利息只加进 yearReceived，不写月度柱（差额 2.05 就是 1 天的存款计提）；
    // ② 未宣告标的走 TTM 退回进 yearProjected，但月柱只画「今年已宣告记录」+ 货基。
    // 下面把两条都钉死，并断言两个恒等式：Σ received = yearReceived、Σ(received+scheduled) = yearProjected。

    @Test
    fun `银行存款利息按月按日拆入月柱_1月已收与已除息口径一致`() {
        // 2026-06-15 是当年第 166 天（平年 365 天）；10 万 × 3% = 3000/年 → 日均 3000/365
        val deposit = Asset(
            name = "定期存款",
            type = AssetType.BANK_DEPOSIT,
            symbol = null,
            account = "银行",
            balance = 100_000.0,
            interestRate = 3.0
        )
        val progress = DividendProgressCalculator.calculate(listOf(deposit), emptyMap(), today)
        val daily = 3000.0 / 365.0

        assertEquals(3000.0, progress.yearProjected, 1e-6)
        assertEquals(daily * 166, progress.yearReceived, 1e-6)
        // 每月按「当月已过天数 → received、剩余天数 → scheduled」拆
        assertEquals(daily * 31, progress.monthly[0].received, 1e-6)    // 1 月整月已过
        assertEquals(0.0, progress.monthly[0].scheduled, 1e-6)
        assertEquals(daily * 15, progress.monthly[5].received, 1e-6)    // 6 月过了 15 天
        assertEquals(daily * 15, progress.monthly[5].scheduled, 1e-6)   // 6 月剩 15 天
        assertEquals(daily * 31, progress.monthly[11].scheduled, 1e-6)  // 12 月整月未到
        // 存款不产生派息笔数、不产生下一笔
        assertEquals(0, progress.receivedCount)
        assertNull(progress.nextPayout)

        val monthly = progress.monthly
        assertEquals(progress.yearReceived, monthly.sumOf { it.received }, 1e-6)
        assertEquals(progress.yearProjected, monthly.sumOf { it.received + it.scheduled }, 1e-6)
    }

    @Test
    fun `未宣告标的按TTM历史除息月份排入待收_月柱合计等于今年预计`() {
        // 2026-06-15 的 TTM 窗口是 [2025-06-15, 2026-06-15]
        val assets = listOf(plainFund("某红利ETF", "000001", 2000.0))
        val records = mapOf(
            "000001" to listOf(
                record("2025-05-01", 99.0),  // 窗口外：不参与 TTM，也不该进月柱
                record("2025-07-10", 4.0),   // 窗口内 → 预估今年 7 月：4/10×2000 = 800
                record("2025-12-20", 6.0)    // 窗口内 → 预估今年 12 月：6/10×2000 = 1200
            )
        )

        val progress = DividendProgressCalculator.calculate(assets, records, today)

        // 今年未宣告 → 预计退回 TTM = (4+6)/10×2000 = 2000
        assertEquals(2000.0, progress.yearProjected, 1e-6)
        // 预估部分不是平均摊平，而是按历史除息月份排进 7 月与 12 月的待收（light 柱）
        assertEquals(800.0, progress.monthly[6].scheduled, 1e-6)
        assertEquals(1200.0, progress.monthly[11].scheduled, 1e-6)
        assertTrue(progress.monthly.all { it.received == 0.0 })
        assertEquals(progress.yearProjected, progress.monthly.sumOf { it.received + it.scheduled }, 1e-6)
    }

    @Test
    fun `混合持仓_存款货基已宣告TTM四类月柱合计与已收预计双双对账`() {
        val assets = listOf(
            asset("长江电力", "600900", 1000.0),
            plainFund("某红利ETF", "000001", 2000.0),
            moneyFundAsset("汇添富货币A", "519518", 10_000.0, 1.0),
            Asset(
                name = "定期存款",
                type = AssetType.BANK_DEPOSIT,
                symbol = null,
                account = "银行",
                balance = 100_000.0,
                interestRate = 3.0
            )
        )
        val records = mapOf(
            // 今年已宣告：3/10 已除息 300、9/15 未到 200（预计 500）
            "600900" to listOf(record(dateIn(3, 10), 3.0), record(dateIn(9, 15), 2.0)),
            // 今年未宣告 → TTM (4+6)/10×2000 = 2000，排进 7 月 800 / 12 月 1200
            "000001" to listOf(record("2025-07-10", 4.0), record("2025-12-20", 6.0))
        )

        val progress = DividendProgressCalculator.calculate(assets, records, today)

        // 全年预计 = 500 + 2000 + 货基 365 + 存款 3000 = 5865
        assertEquals(5865.0, progress.yearProjected, 1e-6)
        // 今年已收 = 股票 300 + 货基 166 + 存款 3000×166/365
        assertEquals(300.0 + 166.0 + 3000.0 * 166 / 365, progress.yearReceived, 1e-6)

        val monthly = progress.monthly
        assertEquals("月柱已除息合计必须等于今年已除息", progress.yearReceived, monthly.sumOf { it.received }, 1e-6)
        assertEquals("月柱合计必须等于今年预计", progress.yearProjected, monthly.sumOf { it.received + it.scheduled }, 1e-6)
        // 各月都应有数字（存款与货基按日铺满全年，不再出现只剩两百多的现象）
        assertTrue(monthly.all { it.received + it.scheduled > 0.0 })
        // 7 月为未来月：TTM 预估 800 + 货基 7 月 31 天 + 存款 7 月 31 天，全部进待收
        assertTrue("7 月待收应含 TTM 预估 800：${monthly[6]}", monthly[6].scheduled >= 800.0)
        assertEquals("7 月尚未到，不应计入已除息", 0.0, monthly[6].received, 1e-6)
    }
}
