package com.example.stockdiary.ui.viewmodels

import android.content.Context
import android.net.Uri
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.lifecycle.viewModelScope
import com.example.stockdiary.data.repository.AssetRepository
import com.example.stockdiary.data.sync.PriceSyncCoordinator
import com.example.stockdiary.data.sync.PriceSyncRequest
import com.example.stockdiary.data.sync.SyncScenario
import com.example.stockdiary.data.sync.refreshTodaySnapshotAfterImport
import com.example.stockdiary.data.importer.FundEStatementParser
import com.example.stockdiary.data.importer.FundSnapshotParser
import com.example.stockdiary.data.importer.HoldingSnapshotParser
import com.example.stockdiary.data.importer.HoldingSnapshotResult
import com.example.stockdiary.data.importer.HoldingSnapshotService
import com.example.stockdiary.data.importer.ImageTextRecognizer
import com.example.stockdiary.data.importer.XlsxTableReader
import com.example.stockdiary.database.AssetType
import com.example.stockdiary.di.AppContainer
import com.example.stockdiary.utils.AppLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 持仓截图导入 ViewModel。
 *
 *   SELECT_IMAGE(选图，识别中) → PREVIEW(逐条核对 + 填账户名) → COMMITTING → RESULT
 *
 * 比交割单导入简单：截图格式固定，没有列映射这一步；
 * 而且持仓页带证券代码，不需要走「名称→代码」回填。
 *
 * ## 两种来源共用这一套流程
 *
 * [Source.STOCK_SNAPSHOT] 走 OCR，[Source.FUND_EXPORT] 直接读 xlsx——
 * 但「读进来 → 按代码对齐 → 预览 → 落库」这段完全一致，
 * 所以没有另开一个 ViewModel：另开一个迟早两边跑偏，
 * 这正是当初把 ImageTextRecognizer 单独抽成一个类、而不是复制第二份的同一个理由。
 *
 * 状态流与 IO 协程模板已上收至 [ImportWizardViewModel]，这里只留来源特有逻辑。
 */
open class HoldingSnapshotViewModel(
    private val context: Context,
    private val repository: AssetRepository,
    private val service: HoldingSnapshotService,
    private val recognizer: ImageTextRecognizer,
    private val source: Source
) : ImportWizardViewModel<HoldingSnapshotViewModel.UiState>(HoldingSnapshotViewModel.UiState()) {

    /** 导入来源。决定选文件的方式与解析走哪条路 */
    enum class Source {
        /** 中国结算「一码通持有查询」：场内持仓，只能截图，走 OCR */
        STOCK_SNAPSHOT,

        /** 基金E账户：场外基金，页面可导出 xlsx 明细，直接读文件 */
        FUND_EXPORT
    }

    enum class Step { SELECT_IMAGE, PREVIEW, COMMITTING, RESULT }

    data class UiState(
        val step: Step = Step.SELECT_IMAGE,
        /** OCR 进行中：识别通常 1~3 秒，期间停留在选图页显示进度 */
        val recognizing: Boolean = false,
        val preview: HoldingSnapshotService.Preview? = null,
        /** 导入到哪个账户下。预填库里已有的账户，也可以直接改成新名字 */
        val account: String = "",
        /** 库里已有的账户名，供界面做快捷选择 */
        val knownAccounts: List<String> = emptyList(),
        val result: HoldingSnapshotService.CommitResult? = null,
        val error: String? = null,
        /** 识别原文：解析结果不对时用来排障 */
        val recognizedText: String? = null,
        val lines: List<String> = emptyList(),
        /** 行情同步进行中 */
        val syncing: Boolean = false,
        /** 同步进度与结果文案 */
        val syncMessage: String? = null
    )

    init {
        // 预填库里最近用过的账户名：让「选一个账户」多数时候只需点一下确认，
        // 而不是每次都重新敲一遍
        viewModelScope.launch {
            val accounts = loadKnownAccounts(repository)

            updateState { state ->
                state.copy(
                    knownAccounts = accounts,
                    account = if (state.account.isBlank()) accounts.firstOrNull().orEmpty() else state.account
                )
            }
        }
    }

    /**
     * 截图选中：OCR 识别 + 解析 + 与库里对齐，直接进预览。
     *
     * 走哪条解析器由 [source] 决定：一码通那张是「名称/代码/数量」三条独立行，
     * 基金E账户那张是「名称带代码、表头、数值」三行一组的卡片。
     */
    fun onImageSelected(uri: Uri) {
        // P3-16（2026-12-31）：主线程先落「识别中」并清掉上一轮结果，再进 IO。
        // 原先 recognizing=true 写在 IO 线程的 block 里：连选两张图时第一轮还在跑、第二轮已排队，
        // 界面先停在旧态，且 first 的识别结果可能晚到覆盖 second 的预览。
        // 现在 launchIo 启动前会取消上一轮 IO 并作废其回调（见 ImportWizardViewModel.launchIo），
        // 识别态在点击那一刻就到位。
        updateState { state ->
            state.copy(
                recognizing = true, error = null, preview = null, result = null,
                recognizedText = null, lines = emptyList(), step = Step.SELECT_IMAGE
            )
        }
        launchIo(
            logTag = "HoldingSnapshotVM",
            logMessage = { e -> "持仓截图导入失败: ${e.message}" },
            onError = { e ->
                updateState { state ->
                    state.copy(
                        recognizing = false,
                        error = "识别失败: ${e.message ?: "未知错误"}"
                    )
                }
            },
            onCancel = { updateState { it.copy(recognizing = false, step = Step.SELECT_IMAGE) } }
        ) {
            val recognized = recognizer.recognize(uri)
            val parsed = when (source) {
                Source.STOCK_SNAPSHOT -> HoldingSnapshotParser.parse(recognized.lines)
                Source.FUND_EXPORT -> FundSnapshotParser.parse(recognized.lines)
            }

            if (parsed.holdings.isEmpty()) {
                updateState { state ->
                    state.copy(
                        recognizing = false,
                        error = zeroHoldingMessage(source, parsed.incomplete.size),
                        recognizedText = recognized.text,
                        lines = recognized.lines
                    )
                }
                return@launchIo
            }

            val preview = service.buildPreview(
                parsed,
                // 条数比对只对「基金E账户截图」有意义：导出文件是完整明细，
                // 一码通那批是证券，跟库里的场外基金不是同一类资产，比了就是乱报。
                // 账户范围取界面当前值：只和该账户下的基金比，避免跨账户误报。
                checkTruncation = source == Source.FUND_EXPORT,
                account = _uiState.value.account
            )
            AppLogger.i(
                "持仓截图解析（$source）：${parsed.holdings.size} 条 → 合并后 ${preview.items.size} 条",
                "HoldingSnapshotVM"
            )
            updateState { state ->
                state.copy(
                    recognizing = false,
                    step = Step.PREVIEW,
                    preview = preview,
                    recognizedText = recognized.text,
                    lines = recognized.lines
                )
            }
        }
    }

    /** 账户变更后的截断比对重算任务；连续输入时只保留最后一次，避免每敲一个字就查库。 */
    private var accountRecomputeJob: Job? = null

    /** 行情同步协程句柄（R-04）：reset() 要把它一起取消，旧同步不得回写新会话状态。 */
    private var syncJob: Job? = null

    fun onAccountChange(value: String) {
        val changed = _uiState.value.account != value
        updateState { state -> state.copy(account = value) }
        if (changed) scheduleTruncationRecompute(value)
    }

    /**
     * P2-6：预览页改账户后重算「疑似未截全」。
     *
     * 条数比对的参照物是该账户下的基金；账户从 A 改成 B 后旧提示可能误报/漏报。
     * 300ms 防抖只保留最后一次输入；只替换 preview.truncation，不动已对齐的 items。
     */
    private fun scheduleTruncationRecompute(account: String) {
        val preview = _uiState.value.preview
        if (preview == null || !preview.checkTruncation) return
        accountRecomputeJob?.cancel()
        accountRecomputeJob = viewModelScope.launch {
            delay(300)
            val current = _uiState.value.preview ?: return@launch
            if (!current.checkTruncation) return@launch
            val updated = withContext(Dispatchers.IO) {
                service.recomputeTruncation(current, account)
            }
            updateState { state ->
                if (state.preview === current) state.copy(preview = updated) else state
            }
        }
    }

    /**
     * 选中基金E账户导出的 xlsx。
     *
     * 解析出来的 [HoldingSnapshotResult] 与截图那条路**完全同构**，
     * 所以后面 buildPreview / commit 一行都不用改。
     * 区别只在数据来源：这里是官方导出的数字，比 OCR 少了一整层不确定。
     */
    fun onFileSelected(uri: Uri) {
        // P3-16：与 onImageSelected 同一口径——主线程先置识别态；launchIo 负责取消上一轮
        // （选图后立刻选文件、或连选多次，只保留最后一次，互不覆盖）。
        updateState { state ->
            state.copy(
                recognizing = true, error = null, preview = null, result = null,
                recognizedText = null, lines = emptyList(), step = Step.SELECT_IMAGE
            )
        }
        launchIo(
            logTag = "HoldingSnapshotVM",
            logMessage = { e -> "读取基金E账户导出失败: ${e.message}" },
            onError = { e ->
                updateState { state ->
                    state.copy(
                        recognizing = false,
                        error = "读取失败：${e.message ?: "未知错误"}\n\n" +
                            "请确认选的是基金E账户「公募基金查询」导出的 .xlsx 文件。"
                    )
                }
            },
            onCancel = { updateState { it.copy(recognizing = false, step = Step.SELECT_IMAGE) } }
        ) {
            val rows = context.contentResolver.openInputStream(uri)?.use { input ->
                XlsxTableReader.read(input).rows
            } ?: throw IllegalStateException("打不开这个文件")

            val parsed = FundEStatementParser.parse(rows)
            if (parsed.holdings.isEmpty()) {
                // 空持仓时：若解析器留下了「问题」说明（如「没找到基金代码这一列」），
                // 把它们拼进错误文案，否则用户只看到一句泛泛的「没读到持仓」，
                // 无从判断到底是格式不对还是截错了页面
                val problems = parsed.problems
                val base = "没从这个文件里读到持仓。请确认导出自基金E账户的「公募基金查询」页（右上角导出）。"
                val separator = "；"
                val errorMsg = if (problems.isNotEmpty()) {
                    "$base\n\n" + problems.joinToString(separator)
                } else {
                    base
                }
                updateState { state ->
                    state.copy(
                        recognizing = false,
                        error = errorMsg,
                        recognizedText = null,
                        lines = emptyList()
                    )
                }
                return@launchIo
            }

            val preview = service.buildPreview(
                HoldingSnapshotResult(
                    holdings = parsed.holdings,
                    dataDate = parsed.navDate,
                    incomplete = parsed.problems
                )
            )
            AppLogger.i(
                "基金E账户导入解析：${parsed.holdings.size} 条 → 合并后 ${preview.items.size} 条，" +
                    "数据日期 ${parsed.navDate}",
                "HoldingSnapshotVM"
            )
            updateState { state ->
                state.copy(
                    recognizing = false,
                    step = Step.PREVIEW,
                    preview = preview,
                    recognizedText = null,
                    lines = emptyList()
                )
            }
        }
    }

    /**
     * 确认导入：按 symbol 覆盖数量、其余新建。未变的不写库。
     *
     * 基金E账户来源落库后会**自动**再跑一次行情同步（见 [syncPrices] 的分来源说明）。
     */
    fun commit() {
        val preview = _uiState.value.preview ?: return
        if (_uiState.value.step == Step.COMMITTING) return

        launchIo(
            logTag = "HoldingSnapshotVM",
            logMessage = { e -> "持仓快照落库失败: ${e.message}" },
            onError = { e ->
                updateState { state ->
                    state.copy(
                        step = Step.PREVIEW,
                        error = "导入失败: ${e.message ?: "未知错误"}"
                    )
                }
            },
            onCancel = { updateState { it.copy(step = Step.PREVIEW) } }
        ) {
            updateState { state -> state.copy(step = Step.COMMITTING, error = null) }
            val result = service.commit(preview, _uiState.value.account)
            updateState { state -> state.copy(step = Step.RESULT, result = result) }
            // 基金E账户：落库后自动补一次行情同步，把文件里滞后的净值更新到最新
            // （截图来源**不**自动，原因见 syncPrices 注释，别顺手统一）。
            // 同步本身带 try/catch 且失败不回滚，已落库的持仓不受影响。
            if (source == Source.FUND_EXPORT) syncPrices()
        }
    }

    /**
     * 同步行情：把刚导入的持仓市值填上（截图）或更新到最新（基金E账户）。
     *
     * ## 为什么两个来源的触发方式不同（别顺手统一）
     *
     * - **截图 [Source.STOCK_SNAPSHOT]**：截图里**没有价格**，参考单价刻意留 0
     *   （给个假数字会凭空造出市值），所以导入完市值是空的，得等一次行情同步。
     *   但这件事不能替用户决定：他点「导入 14 条」时预期的是写一次库，
     *   不是发起一次网络请求。**保持手动**。
     *
     * - **基金E账户 [Source.FUND_EXPORT]**：xlsx 里**自带净值**，落库时已写进
     *   currentPrice，市值当场就能显示。所以这里自动同步不是为了「填上空白」，
     *   而是把净值从**文件的导出日期**更新到最新 —— 场外净值日更，而导出文件
     *   通常滞后 1~2 个交易日（本次实测：文件 10/21，刷新可拿到 10/23）。
     *   自动跑的理由：① 导入基金持仓时的合理预期就是「持仓 + 最新市值」；
     *   ② 轻量源每只约 2.5KB、92 只合计 ~230KB，代价极小；
     *   ③ 即便同步失败，市值也已按文件净值显示着，不会白屏 —— 失败无后果。
     *
     * 手动按钮两个来源都保留：自动同步失败后可用它重试。
     *
     * ## 为什么只同步本次涉及的代码
     *
     * 不做全量。用户刚导完这十几条，没必要顺带把他另外几百条持仓也拉一遍——
     * 那是「持仓页刷新」那个按钮的职责。
     *
     * 注意：这里不是 launchIo 场景——同步入口要在主线程先落「同步中」状态，
     * 再切 IO 查库，与三个 VM 共用的 IO 模板形态不同，保留私有实现。
     */
    fun syncPrices() {
        if (_uiState.value.syncing || syncJob?.isActive == true) return
        val symbols = _uiState.value.preview?.items?.map { it.symbol }.orEmpty()
        if (symbols.isEmpty()) return

        // R-04：记下启动时的代际号，reset() 递增 resetEpoch 后所有旧回调一律不再写状态，
        // 避免上一轮同步的进度/结果文案落到新会话的结果页上。
        val myEpoch = resetEpoch.get()
        syncJob = viewModelScope.launch {
            fun updateIfCurrent(transform: (UiState) -> UiState) {
                if (resetEpoch.get() == myEpoch) updateState(transform)
            }
            updateIfCurrent { state -> state.copy(syncing = true, syncMessage = "正在同步行情…") }
            try {
                // 存款/负债没有行情可查，过滤掉，别白发请求
                val assets = withContext(Dispatchers.IO) {
                    repository.getAssetsBySymbols(symbols).filter {
                        it.type == AssetType.STOCK || it.type == AssetType.FUND
                    }
                }
                if (assets.isEmpty()) {
                    updateIfCurrent { state ->
                        state.copy(syncing = false, syncMessage = "这次导入的持仓没有可查的行情")
                    }
                    return@launch
                }

                // 统一入口：HOLDING_SNAPSHOT_IMPORT → 场景推导出 forceRefresh=true。
                val result = PriceSyncCoordinator.sync(
                    context = context,
                    repository = repository,
                    request = PriceSyncRequest(
                        scenario = SyncScenario.HOLDING_SNAPSHOT_IMPORT,
                        assets = assets,
                        onProgress = { progress ->
                            updateIfCurrent { state -> state.copy(syncMessage = progress.message) }
                        },
                        // 这次同步的是刚导入的持仓：名字大概率是 OCR 认的，形近字易错
                        // （华电REIT→怯电REIT、科创50→料创50）。让同步按代码对应的行情标准名
                        // 纠偏。仅限本链路，其它同步不传，避免冲掉用户自己改过的名字。
                        correctNames = true
                    )
                )

                val message = buildString {
                    append("同步完成：成功 ${result.successCount}")
                    if (result.failedCount > 0) append("，失败 ${result.failedCount}")
                    if (result.truncatedByTimeLimit) append("（已到时间上限，剩下的下次再同步）")
                }
                updateIfCurrent { state -> state.copy(syncing = false, syncMessage = message) }
                // 导入改了资产集合：历史页只读快照，这里补一次当日快照，避免「今天」停在导入前
                refreshTodaySnapshotAfterImport(repository, result, "HoldingSnapshotVM")
            } catch (e: CancellationException) {
                // 取消（reset / 退后台 / VM 销毁）时复位本次会话的同步态（已被 reset 作废则不写），
                // 再原样重抛（铁律：取消照旧重抛，不做吞）
                updateIfCurrent { it.copy(syncing = false) }
                throw e
            } catch (e: Exception) {
                AppLogger.e("持仓导入后同步行情失败: ${e.message}", e, "HoldingSnapshotVM")
                updateIfCurrent { state ->
                    state.copy(syncing = false, syncMessage = "同步失败：${e.message ?: "未知错误"}")
                }
            }
        }
    }

    fun clearError() {
        updateState { state -> state.copy(error = null) }
    }

    /**
     * 复位。
     *
     * ViewModel 挂在宿主 Activity 作用域上，对话框关掉后实例还活着——
     * 不复位的话下次打开会残留上次的预览。账户名与已知账户保留，那是用户上下文。
     */
    fun reset() {
        cancelActiveJob()
        // R-04：在途行情同步一并取消（cancelActiveJob 已递增 resetEpoch，旧回调不会再写状态）
        syncJob?.cancel()
        syncJob = null
        accountRecomputeJob?.cancel()
        accountRecomputeJob = null
        updateState { state -> UiState(
            account = state.account,
            knownAccounts = state.knownAccounts
        ) }
    }

    companion object {
        /**
         * 解析出 0 条时的文案。
         *
         * 「一条都没读到」有三种成因，处置完全不同，必须分开说——否则用户只看到
         * 一句泛泛的「没有识别到持仓」，不知道该重截、该换导出、还是该怀疑图片糊了：
         *
         * 1. 一个表头都没认出（[incompleteCount] == 0）：**版式不符或图片太糊**，
         *    多半根本不是这个页面的截图；
         * 2. 认出了表头但一条都配不全（[incompleteCount] > 0）：**版式对了、图不完整**，
         *    截图被裁在卡片中间或分辨率过低；
         * 3. 有读出、只有部分读不懂：走预览页的部分成功提示（不经过本函数）。
         *
         * 基金E账户这条路额外给出「改用导出文件」这个下一步——导出明细比截图完整，
         * 这是本任务里唯一能根治「截图装不下」的办法。
         *
         * 纯函数（只拼字符串、不碰 Android），便于 JVM 单测直接钉文案。
         */
        internal fun zeroHoldingMessage(source: Source, incompleteCount: Int): String {
            val page = when (source) {
                Source.STOCK_SNAPSHOT -> "「中国结算 · 一码通持有查询」持仓列表"
                Source.FUND_EXPORT -> "基金E账户「公募基金查询」资产列表"
            }
            val reason = if (incompleteCount == 0) {
                "没找到持仓表格，可能不是${page}截图，或图片太糊。"
            } else {
                "认出了表格但读不全（$incompleteCount 行），截图可能被裁或分辨率过低。"
            }
            val next = when (source) {
                Source.STOCK_SNAPSHOT ->
                    "建议重新截图：从第一条持仓截到最后一条，中间不要折叠分组。"
                Source.FUND_EXPORT ->
                    "建议改用导出文件（更完整）：基金E账户 →「公募基金查询」→ 右上角导出 .xlsx，" +
                        "再选「导入场外基金」。"
            }
            return "没从这张图里读到持仓。$reason\n\n$next" +
                "\n\n可点「查看识别原文」，把内容发出来便于定位格式差异。"
        }

        /**
         * 工厂统一用 lifecycle 的 viewModelFactory DSL：initializer 按请求的 modelClass 自动匹配，
         * 免去手写 create(modelClass) 逐个 cast 的样板（原 9 个 VM 各一份，漏改一个就是运行期 ClassCastException）。
         */
        fun factory(container: AppContainer, source: Source): ViewModelProvider.Factory = viewModelFactory {
            initializer {
                HoldingSnapshotViewModel(
                    context = container.applicationContext,
                    repository = container.assetRepository,
                    service = container.holdingSnapshotService,
                    recognizer = container.imageTextRecognizer,
                    source = source
                )
            }
        }
    }
}
