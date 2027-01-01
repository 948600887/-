package com.example.stockdiary.ui.dialogs

import com.example.stockdiary.database.AssetType
import com.example.stockdiary.utils.StockCodeManager.CodeCategory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AssetInputValidationTest {

    private fun errors(
        type: AssetType = AssetType.STOCK,
        name: String = "贵州茅台",
        symbol: String = "600519",
        account: String = "招商证券",
        balance: String = "100",
        price: String = "",
        rate: String = "",
        preserveSelectedType: Boolean = false
    ) = validateAssetInput(
        selectedType = type,
        name = name,
        symbol = symbol,
        account = account,
        balance = balance,
        purchasePrice = price,
        interestRate = rate,
        preserveSelectedType = preserveSelectedType
    )

    // ---------- 基本必填 ----------

    @Test
    fun 全填合法的股票输入没有任何错误() {
        val e = errors()
        assertTrue(e.isValid)
        assertNull(e.summary)
        assertNull(e.firstField)
    }

    @Test
    fun 名称为空报错() {
        val e = errors(name = "   ")
        assertEquals("资产名称", e.name?.label)
        assertEquals("必填", e.name?.message)
        assertEquals("name", e.firstField)
    }

    @Test
    fun 账户为空报错() {
        assertEquals("account", errors(account = "").firstField)
    }

    @Test
    fun 证券缺代码会报无法同步行情() {
        val e = errors(symbol = "")
        assertEquals("代码", e.symbol?.label)
        assertEquals("请填写代码，否则无法同步行情价格", e.symbol?.message)
    }

    @Test
    fun 虚拟货币同样要求代码() {
        assertFalse(errors(type = AssetType.CRYPTO, symbol = "").isValid)
    }

    // ---------- 存款：不要代码、但要利率 ----------

    @Test
    fun 存款不要求代码() {
        val e = errors(type = AssetType.BANK_DEPOSIT, symbol = "", rate = "2.75")
        assertNull(e.symbol)
        assertTrue(e.isValid)
    }

    @Test
    fun 存款缺利率报错() {
        val e = errors(type = AssetType.BANK_DEPOSIT, symbol = "", rate = "")
        assertEquals("年利率", e.rate?.label)
        assertEquals("必填，请输入有效数字", e.rate?.message)
        assertEquals("rate", e.firstField)
    }

    @Test
    fun 存款利率为负报错() {
        assertEquals("不能为负数", errors(type = AssetType.BANK_DEPOSIT, symbol = "", rate = "-1").rate?.message)
    }

    // ---------- 编辑场景：利率留空 = 沿用原值 ----------

    @Test
    fun 编辑时存款利率留空合法_沿用原值() {
        val e = validateAssetInput(
            selectedType = AssetType.BANK_DEPOSIT,
            name = "三年定存",
            symbol = "",
            account = "招商银行",
            balance = "50000",
            purchasePrice = "",
            interestRate = "",
            rateRequired = false
        )
        assertNull(e.rate)
        assertTrue(e.isValid)
    }

    @Test
    fun 编辑时利率填了非法值仍然报错() {
        val e = validateAssetInput(
            selectedType = AssetType.BANK_DEPOSIT,
            name = "三年定存",
            symbol = "",
            account = "招商银行",
            balance = "50000",
            purchasePrice = "",
            interestRate = "-1",
            rateRequired = false
        )
        assertEquals("不能为负数", e.rate?.message)
    }

    @Test
    fun 新增时利率留空仍然非法_默认必填() {
        // 不传 rateRequired 就走默认 true，保证新增资产的既有行为不变
        val e = validateAssetInput(
            selectedType = AssetType.BANK_DEPOSIT,
            name = "三年定存",
            symbol = "",
            account = "招商银行",
            balance = "50000",
            purchasePrice = "",
            interestRate = ""
        )
        assertEquals("必填，请输入有效数字", e.rate?.message)
        assertFalse(e.isValid)
    }

    @Test
    fun 非存款类型完全不校验利率() {
        // 界面上利率字段对非存款根本不显示，填了脏值也不该拦住提交
        assertNull(errors(type = AssetType.STOCK, rate = "abc").rate)
        assertTrue(errors(type = AssetType.STOCK, rate = "abc").isValid)
    }

    // ---------- 贷款利率：选填，但填了就得合法 ----------

    @Test
    fun 贷款利率选填_新增留空合法() {
        // 界面对贷款显示利率但选填；rateRequired=false（添加页对贷款传 isDeposit=false）
        val e = validateAssetInput(
            selectedType = AssetType.LOAN,
            name = "房贷",
            symbol = "",
            account = "工商银行",
            balance = "120000",
            purchasePrice = "",
            interestRate = "",
            rateRequired = false
        )
        assertNull(e.rate)
        assertTrue(e.isValid)
    }

    @Test
    fun 贷款利率填了非法值照样报错() {
        val e = errors(type = AssetType.LOAN, symbol = "", rate = "abc")
        assertEquals("请输入有效数字", e.rate?.message)
    }

    // ---------- 参考单价：仅证券 + 加密货币适用 ----------

    @Test
    fun 存款与负债不校验参考单价() {
        // 界面对存款/信用卡/贷款不显示单价字段，填了脏值也不该拦住提交
        assertNull(errors(type = AssetType.BANK_DEPOSIT, symbol = "", rate = "1", price = "abc").price)
        assertNull(errors(type = AssetType.CREDIT_CARD, symbol = "", price = "abc").price)
        assertNull(errors(type = AssetType.LOAN, symbol = "", price = "abc").price)
    }

    @Test
    fun 证券与加密仍校验参考单价() {
        assertEquals("请输入有效数字", errors(type = AssetType.STOCK, price = "abc").price?.message)
        assertEquals("请输入有效数字", errors(type = AssetType.CRYPTO, symbol = "BTC", price = "abc").price?.message)
    }

    // ---------- 数量 ----------

    @Test
    fun 数量非数字报错() {
        val e = errors(balance = "abc")
        assertEquals("请输入有效数字", e.balance?.message)
        assertEquals("balance", e.firstField)
    }

    @Test
    fun 数量为负报错() {
        assertEquals("不能为负数", errors(balance = "-1").balance?.message)
    }

    @Test
    fun 数量为零是合法的() {
        assertTrue(errors(balance = "0").isValid)
    }

    @Test
    fun 数量标签随资产类型变化() {
        assertEquals("持股数量", errors(type = AssetType.STOCK, balance = "x").balance?.label)
        assertEquals("持有份额", errors(type = AssetType.FUND, balance = "x").balance?.label)
        assertEquals("持有数量", errors(type = AssetType.CRYPTO, symbol = "BTC", balance = "x").balance?.label)
        assertEquals("存款金额", errors(type = AssetType.BANK_DEPOSIT, symbol = "", rate = "1", balance = "x").balance?.label)
        assertEquals("欠款金额", errors(type = AssetType.CREDIT_CARD, symbol = "", balance = "x").balance?.label)
        assertEquals("贷款余额", errors(type = AssetType.LOAN, symbol = "", balance = "x").balance?.label)
    }

    // ---------- 场内基金份额只能整数（场外/股票不受影响） ----------

    @Test
    fun 场内基金整数份额通过() {
        val e = errors(type = AssetType.FUND, symbol = "sh515080", balance = "20100")
        assertNull(e.balance)
        assertTrue(e.isValid)
    }

    @Test
    fun 场内基金小数份额被拒并给出明确提示() {
        val e = errors(type = AssetType.FUND, symbol = "sh515080", balance = "20100.5")
        assertEquals("持有份额", e.balance?.label)
        assertEquals("场内基金份额必须为整数", e.balance?.message)
        assertFalse(e.isValid)
    }

    @Test
    fun 场外基金两位小数份额通过() {
        val e = errors(type = AssetType.FUND, symbol = "fund_004502", balance = "7949.17")
        assertNull(e.balance)
        assertTrue(e.isValid)
    }

    @Test
    fun 股票整数通过_不受场内基金整数限制影响() {
        val e = errors(type = AssetType.STOCK, symbol = "sh601988", balance = "100")
        assertNull(e.balance)
        assertTrue(e.isValid)
    }

    // ---------- 参考单价：可选，但填了就得合法 ----------

    @Test
    fun 参考单价留空不报错() {
        assertTrue(errors(price = "").isValid)
    }

    @Test
    fun 参考单价非数字报错() {
        assertEquals("请输入有效数字", errors(price = "abc").price?.message)
        assertEquals("price", errors(price = "abc").firstField)
    }

    @Test
    fun 参考单价为负报错() {
        assertEquals("不能为负数", errors(price = "-3").price?.message)
    }

    // ---------- 汇总与聚焦顺序 ----------

    @Test
    fun 汇总提示按界面顺序列出全部缺失项() {
        val e = errors(name = "", account = "", balance = "abc")
        assertEquals("请检查：资产名称、账户/平台、持股数量", e.summary)
    }

    @Test
    fun firstField始终取最靠上的那个错误() {
        assertEquals("name", errors(name = "", account = "", balance = "").firstField)
        assertEquals("account", errors(account = "", balance = "").firstField)
        assertEquals("balance", errors(balance = "").firstField)
    }

    // ---------- 与构造口径的一致性（最重要的一条） ----------

    @Test
    fun 校验认为合法的输入_构造Asset时一定不抛异常() {
        val cases = listOf(
            AssetType.STOCK to Triple("600519", "100", "10.5"),
            AssetType.FUND to Triple("515080", "0", ""),
            AssetType.FUND to Triple("007467", "1000", "1.2345"),
            AssetType.CRYPTO to Triple("BTC", "0.5", "30000"),
            AssetType.BANK_DEPOSIT to Triple("", "50000", "2.75"),
            AssetType.LOAN to Triple("", "120000", ""),
            AssetType.CREDIT_CARD to Triple("", "3000", "")
        )
        cases.forEach { (type, input) ->
            val (sym, bal, price) = input
            val rate = if (type == AssetType.BANK_DEPOSIT) "2.75" else ""
            // 镜像添加页接线：利率必填仅存款，贷款/其它选填
            val e = validateAssetInput(
                selectedType = type,
                name = "测试",
                symbol = sym,
                account = "测试账户",
                balance = bal,
                purchasePrice = price,
                interestRate = rate,
                rateRequired = type == AssetType.BANK_DEPOSIT
            )
            assertTrue("${type} 应判定为合法，实际: ${e.summary}", e.isValid)
            // 校验放行却构造失败 = 两处口径漂移，会直接崩在主线程
            buildAssetFromInput(
                selectedType = type,
                name = "测试",
                symbol = sym,
                account = "测试账户",
                balance = bal,
                purchasePrice = price,
                interestRate = rate,
                notes = "",
                fundPrice = null,
                stockPrice = null,
                // 覆盖新增的币种 / 到期日入参
                currency = if (type == AssetType.CRYPTO) "USD" else "CNY",
                dueDate = if (type == AssetType.BANK_DEPOSIT || type == AssetType.LOAN) "2027-01-01" else null
            )
        }
    }

    // ---------- 数字输入过滤 ----------

    @Test
    fun 过滤掉多余的小数点() {
        assertEquals("1.23", sanitizeDecimalInput("1.2.3"))
    }

    @Test
    fun 过滤掉字母与符号() {
        assertEquals("1234.56", sanitizeDecimalInput("1,234.56"))
        assertEquals("12", sanitizeDecimalInput("12a"))
        assertEquals("", sanitizeDecimalInput("abc"))
    }

    @Test
    fun 负号被过滤_因为数量与单价都不允许负数() {
        assertEquals("5", sanitizeDecimalInput("-5"))
    }

    @Test
    fun 合法小数保持原样() {
        assertEquals("3.14", sanitizeDecimalInput("3.14"))
        assertEquals("", sanitizeDecimalInput(""))
    }

    @Test
    fun 单独一个小数点不会被吞掉_否则没法输入0点几() {
        assertEquals(".", sanitizeDecimalInput("."))
        assertEquals("0.5", sanitizeDecimalInput("0.5"))
    }

    // ---------- 类型与代码号段自洽（#7） ----------

    @Test
    fun 基金类型填股票号段报错_类型与代码矛盾() {
        val e = errors(type = AssetType.FUND, symbol = "600519")
        assertEquals("代码", e.symbol?.label)
        assertFalse(e.isValid)
    }

    @Test
    fun 加密类型填可识别的股票代码报错() {
        // 选了虚拟货币却填了股票号段，同步不到价，必须拦截
        val e = errors(type = AssetType.CRYPTO, symbol = "600519")
        assertFalse(e.isValid)
    }

    @Test
    fun 基金类型填带市场前缀可转债报错_与股票品种矛盾() {
        // sz127110 是场内可转债：选 FUND 会落成 type=FUND + sz 前缀的畸形资产，
        // 取价走天天基金查无此码。必须在表单入口拦住
        val e = errors(type = AssetType.FUND, symbol = "sz127110")
        assertEquals("代码", e.symbol?.label)
        assertFalse(e.isValid)
        assertTrue(e.symbol!!.message!!.contains("可转债"))
    }

    @Test
    fun 基金类型填纯数字深市可转债报错() {
        // 127110 纯数字手动录入是最常见写法，选 FUND 时必须拦住，
        // 否则会落成 type=FUND + sz127110，取价走天天基金查无此码
        val e = errors(type = AssetType.FUND, symbol = "127110")
        assertEquals("代码", e.symbol?.label)
        assertFalse(e.isValid)
        assertTrue(e.symbol!!.message!!.contains("可转债"))
    }

    @Test
    fun 基金类型填fund前缀深市可转债报错_不能落成查无此码的坏行() {
        // fund_127110 走的是「前缀 → 场外基金」判定，普通号段校验拦不住；
        // 但 123/127/128 没有真场外基金，必须在这里拦住，否则保存后永远取不到价
        val e = errors(type = AssetType.FUND, symbol = "fund_127110")
        assertEquals("代码", e.symbol?.label)
        assertFalse(e.isValid)
        assertTrue(e.symbol!!.message!!.contains("可转债"))
        // 证券类型下同一代码是合法的（保存时由 SymbolPolicy 归一成 sz127110）
        assertTrue(errors(type = AssetType.STOCK, symbol = "fund_127110").isValid)
        // 沪市段与真基金同号，保持原口径放行，交给用户选择
        assertTrue(errors(type = AssetType.FUND, symbol = "fund_110022").isValid)
    }

    @Test
    fun 证券类型填带市场前缀可转债合法() {
        val e = errors(type = AssetType.STOCK, symbol = "sz127110")
        assertNull(e.symbol)
        assertTrue(e.isValid)
    }

    @Test
    fun 证券类型填纯数字深市可转债合法() {
        listOf("127110", "123456", "128456").forEach { code ->
            val e = errors(type = AssetType.STOCK, symbol = code)
            assertNull("$code 应合法: ${e.symbol}", e.symbol)
            assertTrue("$code 应通过校验", e.isValid)
        }
    }

    @Test
    fun 三个真基金号段仍不报错_自动识别继续走基金() {
        listOf("110022", "100038", "121003").forEach { code ->
            val e = errors(type = AssetType.STOCK, symbol = code)
            assertNull("$code 不应被可转债规则误拦: ${e.symbol}", e.symbol)
            assertTrue(e.isValid)
        }
    }

    @Test
    fun 证券类型填基金号段不报错_交由构造校正为FUND() {
        // 手选「证券」却填了基金号段，构造时会校正为 FUND（证券 chip 本就涵盖股票+基金），不在这里拦
        val e = errors(type = AssetType.STOCK, symbol = "007467")
        assertNull(e.symbol)
        assertTrue(e.isValid)
    }

    @Test
    fun 加密货币允许负余额_不报不能为负数() {
        // 币安借币/欠币是合法负余额（Asset.kt 已放开），校验层要放行（#12）
        val e = errors(type = AssetType.CRYPTO, symbol = "BTC", balance = "-0.5")
        assertNull(e.balance)
        assertTrue(e.isValid)
    }

    @Test
    fun 加密货币外的类型仍拒绝负余额() {
        assertEquals("不能为负数", errors(balance = "-1").balance?.message)
    }

    @Test
    fun 允许负号参数保留负号_用于加密货币借币() {
        assertEquals("-5", sanitizeDecimalInput("-5", allowNegative = true))
        assertEquals("-1.23", sanitizeDecimalInput("-1.23", allowNegative = true))
        // 默认仍过滤负号，既有行为不变
        assertEquals("5", sanitizeDecimalInput("-5"))
    }

    // ---------- 编辑存量撞码：不自动改类型 ----------

    @Test
    fun 编辑存量可转债撞码时保持已存类型_不按号段改() {
        // 可转债权段与场外基金号段重叠，编辑页不再靠号段猜：已存 FUND 就保持 FUND，
        // 由用户手动切换；历史明确的 sz 前缀错配由启动修复处理。
        assertEquals(AssetType.FUND, correctedTypeForEdit(AssetType.FUND, "sz127110"))
        assertEquals(AssetType.FUND, correctedTypeForEdit(AssetType.FUND, "sh110059"))
        assertEquals(AssetType.FUND, correctedTypeForEdit(AssetType.FUND, "127110"))
    }

    @Test
    fun 编辑回填不误伤真基金与已正确的类型() {
        assertEquals(AssetType.FUND, correctedTypeForEdit(AssetType.FUND, "fund_110022"))
        assertEquals(AssetType.FUND, correctedTypeForEdit(AssetType.FUND, "110022"))
        // 沪市硬重叠段：sh110022 不靠名称证据纠成股票
        assertEquals(AssetType.FUND, correctedTypeForEdit(AssetType.FUND, "sh110022"))
        assertEquals(AssetType.FUND, correctedTypeForEdit(AssetType.FUND, "004502"))
        assertEquals(AssetType.STOCK, correctedTypeForEdit(AssetType.STOCK, "sz127110"))
        assertEquals(AssetType.FUND, correctedTypeForEdit(AssetType.FUND, null))
    }

    @Test
    fun 撞码在编辑页需用户手动切类型后才保存() {
        assertEquals(AssetType.FUND, correctedTypeForEdit(AssetType.FUND, "sz127110"))
        assertTrue("保持 FUND 时仍被 FUND+转债校验拦住", errors(type = AssetType.FUND, symbol = "sz127110").symbol != null)
        assertTrue("用户手动切到 STOCK 后放行", errors(type = AssetType.STOCK, symbol = "sz127110").isValid)
    }

    @Test
    fun 撞码且双源未命中时保留用户已选类型_不再按号段判矛盾() {
        // 平时 FUND + 转债代码会被拦；但两个源都查不到时，用户已选类型是唯一依据
        assertFalse(
            "未加 preserve 时仍应被拦住",
            errors(type = AssetType.FUND, symbol = "127110").isValid
        )
        assertTrue(
            "撞码未决时允许按用户选择保存",
            errors(
                type = AssetType.FUND,
                symbol = "127110",
                preserveSelectedType = true
            ).isValid
        )
        assertTrue(
            "STOCK 选择本来就不冲突，同样放行",
            errors(
                type = AssetType.STOCK,
                symbol = "110059",
                preserveSelectedType = true
            ).isValid
        )
    }

    @Test
    fun `编辑页把fund_可转债切成股票时归一成市场前缀`() {
        // WARN 让用户到编辑页确认 fund_ 前缀的可转债；切到 STOCK 时必须真正去掉
        // fund_，否则会保存成 STOCK + fund_127110，股票源永远查不到价格。
        assertEquals("sz127110", normalizeSymbolForEditType(AssetType.STOCK, "fund_127110"))
        assertEquals("sh110059", normalizeSymbolForEditType(AssetType.STOCK, "fund_110059"))
        // 基金类型保持 fund_；非可转债的真基金也不能被误去前缀
        assertEquals("fund_127110", normalizeSymbolForEditType(AssetType.FUND, "fund_127110"))
        assertEquals("fund_004502", normalizeSymbolForEditType(AssetType.STOCK, "fund_004502"))
        // 普通股票代码仍按原口径补市场前缀
        assertEquals("sh600519", normalizeSymbolForEditType(AssetType.STOCK, "600519"))
    }

    // ---------- 其它类型/代码错配的编辑死锁（同一批纠偏口径） ----------

    @Test
    fun 基金配股票或美股代码_回填纠回证券() {
        assertEquals(AssetType.STOCK, correctedTypeForEdit(AssetType.FUND, "sh600519"))
        assertEquals(AssetType.STOCK, correctedTypeForEdit(AssetType.FUND, "AAPL"))
        assertTrue("修复前必须确实被拦住", errors(type = AssetType.FUND, symbol = "sh600519").symbol != null)
        assertTrue(
            "纠偏后应放行",
            errors(type = correctedTypeForEdit(AssetType.FUND, "sh600519"), symbol = "sh600519").isValid
        )
    }

    @Test
    fun 加密货币配股票或基金代码_回填纠回对应类型() {
        assertEquals(AssetType.STOCK, correctedTypeForEdit(AssetType.CRYPTO, "sh600519"))
        assertEquals(AssetType.FUND, correctedTypeForEdit(AssetType.CRYPTO, "fund_007467"))
        assertEquals(AssetType.FUND, correctedTypeForEdit(AssetType.CRYPTO, "004502"))
        // 撞码不自动改类型：保持用户已存的 CRYPTO
        assertEquals(AssetType.CRYPTO, correctedTypeForEdit(AssetType.CRYPTO, "sz127110"))
        assertTrue("修复前必须确实被拦住", errors(type = AssetType.CRYPTO, symbol = "sh600519").symbol != null)
    }

    @Test
    fun 基金代码配股票类型_回填纠回基金() {
        assertEquals(AssetType.FUND, correctedTypeForEdit(AssetType.STOCK, "fund_007467"))
        assertEquals(AssetType.FUND, correctedTypeForEdit(AssetType.STOCK, "004502"))
    }

    @Test
    fun 加密货币不误纠美股形态ticker与未知代码() {
        // BTC/ETH 既是合法加密货币 ticker 也是美股代码形态，与 typeSymbolMismatch 同口径放过
        assertEquals(AssetType.CRYPTO, correctedTypeForEdit(AssetType.CRYPTO, "BTC"))
        assertEquals(AssetType.CRYPTO, correctedTypeForEdit(AssetType.CRYPTO, "ETH"))
        assertEquals(AssetType.CRYPTO, correctedTypeForEdit(AssetType.CRYPTO, "BTCUSDT"))
        assertTrue(errors(type = AssetType.CRYPTO, symbol = "BTC").isValid)
    }

    // ---------- 股票源失败时是否回落基金源 ----------

    @Test
    fun 真实股票只在股票源明确查无此码时才回落基金() {
        // 网络/超时/熔断不代表「这不是股票」，否则 000001 平安银行会被纠成同码基金
        assertFalse(shouldFallbackToFundSource(CodeCategory.STOCK, "000001", StockLookupOutcome.FAILED))
        assertFalse(shouldFallbackToFundSource(CodeCategory.STOCK, "000001", StockLookupOutcome.HIT))
        assertTrue(shouldFallbackToFundSource(CodeCategory.STOCK, "003537", StockLookupOutcome.NOT_FOUND))
    }

    @Test
    fun 场内基金保持回落_美股与可转债不回落() {
        assertTrue(shouldFallbackToFundSource(CodeCategory.EXCHANGE_FUND, "510050", StockLookupOutcome.FAILED))
        assertFalse(shouldFallbackToFundSource(CodeCategory.US_STOCK, "AAPL", StockLookupOutcome.NOT_FOUND))
        assertFalse(
            shouldFallbackToFundSource(CodeCategory.CONVERTIBLE_BOND, "sz127110", StockLookupOutcome.NOT_FOUND)
        )
    }

    // ---------- 超长数字串（toDoubleOrNull 溢出成 Infinity）必须被表单拒绝 ----------

    @Test
    fun 溢出成Infinity的数量单价利率都被拒绝() {
        val huge = "9".repeat(400)
        val balanceErrors = errors(balance = huge)
        assertTrue("Infinity 数量必须报错", balanceErrors.balance != null)
        assertFalse(balanceErrors.isValid)

        val priceErrors = errors(price = huge)
        assertTrue("Infinity 参考单价必须报错", priceErrors.price != null)
        assertFalse(priceErrors.isValid)

        val rateErrors = errors(type = AssetType.LOAN, rate = huge)
        assertTrue("Infinity 年利率必须报错", rateErrors.rate != null)
        assertFalse(rateErrors.isValid)
    }

    @Test
    fun 含后缀加密行在编辑预览里保持原样() {
        assertEquals(
            "USDT#loan",
            normalizeSymbolForEditType(AssetType.CRYPTO, " USDT#loan ")
        )
        assertEquals(
            "BTCUSDT",
            normalizeSymbolForEditType(AssetType.CRYPTO, "btc-usdt")
        )
    }

    @Test
    fun 五位数港股代码在录入侧被拒收() {
        val fiveDigit = errors(symbol = "00700")
        assertTrue("5 位纯数字港股代码必须报错", fiveDigit.symbol != null)
        assertFalse(fiveDigit.isValid)
        val hkPrefixed = errors(symbol = "hk00700")
        assertTrue("hk+5 位代码同样不支持", hkPrefixed.symbol != null)
        assertTrue("正常 6 位 A 股不受影响", errors(symbol = "600519").isValid)
    }
}
