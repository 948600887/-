package com.example.stockdiary.data.repository

import android.content.Context
import androidx.room.withTransaction
import com.example.stockdiary.data.calculator.SnapshotAnalyzer
import com.example.stockdiary.data.prefs.SnapshotManualAdjustmentStore
import com.example.stockdiary.common.MarketClock
import com.example.stockdiary.data.sync.PriceSyncPreferencesManager
import com.example.stockdiary.data.sync.SKIP_REASON_FUND_NAV_STALE
import com.example.stockdiary.data.sync.SyncResult
import com.example.stockdiary.data.sync.saveTodaySnapshotIfEligible
import com.example.stockdiary.database.Asset
import com.example.stockdiary.database.AssetDao
import com.example.stockdiary.database.AssetSnapshot
import com.example.stockdiary.database.AssetType
import com.example.stockdiary.database.SnapshotDao
import com.example.stockdiary.database.StockDatabase
import com.example.stockdiary.utils.ExchangeRateManager
import io.mockk.coEvery
import io.mockk.coVerify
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
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.time.LocalDateTime
import java.util.concurrent.Executor

/**
 * 资产变更后刷新当日快照的判据（2026-12-11 口径）。
 *
 * **资产变更这条路径不看 15:00 收盘闸门**（2026-12-11 用户拍板「盘中点留着，有新快照就覆盖」）：
 * 盘中一变就落点，当天只留一行，15:00 后的收盘点 / 补偿轮把它覆盖成最终值。
 * 2026-12-18 起刷新 / 导入入口也全时段落点（冷启动 / 兜底仍守闸门，见 `isSnapshotGateOpen`）。
 * 其余保护一个都没拆：
 * - 最近一轮全量同步截断 / 全跳过 / 失败率过半 → 不写（不能拿半旧数据覆盖）；
 *   （2026-12-16 起「20:00 后基金仍 T-1」不再算不完整，见 SyncSnapshotPolicy 的口径 KDoc。）
 * - 通过后再看**时间戳**：没有当日快照，或快照 timestamp 早于本次修改 → 保存一次；
 *   快照不早于本次修改 → 已经反映最新持仓，不重复保存。
 *
 * 用户口径（2026-12-07）：允许覆盖手动修正点，以最新最准确的数据为准；覆盖由
 * createSnapshot 清掉「手动修正」标记。下面用手动标记 + 时间戳组合钉住。
 *
 * 覆盖链（盘中点 → 收盘点）用 [InMemorySnapshotStore] 把 SnapshotDao 换成内存实现，
 * 让 [SnapshotRepository.refreshTodayAfterAssetChange] 与 [saveTodaySnapshotIfEligible]
 * 依次跑在同一个「库」上 —— 只 mock 边界，不 mock 被验证的逻辑本身。
 *
 * 桩里的事务执行器就地跑 Runnable，是为了让 room-ktx 的 `withTransaction` 在 JVM 单测中
 * 真正进入事务块；没有它，写库断言根本走不到，容易变成假绿。
 */
class SnapshotRepositoryAssetChangeGuardTest {

    private val today = "2026-12-06"

    private val ctx = mockk<Context>(relaxed = true)
    private val mockDb = mockk<StockDatabase>(relaxed = true)
    private val snapshotDao = mockk<SnapshotDao>(relaxed = true)
    private val assetDao = mockk<AssetDao>(relaxed = true)
    private val adjustmentStore = mockk<SnapshotManualAdjustmentStore>(relaxed = true)
    private val prefs = mockk<PriceSyncPreferencesManager>(relaxed = true)
    private val txExecutor = mockk<Executor>()

    @Before
    fun setUp() {
        every { ctx.applicationContext } returns ctx
        every { txExecutor.execute(any()) } answers { firstArg<Runnable>().run() }

        mockkObject(StockDatabase)
        every { StockDatabase.getInstance(any()) } returns mockDb
        every { mockDb.snapshotDao() } returns snapshotDao
        every { mockDb.assetDao() } returns assetDao
        every { mockDb.transactionExecutor } returns txExecutor

        mockkObject(SnapshotManualAdjustmentStore)
        every { SnapshotManualAdjustmentStore.getInstance(any()) } returns adjustmentStore

        mockkObject(MarketClock)
        every { MarketClock.todayKey() } returns today
        // 默认 16:00；盘中（10:30 / 14:59）边界用例单独改 now——资产变更路径本就不看 15:00 闸门。
        every { MarketClock.now() } returns LocalDateTime.of(2026, 12, 6, 16, 0)

        mockkObject(PriceSyncPreferencesManager)
        every { PriceSyncPreferencesManager.getInstance(any()) } returns prefs
        // 默认没有全量同步记录：沿用旧口径，避免老用户升级后被无端拦住。
        every { prefs.getLastFullSyncResult() } returns null

        mockkObject(ExchangeRateManager)
        every { ExchangeRateManager.isKnownCurrency(any()) } returns true

        // 非手动路径要能走到 delete/insert：给一条最小可计入持仓。
        coEvery { assetDao.getAllAssets() } returns flowOf(
            listOf(Asset(name = "测试持仓", type = AssetType.BANK_DEPOSIT, account = "测试账户"))
        )
        coEvery { snapshotDao.getLatestSnapshot() } returns null
        coEvery { snapshotDao.insertSnapshot(any()) } returns 1L
    }

    @After
    fun tearDown() = unmockkAll()

    /**
     * 绕开 `SnapshotRepository.getInstance` 单例：它跨用例共享，虽然 dao 在每次调用时
     * 经 `StockDatabase.getInstance(context)` 重取（对象 mock 会返回本例的假 dao），
     * 但依赖「单例恰好容忍」是隐性耦合。反射构造后每例都是干净实例。
     */
    private fun repository(): SnapshotRepository {
        val ctor = SnapshotRepository::class.java.getDeclaredConstructor(Context::class.java)
        ctor.isAccessible = true
        return ctor.newInstance(ctx)
    }

    /**
     * 同样绕开 `AssetRepository.getInstance`：它的 `assetDao` / `snapshotDao` 在**首次构造时
     * 就被捕获**（`AssetRepository.kt:767-775`），而它是 JVM 级单例——同一 JVM 里只要有别的
     * 用例先构造过它，这里就会拿到别人的假 dao，变成假红/假绿，且与用例执行顺序绑定。
     * 反射构造与 `RenameHistoryGuardTest` 同一手法，结果与顺序无关。
     */
    private fun assetRepository(): AssetRepository {
        val ctor = AssetRepository::class.java.getDeclaredConstructor(
            AssetDao::class.java,
            SnapshotDao::class.java,
            Context::class.java
        )
        ctor.isAccessible = true
        return ctor.newInstance(assetDao, snapshotDao, ctx)
    }

    private fun manualSnapshot(netAssets: Double, timestamp: Long = 0L) = AssetSnapshot(
        date = today,
        timestamp = timestamp,
        totalAssets = netAssets,
        totalLiabilities = 0.0,
        netAssets = netAssets
    )

    private fun snapshotAt(timestamp: Long) =
        manualSnapshot(100.0, timestamp = timestamp)

    @Test
    fun `没有当日快照_资产变更后自动保存一次`() = runBlocking {
        coEvery { snapshotDao.getSnapshotByDate(today) } returns null

        repository().refreshTodayAfterAssetChange(modifiedAtMillis = 2_000L)

        coVerify(exactly = 1) { snapshotDao.insertSnapshot(any()) }
    }

    @Test
    fun `快照早于本次修改_重新保存`() = runBlocking {
        // 旧点没有反映这次持仓变更，必须重算
        coEvery { snapshotDao.getSnapshotByDate(today) } returns snapshotAt(1_000L)
        every { adjustmentStore.dates } returns MutableStateFlow(emptySet())

        repository().refreshTodayAfterAssetChange(modifiedAtMillis = 2_000L)

        coVerify(exactly = 1) { snapshotDao.deleteSnapshotsByDate(today) }
        coVerify(exactly = 1) { snapshotDao.insertSnapshot(any()) }
        verify(exactly = 1) { adjustmentStore.clear(today) }
    }

    @Test
    fun `快照晚于本次修改_不重复保存`() = runBlocking {
        // 快照是在这次变更之后生成的，已经包含最新持仓
        coEvery { snapshotDao.getSnapshotByDate(today) } returns snapshotAt(3_000L)

        repository().refreshTodayAfterAssetChange(modifiedAtMillis = 2_000L)

        coVerify(exactly = 0) { snapshotDao.deleteSnapshotsByDate(any()) }
        coVerify(exactly = 0) { snapshotDao.insertSnapshot(any()) }
        verify(exactly = 0) { adjustmentStore.clear(any()) }
    }

    @Test
    fun `时间相同视为已反映_不重复保存`() = runBlocking {
        coEvery { snapshotDao.getSnapshotByDate(today) } returns snapshotAt(2_000L)

        repository().refreshTodayAfterAssetChange(modifiedAtMillis = 2_000L)

        coVerify(exactly = 0) { snapshotDao.insertSnapshot(any()) }
    }

    @Test
    fun `手动修正标记不再拦这条路径_更早的手动点会被覆盖`() = runBlocking {
        // 口径取舍：改持仓发生在手动修正之后 → 手动点更旧，允许被覆盖并清掉标记
        coEvery { snapshotDao.getSnapshotByDate(today) } returns
            manualSnapshot(999.0, timestamp = 1_000L)
        every { adjustmentStore.dates } returns MutableStateFlow(setOf(today))

        repository().refreshTodayAfterAssetChange(modifiedAtMillis = 2_000L)

        coVerify(exactly = 1) { snapshotDao.deleteSnapshotsByDate(today) }
        coVerify(exactly = 1) { snapshotDao.insertSnapshot(any()) }
        verify(exactly = 1) { adjustmentStore.clear(today) }
    }

    // ---------- P1-1 / P1-2(c)：收盘闸门与「不全的数据不覆盖」 ----------

    @Test
    fun `盘中10点半资产变更_立即落点`() = runBlocking {
        // 2026-12-11 用户拍板：「盘中点留着，有新快照就覆盖」—— 10:30 也要落点。
        // 这条用例是「恢复 15:00 闸门」这一变异点的探针（恢复后本用例必红）。
        every { MarketClock.now() } returns LocalDateTime.of(2026, 12, 6, 10, 30)
        coEvery { snapshotDao.getSnapshotByDate(today) } returns null

        repository().refreshTodayAfterAssetChange(modifiedAtMillis = 2_000L)

        coVerify(exactly = 1) { snapshotDao.deleteSnapshotsByDate(today) }
        coVerify(exactly = 1) { snapshotDao.insertSnapshot(any()) }
        // 盘中自动点绝不能打「手动修正」标记：一旦打上，收盘点会被
        // isSnapshotManuallyAdjusted 永久挡住 —— 那是「覆盖链断掉」的地雷。
        verify(exactly = 0) { adjustmentStore.mark(any()) }
    }

    @Test
    fun `盘中同步不完整_资产变更仍不写`() = runBlocking {
        // 放开闸门不等于放开完整性：截断轮照样不许拿半旧数据落点。
        every { MarketClock.now() } returns LocalDateTime.of(2026, 12, 6, 10, 30)
        every { prefs.getLastFullSyncResult() } returns SyncResult(
            successCount = 20,
            failedCount = 0,
            truncatedByTimeLimit = true
        )
        coEvery { snapshotDao.getSnapshotByDate(today) } returns null

        repository().refreshTodayAfterAssetChange(modifiedAtMillis = 2_000L)

        coVerify(exactly = 0) { snapshotDao.deleteSnapshotsByDate(any()) }
        coVerify(exactly = 0) { snapshotDao.insertSnapshot(any()) }
        verify(exactly = 0) { adjustmentStore.mark(any()) }
    }

    @Test
    fun `盘中同一变更时刻连续两次触发_第二次不重复写`() = runBlocking {
        // 时间戳判据（L3）必须还在：同一次变更引起两次回调时只能落一个点。
        // 「拆掉 timestamp 判据」这一变异点会让 insertCount 变 2，本用例必红。
        val store = InMemorySnapshotStore().also { it.install(snapshotDao) }
        coEvery { assetDao.getAllAssets() } returns flowOf(listOf(stockAsset(balance = 10.0, price = 100.0)))
        every { adjustmentStore.dates } returns MutableStateFlow(emptySet())
        val intraday = LocalDateTime.of(2026, 12, 6, 10, 30)

        repository().refreshTodayAfterAssetChange(modifiedAtMillis = 1L, now = intraday)
        repository().refreshTodayAfterAssetChange(modifiedAtMillis = 1L, now = intraday)

        assertEquals("第二次变更已由第一个点反映，不许再插一行", 1, store.insertCount)
        assertEquals(1, store.deleteCount)
    }

    @Test
    fun `覆盖链端到端_盘中10点半的点被15点后的收盘点覆盖_统计只认收盘点`() = runBlocking {
        // 本单的核心命题（不是附带检查）：盘中点 A 落下来之后，收盘点 B 必须盖掉它，
        // **且展示/统计口径取到的是 B**。这里让两条真实生产路径依次跑在同一个内存
        // SnapshotDao 上，再拿统计口径 `normalizeForDisplay` 复验：
        //   A：10:30 持仓 10 股 @ 盘中价 100 → 快照 A（netAssets 1000）
        //   B：16:00 同步后价 120 → saveTodaySnapshotIfEligible → 快照 B（netAssets 1200）
        val store = InMemorySnapshotStore().also { it.install(snapshotDao) }
        val assets = MutableStateFlow(listOf(stockAsset(balance = 10.0, price = 100.0)))
        coEvery { assetDao.getAllAssets() } returns assets
        every { adjustmentStore.dates } returns MutableStateFlow(emptySet())

        // ① 盘中落点
        repository().refreshTodayAfterAssetChange(now = LocalDateTime.of(2026, 12, 6, 10, 30))
        val intraday = requireNotNull(store.row) { "10:30 的资产变更应当落下当日快照" }
        assertEquals("盘中点用的是盘中价", 1_000.0, intraday.netAssets, 1e-6)
        assertEquals(1, store.insertCount)
        // createSnapshot 只 clear 手动标记、绝不 mark：否则 SyncSnapshotPolicy:160 的
        // isSnapshotManuallyAdjusted 会把收盘覆盖挡死，当天这条点就再也改不掉了。
        verify(exactly = 0) { adjustmentStore.mark(any()) }

        // ② 收盘点覆盖（同步成功后走 saveTodaySnapshotIfEligible；12-18 起该入口全时段落点，不看 15:00 闸门）
        assets.value = listOf(stockAsset(balance = 10.0, price = 120.0))
        val saved = saveTodaySnapshotIfEligible(
            repository = assetRepository(),
            result = SyncResult(successCount = 5, failedCount = 0),
            tag = "test",
            now = LocalDateTime.of(2026, 12, 6, 16, 0)
        )

        assertTrue("收盘点应当覆盖盘中点", saved)
        val close = requireNotNull(store.row)
        assertEquals("收盘点又插了一行（同日先删后插，不是新增第二行）", 2, store.insertCount)
        assertEquals("每次写都先删同日旧行，库里不会出现同日两行", 2, store.deleteCount)
        assertEquals("2026-12-06", close.date)
        assertEquals("覆盖后必须是收盘价", 1_200.0, close.netAssets, 1e-6)
        assertNotEquals("覆盖必须是新行，不是复用旧行", intraday.id, close.id)
        assertTrue("收盘点的时间戳不得早于盘中点", close.timestamp >= intraday.timestamp)

        // ③ 统计口径复验：即便库里残留同日两行（旧版回填遗物），展示/导出也只认 B
        for (rows in listOf(listOf(intraday, close), listOf(close, intraday))) {
            val display = SnapshotAnalyzer.normalizeForDisplay(rows)
            assertEquals("同日只留一条", 1, display.size)
            val picked = display.single()
            assertEquals("统计取到的必须是收盘点 B 的 id", close.id, picked.id)
            assertEquals("统计取到的必须是收盘价", 1_200.0, picked.netAssets, 1e-6)
            assertEquals("统计取到的必须是 B 的时间戳", close.timestamp, picked.timestamp)
            assertNotEquals("绝不能取到盘中点 A", intraday.id, picked.id)
        }
    }

    /** P1-1 的旧用例已随口径变更改写（见 `盘中10点半资产变更_立即落点`）。 */

    @Test
    fun `最近一轮全量同步被截断_资产变更不覆盖手改`() = runBlocking {
        every { prefs.getLastFullSyncResult() } returns SyncResult(
            successCount = 20,
            failedCount = 0,
            truncatedByTimeLimit = true
        )
        coEvery { snapshotDao.getSnapshotByDate(today) } returns
            manualSnapshot(999.0, timestamp = 1_000L)
        every { adjustmentStore.dates } returns MutableStateFlow(setOf(today))

        repository().refreshTodayAfterAssetChange(modifiedAtMillis = 2_000L)

        coVerify(exactly = 0) { snapshotDao.deleteSnapshotsByDate(any()) }
        coVerify(exactly = 0) { snapshotDao.insertSnapshot(any()) }
        verify(exactly = 0) { adjustmentStore.clear(any()) }
    }

    @Test
    fun `20点后基金仍T1_12-16起资产变更照常覆盖手改`() = runBlocking {
        // 反转用例（旧名 `20点后基金仍T1_资产变更不覆盖手改`）：
        // 12-16 起「20:00 后基金仍是 T-1」不再算「本轮不完整」（用户拍板：刷新有变动就落点），
        // 这条完整性闸门放行 → 后面的时间戳判据接管：快照 1_000 早于本次修改 2_000，
        // 于是照常重算一次并清掉「手动修正」标记（12-07 口径）。
        // 12-07 是周一（交易日）：20:00 后仍 T-1 曾是「不完整」；周末 stale 一直是正常状态。
        // 日期跟着注入的 now 走（today 由 now 推导），否则「今日手改」的桩会落不到当天。
        val tradingDay = "2026-12-07"
        every { MarketClock.now() } returns LocalDateTime.of(2026, 12, 7, 21, 0)
        every { prefs.getLastFullSyncResult() } returns SyncResult(
            successCount = 20,
            failedCount = 0,
            skippedByReason = mapOf(SKIP_REASON_FUND_NAV_STALE to 2)
        )
        coEvery { snapshotDao.getSnapshotByDate(tradingDay) } returns
            manualSnapshot(999.0, timestamp = 1_000L)
        every { adjustmentStore.dates } returns MutableStateFlow(setOf(tradingDay))

        repository().refreshTodayAfterAssetChange(modifiedAtMillis = 2_000L)

        coVerify(exactly = 1) { snapshotDao.deleteSnapshotsByDate(tradingDay) }
        coVerify(exactly = 1) { snapshotDao.insertSnapshot(any()) }
        verify(exactly = 1) { adjustmentStore.clear(tradingDay) }
    }

    @Test
    fun `20点后基金仍T1且不走时间戳路径_仍会重写`() = runBlocking {
        // 同上反转的第二个方向：没有当日快照时，快照仍照落（旧规则会整条 return 掉）。
        val tradingDay = "2026-12-07"
        every { MarketClock.now() } returns LocalDateTime.of(2026, 12, 7, 21, 0)
        every { prefs.getLastFullSyncResult() } returns SyncResult(
            successCount = 20,
            failedCount = 0,
            skippedByReason = mapOf(SKIP_REASON_FUND_NAV_STALE to 2)
        )
        coEvery { snapshotDao.getSnapshotByDate(tradingDay) } returns null
        every { adjustmentStore.dates } returns MutableStateFlow(emptySet())

        repository().refreshTodayAfterAssetChange(modifiedAtMillis = 2_000L)

        coVerify(exactly = 1) { snapshotDao.insertSnapshot(any()) }
    }

    @Test
    fun `最近一轮同步完整_仍按时间戳覆盖手改并清标记`() = runBlocking {
        every { prefs.getLastFullSyncResult() } returns SyncResult(successCount = 20, failedCount = 0)
        coEvery { snapshotDao.getSnapshotByDate(today) } returns
            manualSnapshot(999.0, timestamp = 1_000L)
        every { adjustmentStore.dates } returns MutableStateFlow(setOf(today))

        repository().refreshTodayAfterAssetChange(modifiedAtMillis = 2_000L)

        coVerify(exactly = 1) { snapshotDao.insertSnapshot(any()) }
        verify(exactly = 1) { adjustmentStore.clear(today) }
    }

    /**
     * 落点链路里最小的可计入持仓：股票按 `balance × currentPrice` 计价。
     *
     * 用股票而不是存款，是为了让「盘中价 → 收盘价」两阶段真的只差**价格**，
     * 与用户场景（盘中改仓 / 收盘后同步拿到收盘价）一致。
     */
    private fun stockAsset(balance: Double, price: Double): Asset = Asset(
        name = "测试股票",
        type = AssetType.STOCK,
        symbol = "600000",
        account = "测试账户",
        balance = balance,
        purchasePrice = price,
        currentPrice = price
    )

    /**
     * 内存版 SnapshotDao（只实现落点链路用到的四个方法，语义对齐 Room）。
     *
     * 为什么不用 `coEvery { insert }` + `coVerify { insert }` 各自打桩：那样只能证明
     * 「函数被调了」，证明不了「收盘点真的盖掉了盘中点」。把当日旧行删掉、date 唯一、
     * id 自增这些行为放进这个内存实现，两条真实路径依次跑在同一份数据上，
     * 覆盖链才算端到端验过。
     */
    private class InMemorySnapshotStore {
        var row: AssetSnapshot? = null
            private set
        var insertCount = 0
            private set
        var deleteCount = 0
            private set
        private var nextId = 1L

        fun install(dao: SnapshotDao) {
            coEvery { dao.getSnapshotByDate(any()) } answers {
                val date = firstArg<String>()
                row?.takeIf { it.date == date }
            }
            coEvery { dao.getLatestSnapshot() } answers { row }
            coEvery { dao.deleteSnapshotsByDate(any()) } answers {
                deleteCount += 1
                val date = firstArg<String>()
                if (row?.date == date) row = null
                Unit
            }
            coEvery { dao.insertSnapshot(any()) } answers {
                insertCount += 1
                val stored = firstArg<AssetSnapshot>().copy(id = nextId)
                nextId += 1
                row = stored
                stored.id
            }
        }
    }
}
