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
 * 自动写当日快照的两道硬闸门。
 *
 * 纯函数测试只能证明「闸门怎么判」，证明不了调用方有没有真的先问闸门；
 * 这里用 mock 仓库直接调落盘入口，钉住两条会不可逆丢数据的路径：
 * - 15:00 前（午间价）不得覆盖当日点（周末同样适用）；
 * - 用户手动修正过的今日点，任何自动重算都不得覆盖（覆盖会清标记且金额不可恢复）。
 *
 * 另钉住用户 2026-12-04 拍板的新口径：周六 15:00 后正常落点，与工作日同一规则。
 *
 * `now` 是入口的显式参数，不依赖测试机当前时间，午夜跑也稳定。
 */
class SyncSnapshotWriteGuardTest {

    private fun result() = SyncResult(successCount = 3, failedCount = 0)

    @Test
    fun `14点59不落点_且不查手动标记`() = runBlocking {
        val repository = mockk<AssetRepository>(relaxed = true)
        val saved = saveTodaySnapshotIfEligible(
            repository = repository,
            result = result(),
            tag = "test",
            now = LocalDateTime.of(2026, 11, 30, 14, 59)
        )

        assertFalse(saved)
        verify(exactly = 0) { repository.isSnapshotManuallyAdjusted(any()) }
        coVerify(exactly = 0) { repository.replaceSnapshotForDate(any()) }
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
    fun `周末15点后导入刷新也落点_15点前仍不落`() = runBlocking {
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
        coVerify(exactly = 1) { repository.replaceSnapshotForDate(any()) }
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
    fun `导入后刷新同样受15点闸门约束`() = runBlocking {
        val repository = mockk<AssetRepository>(relaxed = true)

        refreshTodaySnapshotAfterImport(
            repository = repository,
            result = result(),
            tag = "test",
            now = LocalDateTime.of(2026, 11, 30, 10, 0)
        )

        coVerify(exactly = 0) { repository.replaceSnapshotForDate(any()) }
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
}
