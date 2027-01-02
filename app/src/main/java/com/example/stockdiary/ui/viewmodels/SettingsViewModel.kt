package com.example.stockdiary.ui.viewmodels

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.stockdiary.common.Result
import com.example.stockdiary.data.backup.BackupCodec
import com.example.stockdiary.data.backup.BackupManager
import com.example.stockdiary.data.backup.BackupPayload
import com.example.stockdiary.data.backup.BackupSummary
import com.example.stockdiary.data.backup.BackupRestoreSanitizer
import com.example.stockdiary.data.backup.InvalidBackupException
import com.example.stockdiary.data.backup.PrefsSection
import com.example.stockdiary.data.backup.UnsupportedBackupVersionException
import com.example.stockdiary.database.SymbolCount
import com.example.stockdiary.data.prefs.SnapshotFloorPointStore
import com.example.stockdiary.data.prefs.QuoteAsOfStore
import com.example.stockdiary.data.repository.AssetRepository
import com.example.stockdiary.data.prefs.DashboardPreferences
import com.example.stockdiary.data.prefs.DashboardPreferencesManager
import com.example.stockdiary.data.export.DataExporter
import com.example.stockdiary.common.DataMaintenanceGate
import com.example.stockdiary.common.PriceCacheMaintenance
import com.example.stockdiary.data.repository.AssetSyncFailureStore
import com.example.stockdiary.data.sync.AssetSyncManager
import com.example.stockdiary.data.sync.DividendAuditScheduler
import com.example.stockdiary.data.sync.DividendPrefetchScheduler
import com.example.stockdiary.data.repository.PriceSyncPreferencesManager
import com.example.stockdiary.data.sync.PriceSyncScheduler
import com.example.stockdiary.data.sync.SnapshotScheduler
import com.example.stockdiary.data.repository.DividendRepository
import com.example.stockdiary.data.repository.SnapshotRepository
import com.example.stockdiary.data.repository.TransactionRepository
import com.example.stockdiary.data.dividend.FuyaoCredentialsManager
import com.example.stockdiary.data.price.SkillCredentialsManager
import com.example.stockdiary.utils.AppLogger
import com.example.stockdiary.data.price.DataSourceHealth
import com.example.stockdiary.data.price.DataSourceHealthChecker
import com.example.stockdiary.diagnostics.LogDiagnostics
import com.example.stockdiary.data.price.ExchangeRateManager
import com.example.stockdiary.utils.maskApiKey
import com.example.stockdiary.ui.theme.ThemeManager
import com.example.stockdiary.ui.theme.ThemeMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CancellationException
import java.io.BufferedWriter
import java.io.File
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.io.InputStream
import java.io.InputStreamReader

/**
 * 待恢复备份的**原子**状态：Uri 与只读摘要必须同生共死，一起留在 ViewModel 里。
 *
 * B2/B4：以前 Uri 存在 [androidx.compose.runtime.remember] 中、摘要存在 UiState，
 * 旋转屏幕（本 App 未声明 orientation 的 configChanges）会丢 Uri 留摘要，确认框照常弹出
 * 但点确认时 `uri == null`，静默什么都不做；另外 UI 先改 Uri 再调可能被 `isBackingUp`
 * 守卫拒绝的 VM 方法，会留下 Uri/摘要错配。现在 [readBackup] 一次性把两者写入本对象，
 * UI 只消费、不持有 Uri。
 */
data class PendingRestore(val uri: Uri, val summary: BackupSummary)

/**
 * 一组「笔数」的两种口径，**必须同时算、不能混用**：
 *
 * - [scoped]：「我的」页展示口径 —— 只数当前资产 symbol 下的记录（孤儿不计，
 *   见 2026-12-09「换标的不迁移历史」的拍板）。用户看着这个数字去找记录，孤儿永远找不到。
 * - [total]：**导出口径** —— 整张表的行数。导出是全量的（分页遍历整表写 CSV），
 *   所以对话框的「交易 N 笔」若用 [scoped]，就会出现「显示 N 笔、CSV 却是 N+孤儿 行」；
 *   记录只剩孤儿时 [scoped]==0 还会让对应选项从对话框里**消失**，而数据仍在库里导得出来。
 *
 * 计数来自 SQL `COUNT(*) GROUP BY symbol` 的计数投影（只发 symbol→行数，不读整行实体）；
 * 两个口径由同一份计数投影同时算出，保证同一快照。
 */
internal data class SymbolScopedCounts(val scoped: Int, val total: Int)

/**
 * 按「当前资产 symbol 集合」过滤后的笔数与全表笔数。
 *
 * 纯函数、单独抽出来只为能在 JVM 单测里钉死「只剩孤儿时 scoped=0 但 total>0」这条边界
 * —— 那正是导出选项会被误隐藏的成因。
 */
internal fun symbolScopedCounts(
    countsBySymbol: List<SymbolCount>,
    currentSymbols: Set<String>
): SymbolScopedCounts = SymbolScopedCounts(
    scoped = countsBySymbol.sumOf { if (it.symbol in currentSymbols) it.count else 0 },
    total = countsBySymbol.sumOf { it.count }
)

/**
 * 备份文件读取/导出的绝对上限（字节）。
 *
 * 流式解析/编码后不再构造整棵 JSON 树，但实体列表仍驻留堆；32MB 是硬上限，
 * 实际还会按可用堆动态下调（见 [effectiveBackupLimitBytes]）。
 */
internal const val MAX_BACKUP_BYTES = 32L * 1024 * 1024

/** 当前 JVM 可用堆字节数（max - 已用）。 */
internal fun availableHeapBytes(runtime: Runtime = Runtime.getRuntime()): Long {
    val used = runtime.totalMemory() - runtime.freeMemory()
    return (runtime.maxMemory() - used).coerceAtLeast(0L)
}

/**
 * 按可用堆动态下调后的备份字节上限：不超过 32MB，也不超过可用堆的 1/4（至少 1MB）。
 * 低内存设备上宁可在导出/读取前就明确拒绝，也不要等 OOM（Error，不是 Exception）。
 */
internal fun effectiveBackupLimitBytes(availableHeapBytes: Long): Long {
    val heapBased = (availableHeapBytes / 4).coerceAtLeast(1024L * 1024)
    return minOf(MAX_BACKUP_BYTES, heapBased)
}

/** 用户可见的上限文案（32MB / 512KB 等）。 */
private fun formatBackupLimit(limitBytes: Long): String =
    if (limitBytes >= 1024L * 1024) "${limitBytes / 1024 / 1024}MB" else "${limitBytes / 1024}KB"

/** 边写边计字节并执行动态上限的 OutputStream（导出备份用）。 */
internal class LimitedBackupOutputStream(
    private val delegate: OutputStream,
    private val limitBytes: Long,
    private val onExceed: (Long) -> Throwable
) : OutputStream() {
    var bytesWritten: Long = 0L
        private set

    override fun write(b: Int) {
        val next = bytesWritten + 1
        if (next > limitBytes) throw onExceed(next)
        delegate.write(b)
        bytesWritten = next
    }

    override fun write(b: ByteArray, off: Int, len: Int) {
        if (len == 0) return
        val next = bytesWritten + len
        if (next > limitBytes) throw onExceed(next)
        delegate.write(b, off, len)
        bytesWritten = next
    }

    override fun flush() = delegate.flush()
    override fun close() = delegate.close()
}

/** 读取备份得到的文本与原始字节数（BOM 已剥离，字节数含 BOM 原始字节）。 */
internal data class BackupText(val text: String, val byteCount: Long)

/**
 * 从输入流读取备份文本：UTF-8、去掉 BOM、边读边计字节，超过 [limitBytes] 立刻中止。
 *
 * 抽成顶层纯函数（只依赖 JDK InputStream）便于 JVM 单测直接钉死 BOM/截断/超限三条边界；
 * [SettingsViewModel.readBackupText] 只负责打开 SAF 流与读取声明大小。
 */
internal fun readBackupTextFromStream(
    input: InputStream,
    declaredSize: Long,
    limitBytes: Long
): BackupText {
    if (declaredSize > limitBytes) throw backupOversize(declaredSize, limitBytes)

    var totalBytes = 0L
    val counting = object : java.io.FilterInputStream(input) {
        override fun read(): Int {
            val b = super.read()
            if (b >= 0) {
                totalBytes++
                if (totalBytes > limitBytes) throw backupOversize(totalBytes, limitBytes)
            }
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val read = super.read(b, off, len)
            if (read > 0) {
                totalBytes += read
                if (totalBytes > limitBytes) throw backupOversize(totalBytes, limitBytes)
            }
            return read
        }
    }
    val builder = StringBuilder()
    InputStreamReader(counting, Charsets.UTF_8).use { reader ->
        val chunk = CharArray(8 * 1024)
        while (true) {
            val read = reader.read(chunk)
            if (read < 0) break
            builder.append(chunk, 0, read)
        }
    }
    return BackupText(
        text = builder.toString().removePrefix("\uFEFF"),
        byteCount = totalBytes
    )
}

internal fun backupOversize(bytes: Long, limitBytes: Long): InvalidBackupException {
    val mb = bytes / 1024 / 1024
    return InvalidBackupException(
        "备份文件过大（约 ${mb}MB），当前可用内存下单次恢复上限 ${formatBackupLimit(limitBytes)}"
    )
}

/**
 * 导出侧的体积超限提示。
 *
 * 与 [backupOversize]（恢复侧）共用同一个上限口径，但措辞不同：
 * 这里要说清「导出去也恢复不回来」这一后果，否则用户会以为是我们不让他备份。
 */
internal fun backupExportOversize(bytes: Long, limitBytes: Long): InvalidBackupException {
    val mb = bytes / 1024 / 1024
    return InvalidBackupException(
        "备份数据约 ${mb}MB，超过当前可用内存下单次恢复上限 ${formatBackupLimit(limitBytes)} —— " +
            "这样的文件导出去也恢复不回来，已放弃保存。可先清理历史快照或旧交易再备份"
    )
}

/** 当前堆压统计（给备份/恢复日志用）。 */
private fun heapSnapshot(): String {
    val runtime = Runtime.getRuntime()
    val used = runtime.totalMemory() - runtime.freeMemory()
    return "used=${used / 1024}KB/max=${runtime.maxMemory() / 1024}KB"
}

/**
 * 「清除所有数据」里日志没能确认清掉时的提示文案。
 *
 * 刻意写成「已知未完成」而不是「失败」：库、偏好、缓存都已经清干净，
 * 只有日志文件还没删完（清理任务在后台队列里）。报失败会让用户以为清库没成功，
 * 从而反复点「清除」，而重复清库本身是有风险的动作。
 */
private const val DELETE_LOG_PENDING_NOTICE =
    "数据已清除，但运行日志还在清理中（不影响使用），可稍后在「运行日志」里再清一次"

class SettingsViewModel(
    private val appContext: Context,
    private val assetRepository: AssetRepository,
    /** 快照读写走快照仓库本身（体检第 7 条：不再经 AssetRepository 的一行转发） */
    private val snapshotRepository: SnapshotRepository,
    private val dividendRepository: DividendRepository,
    private val transactionRepository: TransactionRepository,
    private val dataExporter: DataExporter,
    private val dashboardPreferencesManager: DashboardPreferencesManager,
    private val dataSourceHealthChecker: DataSourceHealthChecker,
    private val priceSyncPreferencesManager: PriceSyncPreferencesManager,
    private val priceCacheMaintenance: PriceCacheMaintenance,
    private val backupManager: BackupManager,
    private val fuyaoCredentialsManager: FuyaoCredentialsManager,
    private val skillCredentialsManager: SkillCredentialsManager,
    /**
     * 清库 / 恢复在事务外、维护闸内执行的数据库维护（VACUUM 达标才做）。
     * 默认空操作保持既有单测构造兼容；生产工厂传入 [DatabaseMaintenance.vacuumIfNeeded]。
     */
    private val afterMaintenanceVacuum: suspend () -> Unit = {}
) : ViewModel() {


    private val _uiState = MutableStateFlow(
        SettingsUiState(
            autoPriceSyncEnabled = priceSyncPreferencesManager.isAutoSyncEnabled(),
            lastPriceSyncTime = priceSyncPreferencesManager.getLastSyncTimeMillis(),
            stockIntradaySyncEnabled = priceSyncPreferencesManager.isStockIntradaySyncEnabled(),
            cryptoAutoSyncEnabled = priceSyncPreferencesManager.isCryptoAutoSyncEnabled(),
            usdRate = ExchangeRateManager.getRate("USD"),
            usdRateUpdatedAt = ExchangeRateManager.getLastRefreshTimeMillis()
        )
    )
    val uiState: StateFlow<SettingsUiState> = _uiState.asStateFlow()

    /**
     * 自定义仪表盘偏好。直接复用 Manager 的全应用唯一偏好流：本页写入后 Manager 同步更新流，
     * 设置页 / 仪表盘 / 持仓页 / 历史页看到的是同一份值，不需要各持副本再回前台重读。
     */
    val dashboardPreferences: StateFlow<DashboardPreferences> =
        dashboardPreferencesManager.preferences

    init {
        // 数据源 Key 的磁盘镜像：先同步读一次，避免首帧显示「未配置」再跳变。
        refreshDataSourceKeys()
        // Room Flow 在数据库异常时会向收集者抛错，不兜住会让 viewModelScope 崩溃
        // 只收集计数，不把整表塞进 SettingsUiState（见 SettingsUiState.assetCount 的 KDoc）。
        // Room 仍会发全量列表，但 map 成 Int 后立刻丢弃，不跨重组持有。
        viewModelScope.launch {
            try {
                assetRepository.getAllAssets()
                    .map { it.size }
                    .distinctUntilChanged()
                    .collect { count -> _uiState.update { state -> state.copy(assetCount = count) } }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLogger.e("资产计数流收集异常: ${e.message}", e, "SettingsVM")
            }
        }
        viewModelScope.launch {
            try {
                snapshotRepository.getAllSnapshots()
                    .map { it.size }
                    .distinctUntilChanged()
                    .collect { count -> _uiState.update { state -> state.copy(snapshotCount = count) } }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLogger.e("快照计数流收集异常: ${e.message}", e, "SettingsVM")
            }
        }
        viewModelScope.launch {
            try {
                // 「我的」页的**笔数只算当前资产**（2026-12-10 口径对齐）：
                // 用户 2026-12-09 已拍板「换标的不迁移历史」，旧 symbol 下的流水/分红
                // 原样留在库里。从前这里直接数整张表，于是笔数里混进了用户在主页面
                // 永远找不到来源的孤儿记录（「流水多 3 笔、持仓页一笔都没有」）。
                // 这里只在**读侧**过滤，不删任何数据、不动迁移策略。
                // 同一次收集里同时算出**全表**笔数（totalTransactionCount）：导出对话框必须
                // 用全量数字，否则「显示 N 笔、CSV 却是 N+孤儿 行」；极端情况下（记录只剩孤儿）
                // 过滤后为 0 会让「交易对账单」选项直接消失，而数据还在库里、也导得出来。
                combine(
                    assetRepository.getAssetSymbolsFlow(),
                    transactionRepository.getCountsBySymbolFlow()
                ) { currentSymbols, countsBySymbol ->
                    symbolScopedCounts(
                        countsBySymbol = countsBySymbol,
                        currentSymbols = currentSymbols.toSet()
                    )
                }
                    .distinctUntilChanged()
                    .collect { counts ->
                        _uiState.update {
                            it.copy(
                                transactionCount = counts.scoped,
                                totalTransactionCount = counts.total
                            )
                        }
                    }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLogger.e("交易计数流收集异常: ${e.message}", e, "SettingsVM")
            }
        }
        viewModelScope.launch {
            try {
                // 同交易笔数：分红笔数只统计当前资产 symbol 下的记录，孤儿不计。
                // 同交易笔数：分红笔数只统计当前资产 symbol 下的记录，孤儿不计；
                // totalDividendCount 是全表口径，专供导出对话框（理由见上）。
                combine(
                    assetRepository.getAssetSymbolsFlow(),
                    dividendRepository.getCountsBySymbolFlow()
                ) { currentSymbols, countsBySymbol ->
                    symbolScopedCounts(
                        countsBySymbol = countsBySymbol,
                        currentSymbols = currentSymbols.toSet()
                    )
                }
                    .distinctUntilChanged()
                    .collect { counts ->
                        _uiState.update {
                            it.copy(totalDividendCount = counts.total)
                        }
                    }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLogger.e("分红计数流收集异常: ${e.message}", e, "SettingsVM")
            }
        }
    }

    enum class ExportType {
        TEXT,
        CSV_ASSETS,
        CSV_SNAPSHOTS,
        CSV_TRANSACTIONS,
        CSV_STATEMENT,
        CSV_DIVIDENDS
    }

    fun exportData(context: Context, type: ExportType) {
        // 导出中/备份中/清空中再次点击（比如分享面板取消后立刻重试）直接忽略，
        // 避免两份并发落盘、状态互相覆盖（F-02：三类写操作互斥，统一看 isBusy）。
        // 标记必须在 launch 之前同步置位，否则连点两下时第二个调用还看不到 true，守卫形同虚设。
        if (_uiState.value.isBusy) return
        _uiState.update { state -> state.copy(isExporting = true, exportResult = null) }
        viewModelScope.launch(Dispatchers.IO) {
            try {
                // 按类型只查需要的表：原先不管导哪种都读 assets + snapshots + transactions 三张全表，
                // 老用户（几千条快照、上万条交易）导出「资产」时会白读两遍无关数据。
                val result = when (type) {
                    ExportType.TEXT -> dataExporter.exportToText(assetRepository.getAllAssets().first())
                    ExportType.CSV_ASSETS -> dataExporter.exportAssetsToCSV(assetRepository.getAllAssets().first())
                    ExportType.CSV_SNAPSHOTS ->
                        dataExporter.exportSnapshotsToCSV(snapshotRepository.getAllSnapshotsSync())
                    ExportType.CSV_TRANSACTIONS -> dataExporter.exportTransactionsPagedCSV(
                        assetRepository.getAllAssets().first()
                    ) { offset, limit -> transactionRepository.getTransactionsPaged(offset, limit) }
                    ExportType.CSV_STATEMENT -> dataExporter.exportStatementPagedCSV(
                        assetRepository.getAllAssets().first(),
                        snapshotRepository.getAllSnapshotsSync(),
                        { offset, limit -> transactionRepository.getTransactionsPaged(offset, limit) },
                        { offset, limit -> dividendRepository.getDividendsPaged(offset, limit) }
                    )
                    ExportType.CSV_DIVIDENDS -> dataExporter.exportDividendsPagedCSV(
                        assetRepository.getAllAssets().first()
                    ) { offset, limit -> dividendRepository.getDividendsPaged(offset, limit) }
                }
                result.fold(
                    onSuccess = { uri ->
                        withContext(Dispatchers.Main) { shareExport(context, uri, exportTitle(type)) }
                        // 成功也给一条提示：此前只弹分享面板，用户取消后不知道文件在哪儿
                        _uiState.update { state ->
                            state.copy(
                                isExporting = false,
                                exportResult = Result.success(
                                    "已生成 ${uri.lastPathSegment?.substringAfterLast('/') ?: "导出文件"}"
                                )
                            )
                        }
                    },
                    onFailure = { e ->
                        _uiState.update { state ->
                            state.copy(
                                isExporting = false,
                                exportResult = Result.failure(e.message ?: "导出失败")
                            )
                        }
                    }
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: OutOfMemoryError) {
                // OOM 是 Error 不是 Exception：不接住会直接闪退
                AppLogger.e("导出失败（内存不足）: ${e.message}", e, "SettingsVM")
                _uiState.update {
                    state -> state.copy(
                        isExporting = false,
                        exportResult = Result.failure(outOfMemoryFailure("导出数据", e))
                    )
                }
            } catch (e: Exception) {
                AppLogger.e("导出失败: ${e.message}", e, "SettingsVM")
                _uiState.update { state -> state.copy(isExporting = false, exportResult = Result.failure(e)) }
            }
        }
    }

    private fun exportTitle(type: ExportType): String = when (type) {
        ExportType.TEXT -> "资产报告"
        ExportType.CSV_ASSETS -> "资产数据"
        ExportType.CSV_SNAPSHOTS -> "历史快照"
        ExportType.CSV_TRANSACTIONS -> "交易对账单"
        ExportType.CSV_STATEMENT -> "综合对账单"
        ExportType.CSV_DIVIDENDS -> "分红明细"
    }

    /**
     * 拉起系统分享面板。
     *
     * [ClipData] 与 `EXTRA_STREAM` 必须同时给：部分接收方（旧版微信、邮件客户端）只读
     * ClipData，只设 EXTRA_STREAM 时面板里选得中却发不出附件。
     */
    private fun shareExport(context: Context, uri: Uri, title: String) {
        val mime = context.contentResolver.getType(uri)
            ?: if (uri.lastPathSegment?.endsWith(".txt") == true) "text/plain" else "text/csv"
        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = mime
            putExtra(Intent.EXTRA_STREAM, uri)
            clipData = ClipData.newUri(context.contentResolver, title, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(shareIntent, title))
    }

    // ==================================================================
    // 全量备份 / 恢复（SAF）
    //
    // 为什么走 SAF 而不是复用既有 FileProvider 分享：CreateDocument / OpenDocument
    // 让用户自己选保存位置与文件，脱离 cacheDir/exports —— 那份目录是临时导出区，
    // DataExporter 会按用途分组只保留最近几份（CSV 还按导出类型前缀细分），留底不可靠。
    // 备份是可回灌的结构化 JSON（Room 7 张表），与 6 种给人看的 CSV 对账单是两回事。
    // ==================================================================

    /**
     * 导出全量备份到用户在 SAF 里选定的 [uri]。
     *
     * 流式编码直接写入 SAF 输出流（`BackupCodec.encodeTo` + 字节上限护栏），不再在内存里
     * 拼整份 JSON；中途失败/超限时删掉 CreateDocument 已建好的空文件/残件，避免误以为备份成功。
     */
    fun exportBackup(uri: Uri) {
        // 与既有 6 种导出共用守卫（连点只跑一次）；F-02：清空中也挡住「恢复进行中又点导出」
        // 这类跨操作并发写库。标记必须在 launch 之前同步置位。
        if (_uiState.value.isBusy) return
        // L1：导出会清掉残留的待恢复确认框，那份 Uri 的持久读授权也要一并释放
        _uiState.value.pendingRestore?.uri?.let { releaseBackupUri(it) }
        _uiState.update {
            it.copy(
                isExporting = true,
                isBackingUp = true,
                exportResult = null,
                backupResult = null,
                // B4 ②：任何一次备份动作开始都清掉残留的待恢复确认框，避免 UI 状态错配
                pendingRestore = null
            )
        }
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val payload = collectBackupPayload()
                // 按当前可用堆动态下调上限，导出与恢复两侧共用同一口径：
                // 太低的堆即使写出去也读不回来，而且大对象编码本身就可能 OOM。
                val limit = effectiveBackupLimitBytes(availableHeapBytes())
                val startedAt = System.nanoTime()
                val output = appContext.contentResolver.openOutputStream(uri)
                    ?: throw IllegalStateException("无法打开所选保存位置，请重新选择目录")
                var writtenBytes = 0L
                output.use { raw ->
                    // 流式编码 + 边写边计字节：不再构建整份 JSON 字符串/ByteArray，
                    // 超过动态上限立刻中断，交给 catch 删掉半截文件。
                    val limited = LimitedBackupOutputStream(raw, limit) {
                        backupExportOversize(it, limit)
                    }
                    val writer = BufferedWriter(OutputStreamWriter(limited, Charsets.UTF_8), 16 * 1024)
                    writer.use { w ->
                        BackupCodec.encodeTo(payload, w)
                        w.flush()
                    }
                    writtenBytes = limited.bytesWritten
                }
                val elapsedMs = (System.nanoTime() - startedAt) / 1_000_000
                val totalRows = payload.assets.size + payload.snapshots.size + payload.snapshotDetails.size +
                    payload.dividends.size + payload.transactions.size + payload.stockBasics.size +
                    payload.fundNavCaches.size
                AppLogger.i(
                    "备份导出 encode+写盘完成：bytes=$writtenBytes, rows=$totalRows " +
                        "(assets=${payload.assets.size}, snapshots=${payload.snapshots.size}, " +
                        "transactions=${payload.transactions.size}, dividends=${payload.dividends.size}), " +
                        "耗时 ${elapsedMs}ms, ${heapSnapshot()}",
                    "SettingsVM"
                )
                val message = "全量备份已保存（资产 ${payload.assets.size} · " +
                    "快照 ${payload.snapshots.size} · 交易 ${payload.transactions.size} · " +
                    "分红 ${payload.dividends.size}）"
                _uiState.update {
                    it.copy(
                        isExporting = false,
                        isBackingUp = false,
                        exportResult = Result.success(message),
                        backupResult = Result.success(message)
                    )
                }
            } catch (e: CancellationException) {
                _uiState.update { it.copy(isExporting = false, isBackingUp = false, pendingRestore = null) }
                throw e
            } catch (e: OutOfMemoryError) {
                // OOM 是 Error 不是 Exception：必须显式接住，否则直接闪退
                runCatching { appContext.contentResolver.delete(uri, null, null) }
                AppLogger.e("全量备份导出失败（内存不足）: ${e.message}", e, "SettingsVM")
                val failure: Result<String> = Result.failure(outOfMemoryFailure("备份导出", e))
                _uiState.update {
                    it.copy(
                        isExporting = false,
                        isBackingUp = false,
                        pendingRestore = null,
                        exportResult = failure,
                        backupResult = failure
                    )
                }
            } catch (e: Exception) {
                // 清掉残件：CreateDocument 已经把空文件建出来了
                runCatching { appContext.contentResolver.delete(uri, null, null) }
                AppLogger.e("全量备份导出失败: ${e.message}", e, "SettingsVM")
                // 体积超限这类已经是给用户看的中文，原样透传；其余系统异常包一层中文前缀
                // 并保留 cause（与 readableBackupError 同一口径，不吞异常）
                val failure: Result<String> = Result.failure(
                    if (e is InvalidBackupException) e
                    else IllegalStateException("备份导出失败：${e.message ?: e.javaClass.simpleName}", e)
                )
                _uiState.update {
                    it.copy(
                        isExporting = false,
                        isBackingUp = false,
                        pendingRestore = null,
                        exportResult = failure,
                        backupResult = failure
                    )
                }
            }
        }
    }

    /**
     * 只读解析所选备份：**原子地**把 Uri + 摘要写入 [PendingRestore]，绝不写库。
     *
     * B2/B4：Uri 与摘要由本方法一次 update 同时落地，UI 侧不再先改 Uri 再调 VM。
     * 这样旋转屏幕重建后两者仍同在 ViewModel 里；守卫拒绝或解析失败也不会留下错配。
     */
    fun readBackup(uri: Uri) {
        if (_uiState.value.isBusy) {
            // 守卫被拒也算「取消」：清掉可能残留的旧确认框，避免 Uri/摘要错配
            // L1：那份旧确认框的 Uri 读授权一并释放
            _uiState.value.pendingRestore?.uri?.let { releaseBackupUri(it) }
            _uiState.update { it.copy(pendingRestore = null) }
            return
        }
        // L1：重新选备份会覆盖旧确认框，旧 Uri 的持久读授权先配对释放
        _uiState.value.pendingRestore?.uri?.let { releaseBackupUri(it) }
        _uiState.update { it.copy(isBackingUp = true, pendingRestore = null, backupResult = null) }
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val file = readBackupText(uri)
                val summary = BackupCodec.summary(file.text)
                AppLogger.i(
                    "已读取备份摘要：格式版本 ${summary.formatVersion}，bytes=${file.byteCount}，等待用户二次确认",
                    "SettingsVM"
                )
                _uiState.update {
                    it.copy(isBackingUp = false, pendingRestore = PendingRestore(uri, summary))
                }
            } catch (e: CancellationException) {
                // L1：摘要读取已结束（异常路径），不再需要这份 Uri 的读权限
                releaseBackupUri(uri)
                _uiState.update { it.copy(isBackingUp = false, pendingRestore = null) }
                throw e
            } catch (e: OutOfMemoryError) {
                releaseBackupUri(uri)
                AppLogger.e("读取备份失败（内存不足）: ${e.message}", e, "SettingsVM")
                val failure: Result<String> = Result.failure(outOfMemoryFailure("读取备份", e))
                _uiState.update {
                    it.copy(
                        isBackingUp = false,
                        pendingRestore = null,
                        exportResult = failure,
                        backupResult = failure
                    )
                }
            } catch (e: Exception) {
                // L1：读摘要失败，不会进入二次确认，配对释放持久读授权
                releaseBackupUri(uri)
                AppLogger.w("读取备份失败: ${e.message}", "SettingsVM")
                val failure: Result<String> = Result.failure(readableBackupError("读取备份失败", e))
                _uiState.update {
                    it.copy(
                        isBackingUp = false,
                        pendingRestore = null,
                        exportResult = failure,
                        backupResult = failure
                    )
                }
            }
        }
    }

    /**
     * 用户二次确认后执行恢复。**不接 Uri 参数**，从 [PendingRestore] 取，旋转重建后仍可用。
     *
     * 流程（顺序被 QA B1/B3 钉死，勿调整）：
     * 1. 无 pendingRestore → 给明确中文提示，绝不静默；
     * 2. 再次读流 + decode（不信任缓存摘要）；
     * 3. 用 [BackupCodec.hasSameIdentity] 重算摘要与确认时缓存的摘要比对
     *    （exportedAt + formatVersion + 7 张表条数），不一致 → 中止、中文提示、清空、零写库；
     * 4. **清旧库派生行情缓存必须在 [BackupManager.restore] 之前**（见下方 B1 说明）；
     * 5. 事务内整表替换；事务成功后才复位其余进程内内存态；
     * 6. 任何失败都写 Result.failure、清空 pendingRestore、记录原始堆栈，绝不静默吞掉。
     */
    fun restoreBackup() {
        val pending = _uiState.value.pendingRestore
        if (pending == null) {
            val failure: Result<String> = Result.failure(
                InvalidBackupException("待恢复的备份已失效，请重新选择备份文件")
            )
            _uiState.update { it.copy(exportResult = failure, backupResult = failure) }
            return
        }
        if (_uiState.value.isBusy) return
        _uiState.update { it.copy(isBackingUp = true, exportResult = null, backupResult = null) }
        viewModelScope.launch(Dispatchers.IO) {
            // F-01：恢复期间打开数据维护闸门——在途同步/预取/落价/快照写入全部让行，
            // 避免维护事务与在途同步交错。先取消再等在途手动轮次退出，最后在 finally 里无条件关闸。
            DataMaintenanceGate.begin()
            try {
                AssetSyncManager.cancelActiveManualSync("恢复备份")
                AssetSyncManager.awaitManualSyncIdle()
                try {
                val startedAt = System.nanoTime()
                val heapBefore = heapSnapshot()
                val file = readBackupText(pending.uri)
                val payload = BackupCodec.decode(file.text)
                // B3：确认期间文件被替换/改写，重算摘要与缓存摘要必须完全一致，否则绝不写库
                if (!BackupCodec.hasSameIdentity(payload, pending.summary)) {
                    throw InvalidBackupException("备份文件在确认期间发生变化，请重新选择")
                }
                // B1：清的是**旧库**的派生缓存。Gate 必须早于 restore：
                // DefaultPriceCacheMaintenance.clearDerivedCaches() 会一路调到 FundNavCacheDao.clear()
                // 删掉 fund_nav_cache 整张表，而 BackupManager 刚在事务里 upsertAll 写回这张表。
                // 放在 restore 之后会让「成功恢复」实际只落地 6 张表，每只场外基金下次刷新重下
                // 完整历史净值（低端机有内存爆/被杀风险）。挪到之前，新库第 7 张表由备份完整保留。
                // 若 restore 失败回滚，旧派生缓存已被清但属可重建数据，账目由事务保证不变。
                safelyReset("旧库派生行情缓存") { priceCacheMaintenance.clearDerivedCaches() }
                backupManager.restore(payload)
                // 事务已提交、仍在维护闸内：按空闲页比例决定是否 VACUUM（事务外执行）
                runMaintenanceVacuum("恢复备份后")
                // 事务成功后才复位其余内存态：库回滚时旧缓存仍与旧库一致
                resetInMemoryStateAfterRestore(payload.prefs, payload.formatVersion)
                val message = "已恢复 ${payload.assets.size} 项资产、" +
                    "${payload.snapshots.size} 条历史快照、${payload.transactions.size} 笔交易、" +
                    "${payload.dividends.size} 笔分红"
                val elapsedMs = (System.nanoTime() - startedAt) / 1_000_000
                AppLogger.i(
                    "从备份恢复完成：bytes=${file.byteCount}, rows=" +
                        "assets=${payload.assets.size}, snapshots=${payload.snapshots.size}, " +
                        "details=${payload.snapshotDetails.size}, dividends=${payload.dividends.size}, " +
                        "transactions=${payload.transactions.size}, stockBasics=${payload.stockBasics.size}, " +
                        "fundNavCaches=${payload.fundNavCaches.size}, splitDates=${payload.prefs.splitDates.size}, " +
                        "耗时 ${elapsedMs}ms, " +
                        "heapBefore=$heapBefore, heapAfter=${heapSnapshot()}",
                    "SettingsVM"
                )
                // L1：恢复全程（含二次读流）已结束，配对释放持久读授权
                releaseBackupUri(pending.uri)
                _uiState.update {
                    it.copy(
                        isBackingUp = false,
                        pendingRestore = null,
                        exportResult = Result.success(message),
                        backupResult = Result.success(message)
                    )
                }
            } catch (e: CancellationException) {
                // L1：恢复被取消，不再读这份 Uri，配对释放
                releaseBackupUri(pending.uri)
                // L4：取消可能发生在 clearDerivedCaches() 之后——旧的 fund_nav_cache 已被事务外
                // 删除且不会回滚（它是可重建派生缓存，账目 6 表仍由事务保证不变）。明确告知用户，
                // 避免「缓存清空却毫无提示」。页面若已关闭，LaunchedEffect 不消费该 Result，无副作用。
                val cancelled: Result<String> = Result.failure(
                    IllegalStateException("恢复已取消；旧行情缓存可能已清理，下次刷新会自动重新下载")
                )
                _uiState.update {
                    it.copy(
                        isBackingUp = false,
                        pendingRestore = null,
                        exportResult = cancelled,
                        backupResult = cancelled
                    )
                }
                throw e
            } catch (e: OutOfMemoryError) {
                releaseBackupUri(pending.uri)
                AppLogger.e("从备份恢复失败（内存不足）: ${e.message}", e, "SettingsVM")
                val failure: Result<String> = Result.failure(outOfMemoryFailure("恢复失败", e))
                _uiState.update {
                    it.copy(
                        isBackingUp = false,
                        pendingRestore = null,
                        exportResult = failure,
                        backupResult = failure
                    )
                }
                } catch (e: Exception) {
                // L1：恢复失败，配对释放持久读授权
                releaseBackupUri(pending.uri)
                AppLogger.e("从备份恢复失败: ${e.message}", e, "SettingsVM")
                val failure: Result<String> = Result.failure(readableBackupError("恢复失败", e))
                _uiState.update {
                    it.copy(
                        isBackingUp = false,
                        pendingRestore = null,
                        exportResult = failure,
                        backupResult = failure
                    )
                }
                }
            } finally {
                DataMaintenanceGate.end()
            }
        }
    }

    /**
     * Snackbar 消费动作结果时**一次 update 同时清两个字段**。
     *
     * 备份动作会把同一结果写进 exportResult 与 backupResult（前者复用既有导出提示通道、
     * 后者是备份动作自己的状态）。若分两次 clear，中间态仍有一个字段非 null，
     * 界面上 `exportResult ?: backupResult` 会短暂保持「同一个结果」而依赖
     * Result.equals 才不重复弹提示；一次清干净，不留这种隐式耦合。
     */
    fun clearActionResult() {
        _uiState.update { it.copy(exportResult = null, backupResult = null) }
    }

    /** 确认框确认 / 取消后清掉待恢复摘要，避免切页回来又弹一次 */
    fun clearPendingRestore() {
        // L1：取消 / 关闭确认框后不再需要读这份 Uri，配对释放持久读授权（与 take 侧对称）
        _uiState.value.pendingRestore?.uri?.let { releaseBackupUri(it) }
        _uiState.update { it.copy(pendingRestore = null) }
    }

    /**
     * L1：配对释放 SAF 持久读授权。
     *
     * take 在 SettingsScreen 的 OpenDocument 回调里；这里只在 ViewModel 确认「这条 Uri 的
     * 读取流程已结束」后调用——二次确认恢复还要再读一次流，提前释放会破坏 B2 旋屏恢复。
     * 对没有成功 take 的 Uri（部分 provider 不支持持久授权），release 会抛 SecurityException，
     * 与 take 侧对称地用 runCatching 兜住，绝不因释放失败阻断备份主流程。
     */
    private fun releaseBackupUri(uri: Uri) {
        runCatching {
            appContext.contentResolver.releasePersistableUriPermission(
                uri, Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
        }
    }

    /**
     * 读整个备份文件为 UTF-8 文本；去掉可能存在的 BOM。
     *
     * 流式读字符（InputStreamReader → StringBuilder），不再先落一份 ByteArray 再转 String；
     * 边读边计 UTF-8 字节，超过按可用堆动态下调的上限立刻中止。
     */
    private fun readBackupText(uri: Uri): BackupText {
        val limit = effectiveBackupLimitBytes(availableHeapBytes())
        val input = appContext.contentResolver.openInputStream(uri)
            ?: throw InvalidBackupException("无法打开所选文件，请确认文件仍存在且可被读取")

        val declared = runCatching {
            appContext.contentResolver.openFileDescriptor(uri, "r")?.use { it.statSize }
        }.getOrNull() ?: -1L
        return readBackupTextFromStream(input, declared, limit)
    }

    private fun outOfMemoryFailure(prefix: String, e: OutOfMemoryError): Throwable =
        IllegalStateException("$prefix：内存不足，请关闭其它应用或清理历史数据后重试", e)

    /**
     * 清库 / 恢复后的数据库维护：调用方保证事务已结束且在维护闸内。
     * VACUUM 失败不应把「账目已成功恢复/清空」报成失败，只记日志。
     */
    private suspend fun runMaintenanceVacuum(label: String) {
        try {
            afterMaintenanceVacuum()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.w("$label 维护（VACUUM/optimize）失败: ${e.message}", "SettingsVM")
        }
    }

    /**
     * 自定义备份异常的 message 已经是给用户看的中文，原样透传；其余系统异常包一层
     * 中文前缀但同时保留 cause（不吞异常，AppLogger 也记了完整堆栈）。
     */
    private fun readableBackupError(prefix: String, e: Exception): Throwable =
        when (e) {
            is InvalidBackupException, is UnsupportedBackupVersionException -> e
            else -> IllegalStateException("$prefix：${e.message ?: e.javaClass.simpleName}", e)
        }

    /**
     * 导出用载荷：Room 7 表（[BackupManager.buildPayload]，只读事务）+ 折算日簿记。
     *
     * 折算日 / 拆分标记存 SharedPreferences，BackupManager 刻意不持有 Context 读不到；
     * 由这里经 [DividendRepository] 收集后并入 [PrefsSection]。Room 快照与 prefs 不在同一
     * 事务里，但折算日只前进不回退、且与账目无引用关系，导出期间多出一只基金的折算日
     * 不构成撕裂。
     *
     * 读取失败不阻断导出：按空节写出（恢复侧会提示折算口径待重建），账目照常备份。
     */
    private suspend fun collectBackupPayload(): BackupPayload {
        val payload = backupManager.buildPayload()
        val prefs = try {
            PrefsSection(
                splitDates = dividendRepository.readAllSplitDates(),
                splitFlags = dividendRepository.readAllSplitFlags()
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.w("导出备份时读取折算日失败，按空节写出: ${e.message}", "SettingsVM")
            PrefsSection()
        }
        return if (prefs.isEmpty) payload else payload.copy(prefs = prefs)
    }

    /**
     * 恢复成功后复位进程内内存态（QA R06 / B6）。**派生行情缓存不在这里**——见 [restoreBackup]
     * 的 B1 说明，它必须在事务之前清，否则会把刚写回的第 7 张表删光。
     *
     * 账目整表换掉了，旧的分红缓存 / 汇率 / 同步失败标记都指向旧数据，
     * 不清会显示错值或残留旧标签。逐项尽力而为：某项缓存单例抛错不该把「账目已恢复」
     * 报成失败，但取消必须原样向外抛，不能吞掉。
     *
     * 刻意不走「偏好整块回写」（A3 铁律）：这里只调
     * [DashboardPreferencesManager.invalidateAnnualDividendIncome] 让年度分红缓存失效，
     * 显示偏好与月度生活费等字段原样保留 —— 备份本就不含偏好，恢复也不该动它。
     *
     * @param prefs 备份里的折算日 / 拆分标记节（v1/v2 旧备份为空节）
     * @param formatVersion 备份格式版本，只用于旧备份的告警文案
     */
    private suspend fun resetInMemoryStateAfterRestore(prefs: PrefsSection, formatVersion: Int) {
        safelyReset("年度分红缓存") { dashboardPreferencesManager.invalidateAnnualDividendIncome() }
        safelyReset("分红内存缓存") { dividendRepository.clearCache() }
        safelyReset("分红抓取状态") { dividendRepository.clearFetchState() }
        // 顺序钉死：折算日回填必须在 clearFetchState **之后**——clear 清的是整个
        // dividend_fetch_state prefs，反过来刚回填的折算日就会被抹掉，恢复后静默退回
        // 前后相加的旧口径（这正是折算日纳入备份前修复的那个缺陷）。
        safelyReset("折算日回填") { restoreSplitDatesFromBackup(prefs, formatVersion) }
        safelyReset("汇率") { ExchangeRateManager.resetToDefaultRates() }
        safelyReset("同步失败集合") { AssetSyncFailureStore.getInstance(appContext).clear() }
        // 行情 as-of 日期（quote_as_of_prefs）不在 7 表备份里，恢复后旧「symbol → 今天」
        // 会让 hasPriceAfterMarketClose 把备份里的旧价当成今日收盘价落点。与 deleteAllData 同口径清掉。
        safelyReset("行情 as-of 日期") { QuoteAsOfStore.getInstance(appContext).clearAll() }
        // 恢复前那一轮的价格血缘 / lastSyncTime / lastFullSyncResult 都指向旧数据集，
        // 留着会跳过当天首个落点或错误触发 2 小时节流；清派生状态、保留用户的自动同步开关。
        safelyReset("价格同步派生状态") { priceSyncPreferencesManager.clearDerivedSyncState() }
        // A4：旧备份可能带着历史脏形态，而当前安装的修复守卫早已置位。清掉后下一轮
        // 启动会按既定顺序重跑全部一次性修复；这里只开门、不在此处直接修，幂等无副作用。
        safelyReset("一次性修复守卫") { assetRepository.resetRepairGuards() }
        // 保底点身份跟着快照走：备份里的快照行换进来后，旧日期的集合再留着就会把
        // 新库里的真收盘点误判成保底点（M2 清理路径 ③）。
        safelyReset("保底点标记") { SnapshotFloorPointStore.getInstance(appContext).clearAll() }
        // 升级残留（12-19 已删的手改保护）在恢复备份后同样清一次。
        SnapshotFloorPointStore.purgeLegacyManualAdjustmentPrefs(appContext)
    }

    private suspend fun safelyReset(label: String, block: suspend () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.w("恢复后复位 $label 失败: ${e.message}", "SettingsVM")
        }
    }

    /**
     * 把备份里的折算日 / 拆分标记写回抓取簿记。调用点保证已在 [DividendRepository.clearFetchState] 之后、
     * 且仍在维护闸内（此时 [com.example.stockdiary.data.repository.DividendFetchStateStore.markSplitDate]
     * 会早退，所以 store 侧走直写）。
     *
     * 清洗口径：日期非法的条目丢弃并计数（[BackupRestoreSanitizer.cleanSplitDates]），不整包拒绝。
     * 没有可回填的折算日（v1/v2 旧包或空节）时 WARN 一条，说明恢复后的分红口径在下次抓取前是旧的。
     */
    private fun restoreSplitDatesFromBackup(prefs: PrefsSection, formatVersion: Int) {
        val cleaned = BackupRestoreSanitizer.cleanSplitDates(prefs.splitDates)
        if (cleaned.droppedInvalidSplitDates > 0) {
            AppLogger.w(
                "恢复备份时丢弃非法折算日 ${cleaned.droppedInvalidSplitDates} 条（symbol 日期格式不对），" +
                    "对应基金按未折算处理，下次抓取时重建",
                "SettingsVM"
            )
        }
        if (cleaned.splitDates.isEmpty() && prefs.splitFlags.isEmpty()) {
            warnNoSplitDates(formatVersion)
            return
        }
        dividendRepository.restoreSplitDates(cleaned.splitDates, prefs.splitFlags)
        if (cleaned.splitDates.isEmpty()) {
            // 只带标记不带日期的旧包：标记照常回填，但口径仍按旧口径直到下次抓取
            warnNoSplitDates(formatVersion)
        } else {
            AppLogger.i(
                "已回填折算日 ${cleaned.splitDates.size} 条、拆分标记 ${prefs.splitFlags.size} 条",
                "SettingsVM"
            )
        }
    }

    private fun warnNoSplitDates(formatVersion: Int) {
        AppLogger.w(
            "备份不含折算日（formatVersion=$formatVersion）：折算口径待下次抓取重建，" +
                "期间年度预计/收息进度可能按前后相加旧口径",
            "SettingsVM"
        )
    }

    fun deleteAllData() {
        // F-02：任一数据写操作（导出/备份/恢复）在途时不进清空流程，避免两套流程同时改库与偏好
        if (_uiState.value.isBusy) return
        // 标记在 launch 之前同步置位：连点两下时第二个调用必须立刻被挡住（UI 对话框也靠它禁用按钮）
        _uiState.update { state -> state.copy(isDeleting = true, deleteResult = null, deletePartialNotice = null) }
        viewModelScope.launch(Dispatchers.IO) {
            // F-01：清空期间打开数据维护闸门，在途同步/预取/落价/快照写入全部让行
            DataMaintenanceGate.begin()
            try {
                AssetSyncManager.cancelActiveManualSync("清空所有数据")
                AssetSyncManager.awaitManualSyncIdle()
                try {
                assetRepository.deleteAllData()
                // 删除事务已提交、仍在维护闸内：按空闲页比例决定是否 VACUUM（事务外执行）
                runMaintenanceVacuum("清空数据后")
                clearAllPreferences()
                // F-03：主题偏好刚被清掉，把进程内 ThemeManager 也复位成默认跟随系统；
                // 否则当前会话仍沿用清空前的模式（且 SharedPreferences 监听拿不到「文件被删」事件）。
                runCatching { ThemeManager.setThemeMode(appContext, ThemeMode.SYSTEM) }
                // AppLogger 的 VERBOSE 开关是进程级内存值：偏好被清空后磁盘默认=开，
                // 内存若不跟着复位，当前进程仍停用 app.verbose.log，与默认状态不一致。
                AppLogger.setVerboseFileEnabled(true)
                // 数据清了，后台任务和内存缓存不能留着：否则用户以为关干净了，
                // 后台还在按旧偏好跑同步。最后从磁盘回读真实状态。
                PriceSyncScheduler.cancelDailySync(appContext)
                // 每日快照任务同样要取消：原先只取消了价格同步，漏了快照。
                // 于是清库后 SnapshotWorker 仍在每天 15:10 运行，对已清空的组合继续建快照
                // （createSnapshot 不判空），历史净值曲线会多出一串净资产为 0 的点。
                SnapshotScheduler.cancelDailySnapshot(appContext)
                // 分红补齐（每 4 小时）与分红对账（每周 22:30 + 补跑）同样要取消：
                // 不取消会继续常驻唤醒；空库虽有 Worker 守卫，但设备没必要被白叫醒。
                DividendPrefetchScheduler.cancel(appContext)
                DividendAuditScheduler.cancel(appContext)
                // 本地文件同样要清：导出的 CSV、诊断报告都在 cacheDir/exports，运行日志在
                // externalFilesDir。不清的话「清除所有数据」之后，账目快照还躺在手机里。
                runCatching { dataExporter.clearExportedFiles() }
                // 日志清空返回 false 表示**没能确认**删干净（清理任务超时、仍在后台排队）。
                // 这不该让整条流程失败（数据已经清完，日志残留只是卫生问题），但也不能
                // 报纯成功——否则用户以为日志也没了。记成一条「部分完成」提示。
                val logsCleared = runCatching { LogDiagnostics.clear(appContext) }.getOrDefault(false)
                // 派生缓存也要清：Room/SharedPreferences 清掉不代表内存与磁盘缓存清掉。
                // 否则用户清库后重新添加同一代码，旧行情、旧分红、旧基金净值会原样回来。
                // 统一走数据层门面：设置页不再直接认识各个数据源单例。
                priceCacheMaintenance.clearDerivedCaches()
                runCatching { dividendRepository.clearCache() }
                // R-01：清空后复位进程内状态（与 resetInMemoryStateAfterRestore 对齐）：
                // - 同步失败集合的内存 StateFlow 仍带旧资产 id，下次出现新失败会被整集合写回磁盘；
                // - 妙想用户 Key 的进程内镜像仍在生效：磁盘 Key 已随偏好清掉、界面已刷成未配置，
                //   但 effectiveApiKey() 仍返回旧用户 Key，直到进程重启。
                runCatching { AssetSyncFailureStore.getInstance(appContext).clear() }
                runCatching { skillCredentialsManager.resetApiKeyToRuntime() }
                // 汇率单例还持有内存里的旧汇率与刷新时间（磁盘偏好已清），
                // 不同步复位的话设置页会一直显示清除前的值，直到重启进程
                ExchangeRateManager.resetToDefaultRates()
                // 磁盘已清，Manager 的唯一偏好流复位成默认值：
                // 否则各页面仍按旧值渲染，再拨任何一个开关就会把「已清除的旧偏好」写回磁盘。
                dashboardPreferencesManager.resetToDefaults()
                refreshPriceSyncState()
                _uiState.update { state ->
                    state.copy(
                        isDeleting = false,
                        deleteResult = Result.success(Unit),
                        deletePartialNotice = if (logsCleared) null else DELETE_LOG_PENDING_NOTICE
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: OutOfMemoryError) {
                AppLogger.e("删除数据失败（内存不足）: ${e.message}", e, "SettingsVM")
                _uiState.update {
                    state -> state.copy(
                        isDeleting = false,
                        deleteResult = Result.failure(outOfMemoryFailure("删除数据", e))
                    )
                }
            } catch (e: Exception) {
                AppLogger.e("删除数据失败: ${e.message}", e, "SettingsVM")
                _uiState.update { state -> state.copy(isDeleting = false, deleteResult = Result.failure(e)) }
            }
            } finally {
                DataMaintenanceGate.end()
            }
        }
    }

    /**
     * 清掉所有 SharedPreferences。
     *
     * `deleteAllData` 原先只清数据库：显示偏好、畅想 api 配置、
     * 「名称→代码」记忆、崩溃记录、通知去重记录全都留在磁盘上。用户以为"清干净了"，
     * 重新录入时旧记忆/旧设置还在，而且散落七处，出问题时根本想不到是残留造成的。
     *
     * 直接扫 shared_prefs 目录而不是逐个列名字：将来新增任何 Preferences 都会被自动覆盖。
     */
    private fun clearAllPreferences() {
        // commit() 而非 apply()：清除后用户大概率立刻重启 App，异步落盘可能来不及写。
        val dir = File(appContext.applicationInfo?.dataDir ?: appContext.filesDir.parent, "shared_prefs")
        val files = try {
            dir.listFiles()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        } ?: return
        var cleared = 0
        for (file in files) {
            if (!file.name.endsWith(".xml")) continue
            val name = file.name.removeSuffix(".xml")
            // 别动 WorkManager 自己的偏好：里面存着「被强制停止后需要重排」的标记，
            // 清掉它会漏掉一次后台任务重排。那不是用户数据，不该跟着一起清。
            if (name.startsWith("androidx.work")) continue
            try {
                appContext.getSharedPreferences(name, Context.MODE_PRIVATE)
                    .edit().clear().commit()
                cleared++
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLogger.w("清除偏好失败: $name - ${e.message}", "SettingsVM")
            }
        }
        AppLogger.i("已清除 $cleared 项偏好设置", "SettingsVM")
    }

    fun checkDataSourceHealth() {
        // 连点入口行 / 弹窗里重复点「刷新」时不要再起一轮：每次体检要并发跑 4~5 个 HTTP 探测，
        // 重叠执行既浪费流量，也让最终落到界面上的结果来自哪一轮变得不确定
        if (_uiState.value.isCheckingHealth) return
        // 守卫必须在 launch 之前同步置位：写在 IO 协程里的话，快速连点两下时
        // 第二个调用仍会看到 false，于是并发跑两轮体检、结果互相覆盖。
        _uiState.update { state -> state.copy(isCheckingHealth = true) }
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val health = dataSourceHealthChecker.checkAllHealth()
                // 结果摘要回流到列表行的 subtitle：不点开弹窗也能看到各域几个源可用
                _uiState.update { state ->
                    state.copy(
                        isCheckingHealth = false,
                        dataSourceHealth = health,
                        dataSourceHealthSummary = summarizeHealth(health)
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLogger.e("检查数据源健康失败: ${e.message}", e, "SettingsVM")
                // 摘要与结果一起清掉：否则 Snackbar 说「失败」，同一行却还挂着上次的
                // 「全部正常」，两个信息互相打架；且旧摘要没有时间戳、看不出有多旧
                _uiState.update { state -> state.copy(
                    isCheckingHealth = false,
                    dataSourceHealth = null,
                    dataSourceHealthSummary = "上次体检失败，点击重试",
                    errorMessage = "检查数据源状态失败"
                ) }
            }
        }
    }

    /**
     * 体检摘要按资产域分组，例如「股票 3/3 · 基金 1/1 · 加密 0/1（部分源降级）」。
     *
     * 不混算成「x/y 个源可用」：币安不可用只影响加密货币，不该把股票一并报成降级。
     */
    private fun summarizeHealth(health: List<DataSourceHealth>): String = when {
        health.isEmpty() -> "未获取到数据源状态"
        health.all { it.isAvailable } -> "全部正常（${health.size} 个源）"
        else -> health.groupBy { it.category }
            .entries
            .joinToString(" · ") { (category, sources) ->
                "$category ${sources.count { it.isAvailable }}/${sources.size}"
            } + "（部分源降级）"
    }

    fun clearDeleteResult() {
        _uiState.update { state -> state.copy(deleteResult = null) }
    }

    fun clearDeletePartialNotice() {
        _uiState.update { state -> state.copy(deletePartialNotice = null) }
    }

    fun clearErrorMessage() {
        _uiState.update { state -> state.copy(errorMessage = null) }
    }

    /**
     * 保存「自定义仪表盘」偏好。
     *
     * ## 铁律：必须走原子「读-改-写」，禁止整块回写
     *
     * 原先直接 `savePreferences(preferences)` 把 sheet 累积的完整副本整块落盘。
     * 该副本的初值取自本 VM **构造期**加载的偏好快照——用户在设置页
     * 停留期间，日历页可能改了月度生活费、仪表盘/持仓刷新可能更新年度分红缓存，
     * 整块回写会把这些字段冲回旧值（MEMORY.md 记录过同类事故：持仓页用陈旧副本
     * 整体回写踩掉日历的月度生活费）。因此改走 Manager 的
     * [DashboardPreferencesManager.updatePreferences]：先拉磁盘最新值，只把
     * DashboardConfigSheet 负责的显示/排序字段合并上去，其余字段
     * （月度生活费 / 年度分红缓存 / 分组展开态）以 fresh 为准原样保留。
     */
    fun saveDashboardPreferences(preferences: DashboardPreferences) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                dashboardPreferencesManager.updatePreferences { fresh ->
                    fresh.copy(
                        showTotalAssets = preferences.showTotalAssets,
                        showNetAssets = preferences.showNetAssets,
                        showProfit = preferences.showProfit,
                        showDistribution = preferences.showDistribution,
                        showAssetGrowth = preferences.showAssetGrowth,
                        showDividendProgress = preferences.showDividendProgress,
                        showNextPayout = preferences.showNextPayout,
                        showMonthlyCashFlow = preferences.showMonthlyCashFlow,
                        showHistoryMonthlyGrowth = preferences.showHistoryMonthlyGrowth,
                        showBankDeposits = preferences.showBankDeposits,
                        showStocks = preferences.showStocks,
                        showFunds = preferences.showFunds,
                        showCrypto = preferences.showCrypto,
                        showLiabilities = preferences.showLiabilities,
                        hideLowValueCrypto = preferences.hideLowValueCrypto,
                        lowValueThresholdCny = preferences.lowValueThresholdCny,
                        hideUnknownPriceCrypto = preferences.hideUnknownPriceCrypto,
                        sortOrder = preferences.sortOrder,
                        defaultPeriod = preferences.defaultPeriod
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLogger.e("保存仪表盘偏好失败: ${e.message}", e, "SettingsVM")
                // 开关按状态渲染，失败后会弹回旧值；必须告诉用户为什么没生效
                _uiState.update {
                    it.copy(errorMessage = "保存仪表盘设置失败：${e.message ?: "未知错误"}")
                }
            }
        }
    }

    fun setAutoPriceSyncEnabled(enabled: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                priceSyncPreferencesManager.setAutoSyncEnabled(enabled)
                if (!enabled) {
                    priceSyncPreferencesManager.setConsecutiveFailureCount(0)
                }
                _uiState.update { it.copy(autoPriceSyncEnabled = enabled) }
                // 调度收敛到 VM：UI 只管拨开关，避免以后新增入口忘了重排/取消后台任务
                if (enabled) {
                    PriceSyncScheduler.scheduleDailySync(appContext)
                    // 关闭时连分红补齐一起取消了；重新打开必须把它排回来，否则本次会话内
                    // 4 小时分红补齐要等到下次冷启动（StartupOrchestrator）才恢复。
                    DividendPrefetchScheduler.schedule(appContext)
                } else {
                    PriceSyncScheduler.cancelDailySync(appContext)
                    // 分红补齐（每 4 小时）同样受「自动刷新价格与分红」总开关控制：
                    // 不取消的话，关闭后仍会每 4 小时唤醒一次（Worker 空转即退）。
                    DividendPrefetchScheduler.cancel(appContext)
                    AppLogger.i(
                        "自动同步已关闭：已取消价格同步与分红补齐周期任务；每日 21:40 快照与每周分红对账" +
                            "不受此开关控制，仍按各自周期调度（对账 Worker 内部按开关跳过联网）",
                        "SettingsVM"
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLogger.e("保存自动价格同步设置失败: ${e.message}", e, "SettingsVM")
                // 落盘或调度失败：开关是按状态渲染的，会弹回原值；必须告诉用户为什么没生效，
                // 否则只是一次「点了没反应」
                _uiState.update {
                    it.copy(errorMessage = "保存自动刷新设置失败：${e.message ?: "未知错误"}")
                }
            }
        }
    }

    /** 盘中是否也自动刷股票/场内基金。关=仅盘后刷(默认)。改完由调用方重排后台周期 */
    fun setStockIntradaySyncEnabled(enabled: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                priceSyncPreferencesManager.setStockIntradaySyncEnabled(enabled)
                _uiState.update { it.copy(stockIntradaySyncEnabled = enabled) }
                // 仅在总开关开启时重排周期；总开关关着只存偏好，等开启再生效
                if (_uiState.value.autoPriceSyncEnabled) {
                    PriceSyncScheduler.scheduleDailySync(appContext)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLogger.e("保存盘中同步股票设置失败: ${e.message}", e, "SettingsVM")
                _uiState.update {
                    it.copy(errorMessage = "保存盘中同步设置失败：${e.message ?: "未知错误"}")
                }
            }
        }
    }

    /** 盘中是否也自动刷虚拟货币（与股票同口径：非交易时段始终随自动同步刷新）。改完由调用方重排后台周期 */
    fun setCryptoAutoSyncEnabled(enabled: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                priceSyncPreferencesManager.setCryptoAutoSyncEnabled(enabled)
                _uiState.update { it.copy(cryptoAutoSyncEnabled = enabled) }
                if (_uiState.value.autoPriceSyncEnabled) {
                    PriceSyncScheduler.scheduleDailySync(appContext)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLogger.e("保存盘中同步虚拟货币设置失败: ${e.message}", e, "SettingsVM")
                _uiState.update {
                    it.copy(errorMessage = "保存盘中同步虚拟货币设置失败：${e.message ?: "未知错误"}")
                }
            }
        }
    }

    /**
     * 从磁盘重读价格同步的快照状态。
     *
     * StateFlow 初值只在 ViewModel 创建时读一次：别处（后台任务、系统设置、
     * 清除数据）改过磁盘后，内存里的值就过期了。进入设置页或清除数据后调用，
     * 保证界面显示的是真实值。
     *
     * 四个字段已在同一 SettingsUiState 里，整组刷新合并为**一次** update：原先多条流各写一次，
     * UI 要连收多个状态、整页重组多遍（设置页的 remember 块同时 key 着其中四个值）。
     */
    fun refreshPriceSyncState() {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                readSettingsSnapshot()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLogger.e("重读设置快照失败: ${e.message}", e, "SettingsVM")
            }
        }
    }

    /**
     * 进入页面时一次性重读「磁盘镜像」：价格同步 + 汇率。
     *
     * 偏好本身不再需要重读：全应用唯一偏好流在任一页面写入时就同步更新了，
     * 本页订阅的 [dashboardPreferences] 自然已是最新值。
     */
    fun refreshOnEnter() {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                readSettingsSnapshot()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLogger.e("进入设置页重读状态失败: ${e.message}", e, "SettingsVM")
            }
        }
    }

    /** 同一次 IO 内读齐所有磁盘镜像，一次 update 写回（含汇率快照） */
    private suspend fun readSettingsSnapshot() {
        val rate = ExchangeRateManager.getRate("USD")
        val rateAt = ExchangeRateManager.getLastRefreshTimeMillis()
        _uiState.update { state ->
            state.copy(
                autoPriceSyncEnabled = priceSyncPreferencesManager.isAutoSyncEnabled(),
                lastPriceSyncTime = priceSyncPreferencesManager.getLastSyncTimeMillis(),
                stockIntradaySyncEnabled = priceSyncPreferencesManager.isStockIntradaySyncEnabled(),
                cryptoAutoSyncEnabled = priceSyncPreferencesManager.isCryptoAutoSyncEnabled(),
                usdRate = rate,
                usdRateUpdatedAt = rateAt
            )
        }
        refreshDataSourceKeys()
    }

    /** 重新读取两类 Key 的配置状态；只把掩码放进 UI 状态，完整 Key 永不落 UiState。 */
    private fun refreshDataSourceKeys() {
        val fuyaoKey = fuyaoCredentialsManager.loadApiKey()
        val skillKey = skillCredentialsManager.loadApiKey()
        _uiState.update { state ->
            state.copy(
                fuyaoKeyConfigured = fuyaoKey != null,
                fuyaoKeyMasked = maskApiKey(fuyaoKey.orEmpty()),
                skillKeyUsingOverride = skillKey != null,
                skillKeyMasked = maskApiKey(skillKey.orEmpty()),
                skillKeyBuiltInConfigured = skillCredentialsManager.hasBuiltInApiKey()
            )
        }
    }

    /** 保存扶摇 Key；返回 false 时 UI 留在弹窗并提示。 */
    fun saveFuyaoKey(apiKey: String): Boolean {
        val ok = fuyaoCredentialsManager.saveApiKey(apiKey)
        if (!ok) {
            _uiState.update { it.copy(errorMessage = "保存扶摇 API Key 失败") }
            return false
        }
        refreshDataSourceKeys()
        return true
    }

    /** 清除扶摇 Key（该源随即完全跳过）。 */
    fun clearFuyaoKey(): Boolean {
        val ok = fuyaoCredentialsManager.clearApiKey()
        if (!ok) {
            _uiState.update { it.copy(errorMessage = "清除扶摇 API Key 失败") }
            return false
        }
        refreshDataSourceKeys()
        return true
    }

    /**
     * 保存妙想覆盖 Key。
     *
     * 空白保存等价于清除 → 立刻回落到 `BuildConfig` 注入值；[SkillCredentialsManager]
     * 会同步 `EastmoneySkillApi` 的进程内镜像与磁盘，下一次候选链/体检马上按
     * 「用户优先、否则内置」取 Key。
     */
    fun saveSkillKey(apiKey: String): Boolean {
        val ok = skillCredentialsManager.saveApiKey(apiKey)
        if (!ok) {
            _uiState.update { it.copy(errorMessage = "保存妙想 API Key 失败") }
            return false
        }
        skillCredentialsManager.syncApiKeyToRuntime()
        refreshDataSourceKeys()
        return true
    }

    /** 清除妙想覆盖 Key → 回落到 BuildConfig 内置 Key。 */
    fun clearSkillKey(): Boolean {
        val ok = skillCredentialsManager.clearApiKey()
        if (!ok) {
            _uiState.update { it.copy(errorMessage = "清除妙想 API Key 失败") }
            return false
        }
        skillCredentialsManager.syncApiKeyToRuntime()
        refreshDataSourceKeys()
        return true
    }

    /**
     * 手动刷新汇率（6 小时 TTL，用户看到旧值时能自己刷）。
     *
     * 汇率是单例里的普通字段，界面原先直接 `ExchangeRateManager.getRate()` 读——
     * 刷新后值变了但没有任何可观察状态，页面不会重组。这里把结果写回 SettingsUiState。
     */
    fun refreshExchangeRate() {
        if (_uiState.value.isRefreshingRate) return
        _uiState.update { it.copy(isRefreshingRate = true) }
        viewModelScope.launch(Dispatchers.IO) {
            try {
                // refresh() 失败时**返回 false 而不是抛异常**：不能只看异常，
                // 否则网络不通/汇率源异常时用户点了「刷新」完全没有任何反馈
                val ok = ExchangeRateManager.refresh(force = true)

                if (ok) {
                    _uiState.update {
                        it.copy(
                            isRefreshingRate = false,
                            usdRate = ExchangeRateManager.getRate("USD"),
                            usdRateUpdatedAt = ExchangeRateManager.getLastRefreshTimeMillis()
                        )
                    }
                } else {
                    AppLogger.w("刷新汇率返回失败（网络或汇率源异常）", "SettingsVM")
                    _uiState.update {
                        it.copy(
                            isRefreshingRate = false,
                            errorMessage = "汇率刷新失败，仍沿用当前汇率（网络不通或汇率源异常）"
                        )
                    }
                }
            } catch (e: CancellationException) {
                _uiState.update { it.copy(isRefreshingRate = false) }
                throw e
            } catch (e: Exception) {
                AppLogger.e("刷新汇率失败: ${e.message}", e, "SettingsVM")
                _uiState.update {
                    it.copy(
                        isRefreshingRate = false,
                        errorMessage = "汇率刷新失败：${e.message ?: "未知错误"}"
                    )
                }
            }
        }
    }
}

