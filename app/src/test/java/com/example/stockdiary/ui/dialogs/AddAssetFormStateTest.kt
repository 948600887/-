package com.example.stockdiary.ui.dialogs

import com.example.stockdiary.database.Asset
import com.example.stockdiary.database.AssetType
import com.example.stockdiary.data.repository.FundQuote
import com.example.stockdiary.data.repository.StockCodeNotFoundException
import com.example.stockdiary.data.repository.StockQuote
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `AddAssetFormState` 的迁移规则逐条守护（30 例）。
 *
 * ## 驱动方式：一律按生产真实序列（体检第 8 条收敛）
 *
 * 全类只有**一处**允许手工调 [AddAssetFormState.startSymbolLookup]：`代码变化后自动发一次查询`
 * 那例开头的「模拟 Composable 首次组合」。其余 29 例只靠 [AddAssetFormState.onSymbolChanged] /
 * [AddAssetFormState.onTypeSelected] 驱动 —— 重启查询的责任在生产代码里（见
 * [AddAssetFormState.startSymbolLookup] 的 KDoc）。
 *
 * 为什么必须这样：本文件原有 17 处手工 `state.startSymbolLookup()`（8b 之前「外部触发」的
 * 写法）。手工补一次，测试驱动的是「类 API 的某个子集」而不是生产的真实序列，于是
 * 「`onSymbolChanged` 里的自动重启被删掉」这种**整条链是死的**的回归只有 4 例能发现 ——
 * 其余十几例自己把查询点着了，照样绿。实测（2026-12-14 变异「删掉 onSymbolChanged /
 * onTypeSelected 里的 startSymbolLookup()」）：收敛前 4 例红 → 收敛后 15 例红
 * → 补上「查询确实发生过」的两条断言后 **17 例红**。
 * 所以**不要**为了修一个红用例再把手工触发加回来 —— 那等于把盲区补回去。
 *
 * ## 这批测试换掉了什么
 *
 * 从前这 29 个状态全在 `AddAssetDialog.kt` 的 `remember { mutableStateOf(...) }` 里，
 * **不是任何可持有的对象**；Compose UI 测试只在 `androidTestImplementation`，门禁只跑
 * `testDebugUnitTest`，项目也没有 Robolectric。所以五个「用户意图覆盖机器识别」的仲裁标记
 * （`userPickedType` / `currencyTouched` / `accountTouched` / `autoFilledName` /
 * `autoFilledPrice`）——**#1 / #10 / #14 / #21 四个历史 bug 的共同载体**——一直是零覆盖。
 *
 * ## 假件为什么手写
 *
 * `FakeQuotes` 能同时装「三种结局 × 两个源」并记录调用序列；`relaxed = true` 的 mockk
 * 会把「忘了 stub」变成 `Result.success(null)` 之类的默认值，于是"回落分支"在**未覆盖**的
 * 情况下也绿 —— 那正是本轮 `InMemorySnapshotStore` 只有一行时"同日 1 行"恒真的同类错误。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AddAssetFormStateTest {

    // ==================== 假件 ====================

    /** 行情查询假件：两个源各自可设结局，并记录「查了几次、按什么顺序」。 */
    private class FakeQuotes : QuoteLookup {
        var stockResult: Result<StockQuote> = Result.failure(StockCodeNotFoundException("none"))
        var fundResult: FundQuote? = null
        var fundCachedResult: Result<FundQuote?> = Result.success(null)
        /** 非空时，股票查询抛这个异常（用来验取消传播）。 */
        var stockFailure: Throwable? = null
        val stockCalls = mutableListOf<String>()
        val fundCalls = mutableListOf<String>()

        override suspend fun stockQuote(formattedCode: String): Result<StockQuote> {
            stockCalls += formattedCode
            stockFailure?.let { throw it }
            return stockResult
        }

        override suspend fun fundQuote(symbol: String): FundQuote? {
            fundCalls += symbol
            return fundResult
        }

        override suspend fun fundQuoteWithCache(symbol: String): Result<FundQuote?> =
            fundCachedResult

        /** 假实现只做「已带前缀就原样返回」，够用于断言"查的是哪个代码"。 */
        override fun formatStockCode(raw: String): String = raw
    }

    /** 四个单字段偏好读写假实现。 */
    private class FakePrefs : FormPreferences {
        val accounts = mutableMapOf<AssetType, String>()
        val choices = mutableMapOf<String, AssetType>()
        override fun loadLastAssetAccount(type: AssetType): String = accounts[type] ?: ""
        override fun saveLastAssetAccount(type: AssetType, account: String) {
            accounts[type] = account
        }

        override fun loadAmbiguousCodeChoice(code: String): AssetType? = choices[code]
        override fun saveAmbiguousCodeChoice(code: String, type: AssetType) {
            choices[code] = type
        }
    }

    private fun quote(name: String, price: Double) = StockQuote(name, price, null)

    private fun fund(name: String, price: Double) =
        FundQuote(name = name, code = "", price = price, netWorth = null, changePercent = null, date = null)

    private fun TestScope.newState(
        quotes: FakeQuotes = FakeQuotes(),
        prefs: FakePrefs = FakePrefs(),
        debounceMs: Long = 0L
    ) = AddAssetFormState(
        quotes = quotes,
        prefs = prefs,
        initialType = AssetType.STOCK,
        dispatcher = StandardTestDispatcher(testScheduler),
        debounceMs = debounceMs
    )

    // ==================== 规则 1 / 2：手选类型优先（#21）====================

    @Test
    fun `手选类型不被代码自动识别覆盖`() = runTest {
        val quotes = FakeQuotes()
        val state = newState(quotes = quotes)
        state.onTypeSelected(AssetType.STOCK)
        // 512880 是 ETF，自动识别会判成 FUND —— 但用户已经手选了股票
        state.onSymbolChanged("512880")
        advanceUntilIdle()

        // 先证明查询**真的跑过**：否则下面那条「类型没被改」在「整条链根本没发查询」时也成立
        // （删掉 onSymbolChanged 里的自动重启，本用例曾照样绿 —— 盲区，见类 KDoc 的驱动方式一节）。
        assertEquals(
            "ETF 代码必须真的查过一次（行情源按股票口径查，命中与否不影响类型仲裁）",
            1,
            quotes.stockCalls.size
        )
        assertEquals(
            "用户手选过 STOCK，输入 ETF 代码不得被自动改回 FUND（#21 原症状）",
            AssetType.STOCK,
            state.ui.value.selectedType
        )
        assertTrue("手选标记必须置位", state.ui.value.userPickedType)
    }

    @Test
    fun `手选类型下撞码只改写形态不弹窗`() = runTest {
        val quotes = FakeQuotes()
        val state = newState(quotes = quotes)
        state.onTypeSelected(AssetType.FUND)
        state.onSymbolChanged("127110")
        advanceUntilIdle()

        assertNull(
            "用户已手选类型，撞码不该再弹二选一",
            state.ui.value.ambiguousChoice
        )
        assertEquals(
            "纯数字在 FUND 类型下必须改写成 fund_ 形态，否则保存时被校验拦住",
            "fund_127110",
            state.ui.value.symbol
        )
        assertEquals(
            "手选 FUND 只查基金源，不该问股票源",
            0,
            quotes.stockCalls.size
        )
    }

    // ==================== 规则 3：未手选时自动定类型 ====================

    @Test
    fun `未手选类型时按代码自动定类型`() = runTest {
        val state = newState()
        state.onSymbolChanged("512880")   // ETF
        advanceUntilIdle()

        assertEquals(
            "没手选过类型时，ETF 代码应自动落成 FUND",
            AssetType.FUND,
            state.ui.value.selectedType
        )
        assertFalse(state.ui.value.userPickedType)
    }

    // ==================== 规则 4 / 5：币种（#14）====================

    @Test
    fun `切类型只覆盖未手改的币种`() = runTest {
        val state = newState()
        state.onCurrencyChanged("USD")
        state.onTypeSelected(AssetType.CRYPTO)
        assertEquals("手改过币种，切类型不得打回默认", "USD", state.ui.value.currency)
        state.onTypeSelected(AssetType.FUND)
        assertEquals("切到 FUND 也不得覆盖手改的 USD", "USD", state.ui.value.currency)
    }

    @Test
    fun `未手改币种时切类型跟随默认`() = runTest {
        val state = newState()
        assertEquals("初始类型 STOCK → CNY", "CNY", state.ui.value.currency)
        state.onTypeSelected(AssetType.CRYPTO)
        assertEquals("CRYPTO 默认 USD", "USD", state.ui.value.currency)
        state.onTypeSelected(AssetType.FUND)
        assertEquals("FUND 默认 CNY", "CNY", state.ui.value.currency)
    }

    @Test
    fun `识别出美股时在防抖之前就把币种切成USD`() = runTest {
        val quotes = FakeQuotes()
        val state = newState(quotes = quotes, debounceMs = 500L)
        state.onSymbolChanged("usSPY")

        // 只前进 100ms：还在 delay(500) 里，一次查询都没发
        advanceTimeBy(100)

        assertEquals(
            "美股识别必须**立即**置 USD：原实现是一条独立的 LaunchedEffect，不受 500ms 防抖；" +
                "若挪到 delay 之后，用户输 usSPY 要等半秒才变 USD（行为变更）",
            "USD",
            state.ui.value.currency
        )
        assertEquals("此刻还不该发查询", 0, quotes.stockCalls.size)

        advanceUntilIdle()
        assertEquals("防抖结束后才查一次", 1, quotes.stockCalls.size)
    }

    // ==================== 规则 6：账户仲裁 ====================

    @Test
    fun `切类型只替换未手改的账户`() = runTest {
        val prefs = FakePrefs().apply { accounts[AssetType.FUND] = "基金账户" }
        val state = newState(prefs = prefs)
        state.onAccountChanged("券商A")
        state.onTypeSelected(AssetType.FUND)
        assertEquals(
            "用户自己敲进去的账户绝不能被类型变化冲掉",
            "券商A",
            state.ui.value.account
        )
    }

    @Test
    fun `切类型替换未手改的账户为类型记忆值`() = runTest {
        val prefs = FakePrefs().apply { accounts[AssetType.FUND] = "基金账户" }
        val state = newState(prefs = prefs)
        state.onTypeSelected(AssetType.FUND)
        assertEquals("没碰过账户时按类型换预填值", "基金账户", state.ui.value.account)
    }

    // ==================== 规则 7：换代码清自动填值（#1 / #10）====================

    @Test
    fun `换代码清掉自动填的名称保留手改的单价`() = runTest {
        val quotes = FakeQuotes().apply { stockResult = Result.success(quote("贵州茅台", 1500.0)) }
        val state = newState(quotes = quotes)

        state.onSymbolChanged("600519")
        advanceUntilIdle()
        assertEquals("行情应自动带出名称", "贵州茅台", state.ui.value.name)
        assertEquals("行情应自动带出单价", "1500.0", state.ui.value.purchasePrice)

        // 用户手改单价 → 不再是自动填值
        state.onPriceChanged("1480")

        // 新代码让股票源「明确查无此码」：这样名称只会被清空，
        // 不会被下一轮行情重新填回来（否则测的是「被覆盖」而不是「被清掉」）
        quotes.stockResult = Result.failure(StockCodeNotFoundException("000001"))
        state.onSymbolChanged("000001")
        advanceUntilIdle()

        assertEquals(
            "自动带出的名称必须清掉，否则换成平安银行后名称还挂着贵州茅台（#1）",
            "",
            state.ui.value.name
        )
        assertEquals(
            "用户手改过的单价必须保留（#10）",
            "1480",
            state.ui.value.purchasePrice
        )
    }

    @Test
    fun `手改过的名称不被新行情覆盖`() = runTest {
        val quotes = FakeQuotes().apply { stockResult = Result.success(quote("贵州茅台", 1500.0)) }
        val state = newState(quotes = quotes)

        state.onSymbolChanged("600519")
        advanceUntilIdle()
        state.onNameChanged("我的茅台")

        quotes.stockResult = Result.success(quote("平安银行", 11.0))
        state.onSymbolChanged("000001")
        advanceUntilIdle()

        // 先证明「新行情确实回来了」：两次查询都发过、第二次查的就是 000001。
        // 少了这条，「名称没被覆盖」在「根本没发第二次查询」时也成立（同一个盲区）。
        assertEquals(
            "两次输入代码都必须真的发过查询，第二次查的是新代码",
            listOf("600519", "000001"),
            quotes.stockCalls
        )
        assertEquals("用户手填的名称不得被新行情覆盖", "我的茅台", state.ui.value.name)
    }

    // ==================== 规则 8：fund_ 转债改写 + 只重启一轮 ====================

    @Test
    fun `fund_深市转债改写成场内形态且只查一次`() = runTest {
        val quotes = FakeQuotes().apply {
            stockResult = Result.success(quote("广核转债", 120.0))
        }
        val state = newState(quotes = quotes)
        state.onTypeSelected(AssetType.STOCK)
        state.onSymbolChanged("fund_127110")
        advanceUntilIdle()

        assertEquals(
            "fund_ + 深市转债必须先改写成场内形态，否则会被前缀判成场外基金、保存出永远取不到价的坏行",
            "sz127110",
            state.ui.value.symbol
        )
        assertEquals(
            "改写后必须**重启一轮**再查（原实现靠 LaunchedEffect 的 key 变化，普通类没有这个机制）",
            1,
            quotes.stockCalls.size
        )
        assertEquals(
            "而且只查一次 —— 重启不能变成死循环",
            "sz127110",
            quotes.stockCalls.single()
        )
    }

    // ==================== 规则 9：撞码二选一 ====================

    @Test
    fun `撞码双命中弹窗_选择后按代码记住`() = runTest {
        val quotes = FakeQuotes().apply {
            stockResult = Result.success(quote("广核转债", 120.0))
            fundResult = fund("广核债基", 1.05)
        }
        val prefs = FakePrefs()
        val state = newState(quotes = quotes, prefs = prefs)

        state.onSymbolChanged("127110")
        advanceUntilIdle()

        assertNotNull("两个源都命中时必须弹二选一，不能替用户猜", state.ui.value.ambiguousChoice)

        state.resolveAmbiguousAsStock()
        assertNull("选完要关掉弹窗", state.ui.value.ambiguousChoice)
        assertEquals(
            "选择必须按 6 位代码记住，下次同码不再询问",
            AssetType.STOCK,
            prefs.choices["127110"]
        )
        assertEquals(
            "127 是深市转债段 → sz 前缀（代码里 bondSymbolFor 按 SH_CONVERTIBLE_BOND_PREFIXES 判，127 不在其中）",
            "sz127110",
            state.ui.value.symbol
        )
        assertEquals("类型落成 STOCK", AssetType.STOCK, state.ui.value.selectedType)
    }

    @Test
    fun `撞码有记忆时不弹窗直接按记忆查`() = runTest {
        val quotes = FakeQuotes().apply { fundResult = fund("广核债基", 1.05) }
        val prefs = FakePrefs().apply { choices["127110"] = AssetType.FUND }
        val state = newState(quotes = quotes, prefs = prefs)

        state.onSymbolChanged("127110")
        advanceUntilIdle()

        assertNull("记过就直接用，不再弹窗", state.ui.value.ambiguousChoice)
        assertEquals("按记忆类型查基金源", listOf("127110"), quotes.fundCalls)
        assertEquals(
            "记住 FUND → 代码落成 fund_ 形态",
            "fund_127110",
            state.ui.value.symbol
        )
    }

    // ==================== 规则 10：回落口径（#3）====================

    @Test
    fun `股票源明确查无此码才回落基金源`() = runTest {
        val quotes = FakeQuotes().apply {
            stockResult = Result.failure(StockCodeNotFoundException("600519"))
            fundResult = fund("某某基金", 1.2)
        }
        val state = newState(quotes = quotes)
        state.onSymbolChanged("600519")
        advanceUntilIdle()

        assertTrue(
            "源明确应答查无此码 → 允许回落基金源（003537 那类号段判不出的）",
            quotes.fundCalls.isNotEmpty()
        )
    }

    @Test
    fun `网络失败不回落基金源也不改类型`() = runTest {
        val quotes = FakeQuotes().apply {
            stockResult = Result.failure(RuntimeException("timeout"))
        }
        val state = newState(quotes = quotes)
        state.onSymbolChanged("600519")
        advanceUntilIdle()

        assertTrue(
            "网络失败不是「这不是股票」的证据，绝不能借钱给基金源 —— 否则 000001 平安银行" +
                "会被静默纠成同码基金、按基金净值永久计价（#3）",
            quotes.fundCalls.isEmpty()
        )
        assertEquals("类型保持 STOCK", AssetType.STOCK, state.ui.value.selectedType)
        assertEquals(
            "提示文案必须区分「暂时不可用」与「查无此码」",
            "行情源暂时不可用，请稍后重试或手动输入名称",
            state.ui.value.loadError
        )
    }

    // ==================== 规则 11：取消传播 ====================

    @Test
    fun `取消原样上抛不吞成loadError`() = runTest {
        val quotes = FakeQuotes().apply {
            stockFailure = CancellationException("onStop")
        }
        val state = newState(quotes = quotes)
        state.onSymbolChanged("600519")
        advanceUntilIdle()

        assertNull(
            "CancellationException 必须原样重抛（项目铁律），不能被 catch 成「网络错误」",
            state.ui.value.loadError
        )
        assertFalse("取消后不能留在转圈状态", state.ui.value.isLoading)
    }

    // ==================== 规则 12 / 13：防抖 + 立即清卡片 ====================

    @Test
    fun `防抖_停手之后才发一次请求`() = runTest {
        val quotes = FakeQuotes()
        val state = newState(quotes = quotes, debounceMs = 500L)
        state.onSymbolChanged("600519")

        advanceTimeBy(499)
        runCurrent()
        assertEquals("499ms 时还不该发请求", 0, quotes.stockCalls.size)
        advanceTimeBy(1)
        // advanceTimeBy 只跑「严格早于目标时刻」的任务，settle 在 500 那一刻的还得 runCurrent
        runCurrent()
        assertEquals("满 500ms 才发一次", 1, quotes.stockCalls.size)
        advanceUntilIdle()
        assertEquals("连续输入只该产生一次请求（#6）", 1, quotes.stockCalls.size)
    }

    @Test
    fun `代码变化立即清掉旧卡片`() = runTest {
        val quotes = FakeQuotes().apply { stockResult = Result.success(quote("贵州茅台", 1500.0)) }
        val state = newState(quotes = quotes, debounceMs = 500L)

        state.onSymbolChanged("600519")
        advanceUntilIdle()
        assertNotNull("先让卡片有值", state.ui.value.stockInfo)

        state.onSymbolChanged("000001")
        advanceTimeBy(1)   // 还在防抖窗口内

        assertNull(
            "旧卡片必须在 debounce **之前**就清掉，否则会残留上一条代码的行情",
            state.ui.value.stockInfo
        )
        assertNull(state.ui.value.loadError)
    }

    // ==================== 规则 14：余额负号（R23）====================

    @Test
    fun `加密货币允许负余额_其它类型不允许`() = runTest {
        val state = newState()
        state.onTypeSelected(AssetType.CRYPTO)
        state.onBalanceChanged("-1.5")
        assertEquals("加密借币/欠币必须能录负数（#12）", "-1.5", state.ui.value.balance)

        state.onTypeSelected(AssetType.STOCK)
        state.onBalanceChanged("-1.5")
        assertFalse(
            "非加密类型输入负数必须被 sanitize 掉，否则持仓符号会反",
            state.ui.value.balance.startsWith("-")
        )
    }

    // ==================== 规则 15 / 16：提交口径与脏判定 ====================

    @Test
    fun `构造口径与buildAssetFromInput完全一致`() = runTest {
        val state = newState()
        state.onTypeSelected(AssetType.STOCK)
        state.onSymbolChanged("600519")
        state.onNameChanged("贵州茅台")
        state.onAccountChanged("券商A")
        state.onBalanceChanged("100")
        state.onPriceChanged("1500")

        val fromState = state.buildForSave()
        val direct = buildAssetFromInput(
            selectedType = AssetType.STOCK,
            name = "贵州茅台",
            symbol = "600519",
            account = "券商A",
            balance = "100",
            purchasePrice = "1500",
            interestRate = "",
            notes = "",
            fundPrice = null,
            stockPrice = null,
            currency = "CNY",
            dueDate = null
        )

        assertEquals("类型", direct.type, fromState.type)
        assertEquals("名称", direct.name, fromState.name)
        assertEquals("代码", direct.symbol, fromState.symbol)
        assertEquals("账户", direct.account, fromState.account)
        assertEquals("数量", direct.balance, fromState.balance, 1e-9)
        assertEquals("单价", direct.purchasePrice, fromState.purchasePrice, 1e-9)
    }

    @Test
    fun `名称留空时用代码兜底`() = runTest {
        val state = newState()
        state.onSymbolChanged("600519")
        state.onAccountChanged("券商A")
        state.onBalanceChanged("1")

        assertEquals("名称留空用代码兜底（行情取不到也能保存）", "600519", state.buildForSave().name)
    }

    @Test
    fun `重复持仓提示不带type过滤`() = runTest {
        val existing = listOf(
            Asset(id = 1L, name = "某某", type = AssetType.FUND, symbol = "600519", account = "券商A", balance = 1.0)
        )
        val state = newState()
        state.onTypeSelected(AssetType.STOCK)
        state.onSymbolChanged("600519")
        state.onAccountChanged("券商A")

        assertNotNull(
            "保存侧只按 (symbol, account) 合并、不看 type；提示若按 type 过滤，" +
                "就会出现「没提示、却悄悄并进已有资产」的静默合并（#2）",
            state.duplicateWarning(existing)
        )
        assertNull(
            "不同账户必须不提示",
            state.duplicateWarning(
                listOf(existing.first().copy(account = "另一个账户"))
            )
        )
    }

    @Test
    fun `表单脏判定不含预填账户`() = runTest {
        val prefs = FakePrefs().apply { accounts[AssetType.STOCK] = "券商A" }
        val state = newState(prefs = prefs)

        assertFalse(
            "账户是当前类型的预填值，一打开就判脏会让每次关闭都弹「放弃填写」",
            state.isFormDirty()
        )
        state.onBalanceChanged("1")
        assertTrue("填了数量才算脏", state.isFormDirty())
    }

    @Test
    fun `saveError可被清掉_对应界面markTouched`() = runTest {
        val state = newState()
        state.setSaveError("请检查：账户/平台")
        assertEquals("请检查：账户/平台", state.ui.value.saveError)
        state.clearSaveError()
        assertNull("用户改了任意字段就把底部旧提示撤掉（#11）", state.ui.value.saveError)
    }

    // ==================== 「谁触发查询」的契约（QA 指出：原 25 例全是手工补 startSymbolLookup）====================

    /**
     * 这一组**按生产接线顺序**驱动：只在开头模拟一次「首次组合」，之后全靠
     * [AddAssetFormState.onSymbolChanged] / [onTypeSelected] 自己的重启。
     *
     * 为什么必须单独有一组：2026-12-11 出现过「重启责任交给 Compose 的 key」的写法，
     * 结果**编译绿、2437 例单测全绿、完整门禁绿，而输入代码后一次查询都不发**。
     * 原 25 例每例都手工补一次 `startSymbolLookup()`，所以全都发现不了。
     */
    @Test
    fun `代码变化后自动发一次查询_不依赖外部再次启动`() = runTest {
        val quotes = FakeQuotes().apply { stockResult = Result.success(quote("贵州茅台", 1500.0)) }
        val state = newState(quotes = quotes)

        // = Composable 的首次组合（symbol 为空，runLookup 立即返回）
        state.startSymbolLookup()
        advanceUntilIdle()
        assertEquals("空代码不该发请求", 0, quotes.stockCalls.size)

        // 用户输入代码：**不再手工调 startSymbolLookup()**
        state.onSymbolChanged("600519")
        advanceUntilIdle()

        assertEquals(
            "输入代码后必须自动发一次查询。为零就说明「谁触发查询」断了 —— " +
                "那种断法门禁抓不到（JVM 里没有 Compose 的 key 机制）",
            1,
            quotes.stockCalls.size
        )
        assertEquals("行情应回填名称", "贵州茅台", state.ui.value.name)
    }

    @Test
    fun `切类型后自动重查`() = runTest {
        val quotes = FakeQuotes().apply { stockResult = Result.success(quote("贵州茅台", 1500.0)) }
        val state = newState(quotes = quotes)

        state.onSymbolChanged("600519")
        advanceUntilIdle()
        assertEquals(1, quotes.stockCalls.size)

        state.onTypeSelected(AssetType.FUND)
        advanceUntilIdle()
        assertTrue(
            "切类型后应重查（原实现靠 LaunchedEffect 的 selectedType key 重启）",
            quotes.stockCalls.size >= 2 || quotes.fundCalls.isNotEmpty()
        )
    }

    @Test
    fun `重复点同一个类型不重复查询`() = runTest {
        val quotes = FakeQuotes()
        val state = newState(quotes = quotes)
        state.onSymbolChanged("600519")
        advanceUntilIdle()
        val before = quotes.stockCalls.size + quotes.fundCalls.size

        state.onTypeSelected(AssetType.STOCK)   // 与当前类型相同
        advanceUntilIdle()

        assertEquals(
            "类型没变就不该白发一次网络请求",
            before,
            quotes.stockCalls.size + quotes.fundCalls.size
        )
    }

    // ==================== QA 指出的两处「后半没断言」====================

    @Test
    fun `自动定类型时同步换预填账户`() = runTest {
        val prefs = FakePrefs().apply { accounts[AssetType.FUND] = "基金账户" }
        val state = newState(prefs = prefs)

        // 512880 是 ETF → 自动落 FUND，并且必须按新类型换预填账户（原 runLookup 里 applyAccountForType）
        state.onSymbolChanged("512880")
        advanceUntilIdle()

        assertEquals(AssetType.FUND, state.ui.value.selectedType)
        assertEquals(
            "代码自动改类型时必须同步换预填账户，否则用户会把基金记到股票的账户上",
            "基金账户",
            state.ui.value.account
        )
    }

    @Test
    fun `手改过币种时美股识别不覆盖`() = runTest {
        // 必须让查询**真的跑起来**：否则「币种没变」只能证明"什么都没发生"，
        // 整条链死了这例照样绿 —— 那种断言挡不住任何东西。
        val quotes = FakeQuotes().apply {
            stockResult = Result.success(quote("SPY", 520.0))
        }
        val state = newState(quotes = quotes)

        state.onCurrencyChanged("HKD")
        state.onSymbolChanged("usSPY")
        advanceUntilIdle()

        assertEquals(
            "美股识别必须真的跑过（查一次），否则这条断言区分不了「被挡住」与「根本没跑」",
            1,
            quotes.stockCalls.size
        )
        assertEquals(
            "用户手改过币种，美股识别不得自作主张置 USD（#14 的同一条规则）",
            "HKD",
            state.ui.value.currency
        )
    }

    @Test
    fun `校验结果与保存同一口径`() = runTest {
        val state = newState()
        state.onSymbolChanged("600519")
        state.onAccountChanged("券商A")
        // 数量非法
        state.onBalanceChanged("abc")

        val errors = state.errors()
        assertNotNull("数量非法必须报错", errors.balance)
        assertFalse(errors.isValid)
        assertNotEquals(
            "「能否提交」与字段红字读同一份结果，不可能互相打架",
            null,
            errors.summary
        )
    }

    // ==================== 配置变更恢复：草稿往返 ====================

    @Test
    fun `旋屏重建后用户输入与交互标记从草稿恢复`() = runTest {
        val prefs = FakePrefs()
        val first = newState(prefs = prefs)
        first.onTypeSelected(AssetType.FUND)
        first.onNameChanged("易方达蓝筹")
        first.onSymbolChanged("005827")
        first.onAccountChanged("支付宝")
        first.onBalanceChanged("123.45")
        first.onPriceChanged("2.5000")
        first.onNotesChanged("备注")
        first.onCurrencyChanged("USD")

        val draft = first.snapshotDraft()
        val restored = AddAssetFormState(
            quotes = FakeQuotes(),
            prefs = prefs,
            dispatcher = StandardTestDispatcher(testScheduler),
            debounceMs = 0L,
            restored = draft
        )
        val ui = restored.ui.value
        assertEquals(AssetType.FUND, ui.selectedType)
        assertEquals("易方达蓝筹", ui.name)
        assertEquals("005827", ui.symbol)
        assertEquals("支付宝", ui.account)
        assertEquals("123.45", ui.balance)
        assertEquals("2.5000", ui.purchasePrice)
        assertEquals("备注", ui.notes)
        assertEquals("USD", ui.currency)
        assertTrue("手选类型标记必须保留", ui.userPickedType)
        assertTrue("手改币种标记必须保留", ui.currencyTouched)
        assertTrue("手改账户标记必须保留", ui.accountTouched)
        assertTrue("恢复后的表单仍算脏，返回键应弹放弃确认", restored.isFormDirty())
        // 行情结果不进草稿：恢复后由首帧查询重新拉取
        assertNull(ui.stockInfo)
        assertNull(ui.fundInfo)
    }
}
