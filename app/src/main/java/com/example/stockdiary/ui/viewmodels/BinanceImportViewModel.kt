package com.example.stockdiary.ui.viewmodels

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.lifecycle.viewModelScope
import com.example.stockdiary.data.repository.AssetRepository
import com.example.stockdiary.data.importer.BinanceCredentialsManager
import com.example.stockdiary.data.importer.BinanceImportService
import com.example.stockdiary.data.sync.PriceSyncCoordinator
import com.example.stockdiary.data.sync.PriceSyncRequest
import com.example.stockdiary.data.sync.SyncScenario
import com.example.stockdiary.data.sync.refreshTodaySnapshotAfterImport
import com.example.stockdiary.database.AssetType
import com.example.stockdiary.di.AppContainer
import com.example.stockdiary.utils.AppLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 币安资产导入 ViewModel。
 *
 *   INPUT(填密钥) → FETCHING(拉取) → PREVIEW(逐条核对 + 填账户名) → COMMITTING → RESULT
 *
 * 与 [HoldingSnapshotViewModel] 同一套状态机思路，只是数据来源从 OCR/xlsx
 * 换成签名 HTTP。按需触发：**只在用户点「拉取」时发一次网络请求**，
 * 不做后台自动同步——密钥在用户手里，什么时候用由用户决定。
 *
 * 状态流与 IO 协程模板已上收至 [ImportWizardViewModel]，这里只留来源特有逻辑。
 */
open class BinanceImportViewModel(
    private val context: Context,
    private val repository: AssetRepository,
    private val service: BinanceImportService,
    private val credentialsManager: BinanceCredentialsManager
) : ImportWizardViewModel<BinanceImportViewModel.UiState>(BinanceImportViewModel.UiState()) {

    /** 当前密钥是否以明文存储（Keystore 不可用），UI 据此向用户告警 */
    val isPlaintextStorage: Boolean get() = credentialsManager.isPlaintextFallback

    /** 回退明文且本机没有任何可用密钥：需要提示用户重新录入 */
    val needsCredentialReentry: Boolean get() = credentialsManager.needsCredentialReentry

    enum class Step { INPUT, FETCHING, PREVIEW, COMMITTING, RESULT }

    data class UiState(
        val step: Step = Step.INPUT,
        val apiKey: String = "",
        val apiSecret: String = "",
        /** 拉取中：请求通常 1~3 秒，期间停在校验页显示进度 */
        val fetching: Boolean = false,
        val preview: BinanceImportService.Preview? = null,
        /** 导入到哪个账户下。可留空，落库时走 [BinanceImportService.DEFAULT_ACCOUNT] */
        val account: String = "",
        /** 库里已有的账户名，供界面做快捷选择 */
        val knownAccounts: List<String> = emptyList(),
        val result: BinanceImportService.CommitResult? = null,
        val error: String? = null,
        /**
         * 密钥落盘失败等「不影响本次导入、但下次会丢」的提示。
         * 与 [error] 分开：拉取已经成功，不能弹“没能同步”的错误框吓用户。
         */
        val credentialWarning: String? = null,
        /** 本次拉取用到的交易对最新价，供预览行估算市值 */
        val prices: Map<String, Double> = emptyMap(),
        /**
         * 理财（Simple Earn）接口没拉全时的提示。
         *
         * 非 null 表示这次导入只拿到了现货口径，总资产会比币安账户少一块
         * （定期/锁仓都在 Earn 里，现货账户看不到）。必须在预览页明示，
         * 否则用户只能看到「数字比对账单少」却不知道为什么。
         */
        val earnWarning: String? = null,
        /**
         * 借币（Flexible Loan）负债接口没拉全时的提示。
         *
         * 非 null 表示这次导入没计入借币负债，净资产会虚高（只记借来的钱、不记欠的钱）。
         * 必须在预览页明示，否则用户看到的总资产比对账单高、却不知道差在借币上。
         */
        val loanWarning: String? = null,
        /**
         * 现货余额里**部分行**解析失败、但仍有可导入项时的提示。
         *
         * 只在预览页出现。空列表时由 [binanceEmptyResultError] 单独说明；这里是
         * 「列表非空、但那几行被静默吞掉」的场景——不提示的话，用户核对持仓时
         * 会以为导入是完整的，少掉的仓位无从发现。
         */
        val balanceSkipWarning: String? = null,
        /**
         * 借币（含抵押资产）成功拉到时的提示。
         *
         * 与 [loanWarning] 互斥：借币接口成功且有在途订单时设置，预览页用信息卡片明示
         * 「已把抵押资产与负债都计入，净资产按币安净额口径」。这直接回答用户最常见的困惑——
         * 「我抵押出去的资产为什么没出现在导入里」：抵押资产是用户自己的钱、被币安锁定，
         * 必须加回才能算对净资产，本卡片就是告诉用户这次已经加回了。
         */
        val loanNote: String? = null
    ) {
        /** 密钥都填了才能拉取 */
        val canFetch: Boolean
            get() = apiKey.isNotBlank() && apiSecret.isNotBlank() && !fetching
    }

    init {
        // 进入时预填已存密钥 + 已有账户名：老用户不必每次重敲 Key/Secret
        viewModelScope.launch {
            val (savedKey, savedSecret) = withContext(Dispatchers.IO) {
                credentialsManager.getApiKey() to credentialsManager.getApiSecret()
            }
            val accounts = loadKnownAccounts(repository)

            updateState { state ->
                state.copy(
                    apiKey = savedKey.orEmpty(),
                    apiSecret = savedSecret.orEmpty(),
                    knownAccounts = accounts
                )
            }
        }
    }

    fun onApiKeyChange(value: String) {
        updateState { it.copy(apiKey = value) }
    }

    fun onApiSecretChange(value: String) {
        updateState { it.copy(apiSecret = value) }
    }

    fun onAccountChange(value: String) {
        updateState { it.copy(account = value) }
    }

    /**
     * 拉取账户余额 → 与库里对齐 → 进预览。
     *
     * 编排逻辑（签名 HTTP 拉取 + 余额合并 + 借币负债建模 + 取价 + 预览对齐）已下沉到
     * [BinanceImportService.fetchAccount]，这里只负责触发与状态映射（见审计 H2）。
     *
     * 拉取成功后把密钥存下来，下次进入自动预填。**只在成功后存**：
     * 存一个无效密钥没有意义，还会让下次带着错密钥直接拉取。
     */
    fun fetch() {
        val current = _uiState.value
        if (current.fetching) return
        if (current.apiKey.isBlank() || current.apiSecret.isBlank()) {
            updateState { it.copy(error = "请先填写 API Key 与 Secret") }
            return
        }

        // 重入占位必须在**同步段**完成：若等到 IO 协程内才置 fetching=true，
        // 从点击到调度之间有一个窗口，极快双击会双开两个 fetch，两次都去拉取/存密钥。
        updateState { state ->
            state.copy(fetching = true, error = null, preview = null, result = null, step = Step.FETCHING)
        }

        launchIo(
            logTag = "BinanceImportVM",
            logMessage = { e -> "拉取币安持仓失败: ${e.message}" },
            onError = { e ->
                updateState { state ->
                    state.copy(fetching = false, step = Step.INPUT, error = "拉取失败: ${e.message ?: "未知错误"}")
                }
            },
            // 拉取进行中若协程被取消（关弹窗/离开/作用域销毁），复位进度态，
            // 否则 fetching 永不复位、弹窗卡在「正在拉取…」。取消不吞（仍重抛）。
            onCancel = { updateState { it.copy(fetching = false, step = Step.INPUT, error = null) } }
        ) {
            val outcome = service.fetchAccount(current.apiKey, current.apiSecret)

            when (outcome) {
                is BinanceImportService.FetchOutcome.AccountError -> {
                    // 币安的拒绝原因（密钥无效/IP 不在白名单/权限不足）就在 message 里，
                    // 原样带给用户，这是排障的唯一线索。账户接口被拒：不存密钥。
                    updateState { state ->
                        state.copy(fetching = false, step = Step.INPUT, error = outcome.message)
                    }
                    return@launchIo
                }

                is BinanceImportService.FetchOutcome.Ok -> {
                    // 拉到了再存密钥：见方法注释（只在成功后存，避免存无效密钥）。
                    // commit 返回 false 表示没真正写盘：本次导入照常，但必须告诉用户下次要重填。
                    val saved = credentialsManager.save(current.apiKey, current.apiSecret)
                    val saveWarning = if (saved) {
                        null
                    } else {
                        "密钥没能保存到本机（磁盘写入失败），下次进入需要重新填写；本次导入不受影响。"
                    }

                    if (outcome.preview.items.isEmpty()) {
                        // 一条不剩。两种原因必须分开说，否则用户在币安账户里找根本不存在的持仓：
                        //  - 有响应但每行都解析失败 → 数据/协议问题，要重试或导出诊断日志；
                        //  - 真的没有持仓（账户空 / 只剩 dust 零头）→ 才是「没有可导入的持仓」。
                        updateState { state ->
                            state.copy(
                                fetching = false,
                                step = Step.INPUT,
                                error = binanceEmptyResultError(
                                    skippedRows = outcome.skippedBalanceRows,
                                    earnWarning = outcome.earnWarning,
                                    loanWarning = outcome.loanWarning
                                ),
                                prices = emptyMap(),
                                credentialWarning = saveWarning
                            )
                        }
                        return@launchIo
                    }

                    updateState { state ->
                        state.copy(
                            fetching = false,
                            step = Step.PREVIEW,
                            preview = outcome.preview,
                            prices = outcome.priceMap,
                            earnWarning = outcome.earnWarning,
                            loanWarning = outcome.loanWarning,
                            loanNote = outcome.loanNote,
                            balanceSkipWarning = binanceSkippedRowsWarning(outcome.skippedBalanceRows),
                            credentialWarning = saveWarning
                        )
                    }
                }
            }
        }
    }

    /**
     * 确认导入：按交易对覆盖数量、其余新建。未变的不写库。
     *
     * 把拉取阶段取到的公开价一起交给落库：用户确认的那一刻就把价格预填进
     * currentPrice，行情同步还没跑（或暂时连不上）时总资产也已经是对的。
     * 价格是拉取那一刻的，用户核对预览期间可能略有偏差，下一轮行情同步即刷新。
     */
    fun commit() {
        val preview = _uiState.value.preview ?: return
        if (_uiState.value.step == Step.COMMITTING) return

        // 同 fetch：占位必须在同步段完成，否则两次极快点击会在 IO 协程调度前
        // 都通过 step 检查，导致同一批持仓被提交两次（UPDATE 尚幂等，NEW 会重复插入）。
        updateState { state -> state.copy(step = Step.COMMITTING, error = null) }

        launchIo(
            logTag = "BinanceImportVM",
            logMessage = { e -> "币安持仓落库失败: ${e.message}" },
            onError = { e ->
                updateState { state ->
                    state.copy(step = Step.PREVIEW, error = "导入失败: ${e.message ?: "未知错误"}")
                }
            },
            // 写入进行中被取消时回到预览（保留 preview 让用户重试），避免停在 COMMITTING 转圈。
            onCancel = { updateState { it.copy(step = Step.PREVIEW) } }
        ) {
            val result = service.commit(preview, _uiState.value.account, _uiState.value.prices)
            updateState { state -> state.copy(step = Step.RESULT, result = result) }
            // 落库成功后自动补一轮行情：预填价只覆盖拉取时取到价的标的，
            // 冷门币/新币（取不到价）与核对期间变动的价格靠这轮补齐，
            // 用户不必再手动点「同步行情」。失败只记日志——结果页已经显示了成功落库。
            syncImportedPrices(preview)
        }
    }

    /**
     * 导入后补一轮行情同步。
     *
     * 只同步**这次导入的加密资产**（按 symbol 回查，避免对几百个标的全量刷新）；
     * 失败一律吞掉记日志：落库已成功，同步失败不该把结果页打回预览。
     */
    private suspend fun syncImportedPrices(preview: BinanceImportService.Preview) {
        try {
            val imported = withContext(Dispatchers.IO) {
                repository.getAssetsBySymbols(preview.items.map { it.symbol })
                    .filter { it.type == AssetType.CRYPTO }
            }
            if (imported.isEmpty()) return
            // 统一入口：BINANCE_IMPORT_BACKFILL → 由场景推导出 forceRefresh=false（对已落库持仓回填补价）。
            val result = PriceSyncCoordinator.sync(
                context = context,
                repository = repository,
                request = PriceSyncRequest(
                    scenario = SyncScenario.BINANCE_IMPORT_BACKFILL,
                    assets = imported,
                    onProgress = { /* 结果页不展示进度：这轮是后台补价，用户看到的是「导入成功」 */ }
                )
            )
            AppLogger.i(
                "币安导入后行情同步：成功 ${result.successCount}，失败 ${result.failedCount}",
                "BinanceImportVM"
            )
            // 导入改了资产集合：历史页只读快照，不刷新的话「今天」还停在导入前
            refreshTodaySnapshotAfterImport(repository, result.successCount, "BinanceImportVM")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.e("币安导入后行情同步失败: ${e.message}", e, "BinanceImportVM")
        }
    }

    fun clearError() {
        updateState { it.copy(error = null) }
    }

    /**
     * 复位到输入步。
     *
     * ViewModel 挂在宿主 Activity 作用域上，对话框关掉后实例还活着——不复位
     * 下次打开会残留上次的预览。密钥与已知账户保留，那是用户上下文。
     */
    fun reset() {
        cancelActiveJob()
        updateState { state ->
            state.copy(
                step = Step.INPUT,
                fetching = false,
                preview = null,
                result = null,
                error = null,
                // 密钥保存告警属于「上一轮」的结论；不清掉的话，下次打开弹窗会在输入页
                // 直接显示过期的「密钥没保存」提示，与本次是否保存成功无关。
                credentialWarning = null,
                prices = emptyMap()
            )
        }
    }

    companion object {
        /**
         * 工厂统一用 lifecycle 的 viewModelFactory DSL：initializer 按请求的 modelClass 自动匹配，
         * 免去手写 create(modelClass) 逐个 cast 的样板（原 9 个 VM 各一份，漏改一个就是运行期 ClassCastException）。
         */
        fun factory(container: AppContainer): ViewModelProvider.Factory = viewModelFactory {
            initializer {
                BinanceImportViewModel(
                    context = container.applicationContext,
                    repository = container.assetRepository,
                    service = container.binanceImportService,
                    credentialsManager = container.binanceCredentialsManager
                )
            }
        }
    }
}

/**
 * 币安拉取回来「一条持仓都没有」时的提示文案。
 *
 * 为什么要有这个函数（而不是在 ViewModel 里拼字符串）：这里有一条**必须被测试钉住的判断**——
 * 空结果有两种完全不同的原因，说错了会把用户指去查错的地方：
 *
 * - [skippedRows] > 0：币安**有响应**，但每一行都解析失败（字段缺失 / 非数字）。
 *   这是数据或协议问题，用户能做的是「重试」或「导出诊断日志给我们」，
 *   去币安账户页里翻是找不到原因的。逐行警告已经写进 AppLogger（见
 *   `BinanceAccountAPI.parseBalancesPage`），所以提示里点明「导出诊断日志」有实际去处。
 * - [skippedRows] == 0：确实没有可导入的持仓（账户为空 / 只剩 dust 零头）。
 *   这时才说「没有可导入的持仓」，并把理财、借币两条降级警告接上去——
 *   现货为空而钱都在 Earn 里是最常见的误判场景，必须点明。
 *
 * @param skippedRows 现货余额里因解析失败被整行跳过的行数
 * @param earnWarning 理财持仓没拉全时的提示（可空）
 * @param loanWarning 借币负债没拉全时的提示（可空）
 */
internal fun binanceEmptyResultError(
    skippedRows: Int,
    earnWarning: String?,
    loanWarning: String?
): String {
    // 理财/借币的降级警告两种情况下都值得带上：它们解释的是「看到的数为什么可能偏少」
    val extra = buildString {
        if (earnWarning != null) append(earnWarning)
        if (loanWarning != null) append(loanWarning)
    }
    if (skippedRows > 0) {
        return "账户数据解析失败（$skippedRows 行余额无法解析），本次没有可导入的数据。" +
            "请重试；若反复出现，请在「设置 → 运行日志与崩溃报告」里导出诊断日志。" + extra
    }
    return "账户里没有可导入的持仓。可能账户为空或只剩dust零头。$extra"
}

/**
 * 现货余额「部分行解析失败」的预览提示；没有跳过行时返回 null（不占提示篇幅）。
 *
 * 与 [binanceEmptyResultError] 的分工：那个回答「为什么一条都没有」，这个回答
 * 「列表是有的，但被吞掉了几行」。预览页必须把这件事说清，否则用户核对时会
 * 以为看到的就是全部持仓，少掉的仓位既不显示也不会再出现。
 *
 * @param skippedRows 现货余额里因解析失败被整行跳过的行数
 */
internal fun binanceSkippedRowsWarning(skippedRows: Int): String? =
    if (skippedRows > 0) {
        "$skippedRows 行余额解析失败，已跳过（这几项仓位不会出现在本次导入中）"
    } else {
        null
    }
