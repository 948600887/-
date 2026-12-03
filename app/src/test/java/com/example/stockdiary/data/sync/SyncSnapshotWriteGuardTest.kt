package com.example.stockdiary.data.sync

import com.example.stockdiary.data.repository.AssetRepository
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Test
import java.time.LocalDateTime

/**
 * 自动写当日快照的两道硬闸门。
 *
 * 纯函数测试只能证明「闸门怎么判」，证明不了调用方有没有真的先问闸门；
 * 这里用 mock 仓库直接调落盘入口，钉住两条会不可逆丢数据的路径：
 * - 15:00 前（午间价）不得覆盖当日点；
 * - 用户手动修正过的今日点，任何自动重算都不得覆盖（覆盖会清标记且金额不可恢复）。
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
    fun `非交易日21点40也不落点_且不查手动标记`() = runBlocking {
        val repository = mockk<AssetRepository>(relaxed = true)
        val saved = saveTodaySnapshotIfEligible(
            repository = repository,
            result = result(),
            tag = "test",
            now = LocalDateTime.of(2026, 10, 1, 21, 40) // 国庆
        )

        assertFalse(saved)
        verify(exactly = 0) { repository.isSnapshotManuallyAdjusted(any()) }
        coVerify(exactly = 0) { repository.replaceSnapshotForDate(any()) }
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
            syncedCount = 2,
            tag = "test",
            now = LocalDateTime.of(2026, 11, 30, 10, 0)
        )

        coVerify(exactly = 0) { repository.replaceSnapshotForDate(any()) }
    }

    @Test
    fun `导入后刷新不得覆盖手动修正的今日点`() = runBlocking {
        val repository = mockk<AssetRepository>(relaxed = true)
        every { repository.isSnapshotManuallyAdjusted("2026-11-30") } returns true

        refreshTodaySnapshotAfterImport(
            repository = repository,
            syncedCount = 2,
            tag = "test",
            now = LocalDateTime.of(2026, 11, 30, 21, 0)
        )

        coVerify(exactly = 0) { repository.replaceSnapshotForDate(any()) }
    }
}
