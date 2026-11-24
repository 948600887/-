package com.example.stockdiary.data.importer

import com.example.stockdiary.common.DateFormats
import com.example.stockdiary.data.price.StockDataManager
import android.annotation.SuppressLint
import android.content.Context
import android.net.Uri
import androidx.room.withTransaction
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
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.CancellationException

/**
 * 券商交割单批量导入服务。
 *
 * 设计要点：
 * - 不复用 AssetRepository.addOrUpdateStockAsset/sellStockAsset：它们内部用 LocalDate.now()
 *   作为交易日期，会丢失交割单真实成交日。本服务直接操作 AssetDao/TransactionDao，
 *   在同一事务内完成「持仓合并/加权成本」+「写入带真实日期的交易记录」，保证原子性与日期准确。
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
     * 与 GalaxyStatementParser.toNumber / FundEStatementParser.parseNumber 同口径。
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
     * 单行重复检查。供截图导入的预览页在用户补填代码后调用（不需要拉全表）。
     */
    suspend fun isDuplicate(tx: ParsedTransaction): Boolean = withContext(Dispatchers.IO) {
        if (tx.date.isBlank() || tx.type.isBlank() || tx.quantity <= 0 || tx.price <= 0) {
            return@withContext false
        }
        val symbol = normalizedSymbol(tx.symbol)
        if (symbol.isBlank()) return@withContext false
        transactionDao.findDuplicate(symbol, tx.type, tx.quantity, tx.price, tx.date) != null
    }

    /**
     * 第三步：按映射把 CSV 行转换成 ParsedTransaction 列表，并标记异常与重复。
     */
    suspend fun mapRows(parsed: ParseResult): List<ParsedTransaction> = withContext(Dispatchers.IO) {
        val csv = parsed.csv
        val mapping = parsed.mapping

        // 一次性拉取已有交易记录构造去重键集合（避免逐行查库）。
        // 键的口径与 [commit] / [TransactionDao.findDuplicate] 共用 [duplicateKeyOf]，
        // 预览页的「重复」标记与提交时的实际去重不可能各算一套。
        val existingKeys: Set<String> = transactionDao.getAll().map {
            duplicateKeyOf(normalizedSymbol(it.symbol), it.type, it.quantity, it.price, it.date)
        }.toSet()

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
     * ## 事务粒度取舍（改大事务后的失败回滚语义）
     *
     * 大事务**不是**「一行失败整批回滚」——逐行的 `try/catch` 仍在事务内部：
     *
     * - 单行抛 `Exception`：就地捕获、计入 `failures`、继续下一行，**已写的前几行不回滚**
     *   （与改前一致，已由测试 `commit 单行抛异常不影响其余行` 钉住）；
     * - `CancellationException`（用户取消 / 作用域销毁）：原样重抛 → 整个事务回滚。
     *   这是本笔**唯一**的语义变化：从前取消会留下「已提交的前 N 行」的半份导入，
     *   现在要么全进要么全不进。对用户更安全（不会留下算了一半的持仓与流水），
     *   也与界面语义一致（取消 = 这次导入没发生）；
     * - SQLite 级致命错误（磁盘满 / IO 错 / 数据库被关闭）：事务已不可继续，
     *   异常穿透 `withTransaction` → 整批回滚。
     *
     * **为什么没有逐行 savepoint（保留单行原子性）**：`withTransaction` 是 coroutine 感知的
     * 事务上下文，在里面再套一层嵌套事务要赌 Room 的嵌套行为；而**能触发单行异常的现实
     * 原因只有一个——存储级错误**：`transactions` 表除自增主键外**没有任何约束/索引**
     * （见 [Transaction] 实体），所以 `insert` 不会因唯一键/NOT NULL 冲突而失败；一旦是
     * 磁盘/IO 级失败，SQLite 本身已在事务层失效，外层 `withTransaction` 会整批回滚。
     * 因此「某行写到一半（持仓改了、流水没写）」的残留窗口在真实 Room 下不存在，
     * 而为了它去引入嵌套事务反而要冒「取消/线程切换把事务上下文搞坏」的风险。
     *
     * 换句话说：**「某一行数据有问题」不回滚整批，「存储层坏了 / 用户取消」才整批回滚。**
     * 没有选择「保留逐行开事务」的原因是它正是本笔要修的性能问题本身（几千行 = 几千次
     * fsync）；而逐行 `try/catch` 已经保住了「一行坏数据不拖累其余行」这个真正重要的语义。
     */
    suspend fun commit(transactions: List<ParsedTransaction>): CommitResult = withContext(Dispatchers.IO) {
        val db = StockDatabase.getInstance(context)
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
        val knownDuplicateKeys: MutableSet<String> = transactionDao.getAll()
            .mapTo(HashSet()) {
                // symbol 先归一化再进键：库里可能存着旧形态（如未带 sh/sz 前缀的裸 6 位数），
                // 与 [mapRows] 构造预览去重键时的口径保持一致，两边不能各算一套。
                duplicateKeyOf(normalizedSymbol(it.symbol), it.type, it.quantity, it.price, it.date)
            }

        db.withTransaction {
            for (t in valid) {
                val fileKey = "${t.date}|${t.symbol}|${t.type}|${t.quantity}|${t.price}|${t.fee}|${t.account}"
                if (!seenInFile.add(fileKey)) {
                    skippedDup++
                    continue
                }
                try {
                    // 事务内处理单笔：先去重，再写持仓 + 写流水。
                    // 三态返回：APPLIED 计入成功、DUPLICATE 计入跳过、REJECTED（卖超）进 failures。
                    // 从前 Boolean 把后两者并成一个 false 全算「跳过重复」，卖超那笔既不写流水、
                    // 也不报错，用户以为是导入过，实际永久丢失。
                    when (commitTransactionOutcome(t, knownDuplicateKeys)) {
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
                    // 取消 → 重抛 → 整个事务回滚（见 [commit] 的「事务粒度取舍」）
                    throw e
                } catch (e: Exception) {
                    AppLogger.e("交割单导入第 ${t.rowNumber} 行失败: ${e.message}", e, "BrokerageImport")
                    failures.add(RowFailure(t.rowNumber, e.message ?: "未知错误"))
                    failed++
                }
            }
        }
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

    /** 同 [commitTransaction]，但返回三态结局，供 [commit] 区分「重复」与「拒绝」。 */
    internal suspend fun commitTransactionOutcome(t: ParsedTransaction): CommitOutcome =
        commitTransactionOutcome(t, knownDuplicateKeys = null)

    /**
     * 同 [commitTransactionOutcome]，但去重判断可以走**内存键集合**而不是逐行查库。
     *
     * @param knownDuplicateKeys 非 null 时用它做去重判断（[commit] 的批量路径：
     *        一次全表读建集合，之后每行 O(1)，不再触发 transactions 表的全表扫）；
     *        传 null 则退回逐行 [TransactionDao.findDuplicate]（单笔路径
     *        [commitTransaction] / 截图导入的 [isDuplicate] 仍走它）。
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
        // 批量路径：判断本轮已写入 + 库内原有的键；单笔路径：查库。
        val isDuplicate = if (knownDuplicateKeys == null) {
            transactionDao.findDuplicate(t.symbol, t.type, t.quantity, t.price, t.date) != null
        } else {
            duplicateKeyOf(t.symbol, t.type, t.quantity, t.price, t.date) in knownDuplicateKeys
        }
        if (isDuplicate) return CommitOutcome.DUPLICATE
        val now = System.currentTimeMillis()
        val applied = if (t.type == TransactionType.BUY.value) {
            applyBuy(t, now)
            true
        } else {
            applySell(t, now)
        }
        // 卖超被拒绝：持仓没动，交易流水也不能写，否则台账与持仓对不上
        if (!applied) return CommitOutcome.REJECTED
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
     * 卖出：有持仓则减仓/清仓，无持仓则跳过持仓操作（仅写交易记录，回放时数据可能不全）。
     * 这里不抛异常——卖出无持仓视为交易记录补录，持仓由后续买入记录重建。
     */
    /**
     * @return true=已应用（清仓或减仓），false=卖出量超过持仓、该笔被跳过
     */
    internal suspend fun applySell(t: ParsedTransaction, now: Long): Boolean {
        val existing = assetDao.getAssetBySymbolAndAccount(t.symbol, t.account)
        if (existing == null) {
            // 无持仓但仍记录交易；标记为提示而非硬失败
            return true
        }
        // 浮点比较留一点余量，避免 1e-15 级误差把"正好卖完"误判成卖超
        val eps = 1e-6
        return when {
            // 卖超（卖出量 > 持仓）：脏数据，例如数量被多识别一位。
            // 旧逻辑用 `>=` 一并删仓，后果是 (a) 超额部分无声丢弃，
            // (b) 该标的的成本基线随持仓一起消失 —— 之后再买入时加权成本从 0 起算，
            // 盈亏长期错算，而用户完全不知情。这里保留现有持仓、跳过该笔。
            t.quantity > existing.balance + eps -> false
            // 正好卖完：正常清仓
            t.quantity >= existing.balance - eps -> {
                assetDao.deleteAsset(existing)
                true
            }
            else -> {
                assetDao.updateBalance(existing.id, existing.balance - t.quantity, now)
                true
            }
        }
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
