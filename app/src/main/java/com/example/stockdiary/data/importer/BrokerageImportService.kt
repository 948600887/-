package com.example.stockdiary.data.importer

import com.example.stockdiary.common.DateFormats
import com.example.stockdiary.data.price.StockDataManager
import android.annotation.SuppressLint
import android.content.Context
import android.net.Uri
import androidx.room.withTransaction
import androidx.sqlite.db.SupportSQLiteDatabase
import com.example.stockdiary.database.Asset
import com.example.stockdiary.database.AssetType
import com.example.stockdiary.database.StockDatabase
import com.example.stockdiary.database.Transaction
import com.example.stockdiary.database.TransactionType
import com.example.stockdiary.utils.AppLogger
import com.example.stockdiary.utils.NumberFormatUtils
import com.example.stockdiary.utils.StockCodeManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.time.LocalDate
import java.time.LocalDateTime
import kotlinx.coroutines.CancellationException

/**
 * 券商交割单批量导入服务。
 *
 * 设计要点：
 * - 不复用 AssetRepository.addOrUpdateStockAsset/sellStockAsset：它们内部用 LocalDate.now()
 *   作为交易日期，会丢失交割单真实成交日。本服务直接操作 AssetDao/TransactionDao，
 *   在同一事务内完成「持仓合并/加权成本」+「写入带真实日期的交易记录」，保证原子性与日期准确。
 *   事务内**每行**另用一个 SQLite 原生 savepoint 圈成原子单元，一行失败不会留下
 *   「持仓改了、流水没写」（或反之）的半条数据（见 [commit] 的「事务粒度」）。
 * - 通用列映射：不写死任何券商格式，用正则关键字自动猜测列映射，用户可在预览页下拉调整。
 * - 先预览再提交：解析后展示交易列表 + 异常行/重复行标记，用户确认后才批量入库。
 * - 回放顺序：commit 前按日期升序排序，保证多次买入的加权成本正确累积。
 */
class BrokerageImportService internal constructor(private val context: Context) {

    /** 解析后的 CSV 结构 */
    data class ParsedCsv(
        val headers: List<String>,
        val rows: List<List<String>>
    )

    /** 列映射：每列映射到哪个语义字段，-1 表示不映射 */
    data class ColumnMapping(
        val dateCol: Int = -1,
        val symbolCol: Int = -1,
        val nameCol: Int = -1,
        val typeCol: Int = -1,
        val quantityCol: Int = -1,
        val priceCol: Int = -1,
        val feeCol: Int = -1,
        val accountCol: Int = -1
    )

    /** 解析后的一行交易（含异常与重复标记） */
    data class ParsedTransaction(
        val date: String,
        val symbol: String,
        val name: String,
        val type: String,
        val quantity: Double,
        val price: Double,
        val fee: Double,
        val account: String,
        val rowNumber: Int,
        val errors: List<String>,
        val isDuplicate: Boolean,
        var skip: Boolean = false,
        /**
         * 代码的来源说明。空串 = 用户手填或 CSV 自带；
         * 非空 = 由 [autoFillSymbols] 自动回填，值是给用户看的来源标签（见 companion 的 SYMBOL_SRC_*）。
         * 预览页据此显示「已自动匹配（记忆）」，让用户可以判断这份代码值不值得信。
         */
        val symbolSource: String = ""
    )

    data class ParseResult(
        val csv: ParsedCsv,
        val charset: Charset,
        val mapping: ColumnMapping
    )

    data class RowFailure(val rowNumber: Int, val reason: String)

    data class CommitResult(
        val successCount: Int,
        val skippedDuplicate: Int,
        val skippedByUser: Int,
        val skippedError: Int,
        val failedCount: Int,
        val failures: List<RowFailure>
    )

    companion object {
        /**
         * 单次导入文件的体积上限。
         *
         * 这条路径会把整份文件读进内存，下游还要再解码一次 `String`、逐格建 `List<List<String>>`。
         * 按实测系数（bytes 1.0 + String 1.33 + 逐格 4.75 + 解析结果 2.5 ≈ **9.6×/字节**），
         * 16MB 文件约 154MB 峰值，仍在 384MB 堆的安全余量内；再往上应先提示用户拆分，
         * 而不是先 OOM —— `OutOfMemoryError` 是 `Error` 不是 `Exception`，
         * 调用方的 `catch (e: Exception)` 接不住，会直接崩到全局处理器，
         * 表现就是「选了个大文件就闪退」。
         */
        internal const val MAX_IMPORT_BYTES = 16L * 1024 * 1024

        /**
         * 截图导入时证券代码缺失的提示文案。解析层、预览页、提交前校验都引用这一处，
         * 避免同一句提示在多处各写一遍后逐渐不一致。
         */
        const val ERR_SYMBOL_REQUIRED = "需手动填写证券代码"

        /** CSV 导入时代码列为空（与截图缺代码的提示语不同，但同样是「代码缺失」） */
        const val ERR_SYMBOL_EMPTY = "证券代码为空"

        /**
         * 行级原子边界用的 savepoint 名前缀，完整名字是 `imp_row_<序号>`（序号从 1 起、每行自增）。
         *
         * `SAVEPOINT` / `ROLLBACK TO` / `RELEASE` 只认标识符，**名字必须唯一**：同名 savepoint
         * 在 SQLite 里的语义是「覆盖」而不是嵌套，串名会回滚错行（见 [commit] 的「事务粒度」）。
         */
        internal const val ROW_SAVEPOINT_PREFIX = "imp_row_"

        /**
         * 卖出量与持仓比较时的浮点容差：1e-15 级误差不能让「正好卖完」被判成卖超，
         * 也不能让差一丁点的部分卖出被当成清仓。
         */
        private const val OVERSELL_EPS = 1e-6

        /**
         * 代码来源标签（[ParsedTransaction.symbolSource]）。UI 展示给用户，一眼看出可信度。
         */
        const val SYMBOL_SRC_ALIAS = "记忆"
        const val SYMBOL_SRC_HOLDING = "持仓"
        const val SYMBOL_SRC_HISTORY = "历史流水"
        const val SYMBOL_SRC_BASIC = "证券库"
        const val SYMBOL_SRC_PRESET = "内置库"
        /** 同一张截图里前面的同名行用户填过一次，后面的行直接沿用 */
        const val SYMBOL_SRC_SAME_ROW = "本批同名"

        @SuppressLint("StaticFieldLeak")
        @Volatile
        private var instance: BrokerageImportService? = null

        fun getInstance(context: Context): BrokerageImportService {
            return instance ?: synchronized(this) {
                instance ?: BrokerageImportService(context.applicationContext).also { instance = it }
            }
        }

        /** 可选编码列表（券商 CSV 多为 GBK，亦常见 UTF-8） */
        val SUPPORTED_CHARSETS: List<Pair<String, Charset>> = listOf(
            "GBK" to Charset.forName("GBK"),
            "UTF-8" to Charsets.UTF_8,
            "UTF-16" to Charsets.UTF_16
        )
    }

    private val assetDao get() = StockDatabase.getInstance(context).assetDao()
    private val transactionDao get() = StockDatabase.getInstance(context).transactionDao()
    private val stockBasicDao get() = StockDatabase.getInstance(context).stockBasicDao()
    private val aliasStore get() = SymbolAliasStore.getInstance(context)

    /**
     * **仅测试用**的失败注入点：在「流水已落库、持仓即将变动」这一刻被调用，默认 `null`。
     *
     * 存在的唯一理由是给 [commit] 的行级 savepoint 一个**能落在两个写操作之间**的失败位置。
     * 测试若只能让 `transactionDao.insert` 抛异常，异常发生时持仓根本还没被动过，
     * 「该行零残留」这类断言**删掉 savepoint 也照样成立**（假绿，见
     * `BrokerageImportServiceTest` 里 `commit 流水写成功后持仓写入失败_*` 的说明）。
     * 只有把异常注入在 `insert` 之后、`applyBuy`/`executeSellPlan` 之前，
     * `ROLLBACK TO` 才是消除那一行流水残留的唯一机制 —— 删掉 savepoint 该用例必红。
     *
     * 生产路径从不设值 → 每次单笔提交只多一次 `?.invoke` 的 null 判断，
     * 不改变任何行为（[commitTransactionOutcome] 的写库顺序、异常处理一字未动）。
     */
    internal var holdingWriteHook: ((ParsedTransaction) -> Unit)? = null

    /**
     * 自动回填缺失的证券代码（截图导入专用）。
     *
     * 银河对账单只有证券名称没有代码，过去每行都得用户手填。
     * 这里把「已经知道答案」的地方全用上：用户的历史手填（记忆）、已有持仓、
     * 历史成交流水、全市场证券库、内置预置列表，由 [SymbolResolver] 统一裁决。
     *
     * 同一张截图里经常反复出现同一标的（比如买过两次中证红利），第一行匹配到之后
     * 后面的同名行直接沿用，用 [SYMBOL_SRC_SAME_ROW] 标记来源。
     *
     * 注意：**只填本来为空的行**。已经填了代码的行（用户编辑过）一律不动。
     */
    suspend fun autoFillSymbols(
        transactions: List<BrokerageImportService.ParsedTransaction>
    ): List<BrokerageImportService.ParsedTransaction> = withContext(Dispatchers.IO) {
        if (transactions.none { it.symbol.isBlank() }) return@withContext transactions

        val index = buildSymbolIndex()
        // 本批次已确定的 nameKey → (symbol, 来源标签)
        val learned = LinkedHashMap<String, Pair<String, String>>()

        transactions.map { tx ->
            if (tx.symbol.isNotBlank()) {
                learned.putIfAbsent(SymbolResolver.key(tx.name), tx.symbol to tx.symbolSource)
                return@map tx
            }
            val k = SymbolResolver.key(tx.name)
            if (k.isBlank()) return@map tx

            val (symbol, source) = learned[k]
                ?.let { it.first to SYMBOL_SRC_SAME_ROW }
                ?: SymbolResolver.resolveExact(tx.name, index)
                    ?.let { it.symbol to it.source.label }
                ?: return@map tx

            learned.putIfAbsent(k, symbol to source)
            AppLogger.i("自动回填证券代码: ${tx.name} → $symbol（$source）", "BrokerageImport")
            tx.copy(
                symbol = symbol,
                symbolSource = source,
                // 代码已经有了，「代码缺失」类提示要撤掉，否则会被当成异常行直接跳过
                errors = tx.errors.filterNot { it == ERR_SYMBOL_REQUIRED || it == ERR_SYMBOL_EMPTY }
            )
        }
    }

    /**
     * 给预览页一键填充用的候选列表。仅在 [autoFillSymbols] 没匹配到时才需要展示。
     */
    suspend fun suggestSymbols(name: String): List<SymbolResolver.Candidate> =
        withContext(Dispatchers.IO) {
            if (name.isBlank()) return@withContext emptyList()
            runCatching { SymbolResolver.suggest(name, buildSymbolIndex()) }
                .onFailure { AppLogger.w("查询候选代码失败: ${it.message}", "BrokerageImport") }
                .getOrDefault(emptyList())
        }

    /**
     * 记住用户手填的「名称 → 代码」，下次同名标的直接自动回填。
     * 只有能通过格式校验的代码才该被记住，否则会把错答案固化下来反复使用。
     */
    suspend fun rememberSymbol(name: String, symbol: String) = withContext(Dispatchers.IO) {
        val k = SymbolResolver.key(name)
        if (k.isBlank() || symbol.isBlank()) return@withContext
        runCatching { aliasStore.put(k, symbol) }
            .onFailure { AppLogger.w("记住证券代码失败: ${it.message}", "BrokerageImport") }
    }

    /** 一次性构建名称 → 代码索引（读库一轮，供整批行复用，避免逐行查询） */
    private suspend fun buildSymbolIndex(): SymbolResolver.Index {
        val alias = runCatching { aliasStore.all() }
            .onFailure { AppLogger.w("读取证券名称记忆失败: ${it.message}", "BrokerageImport") }
            .getOrDefault(emptyMap())

        val holding = runCatching {
            assetDao.getAllAssetsSync()
                .mapNotNull { asset ->
                    val symbol = asset.symbol
                    if (symbol.isNullOrBlank() || asset.name.isBlank()) null
                    else SymbolResolver.NameSymbol(asset.name, symbol)
                }
        }.onFailure { AppLogger.w("读取持仓失败: ${it.message}", "BrokerageImport") }
            .getOrDefault(emptyList())

        // 历史流水按日期倒序，同一名称多次出现时由聚合层做多数表决
        val history = runCatching {
            transactionDao.getAll()
                .filter { it.name.isNotBlank() && it.symbol.isNotBlank() }
                .sortedByDescending { it.date }
                .map { SymbolResolver.NameSymbol(it.name, it.symbol) }
        }.onFailure { AppLogger.w("读取历史流水失败: ${it.message}", "BrokerageImport") }
            .getOrDefault(emptyList())

        val basic = runCatching {
            stockBasicDao.getAll().map { SymbolResolver.NameSymbol(it.name, it.code) }
        }.onFailure { AppLogger.w("读取证券库失败: ${it.message}", "BrokerageImport") }
            .getOrDefault(emptyList())

        val preset = StockPreset.DEFAULT_PRESETS.map {
            SymbolResolver.NameSymbol(it.name, it.code)
        }

        return SymbolResolver.buildIndex(
            alias = alias,
            holding = holding,
            history = history,
            basic = basic,
            preset = preset
        )
    }

    /**
     * 读取文件字节并自动探测编码（BOM 优先，再试 UTF-8 严格解码，失败回退 GBK）。
     * 若 [charsetOverride] 非空则直接使用该编码。
     */
    private suspend fun readText(uri: Uri, charsetOverride: Charset? = null): Pair<String, Charset> =
        withContext(Dispatchers.IO) {
            val bytes = readBytes(uri)
            val charset = charsetOverride ?: detectCharset(bytes)
            // 去除 BOM
            val content = when {
                bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte() ->
                    String(bytes, 3, bytes.size - 3, charset)
                bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte() ->
                    String(bytes, 2, bytes.size - 2, charset)
                else -> String(bytes, charset)
            }
            content to charset
        }

    private suspend fun readBytes(uri: Uri): ByteArray = withContext(Dispatchers.IO) {
        // 第一道闸：按 provider 声明的大小快速拒绝（本地文件与多数网盘 provider 都提供 statSize）。
        // **必须在 openInputStream 之前**：超限时抛异常若发生在开流之后，刚打开的那个流
        // 就没人关（`input.use{}` 还没进入）—— 每试一次超大文件泄漏一个 FD。
        val declared = runCatching {
            context.contentResolver.openFileDescriptor(uri, "r")?.use { it.statSize }
        }.getOrNull() ?: -1L
        if (declared > MAX_IMPORT_BYTES) throw oversize(declared)

        val input = context.contentResolver.openInputStream(uri)
            ?: throw IllegalStateException("无法读取文件")

        // 第二道闸：不信任 statSize（可能为 -1 或撒谎）。边读边计数、超限立刻停，
        // 峰值内存最多是「上限 + 一个 8KB 缓冲块」，不会先把 200MB 读进来再判。
        input.use { stream ->
            val buffer = ByteArrayOutputStream()
            val chunk = ByteArray(8 * 1024)
            var total = 0L
            while (true) {
                val read = stream.read(chunk)
                if (read < 0) break
                total += read
                if (total > MAX_IMPORT_BYTES) throw oversize(total)
                buffer.write(chunk, 0, read)
            }
            buffer.toByteArray()
        }
    }

    private fun oversize(bytes: Long): IllegalStateException {
        val mb = bytes / 1024 / 1024
        val limitMb = MAX_IMPORT_BYTES / 1024 / 1024
        return IllegalStateException("文件过大（约 ${mb}MB），单次导入上限 ${limitMb}MB，请拆分后再导入")
    }

    internal fun detectCharset(bytes: ByteArray): Charset {
        if (bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte())
            return Charsets.UTF_8
        if (bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte())
            return Charsets.UTF_16LE
        // 尝试 UTF-8 严格解码
        return try {
            val decoder = Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
            decoder.decode(ByteBuffer.wrap(bytes))
            Charsets.UTF_8
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Charset.forName("GBK")
        }
    }

    /**
     * 第一步：解析 CSV，自动探测编码与列映射。
     */
    suspend fun parse(uri: Uri, charsetOverride: Charset? = null): ParseResult {
        val (text, charset) = readText(uri, charsetOverride)
        val csv = parseCsvText(text)
        val mapping = guessColumnMapping(csv.headers)
        return ParseResult(csv, charset, mapping)
    }

    /** 重新解析（用户切换编码或列映射后） */
    suspend fun reparse(uri: Uri, charset: Charset): ParseResult = parse(uri, charset)

    /**
     * CSV 文本解析：支持引号包裹字段（含逗号、转义双引号 ""）、引号内换行。
     */
    internal fun parseCsvText(content: String): ParsedCsv {
        val rows = mutableListOf<List<String>>()
        val current = mutableListOf<String>()
        val sb = StringBuilder()
        var inQuotes = false
        var i = 0
        val n = content.length
        while (i < n) {
            val c = content[i]
            when {
                inQuotes -> {
                    if (c == '"') {
                        if (i + 1 < n && content[i + 1] == '"') {
                            sb.append('"'); i += 2
                        } else {
                            inQuotes = false; i++
                        }
                    } else {
                        sb.append(c); i++
                    }
                }
                else -> {
                    when (c) {
                        '"' -> { inQuotes = true; i++ }
                        ',' -> { current.add(sb.toString()); sb.setLength(0); i++ }
                        '\r' -> {
                            current.add(sb.toString()); sb.setLength(0)
                            rows.add(current.toList()); current.clear()
                            i++
                            if (i < n && content[i] == '\n') i++
                        }
                        '\n' -> {
                            current.add(sb.toString()); sb.setLength(0)
                            rows.add(current.toList()); current.clear()
                            i++
                        }
                        else -> { sb.append(c); i++ }
                    }
                }
            }
        }
        // 末尾残留
        if (sb.isNotEmpty() || current.isNotEmpty()) {
            current.add(sb.toString())
            rows.add(current.toList())
        }
        if (rows.isEmpty()) return ParsedCsv(emptyList(), emptyList())
        val headers = rows.first().map { it.trim() }
        val dataRows = rows.drop(1).filter { row -> row.any { it.isNotBlank() } }
        return ParsedCsv(headers, dataRows)
    }

    /**
     * 第二步：基于列名关键字自动猜测列映射（中英文兼容）。
     */
    /**
     * 解析金额 / 数量，委托到统一的 [NumberFormatUtils.parseNumber]
     * （去千分位/全角逗号/空格 + 括号负 + 全角/异体负号归一）。
     *
     * 券商导出的 CSV 常带千分位（数量 "1,000"、手续费 "1,234.56"）。
     * 从前数量解析不出来会整行跳过（至少还有报错），但手续费走 `?: 0.0`
     * —— **静默按 0 算**，成本悄悄少一块，用户完全看不出来。
     * 与 FundEStatementParser.parseNumber 同口径。
     */
    internal fun parseNumber(raw: String): Double? = NumberFormatUtils.parseNumber(raw)

    fun guessColumnMapping(headers: List<String>): ColumnMapping {
        fun findIndex(pattern: String): Int {
            val regex = Regex(pattern, RegexOption.IGNORE_CASE)
            // 精确匹配优先，再退而包含匹配
            headers.indexOfFirst { regex.matches(it.trim()) }.let { if (it >= 0) return it }
            return headers.indexOfFirst { regex.containsMatchIn(it.trim()) }
        }

        return ColumnMapping(
            dateCol = findIndex("^(成交日期|委托日期|日期|成交时间|时间|date|trade.?date)$|日期|date"),
            // 包含匹配刻意排除「股东代码」：部分券商导出的表头只有「股东代码」
            // （那是股东账号，不是证券代码），裸 `代码` 会命中它 —— 于是每一行的
            // 代码都变成同一个股东号，建出一堆不存在的标的，查重也跟着失效
            symbolCol = findIndex("^(证券代码|股票代码|代码|symbol|code|stock.?code)$|证券代码|股票代码|(?<!股东)代码|symbol"),
            nameCol = findIndex("^(证券名称|股票名称|名称|product.?name|name)$|证券名称|股票名称|名称"),
            typeCol = findIndex("^(买卖|买卖方向|方向|操作|交易类别|类型|side|direction|operation)$|买卖|方向|操作|交易类别"),
            quantityCol = findIndex("^(成交数量|委托数量|股数|持仓数量|数量|volume|qty|shares)$|成交数量|委托数量|股数|数量|volume|qty"),
            priceCol = findIndex("^(成交均价|成交价格|委托价|价格|均价|单价|price)$|成交均价|成交价格|价格|均价|单价|price"),
            feeCol = findIndex("手续费|佣金|费用|fee|commission|charge"),
            accountCol = findIndex("账户|账号|股东账号|资金账号|account")
        )
    }

    /**
     * 证券代码归一化。
     *
     * 全项目存库的代码形态是 [StockCodeManager.normalizeSymbol] 的结果
     * （AddAssetDialog / AssetDetailViewModel 都走它），例如 "515080" → "sh515080"。
     * 导入时如果直接拿原始 6 位数字去查库，会查不到已有持仓，进而重复建仓、成本算错。
     */
    internal fun normalizedSymbol(raw: String): String =
        if (raw.isBlank()) "" else StockCodeManager.normalizeSymbol(raw)

    /**
     * 一次全表读取构建库内去重键集合（口径与 [duplicateKeyOf] 完全一致）。
     * 预览页补填代码 / 联动行校验都复用它，避免逐行触发全表扫描（transactions 无索引）。
     */
    suspend fun loadDuplicateKeys(): Set<String> = withContext(Dispatchers.IO) {
        transactionDao.getAll().mapTo(HashSet()) {
            duplicateKeyOf(
                normalizedSymbol(it.symbol),
                it.type,
                it.quantity,
                it.price,
                it.date
            )
        }
    }

    /**
     * 单行重复检查：在调用方缓存的去重键集合上做 O(1) 判断，不再逐行查库。
     * 供交割单预览页在用户补填代码后调用；调用方应只加载一次 [loadDuplicateKeys] 并复用。
     */
    fun isDuplicate(tx: ParsedTransaction, knownDuplicateKeys: Set<String>): Boolean {
        if (tx.date.isBlank() || tx.type.isBlank() || tx.quantity <= 0 || tx.price <= 0) {
            return false
        }
        val symbol = normalizedSymbol(tx.symbol)
        if (symbol.isBlank()) return false
        return duplicateKeyOf(symbol, tx.type, tx.quantity, tx.price, tx.date) in knownDuplicateKeys
    }

    /** 兼容单行调用方：内部一次性加载键集合，仍不做逐行 findDuplicate 扫描。 */
    suspend fun isDuplicate(tx: ParsedTransaction): Boolean =
        isDuplicate(tx, loadDuplicateKeys())

    /**
     * 第三步：按映射把 CSV 行转换成 ParsedTransaction 列表，并标记异常与重复。
     */
    suspend fun mapRows(parsed: ParseResult): List<ParsedTransaction> = withContext(Dispatchers.IO) {
        val csv = parsed.csv
        val mapping = parsed.mapping

        // 一次性拉取已有交易记录构造去重键集合（避免逐行查库）。
        // 键的口径与 [commit] / [TransactionDao.findDuplicate] 共用 [duplicateKeyOf]，
        // 预览页的「重复」标记与提交时的实际去重不可能各算一套。
        val existingKeys: Set<String> = loadDuplicateKeys()

        csv.rows.mapIndexed { idx, row ->
            val rowNo = idx + 2 // 第1行是表头，数据从第2行开始
            val errors = mutableListOf<String>()

            fun get(col: Int): String = if (col in row.indices) row[col].trim() else ""

            val rawDate = get(mapping.dateCol)
            val date = parseDate(rawDate)
            if (date == null) errors.add("日期无法解析: '$rawDate'")

            val symbol = get(mapping.symbolCol)
            if (symbol.isEmpty()) errors.add(ERR_SYMBOL_EMPTY)
            val name = get(mapping.nameCol)

            val rawType = get(mapping.typeCol)
            val type = parseType(rawType)
            if (type == null) errors.add("买卖方向未识别: '$rawType'")

            val rawQty = get(mapping.quantityCol)
            val quantity = parseNumber(rawQty)
            if (quantity == null) errors.add("数量无法解析: '$rawQty'")
            else if (quantity <= 0) errors.add("数量非正: $quantity")

            val rawPrice = get(mapping.priceCol)
            val price = parseNumber(rawPrice)
            if (price == null) errors.add("价格无法解析: '$rawPrice'")
            else if (price <= 0) errors.add("价格非正: $price")

            // 手续费**有值却解析不出来**必须报错，不能静默按 0 算：
            // fee 是成本的一部分，静默 0 会让加权成本少算手续费、持仓盈亏长期偏差，
            // 且用户完全看不出来（整行还会被判成"没异常"正常入库）。
            // 手续费列缺失 / 单元格为空是另一回事（很多账单没有手续费列），那种才是合法的 0。
            val rawFee = get(mapping.feeCol)
            val fee = if (rawFee.isBlank()) {
                0.0
            } else {
                parseNumber(rawFee).also { if (it == null) errors.add("手续费无法解析: '$rawFee'") } ?: 0.0
            }
            val account = get(mapping.accountCol).ifEmpty { "默认账户" }

            val isDup = if (date != null && type != null && quantity != null && price != null) {
                duplicateKeyOf(normalizedSymbol(symbol), type, quantity, price, date) in existingKeys
            } else false

            ParsedTransaction(
                date = date ?: "",
                symbol = symbol,
                name = name,
                type = type ?: "",
                quantity = quantity ?: 0.0,
                price = price ?: 0.0,
                fee = fee,
                account = account,
                rowNumber = rowNo,
                errors = errors,
                isDuplicate = isDup,
                skip = false
            )
        }
    }

    /**
     * 第四步：回放提交。按日期升序，买入合并加权成本、卖出减仓，同事务写交易记录（带真实日期）。
     * 跳过用户取消勾选的行与库内重复行，失败行收集成报告。
     *
     * ## 为什么整批放在**一个**事务里（性能）
     *
     * 从前是「每行一个 `withTransaction`」：几千行交割单就是几千次事务提交
     * （每次一次 fsync + 一次 WAL 落盘），每行还要做一次
     * [com.example.stockdiary.database.TransactionDao.findDuplicate] —— 而 `transactions`
     * 表**没有任何索引**，那条五字段查询是全表扫。实测几千行的导入因此从秒级变成分钟级。
     * 现在：整段循环一个事务（一次 fsync），去重改用一次性全表读出的键集合做内存判断。
     *
     * ## 事务粒度：整批一个事务 + **每行一个 SQLite savepoint**
     *
     * 大事务**不是**「一行失败整批回滚」，也不是「一行失败只坏一半」：
     *
     * - 整批用 Room 的 `withTransaction` 圈住（一次 fsync，见上一节）；
     * - **每行**再开一个 SQLite 原生 savepoint（`SAVEPOINT imp_row_<序号>` → 成功 `RELEASE`；
     *   失败 `ROLLBACK TO` + `RELEASE`），把「写流水」与「改持仓」圈进同一个原子边界。
     *
     * 逐行语义（由测试 `commit 单行写流水失败_该行零残留_*`、
     * `commit 每行一个 savepoint_*`、`commit 取消时整批回滚_*` 钉住）：
     *
     * - 单行抛 `Exception`：`ROLLBACK TO` 该行 savepoint（**持仓与流水一起**退回到行前状态），
     *   计入 `failures`，继续下一行，其余行不回滚；
     * - `CancellationException`（用户取消 / 作用域销毁）：**不**回滚到 savepoint，原样重抛 →
     *   整个事务回滚，要么全进要么全不进（与界面语义一致：取消 = 这次导入没发生）；
     * - SQLite 级致命错误（磁盘满 / IO 错 / 数据库被关闭）：行级 `ROLLBACK TO` 会失败并被记日志，
     *   外层 `withTransaction` 随之整批回滚。
     *
     * ## 为什么行内顺序是「先写流水、再改持仓」
     *
     * 上一版是反的（先 `applyBuy`/`applySell` 改持仓，再 `transactionDao.insert`），于是单行内的
     * 两步不在同一个原子边界里：第 N 行 `insert` 抛异常并被逐行 `catch` 之后，整批事务照常提交，
     * **持仓把这一行算进去了、流水里却没有它**——用户看到 6 股、台账只有 1 + 3 = 4 股，差的数量
     * 永远追不回来。**把顺序反过来同样会错**（「流水有、持仓没改」），所以本笔不是靠换顺序解决，
     * 而是靠**行级 savepoint** 让两个方向都不成立；换顺序只是把「可失败的那一步」提到最前，
     * 让残留方向只剩「流水已写、持仓未改」这一个。
     *
     * 注意换顺序**并不能**证明 savepoint 有效：失败点若在 `insert` 之前/之中，持仓本来就没动过，
     * 「该行零残留」不靠 savepoint 也成立。真正盯住 savepoint 的是
     * `BrokerageImportServiceTest.commit 流水写成功后持仓写入失败_*`
     * （失败注入在 `insert` 与持仓写入**之间**，删掉 savepoint 该用例必红），
     * 以及 `commit 持仓写入已落地后报错_*`（同时验证流水与持仓两侧都被还原）。
     *
     * 注意 `transactions` 表并非「除自增主键外没有任何约束」：`symbol` / `name` / `type` /
     * `quantity` / `price` / `date` / `fee` **全部是 NOT NULL**
     * （核实方式：`app/schemas/com.example.stockdiary.database.StockDatabase/18.json` 里
     * `transactions` 的 createSql 逐字含 `` `quantity` REAL NOT NULL ``、
     * `` `price` REAL NOT NULL ``、`` `date` TEXT NOT NULL ``，
     * 一条 `grep -c "\`quantity\` REAL NOT NULL"` 即可证实）。
     * 有约束就意味着 `insert` 真的可能失败（NOT NULL 校验 / 存储级错误），这正是行级边界
     * 必须存在的理由；旧注释说「除自增主键外没有任何约束/索引」是错的，别再引用。
     *
     * ## 关于 savepoint 的可行性（逐条核对过）
     *
     * 1. `SupportSQLiteDatabase.execSQL` 在 Room 的 `withTransaction` 内合法：`withTransaction`
     *    本质是 `beginTransaction()` / `setTransactionSuccessful()` / `endTransaction()` 的协程封装，
     *    而 savepoint 是同一事务内的子边界，SQLite 原生支持；
     * 2. 所有 DAO 调用都落在同一线程：`withTransaction` 把这整段交给 **`transactionExecutor`**
     *    执行 —— `core/ktx`（room-ktx 2.6.1，`RoomDatabaseExt.kt`）的 `withTransaction` 在
     *    context 里没有 `TransactionElement` 时走 `startTransactionCoroutine`：
     *    `db.transactionExecutor.execute { runBlocking(callerContext - ContinuationInterceptor) { … } }`。
     *    也就是说事务块由**那个 executor 线程**上的 `runBlocking` 驱动（**不是**调用线程；
     *    调用线程只是挂起等结果）。事务内的 suspend DAO 走 `CoroutinesRoom.execute`，
     *    它的快速路径是 `if (db.isOpen && db.inTransaction()) callable.call()` ——
     *    **直接在当前线程调**，不再切到 queryExecutor。两者合起来才是本机制成立的前提：
     *    savepoint 与随后的写操作在同一条线程 → 同一个连接 → 同一个 session。
     *    （单测把 `transactionExecutor` 换成 `Dispatchers.Unconfined.asExecutor()`，
     *    于是 `runBlocking` 在调用线程内联跑完，这才让 JVM 单测能同步走完整批路径 ——
     *    不要由此反推生产是「跑在调用线程上」。
     *    **推论：不要在事务块里 `withContext(Dispatchers.IO)` 切线程**，那会换到别的连接上，
     *    `SAVEPOINT` / `ROLLBACK TO` 就作用不到这一行的写操作了。）
     * 3. **savepoint 名按行序号唯一**（`imp_row_1`、`imp_row_2`…），且本方法不递归、同一时刻
     *    只有一层 savepoint——同名 savepoint 在 SQLite 里的语义是「覆盖」，串名会回滚错行；
     * 4. `ROLLBACK TO` **不会**释放 savepoint，回滚后必须再 `RELEASE`，否则 savepoint 会在
     *    事务里一直累积（本方法成对调用，见 [rollbackRow]）。
     *
     * 没有选择「嵌套 `withTransaction`」：那要赌 Room 的内部事务上下文（`TransactionElement`
     * 是复用还是新开），一旦其行为变化就会在不报错的情况下退化成「行级边界其实不存在」。
     * 也没有退回「逐行开事务」：那正是本笔要修的性能问题本身（几千行 = 几千次 fsync）。
     *
     * **一句话：某一行数据有问题 → 只有这一行零残留；存储层坏了 / 用户取消 → 整批回滚。**
     */
    suspend fun commit(transactions: List<ParsedTransaction>): CommitResult = withContext(Dispatchers.IO) {
        val db = StockDatabase.getInstance(context)
        val startedAt = System.nanoTime()
        var success = 0
        var skippedDup = 0
        var failed = 0
        val failures = mutableListOf<RowFailure>()

        // 仅处理无异常且未取消勾选的行；按日期升序回放保证加权成本正确累积。
        // 入库前统一归一化证券代码，否则会和 AddAssetDialog 存下的 "shXXXXXX" 对不上，
        // 导致同一只股票被重复建仓。
        val valid = transactions
            .filter { it.errors.isEmpty() && !it.skip }
            .map { it.copy(symbol = normalizedSymbol(it.symbol)) }
            .sortedBy { it.date }

        // 同一份文件里可能因重复导出/多段拼接出现完全相同的行；库内去重只能挡住
        // 「上次已经导入过」的行，挡不住本批次内部的重复。这里维护已见集合，
        // 避免同一行被回放两次导致持仓翻倍。账户参与键：不同账户的同价同量同日
        // 真实成交不应被合并。
        //
        // 已知残余限制（2026-11-11 勘误，勿再写「同文件内已正常入账」）：
        // 库内去重只比 symbol|type|quantity|price|date 五字段（[duplicateKeyOf]，
        // 与 TransactionDao.findDuplicate 的 SQL 同一口径），不含 account / fee
        // （transactions 表无 account 列，加列需升 Room v19 并改 A7 锁，本轮按约定不动）。
        // seenInFile 的键虽含 fee/account，但它只挡「同一文件内完全重复的行」；一旦两笔
        // 同日同价同量、仅账户或手续费不同的合法成交被 seenInFile 判为不同 key 放行，
        // 第一笔落库后第二笔仍会在库内去重命中（见下方 [knownDuplicateKeys]），被当成重复
        // 跳过。因此这类成交**无论同文件还是跨文件，都会被库内去重跳过**。
        // ba2e195 / HANDOFF:234 原先写的「同一文件内的这类成交已正常入账」与实现不符。
        val seenInFile = HashSet<String>()

        // 库内去重键集合：**一次**全表读（[TransactionDao.getAll]），之后全程内存判断。
        // 口径与 [TransactionDao.findDuplicate] 的五字段 SQL 完全一致；本轮 APPLIED 的行
        // 会即时把键加进来，于是「本批次内部重复」与「跨批次重复」仍是同一套判断，
        // 逐行全表扫（transactions 表无索引）被彻底去掉。
        val knownDuplicateKeys: MutableSet<String> = loadDuplicateKeys().toMutableSet()

        db.withTransaction {
            // 行级 savepoint 直接打在事务所用的那条连接上（与 withTransaction 同一 session）。
            // 取一次即可，循环内复用，避免每行都 getOpenHelper。
            val writableDb = db.openHelper.writableDatabase
            var rowSeq = 0
            for (t in valid) {
                val fileKey = "${t.date}|${t.symbol}|${t.type}|${t.quantity}|${t.price}|${t.fee}|${t.account}"
                if (!seenInFile.add(fileKey)) {
                    skippedDup++
                    continue
                }
                // 序号从 1 开始、每行自增 → 同一事务内 savepoint 名唯一。
                // 同名 savepoint 在 SQLite 里是「覆盖」而非嵌套，串名会导致 ROLLBACK TO 回滚错行。
                rowSeq++
                val savepoint = "$ROW_SAVEPOINT_PREFIX$rowSeq"
                writableDb.execSQL("SAVEPOINT $savepoint")
                try {
                    // 事务内处理单笔：先去重，再写流水 + 改持仓（同一行 savepoint 内）。
                    // 三态返回：APPLIED 计入成功、DUPLICATE 计入跳过、REJECTED（卖超）进 failures。
                    // 从前 Boolean 把后两者并成一个 false 全算「跳过重复」，卖超那笔既不写流水、
                    // 也不报错，用户以为是导入过，实际永久丢失。
                    val outcome = commitTransactionOutcome(t, knownDuplicateKeys)
                    // 走到这里说明整行写完、没抛异常 → RELEASE 把它并入外层事务。
                    // RELEASE 只在这一处、失败路径只在 [rollbackRow] 里，避免分支各写一遍漏掉。
                    writableDb.execSQL("RELEASE $savepoint")
                    when (outcome) {
                        CommitOutcome.APPLIED -> {
                            success++
                            // 落库成功 → 键立即进集合，后续同键行按「库内已存在」处理。
                            // 只在 APPLIED 时加：REJECTED（卖超）什么都没写，不能污染集合。
                            knownDuplicateKeys.add(
                                duplicateKeyOf(t.symbol, t.type, t.quantity, t.price, t.date)
                            )
                        }
                        CommitOutcome.DUPLICATE -> skippedDup++
                        CommitOutcome.REJECTED -> {
                            failures.add(
                                RowFailure(
                                    t.rowNumber,
                                    "卖出数量超过当前持仓，已跳过（请检查是否有漏导的买入）"
                                )
                            )
                            failed++
                        }
                    }
                } catch (e: CancellationException) {
                    // 取消 → 不回滚到 savepoint（那会留下「行内已写」的部分），直接重抛：
                    // withTransaction 不调 setTransactionSuccessful → endTransaction 整批回滚，
                    // savepoint 随事务一起消失。见 [commit] 的「事务粒度」。
                    throw e
                } catch (e: Exception) {
                    // 单行失败 → 退回到这一行开始之前：持仓与流水一起不留痕，
                    // 外层事务与其它行不受影响（见 [commit] 的「事务粒度」）。
                    rollbackRow(writableDb, savepoint)
                    AppLogger.e("交割单导入第 ${t.rowNumber} 行失败: ${e.message}", e, "BrokerageImport")
                    failures.add(RowFailure(t.rowNumber, e.message ?: "未知错误"))
                    failed++
                }
            }
        }
        val elapsedMs = (System.nanoTime() - startedAt) / 1_000_000
        AppLogger.i(
            "交割单导入提交完成：有效 ${valid.size} 行，成功 $success，跳过重复 $skippedDup，失败 $failed，耗时 ${elapsedMs}ms",
            "BrokerageImport"
        )
        // 导入改变了持仓与流水，清空行情/价格缓存，避免界面继续展示导入前的旧数据
        if (success > 0) {
            runCatching { StockDataManager.getInstance(context).clearCache() }
        }
        // 用户跳过：勾选了「不导入」的行（含异常行被勾选跳过）
        val skippedUser = transactions.count { it.skip }
        // 异常跳过：有异常但用户未勾选跳过，被系统自动跳过
        val skippedError = transactions.count { it.errors.isNotEmpty() && !it.skip }
        CommitResult(success, skippedDup, skippedUser, skippedError, failed, failures)
    }

    /**
     * 把当前行退回到它自己的 savepoint（持仓与流水一起回滚），并把 savepoint 释放掉。
     *
     * 两处都不能省：
     * - `ROLLBACK TO <name>` 撤销该 savepoint 之后的全部写操作，但**不释放**它；
     * - 不 `RELEASE` 的话，坏行越多事务里挂着的 savepoint 越多，一路累积到事务结束。
     *
     * 失败只记日志不抛：走到这里说明本行已经失败了，回滚再失败通常是存储层已经坏掉
     * （磁盘满 / 数据库被关闭），此时抛出去会打断整批并丢掉已累计的 `failures` 报告；
     * 真正不可继续时，后续行的写操作会继续失败，最终由外层 `withTransaction` 整批回滚。
     *
     * ## 已知项（接受，不修）：`RELEASE` 失败时的「计数偏保守」窗口
     *
     * 两个方向，都只影响计数、不影响钱数：
     *
     * 1. **成功路径的 `RELEASE` 抛异常**（[commit] 里 `writableDb.execSQL("RELEASE $savepoint")`
     *    那一行）：这一行的流水与持仓其实已经写完，但异常落进 `catch (e: Exception)` →
     *    调用本方法把**整行**退回行前状态 → 计入 `failed`。数据是干净的（零残留），
     *    只是 `successCount` 少报 1 笔、`failedCount` 多报 1 笔。若那次失败只是一次性
     *    存储抖动，用户看到的就是「这行没导进去」，重试一次即可（库内去重保证不会重复入账）。
     * 2. **本方法内 `ROLLBACK TO` 成功、紧随的 `RELEASE` 抛异常**：两处都被下面的
     *    `runCatching` 吞掉、只记日志，**不影响计数**（该行已因自身异常计入 `failed`）。
     *    唯一后果是这个名字的 savepoint 没被释放，挂在事务里直到外层事务结束
     *    （SQLite 在 `BEGIN…COMMIT/ROLLBACK` 结束时一并丢弃所有 savepoint，不会泄漏连接）。
     *
     * 为什么接受不修：要精确区分「回滚已生效但释放失败」与「回滚根本没生效」，
     * 必须在 `catch` 里**再 stat 一次**该行的持仓/流水（本轮就为了省掉逐行查库才把去重改成
     * 一次性全表读）。为一次极端存储错误在失败路径上加额外读写、并多一个可能与真实状态
     * 不一致的判断分支，代价大于「计数可能少报 1 笔」——后者用户重试一次就自愈，
     * 而且钱数始终是对的（这一行要么整行在，要么整行不在）。
     */
    private fun rollbackRow(db: SupportSQLiteDatabase, savepoint: String) {
        runCatching { db.execSQL("ROLLBACK TO $savepoint") }
            .onFailure { AppLogger.e("回滚交割单导入行 $savepoint 失败: ${it.message}", it, "BrokerageImport") }
        runCatching { db.execSQL("RELEASE $savepoint") }
            .onFailure { AppLogger.w("释放交割单导入行 $savepoint 失败: ${it.message}", "BrokerageImport") }
    }

    /**
     * 单笔提交的三种结局。
     *
     * 从前只有一个 Boolean：`false` 同时表示「库内去重跳过」与「卖超被拒」，
     * 调用方一律计入 `skippedDup` —— 卖超那笔既不写流水、也不进 failures，
     * 用户看到的是「跳过重复」，实际这笔永久丢失且无从发现。
     * 三态分开后才能把「拒绝」单独报给用户。
     */
    internal enum class CommitOutcome { APPLIED, DUPLICATE, REJECTED }

    /**
     * 处理单笔已校验通过的交易：事务内先按「同标的+同方向+同数量+同价格+同日期」去重，
     * 再去重写持仓（加权成本 / 减仓清仓）与写交易流水。
     *
     * @return true=成功写入；false=被去重跳过**或**卖超被拒。需要区分两者请用
     *         [commitTransactionOutcome]（[commit] 已改用三态）。
     */
    internal suspend fun commitTransaction(t: ParsedTransaction): Boolean =
        commitTransactionOutcome(t) == CommitOutcome.APPLIED

    /**
     * 同 [commitTransaction]，但返回三态结局，供 [commit] 区分「重复」与「拒绝」。
     * 单笔路径同样一次性加载去重键集合，不再调用 [TransactionDao.findDuplicate] 全表扫。
     */
    internal suspend fun commitTransactionOutcome(t: ParsedTransaction): CommitOutcome =
        commitTransactionOutcome(t, loadDuplicateKeys().toMutableSet())

    /**
     * 同 [commitTransactionOutcome]，去重判断走**内存键集合**而不是逐行查库。
     *
     * @param knownDuplicateKeys 去重键集合（[commit] 批量路径一次全表读建集合，之后每行 O(1)；
     *        传 null 时本方法自行加载一次，仍不做逐行 `findDuplicate` 全表扫）。
     *
     * 两种判断的**口径必须完全一致**（symbol|type|quantity|price|date 五字段），
     * 否则批量路径会与单笔路径给出不同的去重结论——见 [duplicateKeyOf]。
     * **本方法不负责往集合里加键**：只有真正落库成功的那一行才该进集合，
     * 由调用方（[commit]）在 APPLIED 分支添加。
     */
    internal suspend fun commitTransactionOutcome(
        t: ParsedTransaction,
        knownDuplicateKeys: MutableSet<String>?
    ): CommitOutcome {
        // 二次确认去重（防止预览后库内新增同记录）。
        val keys = knownDuplicateKeys ?: loadDuplicateKeys().toMutableSet()
        val isDuplicate = duplicateKeyOf(t.symbol, t.type, t.quantity, t.price, t.date) in keys
        if (isDuplicate) return CommitOutcome.DUPLICATE
        val now = System.currentTimeMillis()

        // ① 只读预判：卖超必须在**写任何东西之前**判掉。
        // 若先写流水再发现卖超，就会出现「台账有、持仓没动」——与「持仓动了、台账没有」
        // 同样错，只是方向相反、用户更难发现。
        val isBuy = t.type == TransactionType.BUY.value
        val sellPlan: SellPlan? = if (isBuy) {
            null
        } else {
            planSell(t, assetDao.getAssetBySymbolAndAccount(t.symbol, t.account))
        }
        if (sellPlan is SellPlan.Rejected) return CommitOutcome.REJECTED

        // ② 先写流水：这是本行**唯一会因约束/存储错误失败**的写操作（`transactions` 的
        // `symbol/name/type/quantity/price/date/fee` 全是 NOT NULL，见 [commit] 的说明）。
        // 它先落，失败时持仓一定还没动；成功后再改持仓，改坏了由调用方的行级 savepoint 回滚。
        transactionDao.insert(
            Transaction(
                symbol = t.symbol,
                name = t.name,
                type = t.type,
                quantity = t.quantity,
                price = t.price,
                date = t.date,
                fee = t.fee
            )
        )

        // ②.5 测试注入点（默认 null，生产零行为变化）：失败恰好落在「流水已落库、持仓待改」
        // 之间 —— 这是行级 savepoint 唯一能消除残留的方向，也是它存在的全部理由。
        holdingWriteHook?.invoke(t)

        // ③ 再改持仓（加权成本 / 减仓 / 清仓）
        if (isBuy) {
            applyBuy(t, now)
        } else {
            executeSellPlan(sellPlan ?: SellPlan.NoHolding, now)
        }
        return CommitOutcome.APPLIED
    }

    /**
     * 库内去重键。
     *
     * **口径必须与 [com.example.stockdiary.database.TransactionDao.findDuplicate] 的 SQL
     * 逐字段一致**：`symbol = ? AND type = ? AND quantity = ? AND price = ? AND date = ?`，
     * 五字段，不含 name / fee / account（transactions 表没有 account 列）。
     * 批量导入用它把「逐行全表扫」换成一次全表读 + O(1) 内存判断，
     * 口径一旦跑偏，就会与单笔路径（[isDuplicate] / [commitTransaction]）给出不同结论。
     *
     * 数值用 `toString()` 参与拼接：SQLite 的 REAL 与 Kotlin `Double` 都是 IEEE-754，
     * 同一 `Double` 值的字符串表示因此一一对应；不要改成 `toInt()` 之类的取整，
     * 那会把 100.0 与 100.4 判成同一笔（数量、价格本来就是小数）。
     */
    internal fun duplicateKeyOf(
        symbol: String,
        type: String,
        quantity: Double,
        price: Double,
        date: String
    ): String = "$symbol|$type|$quantity|$price|$date"

    /** 买入：同 symbol 且同 account 的已有持仓则合并加权成本（含手续费摊入），否则新建资产 */
    internal suspend fun applyBuy(t: ParsedTransaction, now: Long) {
        val existing = assetDao.getAssetBySymbolAndAccount(t.symbol, t.account)
        if (existing != null) {
            val newBalance = existing.balance + t.quantity
            val newCost = if (newBalance > 0) {
                ((existing.balance * existing.purchasePrice) + (t.quantity * t.price) + t.fee) / newBalance
            } else t.price
            assetDao.updateBalanceAndPrice(existing.id, newBalance, newCost, now)
        } else {
            // 已知限制（2026-10-25 审计记录，梦瑶决策保持现状）：
            // 交割单只给代码不给类型，新建资产一律记为 STOCK。经此导入的 ETF/LOF/债券
            // 在持仓页会被归到股票分组——仅影响分组展示与按类型汇总的统计口径，
            // 不影响任何金额计算（行情按 symbol 取，与类型无关）。
            // 要做类型推断可参考 HoldingSnapshotParser 的号段规则（51x/15x/58x → 基金），
            // 或在导入预览页让用户逐只确认。
            assetDao.insertAsset(
                Asset(
                    name = t.name.ifEmpty { t.symbol },
                    type = AssetType.STOCK,
                    symbol = t.symbol,
                    account = t.account,
                    balance = t.quantity,
                    purchasePrice = if (t.quantity > 0) t.price + t.fee / t.quantity else t.price,
                    lastUpdateTime = now
                )
            )
        }
    }

    /**
     * 卖出对持仓的处置方案。**纯决策，不写库**——这样「会不会卖超」可以在写流水之前先问一次，
     * 同一份判定又只存在这一处（[applySell] 与 [commitTransactionOutcome] 都走 [planSell]）。
     */
    internal sealed class SellPlan {
        /** 无持仓：只记流水，不动持仓（回放时数据可能不全，持仓由后续买入记录重建） */
        object NoHolding : SellPlan()

        /** 卖超（脏数据，例如数量被多识别一位）：该笔整笔拒绝，既不写流水也不动持仓 */
        object Rejected : SellPlan()

        /** 正好卖完：清仓 */
        class Clear(val asset: Asset) : SellPlan()

        /** 部分卖出：减仓到 [newBalance] */
        class Reduce(val asset: Asset, val newBalance: Double) : SellPlan()
    }

    /**
     * 判断一笔卖出该怎么处置（不写库）。
     *
     * 卖超必须**拒绝整笔**而不是 `>=` 一并删仓：旧逻辑的后果是 (a) 超额部分无声丢弃，
     * (b) 该标的的成本基线随持仓一起消失——之后再买入时加权成本从 0 起算，盈亏长期错算，
     * 而用户完全不知情。这里保留现有持仓、跳过该笔。
     */
    internal fun planSell(t: ParsedTransaction, existing: Asset?): SellPlan {
        if (existing == null) return SellPlan.NoHolding
        return when {
            t.quantity > existing.balance + OVERSELL_EPS -> SellPlan.Rejected
            t.quantity >= existing.balance - OVERSELL_EPS -> SellPlan.Clear(existing)
            else -> SellPlan.Reduce(existing, existing.balance - t.quantity)
        }
    }

    /** 执行 [planSell] 给出的处置（[SellPlan.NoHolding] / [SellPlan.Rejected] 不写库）。 */
    internal suspend fun executeSellPlan(plan: SellPlan, now: Long) {
        when (plan) {
            SellPlan.NoHolding, SellPlan.Rejected -> Unit
            is SellPlan.Clear -> assetDao.deleteAsset(plan.asset)
            is SellPlan.Reduce -> assetDao.updateBalance(plan.asset.id, plan.newBalance, now)
        }
    }

    /**
     * 卖出：有持仓则减仓/清仓，无持仓则跳过持仓操作（仅写交易记录，回放时数据可能不全）。
     * 这里不抛异常——卖出无持仓视为交易记录补录，持仓由后续买入记录重建。
     *
     * @return true=已应用（清仓或减仓）；false=卖出量超过持仓、该笔被跳过
     */
    internal suspend fun applySell(t: ParsedTransaction, now: Long): Boolean {
        val plan = planSell(t, assetDao.getAssetBySymbolAndAccount(t.symbol, t.account))
        if (plan is SellPlan.Rejected) return false
        executeSellPlan(plan, now)
        return true
    }

    /** 买卖方向识别：买/买入/B/BUY → BUY；卖/卖出/S/SELL → SELL */
    internal fun parseType(raw: String): String? {
        val s = raw.trim()
        if (s.isEmpty()) return null
        // 先判卖再判买，避免「卖出」「买入」互含误判
        if (s.contains("卖") || s.equals("S", true) || s.equals("SELL", true) || s.contains("SELL", true)) return TransactionType.SELL.value
        if (s.contains("买") || s.equals("B", true) || s.equals("BUY", true) || s.contains("BUY", true)) return TransactionType.BUY.value
        return null
    }

    /** 日期归一化为 yyyy-MM-dd，支持多种格式 */
    internal fun parseDate(raw: String): String? {
        val s = raw.trim()
        if (s.isEmpty()) return null
        // 带时间
        val dateTimeFormats = listOf(
            "yyyy-MM-dd HH:mm:ss", "yyyy/MM/dd HH:mm:ss",
            "yyyy.MM.dd HH:mm:ss", "yyyy-MM-dd HH:mm"
        )
        for (p in dateTimeFormats) {
            runCatching { LocalDateTime.parse(s, DateFormats.ofPattern(p)) }
                .getOrNull()?.let { return it.toLocalDate().toString() }
        }
        // 纯日期
        val dateFormats = listOf(
            "yyyy-MM-dd", "yyyy/MM/dd", "yyyy.MM.dd",
            "yyyyMMdd", "dd/MM/yyyy", "dd-MM-yyyy"
        )
        for (p in dateFormats) {
            runCatching { LocalDate.parse(s, DateFormats.ofPattern(p)) }
                .getOrNull()?.let { return it.toString() }
        }
        // 中文：2024年1月5日
        Regex("(\\d{4})年(\\d{1,2})月(\\d{1,2})日").find(s)?.let { m ->
            val y = m.groupValues[1].toInt()
            val mo = m.groupValues[2].toInt()
            val d = m.groupValues[3].toInt()
            return runCatching { LocalDate.of(y, mo, d).toString() }.getOrNull()
        }
        // 提取前 8/10 位数字尝试 yyyyMMdd
        Regex("\\d{8}").find(s)?.let { m ->
            runCatching { LocalDate.parse(m.value, DateFormats.COMPACT_DATE_FORMATTER) }
                .getOrNull()?.let { return it.toString() }
        }
        return null
    }
}
