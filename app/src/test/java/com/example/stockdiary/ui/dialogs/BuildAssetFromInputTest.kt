package com.example.stockdiary.ui.dialogs

import com.example.stockdiary.database.AssetType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * buildAssetFromInput 是从 AddAssetDialog 里抽出来的纯函数：
 * 把表单字符串 + 查到的行情价 变成 Asset。对话框不该有业务逻辑，
 * 全部收敛到这里，因而可以在 JVM 上直接测，不需要 Robolectric。
 */
class BuildAssetFromInputTest {

    private fun build(
        type: AssetType,
        name: String = "测试资产",
        symbol: String = "",
        account: String = "招商证券",
        balance: String = "100",
        purchasePrice: String = "",
        interestRate: String = "",
        notes: String = "",
        currency: String = "CNY",
        dueDate: String? = null,
        fundPrice: Double? = null,
        stockPrice: Double? = null,
        fundQuoteHit: Boolean = false,
        stockQuoteHit: Boolean = false,
        preserveSelectedType: Boolean = false
    ) = buildAssetFromInput(
        selectedType = type,
        name = name,
        symbol = symbol,
        account = account,
        balance = balance,
        purchasePrice = purchasePrice,
        interestRate = interestRate,
        notes = notes,
        fundPrice = fundPrice,
        stockPrice = stockPrice,
        currency = currency,
        dueDate = dueDate,
        fundQuoteHit = fundQuoteHit,
        stockQuoteHit = stockQuoteHit,
        preserveSelectedType = preserveSelectedType
    )

    @Test
    fun 股票代码会被规范化并带市场前缀() {
        val asset = build(AssetType.STOCK, symbol = "600519")
        assertEquals("sh600519", asset.symbol)
    }

    @Test
    fun 美股代码会归一成us前缀大写形态() {
        val asset = build(AssetType.STOCK, symbol = "spy")
        assertEquals("usSPY", asset.symbol)
    }

    @Test
    fun 基金代码会被规范化() {
        val asset = build(AssetType.FUND, symbol = "515080")
        assertEquals("sh515080", asset.symbol)
    }

    @Test
    fun 带市场前缀的可转债落STOCK且保持sz前缀() {
        val asset = build(AssetType.STOCK, symbol = "sz127110")
        assertEquals(AssetType.STOCK, asset.type)
        assertEquals("sz127110", asset.symbol)
    }

    @Test
    fun 纯数字深市可转债落STOCK并补sz前缀() {
        // 梦瑶手输 127110（不带 sz 前缀）时必须存成股票，否则走基金源永远取不到价
        listOf("127110", "123456", "128456").forEach { code ->
            val asset = build(AssetType.STOCK, symbol = code, stockPrice = 12.34)
            assertEquals(code, AssetType.STOCK, asset.type)
            assertEquals(code, "sz$code", asset.symbol)
            assertEquals(code, 12.34, asset.currentPrice!!, 0.0)
        }
    }

    @Test
    fun 纯数字场外基金仍落FUND加fund前缀() {
        // 39564cbd 钉住的三只真基金不能因为新增可转债类别而回归
        listOf("110022", "100038", "121003").forEach { code ->
            val asset = build(AssetType.STOCK, symbol = code)
            assertEquals(code, AssetType.FUND, asset.type)
            assertEquals(code, "fund_$code", asset.symbol)
        }
    }

    @Test
    fun 沪市转债纯数字仍是已知限制_按老规则落FUND() {
        // 110059 与真基金 110022 同段，纯数字分不开；只认 sh110059。
        // 这是刻意保留的边界，不能在录入侧放行。
        val asset = build(AssetType.STOCK, symbol = "110059")
        assertEquals(AssetType.FUND, asset.type)
        assertEquals("fund_110059", asset.symbol)
        assertEquals("sh110059", build(AssetType.STOCK, symbol = "sh110059").symbol)
    }

    @Test
    fun 非股票基金类型不规范化代码() {
        // 虚拟货币的代码是 BTC 之类，走 StockCodeManager 会变成空串/错值，因此跳过
        val asset = build(AssetType.CRYPTO, symbol = "BTC")
        assertEquals("BTC", asset.symbol)
    }

    @Test
    fun 空白代码落成null而不是空串() {
        val asset = build(AssetType.STOCK, symbol = "   ")
        assertNull(asset.symbol)
    }

    @Test
    fun 银行存款单价恒为1且保留利率() {
        val asset = build(
            AssetType.BANK_DEPOSIT,
            name = "三年定存",
            balance = "50000",
            interestRate = "2.75"
        )
        assertEquals(1.0, asset.purchasePrice, 0.0)
        assertEquals(1.0, asset.currentPrice!!, 0.0)
        assertEquals(2.75, asset.interestRate!!, 0.0)
        // 存款市值直接等于本金，不能被单价放大
        assertEquals(50000.0, asset.totalValue, 0.0)
    }

    @Test
    fun 非存款类型的利率恒为null() {
        val asset = build(AssetType.STOCK, interestRate = "3.5")
        assertNull(asset.interestRate)
    }

    @Test
    fun 贷款利率会保留_不再恒为null() {
        // 一一对应改造：利率从「仅存款」扩展到「存款 + 贷款」
        val asset = build(AssetType.LOAN, name = "房贷", balance = "120000", interestRate = "4.2")
        assertEquals(4.2, asset.interestRate!!, 0.0)
    }

    @Test
    fun 币种按传入写入_默认CNY() {
        assertEquals("CNY", build(AssetType.STOCK, symbol = "600519").currency)
        assertEquals("USD", build(AssetType.CRYPTO, symbol = "BTC", currency = "USD").currency)
    }

    @Test
    fun 到期日写入_空白落null() {
        assertEquals("2027-01-01", build(AssetType.LOAN, name = "房贷", balance = "1000", dueDate = "2027-01-01").dueDate)
        assertNull(build(AssetType.LOAN, name = "房贷", balance = "1000", dueDate = "   ").dueDate)
        assertNull(build(AssetType.LOAN, name = "房贷", balance = "1000").dueDate)
    }

    @Test
    fun 有基金行情时优先用基金价() {
        val asset = build(AssetType.FUND, fundPrice = 1.23, stockPrice = 9.99, purchasePrice = "5.0")
        assertEquals(1.23, asset.currentPrice!!, 0.0)
    }

    @Test
    fun 无基金行情时退回股票行情() {
        val asset = build(AssetType.STOCK, fundPrice = null, stockPrice = 9.99, purchasePrice = "5.0")
        assertEquals(9.99, asset.currentPrice!!, 0.0)
    }

    @Test
    fun 无行情时当前价回落到手填的参考单价() {
        // purchasePrice 的定位就是「无行情时的市值估算兜底」，所以这里不该是 null
        val asset = build(AssetType.STOCK, purchasePrice = "5.0")
        assertEquals(5.0, asset.currentPrice!!, 0.0)
        assertEquals(5.0, asset.purchasePrice, 0.0)
        assertEquals(500.0, asset.totalValue, 0.0)
    }

    @Test
    fun 既无行情也没手填单价时当前价为空_市值按0计() {
        val asset = build(AssetType.STOCK, purchasePrice = "")
        assertNull(asset.currentPrice)
        assertEquals(0.0, asset.purchasePrice, 0.0)
        assertEquals(0.0, asset.totalValue, 0.0)
    }

    @Test
    fun 非法数量与单价回落为0() {
        val asset = build(AssetType.STOCK, balance = "abc", purchasePrice = "不是数字")
        assertEquals(0.0, asset.balance, 0.0)
        assertEquals(0.0, asset.purchasePrice, 0.0)
    }

    @Test
    fun 空白备注落成null() {
        assertEquals("有内容", build(AssetType.STOCK, notes = "有内容").notes)
        assertNull(build(AssetType.STOCK, notes = "   ").notes)
    }

    @Test(expected = IllegalArgumentException::class)
    fun 空名称直接拒绝() {
        build(AssetType.STOCK, name = "  ")
    }

    @Test(expected = IllegalArgumentException::class)
    fun 负数量直接拒绝() {
        build(AssetType.STOCK, balance = "-1")
    }

    @Test(expected = IllegalArgumentException::class)
    fun 负参考单价直接拒绝() {
        build(AssetType.STOCK, purchasePrice = "-3")
    }

    @Test
    fun 证券类型填基金号段会被校正为FUND类型() {
        // 手选「证券」却填场外基金号段，buildAssetFromInput 校正为 FUND，与「证券」chip 涵盖一致（#7）
        val asset = build(AssetType.STOCK, symbol = "007467")
        assertEquals(AssetType.FUND, asset.type)
        assertEquals("fund_007467", asset.symbol)
    }

    @Test
    fun 股票段代码只有基金源命中时纠为FUND_003537场景() {
        // 003537 招商招利宝货币 A 落在深市股票 000-003 段，号段判 STOCK；
        // 基金源明确查到、股票源没查到 → 纠为 FUND，symbol 落成 fund_003537
        val asset = build(
            AssetType.STOCK, symbol = "003537",
            fundQuoteHit = true, stockQuoteHit = false,
            fundPrice = 1.0
        )
        assertEquals(AssetType.FUND, asset.type)
        assertEquals("fund_003537", asset.symbol)
    }

    @Test
    fun 股票段代码双源都命中时维持STOCK_000001平安银行() {
        // 000001 既是平安银行（股票）也是华夏成长（基金），双命中无法自动区分，
        // 维持号段判定为股票，避免把真股票误判成基金
        val asset = build(
            AssetType.STOCK, symbol = "000001",
            fundQuoteHit = true, stockQuoteHit = true
        )
        assertEquals(AssetType.STOCK, asset.type)
        assertEquals("sz000001", asset.symbol)
    }

    @Test
    fun 股票段代码都没命中时维持STOCK_号段兜底() {
        // 网络失败/都没查到 → 回落号段判定，行为与改动前一致
        val asset = build(
            AssetType.STOCK, symbol = "003537",
            fundQuoteHit = false, stockQuoteHit = false
        )
        assertEquals(AssetType.STOCK, asset.type)
        assertEquals("sz003537", asset.symbol)
    }

    @Test
    fun 只有股票源命中时维持STOCK_不误纠() {
        val asset = build(
            AssetType.STOCK, symbol = "600519",
            fundQuoteHit = false, stockQuoteHit = true
        )
        assertEquals(AssetType.STOCK, asset.type)
        assertEquals("sh600519", asset.symbol)
    }

    @Test
    fun 撞码且双源都没查到时保持用户已选类型与规范形态() {
        // 两个源都没命中：类型以用户选择为准，代码按所选类型落规范形态，
        // 不再按号段把 STOCK 悄悄改成 FUND（或反向）。
        val asBond = build(
            AssetType.STOCK, symbol = "110059", preserveSelectedType = true
        )
        assertEquals(AssetType.STOCK, asBond.type)
        assertEquals("沪市转债权段应补 sh 前缀", "sh110059", asBond.symbol)

        val szBond = build(
            AssetType.STOCK, symbol = "127110", preserveSelectedType = true
        )
        assertEquals(AssetType.STOCK, szBond.type)
        assertEquals("sz127110", szBond.symbol)

        val asFund = build(
            AssetType.FUND, symbol = "110022", preserveSelectedType = true
        )
        assertEquals(AssetType.FUND, asFund.type)
        assertEquals("fund_110022", asFund.symbol)
    }

    @Test
    fun 非撞码代码不受preserveSelectedType影响_仍按号段纠偏() {
        val asset = build(
            AssetType.STOCK, symbol = "007467", preserveSelectedType = true
        )
        assertEquals("007467 不是 6 位转债权段，仍按基金号段纠成 FUND", AssetType.FUND, asset.type)
        assertEquals("fund_007467", asset.symbol)
    }

    @Test
    fun 加密货币负余额可正常构造_借币场景() {
        // 币安借币/欠币是合法负余额，构造不应抛异常（#12）
        val asset = build(AssetType.CRYPTO, name = "借币", symbol = "USDT", balance = "-100")
        assertEquals(-100.0, asset.balance, 0.0)
    }

    @Test
    fun 名称账户备注会被trim() {
        // 账户尾随空格会让 (symbol+account) 精确匹配失效，构造时统一 trim（#13）
        val asset = build(
            AssetType.STOCK,
            name = "  茅台  ",
            account = " 招商 ",
            notes = " 备注 "
        )
        assertEquals("茅台", asset.name)
        assertEquals("招商", asset.account)
        assertEquals("备注", asset.notes)
    }
}
