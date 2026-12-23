package com.example.stockdiary.ui.dialogs

import com.example.stockdiary.database.Asset
import com.example.stockdiary.database.AssetType
import com.example.stockdiary.data.prefs.DashboardPreferencesManager
import com.example.stockdiary.data.repository.AssetQuoteRepository
import com.example.stockdiary.data.repository.FundQuote
import com.example.stockdiary.data.repository.StockCodeNotFoundException
import com.example.stockdiary.data.repository.StockQuote
import com.example.stockdiary.utils.StockCodeManager
import com.example.stockdiary.utils.StockCodeManager.CodeCategory
import com.example.stockdiary.utils.SymbolPolicy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * 行情查询的**可替换面**。
 *
 * 存在的理由和 `network/FundDividendApiService` 的 `HtmlFetcher` 同构：把 I/O 抽成接口，
 * 测试就能注入「三种结局 × 两个源」的假实现，而不必让单测真的联网。
 *
 * 生产实现就是 `data/repository/AssetQuoteRepository`（它 `: QuoteLookup`，方法体一行未改）。
 */
internal interface QuoteLookup {
    suspend fun stockQuote(formattedCode: String): Result<StockQuote>
    suspend fun fundQuote(symbol: String): FundQuote?
    suspend fun fundQuoteWithCache(symbol: String): Result<FundQuote?>
    fun formatStockCode(raw: String): String
}

/**
 * 录入弹窗需要的**四个单字段偏好读写**。
 *
 * 刻意不把 `DashboardPreferencesManager` 整个塞进状态类：
 * ① 它是 `SharedPreferences` 的实现，JVM 单测造不出来，状态类就不可测；
 * ② 只暴露这四个方法，等于在类型层面钉死 `AGENTS.md` 的硬规则
 *    「偏好只走单字段读写，禁止整块 `savePreferences` 回写」——整块回写会冲掉对方刚改的字段。
 */
internal interface FormPreferences {
    fun loadLastAssetAccount(type: AssetType): String
    fun saveLastAssetAccount(type: AssetType, account: String)
    fun loadAmbiguousCodeChoice(code: String): AssetType?
    fun saveAmbiguousCodeChoice(code: String, type: AssetType)
}

/**
 * 撞码二选一的待确认信息。
 *
 * 只有股票源与基金源**都**命中时才会出现；两份行情都带名称/价格，用户选完后直接回填
 * 对应那一份，不再重新请求。
 *
 * 名字带 `Form` 是 8a/8b 接线期留下的：当时 `AddAssetDialog.kt` 里还有一个 file-private 的同名
 * 类并存，需要区分。接线完成后那边已删，现在全仓只有这一个 `AmbiguousChoice` 语义的类型。
 */
internal data class AmbiguousFormChoice(
    val digits: String,
    val stock: StockQuote,
    val fund: FundQuote
)

/**
 * 用户可见的表单快照。Composable 只读这一个（单向数据流）。
 *
 * **派生值不放进来**：`errors` / `duplicateWarning` 仍是 Composable 侧 `derivedStateOf`
 * 的纯函数输出，塞进快照会制造第二份真相，而且每次 `copy` 都要重算一遍。
 */
internal data class AddAssetFormUi(
    val selectedType: AssetType = AssetType.STOCK,
    val name: String = "",
    val symbol: String = "",
    val account: String = "",
    val balance: String = "",
    val purchasePrice: String = "",
    val notes: String = "",
    val interestRate: String = "",
    val currency: String = defaultCurrencyForType(AssetType.STOCK),
    val dueDate: String? = null,
    val isLoading: Boolean = false,
    val loadError: String? = null,
    val saveError: String? = null,
    val stockInfo: StockQuote? = null,
    val fundInfo: FundQuote? = null,
    val ambiguousChoice: AmbiguousFormChoice? = null,
    /**
     * 行情自动填入的名称标记。用户手改名称后置 null —— 换代码时才只清「仍是自动填的」那一项（#1）。
     */
    val autoFilledName: String? = null,
    /** 行情自动填入的单价标记（#10）。UI 用它判「已按行情价自动填充」。 */
    val autoFilledPrice: String? = null,
    val detectedCategory: CodeCategory? = null,
    /** 用户是否手动选过类型：一旦为 true，代码自动识别不再覆盖（#21）。 */
    val userPickedType: Boolean = false,
    /** 用户是否手动改过币种：切类型时只在 false 时给默认值（#14）。 */
    val currencyTouched: Boolean = false,
    /** 用户是否手动改过账户：切类型时只替换未被手改的预填值。 */
    val accountTouched: Boolean = false
) {
    /** 代码输入框是否可见（存款/负债没有代码）。 */
    val symbolVisible: Boolean
        get() = selectedType == AssetType.STOCK ||
            selectedType == AssetType.FUND ||
            selectedType == AssetType.CRYPTO

    /** 参考单价是否可见。 */
    val showPrice: Boolean
        get() = selectedType == AssetType.STOCK ||
            selectedType == AssetType.FUND ||
            selectedType == AssetType.CRYPTO

    /** 年利率是否可见。 */
    val showRate: Boolean
        get() = selectedType == AssetType.BANK_DEPOSIT || selectedType == AssetType.LOAN

    /** 到期日是否可见。 */
    val showDueDate: Boolean
        get() = selectedType == AssetType.BANK_DEPOSIT || selectedType.isLiability

    /** 是否「已按行情价自动填充」——只有仍等于自动填值时才是 true（#10）。 */
    val isPriceAutoFilled: Boolean
        get() = autoFilledPrice != null && purchasePrice == autoFilledPrice
}

/**
 * 「添加资产」弹窗的状态机。
 *
 * ## 这个类为什么存在
 *
 * 原来 20 多个 `remember { mutableStateOf(...) }` 全挂在 Composable 里，于是：
 * - 状态**不是任何可持有的对象**，JVM 单测够不着（Compose UI 测试只在
 *   `androidTestImplementation`，门禁只跑 `testDebugUnitTest`）；
 * - 五个「用户意图覆盖机器识别」的仲裁标记（`userPickedType` / `currencyTouched` /
 *   `accountTouched` / `autoFilledName` / `autoFilledPrice`）是 **#1 / #10 / #14 / #21**
 *   四个历史 bug 的共同载体，却一直零覆盖；
 * - 三个 `LaunchedEffect` 的取消-重启语义只能靠读源码确认。
 *
 * 抽成普通类之后 refresh/query 都成了可注入的函数，注册在下方的【迁移规则】全部可在
 * JVM 里逐条断言。
 *
 * ## 迁移规则（每条对应 `AddAssetFormStateTest` 的一个用例，改行为必须先改这里）
 *
 * | # | 规则 | 历史 bug |
 * |---|---|---|
 * | 1 | 手选类型后，代码自动识别不得覆盖 `selectedType` | #21 |
 * | 2 | 手选类型遇到撞码：只改写成该类型规范形态，不弹窗、不套记忆 | #21 |
 * | 3 | 未手选类型时按 `detectCode` 自动定类型，并同步换预填账户 | — |
 * | 4 | 切类型只在「币种没被手改过」时给默认值 | #14 |
 * | 5 | 识别出美股时**立即**置 USD（在 debounce 之前），且不覆盖手改 | #14 |
 * | 6 | 切类型只替换「账户没被手改过」的预填值 | — |
 * | 7 | 换代码只清「仍等于自动填值」的名称/单价，手填手改的保留 | #1 / #10 |
 * | 8 | `fund_` + 深市转债先改写成场内形态再查，且**只重启一轮** | — |
 * | 9 | 撞码双命中 → 弹窗；用户选择按 6 位代码记住 | #4 |
 * | 10 | 只有股票源 NOT_FOUND 才回落基金源；网络失败**不回落**、也不改类型 | #3 |
 * | 11 | 取消原样上抛，不吞成 `loadError` | — |
 * | 12 | 防抖：连续输入只在停手后发一次请求 | #6 |
 * | 13 | 代码变化**立即**清旧卡片（在 debounce 之前） | — |
 *
 * ## 不搬进来的东西（刻意）
 *
 * `isSaving`（UI 的重入锁）、`touched`（纯展示态）、`showExitConfirm` / `*Expanded` /
 * `FocusRequester`（纯 Compose 形态）、`errors` / `duplicateWarning`（派生值）。
 *
 * @param quotes 行情查询端口（生产 = `AssetQuoteRepository`）。
 * @param prefs 四个单字段偏好读写（生产 = `DashboardPreferencesManager`）。
 * @param initialType 初始资产类型，恒为 STOCK（弹窗约定）。
 * @param dispatcher 内部协程调度器。默认 `Dispatchers.Main.immediate`，测试传
 *   `StandardTestDispatcher` —— 这是本类唯一需要的"测试注入"。
 * @param debounceMs 代码查询防抖时长，测试传 0。
 */
/**
 * 旋屏 / Activity 重建时保存的表单草稿：只含用户可编辑字段与交互标记。
 *
 * 行情结果（stockInfo / fundInfo / ambiguousChoice）不保存——重建后首帧的代码查询会重新拉取；
 * 保存它们既要处理不可序列化类型，也会让旧价跨重建常驻。
 */
internal data class AddAssetFormDraft(
    val selectedType: AssetType = AssetType.STOCK,
    val name: String = "",
    val symbol: String = "",
    val account: String = "",
    val balance: String = "",
    val purchasePrice: String = "",
    val notes: String = "",
    val interestRate: String = "",
    val currency: String = "CNY",
    val dueDate: String? = null,
    val autoFilledName: String? = null,
    val autoFilledPrice: String? = null,
    val detectedCategory: CodeCategory? = null,
    val userPickedType: Boolean = false,
    val currencyTouched: Boolean = false,
    val accountTouched: Boolean = false
) : java.io.Serializable

internal class AddAssetFormState(
    private val quotes: QuoteLookup,
    private val prefs: FormPreferences,
    initialType: AssetType = AssetType.STOCK,
    private val dispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val debounceMs: Long = DEFAULT_SYMBOL_DEBOUNCE_MS,
    restored: AddAssetFormDraft? = null
) {

    private val scope = CoroutineScope(SupervisorJob() + dispatcher)

    private var lookupJob: Job? = null

    /**
     * 当前类型的「记忆账户」：`isFormDirty()` 拿它当比较基准，账户预填值变了不算用户填过。
     *
     * 刻意**不放**进 [AddAssetFormUi]：UI 不需要读它，放进去就是第二份真相。
     */
    private var lastUsedAccount: String = prefs.loadLastAssetAccount(initialType)

    private val _ui = MutableStateFlow(
        restored?.let { draft ->
            AddAssetFormUi(
                selectedType = draft.selectedType,
                name = draft.name,
                symbol = draft.symbol,
                account = draft.account,
                balance = draft.balance,
                purchasePrice = draft.purchasePrice,
                notes = draft.notes,
                interestRate = draft.interestRate,
                currency = draft.currency.ifBlank { defaultCurrencyForType(draft.selectedType) },
                dueDate = draft.dueDate,
                autoFilledName = draft.autoFilledName,
                autoFilledPrice = draft.autoFilledPrice,
                detectedCategory = draft.detectedCategory,
                userPickedType = draft.userPickedType,
                currencyTouched = draft.currencyTouched,
                accountTouched = draft.accountTouched
            )
        } ?: AddAssetFormUi(
            selectedType = initialType,
            currency = defaultCurrencyForType(initialType),
            account = lastUsedAccount
        )
    )

    /** 保存当前用户输入，供 rememberSaveable 在配置变更 / 进程重建后还原。 */
    fun snapshotDraft(): AddAssetFormDraft {
        val s = _ui.value
        return AddAssetFormDraft(
            selectedType = s.selectedType,
            name = s.name,
            symbol = s.symbol,
            account = s.account,
            balance = s.balance,
            purchasePrice = s.purchasePrice,
            notes = s.notes,
            interestRate = s.interestRate,
            currency = s.currency,
            dueDate = s.dueDate,
            autoFilledName = s.autoFilledName,
            autoFilledPrice = s.autoFilledPrice,
            detectedCategory = s.detectedCategory,
            userPickedType = s.userPickedType,
            currencyTouched = s.currencyTouched,
            accountTouched = s.accountTouched
        )
    }

    /** 表单快照。Composable 用 `collectAsState()` 读它。 */
    val ui: StateFlow<AddAssetFormUi> = _ui.asStateFlow()

    // ==================== 用户输入（UI 只调这些，不直接改状态）====================

    /**
     * 用户点了类型 chip。
     *
     * 三件事必须同时发生，顺序也有意义：
     * ① 打上 `userPickedType` —— 之后代码自动识别不再覆盖（#21）；
     * ② 换预填账户（手改过的不动）；
     * ③ 币种按新类型给默认值（手改过的不动，#14）；
     * ④ 清掉上一个类型的行情卡片与错误。
     */
    fun onTypeSelected(type: AssetType) {
        val typeChanged = _ui.value.selectedType != type
        val touchedCurrency = _ui.value.currencyTouched
        _ui.update {
            it.copy(
                selectedType = type,
                userPickedType = true,
                currency = if (touchedCurrency) it.currency else defaultCurrencyForType(type),
                fundInfo = null,
                stockInfo = null,
                loadError = null
            )
        }
        applyAccountForType(type)
        // 类型真的变了才重启查询：重复点同一个 chip 不该白发一次网络请求。
        // **重启责任在类里，不靠 Compose 的 key** —— 靠 key 的那版曾让整条链在首帧后就死了，
        // 而 JVM 单测抓不到（测试是手工调 startSymbolLookup 的），见 6426113/8bbbca0。
        if (typeChanged) startSymbolLookup()
    }

    /**
     * 用户改了代码。
     *
     * 代码一变，由行情自动填入、且用户没手动改过的名称/单价必须立刻清掉，
     * 否则换成 000001 后名称还挂着「贵州茅台」（#1）。手填/手改的值保留（#10）。
     */
    fun onSymbolChanged(raw: String) {
        val symbolChanged = raw != _ui.value.symbol
        _ui.update { current ->
            val autoName = current.autoFilledName
            val autoPrice = current.autoFilledPrice
            current.copy(
                symbol = raw,
                detectedCategory = detectCode(raw),
                name = if (autoName != null && current.name == autoName) "" else current.name,
                autoFilledName = if (autoName != null && current.name == autoName) null else autoName,
                purchasePrice = if (autoPrice != null && current.purchasePrice == autoPrice) {
                    ""
                } else {
                    current.purchasePrice
                },
                autoFilledPrice = if (autoPrice != null && current.purchasePrice == autoPrice) {
                    null
                } else {
                    autoPrice
                }
            )
        }
        // 代码一变就重启查询（防抖在 runLookup 里，500ms 内继续输入会取消这一轮）。
        // 这一句是「输入代码就能查行情」的唯一触发点，删了整条链就是死的（见 6426113）。
        if (symbolChanged) startSymbolLookup()
    }

    /** 用户改了名称：不再算"行情自动填的"。 */
    fun onNameChanged(value: String) {
        _ui.update { current ->
            current.copy(
                name = value,
                autoFilledName = if (value != current.autoFilledName) null else current.autoFilledName
            )
        }
    }

    /** 用户改了账户：打上 `accountTouched`，之后切类型不再覆盖它。 */
    fun onAccountChanged(value: String) {
        _ui.update { it.copy(account = value, accountTouched = true) }
    }

    /**
     * 用户改了数量/金额。
     *
     * 加密货币允许负余额（借币/欠币，`Asset.kt` 已放开），其它类型不允许（#12）。
     */
    fun onBalanceChanged(value: String) {
        val allowNegative = _ui.value.selectedType == AssetType.CRYPTO
        _ui.update { it.copy(balance = sanitizeDecimalInput(value, allowNegative)) }
    }

    /** 用户改了单价：不再算"按行情价自动填充"（#10）。 */
    fun onPriceChanged(value: String) {
        val sanitized = sanitizeDecimalInput(value)
        _ui.update { current ->
            current.copy(
                purchasePrice = sanitized,
                autoFilledPrice = if (sanitized != current.autoFilledPrice) {
                    null
                } else {
                    current.autoFilledPrice
                }
            )
        }
    }

    /** 用户改了币种：打上 `currencyTouched`，之后切类型不再覆盖它（#14）。 */
    fun onCurrencyChanged(value: String) {
        _ui.update { it.copy(currency = value, currencyTouched = true) }
    }

    fun onInterestRateChanged(value: String) {
        _ui.update { it.copy(interestRate = sanitizeDecimalInput(value)) }
    }

    fun onNotesChanged(value: String) {
        _ui.update { it.copy(notes = value) }
    }

    fun onDueDateChanged(value: String?) {
        _ui.update { it.copy(dueDate = value) }
    }

    /** 用户改了任意字段就把底部旧汇总提示撤掉，避免「字段已修好底部还挂旧错」（#11）。 */
    fun clearSaveError() {
        _ui.update { it.copy(saveError = null) }
    }

    fun setSaveError(message: String?) {
        _ui.update { it.copy(saveError = message) }
    }

    // ==================== 撞码二选一 ====================

    /** 用户选择「记作可转债」：按 6 位代码记住，然后按股票口径落定。 */
    fun resolveAmbiguousAsStock() {
        val choice = _ui.value.ambiguousChoice ?: return
        prefs.saveAmbiguousCodeChoice(choice.digits, AssetType.STOCK)
        _ui.update { it.copy(ambiguousChoice = null) }
        applyAmbiguousResolution(choice.digits, AssetType.STOCK, choice.stock, null)
    }

    /** 用户选择「记作场外基金」：按 6 位代码记住，然后按基金口径落定。 */
    fun resolveAmbiguousAsFund() {
        val choice = _ui.value.ambiguousChoice ?: return
        prefs.saveAmbiguousCodeChoice(choice.digits, AssetType.FUND)
        _ui.update { it.copy(ambiguousChoice = null) }
        applyAmbiguousResolution(choice.digits, AssetType.FUND, null, choice.fund)
    }

    // ==================== 异步查询（替代原来三个 LaunchedEffect）====================

    /**
     * 开始一轮代码查询。**等价于 `LaunchedEffect(symbol, selectedType)` 的取消-重启语义**：
     * 先取消上一条 job，再起一条新的。
     *
     * **重启责任在本类**：[onSymbolChanged] 与 [onTypeSelected] 在值真的变化后调用本方法。
     * Composable 侧只需要 `LaunchedEffect(state) { startSymbolLookup() }` 打一次首帧。
     *
     * ## 历史：两个方向都错过，别只记一个
     *
     * - **把 key 收成只有 `state`**（`LaunchedEffect(state)`）：key 恒定 ⇒ effect 只在首帧跑一次
     *   ⇒ **输入代码后一次查询都不发**，而且编译绿、单测全绿、门禁全绿（JVM 里没有 Compose 的
     *   key 机制，测试又都手工调 `startSymbolLookup()`）。
     * - **把重启交回 Compose**（`LaunchedEffect(ui.symbol, ui.selectedType)`）：这是**能查的**，
     *   与改造前逐字对应；但它把触发逻辑留在框架里，单测够不着 —— 同一个坑下次仍会以别的形式回来。
     *
     * 现在的形态：触发点在 Kotlin 代码里，`AddAssetFormStateTest` 有 3 例契约测试
     * （**除首帧模拟外不手工调本方法**）把它钉住；删掉触发行会当场红。
     */
    fun startSymbolLookup() {
        lookupJob?.cancel()
        lookupJob = scope.launch { runLookup() }
    }

    /** 取消在途查询。只由 [dispose] 调用（弹窗收起 → Composable 侧 `onDispose` 走同一入口）。 */
    private fun stopSymbolLookup() {
        lookupJob?.cancel()
        lookupJob = null
    }

    /** 释放内部 scope。Composable 侧用 `DisposableEffect { onDispose { state.dispose() } }`。 */
    fun dispose() {
        stopSymbolLookup()
        scope.cancel()
    }

    /**
     * 一轮查询本体。**分支顺序逐字搬自原 `LaunchedEffect(symbol, selectedType)`**，
     * 只把 `symbol` / `selectedType` / `fundInfo` 这些读写换成 [_ui]。
     */
    private suspend fun runLookup() {
        // 最多两轮：第二轮只可能发生在「fund_ + 深市转债被改写成场内形态」之后。
        // 原实现靠 LaunchedEffect 的 key（symbol）变化让 Compose 自动重启；
        // 普通类没有这个机制，必须自己重启一轮，否则改写完就再也不查了。
        for (round in 0..1) {
            // ① 识别出美股立刻把币种切 USD —— **必须在 debounce 之前**。
            // 原实现是一条独立的 LaunchedEffect(detectedCategory)，不受 500ms 延迟；
            // 合并进主链时若放到 delay 之后，用户输 usSPY 要等半秒才变 USD（行为变更）。
            applyUsStockCurrency()
            // ② 立即清掉旧代码的行情显示，避免残留上一条代码的卡片（在 debounce 之前）
            _ui.update { it.copy(fundInfo = null, stockInfo = null, loadError = null) }

            val snapshot = _ui.value
            // ③ 存款/负债没有行情可查，切到这些类型时直接跳过，别白发一次网络请求
            if (!snapshot.symbolVisible || snapshot.symbol.isBlank()) return

            // ④ fund_ + 深市转债（123/127/128）：前缀是历史污染，先改写成场内形态再识别。
            // 不改写的话会被前缀判成场外基金，自动选中「基金」后保存出
            // FUND + fund_127110 这种天天基金查无此码、永远取不到价的坏行。
            if (round == 0 &&
                (snapshot.selectedType == AssetType.STOCK || snapshot.selectedType == AssetType.FUND) &&
                SymbolPolicy.isFundPrefixedDeepConvertibleBond(snapshot.symbol)
            ) {
                val target = SymbolPolicy.resolve(snapshot.selectedType, snapshot.symbol).symbol
                if (snapshot.symbol != target) {
                    _ui.update { it.copy(symbol = target, detectedCategory = detectCode(target)) }
                    continue
                }
            }

            // ⑤ 防抖：连续输入时上一轮 job 会被取消，delay 被打断不查；
            // 只有停手 500ms 后这一轮才会真正走到下面的查询。
            delay(debounceMs)

            // ⑥ 撞码（可转债权段与场外基金号段重叠）：不能再用号段猜类型，必须同时问两个源。
            // 必须在下面的「按分类自动定类型」之前拦截，否则会先被号段判成 STOCK。
            val ambiguous = ambiguousDigits(_ui.value.symbol)
            val typeNow = _ui.value.selectedType
            if (ambiguous != null && (typeNow == AssetType.STOCK || typeNow == AssetType.FUND)) {
                runAmbiguousBranch(ambiguous, typeNow)
                return
            }

            // ⑦ 分类未知 + 用户选了股票 + 代码够长 → 走行情门面兜底
            val category = _ui.value.detectedCategory
            if (category == null || category == CodeCategory.UNKNOWN) {
                val current = _ui.value
                if (current.symbol.length >= 4 && current.selectedType == AssetType.STOCK) {
                    _ui.update { it.copy(isLoading = true) }
                    try {
                        if (tryStockApi(quotes.formatStockCode(current.symbol)) !=
                            StockLookupOutcome.HIT
                        ) {
                            _ui.update { it.copy(loadError = "未找到该代码，请手动输入名称") }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        _ui.update { it.copy(loadError = "网络错误：${e.message}") }
                    } finally {
                        _ui.update { it.copy(isLoading = false) }
                    }
                }
                return
            }

            // ⑧ 自动设置资产类型：仅当用户没手动选过类型时才根据代码自动识别（#21）
            if (!_ui.value.userPickedType) {
                val detectedType = when (category) {
                    // 可转债是场内品种，新浪认 sz/sh 前缀：带前缀的保持原样，纯数字
                    // 123/127/128 段由 formatStockCode 补成 sz 前缀，自动落 STOCK 查股票源
                    CodeCategory.STOCK, CodeCategory.US_STOCK, CodeCategory.CONVERTIBLE_BOND ->
                        AssetType.STOCK
                    CodeCategory.ETF, CodeCategory.LOF, CodeCategory.EXCHANGE_FUND,
                    CodeCategory.OTC_FUND -> AssetType.FUND
                    else -> null
                }
                if (detectedType != null && detectedType != _ui.value.selectedType) {
                    _ui.update { it.copy(selectedType = detectedType) }
                    // 代码自动改类型时同样按新类型换预填账户，且不动用户手填的账户
                    applyAccountForType(detectedType)
                }
            }

            _ui.update { it.copy(isLoading = true) }
            try {
                when (category) {
                    // 股票/场内基金 → 走行情门面（多源容错 + 60s TTL + 单飞）
                    CodeCategory.STOCK, CodeCategory.US_STOCK, CodeCategory.CONVERTIBLE_BOND,
                    CodeCategory.ETF, CodeCategory.LOF, CodeCategory.EXCHANGE_FUND -> {
                        val stockOutcome = tryStockApi(quotes.formatStockCode(_ui.value.symbol))
                        if (stockOutcome != StockLookupOutcome.HIT) {
                            // 号段不总是对的（如 003537 招商招利宝货币落在深市股票 000-003 段），
                            // 但「股票源没取到」不等于「这不是股票」：网络/超时/熔断时回落基金源，
                            // 会把 000001 这类真实股票静默纠成同码基金、按基金净值永久计价。
                            // 只有源明确查无此码（NOT_FOUND）才允许回落，见 shouldFallbackToFundSource。
                            if (shouldFallbackToFundSource(category, _ui.value.symbol, stockOutcome)) {
                                tryFundApi()
                            } else if (stockOutcome == StockLookupOutcome.FAILED) {
                                _ui.update {
                                    it.copy(loadError = "行情源暂时不可用，请稍后重试或手动输入名称")
                                }
                            } else {
                                _ui.update { it.copy(loadError = "未找到该代码，请手动输入名称") }
                            }
                        }
                    }
                    // 场外基金 → 天天基金
                    CodeCategory.OTC_FUND -> tryFundApi()
                    else -> Unit
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _ui.update { it.copy(loadError = "网络错误：${e.message}") }
            } finally {
                _ui.update { it.copy(isLoading = false) }
            }
            return
        }
    }

    /** 撞码分支（原 `LaunchedEffect` 里的 ⑥ 段），三段子分支 + 双命中弹窗。 */
    private suspend fun runAmbiguousBranch(ambiguous: String, typeNow: AssetType) {
        _ui.update { it.copy(isLoading = true) }
        try {
            // ① 用户已手动点过类型 chip：以手动选择为准，不弹窗、不套记忆，
            //    只把代码改写成该类型的规范形态（否则 FUND + 纯数字会被校验拦住）。
            if (_ui.value.userPickedType) {
                if (typeNow == AssetType.STOCK) {
                    val target = bondSymbolFor(ambiguous)
                    if (_ui.value.symbol != target) _ui.update { it.copy(symbol = target) }
                    val (outcome, quote) = lookupStock(target)
                    applyAmbiguousResolution(ambiguous, AssetType.STOCK, quote, null)
                    if (outcome != StockLookupOutcome.HIT) {
                        _ui.update {
                            it.copy(
                                loadError = if (outcome == StockLookupOutcome.FAILED) {
                                    "行情源暂时不可用，请稍后重试或手动输入名称"
                                } else {
                                    "未找到该代码，请手动输入名称"
                                }
                            )
                        }
                    }
                } else {
                    val target = StockCodeManager.FUND_PREFIX + ambiguous
                    if (_ui.value.symbol != target) _ui.update { it.copy(symbol = target) }
                    val quote = lookupFund(ambiguous)
                    applyAmbiguousResolution(ambiguous, AssetType.FUND, null, quote)
                    if (quote == null) {
                        _ui.update { it.copy(loadError = "未找到该代码，请手动输入名称") }
                    }
                }
                return
            }

            // ② 用户选过并记住了：按记忆类型只查对应源，不再弹窗
            val remembered = prefs.loadAmbiguousCodeChoice(ambiguous)
            if (remembered != null) {
                when (remembered) {
                    AssetType.STOCK -> {
                        val (outcome, quote) = lookupStock(bondSymbolFor(ambiguous))
                        applyAmbiguousResolution(ambiguous, AssetType.STOCK, quote, null)
                        if (outcome != StockLookupOutcome.HIT) {
                            _ui.update {
                                it.copy(
                                    loadError = if (outcome == StockLookupOutcome.FAILED) {
                                        "行情源暂时不可用，请稍后重试或手动输入名称"
                                    } else {
                                        "未找到该代码，请手动输入名称"
                                    }
                                )
                            }
                        }
                    }
                    AssetType.FUND -> {
                        val quote = lookupFund(ambiguous)
                        applyAmbiguousResolution(ambiguous, AssetType.FUND, null, quote)
                        if (quote == null) {
                            _ui.update { it.copy(loadError = "未找到该代码，请手动输入名称") }
                        }
                    }
                    else -> Unit
                }
                return
            }

            // ③ 没记忆：两个源都问一遍
            val (stockOutcome, stockQuote) = lookupStock(bondSymbolFor(ambiguous))
            val fundQuote = lookupFund(ambiguous)
            when {
                // 两边都命中：不猜，弹一次二选一，选择按 6 位代码全局记住
                stockOutcome == StockLookupOutcome.HIT && stockQuote != null && fundQuote != null ->
                    _ui.update {
                        it.copy(
                            ambiguousChoice = AmbiguousFormChoice(ambiguous, stockQuote, fundQuote)
                        )
                    }
                // 只有股票源命中 → 可转债（按股票口径）
                stockOutcome == StockLookupOutcome.HIT && stockQuote != null ->
                    applyAmbiguousResolution(ambiguous, AssetType.STOCK, stockQuote, null)
                // 只有基金源命中 → 场外基金
                fundQuote != null ->
                    applyAmbiguousResolution(ambiguous, AssetType.FUND, null, fundQuote)
                // 两边都没命中：保持用户已选类型，不自动改
                else -> _ui.update {
                    it.copy(
                        loadError = if (stockOutcome == StockLookupOutcome.FAILED) {
                            "行情源暂时不可用，请稍后重试或手动输入名称"
                        } else {
                            "未找到该代码，请手动输入名称"
                        }
                    )
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            _ui.update { it.copy(loadError = "网络错误：${e.message}") }
        } finally {
            _ui.update { it.copy(isLoading = false) }
        }
    }

    // ==================== 提交 / 派生 ====================

    /**
     * 构造待保存的 [Asset]。
     *
     * 与 [validateAssetInput] 同一口径：名称留空 → 用代码兜底（行情取不到也能保存）。
     *
     * `Asset` 的 init 里有 `require(...)`，构造本身会抛异常——调用方必须 try/catch，
     * 否则就是整 App 崩溃（原来那段 try/catch 留在 Composable 里，本类只负责抛）。
     */
    fun buildForSave(): Asset {
        val s = _ui.value
        return buildAssetFromInput(
            selectedType = s.selectedType,
            // 与校验同一口径：名称留空 → 用代码兜底
            name = s.name.trim().ifBlank { s.symbol.trim().uppercase() },
            symbol = s.symbol,
            account = s.account,
            balance = s.balance,
            purchasePrice = s.purchasePrice,
            interestRate = s.interestRate,
            notes = s.notes,
            fundPrice = s.fundInfo?.price,
            stockPrice = s.stockInfo?.price,
            currency = s.currency,
            dueDate = s.dueDate,
            // 行情命中证据：号段判不出时（如 003537 招商招利宝货币落在深市股票段）
            // 由「只有基金源查到」纠正为基金。双命中时 buildAssetFromInput 维持号段判定，
            // 避免误伤 000001 平安银行。
            fundQuoteHit = s.fundInfo?.price?.let { it > 0.0 } == true,
            stockQuoteHit = s.stockInfo?.price?.let { it > 0.0 } == true,
            // 撞码且两个源都没查到时，按用户已选类型落库
            preserveSelectedType = ambiguousDigits(s.symbol) != null
        )
    }

    /** 校验结果。字段红字与「能否提交」读同一份，不可能互相打架。 */
    fun errors(): AssetInputErrors {
        val s = _ui.value
        return validateAssetInput(
            selectedType = s.selectedType,
            name = s.name.trim().ifBlank { s.symbol.trim().uppercase() },
            symbol = s.symbol,
            account = s.account,
            balance = s.balance,
            purchasePrice = s.purchasePrice,
            interestRate = s.interestRate,
            // 利率必填仅存款；贷款选填（留空表示不计息）
            rateRequired = s.selectedType == AssetType.BANK_DEPOSIT,
            // 撞码且两个源都没查到时，保持用户已选类型，不用号段把选择否掉
            preserveSelectedType = ambiguousDigits(s.symbol) != null
        )
    }

    /** 重复持仓提示（#2）。口径必须与保存时的 (symbol, account) 合并判定完全一致。 */
    fun duplicateWarning(existingAssets: List<Asset>): String? {
        val s = _ui.value
        return duplicateHoldingWarning(s.selectedType, s.symbol, s.account, existingAssets)
    }

    /**
     * 表单是否已填过内容：决定是否在关闭时弹「放弃填写」确认（#8）。
     *
     * 账户是当前类型记忆值的预填，**不算**用户填过；只有改动过才算脏。
     */
    fun isFormDirty(): Boolean {
        val s = _ui.value
        return s.name.isNotBlank() || s.symbol.isNotBlank() ||
            (s.account.isNotBlank() && s.account.trim() != lastUsedAccount) ||
            s.balance.isNotBlank() || s.purchasePrice.isNotBlank() || s.notes.isNotBlank() ||
            s.interestRate.isNotBlank() || s.dueDate != null
    }

    /** 保存成功后记住本次账户，下次打开**同类**表单时预填。 */
    fun rememberAccount(asset: Asset) {
        prefs.saveLastAssetAccount(asset.type, asset.account)
    }

    // ==================== 内部工具 ====================

    /** 切到 [type] 后同步账户输入框与「脏表单」比较基准（手改过的账户不动）。 */
    private fun applyAccountForType(type: AssetType) {
        val remembered = prefs.loadLastAssetAccount(type)
        lastUsedAccount = remembered
        _ui.update { if (it.accountTouched) it else it.copy(account = remembered) }
    }

    /**
     * 识别出美股时把币种默认切到 USD —— 仅在用户没手动改过币种时。
     * 不切的话，美元报价会被按人民币计价，市值差一个汇率倍数。
     */
    private fun applyUsStockCurrency() {
        _ui.update { current ->
            if (!current.currencyTouched && current.detectedCategory == CodeCategory.US_STOCK) {
                current.copy(currency = "USD")
            } else {
                current
            }
        }
    }

    /** 把行情结果回填到 name/price，仅在「字段空 或 仍等于上次自动填值」时覆盖（#1/#10）。 */
    private fun applyAutoFill(fetchedName: String?, fetchedPrice: Double?) {
        _ui.update { current ->
            var next = current
            if (fetchedName != null && fetchedName.isNotBlank()) {
                if (next.name.isBlank() || next.name == next.autoFilledName) {
                    next = next.copy(name = fetchedName, autoFilledName = fetchedName)
                }
            }
            if (fetchedPrice != null && fetchedPrice > 0) {
                val priceStr = fetchedPrice.toString()
                if (next.purchasePrice.isBlank() || next.purchasePrice == next.autoFilledPrice) {
                    next = next.copy(purchasePrice = priceStr, autoFilledPrice = priceStr)
                }
            }
            next
        }
    }

    /**
     * 只查不改状态：命中 / 源明确查无此码 / 网络或源故障。
     *
     * 只有 NOT_FOUND 能当成「这不是股票」的证据去回落基金源；网络失败只提示，绝不能改类型。
     */
    private suspend fun lookupStock(rawCode: String): Pair<StockLookupOutcome, StockQuote?> {
        val result = quotes.stockQuote(quotes.formatStockCode(rawCode))
        if (result.isSuccess) return StockLookupOutcome.HIT to result.getOrNull()
        val outcome = if (result.exceptionOrNull() is StockCodeNotFoundException) {
            StockLookupOutcome.NOT_FOUND
        } else {
            StockLookupOutcome.FAILED
        }
        return outcome to null
    }

    private suspend fun tryStockApi(formattedCode: String): StockLookupOutcome {
        val (outcome, info) = lookupStock(formattedCode)
        if (outcome == StockLookupOutcome.HIT) {
            _ui.update {
                it.copy(stockInfo = info, fundInfo = null, loadError = null)
            }
            applyAutoFill(info?.name, info?.price)
        }
        return outcome
    }

    /** 场外基金：先直连，失败再走带缓存的那条。 */
    private suspend fun lookupFund(code: String): FundQuote? {
        val direct = quotes.fundQuote(code)
        if (direct != null && direct.name.isNotEmpty()) return direct
        return quotes.fundQuoteWithCache(code).getOrNull()?.takeIf { it.name.isNotEmpty() }
    }

    private suspend fun tryFundApi() {
        val code = _ui.value.symbol
        try {
            val fundQuote = quotes.fundQuote(code)
            if (fundQuote != null && fundQuote.name.isNotEmpty()) {
                _ui.update { it.copy(fundInfo = fundQuote, stockInfo = null, loadError = null) }
                applyAutoFill(fundQuote.name, fundQuote.price)
                return
            }

            // 直连失败，尝试带缓存的版本
            val result = quotes.fundQuoteWithCache(code)
            if (result.isSuccess) {
                val info = result.getOrNull()
                _ui.update { it.copy(fundInfo = info, stockInfo = null, loadError = null) }
                if (info != null) applyAutoFill(info.name, info.price)
            } else {
                // 两个基金接口都失败，走行情门面兜底（股票/场内基金行情）
                try {
                    if (tryStockApi(quotes.formatStockCode(code)) != StockLookupOutcome.HIT) {
                        _ui.update { it.copy(loadError = "未找到该代码，请手动输入名称") }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    _ui.update { it.copy(loadError = "未找到该代码，请手动输入名称") }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            _ui.update { it.copy(loadError = "网络错误：${e.message}") }
        }
    }

    /**
     * 按已确定的类型落定撞码：把代码改写成该类型的规范形态，避免保存时
     * `normalizeSymbol` / `buildAssetFromInput` 再按号段猜一次。
     */
    private fun applyAmbiguousResolution(
        digits: String,
        type: AssetType,
        stock: StockQuote?,
        fund: FundQuote?
    ) {
        val touchedCurrency = _ui.value.currencyTouched
        val newSymbol = when (type) {
            AssetType.STOCK -> bondSymbolFor(digits)
            AssetType.FUND -> StockCodeManager.FUND_PREFIX + digits
            else -> _ui.value.symbol
        }
        _ui.update {
            it.copy(
                selectedType = type,
                symbol = newSymbol,
                detectedCategory = detectCode(newSymbol),
                currency = if (touchedCurrency) it.currency else defaultCurrencyForType(type),
                stockInfo = if (type == AssetType.STOCK) stock else null,
                fundInfo = if (type == AssetType.FUND) fund else null
            )
        }
        applyAccountForType(type)
        if (type == AssetType.STOCK || type == AssetType.FUND) {
            applyAutoFill(stock?.name ?: fund?.name, stock?.price ?: fund?.price)
        }
        _ui.update {
            it.copy(loadError = if (stock == null && fund == null) "未找到该代码，请手动输入名称" else null)
        }
    }

    /** 撞码判定：6 位纯数字且落在可转债权段（110/111/113/118/123/127/128）。 */
    private fun ambiguousDigits(raw: String): String? {
        val trimmed = raw.trim()
        return trimmed.takeIf {
            it.length == 6 && it.all { c -> c.isDigit() } &&
                StockCodeManager.isConvertibleBondCode(it)
        }
    }

    /** 可转债的规范形态：沪市 110/111/113/118 → sh，深市 123/127/128 → sz */
    private fun bondSymbolFor(digits: String): String {
        val prefix = if (digits.take(3) in StockCodeManager.SH_CONVERTIBLE_BOND_PREFIXES) "sh" else "sz"
        return prefix + digits
    }

    /**
     * 自动识别代码类别。
     *
     * 不能再用长度门槛（从前是 >= 4）：美股 ticker 常只有 3 个字母（SPY/QQQ），
     * 被门槛挡掉后既不识别为美股、也不会自动查行情，用户只能手填名称+价格。
     */
    private fun detectCode(raw: String): CodeCategory? =
        if (raw.isNotBlank()) StockCodeManager.classifyCode(raw) else null
}

/**
 * 代码查询防抖时长（毫秒）：连续输入只在停手这么久后才真正发请求（#6）。
 *
 * 名字带 `DEFAULT_` 也是 8a/8b 接线期留下的：当时 `AddAssetDialog.kt` 里还有一个 file-private
 * 的 `SYMBOL_DEBOUNCE_MS` 并存，需要区分。接线完成后那边已删，全仓只剩这一份。
 */
internal const val DEFAULT_SYMBOL_DEBOUNCE_MS = 500L

/**
 * 生产实现：[QuoteLookup] 转发给 `AssetQuoteRepository`。
 *
 * 刻意**不**让 `AssetQuoteRepository` 直接 `: QuoteLookup`（设计稿那么写的）：
 * 它是 `public class`，实现一个 `internal interface` 在 Kotlin 里是编译错误
 * （public 类型不得暴露 internal 超类型）。要么把接口升成 public，要么加这层适配器。
 * 选适配器：`ui` 的端口不该出现在 `data` 的公开签名上（那是层级倒挂），
 * 而且这样 8a 对生产代码是**零改动**——本笔只新增文件。
 */
internal class AssetQuoteLookupAdapter(
    private val repository: AssetQuoteRepository
) : QuoteLookup {
    override suspend fun stockQuote(formattedCode: String): Result<StockQuote> =
        repository.getStockQuote(formattedCode)

    override suspend fun fundQuote(symbol: String): FundQuote? = repository.getFundInfo(symbol)

    override suspend fun fundQuoteWithCache(symbol: String): Result<FundQuote?> =
        repository.getFundInfoWithCache(symbol)

    override fun formatStockCode(raw: String): String = repository.formatStockCode(raw)
}

/**
 * 生产实现：把 [AddAssetFormState] 需要的四个偏好读写转发给 `DashboardPreferencesManager`。
 *
 * 单独做成适配器而不是让 `DashboardPreferencesManager` 直接实现 [FormPreferences]：
 * 后者会让 `data/prefs` 反向依赖 `ui/dialogs`（层级倒挂）。适配器放在 ui 侧，
 * 依赖方向仍是 `ui → data`。
 */
internal class FormPreferencesAdapter(
    private val prefs: DashboardPreferencesManager
) : FormPreferences {
    override fun loadLastAssetAccount(type: AssetType): String =
        prefs.loadLastAssetAccount(type)

    override fun saveLastAssetAccount(type: AssetType, account: String) {
        prefs.saveLastAssetAccount(type, account)
    }

    override fun loadAmbiguousCodeChoice(code: String): AssetType? =
        prefs.loadAmbiguousCodeChoice(code)

    override fun saveAmbiguousCodeChoice(code: String, type: AssetType) {
        prefs.saveAmbiguousCodeChoice(code, type)
    }
}
