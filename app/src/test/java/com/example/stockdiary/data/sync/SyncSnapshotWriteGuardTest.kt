package com.example.stockdiary.data.sync

import com.example.stockdiary.data.price.SKIP_REASON_FUND_NAV_STALE
import com.example.stockdiary.data.price.SyncResult
import com.example.stockdiary.data.price.snapshotSkipReason
import com.example.stockdiary.data.repository.AssetRepository
import com.example.stockdiary.database.Asset
import com.example.stockdiary.database.AssetSnapshot
import com.example.stockdiary.database.AssetType
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime

/**
 * 自动写当日快照的硬护栏。
 *
 * 纯函数测试只能证明「闸门怎么判」，证明不了调用方有没有真的先问闸门；
 * 这里用 mock 仓库直接调落盘入口，钉住几条会不可逆丢数据 / 误写数据的路径：
 * - **2026-12-18 用户拍板后刷新 / 导入入口全时段落点**：同一天 10:00 的刷新也落当日快照
 *   （不再被 15:00 闸门跳过）；15:00 后行为不变；
 * - 2026-12-19 用户裁决「手改保护作废」：手改只记当时的金额，刷新只改价格——
 *   手改点照常被刷新/补偿/导入覆盖，金额 = 用户当前份额 × 刷新后的价格；
 * - 完整性门槛仍拦：截断 / 全跳过 / 失败率过半不落点（[snapshotSkipReason]）；
 * - 用户 2026-12-04 拍板：周六 15:00 后正常落点，与工作日同一规则。
 *
 * 冷启动 / 15:10 兜底自己的 15:00 闸门不在此入口（见 `isSnapshotGateOpen` KDoc），
 * 由 `CloseRefreshPolicyTest` / `ColdStartRefreshPolicyTest` 覆盖。
 *
 * `now` 是入口的显式参数，不依赖测试机当前时间，午夜跑也稳定。
 */
class SyncSnapshotWriteGuardTest {

    private fun result() = SyncResult(successCount = 3, failedCount = 0)

    @Test
    fun `10点刷新_全时段落点`() = runBlocking {
        // 2026-12-18 用户拍板「只要资产或价格变动或点击刷新就保存快照」：
        // 15:00 闸门已从本入口拆掉，10:00 的刷新照落当日快照（此前会被跳过）。
        val repository = mockk<AssetRepository>(relaxed = true)
        coEvery { repository.replaceSnapshotForDate("2026-11-30") } returns AssetSnapshot(
            date = "2026-11-30",
            totalAssets = 100.0,
            totalLiabilities = 0.0,
            netAssets = 100.0
        )

        val saved = saveTodaySnapshotIfEligible(
            repository = repository,
            result = result(),
            tag = "test",
            now = LocalDateTime.of(2026, 11, 30, 10, 0)
        )

        assertTrue(saved)
        coVerify(exactly = 1) { repository.replaceSnapshotForDate("2026-11-30") }
    }

    @Test
    fun `周六15点01同步成功_与工作日同一规则落点`() = runBlocking {
        // 用户拍板覆盖旧口径：周末 15:00 后刷新也要留快照点（用的是上一个交易日的价）。
        val repository = mockk<AssetRepository>(relaxed = true)
        coEvery { repository.replaceSnapshotForDate("2026-12-05") } returns AssetSnapshot(
            date = "2026-12-05",
            totalAssets = 100.0,
            totalLiabilities = 0.0,
            netAssets = 100.0
        )

        val saved = saveTodaySnapshotIfEligible(
            repository = repository,
            result = result(),
            tag = "test",
            now = LocalDateTime.of(2026, 12, 5, 15, 1)
        )

        assertTrue(saved)
        coVerify(exactly = 1) { repository.replaceSnapshotForDate("2026-12-05") }
    }

    @Test
    fun `手改后刷新照常落点_金额用编辑后份额乘刷新价`() = runBlocking {
        // 用户原话「我改了份额就记录啊，刷新的是价格又不是份额，价格就按刷新后的来」：
        // 手改只把当时的份额记下来，刷新重算的是 份额 × 刷新价，所以手改点必须被覆盖
        // （旧行为是「查到手改标记就整轮不落点」，用户已明确取消）。
        val repository = mockk<AssetRepository>(relaxed = true)
        coEvery { repository.replaceSnapshotForDate("2026-12-05") } returns AssetSnapshot(
            date = "2026-12-05",
            totalAssets = 200.0,
            totalLiabilities = 0.0,
            netAssets = 200.0
        )

        val saved = saveTodaySnapshotIfEligible(
            repository = repository,
            result = result(),
            tag = "test",
            now = LocalDateTime.of(2026, 12, 5, 21, 40),
            origin = SnapshotWriteOrigin.MANUAL_REFRESH
        )

        assertTrue("手改不再拦刷新，必须落点", saved)
        coVerify(exactly = 1) { repository.replaceSnapshotForDate("2026-12-05") }

        // 金额口径由快照构造本身决定：50 股 × 1.8 = 90（手改时的旧点）→ 份额改成 100、
        // 刷新价 2.0 → 200。刷新只改价格，不动用户记的份额。
        val beforeEdit = AssetSnapshot.fromAssets(
            listOf(stockAsset(balance = 50.0, price = 1.8)), "2026-12-05"
        )
        val afterRefresh = AssetSnapshot.fromAssets(
            listOf(stockAsset(balance = 100.0, price = 2.0)), "2026-12-05"
        )
        assertEquals(90.0, beforeEdit.stockValue, 0.01)
        assertEquals(200.0, afterRefresh.stockValue, 0.01)
        assertEquals(200.0, afterRefresh.netAssets, 0.01)
    }

    /** 单只股票：市值 = 份额 × 现价，用来钉「刷新只改价格、份额由用户记」。 */
    private fun stockAsset(balance: Double, price: Double) = Asset(
        name = "贵州茅台",
        type = AssetType.STOCK,
        symbol = "sh600519",
        account = "测试",
        balance = balance,
        currentPrice = price
    )

    @Test
    fun `周末导入刷新_15点后与15点前都落点_全时段`() = runBlocking {
        val repository = mockk<AssetRepository>(relaxed = true)

        refreshTodaySnapshotAfterImport(
            repository = repository,
            result = result(),
            tag = "test",
            now = LocalDateTime.of(2026, 12, 5, 15, 10)
        )
        coVerify(exactly = 1) { repository.replaceSnapshotForDate("2026-12-05") }

        refreshTodaySnapshotAfterImport(
            repository = repository,
            result = result(),
            tag = "test",
            now = LocalDateTime.of(2026, 12, 5, 14, 59)
        )
        // 12-18 起 15:00 前导入刷新也落点（此前第二步会被闸门拦住）
        coVerify(exactly = 2) { repository.replaceSnapshotForDate("2026-12-05") }
    }

    @Test
    fun `手改过的今日点_自动刷新也覆盖`() = runBlocking {
        // 手改保护作废：自动链路同样按当前持仓 × 当前价重算。
        val repository = mockk<AssetRepository>(relaxed = true)

        val saved = saveTodaySnapshotIfEligible(
            repository = repository,
            result = result(),
            tag = "test",
            now = LocalDateTime.of(2026, 11, 30, 21, 40)
        )

        assertTrue(saved)
        coVerify(exactly = 1) { repository.replaceSnapshotForDate("2026-11-30") }
    }

    @Test
    fun `收盘后正常覆盖当日已有的点`() = runBlocking {
        val repository = mockk<AssetRepository>(relaxed = true)

        saveTodaySnapshotIfEligible(
            repository = repository,
            result = result(),
            tag = "test",
            now = LocalDateTime.of(2026, 11, 30, 21, 40)
        )

        coVerify(exactly = 1) { repository.replaceSnapshotForDate("2026-11-30") }
    }

    @Test
    fun `导入后10点刷新也落点_不再受15点闸门约束`() = runBlocking {
        // 2026-12-18 口径：导入后刷新与 saveTodaySnapshotIfEligible 一样全时段落点。
        val repository = mockk<AssetRepository>(relaxed = true)

        refreshTodaySnapshotAfterImport(
            repository = repository,
            result = result(),
            tag = "test",
            now = LocalDateTime.of(2026, 11, 30, 10, 0)
        )

        coVerify(exactly = 1) { repository.replaceSnapshotForDate("2026-11-30") }
    }

    @Test
    fun `导入后同步被截断_不落点`() = runBlocking {
        // P1-3：导入后刷新复用同一套 snapshotSkipReason，截断轮同样不许写。
        val repository = mockk<AssetRepository>(relaxed = true)

        refreshTodaySnapshotAfterImport(
            repository = repository,
            result = SyncResult(successCount = 2, failedCount = 0, truncatedByTimeLimit = true),
            tag = "test",
            now = LocalDateTime.of(2026, 11, 30, 20, 0)
        )

        coVerify(exactly = 0) { repository.replaceSnapshotForDate(any()) }
    }

    @Test
    fun `20点后补偿仍有基金T1_12-16起照写快照_混合日期点已接受`() = runBlocking {
        // 反转用例（旧名 `20点后补偿仍有基金T1_不写混合快照`，P2-2）：
        // 用户 12-16 拍板「只要刷新有变动就写快照，不管基金净值是不是 T-1」
        // ——现场 20:00:58 手动刷新成功 239 / 21 只基金 T-1，旧规则把快照拦在 20:00:45 的旧值。
        // 现在这一轮（成功 10、失败 0、未截断）照样落点，落下来是混合日期点（已知代价）。
        val repository = mockk<AssetRepository>(relaxed = true)

        val saved = saveTodaySnapshotIfEligible(
            repository = repository,
            result = SyncResult(
                successCount = 10,
                failedCount = 0,
                skippedByReason = mapOf(SKIP_REASON_FUND_NAV_STALE to 2)
            ),
            tag = "test",
            now = LocalDateTime.of(2026, 11, 30, 21, 30)
        )

        assertTrue(saved)
        coVerify(exactly = 1) { repository.replaceSnapshotForDate("2026-11-30") }
    }

    @Test
    fun `导入后刷新也覆盖手改过的今日点`() = runBlocking {
        // 导入后同步与手动刷新同一口径：不再问手改标记，按当前持仓 × 刷新价重算。
        val repository = mockk<AssetRepository>(relaxed = true)

        refreshTodaySnapshotAfterImport(
            repository = repository,
            result = result(),
            tag = "test",
            now = LocalDateTime.of(2026, 11, 30, 21, 0)
        )

        coVerify(exactly = 1) { repository.replaceSnapshotForDate("2026-11-30") }
    }

    // ---------- 2026-12-19 方案 1：手动刷新多放行「本轮全跳过」 ----------
    //
    // 用户口径：手动刷新是显式操作，本轮全部跳过也应当落点——场外基金拿到的是真实的
    // 上一个交易日净值、股票是真实当前价，不存在同一天新旧价混杂。截断 / 失败率过半
    // 同日也被放行；默认来源（自动链路）行为一字未改。

    /** 全跳过轮：0 成功 / 0 失败 / 21 只基金仍是上一交易日净值（周末与 20:00 前的常态）。 */
    private fun allSkippedResult() = SyncResult(
        successCount = 0,
        failedCount = 0,
        skippedByReason = mapOf(SKIP_REASON_FUND_NAV_STALE to 21)
    )

    @Test
    fun `手动刷新本轮全跳过_周六21点也落点`() = runBlocking {
        val repository = mockk<AssetRepository>(relaxed = true)
        coEvery { repository.replaceSnapshotForDate("2026-12-05") } returns AssetSnapshot(
            date = "2026-12-05",
            totalAssets = 100.0,
            totalLiabilities = 0.0,
            netAssets = 100.0
        )

        val saved = saveTodaySnapshotIfEligible(
            repository = repository,
            result = allSkippedResult(),
            tag = "test",
            now = LocalDateTime.of(2026, 12, 5, 21, 0),
            origin = SnapshotWriteOrigin.MANUAL_REFRESH
        )

        assertTrue(saved)
        coVerify(exactly = 1) { repository.replaceSnapshotForDate("2026-12-05") }
    }

    @Test
    fun `自动链路本轮全跳过_默认来源仍不落点`() = runBlocking {
        // 21:30 补偿 / 21:40 兜底 / 冷启动都不传 origin，必须保持「全跳过不存」，
        // 否则周末会被自动链路造出等值点。
        val repository = mockk<AssetRepository>(relaxed = true)

        val saved = saveTodaySnapshotIfEligible(
            repository = repository,
            result = allSkippedResult(),
            tag = "test",
            now = LocalDateTime.of(2026, 12, 5, 21, 40)
        )

        assertFalse(saved)
        coVerify(exactly = 0) { repository.replaceSnapshotForDate(any()) }
    }

    @Test
    fun `手动刷新本轮截断_也落点`() = runBlocking {
        // 2026-12-19 用户口径（每天不能缺点）：同一天里混了新旧价的微小误差可接受，
        // 手动刷新是显式操作，截断不再拦。
        val repository = mockk<AssetRepository>(relaxed = true)
        coEvery { repository.replaceSnapshotForDate("2026-12-05") } returns AssetSnapshot(
            date = "2026-12-05",
            totalAssets = 100.0,
            totalLiabilities = 0.0,
            netAssets = 100.0
        )

        val saved = saveTodaySnapshotIfEligible(
            repository = repository,
            result = SyncResult(
                successCount = 0,
                failedCount = 0,
                truncatedByTimeLimit = true,
                skippedByReason = mapOf("超时截断" to 40)
            ),
            tag = "test",
            now = LocalDateTime.of(2026, 12, 5, 21, 0),
            origin = SnapshotWriteOrigin.MANUAL_REFRESH
        )

        assertTrue(saved)
        coVerify(exactly = 1) { repository.replaceSnapshotForDate("2026-12-05") }
    }

    @Test
    fun `手动刷新失败率过半_也落点`() = runBlocking {
        // 显式刷新一律落点：1 成 3 败也不再拦（误差可接受）。
        val repository = mockk<AssetRepository>(relaxed = true)
        coEvery { repository.replaceSnapshotForDate("2026-12-05") } returns AssetSnapshot(
            date = "2026-12-05",
            totalAssets = 100.0,
            totalLiabilities = 0.0,
            netAssets = 100.0
        )

        val saved = saveTodaySnapshotIfEligible(
            repository = repository,
            result = SyncResult(successCount = 1, failedCount = 3),
            tag = "test",
            now = LocalDateTime.of(2026, 12, 5, 21, 0),
            origin = SnapshotWriteOrigin.MANUAL_REFRESH
        )

        assertTrue(saved)
        coVerify(exactly = 1) { repository.replaceSnapshotForDate("2026-12-05") }
    }

    @Test
    fun `手动刷新撞上手改_照常落点`() = runBlocking {
        // 手改保护已作废：手改只记当时的金额，刷新按当前份额 × 刷新价重算并覆盖。
        val repository = mockk<AssetRepository>(relaxed = true)
        coEvery { repository.replaceSnapshotForDate("2026-12-05") } returns AssetSnapshot(
            date = "2026-12-05",
            totalAssets = 100.0,
            totalLiabilities = 0.0,
            netAssets = 100.0
        )

        val saved = saveTodaySnapshotIfEligible(
            repository = repository,
            result = allSkippedResult(),
            tag = "test",
            now = LocalDateTime.of(2026, 12, 5, 21, 0),
            origin = SnapshotWriteOrigin.MANUAL_REFRESH
        )

        assertTrue(saved)
        coVerify(exactly = 1) { repository.replaceSnapshotForDate("2026-12-05") }
    }

    // ---------- 2026-12-22：自动链路「15:00 前也落点，但只在价格确有更新时写」 ----------
    //
    // 用户原话「价格变动就保存快照」「以最新最准确的数据为准」：闸门拆掉之后，
    // 反方向也必须收口——零成功（纯缓存命中 / 全跳过 / 空轮）不重写同日快照，
    // 否则同一天里会把同一个数反复先删后插。

    @Test
    fun `自动链路14点确有更新_落点`() = runBlocking {
        val repository = mockk<AssetRepository>(relaxed = true)
        coEvery { repository.replaceSnapshotForDate("2026-12-04") } returns AssetSnapshot(
            date = "2026-12-04",
            totalAssets = 100.0,
            totalLiabilities = 0.0,
            netAssets = 100.0
        )

        val saved = saveTodaySnapshotIfEligible(
            repository = repository,
            result = result(),
            tag = "test",
            now = LocalDateTime.of(2026, 12, 4, 14, 0)
        )

        assertTrue(saved)
        coVerify(exactly = 1) { repository.replaceSnapshotForDate("2026-12-04") }
    }

    @Test
    fun `自动链路零成功_15点前也不重复写`() = runBlocking {
        // 全跳过（缓存过期 / 基金 T-1）：本轮没有任何价格更新。
        val repository = mockk<AssetRepository>(relaxed = true)

        val saved = saveTodaySnapshotIfEligible(
            repository = repository,
            result = SyncResult(
                successCount = 0,
                failedCount = 0,
                skippedByReason = mapOf("缓存过期" to 30)
            ),
            tag = "test",
            now = LocalDateTime.of(2026, 12, 4, 14, 0)
        )

        assertFalse(saved)
        coVerify(exactly = 0) { repository.replaceSnapshotForDate(any()) }
    }

    @Test
    fun `自动链路全0空轮_也不重复写`() = runBlocking {
        // 全 0 极端（资产被偏好全部过滤）：完整性判据仍按「无害覆盖」放行，
        // 但 12-22 起落点入口自己要求 successCount > 0，所以最终不写。
        val repository = mockk<AssetRepository>(relaxed = true)

        val saved = saveTodaySnapshotIfEligible(
            repository = repository,
            result = SyncResult(successCount = 0, failedCount = 0),
            tag = "test",
            now = LocalDateTime.of(2026, 12, 4, 14, 0)
        )

        assertFalse(saved)
        coVerify(exactly = 0) { repository.replaceSnapshotForDate(any()) }
    }

    @Test
    fun `自动链路空组合_不落点`() = runBlocking {
        // createSnapshot 对「没有非债务持仓」返回 null：不写、也不删同日旧行。
        val repository = mockk<AssetRepository>(relaxed = true)
        coEvery { repository.replaceSnapshotForDate("2026-12-04") } returns null

        val saved = saveTodaySnapshotIfEligible(
            repository = repository,
            result = result(),
            tag = "test",
            now = LocalDateTime.of(2026, 12, 4, 14, 0)
        )

        assertFalse(saved)
        coVerify(exactly = 1) { repository.replaceSnapshotForDate("2026-12-04") }
    }

    @Test
    fun `取价成功后自动链路立即落点_不依赖切到历史页`() = runBlocking {
        // 2026-12-22 真机：13:50 冷启动同步成功 167 只，当天第一个点却等到 14:19
        // 用户切到历史页手动保存才有。落点必须由取价成功这条自动链路当场完成。
        val repository = mockk<AssetRepository>(relaxed = true)
        coEvery { repository.replaceSnapshotForDate("2026-12-22") } returns AssetSnapshot(
            date = "2026-12-22",
            totalAssets = 100.0,
            totalLiabilities = 0.0,
            netAssets = 100.0
        )
        val now = LocalDateTime.of(2026, 12, 22, 13, 50)
        val result = SyncResult(
            successCount = 167,
            failedCount = 0,
            roundId = 118_751_233,
            roundCompletedAtMillis = now.atZone(com.example.stockdiary.common.MarketClock.zone)
                .toInstant().toEpochMilli(),
            succeededAssetIds = setOf(1L)
        )
        val route = coldStartSnapshotRoute(
            outcome = ColdStartRefreshOutcome.Completed(result),
            assets = listOf(
                Asset(
                    id = 1L,
                    name = "测试股票",
                    type = AssetType.STOCK,
                    symbol = "sh600519",
                    account = "测试",
                    balance = 10.0,
                    currentPrice = 10.0
                )
            ),
            closeSnapshotExistsToday = false,
            now = now,
            quoteAsOfDates = mapOf("sh600519" to "2026-12-22")
        )
        assertEquals("15:00 前补刷成功落盘中点", ColdStartSnapshotRoute.SYNC_RESULT, route)

        val saved = saveTodaySnapshotIfEligible(
            repository = repository,
            result = result,
            tag = "test",
            now = now
        )

        assertTrue("取价成功后必须立即落点", saved)
        coVerify(exactly = 1) { repository.replaceSnapshotForDate("2026-12-22") }
    }

    // ---------- P2-02：并发全量轮的「合并落点」闸门只拦自动链路 ----------
    //
    // 现场：后台全量轮在途，用户点手动刷新（两者互不互斥）→ 手动轮先收尾，撞
    // `isFullSyncInProgress()` 直接不写；那一轮后台全量若截断 / 失败率过半 / 全跳过也不写，
    // 于是没人补写（价格已更新、首页已变，历史页今日点仍是旧值）。

    @Test
    fun `另一轮全量在途_手动刷新照常落点`() = runBlocking {
        val repository = mockk<AssetRepository>(relaxed = true)
        coEvery { repository.replaceSnapshotForDate("2026-11-30") } returns AssetSnapshot(
            date = "2026-11-30",
            totalAssets = 100.0,
            totalLiabilities = 0.0,
            netAssets = 100.0
        )

        val saved = PriceSyncCoordinator.withSimulatedFullSyncInProgressForTesting {
            saveTodaySnapshotIfEligible(
                repository = repository,
                result = result(),
                tag = "test",
                now = LocalDateTime.of(2026, 11, 30, 21, 35),
                origin = SnapshotWriteOrigin.MANUAL_REFRESH
            )
        }

        assertTrue("手动刷新自己这轮 sync 已结束，不得把落点让给还没结束的另一轮", saved)
        coVerify(exactly = 1) { repository.replaceSnapshotForDate("2026-11-30") }
    }

    @Test
    fun `另一轮全量在途_自动链路仍按合并处理不落点`() = runBlocking {
        // 自动链路（后台 Worker / 冷启动 / 补偿）保留原合并语义：它写的可能是半新半旧的中间态，
        // 留给最后完成的那一轮统一按最新价写一次。这条是「把闸门整个删掉」这一变异点的探针。
        val repository = mockk<AssetRepository>(relaxed = true)

        val saved = PriceSyncCoordinator.withSimulatedFullSyncInProgressForTesting {
            saveTodaySnapshotIfEligible(
                repository = repository,
                result = result(),
                tag = "test",
                now = LocalDateTime.of(2026, 11, 30, 21, 35)
            )
        }

        assertFalse("自动链路在另一轮全量在途时必须继续合并", saved)
        coVerify(exactly = 0) { repository.replaceSnapshotForDate(any()) }
    }

    @Test
    fun `另一轮全量在途_导入后落点不再被吞`() = runBlocking {
        // 导入后落点的前置条件本就要求「本轮 sync 已完成」，让位只会让今天缺点（P2-02）。
        val repository = mockk<AssetRepository>(relaxed = true)

        PriceSyncCoordinator.withSimulatedFullSyncInProgressForTesting {
            refreshTodaySnapshotAfterImport(
                repository = repository,
                result = result(),
                tag = "test",
                now = LocalDateTime.of(2026, 11, 30, 21, 35)
            )
        }

        coVerify(exactly = 1) { repository.replaceSnapshotForDate("2026-11-30") }
    }

    @Test
    fun `另一轮全量在途_导入后同步不完整仍不落点`() = runBlocking {
        // 删掉的是「让位」这个提前 return，完整性判据（截断 / 全跳过 / 失败率过半）一字未动。
        val repository = mockk<AssetRepository>(relaxed = true)

        PriceSyncCoordinator.withSimulatedFullSyncInProgressForTesting {
            refreshTodaySnapshotAfterImport(
                repository = repository,
                result = SyncResult(successCount = 2, failedCount = 0, truncatedByTimeLimit = true),
                tag = "test",
                now = LocalDateTime.of(2026, 11, 30, 21, 35)
            )
        }

        coVerify(exactly = 0) { repository.replaceSnapshotForDate(any()) }
    }
}
