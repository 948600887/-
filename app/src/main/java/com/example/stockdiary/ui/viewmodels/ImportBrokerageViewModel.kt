package com.example.stockdiary.ui.viewmodels

import android.net.Uri
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.lifecycle.viewModelScope
import com.example.stockdiary.data.importer.BrokerageImportService
import com.example.stockdiary.data.importer.SymbolResolver
import com.example.stockdiary.di.AppContainer
import com.example.stockdiary.utils.AppLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.nio.charset.Charset

/**
 * 交割单导入 ViewModel：唯一来源是券商导出的 CSV 文件。
 *
 *   SELECT_FILE(选文件) → MAPPING → PREVIEW → COMMITTING → RESULT
 *
 * 状态流与 IO 协程模板已上收至 [ImportWizardViewModel]；本类是三者中最复杂的：
 * 列映射、逐行代码防抖校验、同名联动、候选代码都留在这里。
 *
 * 交割单截图 OCR（只适配中国银河一家）已于 2026-12 下线：用户不再用截图导入流水，
 * 只走券商 CSV。导入数据的来源因此只有一个，`source` 这类标记已无意义，一并去掉。
 */
open class ImportBrokerageViewModel(
    private val service: BrokerageImportService
) : ImportWizardViewModel<ImportBrokerageViewModel.UiState>(ImportBrokerageViewModel.UiState()) {

    enum class Step { SELECT_FILE, MAPPING, PREVIEW, COMMITTING, RESULT }

    data class UiState(
        val step: Step = Step.SELECT_FILE,
        val uri: Uri? = null,
        val parseResult: BrokerageImportService.ParseResult? = null,
        val transactions: List<BrokerageImportService.ParsedTransaction> = emptyList(),
        val committing: Boolean = false,
        val commitResult: BrokerageImportService.CommitResult? = null,
        val error: String? = null,
        val charsetName: String = "GBK",
        /**
         * 每行「你可能想找的是」候选代码列表（key = rowNumber）。
         * 只有无法自动回填的行才会有候选——已经匹配好的行不需要占空间。
         */
        val suggestions: Map<Int, List<SymbolResolver.Candidate>> = emptyMap(),
        /** 本次自动回填了多少行（预览页顶部展示「自动匹配 N 行」） */
        val autoFilledCount: Int = 0,
        /**
         * 正在按新编码重新解析（P2-09）。
         * 期间旧 [parseResult] 还是上一编码的内容：UI 必须禁用「下一步」，
         * [applyMapping] 也会直接忽略，避免把乱码预览写进 [transactions] 甚至落库。
         */
        val reparsing: Boolean = false
    )

    /** 逐行的「补填证券代码」校验任务，用于防抖 */
    private val symbolCheckJobs = mutableMapOf<Int, Job>()

    /**
     * 预览页去重键集合缓存：一次全表读取后复用，避免同名联动/逐行校验每行都全表扫。
     * 换文件、重解析、重新映射或重置流程时失效。
     */
    private var knownDuplicateKeys: Set<String>? = null

    companion object {
        /** 输入停顿多久后才做校验与查库，避免每敲一个字符查一次库、也避免半截输入闪错误 */
        const val SYMBOL_CHECK_DEBOUNCE_MS = 450L

        /**
         * 6 位数字（可带 sh/sz/bj 前缀）。
         * 不再收 5 位港股代码：行情层没有 hk/rt_hk 请求通道，收进来只会落成永远取不到价的持仓。
         */
        val SYMBOL_PATTERN = Regex("^(?:(?:sh|sz|bj)\\d{6}|\\d{6})$", RegexOption.IGNORE_CASE)

        const val ERR_SYMBOL_FORMAT_PREFIX = "证券代码格式不正确"
        const val SYMBOL_HINT = "应为 6 位数字，如 515080（暂不支持 5 位港股代码）"

        /**
         * 工厂统一用 lifecycle 的 viewModelFactory DSL：initializer 按请求的 modelClass 自动匹配，
         * 免去手写 create(modelClass) 逐个 cast 的样板（原 9 个 VM 各一份，漏改一个就是运行期 ClassCastException）。
         */
        fun factory(container: AppContainer): ViewModelProvider.Factory = viewModelFactory {
            initializer {
                ImportBrokerageViewModel(container.brokerageImportService)
            }
        }
    }

    val supportedCharsets: List<Pair<String, Charset>> =
        BrokerageImportService.SUPPORTED_CHARSETS

    /** 列映射字段名（UI 下拉用） */
    val mappingFields = listOf("日期", "代码", "名称", "方向", "数量", "价格", "手续费", "账户", "不映射")

    /** CSV 文件被选中后：解析，自动探测编码与列映射，进入映射步骤 */
    fun onFileSelected(uri: Uri) {
        launchIo(
            logTag = "ImportVM",
            logMessage = { e -> "交割单解析失败: ${e.message}" },
            onError = { e ->
                updateState { state ->
                    state.copy(
                        step = Step.SELECT_FILE,
                        error = "解析失败: ${e.message ?: "未知错误"}"
                    )
                }
            }
        ) {
            knownDuplicateKeys = null
            updateState { state ->
                state.copy(
                    uri = uri, step = Step.MAPPING, error = null,
                    transactions = emptyList(), commitResult = null, reparsing = false
                )
            }
            val result = service.parse(uri)
            updateState { state ->
                state.copy(
                    parseResult = result,
                    charsetName = result.charset.name()
                )
            }
        }
    }

    /** 切换编码后重新解析（保留用户已调的列映射索引） */
    fun changeCharset(charsetName: String) {
        val uri = uiState.value.uri ?: return
        val charset = supportedCharsets.firstOrNull { it.first == charsetName }?.second ?: return
        // P2-09：同步段先置「重解析中」——UI 立刻禁用「下一步」，applyMapping 也会拒绝用旧解析结果；
        // launchIo 会取消在途的旧解析/旧映射任务并作废其回调，避免旧编码结果晚到覆盖新结果。
        updateState { it.copy(reparsing = true, error = null) }
        launchIo(
            logTag = "ImportVM",
            logMessage = { e -> "重新解析失败: ${e.message}" },
            onError = { e ->
                updateState { state ->
                    state.copy(reparsing = false, error = "重新解析失败: ${e.message}")
                }
            },
            onCancel = { updateState { it.copy(reparsing = false) } }
        ) {
            val oldMapping = uiState.value.parseResult?.mapping
            val result = service.reparse(uri, charset)
            val headers = result.csv.headers
            val clamped = result.mapping.copy(
                dateCol = oldMapping?.dateCol?.takeIf { it < headers.size } ?: result.mapping.dateCol,
                symbolCol = oldMapping?.symbolCol?.takeIf { it < headers.size } ?: result.mapping.symbolCol,
                nameCol = oldMapping?.nameCol?.takeIf { it < headers.size } ?: result.mapping.nameCol,
                typeCol = oldMapping?.typeCol?.takeIf { it < headers.size } ?: result.mapping.typeCol,
                quantityCol = oldMapping?.quantityCol?.takeIf { it < headers.size } ?: result.mapping.quantityCol,
                priceCol = oldMapping?.priceCol?.takeIf { it < headers.size } ?: result.mapping.priceCol,
                feeCol = oldMapping?.feeCol?.takeIf { it < headers.size } ?: result.mapping.feeCol,
                accountCol = oldMapping?.accountCol?.takeIf { it < headers.size } ?: result.mapping.accountCol
            )
            knownDuplicateKeys = null
            updateState { state ->
                state.copy(
                    parseResult = result.copy(mapping = clamped),
                    charsetName = charset.name(),
                    reparsing = false
                )
            }
        }
    }

    /** 更新某个字段映射的列索引 */
    fun updateMapping(field: String, colIndex: Int) {
        val current = uiState.value.parseResult ?: return
        val mapping = current.mapping
        val idx = if (field == "不映射") -1 else colIndex
        val newMapping = when (field) {
            "日期" -> mapping.copy(dateCol = idx)
            "代码" -> mapping.copy(symbolCol = idx)
            "名称" -> mapping.copy(nameCol = idx)
            "方向" -> mapping.copy(typeCol = idx)
            "数量" -> mapping.copy(quantityCol = idx)
            "价格" -> mapping.copy(priceCol = idx)
            "手续费" -> mapping.copy(feeCol = idx)
            "账户" -> mapping.copy(accountCol = idx)
            else -> mapping
        }
        updateState { state -> state.copy(parseResult = current.copy(mapping = newMapping)) }
    }

    /** 确认列映射 → mapRows → 进入预览 */
    fun applyMapping() {
        val snapshot = uiState.value
        // P2-09（2026-12-31）：重解析未完成时不能拿旧的 parseResult 生成预览——那时 charsetName
        // 已经换成新编码、内容却还是旧编码的乱码，写进 transactions 会一路带到落库。
        if (snapshot.reparsing) return
        val parsed = snapshot.parseResult ?: return
        launchIo(
            logTag = "ImportVM",
            logMessage = { e -> "转换交易记录失败: ${e.message}" },
            onError = { e ->
                updateState { state -> state.copy(error = "转换失败: ${e.message}") }
            }
        ) {
            knownDuplicateKeys = null
            val mapped = service.autoFillSymbols(service.mapRows(parsed))
            updateState { state ->
                state.copy(
                    transactions = mapped,
                    step = Step.PREVIEW,
                    autoFilledCount = mapped.count {
                        it.symbol.isNotBlank() && it.symbolSource.isNotEmpty()
                    }
                )
            }
            refreshSuggestions()
        }
    }

    /** 在预览页切换某行的跳过勾选 */
    fun toggleSkip(rowNumber: Int) {
        val txs = uiState.value.transactions.map {
            if (it.rowNumber == rowNumber) it.copy(skip = !it.skip) else it
        }
        updateState { state -> state.copy(transactions = txs) }
    }

    /**
     * 在预览页编辑某行的证券代码。
     *
     * 券商 CSV 的代码列可能没映射、也可能本身就空，绝大多数行会先由
     * [BrokerageImportService.autoFillSymbols] 自动回填；这里处理的是**没自动匹配上**的那部分行。
     *
     * 这一次手填不会白填：代码校验通过后立刻做两件事——
     * 1. 写进记忆库（`名称 → 代码`），**下次同名标的直接自动回填，不用再填**；
     * 2. 同步给本批数据里剩下的同名行（一张单子里同一标的常出现多次）。
     *
     * 输入即时回显；格式校验与查重做 [SYMBOL_CHECK_DEBOUNCE_MS] 防抖，
     * 既避免每敲一个字符就查一次库，也避免"5"这种半截输入立刻闪出格式错误。
     */
    fun updateSymbol(rowNumber: Int, raw: String) {
        val value = raw.trim()
        updateTransaction(rowNumber) { tx ->
            tx.copy(
                symbol = value,
                // 用户动过手就把"自动匹配"标签摘掉，避免用户以为这是系统猜的
                symbolSource = "",
                errors = tx.errors.filterNot { isSymbolNote(it) },
                isDuplicate = false // 代码变了，上一次的查重结论作废
            )
        }
        symbolCheckJobs.remove(rowNumber)?.cancel()
        symbolCheckJobs[rowNumber] = viewModelScope.launch {
            delay(SYMBOL_CHECK_DEBOUNCE_MS)
            try {
                val valid = validateSymbolRow(rowNumber)
                if (valid) {
                    val tx = uiState.value.transactions.firstOrNull { it.rowNumber == rowNumber }
                    if (tx != null && tx.symbol.isNotBlank() && tx.name.isNotBlank()) {
                        // 记住这次手填，下次同名标的直接自动回填
                        service.rememberSymbol(tx.name, tx.symbol)
                        propagateToSameName(rowNumber)
                        refreshSuggestions()
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // 校验失败（如数据库异常）只记日志，不能让防抖任务崩掉整个作用域
                AppLogger.w("代码校验失败 row=$rowNumber: ${e.message}", "ImportBrokerage")
            }
        }
    }

    /**
     * 把某一行的代码同步给本批数据里**同名但还空着**的行。
     *
     * 一份对账单里同一个标的出现多次很常见（分批买入），让用户一行行填同样的
     * 6 位数字毫无意义。填一行，其余自动跟随（标记来源「本批同名」，用户一眼看得出是联动的）。
     */
    private suspend fun propagateToSameName(originRow: Int) {
        val snapshot = uiState.value.transactions
        val origin = snapshot.firstOrNull { it.rowNumber == originRow } ?: return
        val key = SymbolResolver.key(origin.name)
        if (key.isBlank() || origin.symbol.isBlank()) return

        val targets = snapshot.filter {
            it.rowNumber != originRow && it.symbol.isBlank() && SymbolResolver.key(it.name) == key
        }
        if (targets.isEmpty()) return

        val targetRows = targets.map { it.rowNumber }.toSet()
        updateState { state ->
            state.copy(
                transactions = uiState.value.transactions.map { tx ->
                    if (tx.rowNumber !in targetRows) tx
                    else tx.copy(
                        symbol = origin.symbol,
                        symbolSource = BrokerageImportService.SYMBOL_SRC_SAME_ROW,
                        errors = tx.errors.filterNot { isSymbolNote(it) }
                    )
                }
            )
        }
        // 联动填上的行同样要查一次重，避免把已导入过的流水重复写一遍
        targetRows.forEach { row ->
            try {
                validateSymbolRow(row)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLogger.w("联动行校验失败 row=$row: ${e.message}", "ImportBrokerage")
            }
        }
    }

    /**
     * 刷新「候选代码」列表：只给还没填上代码的行查，同名标的只查一次库。
     * 候选以 chips 形式展示在预览页，用户点一下即可填入（并顺带写进记忆）。
     */
    private suspend fun refreshSuggestions() {
        val pending = uiState.value.transactions.filter {
            it.symbol.isBlank() && it.name.isNotBlank()
        }
        if (pending.isEmpty()) {
            if (uiState.value.suggestions.isNotEmpty()) {
                updateState { state -> state.copy(suggestions = emptyMap()) }
            }
            return
        }
        val cache = LinkedHashMap<String, List<SymbolResolver.Candidate>>()
        val next = LinkedHashMap<Int, List<SymbolResolver.Candidate>>()
        for (tx in pending) {
            val key = SymbolResolver.key(tx.name)
            if (key.isBlank()) continue
            val cands = cache.getOrPut(key) { service.suggestSymbols(tx.name) }
            if (cands.isNotEmpty()) next[tx.rowNumber] = cands
        }
        updateState { state -> state.copy(suggestions = next) }
    }

    /**
     * 校验单行的证券代码，并刷新它的重复标记。
     *
     * @return 代码是否合法（非空且格式正确）且不与库内记录重复。调用方据此决定是否写入记忆。
     */
    private suspend fun validateSymbolRow(rowNumber: Int): Boolean {
        val tx = uiState.value.transactions.firstOrNull { it.rowNumber == rowNumber } ?: return false
        var duplicate = false
        val notes = when {
            tx.symbol.isBlank() -> listOf(BrokerageImportService.ERR_SYMBOL_REQUIRED)
            !SYMBOL_PATTERN.matches(tx.symbol) -> listOf(symbolFormatError(tx.symbol))
            else -> {
                duplicate = try {
                    val keys = knownDuplicateKeys ?: service.loadDuplicateKeys().also {
                        knownDuplicateKeys = it
                    }
                    service.isDuplicate(tx, keys)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    false
                }
                emptyList()
            }
        }
        updateTransaction(rowNumber) { current ->
            current.copy(
                errors = current.errors.filterNot { isSymbolNote(it) } + notes,
                isDuplicate = duplicate
            )
        }
        return notes.isEmpty() && !duplicate
    }

    private fun isSymbolNote(msg: String): Boolean =
        msg == BrokerageImportService.ERR_SYMBOL_REQUIRED || msg.startsWith(ERR_SYMBOL_FORMAT_PREFIX)

    private fun symbolFormatError(symbol: String): String =
        "$ERR_SYMBOL_FORMAT_PREFIX：$symbol（$SYMBOL_HINT）"

    private fun updateTransaction(
        rowNumber: Int,
        transform: (BrokerageImportService.ParsedTransaction) -> BrokerageImportService.ParsedTransaction
    ) {
        val txs = uiState.value.transactions.map {
            if (it.rowNumber == rowNumber) transform(it) else it
        }
        updateState { state -> state.copy(transactions = txs) }
    }

    /** 确认提交：统一走 BrokerageImportService.commit */
    fun commit() {
        // 重入守卫必须在**同步段最前面**置位，不能等到协程里再置：
        // service.commit 的去重是「先查再写」，两个并发事务都会先查到「库里没有这条」，
        // 于是同一批交易回放两遍、持仓直接翻倍。连点两下「确认导入」就够触发。
        // 写法与 SettingsViewModel.exportData:167 的导出守卫一致（同步置位再 launch）。
        if (uiState.value.committing) return
        updateState { state -> state.copy(committing = true) }

        val txs = uiState.value.transactions
        launchIo(
            logTag = "ImportVM",
            logMessage = { e -> "交割单提交失败: ${e.message}" },
            onError = { e ->
                updateState { state ->
                    state.copy(
                        committing = false,
                        step = Step.PREVIEW,
                        error = "提交失败: ${e.message}"
                    )
                }
            },
            onCancel = { updateState { it.copy(committing = false, step = Step.PREVIEW) } }
        ) {
            updateState { state -> state.copy(step = Step.COMMITTING, committing = true) }
            val result = service.commit(txs)
            updateState { state ->
                state.copy(
                    committing = false, commitResult = result, step = Step.RESULT
                )
            }
            // 不在本入口刷新当日快照（2026-11-11 审查修复，最小方案）：
            // SyncSnapshotPolicy.refreshTodaySnapshotAfterImport 的契约是「导入落库 + 导入后
            // 行情同步之后才刷新」，参数必须是 PriceSyncCoordinator.sync 返回的 SyncResult
            // （截图导入 HoldingSnapshotVM、币安导入 BinanceImportVM 都先跑 sync 再刷）。
            // 唯独交割单入口既不补前置行情同步，也不该把 commit 的 successCount 冒充同步结果：
            // applyBuy 新建 Asset 不设 currentPrice，会按成交价 purchasePrice 估值，此时
            // replaceSnapshotForDate 会删当日全部旧快照并不可逆覆盖掉当天已有的点，
            // 把未同步的价格固化进历史曲线。补前置 sync 会引入网络调用、改变导入耗时与失败分支
            // 语义，故按约定回到原状：等后台 Worker / 用户手动刷新时补当日快照。
        }
    }

    /** 返回映射步骤重新调整（仅 CSV 流程） */
    fun backToMapping() {
        knownDuplicateKeys = null
        updateState { state -> state.copy(step = Step.MAPPING, transactions = emptyList()) }
    }

    /** 重置整个流程 */
    fun reset() {
        cancelActiveJob()
        symbolCheckJobs.values.forEach { it.cancel() }
        symbolCheckJobs.clear()
        knownDuplicateKeys = null
        updateState { UiState() }
    }

    fun clearError() {
        updateState { state -> state.copy(error = null) }
    }

}
