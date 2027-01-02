package com.example.stockdiary.data.backup

import com.example.stockdiary.database.Asset
import com.example.stockdiary.database.AssetSnapshot
import com.example.stockdiary.database.AssetSnapshotDetail
import com.example.stockdiary.database.AssetType
import com.example.stockdiary.database.Dividend
import com.example.stockdiary.database.FundNavCache
import com.example.stockdiary.database.StockBasic
import com.example.stockdiary.database.Transaction
import com.example.stockdiary.utils.AppLogger
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener
import java.io.Writer

/**
 * 备份**格式**版本：只描述本 JSON 结构的字段布局，与 Room 数据库版本（v19）无关。
 *
 * 之所以和 DB 版本解耦：备份文件是「7 张表的行快照」，不是数据库文件，不涉及
 * schema 迁移链。DB 版本只作为元信息写进 [BackupPayload.dbVersion] 供排查用，
 * 恢复时不参与任何建表/迁移决策。
 *
 * v2（DB v19）：snapshots 新增可空字段 `exchangeRate`。旧版 App 解码未知字段会静默忽略，
 * 因此升到 2 让旧版明确拒绝并提示升级，而不是无声丢掉汇率；新版仍接受 formatVersion=1，
 * 缺该字段按 null 处理（历史快照本来就没有汇率）。
 *
 * v3：新增顶层可选节 `prefs`（[PrefsSection]：基金拆分/份额折算日与拆分标记）。它们存在
 * SharedPreferences，不在 Room 7 表里；v2 及之前的备份不含该节，恢复后折算日为空会让
 * 年度预计 / 收息进度静默退回「前后相加」的旧口径。同样升版本让 v2 的 App 明确拒绝，
 * 而不是忽略 `prefs` 节后无声降级。旧版 App（v1/v2）读不到该节属于常态，不告警。
 */
const val BACKUP_FORMAT_VERSION = 3

/**
 * 备份文件损坏、缺关键结构、字段类型错或含非法枚举值。
 *
 * 统一成可捕获的自定义异常，禁止把 [JSONException] 裸抛到 UI 层（用户只会看到
 * 一串英文堆栈）。[BackupCodec.decode] / [BackupCodec.summary] 的所有失败路径都收敛到它。
 */
class InvalidBackupException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * 备份由更高格式版本的应用写出，当前版本读不懂其字段布局。
 *
 * 遇到高版本必须**拒绝恢复**而不是「按已知字段猜着读」——猜读会静默丢掉新字段，
 * 用户以为恢复成功、账目却少了东西，比明确报错危险得多。
 */
class UnsupportedBackupVersionException(
    val foundVersion: Int,
    val supportedVersion: Int
) : Exception("备份格式版本 $foundVersion 高于当前支持的 $supportedVersion，请升级应用后再恢复")

/**
 * 备份里**唯一**随行的 SharedPreferences 数据（v3 起）：基金拆分 / 份额折算的簿记。
 *
 * 这些键不在 Room 7 表里，却是分红口径的输入：缺了折算日，TTM / 年度预计 / 收息进度
 * 会按前后相加的旧口径算，且全程无提示。所以破例把它们带进备份。
 *
 * 仍然**不**带入其它 prefs：抓取时间戳 / 失败退避 / 来源指纹 / 行情 as-of 等都是「本机
 * 何时抓过」的过程簿记，恢复到另一台设备上既不准也会被下一轮预取重建；显示偏好与
 * 凭据按 [BackupPayload] 的说明继续排除。
 *
 * @param splitDates 归一化 symbol → 折算日（yyyy-MM-dd），只含有记录的标的
 * @param splitFlags 归一化 symbol → true，只含置位过的标的；缺键即 false
 */
data class PrefsSection(
    val splitDates: Map<String, String> = emptyMap(),
    val splitFlags: Map<String, Boolean> = emptyMap()
) {
    val isEmpty: Boolean get() = splitDates.isEmpty() && splitFlags.isEmpty()
}

/**
 * 一次全量备份的完整内容：Room 7 张表的全部行 + 元信息 + 折算日簿记（v3 起）。
 *
 * 刻意**不含**显示偏好（含 annualDividendCache / 指纹等派生缓存）、币安 API 凭据
 * （绑本机 Android Keystore，跨设备必解不开）、日志与崩溃报告。恢复旧缓存只会显示错值，
 * 恢复凭据则是把一个解密不了的密文带过去，两者都不该进备份。
 */
data class BackupPayload(
    val formatVersion: Int = BACKUP_FORMAT_VERSION,
    val dbVersion: Int = 0,
    val exportedAt: Long = 0L,
    val assets: List<Asset> = emptyList(),
    val snapshots: List<AssetSnapshot> = emptyList(),
    val snapshotDetails: List<AssetSnapshotDetail> = emptyList(),
    val dividends: List<Dividend> = emptyList(),
    val transactions: List<Transaction> = emptyList(),
    val stockBasics: List<StockBasic> = emptyList(),
    val fundNavCaches: List<FundNavCache> = emptyList(),
    /** v3 起写入；v1/v2 旧备份解码后为空节（无折算日） */
    val prefs: PrefsSection = PrefsSection()
)

/** 只读解析出的备份摘要，供恢复前的二次确认框展示。不含任何账目明细。 */
data class BackupSummary(
    val formatVersion: Int = 0,
    val dbVersion: Int = 0,
    val exportedAt: Long = 0L,
    val assetCount: Int = 0,
    val snapshotCount: Int = 0,
    val snapshotDetailCount: Int = 0,
    val dividendCount: Int = 0,
    val transactionCount: Int = 0,
    val stockBasicCount: Int = 0,
    val fundNavCacheCount: Int = 0,
    /** 折算日条数（v1/v2 旧备份恒为 0） */
    val splitDateCount: Int = 0
)

/**
 * Room 7 张表 <-> UTF-8 JSON 的**纯 JVM** 编解码器。
 *
 * ## 为什么手写显式字段、不用反射 / Gson
 *
 * 实体字段会随版本增减，反射式序列化会把「当时恰好有的字段」全盘写出去，读回来再
 * 靠构造器默认值补，极易在旧备份上悄悄产生半份数据。这里每个字段逐一 put / get：
 * 写入端一眼能核对「到底备份了什么」，读取端对**未知字段忽略**、对**缺失字段安全回退**
 * （兼容旧格式），对**类型错 / 关键字段缺失**抛 [InvalidBackupException]。
 *
 * ## 数值精度与坏数据防御
 *
 * Double 一律走 `put(double)` / `getDouble` 一族（org.json 用 `Double.toString` 保 bit 级
 * 精度，项目内 DividendIncomeCacheVerifyTest 已坐实），不用 Float、不经过字符串手拼。
 * 可空字段写 `JSONObject.NULL`，读回 null；不会把 null 静默记成 0。
 *
 * NaN / Infinity 必须在写 JSON **之前**拦掉：org.json 的 `put(String, double)` 遇到非有限
 * 值会抛 `JSONException`，让整份备份导出失败（且异常是英文、用户看不懂）；解码侧同理，
 * `1e400` 会被 org.json 解析成 BigDecimal、`toDouble()` 变 Infinity 后静默写进 Room。
 * 另外主键（id / snapshotId / assetId）缺失不能回退 0 —— Room 会重分配自增 id，而明细的
 * snapshotId 仍是旧值，恢复出孤儿明细；故 decode 后校验主键必填与各表主键唯一。
 * 但外键「必填」不等于「指向现存父行」：snapshotId / assetId 刻意不校验引用一致性，
 * 因为现网库本身可能已有孤儿明细，强校验会把这类合法备份永久锁死在恢复阶段。
 *
 * 本 object 不依赖 Android Context、不碰 Room，可在 `testDebugUnitTest` 里直接跑。
 */
object BackupCodec {

    private const val KEY_FORMAT_VERSION = "formatVersion"
    private const val KEY_DB_VERSION = "dbVersion"
    private const val KEY_EXPORTED_AT = "exportedAt"
    private const val KEY_ASSETS = "assets"
    private const val KEY_SNAPSHOTS = "snapshots"
    private const val KEY_SNAPSHOT_DETAILS = "snapshotDetails"
    private const val KEY_DIVIDENDS = "dividends"
    private const val KEY_TRANSACTIONS = "transactions"
    private const val KEY_STOCK_BASICS = "stockBasics"
    private const val KEY_FUND_NAV_CACHES = "fundNavCaches"
    private const val KEY_PREFS = "prefs"
    private const val KEY_PREFS_SPLIT_DATES = "splitDates"
    private const val KEY_PREFS_SPLIT_FLAGS = "splitFlags"
    private const val TAG = "BackupCodec"

    /** 把 [payload] 编码成缩进 2 空格、UTF-8 可读的 JSON 文本。 */
    fun encode(payload: BackupPayload): String {
        // 在写任何 JSON 之前全量校验：org.json 的 put(double) 遇 NaN/Infinity 会抛
        // JSONException 让整份备份导出失败，且是英文异常。这里换成可读的中文自定义异常。
        requireFinitePayload(payload)
        val root = JSONObject()
        root.put(KEY_FORMAT_VERSION, payload.formatVersion)
        root.put(KEY_DB_VERSION, payload.dbVersion)
        root.put(KEY_EXPORTED_AT, payload.exportedAt)
        root.put(KEY_ASSETS, JSONArray().apply { payload.assets.forEach { put(encodeAsset(it)) } })
        root.put(KEY_SNAPSHOTS, JSONArray().apply { payload.snapshots.forEach { put(encodeSnapshot(it)) } })
        root.put(
            KEY_SNAPSHOT_DETAILS,
            JSONArray().apply { payload.snapshotDetails.forEach { put(encodeSnapshotDetail(it)) } }
        )
        root.put(KEY_DIVIDENDS, JSONArray().apply { payload.dividends.forEach { put(encodeDividend(it)) } })
        root.put(KEY_TRANSACTIONS, JSONArray().apply { payload.transactions.forEach { put(encodeTransaction(it)) } })
        root.put(KEY_STOCK_BASICS, JSONArray().apply { payload.stockBasics.forEach { put(encodeStockBasic(it)) } })
        root.put(KEY_FUND_NAV_CACHES, JSONArray().apply { payload.fundNavCaches.forEach { put(encodeFundNavCache(it)) } })
        // 无条件 put（空节也写）：与各表同口径——「导出端一定写了」是读取端判断
        // 「缺节 = 不是本版本导出的」的依据。
        root.put(KEY_PREFS, encodePrefs(payload.prefs))
        return root.toString(2)
    }

    /**
     * 流式编码：逐行写入 [out]，不构造整棵 JSON 树、不生成整份 JSON 字符串。
     *
     * 导出大备份时原来的 `encode(payload)` 会在实体列表之外再持有完整树 + 缩进字符串 +
     * UTF-8 字节数组（峰值约 3 倍 JSON 大小）；本方法每行只构造一个临时 JSONObject 并立即
     * 写盘，配合调用方的字节上限计数可把峰值降到「实体列表 + 单行 + 写缓冲」。
     */
    fun encodeTo(payload: BackupPayload, out: Writer) {
        requireFinitePayload(payload)
        out.write("{\n")
        out.write("  \"$KEY_FORMAT_VERSION\": ${payload.formatVersion},\n")
        out.write("  \"$KEY_DB_VERSION\": ${payload.dbVersion},\n")
        out.write("  \"$KEY_EXPORTED_AT\": ${payload.exportedAt},\n")
        writeTable(out, KEY_ASSETS, payload.assets, ::encodeAsset, hasFollowing = true)
        writeTable(out, KEY_SNAPSHOTS, payload.snapshots, ::encodeSnapshot, hasFollowing = true)
        writeTable(out, KEY_SNAPSHOT_DETAILS, payload.snapshotDetails, ::encodeSnapshotDetail, hasFollowing = true)
        writeTable(out, KEY_DIVIDENDS, payload.dividends, ::encodeDividend, hasFollowing = true)
        writeTable(out, KEY_TRANSACTIONS, payload.transactions, ::encodeTransaction, hasFollowing = true)
        writeTable(out, KEY_STOCK_BASICS, payload.stockBasics, ::encodeStockBasic, hasFollowing = true)
        writeTable(out, KEY_FUND_NAV_CACHES, payload.fundNavCaches, ::encodeFundNavCache, hasFollowing = true)
        // 折算日节体量很小（标的数 × 一个日期串），整节一次写出；与 encode 一样无条件 put
        out.write("  \"$KEY_PREFS\": ${encodePrefs(payload.prefs).toString()}\n")
        out.write("\n}\n")
    }

    private fun encodePrefs(prefs: PrefsSection): JSONObject = JSONObject().apply {
        val dates = JSONObject()
        prefs.splitDates.forEach { (symbol, date) -> dates.put(symbol, date) }
        put(KEY_PREFS_SPLIT_DATES, dates)
        val flags = JSONObject()
        prefs.splitFlags.forEach { (symbol, flagged) -> if (flagged) flags.put(symbol, true) }
        put(KEY_PREFS_SPLIT_FLAGS, flags)
    }

    private fun <T> writeTable(
        out: Writer,
        key: String,
        rows: List<T>,
        encode: (T) -> JSONObject,
        hasFollowing: Boolean
    ) {
        out.write("  \"$key\": [")
        if (rows.isNotEmpty()) {
            out.write("\n")
            rows.forEachIndexed { index, row ->
                if (index > 0) out.write(",\n")
                out.write("    ")
                // 每行只构造一个临时 JSONObject，写完即可回收（不积累整表树）
                out.write(encode(row).toString())
            }
            out.write("\n  ")
        }
        out.write("]")
        if (hasFollowing) out.write(",")
        out.write("\n")
    }

    /**
     * 只读解析摘要：不构造任何实体、不写库（本 object 根本没有数据库引用）。
     *
     * 仍复用 [parseRoot] 做格式版本与 JSON 合法性校验：坏文件在「读取备份」阶段就报错，
     * 不该让用户看到一个看似正常的确认框、点下去才失败。
     */
    fun summary(json: String): BackupSummary {
        // 流式扫描：逐行解析后立即丢弃，不持有整棵 JSONObject 树、不构造实体
        val scan = scanRootStreaming(json, rowConsumer = null)
        val header = parseHeaderFromScan(scan)
        // 缺表的备份必须在这一步就拒绝：用户还没点「确认恢复」，不该先看到一个
        // 正常的摘要框。这里报的错与 decode 完全一致，避免两阶段口径不一致。
        requireAllTables(scan)
        return BackupSummary(
            formatVersion = header.formatVersion,
            dbVersion = header.dbVersion,
            exportedAt = header.exportedAt,
            assetCount = scanCount(scan, KEY_ASSETS),
            snapshotCount = scanCount(scan, KEY_SNAPSHOTS),
            snapshotDetailCount = scanCount(scan, KEY_SNAPSHOT_DETAILS),
            dividendCount = scanCount(scan, KEY_DIVIDENDS),
            transactionCount = scanCount(scan, KEY_TRANSACTIONS),
            stockBasicCount = scanCount(scan, KEY_STOCK_BASICS),
            fundNavCacheCount = scanCount(scan, KEY_FUND_NAV_CACHES),
            // 折算日节是派生簿记：类型不对按 0 条计（decode 侧会告警并回退空节），不阻断摘要
            splitDateCount = countSplitDates(scan)
        )
    }

    /**
     * splitDates 条目的键合法性：非 blank（与 [BackupRestoreSanitizer.cleanSplitDates] 的
     * `!symbol.isBlank()` 同口径）。
     *
     * 必须与值校验一起作为 [decodePrefs] / [countSplitDates] 的**共享过滤条件**：
     * 两处口径一旦不同步，含一条非法条目的备份就会「确认框摘要条数 ≠ 恢复前 summaryOf 条数」，
     * hasSameIdentity 恒 false → 恢复死循环报「备份文件在确认期间发生变化」。
     */
    private fun isLegalSplitDateKey(key: String): Boolean = key.isNotBlank()

    /**
     * 折算日条数（scan 摘要侧）。
     *
     * 逐条遍历 splitDates 节并**复用 [decodePrefs] 同款过滤条件**（[isLegalSplitDateKey] +
     * 非字符串值丢弃 + 包级 [isValidIsoDate] 严格日历校验）再计数——不能直接
     * `.length()`：decode 侧会丢弃非法条目，含一条非法条目的文件两侧条数必然不等，
     * 恢复确认会恒报「备份文件在确认期间发生变化」。保持与原实现同款的宽容语义：
     * 节缺失 / 类型不对按 0 条计（decode 侧告警并回退空节），不阻断摘要。
     */
    private fun countSplitDates(scan: RootScan): Int {
        val section = scan.metadata[KEY_PREFS] as? JSONObject ?: return 0
        val dates = section.optJSONObject(KEY_PREFS_SPLIT_DATES) ?: return 0
        var count = 0
        for (key in dates.keys()) {
            val date = dates.opt(key) as? String
            // 与 decodePrefs 的逐条过滤完全同款（键非 blank + 字符串值 + 严格日历合法）
            if (isLegalSplitDateKey(key) && date != null && isValidIsoDate(date)) count++
        }
        return count
    }

    private fun scanCount(scan: RootScan, key: String): Int {
        scan.tableTypeErrors[key]?.let { actual ->
            throw InvalidBackupException("备份字段 $key 应为数组，实际 $actual")
        }
        return scan.tableCounts[key] ?: 0
    }

    /**
     * 从已解码的载荷**重算**摘要。
     *
     * 恢复前二次 decode 后用它和确认时缓存的摘要比对，识别「用户在确认框停留期间文件被替换」。
     * 纯函数、不读文件、不写库，可直接在 JVM 单测里钉死。
     */
    fun summaryOf(payload: BackupPayload): BackupSummary = BackupSummary(
        formatVersion = payload.formatVersion,
        dbVersion = payload.dbVersion,
        exportedAt = payload.exportedAt,
        assetCount = payload.assets.size,
        snapshotCount = payload.snapshots.size,
        snapshotDetailCount = payload.snapshotDetails.size,
        dividendCount = payload.dividends.size,
        transactionCount = payload.transactions.size,
        stockBasicCount = payload.stockBasics.size,
        fundNavCacheCount = payload.fundNavCaches.size,
        splitDateCount = payload.prefs.splitDates.size
    )

    /**
     * 比对「二次 decode 重算的摘要」与「确认时缓存的摘要」是否为同一份备份。
     *
     * 口径按 QA 规格钉死：exportedAt + formatVersion + 7 张表条数 + 折算日条数。dbVersion 只是
     * 排查元信息，同一份文件它必然一致，不纳入身份判定；各表条数覆盖「换了另一份备份但
     * 导出时间恰好相同」。
     */
    fun hasSameIdentity(payload: BackupPayload, cached: BackupSummary): Boolean {
        val now = summaryOf(payload)
        return now.formatVersion == cached.formatVersion &&
            now.exportedAt == cached.exportedAt &&
            now.assetCount == cached.assetCount &&
            now.snapshotCount == cached.snapshotCount &&
            now.snapshotDetailCount == cached.snapshotDetailCount &&
            now.dividendCount == cached.dividendCount &&
            now.transactionCount == cached.transactionCount &&
            now.stockBasicCount == cached.stockBasicCount &&
            now.fundNavCacheCount == cached.fundNavCacheCount &&
            now.splitDateCount == cached.splitDateCount
    }

    /** 把 JSON 文本完整解码成 [BackupPayload]；任何结构问题都抛可捕获的自定义异常。 */
    fun decode(json: String): BackupPayload {
        // 第 1 遍：流式语法/版本/表结构扫描（不构造整棵 JSON 树）
        val scan = scanRootStreaming(json, rowConsumer = null)
        val header = parseHeaderFromScan(scan)

        // 第 2 遍：逐行流式解码到实体列表（每行 JSONObject 解析完即丢弃）
        val assets = ArrayList<Asset>()
        val snapshots = ArrayList<AssetSnapshot>()
        val snapshotDetails = ArrayList<AssetSnapshotDetail>()
        val dividends = ArrayList<Dividend>()
        val transactions = ArrayList<Transaction>()
        val stockBasics = ArrayList<StockBasic>()
        val fundNavCaches = ArrayList<FundNavCache>()
        scanRootStreaming(json) { key, index, row ->
            try {
                when (key) {
                    KEY_ASSETS -> assets.add(decodeAsset(row))
                    KEY_SNAPSHOTS -> snapshots.add(decodeSnapshot(row))
                    KEY_SNAPSHOT_DETAILS -> snapshotDetails.add(decodeSnapshotDetail(row))
                    KEY_DIVIDENDS -> dividends.add(decodeDividend(row))
                    KEY_TRANSACTIONS -> transactions.add(decodeTransaction(row))
                    KEY_STOCK_BASICS -> stockBasics.add(decodeStockBasic(row))
                    KEY_FUND_NAV_CACHES -> fundNavCaches.add(decodeFundNavCache(row))
                }
            } catch (e: InvalidBackupException) {
                throw e
            } catch (e: JSONException) {
                throw InvalidBackupException("备份字段 $key 第 $index 项解析失败: ${e.message}", e)
            }
        }
        // 表类型错误（非数组）在行级错误之后、主键校验之前抛出（与旧 decode 顺序一致）
        REQUIRED_TABLES.forEach { (key, _) ->
            scan.tableTypeErrors[key]?.let { actual ->
                throw InvalidBackupException("备份字段 $key 应为数组，实际 $actual")
            }
        }
        val payload = BackupPayload(
            formatVersion = header.formatVersion,
            dbVersion = header.dbVersion,
            exportedAt = header.exportedAt,
            assets = assets,
            snapshots = snapshots,
            snapshotDetails = snapshotDetails,
            dividends = dividends,
            transactions = transactions,
            stockBasics = stockBasics,
            fundNavCaches = fundNavCaches,
            prefs = decodePrefs(scan, header.formatVersion)
        )
        validatePayload(payload)
        // 放在行级校验之后：字段错误仍优先报字段错误；但缺表一定在返回 payload 前拦掉。
        // 不这样做的后果是 [com.example.stockdiary.data.backup.BackupManager.restore]
        // 会把缺失的表演成空表，先清空再写 0 行，等于静默清库。
        requireAllTables(scan)
        return payload
    }

    /**
     * 解码顶层 `prefs` 节（v3 起）。
     *
     * 口径与 7 张表**刻意不同**：这里任何异常都**不拒绝整包恢复**，一律回退空节 + WARN。
     * 理由是代价不对称——折算日是可在下一轮抓取时重建的派生簿记（抓到拆分详情表就会重新
     * 记下），而拒收会让用户真正的资产、流水、分红全都恢复不了。缺了它最多是「折算口径
     * 待重建」（恢复侧另有 WARN 提示用户）。
     *
     * - formatVersion < 3：没有该节是旧版本的常态，静默回退空节、不告警；
     * - formatVersion >= 3 但缺节 / 节类型不对：按旧工具生成的文件处理，WARN 一条、不拒绝；
     * - 节内类型错的条目（非字符串键值 / 非布尔标记）：逐条丢弃并计数，不整节作废；
     * - 折算日日期用包级 [isValidIsoDate] 严格校验（形状 + 真实日历），与
     *   [BackupRestoreSanitizer.cleanSplitDates] 的恢复清洗同口径——否则
     *   `2026-02-30` 这类条目会被 decode 收下、恢复回填时又被清洗丢掉，
     *   「decode 收下条数 = 清洗后条数 = summaryOf 条数」三点不一致。
     *   保持 lenient 丢弃 + 计数、不拒包的既有语义。
     */
    private fun decodePrefs(scan: RootScan, formatVersion: Int): PrefsSection {
        val raw = scan.metadata[KEY_PREFS]
        if (raw == null || raw == JSONObject.NULL) {
            if (formatVersion >= 3) {
                AppLogger.w(
                    "备份（formatVersion=$formatVersion）缺少折算日节 prefs，按空节处理：旧工具生成的文件？" +
                        "恢复后折算口径待下次抓取重建",
                    TAG
                )
            }
            return PrefsSection()
        }
        val section = raw as? JSONObject
        if (section == null) {
            AppLogger.w(
                "备份折算日节 prefs 应为对象，实际 ${raw.javaClass.simpleName}；按空节处理，不拒绝恢复",
                TAG
            )
            return PrefsSection()
        }

        val rawDates = section.opt(KEY_PREFS_SPLIT_DATES)
        val dates = LinkedHashMap<String, String>()
        var dropped = 0
        if (rawDates is JSONObject) {
            for (key in rawDates.keys()) {
                val value = rawDates.opt(key)
                val date = value as? String
                // 与 [countSplitDates] 的逐条过滤完全同款（键非 blank + 字符串值 +
                // isValidIsoDate 严格日历合法），保证两侧条数永远同步
                if (!isLegalSplitDateKey(key) || date == null || !isValidIsoDate(date)) {
                    dropped++
                } else {
                    dates[key] = date
                }
            }
        } else if (rawDates != null) {
            AppLogger.w(
                "备份折算日节 splitDates 应为对象，实际 ${rawDates.javaClass.simpleName}；按空处理",
                TAG
            )
        }

        val rawFlags = section.opt(KEY_PREFS_SPLIT_FLAGS)
        val flags = LinkedHashMap<String, Boolean>()
        if (rawFlags is JSONObject) {
            for (key in rawFlags.keys()) {
                val flagged = rawFlags.opt(key)
                if (key.isBlank() || flagged !is Boolean) {
                    dropped++
                } else if (flagged) {
                    // 只保留 true：false 与缺键对 hasSplit 等价
                    flags[key] = true
                }
            }
        } else if (rawFlags != null) {
            AppLogger.w(
                "备份折算日节 splitFlags 应为对象，实际 ${rawFlags.javaClass.simpleName}；按空处理",
                TAG
            )
        }
        if (dropped > 0) {
            AppLogger.w("备份折算日节含 $dropped 条类型错误的条目，已逐条丢弃（不拒绝恢复）", TAG)
        }
        return PrefsSection(splitDates = dates, splitFlags = flags)
    }

    /**
     * decode 后的跨表一致性校验（B8-5）：各表主键唯一。
     *
     * 主键重复会让 Room 的 REPLACE/Upsert 静默吞行，必须在**事务外**拦掉，绝不写库。
     *
     * `snapshotId` / `assetId` 刻意都不校验「外键是否指向现存父行」（与 assetId 原口径一致）：
     * 现网库本就可能已有孤儿明细——createSnapshot 同日覆盖只删快照不删明细、去重同理，
     * 且恢复自身写回明细后下一份备份还会持续造孤儿。强制校验会让这些用户导出成功、
     * 确认框正常，点恢复却被拒、零写库且反复重试无解，等于把合法备份永久锁死。
     * 两个外键的**必填**（非缺失 / 类型正确）由 `decodeSnapshotDetail` 的 `requiredLong` 保证，
     * 每条明细的 id 唯一由上方 `assertUniqueKeys` 保证；这里只放弃跨表引用这一条约束。
     */
    private fun validatePayload(payload: BackupPayload) {
        assertUniqueKeys("assets.id", payload.assets.map { it.id })
        assertUniqueKeys("asset_snapshots.id", payload.snapshots.map { it.id })
        assertUniqueKeys("asset_snapshot_details.id", payload.snapshotDetails.map { it.id })
        assertUniqueKeys("dividend.id", payload.dividends.map { it.id })
        assertUniqueKeys("transactions.id", payload.transactions.map { it.id })
        assertUniqueKeys("stock_basic.code", payload.stockBasics.map { it.code })
        assertUniqueKeys("fund_nav_cache.code", payload.fundNavCaches.map { it.code })
        // dividend 除了主键，还有一条**业务唯一键**（v19 起扩容为
        // UNIQUE(symbol,date,amount,payDate,isManual)）：同一天同一标的允许存在多笔
        // 金额/发放日/来源不同的分红，但完全相同的行仍会被 DividendDao.insertAll 的 REPLACE
        // 静默吃掉一行。与「主键重复必须拒绝」同口径：在事务外拦掉，绝不写库。
        assertUniqueKeys(
            "dividend.(symbol,date,amount,payDate,isManual)",
            payload.dividends.map {
                listOf(it.symbol, it.date, it.amount, it.payDate, it.isManual)
            }
        )
    }

    private fun <T> assertUniqueKeys(table: String, keys: List<T>) {
        if (keys.size == keys.toSet().size) return
        val duplicate = keys.groupBy { it }.entries.first { it.value.size > 1 }.key
        throw InvalidBackupException("备份表 $table 存在重复主键：$duplicate")
    }

    /** 导出前全量校验 Double：任何 NaN/Infinity 都在写 JSON 之前变成可读的中文异常。 */
    private fun requireFinitePayload(payload: BackupPayload) {
        payload.assets.forEach {
            requireFinite("assets.balance", it.balance)
            requireFinite("assets.purchasePrice", it.purchasePrice)
            requireFinite("assets.currentPrice", it.currentPrice)
            requireFinite("assets.interestRate", it.interestRate)
            requireFinite("assets.millionCopiesIncome", it.millionCopiesIncome)
        }
        payload.snapshots.forEach {
            requireFinite("snapshots.totalAssets", it.totalAssets)
            requireFinite("snapshots.totalLiabilities", it.totalLiabilities)
            requireFinite("snapshots.netAssets", it.netAssets)
            requireFinite("snapshots.totalCost", it.totalCost)
            requireFinite("snapshots.totalProfit", it.totalProfit)
            requireFinite("snapshots.yieldRate", it.yieldRate)
            requireFinite("snapshots.stockValue", it.stockValue)
            requireFinite("snapshots.fundValue", it.fundValue)
            requireFinite("snapshots.cryptoValue", it.cryptoValue)
            requireFinite("snapshots.bankDepositValue", it.bankDepositValue)
            requireFinite("snapshots.stockCost", it.stockCost)
            requireFinite("snapshots.fundCost", it.fundCost)
            requireFinite("snapshots.cryptoCost", it.cryptoCost)
            requireFinite("snapshots.bankDepositCost", it.bankDepositCost)
            requireFinite("snapshots.exchangeRate", it.exchangeRate)
        }
        payload.snapshotDetails.forEach {
            requireFinite("snapshotDetails.balance", it.balance)
            requireFinite("snapshotDetails.price", it.price)
            requireFinite("snapshotDetails.totalValue", it.totalValue)
            requireFinite("snapshotDetails.cost", it.cost)
            requireFinite("snapshotDetails.profit", it.profit)
            requireFinite("snapshotDetails.yieldRate", it.yieldRate)
        }
        payload.dividends.forEach { requireFinite("dividends.amount", it.amount) }
        payload.transactions.forEach {
            requireFinite("transactions.quantity", it.quantity)
            requireFinite("transactions.price", it.price)
            requireFinite("transactions.fee", it.fee)
        }
        payload.fundNavCaches.forEach {
            requireFinite("fundNavCaches.nav", it.nav)
            requireFinite("fundNavCaches.changePercent", it.changePercent)
            requireFinite("fundNavCaches.millionCopiesIncome", it.millionCopiesIncome)
        }
    }

    private fun requireFinite(field: String, value: Double?) {
        if (value != null && (value.isNaN() || value.isInfinite())) {
            throw InvalidBackupException("备份含非有限数值（NaN/Infinity）：$field，无法导出")
        }
    }

    // ---------------------------------------------------------------------
    // 写入端：每个字段显式列出，顺序与实体声明一致，便于逐列核对
    // ---------------------------------------------------------------------

    private fun encodeAsset(a: Asset): JSONObject = JSONObject().apply {
        put("id", a.id)
        put("name", a.name)
        put("type", a.type.name)
        putStringOrNull("symbol", a.symbol)
        put("account", a.account)
        put("balance", a.balance)
        put("purchasePrice", a.purchasePrice)
        putDoubleOrNull("currentPrice", a.currentPrice)
        put("currency", a.currency)
        put("lastSyncTime", a.lastSyncTime)
        put("lastUpdateTime", a.lastUpdateTime)
        putStringOrNull("notes", a.notes)
        putDoubleOrNull("interestRate", a.interestRate)
        putStringOrNull("dueDate", a.dueDate)
        putDoubleOrNull("millionCopiesIncome", a.millionCopiesIncome)
        put("isEarnLocked", a.isEarnLocked)
    }

    private fun encodeSnapshot(s: AssetSnapshot): JSONObject = JSONObject().apply {
        put("id", s.id)
        put("timestamp", s.timestamp)
        put("date", s.date)
        put("totalAssets", s.totalAssets)
        put("totalLiabilities", s.totalLiabilities)
        put("netAssets", s.netAssets)
        put("totalCost", s.totalCost)
        put("totalProfit", s.totalProfit)
        put("yieldRate", s.yieldRate)
        put("stockValue", s.stockValue)
        put("fundValue", s.fundValue)
        put("cryptoValue", s.cryptoValue)
        put("bankDepositValue", s.bankDepositValue)
        put("stockCost", s.stockCost)
        put("fundCost", s.fundCost)
        put("cryptoCost", s.cryptoCost)
        put("bankDepositCost", s.bankDepositCost)
        putDoubleOrNull("exchangeRate", s.exchangeRate)
    }

    private fun encodeSnapshotDetail(d: AssetSnapshotDetail): JSONObject = JSONObject().apply {
        put("id", d.id)
        put("snapshotId", d.snapshotId)
        put("assetId", d.assetId)
        put("assetName", d.assetName)
        put("assetType", d.assetType.name)
        put("balance", d.balance)
        put("price", d.price)
        put("totalValue", d.totalValue)
        put("cost", d.cost)
        put("profit", d.profit)
        put("yieldRate", d.yieldRate)
    }

    private fun encodeDividend(d: Dividend): JSONObject = JSONObject().apply {
        put("id", d.id)
        put("symbol", d.symbol)
        put("name", d.name)
        put("amount", d.amount)
        put("date", d.date)
        putStringOrNull("payDate", d.payDate)
        put("isManual", d.isManual)
    }

    private fun encodeTransaction(t: Transaction): JSONObject = JSONObject().apply {
        put("id", t.id)
        put("symbol", t.symbol)
        put("name", t.name)
        put("type", t.type)
        put("quantity", t.quantity)
        put("price", t.price)
        put("date", t.date)
        put("fee", t.fee)
    }

    private fun encodeStockBasic(s: StockBasic): JSONObject = JSONObject().apply {
        put("code", s.code)
        put("name", s.name)
        put("market", s.market)
        putStringOrNull("listDate", s.listDate)
        put("isETF", s.isETF)
    }

    private fun encodeFundNavCache(f: FundNavCache): JSONObject = JSONObject().apply {
        put("code", f.code)
        put("name", f.name)
        put("nav", f.nav)
        putDoubleOrNull("changePercent", f.changePercent)
        put("navDate", f.navDate)
        putDoubleOrNull("millionCopiesIncome", f.millionCopiesIncome)
        put("fetchedAt", f.fetchedAt)
    }

    private fun JSONObject.putStringOrNull(key: String, value: String?) {
        if (value == null) put(key, JSONObject.NULL) else put(key, value)
    }

    private fun JSONObject.putDoubleOrNull(key: String, value: Double?) {
        if (value == null) {
            put(key, JSONObject.NULL)
        } else {
            requireFinite(key, value)
            put(key, value)
        }
    }

    // ---------------------------------------------------------------------
    // 读取端：可空/可选字段缺失安全回退，必填字段缺失或类型错抛 InvalidBackupException
    // ---------------------------------------------------------------------

    /** 取原始值；缺失或显式 null 统一返回 null，交给各 field helper 决定回退还是报错。 */
    private fun JSONObject.raw(key: String): Any? =
        if (!has(key) || isNull(key)) null else get(key)

    private fun JSONObject.requiredString(key: String): String {
        val value = raw(key) ?: throw InvalidBackupException("备份缺少必填字段 $key")
        return value as? String
            ?: throw InvalidBackupException("备份字段 $key 应为字符串，实际 ${value.javaClass.simpleName}")
    }

    /** 可空字符串：缺失/null 回退 null；类型错不静默吞。 */
    private fun JSONObject.optionalString(key: String): String? {
        val value = raw(key) ?: return null
        return value as? String
            ?: throw InvalidBackupException("备份字段 $key 应为字符串或 null，实际 ${value.javaClass.simpleName}")
    }

    private fun JSONObject.longField(key: String, default: Long = 0L): Long {
        val value = raw(key) ?: return default
        val number = value as? Number
            ?: throw InvalidBackupException("备份字段 $key 应为整数，实际 ${value.javaClass.simpleName}")
        val asDouble = number.toDouble()
        if (asDouble.isNaN() || asDouble.isInfinite()) {
            throw InvalidBackupException("备份字段 $key 含非有限数值：$value")
        }
        return number.toLong()
    }

    /**
     * 整型严格解析：`1.9` 不能截成 1 放行，`1e400` 不能变成 Infinity 再截断。
     * org.json 把超范围数字解析成 BigDecimal，先转 double 判有限与无小数，再转 Int。
     */
    private fun strictInt(key: String, value: Any): Int {
        if (value !is Number) {
            throw InvalidBackupException("备份字段 $key 应为整数，实际 ${value.javaClass.simpleName}")
        }
        val asDouble = value.toDouble()
        if (asDouble.isNaN() || asDouble.isInfinite() ||
            asDouble != asDouble.toLong().toDouble() ||
            asDouble < Int.MIN_VALUE.toDouble() || asDouble > Int.MAX_VALUE.toDouble()
        ) {
            throw InvalidBackupException("备份字段 $key 应为 32 位整数，实际 $value")
        }
        return value.toInt()
    }

    private fun JSONObject.doubleField(key: String, default: Double = 0.0): Double {
        val value = raw(key) ?: return default
        val number = value as? Number
            ?: throw InvalidBackupException("备份字段 $key 应为数字，实际 ${value.javaClass.simpleName}")
        val result = number.toDouble()
        if (result.isNaN() || result.isInfinite()) {
            throw InvalidBackupException("备份字段 $key 含非有限数值：$value")
        }
        return result
    }

    /**
     * 必填的数值字段：缺失或显式 null 一律拒绝，**绝不**回退 0。
     *
     * 回退 0 是静默错数：资产 `balance` 缺失会让持仓市值归零、`purchasePrice` 缺失会让
     * 成本与盈亏全错，而恢复过程一路「成功」，用户拿到一份看起来完整、钱数不对的库。
     *
     * 为什么可以要求必填（向后兼容依据，见 [decodeAsset] 的说明）：
     * [encodeAsset] 对这三个字段是**无条件** `put`，而 `BACKUP_FORMAT_VERSION` 自引入
     * 备份起始终 >= 1（当前为 3，[parseHeaderFromScan] 只拒绝 >3 与 <1），所以本 App 任何一版导出的备份都必然
     * 带着它们。缺字段的文件不是本 App 导出的，拒绝才是正确反应。
     */
    private fun JSONObject.requiredDouble(key: String): Double {
        raw(key) ?: throw InvalidBackupException("备份缺少必填字段 $key")
        return doubleField(key)
    }

    private fun JSONObject.optionalDouble(key: String): Double? {
        val value = raw(key) ?: return null
        val number = value as? Number
            ?: throw InvalidBackupException("备份字段 $key 应为数字或 null，实际 ${value.javaClass.simpleName}")
        val result = number.toDouble()
        if (result.isNaN() || result.isInfinite()) {
            throw InvalidBackupException("备份字段 $key 含非有限数值：$value")
        }
        return result
    }

    /**
     * 必填 Long 主键 / 外键（B8-4）。
     *
     * 缺 id 若静默回退 0，Room 会重分配自增 id，而明细里的 snapshotId / assetId 仍是旧值，
     * 恢复完得到一批永远查不出来的孤儿明细。宁可拒绝恢复，也不能写半份数据。
     */
    private fun JSONObject.requiredLong(key: String): Long {
        val value = raw(key) ?: throw InvalidBackupException("备份缺少必填字段 $key（主键/外键不可省略）")
        val number = value as? Number
            ?: throw InvalidBackupException("备份字段 $key 应为整数，实际 ${value.javaClass.simpleName}")
        val asDouble = number.toDouble()
        if (asDouble.isNaN() || asDouble.isInfinite() || asDouble != asDouble.toLong().toDouble()) {
            throw InvalidBackupException("备份字段 $key 应为整数，实际 $value")
        }
        return number.toLong()
    }

    /** 必填 Int 主键（dividend.id 是 Int）。 */
    private fun JSONObject.requiredInt(key: String): Int {
        val value = requiredLong(key)
        if (value < Int.MIN_VALUE || value > Int.MAX_VALUE) {
            throw InvalidBackupException("备份字段 $key 超出 32 位整数范围：$value")
        }
        return value.toInt()
    }

    private fun JSONObject.boolField(key: String, default: Boolean = false): Boolean {
        val value = raw(key) ?: return default
        return value as? Boolean
            ?: throw InvalidBackupException("备份字段 $key 应为布尔值，实际 ${value.javaClass.simpleName}")
    }

    /** AssetType 存的是枚举名（与 Room Converters 一致）。未知枚举名视为文件损坏，不回退 STOCK。 */
    private fun JSONObject.assetTypeField(key: String): AssetType {
        val name = requiredString(key)
        return try {
            AssetType.valueOf(name)
        } catch (e: IllegalArgumentException) {
            throw InvalidBackupException("备份含未知资产类型 '$name'", e)
        }
    }

    private data class RootScan(
        val metadata: Map<String, Any?>,
        val tableCounts: Map<String, Int>,
        val tableTypeErrors: Map<String, String>,
        val presentTables: Set<String>
    )

    private data class RootHeader(
        val formatVersion: Int,
        val dbVersion: Int,
        val exportedAt: Long
    )

    private val TABLE_KEYS = setOf(
        KEY_ASSETS,
        KEY_SNAPSHOTS,
        KEY_SNAPSHOT_DETAILS,
        KEY_DIVIDENDS,
        KEY_TRANSACTIONS,
        KEY_STOCK_BASICS,
        KEY_FUND_NAV_CACHES
    )

    /**
     * 流式扫描根对象（替代整树 `JSONObject(json)`）：逐行 `nextValue()` 后立即丢弃，
     * 峰值内存只与单行大小相关，不随备份体积线性膨胀。
     *
     * @param rowConsumer 为 null 时仅校验语法/统计各表行数（summary 路径）；非 null 时逐行回调解码
     */
    private fun scanRootStreaming(
        json: String,
        rowConsumer: ((String, Int, JSONObject) -> Unit)?
    ): RootScan {
        val tokener = JSONTokener(json)
        try {
            val first = tokener.nextClean()
            if (first != '{') {
                throw InvalidBackupException("备份文件不是合法的 JSON：根节点不是对象")
            }
            val metadata = HashMap<String, Any?>()
            val counts = LinkedHashMap<String, Int>()
            val typeErrors = HashMap<String, String>()
            val present = HashSet<String>()
            while (true) {
                val c = tokener.nextClean()
                if (c == '}') break
                if (c == ',') continue
                if (c == '\u0000') throw JSONException("Unterminated object")
                if (c != '"' && c != '\'') throw JSONException("Expected key got '$c'")
                tokener.back()
                val key = tokener.nextValue() as? String ?: throw JSONException("Expected key string")
                if (tokener.nextClean() != ':') throw JSONException("Expected ':' after key")
                if (key in TABLE_KEYS) {
                    val start = tokener.nextClean()
                    if (start == '[') {
                        present.add(key)
                        counts[key] = streamArray(tokener, key, rowConsumer)
                    } else {
                        tokener.back()
                        val value = tokener.nextValue()
                        if (value == null || value == JSONObject.NULL) {
                            // null 视为缺表（与旧 root.isNull 判定一致，由 requireAllTables 拒绝）
                        } else {
                            present.add(key)
                            typeErrors[key] = value.javaClass.simpleName
                        }
                    }
                } else {
                    val value = tokener.nextValue()
                    metadata[key] = if (value == null || value == JSONObject.NULL) null else value
                }
            }
            return RootScan(metadata, counts, typeErrors, present)
        } catch (e: InvalidBackupException) {
            throw e
        } catch (e: JSONException) {
            throw InvalidBackupException("备份文件不是合法的 JSON：${e.message}", e)
        } catch (e: Exception) {
            throw InvalidBackupException("备份文件不是合法的 JSON：${e.message}", e)
        }
    }

    private fun streamArray(
        tokener: JSONTokener,
        key: String,
        rowConsumer: ((String, Int, JSONObject) -> Unit)?
    ): Int {
        var count = 0
        while (true) {
            val c = tokener.nextClean()
            if (c == ']') return count
            if (c == ',') continue
            if (c == '\u0000') throw JSONException("Unterminated array")
            tokener.back()
            val value = tokener.nextValue()
            if (rowConsumer != null) {
                val row = value as? JSONObject
                    ?: throw InvalidBackupException("备份字段 $key 第 $count 项不是 JSON 对象")
                rowConsumer(key, count, row)
            }
            count++
        }
    }

    /**
     * 解析扫描到的根元信息并校验格式版本。
     *
     * 版本检查刻意放在最前：高版本备份即使其余字段也坏了，也应报「请升级应用」而不是
     * 一堆看不懂的字段错误。formatVersion 是唯一必填的顶层字段（它是判断「这是不是本 App
     * 的备份文件」的最低门槛）；元信息允许缺失回退，但 7 张表数组**不允许缺失**——
     * 缺失会被 [requireAllTables] 拒绝，绝不能当成空表去覆盖现有数据。
     */
    private fun parseHeaderFromScan(scan: RootScan): RootHeader {
        val rawFormatVersion = scan.metadata[KEY_FORMAT_VERSION]
            ?: throw InvalidBackupException("备份缺少关键字段 formatVersion，无法确认格式版本")
        // 必须严格整型：1.9 不能截成 1 放行，1e400 不能变成 Infinity 再截断
        val formatVersion = strictInt(KEY_FORMAT_VERSION, rawFormatVersion)
        if (formatVersion > BACKUP_FORMAT_VERSION) {
            throw UnsupportedBackupVersionException(formatVersion, BACKUP_FORMAT_VERSION)
        }
        if (formatVersion < 1) {
            throw InvalidBackupException("备份格式版本非法：$formatVersion")
        }
        val dbVersion = scan.metadata[KEY_DB_VERSION]?.let { strictInt(KEY_DB_VERSION, it) } ?: 0
        val exportedAt = scan.metadata[KEY_EXPORTED_AT]?.let { longValue(KEY_EXPORTED_AT, it) } ?: 0L
        return RootHeader(formatVersion = formatVersion, dbVersion = dbVersion, exportedAt = exportedAt)
    }

    private fun longValue(key: String, value: Any): Long {
        val number = value as? Number
            ?: throw InvalidBackupException("备份字段 $key 应为整数，实际 ${value.javaClass.simpleName}")
        val asDouble = number.toDouble()
        if (asDouble.isNaN() || asDouble.isInfinite()) {
            throw InvalidBackupException("备份字段 $key 含非有限数值：$value")
        }
        return number.toLong()
    }

    /** 7 张表在备份里的键与用户可读名称，用于「缺表」时的明确报错。 */
    private val REQUIRED_TABLES = listOf(
        KEY_ASSETS to "资产",
        KEY_SNAPSHOTS to "历史快照",
        KEY_SNAPSHOT_DETAILS to "快照明细",
        KEY_DIVIDENDS to "分红记录",
        KEY_TRANSACTIONS to "交易记录",
        KEY_STOCK_BASICS to "股票基础信息",
        KEY_FUND_NAV_CACHES to "基金净值缓存"
    )

    /**
     * formatVersion >= 1 的备份必须包含全部 7 张表数组。
     *
     * 缺表在旧实现里会被 [decodeRows] 当成空表，随后 [com.example.stockdiary.data.backup.BackupManager.restore]
     * 先清空再写入 0 行——文件被手改、传输截断或格式演进时就会静默清库。这里在
     * **解析阶段**直接拒绝，并指名缺哪张表，让用户能判断是文件不完整还是选错了文件。
     *
     * 兼容性：只约束「表键是否存在」，不要求表有内容——合法的空库备份（7 个空数组）
     * 仍可正常恢复；formatVersion 缺失或 <1 的文件由 [parseRoot] 更早拒绝。
     */
    private fun requireAllTables(scan: RootScan) {
        val missing = REQUIRED_TABLES
            .filter { (key, _) -> key !in scan.presentTables }
            .map { (key, name) -> "「$name」($key)" }
        if (missing.isNotEmpty()) {
            throw InvalidBackupException(
                "备份文件缺少数据表：${missing.joinToString("、")}。" +
                    "为避免清空现有数据，已拒绝恢复；请选择完整的备份文件。"
            )
        }
    }

    // ---------------------------------------------------------------------
    // 逐表解码
    // ---------------------------------------------------------------------

    /**
     * 解码一条资产。
     *
     * `balance` / `purchasePrice` / `currency` 是**必填**（[requiredDouble] / [requiredString]），
     * 不是「缺失按 0 / CNY 兜底」。兜底的后果全是静默错数：
     *
     * - `balance` 缺失 → 这条资产的持仓市值直接归零（资产总数、净资产、年化收益一起变小）；
     * - `purchasePrice` 缺失 → 成本与盈亏全错；
     * - `currency` 缺失 → 外币按 1:1 人民币汇总（`ExchangeRateManager` 明确拒绝这种
     *   静默兜底），美元/港币持仓被凭空放大或缩小一个汇率倍数。
     *
     * 向后兼容的依据（不是猜的，可逐条核对）：
     * 1. [encodeAsset] 对这三个字段是**无条件** `put`（没有 `if`，也没有 `putXxxOrNull`）；
     * 2. `BACKUP_FORMAT_VERSION` 自备份功能引入起始终 >= 1（当前为 3，[parseHeaderFromScan] 接受 v1/v2/v3、
     *    拒绝 `>3` 与 `<1`（非法）及缺失），所以能走到本函数的文件必然是 v1、v2 或 v3；
     * 3. 所有版本的编码器只有 [encodeAsset] 这一处（导出侧只此一条写 JSON 的路径）。
     *
     * 因此「v1 但缺这三个字段」的文件不可能由本 App 导出 → 拒绝并指名缺哪个字段，
     * 比塞 0 进去让用户拿到一份钱数不对的库要好。
     */
    private fun decodeAsset(o: JSONObject): Asset = Asset(
        id = o.requiredLong("id"),
        name = o.requiredString("name"),
        type = o.assetTypeField("type"),
        symbol = o.optionalString("symbol"),
        account = o.requiredString("account"),
        balance = o.requiredDouble("balance"),
        purchasePrice = o.requiredDouble("purchasePrice"),
        currentPrice = o.optionalDouble("currentPrice"),
        currency = o.requiredString("currency"),
        lastSyncTime = o.longField("lastSyncTime"),
        lastUpdateTime = o.longField("lastUpdateTime"),
        notes = o.optionalString("notes"),
        interestRate = o.optionalDouble("interestRate"),
        dueDate = o.optionalString("dueDate"),
        millionCopiesIncome = o.optionalDouble("millionCopiesIncome"),
        isEarnLocked = o.boolField("isEarnLocked")
    )

    /**
     * 解码一条历史快照。
     *
     * `totalAssets` / `totalLiabilities` / `netAssets` 是**必填**（[requiredDouble]），
     * 不是「缺失按 0 兜底」。这三个字段就是历史曲线本身：缺 `netAssets` 会让该日净资产
     * 变成 0，恢复后整段净值曲线归零、区间收益/最大回撤/年化全是垃圾，而恢复过程一路
     * 「成功」，用户以为数据都在。与 [decodeAsset] 的 balance/purchasePrice 同一口径：
     * 宁可拒绝恢复（提示备份文件损坏），也不要塞 0 进去让用户拿到一份钱数不对的库。
     *
     * 其余字段**保持宽容**（[doubleField] 缺失回退 0），理由分两类：
     * 1. 分类小计（`stockValue` / `fundValue` / `cryptoValue` / `bankDepositValue` 及对应的
     *    `*Cost`）：**注意，这不是「老备份可能没有」**——[encodeSnapshot] 自备份功能首版
     *    （`d3825c4`）起就无条件 `put` 了全部 17 个字段（没有 `if`、也没有 `putDoubleOrNull`），
     *    而 `BACKUP_FORMAT_VERSION` 当前已是 3 且 [parseHeaderFromScan] 拒绝 `>3` / `<1`，
     *    v1/v2/v3 的 [encodeSnapshot] 都无条件 put 这 17 个字段（v2 起多一个可选的 exchangeRate），
     *    所以本 App 任何一版导出的备份都必然带着它们；缺字段的文件不是本 App 导出的。
     *    这里保持宽容是**取舍而非兼容包袱**：能改变用户钱数的三个合计字段
     *    （`totalAssets` / `totalLiabilities` / `netAssets`）已经必填，历史曲线、区间收益、
     *    最大回撤都是从那三个字段算的；切片字段只在「按类型占比」的饼图上展示，
     *    缺失按 0 处理不会改变任何金额合计。反过来，把它改必填只会让「文件里少一个
     *    不参与计算的字段」升级成整包拒绝恢复，代价大于收益。
     * 2. `totalCost` / `totalProfit` / `yieldRate`：实体注释已写明是历史遗留列
     *    （见 [AssetSnapshot]），界面不再展示、也不参与历史曲线的金额计算。
     *
     * 一句话：**能改变用户钱数的三个合计字段必填，切片与遗留字段按「缺失=当时为 0」处理。**
     * 后半句的「当时为 0」只是**回退值**，不要误读成「老版本导不出这个字段」——后者是错的。
     */
    private fun decodeSnapshot(o: JSONObject): AssetSnapshot = AssetSnapshot(
        id = o.requiredLong("id"),
        timestamp = o.longField("timestamp"),
        date = o.requiredString("date"),
        totalAssets = o.requiredDouble("totalAssets"),
        totalLiabilities = o.requiredDouble("totalLiabilities"),
        netAssets = o.requiredDouble("netAssets"),
        totalCost = o.doubleField("totalCost"),
        totalProfit = o.doubleField("totalProfit"),
        yieldRate = o.doubleField("yieldRate"),
        stockValue = o.doubleField("stockValue"),
        fundValue = o.doubleField("fundValue"),
        cryptoValue = o.doubleField("cryptoValue"),
        bankDepositValue = o.doubleField("bankDepositValue"),
        stockCost = o.doubleField("stockCost"),
        fundCost = o.doubleField("fundCost"),
        cryptoCost = o.doubleField("cryptoCost"),
        bankDepositCost = o.doubleField("bankDepositCost"),
        // v19 新增字段：旧备份（formatVersion=1）没有该键 → null，不得按 0 回填。
        exchangeRate = o.optionalDouble("exchangeRate")
    )

    /**
     * 解码一条快照明细。
     *
     * `balance` / `price` / `totalValue` 必填（理由同 [decodeSnapshot]）：这三个字段决定了
     * 这条明细「值多少钱」，缺任一都只能按 0 计——市值 0 的明细行与「这只票当天真的清零了」
     * 完全同形，用户在快照明细里看不出差别。
     *
     * `cost` / `profit` / `yieldRate` 保持宽容：它们是遗留的成本/收益率列（[AssetSnapshotDetail]），
     * 与 [decodeSnapshot] 的遗留字段同口径，缺失按 0 处理不影响任何金额合计。
     */
    private fun decodeSnapshotDetail(o: JSONObject): AssetSnapshotDetail = AssetSnapshotDetail(
        id = o.requiredLong("id"),
        snapshotId = o.requiredLong("snapshotId"),
        assetId = o.requiredLong("assetId"),
        assetName = o.requiredString("assetName"),
        assetType = o.assetTypeField("assetType"),
        balance = o.requiredDouble("balance"),
        price = o.requiredDouble("price"),
        totalValue = o.requiredDouble("totalValue"),
        cost = o.doubleField("cost"),
        profit = o.doubleField("profit"),
        yieldRate = o.doubleField("yieldRate")
    )

    /**
     * 解码一条分红记录。
     *
     * `amount` 是**必填**（[requiredDouble]）：它就是分红收入本身，缺失回退 0 会让这笔收入
     * 凭空消失——收息进度、累计分红、年化收益一起少算，而恢复过程一路「成功」，
     * 用户在界面上看不出任何差别。
     *
     * 向后兼容依据与 [decodeAsset] 是同一套链（已逐条核对）：
     * 1. [encodeDividend] 对 `amount` 是**无条件** `put`（没有 `if`，也没有 `putDoubleOrNull`）；
     * 2. `BACKUP_FORMAT_VERSION` 自备份功能引入起始终 >= 1（当前为 3，[parseHeaderFromScan] 接受 v1/v2/v3、
     *    拒绝 `>3` 与 `<1` / 缺失）；
     * 3. 所有版本的编码器只有 [encodeDividend] 一处（导出侧只此一条写 JSON 的路径）。
     * 补充证据：BackupCodec.kt 的**全部历史版本**（首版 `d3825c4` 起，逐版核对过）都是无条件
     * `put("amount", d.amount)`，没有任何一版漏过它——「v1 但缺 amount」不可能由本 App 导出。
     * （刻意不写死版本数：`git log --oneline -- app/src/main/java/com/example/stockdiary/data/backup/BackupCodec.kt`
     * 自己数即可；写死的数字每多一个提交就失真一次，本条注释已经因此错过一次。
     * 注意别和 `app/schemas/` 下的 schema json 混起来——那里现在是 7 个（1/2/3/4/16/17/18），
     * 说的是数据库版本；本条说的是**本文件的提交版本数**，两件事。）
     */
    private fun decodeDividend(o: JSONObject): Dividend = Dividend(
        id = o.requiredInt("id"),
        symbol = o.requiredString("symbol"),
        name = o.requiredString("name"),
        amount = o.requiredDouble("amount"),
        date = o.requiredString("date"),
        payDate = o.optionalString("payDate"),
        isManual = o.boolField("isManual")
    )

    /**
     * 解码一条交易流水。
     *
     * `quantity` / `price` 是**必填**（[requiredDouble]）。缺失回退 0 的后果是三重错：
     * - **成本算错**：0 价买入让成本变 0，盈亏直接变成全额浮盈；
     * - **去重键全错**：去重键是 `symbol|type|quantity|price|date`（与
     *   [com.example.stockdiary.database.TransactionDao.findDuplicate] 同一口径），
     *   0 值键与任何真实流水都不匹配，同一条记录之后会被当成新记录重复导入；
     * - **污染持仓回放**：0 量 0 价的行被 `BrokerageImportService.applyBuy` 读到，
     *   会把它记成一笔 0 成本持仓。
     *
     * 向后兼容依据同 [decodeDividend] / [decodeAsset]：[encodeTransaction] 对这两个字段
     * 无条件 `put`、`BACKUP_FORMAT_VERSION` 当前为 3（v1/v2/v3 均支持）、编码器唯一，且**全部历史版本**
     * （首版 `d3825c4` 起，逐版核对过）都带着它们（同样不写死版本数，理由见 [decodeDividend]）。
     *
     * `fee` 保持宽容（[doubleField]）：它只是成本的**加项**，缺失按 0 处理不会改变数量与价格
     * 这两个结构性字段；而真实账单里「没有手续费列」本就是合法情况（导入侧同样按 0 处理）。
     */
    private fun decodeTransaction(o: JSONObject): Transaction = Transaction(
        id = o.requiredLong("id"),
        symbol = o.requiredString("symbol"),
        name = o.requiredString("name"),
        type = o.requiredString("type"),
        quantity = o.requiredDouble("quantity"),
        price = o.requiredDouble("price"),
        date = o.requiredString("date"),
        fee = o.doubleField("fee")
    )

    private fun decodeStockBasic(o: JSONObject): StockBasic = StockBasic(
        code = o.requiredString("code"),
        name = o.requiredString("name"),
        market = o.requiredString("market"),
        listDate = o.optionalString("listDate"),
        isETF = o.boolField("isETF")
    )

    /**
     * 解码一条基金净值缓存。
     *
     * `nav` **保持宽容**（[doubleField] 缺失回退 0），这是刻意的取舍，与 [decodeDividend] /
     * [decodeTransaction] 的严格口径**故意不同**。理由不在兼容性——编码器同样无条件
     * `put("nav", f.nav)`、版本同样只有 1——而在**代价不对称**：
     *
     * - `fund_nav_cache` 是**派生缓存**，不是用户数据：净值随时能从网络重新拉。缺一条 `nav`
     *   的后果只是「这只场外基金当天估值偏低一次」，下次刷新即自愈；
     * - 一旦改必填，一行坏掉的缓存就能让**整包拒绝恢复**——用户真正的资产、流水、分红、
     *   快照全都恢复不了。用「一次估值偏低」换「整份备份无法恢复」并不划算。
     *
     * 一句话：**用户数据缺失 → 拒绝（宁可报损坏）；派生缓存损坏 → 按重建处理。**
     */
    private fun decodeFundNavCache(o: JSONObject): FundNavCache = FundNavCache(
        code = o.requiredString("code"),
        name = o.requiredString("name"),
        nav = o.doubleField("nav"),
        changePercent = o.optionalDouble("changePercent"),
        navDate = o.requiredString("navDate"),
        millionCopiesIncome = o.optionalDouble("millionCopiesIncome"),
        fetchedAt = o.longField("fetchedAt")
    )
}
