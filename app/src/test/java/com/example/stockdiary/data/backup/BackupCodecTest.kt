package com.example.stockdiary.data.backup

import com.example.stockdiary.database.Asset
import com.example.stockdiary.database.AssetDao
import com.example.stockdiary.database.AssetSnapshot
import com.example.stockdiary.database.AssetSnapshotDetail
import com.example.stockdiary.database.AssetType
import com.example.stockdiary.database.Dividend
import com.example.stockdiary.database.DividendDao
import com.example.stockdiary.database.FundNavCache
import com.example.stockdiary.database.FundNavCacheDao
import com.example.stockdiary.database.SnapshotDao
import com.example.stockdiary.database.StockBasic
import com.example.stockdiary.database.StockBasicDao
import com.example.stockdiary.database.StockDatabase
import com.example.stockdiary.database.Transaction
import com.example.stockdiary.database.TransactionDao
import com.example.stockdiary.utils.AppLogger
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.slot
import io.mockk.unmockkAll
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * 全量备份闭环的 JVM 回归。
 *
 * 分两组：
 *  - [BackupCodec] 的编解码契约（纯函数，真 org.json，由 testImplementation 提供，
 *    否则 android.jar 的 stub 会让 optXxx 返回 null、整份数据静默变空）；
 *  - [BackupManager] 的恢复事务契约。沿用 [com.example.stockdiary.data.BrokerageImportServiceTest]
 *    验证过的手法：`mockk<StockDatabase>(relaxed = true)` + 把 `transactionExecutor` 指到
 *    Unconfined，让 [androidx.room.withTransaction] 的区块在 JVM 上同步执行，
 *    再用「调用日志」精确断言「先清 7 张表、再逐表写回」。
 *
 * 本测试只编译/运行于 `testDebugUnitTest`，不含任何 Android Context、Room in-memory 或真机依赖。
 */
class BackupCodecTest {

    // ------------------------------------------------------------------
    // 代表性样本：null 字段、Boolean 真/假、Double 精度、中文/引号/换行、空列表
    // ------------------------------------------------------------------

    private fun samplePayload(): BackupPayload = BackupPayload(
        formatVersion = BACKUP_FORMAT_VERSION,
        dbVersion = 18,
        exportedAt = 1_700_000_000_123L,
        assets = listOf(
            Asset(
                id = 1L,
                name = "贵州茅台 \"A\"\n第二行",
                type = AssetType.STOCK,
                symbol = "sh600519",
                account = "默认账户",
                balance = 0.00012345,
                purchasePrice = 1688.88,
                currentPrice = 1700.0,
                currency = "CNY",
                lastSyncTime = 1_700_000_000_000L,
                lastUpdateTime = 1_700_000_001_000L,
                notes = "含中文、\"引号\"与\n换行",
                interestRate = 0.0325,
                dueDate = "2026-12-31",
                millionCopiesIncome = 1.2345,
                isEarnLocked = true
            ),
            Asset(
                id = 2L,
                name = "币安活期理财",
                type = AssetType.CRYPTO,
                symbol = null,
                account = "币安",
                balance = 100.0,
                purchasePrice = 0.0,
                currentPrice = null,
                currency = "USDT",
                lastSyncTime = 0L,
                lastUpdateTime = 0L,
                notes = null,
                interestRate = null,
                dueDate = null,
                millionCopiesIncome = null,
                isEarnLocked = false
            )
        ),
        snapshots = listOf(
            AssetSnapshot(
                id = 1L,
                timestamp = 1_700_000_000_000L,
                date = "2025-11-14",
                totalAssets = 0.00012345,
                totalLiabilities = -0.00001,
                netAssets = 123456.789,
                totalCost = 100000.0,
                totalProfit = 23456.789,
                yieldRate = 23.456,
                stockValue = 50000.0,
                fundValue = 30000.0,
                cryptoValue = 20000.0,
                bankDepositValue = 23456.789,
                stockCost = 40000.0,
                fundCost = 25000.0,
                cryptoCost = 15000.0,
                bankDepositCost = 20000.0
            )
        ),
        snapshotDetails = listOf(
            AssetSnapshotDetail(
                id = 7L,
                snapshotId = 1L,
                assetId = 1L,
                assetName = "贵州茅台 \"A\"",
                assetType = AssetType.STOCK,
                balance = 0.00012345,
                price = 1688.88,
                totalValue = 0.00012345 * 1688.88,
                cost = 1000.0,
                profit = -0.00001,
                yieldRate = 0.5
            )
        ),
        dividends = listOf(
            Dividend(
                id = 1,
                symbol = "sh600519",
                name = "贵州茅台 \"A\"",
                amount = 0.00012345,
                date = "2025-06-01",
                payDate = null,
                isManual = true
            ),
            Dividend(
                id = 2,
                symbol = "sh510300",
                name = "沪深300ETF",
                amount = 12.5,
                date = "2025-07-01",
                payDate = "2025-07-20",
                isManual = false
            )
        ),
        transactions = listOf(
            Transaction(
                id = 3L,
                symbol = "sh600519",
                name = "贵州茅台",
                type = "BUY",
                quantity = 0.00012345,
                price = 1688.88,
                date = "2025-05-01",
                fee = -0.00001
            )
        ),
        stockBasics = listOf(
            StockBasic(code = "sh600519", name = "贵州茅台", market = "sh", listDate = null, isETF = false),
            StockBasic(code = "sh510300", name = "沪深300ETF", market = "sh", listDate = "2012-05-28", isETF = true)
        ),
        fundNavCaches = listOf(
            FundNavCache(
                code = "000306",
                name = "某场外基金",
                nav = 1.2345,
                changePercent = -0.00001,
                navDate = "2025-11-14",
                millionCopiesIncome = null,
                fetchedAt = 1_700_000_000_000L
            ),
            FundNavCache(
                code = "000001",
                name = "货币基金",
                nav = 1.0,
                changePercent = null,
                navDate = "2025-11-14",
                millionCopiesIncome = 0.00012345,
                fetchedAt = 0L
            )
        )
    )

    // ------------------------------------------------------------------
    // BackupCodec 契约
    // ------------------------------------------------------------------

    @Test
    fun `往返_七张表逐字段相等`() {
        val payload = samplePayload()
        val json = BackupCodec.encode(payload)
        // 可读性/编码：JSON 文本必须是 UTF-8 可表示的普通文本，且含中文与换行转义
        assertTrue(json.contains("贵州茅台"))
        assertTrue(json.contains("formatVersion"))
        val decoded = BackupCodec.decode(json)
        // data class equals 逐字段比较（含 Double 的 bit 级相等）
        assertEquals(payload, decoded)
    }

    @Test
    fun `往返_空库七张表全空`() {
        val payload = BackupPayload(
            formatVersion = BACKUP_FORMAT_VERSION,
            dbVersion = 18,
            exportedAt = 123L
        )
        val decoded = BackupCodec.decode(BackupCodec.encode(payload))
        assertEquals(payload, decoded)
        assertTrue(decoded.assets.isEmpty())
        assertTrue(decoded.snapshots.isEmpty())
        assertTrue(decoded.snapshotDetails.isEmpty())
        assertTrue(decoded.dividends.isEmpty())
        assertTrue(decoded.transactions.isEmpty())
        assertTrue(decoded.stockBasics.isEmpty())
        assertTrue(decoded.fundNavCaches.isEmpty())
    }

    // ------------------------------------------------------------------
    // v3：折算日 / 拆分标记节（prefs）
    // 折算日不在 Room 7 表里，缺了它恢复后年度预计 / 收息进度会静默退回前后相加的旧口径。
    // ------------------------------------------------------------------

    private fun splitPrefs() = PrefsSection(
        splitDates = linkedMapOf("sz161226" to "2025-05-13", "fund_160719" to "2024-01-31"),
        splitFlags = mapOf("sz161226" to true, "sz510300" to true)
    )

    @Test
    fun `往返_v3折算日与拆分标记完整保留_encode与encodeTo一致`() {
        val payload = samplePayload().copy(prefs = splitPrefs())
        val json = BackupCodec.encode(payload)
        val decoded = BackupCodec.decode(json)
        assertEquals(BACKUP_FORMAT_VERSION, decoded.formatVersion)
        assertEquals(payload, decoded)
        assertEquals(
            mapOf("sz161226" to "2025-05-13", "fund_160719" to "2024-01-31"),
            decoded.prefs.splitDates
        )
        assertEquals(setOf("sz161226", "sz510300"), decoded.prefs.splitFlags.keys)
        assertTrue(decoded.prefs.splitFlags.values.all { it })

        // 流式路径（真实导出走的是 encodeTo）必须带着同一份节
        val streamed = java.io.StringWriter().also { BackupCodec.encodeTo(payload, it) }.toString()
        assertEquals(payload, BackupCodec.decode(streamed))
        assertEquals(2, BackupCodec.summary(json).splitDateCount)
        assertEquals(2, BackupCodec.summary(streamed).splitDateCount)
    }

    @Test
    fun `往返_v3无折算日_prefs节仍无条件写出_解码为空节`() {
        val payload = BackupPayload(formatVersion = BACKUP_FORMAT_VERSION, dbVersion = 19, exportedAt = 1L)
        val json = BackupCodec.encode(payload)
        val prefs = JSONObject(json).getJSONObject("prefs")
        assertEquals(0, prefs.getJSONObject("splitDates").length())
        assertEquals(0, prefs.getJSONObject("splitFlags").length())
        assertEquals(payload, BackupCodec.decode(json))
        assertEquals(0, BackupCodec.summary(json).splitDateCount)
    }

    @Test
    fun `decode_旧v2备份无prefs节_安全回退空节且版本号保持2`() {
        val root = JSONObject(BackupCodec.encode(samplePayload()))
        root.put("formatVersion", 2)
        root.remove("prefs")
        val decoded = BackupCodec.decode(root.toString())
        assertEquals(2, decoded.formatVersion)
        assertEquals(PrefsSection(), decoded.prefs)
        assertEquals(0, BackupCodec.summary(root.toString()).splitDateCount)
    }

    @Test
    fun `decode_旧备份若带prefs节也照读_版本号只决定缺节是否告警`() {
        val root = JSONObject(BackupCodec.encode(samplePayload().copy(prefs = splitPrefs())))
        root.put("formatVersion", 2)
        assertEquals(splitPrefs(), BackupCodec.decode(root.toString()).prefs)
    }

    @Test
    fun `decode_v3缺prefs节_视为旧工具生成_不拒绝只回退空节`() {
        val root = JSONObject(BackupCodec.encode(samplePayload()))
        root.remove("prefs")
        val decoded = BackupCodec.decode(root.toString())
        assertEquals(BACKUP_FORMAT_VERSION, decoded.formatVersion)
        assertEquals(PrefsSection(), decoded.prefs)
        // 缺节后其余表照常解码
        assertEquals(samplePayload().dividends, decoded.dividends)
    }

    @Test
    fun `decode_prefs节或其条目类型错_逐条丢弃不整包拒绝`() {
        // 节本身不是对象：整节按空处理，7 张表照常恢复
        val root = JSONObject(BackupCodec.encode(samplePayload()))
        root.put("prefs", "not-an-object")
        val decoded = BackupCodec.decode(root.toString())
        assertEquals(PrefsSection(), decoded.prefs)
        assertEquals(samplePayload().assets, decoded.assets)

        // 节内条目类型错：只丢那一条
        val root2 = JSONObject(BackupCodec.encode(samplePayload()))
        root2.put(
            "prefs",
            JSONObject().apply {
                put(
                    "splitDates",
                    JSONObject().apply {
                        put("sz161226", "2025-05-13")
                        put("bad_date", 20_250_513)
                        put("", "2025-05-13")
                    }
                )
                put(
                    "splitFlags",
                    JSONObject().apply {
                        put("sz161226", true)
                        put("explicit_false", false)
                        put("bad_flag", "yes")
                    }
                )
            }
        )
        val prefs = BackupCodec.decode(root2.toString()).prefs
        assertEquals(mapOf("sz161226" to "2025-05-13"), prefs.splitDates)
        // false 与缺键等价，不进备份载荷
        assertEquals(mapOf("sz161226" to true), prefs.splitFlags)
    }

    @Test
    fun `summary与summaryOf_折算日条数一致_且纳入身份判定`() {
        val payload = samplePayload().copy(prefs = splitPrefs())
        assertEquals(BackupCodec.summary(BackupCodec.encode(payload)), BackupCodec.summaryOf(payload))

        val cached = BackupCodec.summaryOf(payload)
        assertTrue(BackupCodec.hasSameIdentity(payload, cached))
        assertFalse(
            "折算日条数变了必须拒绝",
            BackupCodec.hasSameIdentity(payload, cached.copy(splitDateCount = cached.splitDateCount + 1))
        )
        assertFalse(
            "同一摘要但载荷里的折算日被清空也必须拒绝",
            BackupCodec.hasSameIdentity(payload.copy(prefs = PrefsSection()), cached)
        )
    }

    @Test
    fun `summary与decode_含非法splitDates条目_两侧条数同口径_身份判定不误报`() {
        // P2：countSplitDates 原先用原始 JSON 节 .length() 计数，而 decodePrefs 会丢弃
        // blank key 与非字符串值——含一条非法条目的文件，确认框摘要（scan 侧）与
        // 恢复前 summaryOf（decode 后 size）必然不等 → hasSameIdentity 恒 false →
        // 恒报「备份文件在确认期间发生变化」死循环。这里钉死两侧同口径。
        val root = JSONObject(BackupCodec.encode(samplePayload()))
        root.put(
            "prefs",
            JSONObject().apply {
                put(
                    "splitDates",
                    JSONObject().apply {
                        put("sz161226", "2025-05-13")
                        put("fund_160719", "2024-01-31")
                        put("bad_type", 20_250_513) // 非字符串值：decode 丢弃
                        put("", "2025-05-13")       // blank key：decode 丢弃
                    }
                )
            }
        )
        val json = root.toString()
        val decoded = BackupCodec.decode(json)

        assertEquals(
            mapOf("sz161226" to "2025-05-13", "fund_160719" to "2024-01-31"),
            decoded.prefs.splitDates
        )
        // scan 摘要条数 == decode 后 size（identity 一致性）
        assertEquals(decoded.prefs.splitDates.size, BackupCodec.summary(json).splitDateCount)
        // 恢复前重算摘要与确认时缓存的摘要一致：不再死循环
        assertTrue(BackupCodec.hasSameIdentity(decoded, BackupCodec.summary(json)))
    }

    @Test
    fun `decode与summary_日历非法的折算日_两侧一致丢弃`() {
        // 口径对齐：decode 原先只做形状校验（\d{4}-\d{2}-\d{2}），而恢复回填前的
        // sanitizer.cleanSplitDates 用严格日历校验——2026-02-30 会被 decode 收下、
        // 回填时被丢。现在 decodePrefs / countSplitDates 均用包级 isValidIsoDate，
        // 「decode 收下条数 = 清洗后条数 = summaryOf 条数」三点一致，仍为 lenient 丢弃不拒包。
        val root = JSONObject(BackupCodec.encode(samplePayload()))
        root.put(
            "prefs",
            JSONObject().apply {
                put(
                    "splitDates",
                    JSONObject().apply {
                        put("sz161226", "2025-05-13")
                        put("fund_160719", "2026-02-30") // 形状合法、日历非法
                    }
                )
            }
        )
        val json = root.toString()
        val decoded = BackupCodec.decode(json)

        assertEquals(mapOf("sz161226" to "2025-05-13"), decoded.prefs.splitDates)
        assertEquals(1, BackupCodec.summary(json).splitDateCount)
        assertEquals(decoded.prefs.splitDates.size, BackupCodec.summary(json).splitDateCount)
        // 其余 7 张表照常解码，不因折算日条目非法拒绝整包
        assertEquals(samplePayload().dividends, decoded.dividends)
    }

    @Test
    fun `缺数据表_拒绝恢复并指明缺的是哪张表`() {
        // P2-1：formatVersion>=1 的文件缺少某张表时，旧实现会按空表恢复 → 静默清库。
        // 现在必须在解析阶段拒绝，不能再走「清空 7 张表再写回」。
        val root = JSONObject(BackupCodec.encode(samplePayload()))
        root.remove("dividends")
        val json = root.toString()

        val fromDecode = assertThrows(InvalidBackupException::class.java) { BackupCodec.decode(json) }
        val decodeMessage = fromDecode.message.orEmpty()
        assertTrue("应指名缺的表，实际：$decodeMessage", decodeMessage.contains("分红记录"))
        assertTrue("应带原始键名便于排查，实际：$decodeMessage", decodeMessage.contains("dividends"))
        assertTrue("应说明拒绝恢复，实际：$decodeMessage", decodeMessage.contains("拒绝恢复"))

        // 读取摘要阶段就要拒绝，不能先给用户一个正常的确认框
        val fromSummary = assertThrows(InvalidBackupException::class.java) { BackupCodec.summary(json) }
        assertEquals(decodeMessage, fromSummary.message)
    }

    @Test
    fun `缺多张表_一次报全且不误伤其他表`() {
        val root = JSONObject(BackupCodec.encode(samplePayload()))
        root.remove("transactions")
        root.remove("fundNavCaches")

        val message = assertThrows(InvalidBackupException::class.java) {
            BackupCodec.decode(root.toString())
        }.message.orEmpty()
        assertTrue("实际：$message", message.contains("交易记录"))
        assertTrue("实际：$message", message.contains("基金净值缓存"))
        assertFalse("已存在的表不应出现在缺失列表：$message", message.contains("「资产」"))
    }

    @Test
    fun `七张表齐全但内容为空_合法空备份仍可恢复`() {
        // 兼容性边界：拒绝的是「缺键」，不是「空表」。用户清空账目后导出的 7 个空数组
        // 必须继续可用，不能和缺表混为一谈。
        val emptyPayload = BackupPayload(formatVersion = BACKUP_FORMAT_VERSION, dbVersion = 18, exportedAt = 1L)
        val decoded = BackupCodec.decode(BackupCodec.encode(emptyPayload))

        assertEquals(BACKUP_FORMAT_VERSION, decoded.formatVersion)
        assertTrue(decoded.assets.isEmpty())
        assertTrue(decoded.snapshots.isEmpty())
        assertTrue(decoded.snapshotDetails.isEmpty())
        assertTrue(decoded.dividends.isEmpty())
        assertTrue(decoded.transactions.isEmpty())
        assertTrue(decoded.stockBasics.isEmpty())
        assertTrue(decoded.fundNavCaches.isEmpty())
    }

    @Test
    fun `格式版本高于当前_抛UnsupportedBackupVersionException`() {
        val json = JSONObject().apply {
            put("formatVersion", BACKUP_FORMAT_VERSION + 1)
            put("dbVersion", 18)
            put("exportedAt", 1L)
            put("assets", JSONArray())
        }.toString()
        assertThrows(UnsupportedBackupVersionException::class.java) { BackupCodec.decode(json) }
        assertThrows(UnsupportedBackupVersionException::class.java) { BackupCodec.summary(json) }
    }

    @Test
    fun `坏JSON_抛InvalidBackupException`() {
        listOf("不是 json", "{", "", "[]").forEach { bad ->
            assertThrows(InvalidBackupException::class.java) { BackupCodec.decode(bad) }
        }
    }

    @Test
    fun `缺关键字段_抛InvalidBackupException`() {
        // 顶层缺 formatVersion：无法确认「这是不是本 App 的备份」
        assertThrows(InvalidBackupException::class.java) {
            BackupCodec.decode("{\"assets\":[]}")
        }
        // 行内缺必填 name：不能静默记成空串、返回半份资产
        val row = JSONObject().apply {
            put("id", 1L)
            put("type", "STOCK")
            put("account", "默认账户")
        }
        val json = JSONObject().apply {
            put("formatVersion", BACKUP_FORMAT_VERSION)
            put("assets", JSONArray().put(row))
        }.toString()
        assertThrows(InvalidBackupException::class.java) { BackupCodec.decode(json) }
    }

    @Test
    fun `字段类型错_抛InvalidBackupException`() {
        // id 放字符串：不能静默记 0
        val row = JSONObject().apply {
            put("id", "不是数字")
            put("name", "x")
            put("type", "STOCK")
            put("account", "a")
        }
        val json = JSONObject().apply {
            put("formatVersion", BACKUP_FORMAT_VERSION)
            put("assets", JSONArray().put(row))
        }.toString()
        assertThrows(InvalidBackupException::class.java) { BackupCodec.decode(json) }

        // 表字段写成对象而非数组
        val wrongArrayType = JSONObject().apply {
            put("formatVersion", BACKUP_FORMAT_VERSION)
            put("assets", JSONObject())
        }.toString()
        assertThrows(InvalidBackupException::class.java) { BackupCodec.decode(wrongArrayType) }

        // 未知枚举名不能悄悄回退成 STOCK
        val unknownEnum = JSONObject().apply {
            put("formatVersion", BACKUP_FORMAT_VERSION)
            put(
                "assets",
                JSONArray().put(JSONObject().apply {
                    put("id", 1L)
                    put("name", "x")
                    put("type", "NOT_A_TYPE")
                    put("account", "a")
                })
            )
        }.toString()
        assertThrows(InvalidBackupException::class.java) { BackupCodec.decode(unknownEnum) }
    }

    @Test
    fun `未知字段忽略_缺失可空字段安全回退`() {
        val row = JSONObject().apply {
            put("id", 9L)
            put("name", "最简资产")
            put("type", "FUND")
            put("account", "默认账户")
            // balance / purchasePrice / currency 是必填（见下方 `缺资产必填字段` 用例）：
            // 本用例验证的是**可空**字段缺失时的回退，所以这三个必须显式给上
            put("balance", 12.5)
            put("purchasePrice", 3.25)
            put("currency", "CNY")
            put("futureFieldFromV2", 12345)
        }
        val json = JSONObject().apply {
            put("formatVersion", BACKUP_FORMAT_VERSION)
            put("dbVersion", 18)
            put("exportedAt", 42L)
            put("assets", JSONArray().put(row))
            // P2-1 后 7 张表键必须齐全；本用例只验证「空表 + 未知字段 + 可空字段缺失」，
            // 缺键本身应被拒绝（见 `缺数据表_拒绝恢复并指明缺的是哪张表`）。
            put("snapshots", JSONArray())
            put("snapshotDetails", JSONArray())
            put("dividends", JSONArray())
            put("transactions", JSONArray())
            put("stockBasics", JSONArray())
            put("fundNavCaches", JSONArray())
        }.toString()
        val decoded = BackupCodec.decode(json)
        assertEquals(1, decoded.assets.size)
        val asset = decoded.assets.single()
        assertEquals("最简资产", asset.name)
        assertNull(asset.symbol)
        assertNull(asset.currentPrice)
        assertNull(asset.notes)
        // 必填字段按文件里的值解出，不是「缺了给默认值」
        assertEquals(12.5, asset.balance, 0.0)
        assertEquals(3.25, asset.purchasePrice, 0.0)
        assertEquals("CNY", asset.currency)
        assertFalse(asset.isEarnLocked)
        // 其余 6 张表是合法空表，解码为空列表
        assertTrue(decoded.snapshots.isEmpty())
        assertTrue(decoded.snapshotDetails.isEmpty())
        assertTrue(decoded.dividends.isEmpty())
        assertTrue(decoded.transactions.isEmpty())
        assertTrue(decoded.stockBasics.isEmpty())
        assertTrue(decoded.fundNavCaches.isEmpty())
    }

    @Test
    fun `缺资产必填字段_拒绝恢复而不是静默填0或CNY`() {
        // 一条「其余字段齐全、只少一个必填字段」的资产行。三个字段各测一次：
        // 从前用 doubleField / stringField 的默认值，缺 balance → 持仓市值归零、
        // 缺 currency → 外币按 1:1 人民币汇总，两个都是静默错数（恢复过程一路「成功」）。
        val baseRow = {
            JSONObject().apply {
                put("id", 1L)
                put("name", "美元基金")
                put("type", "FUND")
                put("account", "默认账户")
                put("balance", 100.0)
                put("purchasePrice", 1.0)
                put("currency", "USD")
            }
        }
        fun decodeWith(outKey: String): String {
            val row = baseRow()
            row.remove(outKey)
            return JSONObject().apply {
                put("formatVersion", BACKUP_FORMAT_VERSION)
                put("assets", JSONArray().put(row))
                put("snapshots", JSONArray())
                put("snapshotDetails", JSONArray())
                put("dividends", JSONArray())
                put("transactions", JSONArray())
                put("stockBasics", JSONArray())
                put("fundNavCaches", JSONArray())
            }.toString()
        }

        listOf("balance", "purchasePrice", "currency").forEach { key ->
            val e = assertThrows(InvalidBackupException::class.java) { BackupCodec.decode(decodeWith(key)) }
            // 文案必须指名缺的是哪个字段：用户拿到「恢复失败」才知道去查哪一行
            assertTrue("缺 $key 的异常文案应指名该字段，实际：${e.message}", e.message!!.contains(key))
        }
    }

    @Test
    fun `导出必然包含资产的balance_purchasePrice_currency`() {
        // 上面那条「缺字段即拒绝」的**向后兼容依据**：本仓库导出侧无条件写这三个字段。
        // 这是一次 grep 之外的可执行证法（AI_GUIDE §7 第 15 条）：
        // encodeAsset 一旦改成条件写（putXxxOrNull），本条立刻红。
        val json = BackupCodec.encode(samplePayload())
        val row = JSONObject(json).getJSONArray("assets").getJSONObject(0)
        assertTrue("导出必须写 balance", row.has("balance"))
        assertTrue("导出必须写 purchasePrice", row.has("purchasePrice"))
        assertTrue("导出必须写 currency", row.has("currency"))
        // 且必须是数值/字符串本体，不是 null（null 同样会被必填校验拒绝）
        assertFalse(row.isNull("balance"))
        assertFalse(row.isNull("purchasePrice"))
        assertFalse(row.isNull("currency"))
        // 样本里的第二条是非人民币资产（USDT）：往返后币种必须原样保留。
        // 这条同时钉住「不再有 CNY 兜底」——从前 currency 缺失才兜底，现在必填
        assertEquals(
            "USDT",
            BackupCodec.decode(json).assets.single { it.id == 2L }.currency
        )
    }

    @Test
    fun `summary_只读解析条数正确`() {
        val payload = samplePayload()
        val s = BackupCodec.summary(BackupCodec.encode(payload))
        assertEquals(BACKUP_FORMAT_VERSION, s.formatVersion)
        assertEquals(18, s.dbVersion)
        assertEquals(payload.exportedAt, s.exportedAt)
        assertEquals(2, s.assetCount)
        assertEquals(1, s.snapshotCount)
        assertEquals(1, s.snapshotDetailCount)
        assertEquals(2, s.dividendCount)
        assertEquals(1, s.transactionCount)
        assertEquals(2, s.stockBasicCount)
        assertEquals(2, s.fundNavCacheCount)
    }

    @Test
    fun `summary_坏文件抛InvalidBackupException`() {
        assertThrows(InvalidBackupException::class.java) { BackupCodec.summary("{") }
        assertThrows(InvalidBackupException::class.java) { BackupCodec.summary("{\"assets\":[]}") }
    }

    // ------------------------------------------------------------------
    // BackupManager 恢复事务契约
    // ------------------------------------------------------------------

    private lateinit var db: StockDatabase
    private lateinit var assetDao: AssetDao
    private lateinit var snapshotDao: SnapshotDao
    private lateinit var dividendDao: DividendDao
    private lateinit var transactionDao: TransactionDao
    private lateinit var stockBasicDao: StockBasicDao
    private lateinit var fundNavCacheDao: FundNavCacheDao
    private lateinit var manager: BackupManager
    private lateinit var calls: MutableList<String>

    @Before
    fun setUp() {
        db = mockk<StockDatabase>(relaxed = true)
        assetDao = mockk<AssetDao>(relaxed = true)
        snapshotDao = mockk<SnapshotDao>(relaxed = true)
        dividendDao = mockk<DividendDao>(relaxed = true)
        transactionDao = mockk<TransactionDao>(relaxed = true)
        stockBasicDao = mockk<StockBasicDao>(relaxed = true)
        fundNavCacheDao = mockk<FundNavCacheDao>(relaxed = true)
        calls = mutableListOf()

        every { db.assetDao() } returns assetDao
        every { db.snapshotDao() } returns snapshotDao
        every { db.dividendDao() } returns dividendDao
        every { db.transactionDao() } returns transactionDao
        every { db.stockBasicDao() } returns stockBasicDao
        every { db.fundNavCacheDao() } returns fundNavCacheDao
        // 让 withTransaction 的区块同步执行（项目内 BrokerageImportServiceTest 已验证的手法）
        every { db.transactionExecutor } returns Dispatchers.Unconfined.asExecutor()

        // 用调用日志精确记录事务内的每一步；suspend 方法一律 coEvery
        coEvery { assetDao.deleteAllAssets() } answers { calls.add("clear.assets"); Unit }
        coEvery { snapshotDao.deleteAllSnapshots() } answers { calls.add("clear.snapshots"); Unit }
        coEvery { snapshotDao.deleteAllSnapshotDetails() } answers { calls.add("clear.snapshotDetails"); Unit }
        coEvery { dividendDao.deleteAll() } answers { calls.add("clear.dividends"); Unit }
        coEvery { transactionDao.deleteAllTransactions() } answers { calls.add("clear.transactions"); Unit }
        coEvery { stockBasicDao.clearAll() } answers { calls.add("clear.stockBasics"); Unit }
        coEvery { fundNavCacheDao.clear() } answers { calls.add("clear.fundNavCaches"); Unit }
        coEvery { assetDao.insertAssets(any()) } answers { calls.add("insert.assets"); Unit }
        coEvery { snapshotDao.insertAllSnapshots(any()) } answers { calls.add("insert.snapshots"); Unit }
        coEvery { snapshotDao.insertAllSnapshotDetails(any()) } answers { calls.add("insert.snapshotDetails"); Unit }
        coEvery { dividendDao.insertAll(any()) } answers { calls.add("insert.dividends"); Unit }
        coEvery { transactionDao.insertAll(any()) } answers { calls.add("insert.transactions"); Unit }
        coEvery { stockBasicDao.insertAll(any()) } answers { calls.add("insert.stockBasics"); Unit }
        coEvery { fundNavCacheDao.upsertAll(any()) } answers { calls.add("insert.fundNavCaches"); Unit }

        manager = BackupManager(db)
    }

    @After
    fun tearDown() = unmockkAll()

    private val expectedOneRound: List<String>
        get() = listOf(
            "clear.assets",
            "clear.snapshots",
            "clear.snapshotDetails",
            "clear.dividends",
            "clear.transactions",
            "clear.stockBasics",
            "clear.fundNavCaches",
            "insert.assets",
            "insert.snapshots",
            "insert.snapshotDetails",
            "insert.dividends",
            "insert.transactions",
            "insert.stockBasics",
            "insert.fundNavCaches"
        )

    @Test
    fun `恢复契约_先清七张表再逐表写回`() = runBlocking {
        val payload = samplePayload()
        manager.restore(payload)
        assertEquals(expectedOneRound, calls)
        // 逐表写回的确实是同一份数据（不是空列表或半份）
        coVerify(exactly = 1) { assetDao.insertAssets(payload.assets) }
        coVerify(exactly = 1) { snapshotDao.insertAllSnapshots(payload.snapshots) }
        coVerify(exactly = 1) { snapshotDao.insertAllSnapshotDetails(payload.snapshotDetails) }
        coVerify(exactly = 1) { dividendDao.insertAll(payload.dividends) }
        coVerify(exactly = 1) { transactionDao.insertAll(payload.transactions) }
        coVerify(exactly = 1) { stockBasicDao.insertAll(payload.stockBasics) }
        coVerify(exactly = 1) { fundNavCacheDao.upsertAll(payload.fundNavCaches) }
        // 断言事务边界真实存在：withTransaction 的实现就是 begin → block → setSuccessful → end。
        // 把 restore 里的 db.withTransaction{} 换成 run{} 时，上面 14 步调用日志与 coVerify 仍全绿，
        // 但这里三条会全部失败——这是「清表+写回必须同生共死」唯一的可执行护栏。
        verify(exactly = 1) { db.beginTransaction() }
        verify(exactly = 1) { db.setTransactionSuccessful() }
        verify(exactly = 1) { db.endTransaction() }
    }

    @Test
    fun `恢复契约_版本过高时不进事务不写任何表`() {
        val tooNew = samplePayload().copy(formatVersion = BACKUP_FORMAT_VERSION + 1)
        assertThrows(UnsupportedBackupVersionException::class.java) {
            runBlocking { manager.restore(tooNew) }
        }
        assertTrue("事务外校验失败不得写任何表", calls.isEmpty())
        coVerify(exactly = 0) { assetDao.deleteAllAssets() }
        coVerify(exactly = 0) { assetDao.insertAssets(any()) }
        coVerify(exactly = 0) { snapshotDao.deleteAllSnapshots() }
        coVerify(exactly = 0) { snapshotDao.insertAllSnapshots(any()) }
        coVerify(exactly = 0) { fundNavCacheDao.clear() }
        coVerify(exactly = 0) { fundNavCacheDao.upsertAll(any()) }
    }

    @Test
    fun `恢复契约_非法版本不写任何表`() {
        val illegal = samplePayload().copy(formatVersion = 0)
        assertThrows(InvalidBackupException::class.java) {
            runBlocking { manager.restore(illegal) }
        }
        assertTrue(calls.isEmpty())
    }

    @Test
    fun `恢复前资产过AssetWriteSanitizer清洗_脏备份不绕过写入护栏`() = runBlocking {
        // 存疑 7：备份文件可被手工编辑。空白 name、负数量、负/非有限价格等脏资产若原样落库，
        // 会绕过所有写入入口的 AssetWriteSanitizer（曾导致 totalValue 溢出、备份导出永久失败）。
        val dirty = Asset(
            id = 1L,
            name = "   ",
            type = AssetType.STOCK,
            symbol = "600519",
            account = "默认",
            balance = -5.0,
            purchasePrice = -1.0,
            currentPrice = Double.POSITIVE_INFINITY,
            interestRate = -3.0
        )
        val captured = slot<List<Asset>>()
        coEvery { assetDao.insertAssets(capture(captured)) } answers { Unit }

        manager.restore(samplePayload().copy(assets = listOf(dirty)))

        val saved = captured.captured.single()
        assertTrue("空白 name 必须用（归一后的）symbol 兜底：${saved.name}", saved.name.isNotBlank() && saved.name != "   ")
        assertEquals("非加密负数量要归零", 0.0, saved.balance, 0.0)
        assertEquals("负参考价要归零", 0.0, saved.purchasePrice, 0.0)
        assertNull("非有限现价要清成 null", saved.currentPrice)
        assertNull("负利率要清成 null", saved.interestRate)
    }

    @Test
    fun `恢复契约_事务内抛错时异常向外传递`() {
        val boom = IllegalStateException("模拟写库失败")
        coEvery { dividendDao.insertAll(any()) } throws boom
        val thrown = assertThrows(IllegalStateException::class.java) {
            runBlocking { manager.restore(samplePayload()) }
        }
        assertEquals("模拟写库失败", thrown.message)
        // 清表与前面的写入确实发生在事务内（异常前），异常没有被 BackupManager 吞掉
        assertTrue(calls.contains("clear.assets"))
        assertTrue(calls.contains("insert.snapshots"))
        assertFalse(calls.contains("insert.dividends"))
        // 回滚护栏：异常时 Room 仍 endTransaction() 但绝不 setTransactionSuccessful()，
        // 已清的 6 张表随事务一起回滚，不会留下「删了旧数据、没写回新数据」的空库。
        // run{} 没有这两次调用，assertThrows 仍能过，所以必须显式钉死。
        verify(exactly = 1) { db.endTransaction() }
        verify(exactly = 0) { db.setTransactionSuccessful() }
    }

    @Test
    fun `恢复契约_同一payload恢复两次幂等`() = runBlocking {
        val payload = samplePayload()
        manager.restore(payload)
        manager.restore(payload)
        // 两轮都是「先清后写」，第二轮把第一轮写的整表替换，不产生叠加
        assertEquals(expectedOneRound + expectedOneRound, calls)
        coVerify(exactly = 2) { assetDao.insertAssets(payload.assets) }
        coVerify(exactly = 2) { fundNavCacheDao.upsertAll(payload.fundNavCaches) }
    }

    @Test
    fun `恢复前快照明细分红流水过BackupRestoreSanitizer_脏行不落库`() = runBlocking {
        // 2027-01-01 数据库质量优化 ①：BackupCodec 只校验主键/业务键与有限值，不管日期合法性、
        // 明细引用与同日多快照。restore 必须在事务外清洗，脏行不能写回（DB 层无外键/CHECK）。
        mockkObject(AppLogger)
        every { AppLogger.w(any<String>(), any<String>()) } just Runs

        fun detail(id: Long, snapshotId: Long) = AssetSnapshotDetail(
            id = id, snapshotId = snapshotId, assetId = 1L, assetName = "贵州茅台",
            assetType = AssetType.STOCK, balance = 1.0, price = 10.0, totalValue = 10.0,
            cost = 0.0, profit = 0.0, yieldRate = 0.0
        )

        val payload = samplePayload().copy(
            snapshots = listOf(
                AssetSnapshot(id = 1L, timestamp = 100L, date = "2025-11-14", totalAssets = 1.0, totalLiabilities = 0.0, netAssets = 1.0),
                AssetSnapshot(id = 2L, timestamp = 200L, date = "2025-11-14", totalAssets = 2.0, totalLiabilities = 0.0, netAssets = 2.0),
                AssetSnapshot(id = 3L, timestamp = 300L, date = "2026-13-01", totalAssets = 3.0, totalLiabilities = 0.0, netAssets = 3.0)
            ),
            snapshotDetails = listOf(
                detail(10L, 2L),  // 挂在保留快照上：留下
                detail(11L, 1L),  // 挂在同日被去重快照上：丢弃
                detail(12L, 3L),  // 挂在日期非法快照上：丢弃
                detail(13L, 99L)  // 孤儿明细：丢弃
            ),
            dividends = listOf(
                Dividend(id = 1, symbol = "sh600519", name = "贵州茅台", amount = 1.0, date = "2026-13-01"),
                Dividend(id = 2, symbol = "sh600519", name = "贵州茅台", amount = 2.0, date = "2025-06-01", payDate = "2026-99-01")
            ),
            transactions = listOf(
                Transaction(id = 3L, symbol = "sh600519", name = "贵州茅台", type = "BUY", quantity = 100.0, price = 1688.88, date = "2026-02-30", fee = 5.0),
                Transaction(id = 4L, symbol = "sh600519", name = "贵州茅台", type = "BUY", quantity = 50.0, price = 1600.0, date = "2025-05-01", fee = 8.0)
            )
        )

        val snapSlot = slot<List<AssetSnapshot>>()
        val detailSlot = slot<List<AssetSnapshotDetail>>()
        val dividendSlot = slot<List<Dividend>>()
        val transactionSlot = slot<List<Transaction>>()
        coEvery { snapshotDao.insertAllSnapshots(capture(snapSlot)) } answers { calls.add("insert.snapshots") }
        coEvery { snapshotDao.insertAllSnapshotDetails(capture(detailSlot)) } answers { calls.add("insert.snapshotDetails") }
        coEvery { dividendDao.insertAll(capture(dividendSlot)) } answers { calls.add("insert.dividends") }
        coEvery { transactionDao.insertAll(capture(transactionSlot)) } answers { calls.add("insert.transactions") }

        manager.restore(payload)

        // 事务步骤不变：该清的照清、该写的照写（只是写入的是清洗后的数据）
        assertEquals(expectedOneRound, calls)
        assertEquals("同日重复快照只留 timestamp 最大的 id=2，脏日期 id=3 丢弃", listOf(2L), snapSlot.captured.map { it.id })
        assertEquals("只留挂在保留快照上的明细", listOf(10L), detailSlot.captured.map { it.id })
        assertEquals("分红脏日期整行丢弃，发放日非法只置空", listOf(2), dividendSlot.captured.map { it.id })
        assertNull("发放日非法的 id=2 必须置空", dividendSlot.captured.single().payDate)
        assertEquals("流水脏日期丢弃", listOf(4L), transactionSlot.captured.map { it.id })
    }

    @Test
    fun `备份校验与findDuplicate口径不同_同五字段两笔流水不被拒收也不被去重`() = runBlocking {
        // findDuplicate 是导入期的「五字段等值」去重（symbol|type|quantity|price|date，不含 name/fee）。
        // 备份恢复不采用该键：同一天同价同量的两笔真实分批成交是合法的，按它去重会误删。
        // BackupCodec 只拦主键重复 / dividend.(symbol,date) 重复；恢复清洗也不按五字段去重。
        val first = Transaction(
            id = 3L, symbol = "sh600519", name = "贵州茅台", type = "BUY",
            quantity = 100.0, price = 1688.88, date = "2025-05-01", fee = 5.0
        )
        val second = first.copy(id = 4L, fee = 8.0) // 五字段完全相同，仅 id 与 fee 不同
        val payload = samplePayload().copy(transactions = listOf(first, second))

        val decoded = BackupCodec.decode(BackupCodec.encode(payload))
        assertEquals("备份校验不得按 findDuplicate 五字段键判重", 2, decoded.transactions.size)

        val captured = slot<List<Transaction>>()
        coEvery { transactionDao.insertAll(capture(captured)) } answers { calls.add("insert.transactions") }
        manager.restore(decoded)
        assertEquals("恢复清洗也不得按五字段去重", listOf(3L, 4L), captured.captured.map { it.id })
    }

    @Test
    fun `buildPayload_从七个DAO读全表`() = runBlocking {
        val expected = samplePayload()
        coEvery { assetDao.getAllAssetsSync() } returns expected.assets
        coEvery { snapshotDao.getAllSnapshotsSync() } returns expected.snapshots
        coEvery { snapshotDao.getAllSnapshotDetailsSync() } returns expected.snapshotDetails
        coEvery { dividendDao.getAllSync() } returns expected.dividends
        coEvery { transactionDao.getAllTransactionsSync() } returns expected.transactions
        coEvery { stockBasicDao.getAll() } returns expected.stockBasics
        coEvery { fundNavCacheDao.getAll() } returns expected.fundNavCaches

        val payload = manager.buildPayload()

        assertEquals(BACKUP_FORMAT_VERSION, payload.formatVersion)
        assertTrue(payload.exportedAt > 0L)
        assertEquals(expected.assets, payload.assets)
        assertEquals(expected.snapshots, payload.snapshots)
        assertEquals(expected.snapshotDetails, payload.snapshotDetails)
        assertEquals(expected.dividends, payload.dividends)
        assertEquals(expected.transactions, payload.transactions)
        assertEquals(expected.stockBasics, payload.stockBasics)
        assertEquals(expected.fundNavCaches, payload.fundNavCaches)
    }

    // ------------------------------------------------------------------
    // B5：buildPayload 必须走只读事务（7 次查询在同一一致性快照里）
    // ------------------------------------------------------------------

    @Test
    fun `buildPayload_七次查询包在withTransaction只读事务里`() = runBlocking {
        coEvery { assetDao.getAllAssetsSync() } returns emptyList()
        coEvery { snapshotDao.getAllSnapshotsSync() } returns emptyList()
        coEvery { snapshotDao.getAllSnapshotDetailsSync() } returns emptyList()
        coEvery { dividendDao.getAllSync() } returns emptyList()
        coEvery { transactionDao.getAllTransactionsSync() } returns emptyList()
        coEvery { stockBasicDao.getAll() } returns emptyList()
        coEvery { fundNavCacheDao.getAll() } returns emptyList()

        manager.buildPayload()

        // withTransaction 的实现就是 beginTransaction / setTransactionSuccessful / endTransaction。
        // 断言这三次调用，等价于断言 7 次查询都落在同一事务里（而不是 7 个各自独立的读）。
        verify(exactly = 1) { db.beginTransaction() }
        verify(exactly = 1) { db.setTransactionSuccessful() }
        verify(exactly = 1) { db.endTransaction() }
    }

    // ------------------------------------------------------------------
    // B3 支撑：summaryOf / hasSameIdentity 纯函数（二次摘要比对的可测落点）
    // ------------------------------------------------------------------

    @Test
    fun `summaryOf_从载荷重算的摘要与summary解析一致`() {
        val payload = samplePayload()
        assertEquals(BackupCodec.summary(BackupCodec.encode(payload)), BackupCodec.summaryOf(payload))
    }

    @Test
    fun `hasSameIdentity_导出时间或任一表条数变化即判定不是同一份备份`() {
        val payload = samplePayload()
        val cached = BackupCodec.summaryOf(payload)
        assertTrue(BackupCodec.hasSameIdentity(payload, cached))

        assertFalse(
            "导出时间变了必须拒绝",
            BackupCodec.hasSameIdentity(payload, cached.copy(exportedAt = cached.exportedAt + 1))
        )
        assertFalse(
            "格式版本变了必须拒绝",
            BackupCodec.hasSameIdentity(payload, cached.copy(formatVersion = cached.formatVersion + 1))
        )
        assertFalse(
            "资产条数变了必须拒绝",
            BackupCodec.hasSameIdentity(payload, cached.copy(assetCount = cached.assetCount + 1))
        )
        assertFalse(
            "快照明细条数变了必须拒绝",
            BackupCodec.hasSameIdentity(payload, cached.copy(snapshotDetailCount = cached.snapshotDetailCount + 1))
        )
        assertFalse(
            "基金净值缓存条数变了必须拒绝",
            BackupCodec.hasSameIdentity(payload, cached.copy(fundNavCacheCount = cached.fundNavCacheCount + 1))
        )
        // dbVersion 只是排查元信息，不纳入身份判定
        assertTrue(BackupCodec.hasSameIdentity(payload, cached.copy(dbVersion = -1)))
    }

    // ------------------------------------------------------------------
    // B8：坏数据防御负向用例
    // ------------------------------------------------------------------

    @Test
    fun `encode_含NaN_抛InvalidBackupException而不是JSONException`() {
        val payload = samplePayload().let { p ->
            p.copy(assets = listOf(p.assets.first().copy(balance = Double.NaN)))
        }
        val e = assertThrows(InvalidBackupException::class.java) { BackupCodec.encode(payload) }
        assertTrue(e.message?.contains("NaN") == true)
    }

    @Test
    fun `encode_含Infinity_抛InvalidBackupException`() {
        val payload = samplePayload().let { p ->
            p.copy(assets = listOf(p.assets.first().copy(currentPrice = Double.POSITIVE_INFINITY)))
        }
        assertThrows(InvalidBackupException::class.java) { BackupCodec.encode(payload) }
    }

    @Test
    fun `decode_1e400超范围数字_抛InvalidBackupException而不是静默写Infinity`() {
        val json = JSONObject().apply {
            put("formatVersion", BACKUP_FORMAT_VERSION)
            put(
                "assets",
                JSONArray().put(JSONObject().apply {
                    put("id", 1L)
                    put("name", "x")
                    put("type", "STOCK")
                    put("account", "a")
                    // org.json 把 1e400 解析成 BigDecimal，toDouble() 会溢出成 Infinity
                    put("balance", java.math.BigDecimal("1e400"))
                })
            )
        }.toString()
        assertThrows(InvalidBackupException::class.java) { BackupCodec.decode(json) }
    }

    @Test
    fun `decode_formatVersion为小数1_9_抛InvalidBackupException不能截成1放行`() {
        val json = "{\"formatVersion\":1.9,\"assets\":[]}"
        assertThrows(InvalidBackupException::class.java) { BackupCodec.decode(json) }
        assertThrows(InvalidBackupException::class.java) { BackupCodec.summary(json) }
    }

    @Test
    fun `decode_缺id_抛InvalidBackupException而不是回退0`() {
        val json = JSONObject().apply {
            put("formatVersion", BACKUP_FORMAT_VERSION)
            put(
                "assets",
                JSONArray().put(JSONObject().apply {
                    put("name", "无 id 的资产")
                    put("type", "STOCK")
                    put("account", "a")
                })
            )
        }.toString()
        val e = assertThrows(InvalidBackupException::class.java) { BackupCodec.decode(json) }
        assertTrue(e.message?.contains("id") == true)
    }

    @Test
    fun `decode_快照明细缺snapshotId或assetId_抛InvalidBackupException`() {
        listOf("snapshotId", "assetId").forEach { missing ->
            val row = JSONObject().apply {
                put("id", 7L)
                put("snapshotId", 1L)
                put("assetId", 1L)
                put("assetName", "x")
                put("assetType", "STOCK")
                // balance/price/totalValue 现在是必填项（见 decodeSnapshotDetail）：
                // 不填的话这条用例会因为「缺 balance」而不是「缺 snapshotId/assetId」
                // 变红——那就测不到本用例真正想钉的东西了。
                put("balance", 1.0)
                put("price", 1.0)
                put("totalValue", 1.0)
                remove(missing)
            }
            val json = JSONObject().apply {
                put("formatVersion", BACKUP_FORMAT_VERSION)
                put("snapshots", JSONArray().put(JSONObject().apply {
                    put("id", 1L)
                    put("timestamp", 1L)
                    put("date", "2025-01-01")
                    // 同上：快照的三个合计字段现在必填，缺了会在解析快照时就抛错
                    put("totalAssets", 1.0)
                    put("totalLiabilities", 0.0)
                    put("netAssets", 1.0)
                }))
                put("snapshotDetails", JSONArray().put(row))
            }.toString()
            // 必须指名缺的字段，不能只是「随便抛了个东西」
            val e = assertThrows(InvalidBackupException::class.java) { BackupCodec.decode(json) }
            assertTrue("错误信息应指出缺 $missing，实际：${e.message}", e.message?.contains(missing) == true)
        }
    }

    // ------------------------------------------------------------------
    // 快照字段的必填 / 宽容边界（与 decodeAsset 的严格口径对齐）
    // ------------------------------------------------------------------

    /**
     * 一份只有快照两张表有内容的合法 v1 备份。
     *
     * 7 张表键必须齐全（[BackupCodec.decode] 末尾的 requireAllTables 会拒绝缺表），
     * 所以其余 5 张一律给空数组。
     */
    private fun snapshotOnlyJson(
        snapshotExtra: JSONObject.() -> Unit = {},
        detailExtra: JSONObject.() -> Unit = {}
    ): String = JSONObject().apply {
        put("formatVersion", BACKUP_FORMAT_VERSION)
        put("assets", JSONArray())
        put("snapshots", JSONArray().put(JSONObject().apply {
            put("id", 1L)
            put("timestamp", 1L)
            put("date", "2025-01-01")
            put("totalAssets", 100.0)
            put("totalLiabilities", 0.0)
            put("netAssets", 100.0)
            snapshotExtra()
        }))
        put("snapshotDetails", JSONArray().put(JSONObject().apply {
            put("id", 7L)
            put("snapshotId", 1L)
            put("assetId", 1L)
            put("assetName", "x")
            put("assetType", "STOCK")
            put("balance", 1.0)
            put("price", 10.0)
            put("totalValue", 10.0)
            detailExtra()
        }))
        put("dividends", JSONArray())
        put("transactions", JSONArray())
        put("stockBasics", JSONArray())
        put("fundNavCaches", JSONArray())
    }.toString()

    @Test
    fun `decode_快照缺netAssets_抛InvalidBackupException而不是静默变0`() {
        // 缺 netAssets 若按 0 兜底，恢复后整段净值曲线归零，用户却以为恢复成功
        listOf("totalAssets", "totalLiabilities", "netAssets").forEach { missing ->
            val json = JSONObject().apply {
                put("formatVersion", BACKUP_FORMAT_VERSION)
                put("snapshots", JSONArray().put(JSONObject().apply {
                    put("id", 1L)
                    put("timestamp", 1L)
                    put("date", "2025-01-01")
                    put("totalAssets", 100.0)
                    put("totalLiabilities", 0.0)
                    put("netAssets", 100.0)
                    remove(missing)
                }))
                put("snapshotDetails", JSONArray())
            }.toString()
            val e = assertThrows(InvalidBackupException::class.java) { BackupCodec.decode(json) }
            assertTrue("应指名缺 $missing，实际：${e.message}", e.message?.contains(missing) == true)
        }
    }

    @Test
    fun `decode_快照明细缺balance_price_totalValue_抛InvalidBackupException`() {
        listOf("balance", "price", "totalValue").forEach { missing ->
            val json = JSONObject().apply {
                put("formatVersion", BACKUP_FORMAT_VERSION)
                put("snapshots", JSONArray().put(JSONObject().apply {
                    put("id", 1L)
                    put("timestamp", 1L)
                    put("date", "2025-01-01")
                    put("totalAssets", 100.0)
                    put("totalLiabilities", 0.0)
                    put("netAssets", 100.0)
                }))
                put("snapshotDetails", JSONArray().put(JSONObject().apply {
                    put("id", 7L)
                    put("snapshotId", 1L)
                    put("assetId", 1L)
                    put("assetName", "x")
                    put("assetType", "STOCK")
                    put("balance", 1.0)
                    put("price", 10.0)
                    put("totalValue", 10.0)
                    remove(missing)
                }))
            }.toString()
            val e = assertThrows(InvalidBackupException::class.java) { BackupCodec.decode(json) }
            assertTrue("应指名缺 $missing，实际：${e.message}", e.message?.contains(missing) == true)
        }
    }

    @Test
    fun `decode_快照缺分类小计与遗留成本字段_仍可解码且按0处理`() {
        // 分类小计（stock/fund/crypto/bankDeposit 的 value/cost）与遗留成本字段
        // （totalCost/totalProfit/yieldRate 及明细的 cost/profit/yieldRate）**保持宽容**。
        //
        // 注意这里的理由**不是**「老备份里可能没有这类字段」——那是错的：encodeSnapshot 自
        // 备份功能首版（d3825c4）起就无条件 put 了全部 17 个字段，BACKUP_FORMAT_VERSION 至今
        // 仍是 1 且 parseRoot 拒绝 >1 / <1，所以本 App 任何一版导出的备份都带着它们。
        // 宽容的正当理由是「代价取舍」：能改变钱数的三个合计字段（totalAssets /
        // totalLiabilities / netAssets）已经必填，历史曲线只从它们取值；切片字段仅用于
        // 按类型占比的饼图，缺失按 0 处理不改变任何金额合计，而成必填只会把「少一个不参与
        // 计算的字段」升级成整包拒绝恢复。
        val decoded = BackupCodec.decode(snapshotOnlyJson())
        val s = decoded.snapshots.single()
        assertEquals(100.0, s.netAssets, 1e-9)
        assertEquals(0.0, s.stockValue, 1e-9)
        assertEquals(0.0, s.cryptoValue, 1e-9)
        assertEquals(0.0, s.bankDepositCost, 1e-9)
        assertEquals(0.0, s.yieldRate, 1e-9)
        val d = decoded.snapshotDetails.single()
        assertEquals(10.0, d.totalValue, 1e-9)
        assertEquals(0.0, d.cost, 1e-9)
        assertEquals(0.0, d.profit, 1e-9)
        assertEquals(0.0, d.yieldRate, 1e-9)
    }

    @Test
    fun `decode_快照必填字段_本App导出的备份一定带着它们`() {
        // 向后兼容依据（与 decodeAsset 同一条推理链）：导出侧 encodeSnapshot/encodeSnapshotDetail
        // 对这三个字段是无条件 put（没有 if、没有 putDoubleOrNull），且 encode 的输出必须能被
        // decode 原样读回 —— 这条用例就是那半句的机器证明。
        val p = samplePayload()
        assertEquals(p.snapshots, BackupCodec.decode(BackupCodec.encode(p)).snapshots)
        assertEquals(p.snapshotDetails, BackupCodec.decode(BackupCodec.encode(p)).snapshotDetails)
    }

    // ------------------------------------------------------------------
    // v19 新增：快照 exchangeRate 导出/导入兼容
    // ------------------------------------------------------------------

    @Test
    fun `encode_快照exchangeRate写入JSON_有值与null都保留`() {
        val withRate = samplePayload().copy(
            snapshots = listOf(samplePayload().snapshots.single().copy(exchangeRate = 7.31))
        )
        val root = JSONObject(BackupCodec.encode(withRate))
        val row = root.getJSONArray("snapshots").getJSONObject(0)
        assertTrue("导出必须包含 exchangeRate 键", row.has("exchangeRate"))
        assertEquals(7.31, row.getDouble("exchangeRate"), 1e-9)

        val withoutRate = samplePayload().copy(
            snapshots = listOf(samplePayload().snapshots.single().copy(exchangeRate = null))
        )
        val nullRow = JSONObject(BackupCodec.encode(withoutRate))
            .getJSONArray("snapshots").getJSONObject(0)
        assertTrue("null 值也必须显式写为 null 键", nullRow.has("exchangeRate"))
        assertTrue(nullRow.isNull("exchangeRate"))
    }

    @Test
    fun `decode_新备份exchangeRate_正确还原数值与null`() {
        val payload = samplePayload().copy(
            snapshots = listOf(
                samplePayload().snapshots.single().copy(id = 1L, exchangeRate = 7.31),
                samplePayload().snapshots.single().copy(id = 2L, exchangeRate = null)
            )
        )
        val decoded = BackupCodec.decode(BackupCodec.encode(payload))
        assertEquals(7.31, decoded.snapshots.first { it.id == 1L }.exchangeRate!!, 1e-9)
        assertNull(decoded.snapshots.first { it.id == 2L }.exchangeRate)
    }

    @Test
    fun `decode_旧v1备份缺exchangeRate_仍可恢复且按null处理`() {
        // 旧版 App 导出的 v1 备份：snapshots 行里没有 exchangeRate 字段。
        val json = JSONObject().apply {
            put("formatVersion", 1)
            put("dbVersion", 18)
            put("exportedAt", 1L)
            put("assets", JSONArray())
            put("snapshots", JSONArray().put(JSONObject().apply {
                put("id", 1L)
                put("timestamp", 1L)
                put("date", "2025-01-01")
                put("totalAssets", 100.0)
                put("totalLiabilities", 0.0)
                put("netAssets", 100.0)
            }))
            put("snapshotDetails", JSONArray())
            put("dividends", JSONArray())
            put("transactions", JSONArray())
            put("stockBasics", JSONArray())
            put("fundNavCaches", JSONArray())
        }.toString()
        val decoded = BackupCodec.decode(json)
        assertEquals(1, decoded.formatVersion)
        assertEquals(100.0, decoded.snapshots.single().netAssets, 1e-9)
        assertNull("旧备份缺 exchangeRate 必须按 null 恢复，不得回填为 0", decoded.snapshots.single().exchangeRate)
    }

    // ------------------------------------------------------------------
    // v19：分红唯一键扩容（同一天同一标的多笔分红）
    // ------------------------------------------------------------------

    @Test
    fun `同一天同一标的多笔分红_备份导出导入均可保留`() {
        val base = samplePayload().dividends.first().copy(
            id = 1, symbol = "sh600519", date = "2025-06-01",
            amount = 10.0, payDate = null, isManual = false
        )
        val payload = samplePayload().copy(
            dividends = listOf(
                base,
                base.copy(id = 2, amount = 2.5),
                base.copy(id = 3, amount = 10.0, payDate = "2025-06-20")
            )
        )
        val decoded = BackupCodec.decode(BackupCodec.encode(payload))
        assertEquals("同一天同一标的的多笔分红不得被备份校验拒收", 3, decoded.dividends.size)
    }

    @Test
    fun `同一天同一标的多笔分红_完全相同的行仍被业务键拒绝`() {
        val base = samplePayload().dividends.first().copy(
            id = 1, symbol = "sh600519", date = "2025-06-01",
            amount = 10.0, payDate = null, isManual = false
        )
        val payload = samplePayload().copy(
            dividends = listOf(base, base.copy(id = 2))
        )
        val e = assertThrows(InvalidBackupException::class.java) {
            BackupCodec.decode(BackupCodec.encode(payload))
        }
        assertTrue(e.message?.contains("重复主键") == true)
    }

    // ------------------------------------------------------------------
    // 分红 / 流水 / 基金净值缓存的必填边界
    // （QA 点出的 4 个「会让用户钱数错」的字段）
    // ------------------------------------------------------------------

    /**
     * 一份只有 [table] 有内容的合法 v1 备份。
     *
     * 7 张表键必须齐全（`BackupCodec.decode` 末尾的 requireAllTables 会拒绝缺表），
     * 所以其余 6 张一律给空数组。
     */
    private fun singleRowJson(table: String, row: JSONObject): String = JSONObject().apply {
        put("formatVersion", BACKUP_FORMAT_VERSION)
        listOf(
            "assets", "snapshots", "snapshotDetails", "dividends",
            "transactions", "stockBasics", "fundNavCaches"
        ).forEach { key ->
            put(key, if (key == table) JSONArray().put(row) else JSONArray())
        }
    }.toString()

    @Test
    fun `decode_分红缺amount_抛InvalidBackupException`() {
        // amount 缺失回退 0 = 这笔分红收入凭空消失（收息进度/累计分红一起少算），
        // 而恢复过程一路「成功」，用户看不出差别。encodeDividend 无条件 put 它、
        // 版本恒为 1、编码器唯一 → 缺它不可能是本 App 导出的文件。
        val e = assertThrows(InvalidBackupException::class.java) {
            BackupCodec.decode(
                singleRowJson(
                    "dividends",
                    JSONObject().apply {
                        put("id", 1)
                        put("symbol", "sh600519")
                        put("name", "贵州茅台")
                        put("date", "2025-01-01")
                        put("isManual", false)
                    }
                )
            )
        }
        assertTrue("错误信息应指出缺 amount，实际：${e.message}", e.message?.contains("amount") == true)
    }

    @Test
    fun `decode_交易缺quantity或price_抛InvalidBackupException`() {
        // 回退 0 的三重后果：成本算错、去重键（symbol|type|quantity|price|date）全错、
        // 0 量 0 价的行被 applyBuy 读成 0 成本持仓。
        listOf("quantity", "price").forEach { missing ->
            val row = JSONObject().apply {
                put("id", 1L)
                put("symbol", "sh600519")
                put("name", "贵州茅台")
                put("type", "BUY")
                put("quantity", 100.0)
                put("price", 10.0)
                put("date", "2025-01-01")
                put("fee", 5.0)
                remove(missing)
            }
            val e = assertThrows(InvalidBackupException::class.java) {
                BackupCodec.decode(singleRowJson("transactions", row))
            }
            assertTrue("错误信息应指出缺 $missing，实际：${e.message}", e.message?.contains(missing) == true)
        }
    }

    @Test
    fun `decode_交易缺fee_仍可解码且按0处理`() {
        // fee 只是成本的加项：缺它不会改变数量/价格这两个结构性字段，
        // 且真实账单里「没有手续费列」本就是合法情况（导入侧同样按 0 处理）。
        val json = singleRowJson(
            "transactions",
            JSONObject().apply {
                put("id", 1L)
                put("symbol", "sh600519")
                put("name", "贵州茅台")
                put("type", "BUY")
                put("quantity", 100.0)
                put("price", 10.0)
                put("date", "2025-01-01")
            }
        )
        assertEquals(0.0, BackupCodec.decode(json).transactions.single().fee, 1e-9)
    }

    @Test
    fun `decode_基金净值缓存缺nav_仍可解码且按0处理_派生缓存不阻断整包恢复`() {
        // fund_nav_cache 是派生缓存（净值可从网络重建）：缺 nav 的代价是「一次估值偏低」，
        // 改成必填的代价却是「一行坏缓存让整包拒绝恢复」。两者不对称，这里保持宽容，
        // 理由见 BackupCodec.decodeFundNavCache 的 KDoc。
        val json = singleRowJson(
            "fundNavCaches",
            JSONObject().apply {
                put("code", "f000001")
                put("name", "华夏成长")
                put("navDate", "2025-01-01")
                put("fetchedAt", 1L)
            }
        )
        val decoded = BackupCodec.decode(json)
        assertEquals(0.0, decoded.fundNavCaches.single().nav, 1e-9)
    }

    @Test
    fun `decode_重复主键_抛InvalidBackupException`() {
        val p = samplePayload()
        val duplicated = p.copy(assets = listOf(p.assets.first(), p.assets.first()))
        val e = assertThrows(InvalidBackupException::class.java) {
            BackupCodec.decode(BackupCodec.encode(duplicated))
        }
        assertTrue(e.message?.contains("重复主键") == true)
    }

    @Test
    fun `decode_重复资产代码主键_抛InvalidBackupException`() {
        val p = samplePayload()
        val duplicated = p.copy(stockBasics = listOf(p.stockBasics.first(), p.stockBasics.first()))
        assertThrows(InvalidBackupException::class.java) {
            BackupCodec.decode(BackupCodec.encode(duplicated))
        }
    }

    @Test
    fun `decode_孤儿snapshotId不强制拒绝_现网库可能已有孤儿明细`() {
        val p = samplePayload()
        val orphan = p.copy(snapshotDetails = listOf(p.snapshotDetails.first().copy(snapshotId = 999L)))
        // snapshotId 与 assetId 同口径：只要求必填，不校验引用一致性。现网库因同日覆盖 / 去重
        // 只删快照不删明细，会真实产生孤儿；强校验会锁死恢复。原行原值必须保留、不得过滤，
        // 否则 summary():150 按数组长度数、hasSameIdentity():189 比对 count 会误判「文件被换过」。
        val json = BackupCodec.encode(orphan)
        val decoded = BackupCodec.decode(json)
        assertEquals(orphan, decoded)
        assertTrue(BackupCodec.hasSameIdentity(decoded, BackupCodec.summary(json)))
    }

    @Test
    fun `decode_孤儿assetId不强制拒绝_现网库可能已有孤儿明细`() {
        val p = samplePayload()
        val withOrphanAssetId = p.copy(
            snapshotDetails = listOf(p.snapshotDetails.first().copy(assetId = 999L))
        )
        // assetId 只要求必填，不校验资产引用：否则有历史孤儿明细的用户连备份都导不出来
        assertEquals(withOrphanAssetId, BackupCodec.decode(BackupCodec.encode(withOrphanAssetId)))
    }
}
