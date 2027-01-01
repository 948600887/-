package com.example.stockdiary.data.repository

import android.content.Context
import androidx.room.withTransaction
import com.example.stockdiary.data.calculator.SnapshotAnalyzer
import com.example.stockdiary.common.MarketClock
import com.example.stockdiary.data.repository.PriceSyncPreferencesManager
import com.example.stockdiary.data.price.SyncResult
import com.example.stockdiary.data.prefs.SnapshotFloorPointStore
import com.example.stockdiary.data.sync.TodaySnapshotReplaceReason
import com.example.stockdiary.data.sync.saveTodaySnapshotIfEligible
import com.example.stockdiary.data.sync.shouldCreateColdStartSnapshot
import com.example.stockdiary.data.sync.todaySnapshotReplaceReason
import com.example.stockdiary.database.Asset
import com.example.stockdiary.database.AssetDao
import com.example.stockdiary.database.AssetSnapshot
import com.example.stockdiary.database.AssetType
import com.example.stockdiary.database.SnapshotDao
import com.example.stockdiary.database.StockDatabase
import com.example.stockdiary.data.price.ExchangeRateManager
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkAll
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.time.LocalDate
import java.time.LocalDateTime
import java.util.concurrent.Executor

/**
 * QA 独立回归（2026-12-11「盘中点留着，有新快照就覆盖」口径）。
 *
 * 与工程师的 `SnapshotRepositoryAssetChangeGuardTest` **刻意不共用桩件与断言**：
 *
 * 1. 他的 `InMemorySnapshotStore` 只有**一个** `row` 变量，天生装不下两行，
 *    于是「同日仍 1 行」这条断言在假件上恒真 —— 证明不了 delete-before-insert 生效。
 *    这里换成**可装多行**的 `List` 实现：多留一行就真会看到 2 行，删错日期就真会丢别的日子的行。
 * 2. 他的端到端只断言「store 里的行」，没有验证**展示口径**。
 *    历史页/导出真正读的是 `SnapshotAnalyzer.normalizeForDisplay()`（同日按 timestamp
 *    去重后保留最新）。覆盖链是否真的收敿，必须以它为准 —— 他的用例没有走这一步。
 * 3. 他直接用 `AssetRepository.getInstance()`：那是 JVM 级单例，**dao 引用在首次构造时就被
 *    捕获**（AssetRepository.kt:767-775）。同一 JVM 里只要别的用例先构造过它，
 *    这里就会拿到别人的假 dao。本类改用反射构造（同 `RenameHistoryGuardTest`），与用例顺序无关。
 *
 * 覆盖的怀疑点（对应任务第 2/3/5/6 条）：
 * - 覆盖链端到端：10:30 盘中点 → 16:00 `saveTodaySnapshotIfEligible` → normalizeForDisplay 只剩收盘点；
 * - 12-18 后：10:00 刷新入口全时段落点，快照内容 = 当时市值（不再被 15:00 闸门跳过）；
 * - 自动路径零「手动修正」标记写入（该标记已随 12-19 手改保护作废整体删除，
 *   保底点身份改由 `SnapshotFloorPointStore` 记录，且任何后续写入都会清掉）；
 * - 完整性 / 时间戳两道保护仍在；
 * - `date` 由注入的 now 推导（跨零点按北京时间，且不再读 `MarketClock.todayKey()`）。
 */
class SnapshotIntradayOverlayQaTest {

    private val ctx = mockk<Context>(relaxed = true)
    private val mockDb = mockk<StockDatabase>(relaxed = true)
    private val snapshotDao = mockk<SnapshotDao>(relaxed = true)
    private val assetDao = mockk<AssetDao>(relaxed = true)
    private val prefs = mockk<PriceSyncPreferencesManager>(relaxed = true)
    private val txExecutor = mockk<Executor>()

    private val sunday = "2026-12-06"

    @Before
    fun setUp() {
        every { ctx.applicationContext } returns ctx
        every { txExecutor.execute(any()) } answers { firstArg<Runnable>().run() }

        mockkObject(StockDatabase)
        every { StockDatabase.getInstance(any()) } returns mockDb
        every { mockDb.snapshotDao() } returns snapshotDao
        every { mockDb.assetDao() } returns assetDao
        every { mockDb.transactionExecutor } returns txExecutor

        mockkObject(PriceSyncPreferencesManager)
        every { PriceSyncPreferencesManager.getInstance(any()) } returns prefs
        every { prefs.getLastFullSyncResult(any()) } returns null

        // 默认钉成周日 16:00；时区 / 跨零点用例单独改 now。
        mockkObject(MarketClock)
        every { MarketClock.now() } returns LocalDateTime.of(2026, 12, 6, 16, 0)
        every { MarketClock.todayKey() } returns sunday

        mockkObject(ExchangeRateManager)
        every { ExchangeRateManager.isKnownCurrency(any()) } returns true

        coEvery { assetDao.getAllAssetsSync() } returns listOf(deposit(1_000.0))
        coEvery { snapshotDao.getLatestSnapshot() } returns null
        coEvery { snapshotDao.insertSnapshot(any()) } returns 1L
    }

    @After
    fun tearDown() = unmockkAll()

    // ------------------------------------------------------------------ 覆盖链

    @Test
    fun `盘中点被收盘点覆盖_历史页展示口径只剩收盘点`() = runBlocking {
        // 假 DAO 换成「能装多行」的版本：多出来的行、删错日期的行都会暴露。
        val store = MultiRowSnapshotStore().also { it.install(snapshotDao) }
        val assets = MutableStateFlow(listOf(deposit(1_000.0)))
        coEvery { assetDao.getAllAssetsSync() } answers { assets.value }

        // ① 10:30 用户在盘中改持仓 → 立即落一个盘中点
        repository().refreshTodayAfterAssetChange(
            modifiedAtMillis = 1L,
            now = LocalDateTime.of(2026, 12, 6, 10, 30)
        )
        assertEquals("10:30 应当已落一个盘中点", 1, store.rows.size)
        val intraday = store.rows.single()
        assertEquals(sunday, intraday.date)
        assertEquals(1_000.0, intraday.netAssets, 1e-6)

        // ② 16:00 同步成功 → saveTodaySnapshotIfEligible 覆盖成收盘点
        //    （12-18 起该入口全时段落点，不看 15:00 闸门）
        assets.value = listOf(deposit(2_000.0))
        val saved = saveTodaySnapshotIfEligible(
            repository = isolatedAssetRepository(),
            result = SyncResult(successCount = 5, failedCount = 0),
            tag = "qa",
            now = LocalDateTime.of(2026, 12, 6, 16, 0)
        )
        assertTrue("收盘点应当覆盖盘中点（16:00 同步成功）", saved)

        // ③ 仓库层：同日只留一行（真·多行假件才能证伪）
        assertEquals("同日必须只留一行，否则 date 不唯一", 1, store.rows.size)
        assertEquals("覆盖后应是收盘时刻确认的持仓金额", 2_000.0, store.rows.single().netAssets, 1e-6)
        // 两次写入各自都必须是「先删同日旧行、再插新行」；顺序反了会把刚写的行删掉（剩 0 行）。
        assertEquals(
            "每次写入都必须是先删同日旧行、再插新行",
            listOf("delete:$sunday", "insert:$sunday", "delete:$sunday", "insert:$sunday"),
            store.ops
        )

        // ④ 展示口径：历史页 / 导出真正读的是 normalizeForDisplay
        val displayed = SnapshotAnalyzer.normalizeForDisplay(store.rows)
        assertEquals("历史页只能看到一个点", 1, displayed.size)
        assertEquals(sunday, displayed.single().date)
        assertEquals("历史页必须看到收盘点而不是盘中点", 2_000.0, displayed.single().netAssets, 1e-6)
    }

    @Test
    fun `盘中14点自动刷新落点_同日多次刷新只留一行且为最新价`() = runBlocking {
        // 2026-12-22 用户口径「价格变动就保存快照」：自动链路（AUTO）15:00 前也落点。
        // 这里连跑两次（14:00 价 100 → 14:30 价 110），验证：
        // ① 14:00 就有点（此前会被 15:00 闸门拦掉）；② 一天仍只有一行；
        // ③ 留下的是最新一轮的价格。
        val store = MultiRowSnapshotStore().also { it.install(snapshotDao) }
        val assets = MutableStateFlow(listOf(stockAsset(10.0, 100.0)))
        coEvery { assetDao.getAllAssetsSync() } answers { assets.value }

        val first = saveTodaySnapshotIfEligible(
            repository = isolatedAssetRepository(),
            result = SyncResult(successCount = 5, failedCount = 0),
            tag = "qa",
            now = LocalDateTime.of(2026, 12, 6, 14, 0)
        )
        assertTrue("14:00 自动刷新确有价格更新，必须落点", first)
        assertEquals(1_000.0, store.rows.single().netAssets, 1e-6)

        assets.value = listOf(stockAsset(10.0, 110.0))
        val second = saveTodaySnapshotIfEligible(
            repository = isolatedAssetRepository(),
            result = SyncResult(successCount = 5, failedCount = 0),
            tag = "qa",
            now = LocalDateTime.of(2026, 12, 6, 14, 30)
        )
        assertTrue(second)
        assertEquals("同一天只保留一行", 1, store.rows.size)
        assertEquals("留下的是最新一轮的价格", 1_100.0, store.rows.single().netAssets, 1e-6)
        assertEquals(
            "每次写入都是先删同日旧行、再插新行",
            listOf("delete:$sunday", "insert:$sunday", "delete:$sunday", "insert:$sunday"),
            store.ops
        )
    }

    @Test
    fun `14点盘中点被16点收盘刷新覆盖_历史页只剩收盘价`() = runBlocking {
        // 盘中落点的安全前提：timestamp < 15:00 → 不算收盘点（isClosePointSnapshot），
        // 15:00 后的自动刷新照常同日覆盖它。
        val store = MultiRowSnapshotStore().also { it.install(snapshotDao) }
        val assets = MutableStateFlow(listOf(stockAsset(10.0, 100.0)))
        coEvery { assetDao.getAllAssetsSync() } answers { assets.value }

        assertTrue(
            saveTodaySnapshotIfEligible(
                repository = isolatedAssetRepository(),
                result = SyncResult(successCount = 3, failedCount = 0),
                tag = "qa",
                now = LocalDateTime.of(2026, 12, 6, 14, 0)
            )
        )
        assets.value = listOf(stockAsset(10.0, 120.0))
        assertTrue(
            saveTodaySnapshotIfEligible(
                repository = isolatedAssetRepository(),
                result = SyncResult(successCount = 3, failedCount = 0),
                tag = "qa",
                now = LocalDateTime.of(2026, 12, 6, 16, 0)
            )
        )

        assertEquals(1, store.rows.size)
        assertEquals("历史页必须看到收盘价而不是盘中价", 1_200.0, store.rows.single().netAssets, 1e-6)
        assertTrue(
            "收盘点的 timestamp 必须已过当日 15:00",
            store.rows.single().timestamp >= MarketClock.closeTimeMillis(LocalDate.parse(sunday))
        )
    }

    @Test
    fun `自动链路本轮零成功_不重复写`() = runBlocking {
        // 纯缓存命中 / 全跳过：库里价格一个都没变，不重写同日快照。
        val store = MultiRowSnapshotStore().also { it.install(snapshotDao) }
        coEvery { assetDao.getAllAssetsSync() } returns listOf(stockAsset(10.0, 100.0))

        val saved = saveTodaySnapshotIfEligible(
            repository = isolatedAssetRepository(),
            result = SyncResult(
                successCount = 0,
                failedCount = 0,
                skippedByReason = mapOf("缓存过期" to 30)
            ),
            tag = "qa",
            now = LocalDateTime.of(2026, 12, 6, 14, 0)
        )

        assertFalse("零成功不写", saved)
        assertEquals(0, store.insertCount)
        assertEquals(0, store.deleteCount)
    }

    @Test
    fun `自动链路空组合_不落点`() = runBlocking {
        // 组合里只有负债：createSnapshot 返回 null，历史页不该多一个 0 值点。
        val store = MultiRowSnapshotStore().also { it.install(snapshotDao) }
        coEvery { assetDao.getAllAssetsSync() } returns emptyList()

        val saved = saveTodaySnapshotIfEligible(
            repository = isolatedAssetRepository(),
            result = SyncResult(successCount = 2, failedCount = 0),
            tag = "qa",
            now = LocalDateTime.of(2026, 12, 6, 14, 0)
        )

        assertFalse(saved)
        assertEquals(0, store.rows.size)
    }

    @Test
    fun `上午10点刷新_全时段落点_快照内容等于当时市值`() = runBlocking {
        // 2026-12-18 用户拍板「只要资产或价格变动或点击刷新就保存快照」：
        // 刷新入口拆掉 15:00 闸门，10:00 也落当日快照。这里用能装多行的内存 DAO
        // 跑真实落点，资产 = 10 股 @ 100 → 快照 netAssets 必须是 1_000（当时市值）。
        val store = MultiRowSnapshotStore().also { it.install(snapshotDao) }
        every { prefs.getLastFullSyncResult(any()) } returns null
        coEvery { assetDao.getAllAssetsSync() } returns listOf(stockAsset(10.0, 100.0))

        val saved = saveTodaySnapshotIfEligible(
            repository = isolatedAssetRepository(),
            result = SyncResult(successCount = 5, failedCount = 0),
            tag = "qa",
            now = LocalDateTime.of(2026, 12, 6, 10, 0)
        )

        assertTrue("10:00 刷新也必须落当日快照（12-18 起不再有 15:00 闸门）", saved)
        assertEquals(1, store.rows.size)
        val snapshot = store.rows.single()
        assertEquals(sunday, snapshot.date)
        assertEquals("快照内容必须是当时市值（10 股 × 100）", 1_000.0, snapshot.netAssets, 1e-6)
    }

    @Test
    fun `覆盖今日不影响其它日期_历史曲线两个点都在`() = runBlocking {
        val yesterday = "2026-12-05"
        val store = MultiRowSnapshotStore().also { it.install(snapshotDao) }
        // 库里先有昨天一条历史点
        store.seed(
            AssetSnapshot(
                date = yesterday,
                timestamp = MarketClock.closeTimeMillis(LocalDate.parse(yesterday)),
                totalAssets = 900.0,
                totalLiabilities = 0.0,
                netAssets = 900.0
            )
        )
        coEvery { assetDao.getAllAssetsSync() } returns listOf(deposit(1_000.0))

        repository().refreshTodayAfterAssetChange(
            modifiedAtMillis = 1L,
            now = LocalDateTime.of(2026, 12, 6, 10, 30)
        )

        assertEquals("昨天的历史点不能被今天的覆盖链删掉", 2, store.rows.size)
        val displayed = SnapshotAnalyzer.normalizeForDisplay(store.rows)
        assertEquals(2, displayed.size)
        assertEquals("日期升序：昨天在前", listOf(yesterday, sunday), displayed.map { it.date })
    }

    // ------------------------------------------------------- 未拆的两道保护

    @Test
    fun `盘中同步失败率过半_资产变更仍不写`() = runBlocking {
        // 放开闸门 ≠ 放开完整性：1 成 3 败（25%）时不许拿半旧数据落点。
        val store = MultiRowSnapshotStore().also { it.install(snapshotDao) }
        every { prefs.getLastFullSyncResult(any()) } returns
            SyncResult(successCount = 1, failedCount = 3)
        coEvery { assetDao.getAllAssetsSync() } returns listOf(deposit(1_000.0))

        repository().refreshTodayAfterAssetChange(
            modifiedAtMillis = 1L,
            now = LocalDateTime.of(2026, 12, 6, 10, 30)
        )

        assertEquals("同步不完整时不许落点", 0, store.rows.size)
    }

    @Test
    fun `同一次变更重复触发_只写一个点`() = runBlocking {
        val store = MultiRowSnapshotStore().also { it.install(snapshotDao) }
        coEvery { assetDao.getAllAssetsSync() } returns listOf(deposit(1_000.0))
        val intraday = LocalDateTime.of(2026, 12, 6, 10, 30)

        repository().refreshTodayAfterAssetChange(modifiedAtMillis = 1L, now = intraday)
        repository().refreshTodayAfterAssetChange(modifiedAtMillis = 1L, now = intraday)

        assertEquals("同一变更时刻第二次必须被时间戳判据挡掉", 1, store.insertCount)
        assertEquals(1, store.rows.size)
    }

    // ------------------------------------------------------------ 日期/时区

    @Test
    fun `date 由注入的 now 推导_不再读 MarketClock`() = runBlocking {
        // 跨零点：北京时间 12-07 00:30 必须写 12-07。
        // 若实现仍用 MarketClock.todayKey()（这里故意钉成旧的 12-06），就会「按 12-07 判、写到 12-06」。
        every { MarketClock.todayKey() } returns sunday
        every { MarketClock.now() } returns LocalDateTime.of(2026, 12, 6, 16, 0)
        val store = MultiRowSnapshotStore().also { it.install(snapshotDao) }
        coEvery { assetDao.getAllAssetsSync() } returns listOf(deposit(1_000.0))

        repository().refreshTodayAfterAssetChange(
            modifiedAtMillis = 1L,
            now = LocalDateTime.of(2026, 12, 7, 0, 30)
        )

        assertEquals("跨零点必须归到北京时间的新一天", "2026-12-07", store.rows.single().date)
        verify(exactly = 0) { MarketClock.todayKey() }
    }

    @Test
    fun `盘中点不算今日收盘点_21点30补偿与冷启动仍会覆盖`() = runBlocking {
        // 这是本单最要命的一条：盘中点一旦被下游当成「今日已有收盘点」，收盘点就永远补不上。
        // 下游判据（SnapshotWorker.kt:110-112 / StartupOrchestrator.kt:357-359）是
        // 「date == today && timestamp >= closeTimeMillis(today)」。
        val today = LocalDate.of(2026, 12, 6)
        val intradayTs = LocalDateTime.of(2026, 12, 6, 10, 30)
            .atZone(MarketClock.zone).toInstant().toEpochMilli()
        val closeTs = MarketClock.closeTimeMillis(today)

        assertTrue("盘中点的时间戳必须早于当日 15:00", intradayTs < closeTs)

        // 按下游同一判据复算：盘中点 → false（不算已有收盘点）
        val closeSnapshotExistsToday = intradayTs >= closeTs
        assertFalse("盘中点不能被判成今日收盘点", closeSnapshotExistsToday)

        val holdings = listOf(deposit(1_000.0))
        assertTrue(
            "21:40 兜底/冷启动 16:00 必须放行（否则收盘点补不上）",
            shouldCreateColdStartSnapshot(
                assets = holdings,
                closeSnapshotExistsToday = closeSnapshotExistsToday,
                now = LocalDateTime.of(2026, 12, 6, 16, 0)
            )
        )
        assertEquals(
            "冷启动落点层必须允许覆盖今日（盘中点不算收盘点）",
            TodaySnapshotReplaceReason.REPLACE,
            todaySnapshotReplaceReason(
                latestDate = today,
                today = today,
                closeSnapshotExistsToday = closeSnapshotExistsToday
            )
        )
    }

    // -------------------------------------------------------------- 未知币种 / 保底点身份

    @Test
    fun `未知币种_不落点_不写半截快照`() = runBlocking {
        // 已有当天旧点：如果实现是「先删再校验」，这条会被误删（半截写入）。
        val store = MultiRowSnapshotStore().also { it.install(snapshotDao) }
        val existing = AssetSnapshot(
            date = sunday,
            timestamp = 1L,
            totalAssets = 888.0,
            totalLiabilities = 0.0,
            netAssets = 888.0
        )
        store.seed(existing)
        every { ExchangeRateManager.isKnownCurrency("XYZ") } returns false
        coEvery { assetDao.getAllAssetsSync() } returns 
            listOf(
                Asset(
                    name = "测试股票",
                    type = AssetType.STOCK,
                    symbol = "600000",
                    account = "测试账户",
                    balance = 10.0,
                    currentPrice = 1.0,
                    currency = "XYZ"
                )
            )
        

        val error = runCatching { repository().createSnapshot(sunday) }.exceptionOrNull()

        assertTrue("未知币种必须拒绝落点（不做 1:1 兜底）", error is IllegalStateException)
        assertTrue("异常里要写清币种: ${error?.message}", error?.message?.contains("XYZ") == true)
        assertTrue("异常里要写清是哪只资产: ${error?.message}", error?.message?.contains("测试股票") == true)
        assertEquals("不能先删当天旧行", 0, store.deleteCount)
        assertEquals("不能插入半截快照", 0, store.insertCount)
        assertEquals("当天旧点原样保留", 888.0, store.rows.single().netAssets, 1e-6)
    }

    @Test
    fun `收盘点写入后_清掉当天保底点标记`() = runBlocking {
        // H2 的另一半：保底点被真正的收盘点覆盖后，标记必须消失，
        // 否则下一次 isClosePointSnapshot 还会把这条真收盘点当成「没有收盘点」。
        MultiRowSnapshotStore().also { it.install(snapshotDao) }
        val floorStore = mockk<SnapshotFloorPointStore>(relaxed = true)
        mockkObject(SnapshotFloorPointStore)
        every { SnapshotFloorPointStore.getInstance(any()) } returns floorStore

        repository().createSnapshot(sunday)

        verify(exactly = 1) { floorStore.clear(sunday) }
    }

    // -------------------------------------------------------------- 辅助

    private fun deposit(balance: Double): Asset = Asset(
        name = "测试存款",
        type = AssetType.BANK_DEPOSIT,
        account = "测试账户",
        balance = balance
    )

    /** 有市价的持仓：股票按 `balance × currentPrice` 计价，用于验证快照内容 = 当时市值。 */
    private fun stockAsset(balance: Double, price: Double): Asset = Asset(
        name = "测试股票",
        type = AssetType.STOCK,
        symbol = "600000",
        account = "测试账户",
        balance = balance,
        purchasePrice = price,
        currentPrice = price
    )

    /** 绕开 getInstance 单例：AssetRepository 的 dao 在首次构造时被捕获，单例会跨用例串味。 */
    private fun isolatedAssetRepository(): AssetRepository {
        val ctor = AssetRepository::class.java.getDeclaredConstructor(
            AssetDao::class.java,
            SnapshotDao::class.java,
            Context::class.java
        )
        ctor.isAccessible = true
        return ctor.newInstance(assetDao, snapshotDao, ctx)
    }

    private fun repository(): SnapshotRepository = SnapshotRepository.getInstance(ctx)

    /**
     * 内存版 SnapshotDao：**可装多行**，语义按 Room 的真实 SQL 对齐（SnapshotDao.kt）。
     *
     * - `deleteSnapshotsByDate`：`DELETE ... WHERE date = :date`，删该日**全部**行；
     * - `insertSnapshot`：主键自增（`@PrimaryKey(autoGenerate = true)`），date 索引**非唯一**，
     *   所以真的允许同日两行 —— 这正是「同日 1 行」要靠 delete-before-insert 保证的原因；
     * - `getSnapshotByDate`：`ORDER BY timestamp DESC LIMIT 1`；
     * - `getLatestSnapshot`：`ORDER BY timestamp DESC LIMIT 1`。
     */
    private class MultiRowSnapshotStore {
        val rows = mutableListOf<AssetSnapshot>()
        val ops = mutableListOf<String>()
        var insertCount = 0
            private set
        var deleteCount = 0
            private set
        private var nextId = 1L

        fun seed(snapshot: AssetSnapshot) {
            rows += snapshot.copy(id = nextId)
            nextId += 1
        }

        fun install(dao: SnapshotDao) {
            coEvery { dao.getSnapshotByDate(any()) } answers {
                val date = firstArg<String>()
                rows.filter { it.date == date }.maxByOrNull { it.timestamp }
            }
            coEvery { dao.getLatestSnapshot() } answers {
                rows.maxByOrNull { it.timestamp }
            }
            coEvery { dao.deleteSnapshotsByDate(any()) } answers {
                val date = firstArg<String>()
                deleteCount += 1
                ops += "delete:$date"
                rows.removeAll { it.date == date }
            }
            coEvery { dao.insertSnapshot(any()) } answers {
                val snapshot = firstArg<AssetSnapshot>()
                insertCount += 1
                ops += "insert:${snapshot.date}"
                val stored = snapshot.copy(id = nextId)
                nextId += 1
                rows += stored
                stored.id
            }
        }
    }
}
