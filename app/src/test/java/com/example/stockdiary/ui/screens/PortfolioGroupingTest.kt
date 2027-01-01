package com.example.stockdiary.ui.screens

import com.example.stockdiary.data.prefs.SortOrder
import com.example.stockdiary.database.Asset
import com.example.stockdiary.database.AssetType
import com.example.stockdiary.data.price.ExchangeRateManager
import com.example.stockdiary.utils.PortfolioTotals
import com.example.stockdiary.utils.totalValueCny
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * 持仓页一级分组与组间排序的回归。
 *
 * 两个真机问题：
 * 1. 「银行存款」没有代码，被旧的 symbol 形态判定静默归进「其他」；
 * 2. 「金额↓」只排组内资产、组头仍按固定顺序输出，于是其他 ¥71616 排在加密 ¥1106 之后。
 *
 * 这里只测纯函数（不渲染 Compose），钉死「存款按类型归组」与「组间按本币总额排序」。
 */
class PortfolioGroupingTest {

    @Before
    fun setUp() {
        // 汇率钉成默认表（USD=7.25），跨机器断言可算
        ExchangeRateManager.resetForTesting()
    }

    @After
    fun tearDown() {
        ExchangeRateManager.resetForTesting()
    }

    private fun asset(
        id: Long,
        name: String,
        type: AssetType,
        balance: Double,
        symbol: String? = null,
        currency: String = "CNY",
        purchasePrice: Double = 1.0,
        account: String = "测试账户"
    ) = Asset(
        id = id,
        name = name,
        type = type,
        symbol = symbol,
        account = account,
        balance = balance,
        purchasePrice = purchasePrice,
        currency = currency
    )

    /** 币安加密持仓：symbol 是交易对形态，抵押/借币行带 `#collateral` / `#loan` 后缀 */
    private fun crypto(
        id: Long,
        symbol: String,
        balance: Double,
        price: Double? = 1.0,
        account: String = "币安",
        currency: String = "USD"
    ) = Asset(
        id = id,
        name = symbol.substringBefore('#').removeSuffix("USDT"),
        type = AssetType.CRYPTO,
        symbol = symbol,
        account = account,
        balance = balance,
        purchasePrice = price ?: 1.0,
        currentPrice = price,
        currency = currency
    )

    @Test
    fun `银行存款即使没有代码也归入存款分组`() {
        val deposit = asset(1, "三方", AssetType.BANK_DEPOSIT, balance = 71616.93)

        assertEquals(HoldingsMarket.DEPOSIT, marketOf(deposit))
        assertEquals("银行存款", HoldingsMarket.DEPOSIT.label)
    }

    @Test
    fun `非存款的空白代码仍然归入其他`() {
        val anonymous = asset(2, "手工资产", AssetType.STOCK, balance = 100.0)

        assertEquals(HoldingsMarket.OTHER, marketOf(anonymous))
    }

    @Test
    fun `金额降序按分组本币总额排序_其他不再垫底`() {
        val assets = listOf(
            asset(1, "场外基金", AssetType.FUND, balance = 100954.76, symbol = "fund_000001"),
            asset(2, "场内股票", AssetType.STOCK, balance = 97078.43, symbol = "sh600000"),
            asset(3, "加密货币", AssetType.CRYPTO, balance = 1106.30, symbol = "BTCUSDT"),
            asset(4, "三方", AssetType.BANK_DEPOSIT, balance = 71616.93),
            asset(5, "零星资产", AssetType.STOCK, balance = 500.0)
        )

        val groups = groupAssets(assets, SortOrder.BY_VALUE_DESC)

        assertEquals(
            listOf(
                HoldingsMarket.OTC,
                HoldingsMarket.EXCHANGE,
                HoldingsMarket.DEPOSIT,
                HoldingsMarket.CRYPTO,
                HoldingsMarket.OTHER
            ),
            groups.map { it.market }
        )
        assertEquals(
            "组总额必须等于组内资产本币值之和",
            assets.filter { marketOf(it) == HoldingsMarket.DEPOSIT }.sumOf { it.totalValueCny },
            groups.first { it.market == HoldingsMarket.DEPOSIT }.totalValue,
            0.0001
        )
    }

    @Test
    fun `金额升序与降序严格相反`() {
        val assets = listOf(
            asset(1, "场外基金", AssetType.FUND, balance = 1000.0, symbol = "fund_000001"),
            asset(2, "场内股票", AssetType.STOCK, balance = 5000.0, symbol = "sh600000"),
            asset(3, "三方", AssetType.BANK_DEPOSIT, balance = 3000.0)
        )

        assertEquals(
            listOf(HoldingsMarket.OTC, HoldingsMarket.DEPOSIT, HoldingsMarket.EXCHANGE),
            groupAssets(assets, SortOrder.BY_VALUE_ASC).map { it.market }
        )
        assertEquals(
            listOf(HoldingsMarket.EXCHANGE, HoldingsMarket.DEPOSIT, HoldingsMarket.OTC),
            groupAssets(assets, SortOrder.BY_VALUE_DESC).map { it.market }
        )
    }

    @Test
    fun `按类型排序保持固定展示顺序_存款在加密货币之后其他之前`() {
        val assets = listOf(
            asset(1, "场外基金", AssetType.FUND, balance = 1000.0, symbol = "fund_000001"),
            asset(2, "三方", AssetType.BANK_DEPOSIT, balance = 3000.0),
            asset(3, "加密货币", AssetType.CRYPTO, balance = 100.0, symbol = "BTCUSDT"),
            asset(4, "场内股票", AssetType.STOCK, balance = 5000.0, symbol = "sh600000"),
            asset(5, "零星资产", AssetType.STOCK, balance = 500.0)
        )

        assertEquals(
            listOf(
                HoldingsMarket.OTC,
                HoldingsMarket.EXCHANGE,
                HoldingsMarket.CRYPTO,
                HoldingsMarket.DEPOSIT,
                HoldingsMarket.OTHER
            ),
            groupAssets(assets, SortOrder.BY_TYPE).map { it.market }
        )
    }

    @Test
    fun `组间金额排序使用汇率换算后的本币值`() {
        val usdRate = ExchangeRateManager.getRate("USD")
        assertTrue("默认汇率表必须有 USD", usdRate > 0.0)
        // 美元资产原值 100（小于人民币 699），换算后大于 699；只有按本币值排才会排在前面
        val cnyBalance = (100.0 * usdRate - 1.0).coerceAtLeast(0.0)
        val assets = listOf(
            asset(
                id = 1,
                name = "美元加密",
                type = AssetType.CRYPTO,
                balance = 100.0,
                symbol = "BTCUSDT",
                currency = "USD"
            ),
            asset(2, "人民币存款", AssetType.BANK_DEPOSIT, balance = cnyBalance)
        )

        assertEquals(
            listOf(HoldingsMarket.CRYPTO, HoldingsMarket.DEPOSIT),
            groupAssets(assets, SortOrder.BY_VALUE_DESC).map { it.market }
        )
        assertEquals(
            listOf(HoldingsMarket.DEPOSIT, HoldingsMarket.CRYPTO),
            groupAssets(assets, SortOrder.BY_VALUE_ASC).map { it.market }
        )
    }

    // ---- 抵押行合并（2026-12-13）：同一枚币的「抵押」与「未抵押」在列表上合成一行 ----

    @Test
    fun `同币种抵押行并入普通行_数量相加且只留一行`() {
        val spot = crypto(1, "USDT", balance = 4.28)
        val collateral = crypto(2, "USDT#collateral", balance = 322.55)

        val merged = mergeLoanCollateralHoldings(listOf(spot, collateral))

        assertEquals(1, merged.assets.size)
        val row = merged.assets.single()
        // 保留普通行（id 不变，点进详情仍是同一条持仓），数量取两行之和
        assertEquals(1L, row.id)
        assertEquals("USDT", row.symbol)
        assertEquals(326.83, row.balance, 1e-9)
        // 勾选/删除要能展开回两条库内记录
        assertEquals(listOf(1L, 2L), merged.idsOf(1L))
    }

    @Test
    fun `抵押行排在普通行之前也合并成一行`() {
        val collateral = crypto(2, "PAXGUSDT#collateral", balance = 0.0001)
        val spot = crypto(1, "PAXGUSDT", balance = 0.0025)

        val merged = mergeLoanCollateralHoldings(listOf(collateral, spot))

        assertEquals(1, merged.assets.size)
        assertEquals(1L, merged.assets.single().id)
        assertEquals(0.0026, merged.assets.single().balance, 1e-12)
    }

    @Test
    fun `合并后市值等于两行之和_总资产与净资产口径不变`() {
        val spot = crypto(1, "PAXGUSDT", balance = 0.00247, price = 24778.409565)
        val collateral = crypto(2, "PAXGUSDT#collateral", balance = 0.0001, price = 24778.409565)
        val raw = listOf(spot, collateral)

        val mergedAssets = mergeLoanCollateralHoldings(raw).assets
        val rawTotals = PortfolioTotals.of(raw)
        val mergedTotals = PortfolioTotals.of(mergedAssets)

        assertEquals(raw.sumOf { it.totalValueCny }, mergedAssets.sumOf { it.totalValueCny }, 1e-6)
        assertEquals(rawTotals.totalAssets, mergedTotals.totalAssets, 1e-6)
        assertEquals(rawTotals.totalLiabilities, mergedTotals.totalLiabilities, 1e-9)
        assertEquals(rawTotals.netAssets, mergedTotals.netAssets, 1e-6)
    }

    @Test
    fun `库里只有抵押行时独立成行且剥掉后缀`() {
        val merged = mergeLoanCollateralHoldings(
            listOf(crypto(3, "XAUTUSDT#collateral", balance = 0.01, price = 24784.89062))
        )

        assertEquals(1, merged.assets.size)
        // 后缀剥掉后不再触发「抵押」标签；数量与市值不变
        assertEquals("XAUTUSDT", merged.assets.single().symbol)
        assertEquals(0.01, merged.assets.single().balance, 1e-12)
        assertEquals(listOf(3L), merged.idsOf(3L))
    }

    @Test
    fun `不同账户的同一交易对不合并`() {
        val spot = crypto(1, "USDT", balance = 1.0, account = "币安")
        val collateral = crypto(2, "USDT#collateral", balance = 2.0, account = "另一个平台")

        assertEquals(2, mergeLoanCollateralHoldings(listOf(spot, collateral)).assets.size)
    }

    @Test
    fun `借币负债行不参与抵押合并_仍按负债口径`() {
        val spot = crypto(1, "USDT", balance = 4.28)
        val debt = crypto(2, "USDT#loan", balance = -50.80033811)
        val collateral = crypto(3, "USDT#collateral", balance = 322.55)

        val merged = mergeLoanCollateralHoldings(listOf(spot, debt, collateral))

        assertEquals(listOf("USDT", "USDT#loan"), merged.assets.map { it.symbol })
        assertEquals(326.83, merged.assets.first().balance, 1e-9)
        // 负债符号与负债数额都原样保留，净资产仍按「资产 − 欠币」算
        assertTrue(merged.assets[1].isDebt)
        assertEquals(-50.80033811, merged.assets[1].balance, 1e-9)
    }
}
