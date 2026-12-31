package com.example.stockdiary.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 标普500 代理权重 csv 解析回归。
 *
 * 样本按 2026-12-20 实测的 IVV `latest-holdings.csv` 裁剪：9 行元数据、`Type`/`Market Weight`
 * 列、双类股、`-` 权重重复行、带空格类别股、现金 / STIF / E-mini 行与尾部免责声明都在里面。
 */
class Sp500HoldingsCsvParserTest {

    private val sample = """
        iShares Core S&P 500 ETF
        Fund Holdings as of,"Dec 18, 2026"
        Inception Date,"May 15, 2000"
        Shares Outstanding,"1,172,300,000.00"
        Stock,"-"
        Bond,"-"
        Cash,"-"
        Other,"-"

        Ticker,Name,Type,Sector,Asset Class,Market Value,Notional Value,Quantity,Price,Location,Exchange,Currency,FX Rate,Market Currency,Accrual Date,Notional Weight,Market Weight
        "AAPL","APPLE","EQUITY","Information Technology","Equity","67,516,666,588.64","67,516,666,588.64","199,895,389.00","337.76","United States","NASDAQ","USD","1.00","USD","-","7.78","7.79"
        "GOOGL","ALPHABET CLASS A","EQUITY","Communication","Equity","1","1","1","1","United States","NASDAQ","USD","1.00","USD","-","2.65","2.64"
        "GOOG","ALPHABET CLASS C","EQUITY","Communication","Equity","1","1","1","1","United States","NASDAQ","USD","1.00","USD","-","2.20","2.19"
        "BRK B","BERKSHIRE HATHAWAY INC CLASS B","EQUITY","Financials","Equity","1","1","1","1","United States","NYSE","USD","1.00","USD","-","1.70","1.69"
        "FOXA","FOX CLASS A","EQUITY","Communication","Equity","1","1","1","1","United States","NASDAQ","USD","1.00","USD","-","0.05","0.04"
        "FOX","FOX CLASS B","EQUITY","Communication","Equity","1","1","1","1","United States","NASDAQ","USD","1.00","USD","-","0.02","0.01"
        "NWSA","NEWS CLASS A","EQUITY","Communication","Equity","1","1","1","1","United States","NASDAQ","USD","1.00","USD","-","0.02","0.01"
        "NWS","NEWS CLASS B","EQUITY","Communication","Equity","1","1","1","1","United States","NASDAQ","USD","1.00","USD","-","0.02","0.01"
        "BF B","BROWN FORMAN CLASS B","EQUITY","Consumer Staples","Equity","1","1","1","1","United States","NYSE","USD","1.00","USD","-","0.02","0.01"
        "SYY","SYSCO HOLDINGS","EQUITY","Consumer Staples","Equity","1","1","1","1","United States","NYSE","USD","1.00","USD","-","0.06","0.06"
        "SYY","SYSCO HOLDINGS","EQUITY","Consumer Staples","Equity","1","1","1","1","United States","NYSE","USD","1.00","USD","-","-","-"
        "HOLX","HOLOGIC INC","EQUITY","Health Care","Equity","1","1","1","1","United States","NO MARKET","USD","1.00","USD","-","-","-"
        "CASH","CASH","CASH","Cash and/or Derivatives","Cash","1","1","1","1","United States","-","USD","1.00","USD","-","0.13","0.13"
        "MMF","STIF","CASH","Cash and/or Derivatives","Cash","1","1","1","1","United States","-","USD","1.00","USD","-","0.05","0.05"
        "EMINI","E-MINI FUTURE","FUTURE","-","Derivative","1","1","1","1","United States","-","USD","1.00","USD","-","0.02","0.02"
        This information should not be relied upon as research, investment advice, or a recommendation.
    """.trimIndent()

    @Test
    fun `只取EQUITY且权重只用MarketWeight并过滤脏行`() {
        val table = Sp500HoldingsCsvParser.parse(sample)!!

        assertEquals("2026-12-18", table.asOfDate)
        // AAPL 用 Market Weight 7.79（不是 Notional Weight 7.78）
        assertEquals(7.79, table.holdings.first { it.ticker == "AAPL" }.weightPercent, 1e-9)
        // 现金 / STIF / E-mini / 权证与权重为 `-` 的 HOLX / SYY 重复行都不得出现
        val tickers = table.holdings.map { it.ticker }.toSet()
        assertTrue(
            tickers.containsAll(
                setOf(
                    "AAPL", "GOOGL", "GOOG", "BRK.B", "BF.B",
                    "FOXA", "FOX", "NWSA", "NWS", "SYY"
                )
            )
        )
        assertTrue(tickers.none { it == "CASH" || it == "MMF" || it == "EMINI" || it == "HOLX" })
        // SYY 只保留数值那条（0.06），不能把 `-` 行算进去也不能重复
        assertEquals(1, table.holdings.count { it.ticker == "SYY" })
        assertEquals(0.06, table.holdings.first { it.ticker == "SYY" }.weightPercent, 1e-9)
        // 带空格的类别股归一成点分 ticker（BRK B→BRK.B、BF B→BF.B），不再丢弃
        assertEquals(1.69, table.holdings.first { it.ticker == "BRK.B" }.weightPercent, 1e-9)
        assertEquals(0.01, table.holdings.first { it.ticker == "BF.B" }.weightPercent, 1e-9)
        assertEquals(0, table.droppedTickerCount)
        // 权重合计是真实值（含类别股），不假设 100
        assertEquals(14.45, table.totalWeightPercent, 1e-9)
        // 降序输出，页面直接 take(20)
        val weights = table.holdings.map { it.weightPercent }
        assertEquals(weights.sortedDescending(), weights)
    }

    @Test
    fun `表头列序变化时按表头文字定位仍能解析`() {
        val reordered = """
            Fund Holdings as of,"Dec 18, 2026"
            Market Weight,Type,Ticker,Name,Notional Weight
            "7.79","EQUITY","AAPL","APPLE","9.99"
            "2.64","EQUITY","GOOGL","ALPHABET CLASS A","3.33"
        """.trimIndent()

        val table = Sp500HoldingsCsvParser.parse(reordered)!!
        assertEquals(2, table.holdings.size)
        assertEquals(7.79, table.holdings.first().weightPercent, 1e-9)
        assertEquals(10.43, table.totalWeightPercent, 1e-9)
    }

    @Test
    fun `权重合计超过一百按解析失败处理_不允许覆盖率超100`() {
        val inflated = """
            Fund Holdings as of,"Dec 18, 2026"
            Ticker,Name,Type,Market Weight
            "A","A CORP","EQUITY","60.00"
            "B","B CORP","EQUITY","60.00"
        """.trimIndent()

        assertNull(Sp500HoldingsCsvParser.parse(inflated))
    }

    @Test
    fun `缺表头或缺asOf时返回null而不是空表`() {
        assertNull(Sp500HoldingsCsvParser.parse(""))
        assertNull(Sp500HoldingsCsvParser.parse("Ticker,Name\n\"AAPL\",\"APPLE\""))

        val noAsOf = """
            Ticker,Name,Type,Market Weight
            "AAPL","APPLE","EQUITY","7.79"
        """.trimIndent()
        assertNull(Sp500HoldingsCsvParser.parse(noAsOf))
    }

    @Test
    fun `只有带空格类别股时也能解析成点分ticker`() {
        val onlySpaced = """
            Fund Holdings as of,"Dec 18, 2026"
            Ticker,Name,Type,Market Weight
            "BRK B","BERKSHIRE","EQUITY","1.69"
        """.trimIndent()
        val table = Sp500HoldingsCsvParser.parse(onlySpaced)!!
        assertEquals(listOf("BRK.B"), table.holdings.map { it.ticker })
        assertEquals(1.69, table.totalWeightPercent, 1e-9)
        assertEquals(0, table.droppedTickerCount)
    }

    @Test
    fun `无法识别形态的ticker丢弃并计数_只剩非法行时返回null`() {
        val mixed = """
            Fund Holdings as of,"Dec 18, 2026"
            Ticker,Name,Type,Market Weight
            "AAPL","APPLE","EQUITY","7.79"
            "AB CD","BAD CLASS","EQUITY","1.00"
            "TOOLONGTICKER","TOO LONG BASE","EQUITY","1.00"
        """.trimIndent()
        val table = Sp500HoldingsCsvParser.parse(mixed)!!
        assertEquals(listOf("AAPL"), table.holdings.map { it.ticker })
        assertEquals(2, table.droppedTickerCount)
        assertEquals(7.79, table.totalWeightPercent, 1e-9)

        val onlyInvalid = """
            Fund Holdings as of,"Dec 18, 2026"
            Ticker,Name,Type,Market Weight
            "AB CD","BAD CLASS","EQUITY","1.00"
        """.trimIndent()
        assertNull(Sp500HoldingsCsvParser.parse(onlyInvalid))
    }
}
