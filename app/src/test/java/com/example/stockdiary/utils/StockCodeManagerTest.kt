package com.example.stockdiary.utils

import com.example.stockdiary.database.AssetType
import com.example.stockdiary.utils.StockCodeManager.CodeCategory
import org.junit.Assert.*
import org.junit.Test

class StockCodeManagerTest {

    // ========== isETF ==========

    @Test
    fun `isETF returns true for SH ETF codes`() {
        assertTrue(StockCodeManager.isETF("sh510050"))
        assertTrue(StockCodeManager.isETF("sh510300"))
        assertTrue(StockCodeManager.isETF("sh512880"))
        assertTrue(StockCodeManager.isETF("sh513100"))
        assertTrue(StockCodeManager.isETF("sh515000"))
        assertTrue(StockCodeManager.isETF("sh588000"))
    }

    @Test
    fun `isETF returns true for SZ ETF codes`() {
        assertTrue(StockCodeManager.isETF("sz159919"))
        assertTrue(StockCodeManager.isETF("sz159928"))
        assertTrue(StockCodeManager.isETF("sz159949"))
    }

    @Test
    fun `isETF returns false for stocks`() {
        assertFalse(StockCodeManager.isETF("sh600519"))
        assertFalse(StockCodeManager.isETF("sz000001"))
        assertFalse(StockCodeManager.isETF("sh688981"))
    }

    @Test
    fun `isETF returns false for null or blank`() {
        assertFalse(StockCodeManager.isETF(null))
        assertFalse(StockCodeManager.isETF(""))
        assertFalse(StockCodeManager.isETF("   "))
    }

    // ========== isStock ==========

    @Test
    fun `isStock returns true for valid stock codes`() {
        assertTrue(StockCodeManager.isStock("sh600519"))
        assertTrue(StockCodeManager.isStock("sz000001"))
        assertTrue(StockCodeManager.isStock("sh688981"))
        assertTrue(StockCodeManager.isStock("sz300750"))
    }

    @Test
    fun `isStock returns false for ETF and fund codes`() {
        assertFalse(StockCodeManager.isStock("sh510050"))
        assertFalse(StockCodeManager.isStock("sz159919"))
        assertFalse(StockCodeManager.isStock("007467"))
    }

    // ========== 美股 ==========

    @Test
    fun `美股代码识别与大小写归一`() {
        assertTrue(StockCodeManager.isUsSymbol("SPY"))
        assertTrue(StockCodeManager.isUsSymbol("spy"))
        assertTrue(StockCodeManager.isUsSymbol("usSPY"))
        assertTrue(StockCodeManager.isUsSymbol("usspy"))
        assertTrue(StockCodeManager.isUsSymbol("GOOGL"))

        assertFalse(StockCodeManager.isUsSymbol("BTCUSDT"))
        assertFalse(StockCodeManager.isUsSymbol("sh600519"))
        assertFalse(StockCodeManager.isUsSymbol("fund_400030"))
        assertFalse(StockCodeManager.isUsSymbol("us"))
        assertFalse(StockCodeManager.isUsSymbol(null))
    }

    @Test
    fun `美股 symbol 落成 us 前缀大写形态`() {
        assertEquals("usSPY", StockCodeManager.normalizeSymbol("SPY"))
        assertEquals("usSPY", StockCodeManager.normalizeSymbol("spy"))
        assertEquals("usSPY", StockCodeManager.normalizeSymbol("usspy"))
        assertEquals("usSPY", StockCodeManager.normalizeSymbol(" usSPY "))
        // A 股现有口径不受影响
        assertEquals("sh600519", StockCodeManager.normalizeSymbol("600519"))
    }

    @Test
    fun `美股在新浪请求码里转成 gb_ 小写形态`() {
        assertEquals("gb_spy", StockCodeManager.formatToSinaCode("usSPY"))
        assertEquals("gb_spy", StockCodeManager.formatToSinaCode("SPY"))
        // A 股保持原样
        assertEquals("sh600519", StockCodeManager.formatToSinaCode("sh600519"))
    }

    @Test
    fun `美股类别股 ticker 归一为点分大写并给新浪美元分隔请求码`() {
        // 输入侧四种写法（手输点/连字符、CSV 空格、东财下划线）与内部形态都落成 usBRK.B
        assertTrue(StockCodeManager.isUsSymbol("BRK.B"))
        assertTrue(StockCodeManager.isUsSymbol("BRK B"))
        assertTrue(StockCodeManager.isUsSymbol("BRK-B"))
        assertTrue(StockCodeManager.isUsSymbol("BRK_B"))
        assertTrue(StockCodeManager.isUsSymbol("usBRK.B"))
        assertTrue(StockCodeManager.isUsSymbol("usbrk.b"))
        assertTrue(StockCodeManager.isUsSymbol("BF.B"))
        assertEquals("usBRK.B", StockCodeManager.normalizeSymbol("BRK.B"))
        assertEquals("usBRK.B", StockCodeManager.normalizeSymbol("BRK B"))
        assertEquals("usBRK.B", StockCodeManager.normalizeSymbol("BRK-B"))
        assertEquals("usBRK.B", StockCodeManager.normalizeSymbol("BRK_B"))
        assertEquals("usBRK.B", StockCodeManager.normalizeSymbol("usBRK.B"))
        assertEquals("usBRK.B", StockCodeManager.normalizeSymbol("brk.b"))
        assertEquals("usBRK.B", StockCodeManager.normalizeSymbol("usbrk.b"))
        assertEquals("usBRK.B", StockCodeManager.toUsSymbol("BRK B"))
        assertEquals("BRK.B", StockCodeManager.canonicalUsTicker("BRK B"))
        assertEquals(CodeCategory.US_STOCK, StockCodeManager.classifyCode("BRK.B"))
        assertTrue(StockCodeManager.isStock("usBRK.B"))
        assertEquals("美股", StockCodeManager.marketLabel("usBRK.B"))
        // 非类别股形态不认（后缀只能一个字母、本体 1~5 字母）
        assertFalse(StockCodeManager.isUsSymbol("BRK.BB"))
        assertFalse(StockCodeManager.isUsSymbol("BRK."))
        assertFalse(StockCodeManager.isUsSymbol(".B"))
        assertFalse(StockCodeManager.isUsSymbol("TOOLONG.B"))
        assertFalse(StockCodeManager.isUsSymbol("BRK1.B"))
        // 新浪按实测用 `$` 分隔类别股（`gb_brk.b` 返回空串），A 股点分后缀不受影响
        assertEquals("gb_brk\$b", StockCodeManager.formatToSinaCode("usBRK.B"))
        assertEquals("gb_brk\$b", StockCodeManager.formatToSinaCode("BRK B"))
        assertEquals("gb_bf\$b", StockCodeManager.formatToSinaCode("BF.B"))
        assertEquals("sz000001", StockCodeManager.formatToSinaCode("000001.SZ"))
    }

    @Test
    fun `以US开头的裸 ticker 不得被当成内部 us 前缀剥掉`() {
        // 这些是真实美股 ticker：旧实现 USB→usB、USO→usO、USA→usA，会撞 B/O/A 且取错价
        assertEquals("usUSB", StockCodeManager.normalizeSymbol("USB"))
        assertEquals("usUSO", StockCodeManager.normalizeSymbol("USO"))
        assertEquals("usUSA", StockCodeManager.normalizeSymbol("USA"))
        assertEquals("usUSFD", StockCodeManager.normalizeSymbol("USFD"))
        assertEquals("usUSB", StockCodeManager.normalizeSymbol("usUSB"))
        assertEquals("usUSB", StockCodeManager.normalizeSymbol("usb"))
        assertTrue(StockCodeManager.isUsSymbol("USB"))
        assertTrue(StockCodeManager.isUsSymbol("usUSB"))
        assertEquals("gb_usb", StockCodeManager.formatToSinaCode("USB"))
        assertEquals("gb_uso", StockCodeManager.formatToSinaCode("USO"))
        assertEquals("gb_usfd", StockCodeManager.formatToSinaCode("usUSFD"))

        // 内部规范形态仍正常剥前缀（usSPY / usB / 小写简写 usspy）
        assertEquals("usSPY", StockCodeManager.normalizeSymbol("usSPY"))
        assertEquals("usSPY", StockCodeManager.normalizeSymbol("usspy"))
        assertEquals("usB", StockCodeManager.toUsSymbol("usB"))
        assertEquals("usO", StockCodeManager.toUsSymbol("usO"))
        assertEquals("usB", StockCodeManager.toUsSymbol("B"))
        assertEquals("usO", StockCodeManager.toUsSymbol("O"))
    }

    @Test
    fun `美股分类为 US_STOCK 且属于股票类型`() {
        assertEquals(CodeCategory.US_STOCK, StockCodeManager.classifyCode("SPY"))
        assertEquals(CodeCategory.US_STOCK, StockCodeManager.classifyCode("usSPY"))
        assertTrue(StockCodeManager.isStock("usSPY"))
        assertEquals("美股", CodeCategory.US_STOCK.label)
        assertEquals(
            com.example.stockdiary.database.AssetType.STOCK,
            CodeCategory.US_STOCK.toAssetType()
        )
    }

    @Test
    fun `美股市场前缀为 us 而不是 gb`() {
        assertEquals("us", StockCodeManager.getMarketPrefix("usSPY"))
    }

    // ========== isOTCFundCode ==========

    @Test
    fun `isOTCFundCode returns true for OTC fund codes`() {
        assertTrue(StockCodeManager.isOTCFundCode("007467"))
        assertTrue(StockCodeManager.isOTCFundCode("010000"))
        assertTrue(StockCodeManager.isOTCFundCode("020000"))
        assertTrue(StockCodeManager.isOTCFundCode("005000"))
    }

    @Test
    fun `isOTCFundCode returns false for SH stocks`() {
        assertFalse(StockCodeManager.isOTCFundCode("000001"))
        assertFalse(StockCodeManager.isOTCFundCode("000002"))
        assertFalse(StockCodeManager.isOTCFundCode("000333"))
    }

    @Test
    fun `isOTCFundCode returns false for ETF codes`() {
        assertFalse(StockCodeManager.isOTCFundCode("510050"))
        assertFalse(StockCodeManager.isOTCFundCode("159919"))
    }

    @Test
    fun `isOTCFundCode returns false for LOF codes`() {
        assertFalse(StockCodeManager.isOTCFundCode("161005"))
        assertFalse(StockCodeManager.isOTCFundCode("161725"))
    }

    // ========== extractDigits ==========

    @Test
    fun `extractDigits filters non-digit characters`() {
        assertEquals("600519", StockCodeManager.extractDigits("sh600519"))
        assertEquals("000001", StockCodeManager.extractDigits("000001.SZ"))
        assertEquals("510050", StockCodeManager.extractDigits("sh.510050"))
        assertEquals("123456", StockCodeManager.extractDigits("abc123def456"))
    }

    @Test
    fun `extractDigits returns empty for all non-digit input`() {
        assertEquals("", StockCodeManager.extractDigits("abc"))
        assertEquals("", StockCodeManager.extractDigits(""))
    }

    // ========== classifyCode ==========

    @Test
    fun `classifyCode identifies stocks`() {
        assertEquals(CodeCategory.STOCK, StockCodeManager.classifyCode("600519"))
        assertEquals(CodeCategory.STOCK, StockCodeManager.classifyCode("000001"))
        assertEquals(CodeCategory.STOCK, StockCodeManager.classifyCode("300750"))
        assertEquals(CodeCategory.STOCK, StockCodeManager.classifyCode("688981"))
    }

    @Test
    fun `classifyCode identifies ETFs`() {
        assertEquals(CodeCategory.ETF, StockCodeManager.classifyCode("510050"))
        assertEquals(CodeCategory.ETF, StockCodeManager.classifyCode("159919"))
    }

    @Test
    fun `classifyCode identifies LOFs`() {
        assertEquals(CodeCategory.LOF, StockCodeManager.classifyCode("161005"))
        assertEquals(CodeCategory.LOF, StockCodeManager.classifyCode("182001"))
    }

    @Test
    fun `classifyCode identifies OTC funds`() {
        assertEquals(CodeCategory.OTC_FUND, StockCodeManager.classifyCode("007467"))
        assertEquals(CodeCategory.OTC_FUND, StockCodeManager.classifyCode("010000"))
    }

    @Test
    fun `classifyCode identifies exchange funds`() {
        assertEquals(CodeCategory.EXCHANGE_FUND, StockCodeManager.classifyCode("519888"))
    }

    // ========== formatToSinaCode ==========

    @Test
    fun `formatToSinaCode handles SH stocks`() {
        assertEquals("sh600519", StockCodeManager.formatToSinaCode("600519"))
        assertEquals("sh600000", StockCodeManager.formatToSinaCode("600000"))
    }

    @Test
    fun `formatToSinaCode handles SZ stocks`() {
        assertEquals("sz000001", StockCodeManager.formatToSinaCode("000001"))
        assertEquals("sz300750", StockCodeManager.formatToSinaCode("300750"))
    }

    @Test
    fun `formatToSinaCode handles BJ stocks`() {
        assertEquals("bj430047", StockCodeManager.formatToSinaCode("430047"))
        assertEquals("bj830765", StockCodeManager.formatToSinaCode("830765"))
    }

    @Test
    fun `formatToSinaCode handles already-formatted codes`() {
        assertEquals("sh600519", StockCodeManager.formatToSinaCode("sh600519"))
        assertEquals("sz000001", StockCodeManager.formatToSinaCode("SZ000001"))
    }

    @Test
    fun `formatToSinaCode handles dot notation`() {
        assertEquals("sh600519", StockCodeManager.formatToSinaCode("600519.SH"))
        assertEquals("sz000001", StockCodeManager.formatToSinaCode("000001.SZ"))
    }

    // ========== normalizeSymbol ==========

    @Test
    fun `normalizeSymbol lowercases market prefix`() {
        assertEquals("sh600519", StockCodeManager.normalizeSymbol("SH600519"))
        assertEquals("sz000001", StockCodeManager.normalizeSymbol("SZ000001"))
    }

    @Test
    fun `normalizeSymbol adds market prefix for pure numbers`() {
        assertEquals("sh600519", StockCodeManager.normalizeSymbol("600519"))
        assertEquals("sz000001", StockCodeManager.normalizeSymbol("000001"))
    }

    @Test
    fun `normalizeSymbol 场外基金统一落成 fund_ 形态`() {
        // 从前这里返回纯数字，于是同一只基金在库里有两种形态：
        // 手动添加 / 一码通截图得到 `004502`，基金E导入与基金截图得到 `fund_004502`。
        // 两者 isOTCFund 都认，但快照对齐按 symbol 精确分组 → 同一只基金落两条资产
        assertEquals("fund_007467", StockCodeManager.normalizeSymbol("007467"))
        assertEquals("fund_010000", StockCodeManager.normalizeSymbol("010000"))
        // 「手动添加」与「基金E导入」必须落到同一个 symbol，否则持仓翻倍
        assertEquals(
            StockCodeManager.normalizeSymbol("004502"),
            StockCodeManager.normalizeSymbol("fund_004502")
        )
    }

    @Test
    fun `normalizeSymbol 不把 LOF 与老三板并进场外形态`() {
        // LOF 场内外份额（sz163415 场内 / fund_163415 场外）与老三板
        // （400030 既是场外基金号段也是退市股票号段）刻意保持两态 ——
        // 合并它们正是当年场内外互相覆盖的老坑
        assertEquals("sz163415", StockCodeManager.normalizeSymbol("163415"))
        assertEquals("fund_163415", StockCodeManager.normalizeSymbol("fund_163415"))
        assertEquals("bj400264", StockCodeManager.normalizeSymbol("400264"))
    }

    @Test
    fun `normalizeSymbol preserves fund_ prefix`() {
        assertEquals("fund_123456", StockCodeManager.normalizeSymbol("fund_123456"))
    }

    @Test
    fun `normalizeSymbol 把 fund_ 前缀归一成小写加纯数字`() {
        // 原实现命中 hasFundPrefix 后直接 `return trimmed`：FUND_400030、Fund_400030、
        // fund_ 400030 都合法入库。而快照对齐是按 symbol 精确分组的 ——
        // 同一只场外基金被判成两只、落两条资产、持仓翻倍。
        listOf("FUND_400030", "Fund_400030", "fund_ 400030", " fund_004502 ")
            .forEach { raw ->
                assertEquals(
                    "$raw 应归一成小写 fund_ + 纯数字",
                    "fund_" + StockCodeManager.extractDigits(raw),
                    StockCodeManager.normalizeSymbol(raw)
                )
            }
        // 前缀后一个数字都没有的脏数据（fund_abc）保持原样：
        // 归一成光秃秃的 `fund_` 会让所有这类脏数据在库里撞成同一个 symbol
        assertEquals("fund_abc", StockCodeManager.normalizeSymbol("fund_abc"))
    }

    @Test
    fun `normalizeSymbol 幂等，重复调用结果不变`() {
        // 存储边界（AssetRepository.addOrUpdateStockAsset）会对 symbol 兜底做一次规范化，
        // 而调用方大多已经规范化过了 —— 这整条链依赖 normalizeSymbol 幂等，
        // 否则兜底那一次会把已经正确的代码二次改写。
        listOf(
            "600519", "SH600519", "sh600519",   // 沪市：补前缀 / 已带前缀转小写
            "000001", "sz000001",               // 深市
            "007467", "010000",                 // 场外基金：落成 fund_ 形态
            "fund_000001",                      // 场外前缀原样保留
            "163415", "SH510050"                // LOF / ETF
        ).forEach { raw ->
            val once = StockCodeManager.normalizeSymbol(raw)
            val twice = StockCodeManager.normalizeSymbol(once)
            assertEquals("normalizeSymbol 不幂等：$raw → $once → $twice", once, twice)
        }
    }

    // ========== inferMarketPrefix ==========

    @Test
    fun `inferMarketPrefix returns sh for 6,5,9 codes`() {
        assertEquals("sh", StockCodeManager.inferMarketPrefix("600519"))
        assertEquals("sh", StockCodeManager.inferMarketPrefix("510050"))
        assertEquals("sh", StockCodeManager.inferMarketPrefix("900000"))
    }

    @Test
    fun `inferMarketPrefix returns sz for 0,3 codes`() {
        assertEquals("sz", StockCodeManager.inferMarketPrefix("000001"))
        assertEquals("sz", StockCodeManager.inferMarketPrefix("300750"))
    }

    @Test
    fun `inferMarketPrefix returns bj for 4,8 codes`() {
        assertEquals("bj", StockCodeManager.inferMarketPrefix("430047"))
        assertEquals("bj", StockCodeManager.inferMarketPrefix("830765"))
    }

    // ========== extractPureCode ==========

    @Test
    fun `extractPureCode removes market prefix`() {
        assertEquals("600519", StockCodeManager.extractPureCode("sh600519"))
        assertEquals("000001", StockCodeManager.extractPureCode("sz000001"))
    }

    @Test
    fun `extractPureCode returns original for non-prefixed codes`() {
        assertEquals("007467", StockCodeManager.extractPureCode("007467"))
        assertEquals("600519", StockCodeManager.extractPureCode("600519"))
    }

    // ========== getMarketPrefix ==========

    @Test
    fun `getMarketPrefix returns correct prefix`() {
        assertEquals("sh", StockCodeManager.getMarketPrefix("sh600519"))
        assertEquals("sz", StockCodeManager.getMarketPrefix("000001"))
    }

    // ========== parseDividendAmount ==========

    @Test
    fun `parseDividendAmount handles plain number`() {
        assertEquals(15.0f, StockCodeManager.parseDividendAmount("15"))
        assertEquals(1.5f, StockCodeManager.parseDividendAmount("1.5"))
    }

    @Test
    fun `parseDividendAmount handles 派 format`() {
        assertEquals(15.0f, StockCodeManager.parseDividendAmount("10派15元"))
        assertEquals(2.5f, StockCodeManager.parseDividendAmount("每10股派2.5元"))
    }

    @Test
    fun `parseDividendAmount handles 元 suffix`() {
        assertEquals(15.0f, StockCodeManager.parseDividendAmount("15元"))
    }

    @Test
    fun `parseDividendAmount returns 0 for invalid input`() {
        assertEquals(0f, StockCodeManager.parseDividendAmount("无"))
        assertEquals(0f, StockCodeManager.parseDividendAmount(""))
    }

    // ========== extractFiscalYear ==========

    @Test
    fun `extractFiscalYear extracts year from date`() {
        assertEquals(2024, StockCodeManager.extractFiscalYear("2024-06-15"))
        assertEquals(2023, StockCodeManager.extractFiscalYear("2023/12/31"))
    }

    @Test
    fun `extractFiscalYear returns 0 for invalid input`() {
        assertEquals(0, StockCodeManager.extractFiscalYear("abc"))
        assertEquals(0, StockCodeManager.extractFiscalYear(""))
    }

    // ========== isDelisted ==========

    @Test
    fun `isDelisted returns true for 老三板 400xxx`() {
        assertTrue(StockCodeManager.isDelisted("bj400264"))
    }

    @Test
    fun `isDelisted returns true for 老三板 420xxx`() {
        assertTrue(StockCodeManager.isDelisted("bj420123"))
    }

    @Test
    fun `isDelisted returns false for 北交所 normal codes`() {
        assertFalse(StockCodeManager.isDelisted("bj830799"))
    }

    @Test
    fun `isDelisted returns false for SH stocks`() {
        assertFalse(StockCodeManager.isDelisted("sh600519"))
    }

    @Test
    fun `isDelisted returns false for SZ stocks`() {
        assertFalse(StockCodeManager.isDelisted("sz000001"))
    }

    @Test
    fun `isDelisted returns false for 货币 场外基金`() {
        assertFalse(StockCodeManager.isDelisted("519518"))
    }

    @Test
    fun `isDelisted returns false for null`() {
        assertFalse(StockCodeManager.isDelisted(null))
    }

    @Test
    fun `isDelisted returns false for blank`() {
        assertFalse(StockCodeManager.isDelisted(""))
    }

    @Test
    fun `isDelisted returns true for 老三板 under sh prefix`() {
        // 老三板退市代码也可能以 sh/sz 前缀形态入库，判定不能只认 bj
        assertTrue(StockCodeManager.isDelisted("sh400123"))
    }

    @Test
    fun `isDelisted returns false for 场内基金 ETF 与 LOF`() {
        // 同步侧对 STOCK+FUND 做退市短路，前提是基金代码段不可能落在 400/420：
        // ETF 510/159、LOF 16/18、场内 5/1 开头，均无 400/420。这里钉住不误杀。
        assertFalse(StockCodeManager.isDelisted("sz164701"))
        assertFalse(StockCodeManager.isDelisted("sh510050"))
        assertFalse(StockCodeManager.isDelisted("sz161725"))
        assertFalse(StockCodeManager.isDelisted("sz159919"))
    }

    @Test
    fun `isDelisted returns false for 场外基金 fund_ prefix`() {
        // fund_ 前缀是场外份额标记，extractDigits 后仍是 6 位，必须确保不误判
        assertFalse(StockCodeManager.isDelisted("fund_012350"))
        assertFalse(StockCodeManager.isDelisted("fund_000001"))
    }

    // ========== isDelistedForSync ==========

    @Test
    fun `isDelisted 对 fund_ 场外基金返回 true（同步链路因此必须用 isDelistedForSync）`() {
        // 这里钉住的是「错的前提」本身：isDelisted 只看 6 位数字 + 400/420 前缀，
        // 而天天基金场外代码段里真有 400xxx/420xxx。语义没变、也不能改——
        // UI 的「退市」文案和其他调用方还依赖它，改小口径会漏掉真退市股。
        assertTrue(StockCodeManager.isDelisted("fund_400030"))
        assertTrue(StockCodeManager.isDelisted("fund_420102"))
    }

    @Test
    fun `isDelistedForSync 仍能认出老三板退市股`() {
        assertTrue(StockCodeManager.isDelistedForSync("bj400264"))
        assertTrue(StockCodeManager.isDelistedForSync("sh400123"))
    }

    @Test
    fun `isDelistedForSync 放行 fund_ 前缀的场外基金`() {
        // 本次 bug 的回归：400030（东方添益债券）、420102 都是用户持仓里的真基金。
        // 用 isDelisted 判它们会命中 → 同步侧不发行情请求、不计失败，
        // 价格永久冻结且用户端零信号，比没有豁免更糟。
        assertFalse(StockCodeManager.isDelistedForSync("fund_400030"))
        assertFalse(StockCodeManager.isDelistedForSync("fund_420102"))
    }

    @Test
    fun `isDelistedForSync 对 fund_ 前缀大小写不敏感`() {
        assertFalse(StockCodeManager.isDelistedForSync("FUND_400030"))
        assertFalse(StockCodeManager.isDelistedForSync("Fund_420102"))
    }

    @Test
    fun `isDelistedForSync 放行其他正常标的`() {
        assertFalse(StockCodeManager.isDelistedForSync("fund_012350"))
        assertFalse(StockCodeManager.isDelistedForSync("sh600519"))
        assertFalse(StockCodeManager.isDelistedForSync("sz164701"))
    }

    @Test
    fun `isDelistedForSync 空值返回 false`() {
        assertFalse(StockCodeManager.isDelistedForSync(null))
        assertFalse(StockCodeManager.isDelistedForSync(""))
    }

    // ========== fund_ 前缀（场外份额） ==========

    @Test
    fun `hasFundPrefix 认下划线连字符空格三种分隔符且大小写不敏感`() {
        assertTrue(StockCodeManager.hasFundPrefix("fund_400030"))
        assertTrue(StockCodeManager.hasFundPrefix("FUND_400030"))
        assertTrue(StockCodeManager.hasFundPrefix("Fund_420102"))
        assertTrue(StockCodeManager.hasFundPrefix(" fund_400030 "))
        // 连字符 / 空格（用户手输的常见写法）：从前只认下划线，于是 fund-400030
        // 落到号段推断变成 bj400030 —— 价格冻结、分红负缓存，本条钉住这个修复
        assertTrue(StockCodeManager.hasFundPrefix("fund-400030"))
        assertTrue(StockCodeManager.hasFundPrefix("FUND-400030"))
        assertTrue(StockCodeManager.hasFundPrefix("fund 400030"))
        assertTrue(StockCodeManager.hasFundPrefix("Fund 420102"))
        assertTrue(StockCodeManager.hasFundPrefix("  FUND-004502  "))
        // 刻意不接受「无分隔符」：`fund400030` 会与真实代码/交易对撞名
        assertFalse(StockCodeManager.hasFundPrefix("fund400030"))
        assertFalse(StockCodeManager.hasFundPrefix("fund1"))
        // 只看 `fund` 后的**第一个**字符是不是分隔符；多写的分隔符/空格不影响判定，
        // 归一化时由 extractDigits 一并吃掉（见下一条用例）
        assertTrue(StockCodeManager.hasFundPrefix("fund__400030"))
        // 前缀本身不构成前缀（`fund` / `fund-` / `fund_` 都没有代码）；普通代码/交易对也不带前缀
        assertFalse(StockCodeManager.hasFundPrefix("fund"))
        assertFalse(StockCodeManager.hasFundPrefix("fund-"))
        assertFalse(StockCodeManager.hasFundPrefix("fund_"))
        assertFalse(StockCodeManager.hasFundPrefix("fundamental"))
        assertFalse(StockCodeManager.hasFundPrefix("400030"))
        assertFalse(StockCodeManager.hasFundPrefix("sh600519"))
        assertFalse(StockCodeManager.hasFundPrefix(null))
        assertFalse(StockCodeManager.hasFundPrefix(""))
        assertFalse(StockCodeManager.hasFundPrefix("   "))
    }

    @Test
    fun `normalizeSymbol 把连字符与空格写法的场外基金归一到 fund_ 前缀`() {
        // 高危静默错数：`fund-400030`（东方添益债券）在归一前判不出前缀，走号段推断 ——
        // 4 开头 → `bj400030`，被 isDelisted 判成退市，同步只问 fetchLastClose、
        // 价格永久冻结；分红又会按东财股票口径问成空结果并写 7 天负缓存。
        // 归一后必须与下划线写法**完全同形**，否则快照对齐按 symbol 精确分组还会分裂。
        listOf("fund-400030", "FUND-400030", "fund 400030", " Fund-400030 ")
            .forEach { raw ->
                assertEquals(
                    "$raw 应归一成 fund_ + 纯数字",
                    "fund_400030",
                    StockCodeManager.normalizeSymbol(raw)
                )
            }
        assertEquals("fund_420102", StockCodeManager.normalizeSymbol("fund-420102"))
        // 幂等：归一后的规范形态再归一一次不变（存储边界会二次归一，见
        // AssetRepository.addOrUpdateStockAsset 的兜底）
        val once = StockCodeManager.normalizeSymbol("fund-400030")
        assertEquals(once, StockCodeManager.normalizeSymbol(once))
    }

    @Test
    fun `连字符写法的场外基金按场外口径判定_不再被当成退市股票`() {
        // 逐条钉住 normalizeSymbol 修复后**下游**三个判定的结论，避免只有字符串对、
        // 判定仍走老路（AI_GUIDE §7 第 15 条：注释/结论都要能被一条测试证实）
        listOf("fund-400030", "FUND-400030", "fund 400030").forEach { raw ->
            assertEquals("$raw 应判为场外基金", CodeCategory.OTC_FUND, StockCodeManager.classifyCode(raw))
            assertTrue("$raw 应判为场外基金", StockCodeManager.isOTCFund(raw))
            assertFalse("$raw 不是股票", StockCodeManager.isStock(raw))
            assertFalse("$raw 不得被判为退市（同步退市兜底会冻结价格）",
                StockCodeManager.isDelistedForSync(raw))
            assertEquals("$raw 剥前缀后是纯数字代码", "400030", StockCodeManager.stripFundPrefix(raw))
        }
        // 对照组：不带前缀的 400030 仍是老三板口径（刻意保持两态，老坑别踩回去）
        assertTrue(StockCodeManager.isDelistedForSync("bj400030"))
        assertTrue(StockCodeManager.isStock("bj400030"))
    }

    @Test
    fun `classifyCode 对 fund_ 前缀一律返回场外基金`() {
        // 本次修的根因：场外基金与深市股票共用 00xxxx 号段、与老三板共用 400xxx/420xxx 号段，
        // 只按数字推会把 400030（东方添益债券）判成「股票」。前缀是显式标记，必须优先。
        // 调用方：HoldingSnapshotParser（持仓预览的类别标签）、AddAssetDialog（自动识别）、
        // isStock（→ DividendRepository 的分红上限）。
        assertEquals(CodeCategory.OTC_FUND, StockCodeManager.classifyCode("fund_400030"))
        assertEquals(CodeCategory.OTC_FUND, StockCodeManager.classifyCode("fund_420102"))
        assertEquals(CodeCategory.OTC_FUND, StockCodeManager.classifyCode("fund_000001"))
        // 场外份额与场内同号（LOF 163415 的场外份额）：前缀意味着按净值申赎，仍是场外
        assertEquals(CodeCategory.OTC_FUND, StockCodeManager.classifyCode("fund_163415"))
    }

    @Test
    fun `classifyCode 对 fund_ 前缀大小写不敏感`() {
        assertEquals(CodeCategory.OTC_FUND, StockCodeManager.classifyCode("FUND_400030"))
        assertEquals(CodeCategory.OTC_FUND, StockCodeManager.classifyCode("Fund_420102"))
    }

    @Test
    fun `classifyCode 对已剥掉前缀的纯数字仍按号段走`() {
        // AssetSyncManager 同步链路是先把 fund_ 剥掉再调 classifyCode（那边要用号段
        // 区分 ETF/LOF/场内基金，靠的是「是否场外」的另一路判据 isOffExchange）。
        // 纯数字不含前缀，加了前缀分支后这条路的结论必须一点不变。
        assertEquals(CodeCategory.STOCK, StockCodeManager.classifyCode("400030"))
        assertEquals(CodeCategory.STOCK, StockCodeManager.classifyCode("420102"))
        assertEquals(CodeCategory.LOF, StockCodeManager.classifyCode("163415"))
        assertEquals(CodeCategory.ETF, StockCodeManager.classifyCode("510050"))
        assertEquals(CodeCategory.OTC_FUND, StockCodeManager.classifyCode("007467"))
    }

    @Test
    fun `isStock 对 fund_ 前缀返回 false`() {
        // 单独钉住 isStock：它先把 symbol 压成纯数字再交给 classifyCode，
        // 前缀到那时已经没了，所以 classifyCode 里的前缀分支**救不了它**，
        // 必须在本函数里判。这一条直接决定 DividendRepository 的每 10 份分红上限
        // 走基金的 100 还是股票的 1000 —— 判成股票会把异常大的脏数据放行进库。
        assertFalse(StockCodeManager.isStock("fund_400030"))
        assertFalse(StockCodeManager.isStock("fund_420102"))
        assertFalse(StockCodeManager.isStock("fund_000001"))
        assertFalse(StockCodeManager.isStock("FUND_400030"))
    }

    @Test
    fun `stripFundPrefix 剥掉前缀_不带前缀时原样返回`() {
        assertEquals("400030", StockCodeManager.stripFundPrefix("fund_400030"))
        assertEquals("400030", StockCodeManager.stripFundPrefix("FUND_400030"))
        assertEquals("400030", StockCodeManager.stripFundPrefix(" fund_400030 "))
        // 连字符 / 空格分隔符同样剥得掉：三种分隔符都是 1 个字符，走同一个 drop(5)
        assertEquals("400030", StockCodeManager.stripFundPrefix("fund-400030"))
        assertEquals("400030", StockCodeManager.stripFundPrefix("FUND-400030"))
        assertEquals("400030", StockCodeManager.stripFundPrefix("fund 400030"))
        assertEquals("400030", StockCodeManager.stripFundPrefix("400030"))
        assertEquals("sh600519", StockCodeManager.stripFundPrefix("sh600519"))
    }

    @Test
    fun `stripFundPrefix 只剥前缀不清理分隔符`() {
        // 钉住真实行为（QA 指出 KDoc 曾写成「多余分隔符由 extractDigits 吃掉」，
        // 读起来像本函数自己会兜底 —— 它不是）：
        //   stripFundPrefix = drop(FUND_PREFIX.length)，只吃「fund + 1 个分隔符」，
        //   多出来的分隔符 / 空白原样留在返回值里。
        assertEquals("_400030", StockCodeManager.stripFundPrefix("fund__400030"))
        assertEquals(" 400030", StockCodeManager.stripFundPrefix("fund_ 400030"))
        assertEquals("-400030", StockCodeManager.stripFundPrefix("fund--400030"))

        // 清洗是调用方的责任，而两条调用链口径不同：
        //  - extractDigits 过滤所有非数字 → 洗得干净
        assertEquals("400030", StockCodeManager.extractDigits(StockCodeManager.stripFundPrefix("fund__400030")))
        //  - extractPureCode 只剥 sh/sz/bj 前缀、**不过滤数字** → 多余分隔符会留下。
        //    这条不是要修的行为（改了会动到分红链路的取码口径），只是把它钉住：
        //    走这条链路的调用点喂进来的都是 normalizeSymbol 归一后的
        //    `fund_` + 纯数字，实际不会出现多余分隔符。
        assertEquals("_400030", StockCodeManager.extractPureCode(StockCodeManager.stripFundPrefix("fund__400030")))

        // 而归一化入口本身仍然是干净的（它对 fund 前缀用 extractDigits）
        assertEquals("fund_400030", StockCodeManager.normalizeSymbol("fund__400030"))
    }

    @Test
    fun `isOTCFund 认 fund_ 前缀_而 isOTCFundCode 认不出`() {
        // 「是不是场外标的」与「属不属于场外号段」不是一回事：分红链路正是靠这个结论
        // 选数据源（天天基金 vs 东财 + 新浪），用错就会拿股票接口去问一只基金。
        assertTrue(StockCodeManager.isOTCFund("fund_400030"))
        assertTrue(StockCodeManager.isOTCFund("fund_420102"))
        assertTrue(StockCodeManager.isOTCFund("FUND_400030"))
        // 剥掉前缀后按号段判是 false —— 这就是误判的来源，钉住它别再退回去
        assertFalse(StockCodeManager.isOTCFundCode("400030"))
        assertFalse(StockCodeManager.isOTCFundCode("420102"))
        // 没前缀的老三板真退市股、真股票不能被当场外
        assertFalse(StockCodeManager.isOTCFund("400030"))
        assertFalse(StockCodeManager.isOTCFund("bj400264"))
        assertFalse(StockCodeManager.isOTCFund("sh600519"))
        // 号段就能认出来的场外基金照旧
        assertTrue(StockCodeManager.isOTCFund("004502"))
        assertTrue(StockCodeManager.isOTCFund("010001"))
        assertFalse(StockCodeManager.isOTCFund(null))
        assertFalse(StockCodeManager.isOTCFund(""))
    }

    @Test
    fun `isStock 对真股票仍返回 true`() {
        assertTrue(StockCodeManager.isStock("sh600519"))
        assertTrue(StockCodeManager.isStock("sz000001"))
        assertTrue(StockCodeManager.isStock("bj400264"))
    }

    // ========== Edge Cases ==========

    @Test
    fun `classifyCode returns UNKNOWN for short codes`() {
        assertEquals(CodeCategory.UNKNOWN, StockCodeManager.classifyCode("12"))
        assertEquals(CodeCategory.UNKNOWN, StockCodeManager.classifyCode(""))
    }

    @Test
    fun `normalizeSymbol returns empty for blank input`() {
        assertEquals("", StockCodeManager.normalizeSymbol(""))
        assertEquals("", StockCodeManager.normalizeSymbol("   "))
    }

    // ========== 可转债（带市场前缀 vs 纯数字） ==========

    @Test
    fun `classifyCode 带市场前缀可转债返回 CONVERTIBLE_BOND`() {
        listOf("sz127110", "sh110059", "sz123456", "sh113537", "sh118034", "sz128456")
            .forEach {
                assertEquals(it, CodeCategory.CONVERTIBLE_BOND, StockCodeManager.classifyCode(it))
            }
        // 大小写与两端空白也按同一形态识别
        assertEquals(CodeCategory.CONVERTIBLE_BOND, StockCodeManager.classifyCode(" SZ127110 "))
    }

    @Test
    fun `classifyCode 纯数字深市转债权段判转债`() {
        // 123/127/128 无已知真场外基金（OtcSymbolRepair 注释 + 现有样本），手输纯数字直接可用
        listOf("127110", "123456", "128456").forEach {
            assertEquals(it, CodeCategory.CONVERTIBLE_BOND, StockCodeManager.classifyCode(it))
            assertTrue(it, StockCodeManager.isPureDigitConvertibleBond(it))
            assertFalse(it, StockCodeManager.isOTCFund(it))
            assertTrue(it, StockCodeManager.isStock(it))
            assertEquals("sz$it", StockCodeManager.normalizeSymbol(it))
            assertEquals("sz$it", StockCodeManager.formatToSinaCode(it))
        }
        // isConvertibleBond 的契约仍是「带市场前缀」，不能被本函数的扩展改变
        assertFalse(StockCodeManager.isConvertibleBond("127110"))
    }

    @Test
    fun `classifyCode 沪市转债权段纯数字仍按旧规则判场外基金`() {
        // 钉死 39564cbd：110022 与 110059 同在 110xxx，纯数字数学上分不开，
        // 110/111/113/118 必须继续走场外基金，避免真基金被送去股票源。
        listOf("110059", "111001", "113537", "118034", "110022", "100038", "121003")
            .forEach {
                assertEquals(it, CodeCategory.OTC_FUND, StockCodeManager.classifyCode(it))
                assertFalse(it, StockCodeManager.isPureDigitConvertibleBond(it))
                assertTrue(it, StockCodeManager.isOTCFund(it))
                assertEquals("fund_$it", StockCodeManager.normalizeSymbol(it))
            }
        assertFalse(StockCodeManager.isConvertibleBond("110059"))
    }

    @Test
    fun `classifyCode fund_ 前缀优先于转债权段`() {
        listOf("fund_127110", "fund_110059", "FUND_123456", "fund-110059")
            .forEach {
                assertEquals(it, CodeCategory.OTC_FUND, StockCodeManager.classifyCode(it))
                assertTrue(it, StockCodeManager.isOTCFund(it))
                assertFalse(it, StockCodeManager.isStock(it))
            }
        // fund_ 显式标记不能被纯数字放行规则越过，归一也保持 fund_ 形态
        assertFalse(StockCodeManager.isPureDigitConvertibleBond("fund_127110"))
        assertEquals("fund_127110", StockCodeManager.normalizeSymbol("fund_127110"))
        assertEquals("fund_110022", StockCodeManager.normalizeSymbol("fund_110022"))
    }

    @Test
    fun `isConvertibleBond 号段边界`() {
        listOf("sh110059", "sh111001", "sh113537", "sh118034",
            "sz123456", "sz127110", "sz128456").forEach {
            assertTrue(it, StockCodeManager.isConvertibleBond(it))
            assertTrue(it, StockCodeManager.isConvertibleBondCode(StockCodeManager.extractDigits(it)))
        }
        // 刻意不含可交债 120/132，也不把其它场内/场外品种算进来
        listOf("bj400264", "sh120001", "sz132001", "sz159919", "sh508085",
            "sz200002", "bj400264", "sh600519", "fund_127110", "usSPY", "127110")
            .forEach { assertFalse(it, StockCodeManager.isConvertibleBond(it)) }
        // 号段函数本身只认纯 6 位数字
        assertFalse(StockCodeManager.isConvertibleBondCode("11005"))
        assertFalse(StockCodeManager.isConvertibleBondCode("1100597"))
        assertFalse(StockCodeManager.isConvertibleBondCode("11abcd"))
        // 纯数字放行只认 123/127/128 + 6 位，前缀形态不算（由 isConvertibleBond 管）
        assertTrue(StockCodeManager.isPureDigitConvertibleBond(" 127110 "))
        listOf("sz127110", "110059", "12711", "1271101", "12abcd", "fund_127110")
            .forEach { assertFalse(it, StockCodeManager.isPureDigitConvertibleBond(it)) }
        assertFalse(StockCodeManager.isPureDigitConvertibleBondCode("12711"))
        assertFalse(StockCodeManager.isPureDigitConvertibleBondCode("1271107"))
    }

    @Test
    fun `带市场前缀可转债 isOTCFund 为 false 且 isStock 为 true`() {
        listOf("sz127110", "sh110059", "sz123456").forEach {
            assertFalse("$it 不是场外基金", StockCodeManager.isOTCFund(it))
            assertTrue("$it 按股票口径", StockCodeManager.isStock(it))
        }
    }

    @Test
    fun `三个真基金不回归纯数字与 fund_ 两态都判场外`() {
        listOf("110022", "100038", "121003").forEach { code ->
            assertEquals(code, CodeCategory.OTC_FUND, StockCodeManager.classifyCode(code))
            assertTrue(code, StockCodeManager.isOTCFund(code))
            assertEquals("fund_$code", StockCodeManager.normalizeSymbol(code))
            assertEquals(CodeCategory.OTC_FUND, StockCodeManager.classifyCode("fund_$code"))
            assertTrue(StockCodeManager.isOTCFund("fund_$code"))
            assertFalse(StockCodeManager.isStock("fund_$code"))
        }
        // 39564cbd 修的就是这三只取价永久失败，钉住它们的归一落点
        assertEquals("fund_110022", StockCodeManager.normalizeSymbol("110022"))
        assertEquals("fund_100038", StockCodeManager.normalizeSymbol("100038"))
        assertEquals("fund_121003", StockCodeManager.normalizeSymbol("121003"))
    }

    @Test
    fun `normalizeSymbol 带市场前缀转债保持 sz_sh 不改 fund_`() {
        listOf("sz127110", "sh110059", "sz123456", "SZ127110").forEach {
            val normalized = StockCodeManager.normalizeSymbol(it)
            assertTrue("$it 归一后仍带市场前缀: $normalized",
                normalized.startsWith("sz") || normalized.startsWith("sh"))
            assertEquals(it.lowercase(), normalized)
            assertFalse(StockCodeManager.hasFundPrefix(normalized))
        }
    }

    @Test
    fun `可转债分类映射为股票类型且有独立标签与颜色`() {
        assertEquals(AssetType.STOCK, CodeCategory.CONVERTIBLE_BOND.toAssetType())
        assertEquals("可转债", CodeCategory.CONVERTIBLE_BOND.label)
        assertNotEquals(CodeCategory.OTC_FUND.color, CodeCategory.CONVERTIBLE_BOND.color)
        assertNotEquals(CodeCategory.STOCK.color, CodeCategory.CONVERTIBLE_BOND.color)
        assertNotEquals(CodeCategory.OTC_FUND.colorDark, CodeCategory.CONVERTIBLE_BOND.colorDark)
    }

    @Test
    fun `fundRequestCode 大小写不敏感地剥 fund_ 与市场前缀`() {
        // 分红与持仓穿透共用的请求码：带任何前缀都会让东财接口静默返回空数据。
        assertEquals("515080", StockCodeManager.fundRequestCode("sh515080"))
        assertEquals("515080", StockCodeManager.fundRequestCode("SH515080"))
        assertEquals("159915", StockCodeManager.fundRequestCode("sz159915"))
        assertEquals("400030", StockCodeManager.fundRequestCode("fund_400030"))
        assertEquals("400030", StockCodeManager.fundRequestCode("FUND-400030"))
        assertEquals("110022", StockCodeManager.fundRequestCode("110022"))
        assertEquals("", StockCodeManager.fundRequestCode("  "))
        // 基金码语义：sh600519 也会被剥（仅服务基金请求，不得当通用股票清洗器）
        assertEquals("600519", StockCodeManager.fundRequestCode("sh600519"))
    }

    @Test
    fun `marketLabel 由 classifyCode 统一给出`() {
        assertEquals("A股·沪", StockCodeManager.marketLabel("sh600519"))
        assertEquals("A股·深", StockCodeManager.marketLabel("sz000858"))
        assertEquals("A股·京", StockCodeManager.marketLabel("bj430047"))
        assertEquals("ETF·沪", StockCodeManager.marketLabel("sh510300"))
        assertEquals("场外基金", StockCodeManager.marketLabel("fund_110022"))
        assertEquals("可转债·沪", StockCodeManager.marketLabel("sh110059"))
        assertEquals("港股", StockCodeManager.marketLabel("hk00700"))
        assertEquals("美股", StockCodeManager.marketLabel("usSPY"))
        assertEquals("未知", StockCodeManager.marketLabel(""))
    }
}