package com.example.stockdiary.utils

import com.example.stockdiary.database.AssetType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * SymbolPolicy.resolve 是类型/代码归一的唯一入口：
 * 新增表单、编辑页保存、仓库写入都传参到这里。这里钉住三处共用的口径，
 * 特别是「fund_ + 深市转债」必须落成 sz 形态，不能落成永远取不到价的坏行。
 */
class SymbolPolicyTest {

    private fun resolve(
        type: AssetType,
        symbol: String,
        fundQuoteHit: Boolean = false,
        stockQuoteHit: Boolean = false,
        preserve: Boolean = false,
        explicit: Boolean = false
    ): ResolvedSymbol = SymbolPolicy.resolve(
        selectedType = type,
        rawSymbol = symbol,
        fundQuoteHit = fundQuoteHit,
        stockQuoteHit = stockQuoteHit,
        preserveSelectedType = preserve,
        explicitType = explicit
    )

    // ---------- fund_ + 深市转债：前缀污染，必须落场内形态 ----------

    @Test
    fun fund前缀深市转债_按证券chip录入落sz形态() {
        val r = resolve(AssetType.STOCK, "fund_127110")
        assertEquals(AssetType.STOCK, r.type)
        assertEquals("sz127110", r.symbol)
    }

    @Test
    fun fund前缀深市转债_即使用户选了基金也落sz形态() {
        // 123/127/128 没有真场外基金：FUND + fund_127110 只会是坏行
        val r = resolve(AssetType.FUND, "fund_127110")
        assertEquals(AssetType.STOCK, r.type)
        assertEquals("sz127110", r.symbol)
    }

    @Test
    fun 纯数字深市转债_撞码保留基金选择也要落sz形态() {
        // 撞码保留是为了 110022 这类硬重叠段；深市三段没有真基金，不适用保留
        val r = resolve(AssetType.FUND, "127110", preserve = true)
        assertEquals(AssetType.STOCK, r.type)
        assertEquals("sz127110", r.symbol)
    }

    @Test
    fun fund前缀深市转债_仓库写入边界同样纠正() {
        listOf("123456", "128456").forEach { code ->
            val r = resolve(AssetType.FUND, "fund_$code")
            assertEquals(code, AssetType.STOCK, r.type)
            assertEquals(code, "sz$code", r.symbol)
        }
    }

    @Test
    fun fund前缀沪市转债_新增时仍按基金口径避免误伤真基金() {
        // 110/111/113/118 与 110022 这类真基金同段，默认模式不猜
        val r = resolve(AssetType.STOCK, "fund_110059")
        assertEquals(AssetType.FUND, r.type)
        assertEquals("fund_110059", r.symbol)
    }

    @Test
    fun fund前缀深市转债判定_不含沪市段与普通基金() {
        assertTrue(SymbolPolicy.isFundPrefixedDeepConvertibleBond("fund_127110"))
        assertTrue(SymbolPolicy.isFundPrefixedDeepConvertibleBond("FUND-123456"))
        assertFalse(SymbolPolicy.isFundPrefixedDeepConvertibleBond("fund_110059"))
        assertFalse(SymbolPolicy.isFundPrefixedDeepConvertibleBond("fund_004502"))
        assertFalse(SymbolPolicy.isFundPrefixedDeepConvertibleBond("sz127110"))
    }

    // ---------- 编辑页：显式类型只归一代码，不改类型 ----------

    @Test
    fun 编辑页基金换成股票_fund转债改回市场前缀() {
        assertEquals("sz127110", resolve(AssetType.STOCK, "fund_127110", explicit = true).symbol)
        assertEquals("sh110059", resolve(AssetType.STOCK, "fund_110059", explicit = true).symbol)
    }

    @Test
    fun 编辑页基金类型保持fund前缀_真基金不被误去前缀() {
        val r = resolve(AssetType.FUND, "fund_127110", explicit = true)
        assertEquals(AssetType.FUND, r.type)
        assertEquals("fund_127110", r.symbol)
        assertEquals("fund_004502", resolve(AssetType.STOCK, "fund_004502", explicit = true).symbol)
    }

    @Test
    fun 编辑页非行情类型清空代码() {
        assertEquals("", resolve(AssetType.BANK_DEPOSIT, "sh600519", explicit = true).symbol)
        assertEquals("", resolve(AssetType.CREDIT_CARD, "sh600519", explicit = true).symbol)
        assertEquals(AssetType.BANK_DEPOSIT, resolve(AssetType.BANK_DEPOSIT, "sh600519", explicit = true).type)
    }

    // ---------- 新增表单：号段 + 行情证据纠偏 ----------

    @Test
    fun 证券chip填基金号段_校正为基金并补前缀() {
        val r = resolve(AssetType.STOCK, "007467")
        assertEquals(AssetType.FUND, r.type)
        assertEquals("fund_007467", r.symbol)
    }

    @Test
    fun 股票段代码只有基金源命中时纠为基金_003537场景() {
        val r = resolve(AssetType.STOCK, "003537", fundQuoteHit = true, stockQuoteHit = false)
        assertEquals(AssetType.FUND, r.type)
        assertEquals("fund_003537", r.symbol)
    }

    @Test
    fun 股票段代码双源命中时维持股票_000001场景() {
        val r = resolve(AssetType.STOCK, "000001", fundQuoteHit = true, stockQuoteHit = true)
        assertEquals(AssetType.STOCK, r.type)
        assertEquals("sz000001", r.symbol)
    }

    @Test
    fun 撞码双源未命中_以用户选择为准() {
        val bond = resolve(AssetType.STOCK, "110059", preserve = true)
        assertEquals(AssetType.STOCK, bond.type)
        assertEquals("sh110059", bond.symbol)

        val fund = resolve(AssetType.FUND, "110022", preserve = true)
        assertEquals(AssetType.FUND, fund.type)
        assertEquals("fund_110022", fund.symbol)
    }

    @Test
    fun 带市场前缀可转债落股票且保持前缀() {
        val r = resolve(AssetType.STOCK, "sz127110")
        assertEquals(AssetType.STOCK, r.type)
        assertEquals("sz127110", r.symbol)
    }

    @Test
    fun 纯数字场外基金落fund前缀() {
        listOf("110022", "100038", "121003").forEach { code ->
            val r = resolve(AssetType.STOCK, code)
            assertEquals(code, AssetType.FUND, r.type)
            assertEquals(code, "fund_$code", r.symbol)
        }
    }

    @Test
    fun 加密货币去分隔符并转大写() {
        val r = resolve(AssetType.CRYPTO, " btc/usdt ")
        assertEquals(AssetType.CRYPTO, r.type)
        assertEquals("BTCUSDT", r.symbol)
    }

    @Test
    fun 空代码返回空串并保持类型() {
        val r = resolve(AssetType.STOCK, "   ")
        assertEquals(AssetType.STOCK, r.type)
        assertEquals("", r.symbol)
    }

    @Test
    fun 归一本身幂等() {
        val cases = listOf(
            AssetType.STOCK to "fund_127110",
            AssetType.FUND to "127110",
            AssetType.STOCK to "007467",
            AssetType.STOCK to "600519",
            AssetType.CRYPTO to "btc/usdt"
        )
        cases.forEach { (type, raw) ->
            val first = resolve(type, raw)
            val second = resolve(first.type, first.symbol)
            assertEquals("$type/$raw 二次归一应稳定", first, second)
        }
    }
}
