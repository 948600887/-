package com.example.stockdiary.data.sync

import com.example.stockdiary.data.repository.AssetRepository
import com.example.stockdiary.database.AssetSnapshot
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.runBlocking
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
 * - 用户手动修正过的今日点，任何自动重算都不得覆盖（覆盖会清标记且金额不可恢复）；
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
    fun `10点刷新_全时段落点_且会查手动修正标记`() = runBlocking {
        // 2026-12-18 用户拍板「只要资产或价格变动或点击刷新就保存快照」：
        // 15:00 闸门已从本入口拆掉，10:00 的刷新照落当日快照（此前会被跳过）。
        val repository = mockk<AssetRepository>(relaxed = true)
        every { repository.isSnapshotManuallyAdjusted("2026-11-30") } returns false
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
        verify(exactly = 1) { repository.isSnapshotManuallyAdjusted("2026-11-30") }
        coVerify(exactly = 1) { repository.replaceSnapshotForDate("2026-11-30") }
    }

    @Test
    fun `周六15点01同步成功_与工作日同一规则落点`() = runBlocking {
        // 用户拍板覆盖旧口径：周末 15:00 后刷新也要留快照点（用的是上一个交易日的价）。
        val repository = mockk<AssetRepository>(relaxed = true)
        every { repository.isSnapshotManuallyAdjusted("2026-12-05") } returns false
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
        verify(exactly = 1) { repository.isSnapshotManuallyAdjusted("2026-12-05") }
        coVerify(exactly = 1) { repository.replaceSnapshotForDate("2026-12-05") }
    }

    @Test
    fun `周末手动修正过的今日点_刷新仍不覆盖`() = runBlocking {
        val repository = mockk<AssetRepository>(relaxed = true)
        every { repository.isSnapshotManuallyAdjusted("2026-12-05") } returns true

        val saved = saveTodaySnapshotIfEligible(
            repository = repository,
            result = result(),
            tag = "test",
            now = LocalDateTime.of(2026, 12, 5, 21, 40)
        )

        assertFalse(saved)
        coVerify(exactly = 0) { repository.replaceSnapshotForDate(any()) }
    }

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
    fun `手动修正过的今日点_自动刷新不得覆盖`() = runBlocking {
        val repository = mockk<AssetRepository>(relaxed = true)
        every { repository.isSnapshotManuallyAdjusted("2026-11-30") } returns true

        val saved = saveTodaySnapshotIfEligible(
            repository = repository,
            result = result(),
            tag = "test",
            now = LocalDateTime.of(2026, 11, 30, 21, 40)
        )

        assertFalse(saved)
        coVerify(exactly = 0) { repository.replaceSnapshotForDate(any()) }
    }

    @Test
    fun `未被手动修正的今日点_收盘后仍正常覆盖`() = runBlocking {
        val repository = mockk<AssetRepository>(relaxed = true)
        every { repository.isSnapshotManuallyAdjusted("2026-11-30") } returns false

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
        every { repository.isSnapshotManuallyAdjusted(any()) } returns false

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
    fun `导入后刷新不得覆盖手动修正的今日点`() = runBlocking {
        val repository = mockk<AssetRepository>(relaxed = true)
        every { repository.isSnapshotManuallyAdjusted("2026-11-30") } returns true

        refreshTodaySnapshotAfterImport(
            repository = repository,
            result = result(),
            tag = "test",
            now = LocalDateTime.of(2026, 11, 30, 21, 0)
        )

        coVerify(exactly = 0) { repository.replaceSnapshotForDate(any()) }
    }

    // ---------- 2026-12-19 方案 1：手动刷新多放行「本轮全跳过」 ----------
    //
    // 用户口径：手动刷新是显式操作，本轮全部跳过也应当落点——场外基金拿到的是真实的
    // 上一个交易日净值、股票是真实当前价，不存在同一天新旧价混杂。截断 / 失败率过半 /
    // 手动修正三条照旧拦；默认来源（自动链路）行为一字未改。

    /** 全跳过轮：0 成功 / 0 失败 / 21 只基金仍是上一交易日净值（周末与 20:00 前的常态）。 */
    private fun allSkippedResult() = SyncResult(
        successCount = 0,
        failedCount = 0,
        skippedByReason = mapOf(SKIP_REASON_FUND_NAV_STALE to 21)
    )

    @Test
    fun `手动刷新本轮全跳过_周六21点也落点`() = runBlocking {
        val repository = mockk<AssetRepository>(relaxed = true)
        every { repository.isSnapshotManuallyAdjusted("2026-12-05") } returns false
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
        // 放行不等于跳过保护：手动修正标记仍必须先查
        verify(exactly = 1) { repository.isSnapshotManuallyAdjusted("2026-12-05") }
        coVerify(exactly = 1) { repository.replaceSnapshotForDate("2026-12-05") }
    }

    @Test
    fun `自动链路本轮全跳过_默认来源仍不落点`() = runBlocking {
        // 21:30 补偿 / 21:40 兜底 / 冷启动都不传 origin，必须保持「全跳过不存」，
        // 否则周末会被自动链路造出等值点。
        val repository = mockk<AssetRepository>(relaxed = true)
        every { repository.isSnapshotManuallyAdjusted(any()) } returns false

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
        every { repository.isSnapshotManuallyAdjusted(any()) } returns false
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
        every { repository.isSnapshotManuallyAdjusted(any()) } returns false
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
    fun `手动刷新撞上手动修正_仍不落点`() = runBlocking {
        // 手改金额不可恢复：放行「全跳过」不改变「手动修正优先」。
        val repository = mockk<AssetRepository>(relaxed = true)
        every { repository.isSnapshotManuallyAdjusted("2026-12-05") } returns true

        val saved = saveTodaySnapshotIfEligible(
            repository = repository,
            result = allSkippedResult(),
            tag = "test",
            now = LocalDateTime.of(2026, 12, 5, 21, 0),
            origin = SnapshotWriteOrigin.MANUAL_REFRESH
        )

        assertFalse(saved)
        coVerify(exactly = 0) { repository.replaceSnapshotForDate(any()) }
    }
}
