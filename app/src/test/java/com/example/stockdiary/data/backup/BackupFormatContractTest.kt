package com.example.stockdiary.data.backup

import com.example.stockdiary.database.Asset
import com.example.stockdiary.database.AssetSnapshot
import com.example.stockdiary.database.AssetSnapshotDetail
import com.example.stockdiary.database.AssetType
import com.example.stockdiary.database.Dividend
import com.example.stockdiary.database.FundNavCache
import com.example.stockdiary.database.StockBasic
import com.example.stockdiary.database.Transaction
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 备份格式契约：**新增表或新增必填字段必须升 [BACKUP_FORMAT_VERSION]**。
 *
 * 为什么必须钉死：旧版 App 的 [BackupCodec.decode] 对未知表/未知字段是忽略的
 * （为了兼容旧备份的缺失字段）。若 v2 新增了表/字段却忘记升 `BACKUP_FORMAT_VERSION`，
 * 新备份在旧版本上会被「成功恢复」但静默丢掉新增数据——比明确报错危险得多。
 *
 * 本测试把 v1 的顶层键、每张表每行的字段键集合全部锚定：任何编码侧增删字段都会立刻红灯，
 * 提示改动者同时升版本并在 decode 侧保留旧版本兼容。改契约时必须同步更新本文件与
 * [BACKUP_FORMAT_VERSION]（版本号本身也单独钉死，防止无感升级/降级）。
 */
class BackupFormatContractTest {

    private val expectedVersion = 3

    // v3：新增顶层 `prefs` 节（折算日 / 拆分标记）。它不是表，不进 expectedTableFields，
    // 但属于顶层键——再增删顶层键仍必须升版本。
    private val expectedRootKeys = setOf(
        "formatVersion",
        "dbVersion",
        "exportedAt",
        "assets",
        "snapshots",
        "snapshotDetails",
        "dividends",
        "transactions",
        "stockBasics",
        "fundNavCaches",
        "prefs"
    )

    private val expectedTableFields = mapOf(
        "assets" to setOf(
            "id", "name", "type", "symbol", "account", "balance", "purchasePrice",
            "currentPrice", "currency", "lastSyncTime", "lastUpdateTime", "notes",
            "interestRate", "dueDate", "millionCopiesIncome", "isEarnLocked"
        ),
        "snapshots" to setOf(
            "id", "timestamp", "date", "totalAssets", "totalLiabilities", "netAssets",
            "totalCost", "totalProfit", "yieldRate", "stockValue", "fundValue",
            "cryptoValue", "bankDepositValue", "stockCost", "fundCost", "cryptoCost",
            "bankDepositCost", "exchangeRate"
        ),
        "snapshotDetails" to setOf(
            "id", "snapshotId", "assetId", "assetName", "assetType", "balance",
            "price", "totalValue", "cost", "profit", "yieldRate"
        ),
        "dividends" to setOf(
            "id", "symbol", "name", "amount", "date", "payDate", "isManual"
        ),
        "transactions" to setOf(
            "id", "symbol", "name", "type", "quantity", "price", "date", "fee"
        ),
        "stockBasics" to setOf(
            "code", "name", "market", "listDate", "isETF"
        ),
        "fundNavCaches" to setOf(
            "code", "name", "nav", "changePercent", "navDate",
            "millionCopiesIncome", "fetchedAt"
        )
    )

    private fun oneRowPayload(): BackupPayload = BackupPayload(
        formatVersion = BACKUP_FORMAT_VERSION,
        dbVersion = 19,
        exportedAt = 1_700_000_000_000L,
        assets = listOf(
            Asset(
                id = 1L,
                name = "贵州茅台",
                type = AssetType.STOCK,
                symbol = "sh600519",
                account = "默认",
                balance = 100.0,
                purchasePrice = 1600.0,
                currentPrice = 1700.0,
                currency = "CNY",
                lastSyncTime = 1L,
                lastUpdateTime = 2L,
                notes = "备注",
                interestRate = 0.01,
                dueDate = "2026-12-31",
                millionCopiesIncome = 1.2,
                isEarnLocked = true
            )
        ),
        snapshots = listOf(
            AssetSnapshot(
                id = 1L,
                timestamp = 1_700_000_000_000L,
                date = "2025-11-14",
                totalAssets = 200.0,
                totalLiabilities = 10.0,
                netAssets = 190.0,
                totalCost = 150.0,
                totalProfit = 40.0,
                yieldRate = 26.6,
                stockValue = 200.0,
                fundValue = 0.0,
                cryptoValue = 0.0,
                bankDepositValue = 0.0,
                stockCost = 150.0,
                fundCost = 0.0,
                cryptoCost = 0.0,
                bankDepositCost = 0.0,
                exchangeRate = 7.25
            )
        ),
        snapshotDetails = listOf(
            AssetSnapshotDetail(
                id = 1L,
                snapshotId = 1L,
                assetId = 1L,
                assetName = "贵州茅台",
                assetType = AssetType.STOCK,
                balance = 0.1,
                price = 1700.0,
                totalValue = 170.0,
                cost = 160.0,
                profit = 10.0,
                yieldRate = 6.25
            )
        ),
        dividends = listOf(
            Dividend(
                id = 1,
                symbol = "sh600519",
                name = "贵州茅台",
                amount = 10.0,
                date = "2025-06-01",
                payDate = "2025-06-20",
                isManual = false
            )
        ),
        transactions = listOf(
            Transaction(
                id = 1L,
                symbol = "sh600519",
                name = "贵州茅台",
                type = "BUY",
                quantity = 0.1,
                price = 1688.0,
                date = "2025-05-01",
                fee = 5.0
            )
        ),
        stockBasics = listOf(
            StockBasic(
                code = "sh600519",
                name = "贵州茅台",
                market = "sh",
                listDate = "2001-08-27",
                isETF = false
            )
        ),
        fundNavCaches = listOf(
            FundNavCache(
                code = "000306",
                name = "某基金",
                nav = 1.2,
                changePercent = 0.5,
                navDate = "2025-11-14",
                millionCopiesIncome = 1.0,
                fetchedAt = 100L
            )
        ),
        prefs = PrefsSection(
            splitDates = mapOf("sz161226" to "2025-05-13"),
            splitFlags = mapOf("sz161226" to true)
        )
    )

    /** v3 的 `prefs` 节内部键集合：再增删子键同样意味着备份布局变更。 */
    private val expectedPrefsKeys = setOf("splitDates", "splitFlags")

    @Test
    fun `BACKUP_FORMAT_VERSION 锚定为 3_改动需同步更新契约与兼容逻辑`() {
        assertEquals(
            "备份布局变更必须显式升 BACKUP_FORMAT_VERSION 并更新本契约测试",
            expectedVersion,
            BACKUP_FORMAT_VERSION
        )
    }

    @Test
    fun `编码后的顶层键固定_新增表必须升 BACKUP_FORMAT_VERSION`() {
        val root = JSONObject(BackupCodec.encode(oneRowPayload()))
        val actualKeys = root.keys().asSequence().toSet()

        assertEquals(
            "顶层键变化说明备份表结构变更：新增表必须升 BACKUP_FORMAT_VERSION 并在 decode 保留旧版兼容",
            expectedRootKeys,
            actualKeys
        )
    }

    @Test
    fun `七张表每行字段集合固定_新增必填字段必须升 BACKUP_FORMAT_VERSION`() {
        val root = JSONObject(BackupCodec.encode(oneRowPayload()))
        for ((table, expectedFields) in expectedTableFields) {
            val array = root.getJSONArray(table)
            assertEquals("契约样本每张表应恰好 1 行，表 $table", 1, array.length())
            val row = array.getJSONObject(0)
            val actualFields = row.keys().asSequence().toSet()
            assertEquals(
                "表 $table 的字段集合变化：新增必填字段/删除字段必须升 BACKUP_FORMAT_VERSION，避免新备份在旧版本静默丢字段",
                expectedFields,
                actualFields
            )
        }
    }

    @Test
    fun `流式 encodeTo 与 encode 的顶层键和行字段完全一致`() {
        val payload = oneRowPayload()
        val root = JSONObject(BackupCodec.encode(payload))
        val streamed = java.io.StringWriter().also { BackupCodec.encodeTo(payload, it) }.toString()
        val streamedRoot = JSONObject(streamed)

        assertEquals(root.keys().asSequence().toSet(), streamedRoot.keys().asSequence().toSet())
        for (table in expectedTableFields.keys) {
            val a = root.getJSONArray(table).getJSONObject(0)
            val b = streamedRoot.getJSONArray(table).getJSONObject(0)
            assertEquals(table, a.keys().asSequence().toSet(), b.keys().asSequence().toSet())
        }
        assertEquals(
            "prefs 节在 encode 与 encodeTo 两条路径必须完全一致",
            root.getJSONObject("prefs").toString(),
            streamedRoot.getJSONObject("prefs").toString()
        )
    }

    @Test
    fun `prefs 节内部键集合固定_新增子键必须升 BACKUP_FORMAT_VERSION`() {
        val root = JSONObject(BackupCodec.encode(oneRowPayload()))
        val prefs = root.getJSONObject("prefs")
        assertEquals(expectedPrefsKeys, prefs.keys().asSequence().toSet())
        assertEquals("splitDates 应为 symbol→日期 的对象", "2025-05-13", prefs.getJSONObject("splitDates").getString("sz161226"))
        assertEquals("splitFlags 应为 symbol→true 的对象", true, prefs.getJSONObject("splitFlags").getBoolean("sz161226"))
    }

    @Test
    fun `更高格式版本备份必须拒绝恢复而不是静默丢弃`() {
        val json = BackupCodec.encode(oneRowPayload().copy(formatVersion = BACKUP_FORMAT_VERSION + 1))
        val error = org.junit.Assert.assertThrows(UnsupportedBackupVersionException::class.java) {
            BackupCodec.decode(json)
        }
        assertEquals(BACKUP_FORMAT_VERSION + 1, error.foundVersion)
        assertEquals(BACKUP_FORMAT_VERSION, error.supportedVersion)
        assertTrue(error.message.orEmpty().contains("升级应用"))
    }
}
