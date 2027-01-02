package com.example.stockdiary.data.sync

import android.content.Context
import com.example.stockdiary.data.prefs.SnapshotFloorPointStore
import com.example.stockdiary.data.repository.AssetRepository
import com.example.stockdiary.data.repository.PriceSyncPreferencesManager
import com.example.stockdiary.data.repository.SnapshotRepository
import com.example.stockdiary.database.AssetSnapshot
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.time.LocalDateTime

/**
 * 「每日保底点」判定与落盘。
 *
 * 用户 2026-12-19 口径：**每天不能缺点**。收盘点（21:30 补偿 / 21:40 兜底）仍是主路径；
 * 兜底时刻（21:40）过后当天仍一个点都没有时，才用当时可用数据强制补一个保底点，
 * 即使同步被截断或基金仍是 T-1 也照补。
 *
 * 这里钉住四条边界：
 * - 没到 21:40 一律不补（不能抢在收盘主路径前面）；
 * - 当天已有任何点（收盘点 / 手动刷新点 / 手改点）一律不补，也绝不覆盖；
 * - 空组合（createSnapshot 返回 null）不落；
 * - 非交易日同样只补一次（第二次调用看到当天已有点 → 不再写）。
 */
class FloorSnapshotPolicyTest {

    private val context = mockk<Context>(relaxed = true)
    private val repository = mockk<AssetRepository>(relaxed = true)
    private val snapshotRepository = mockk<SnapshotRepository>(relaxed = true)
    private val floorStore = mockk<SnapshotFloorPointStore>(relaxed = true)

    @Before
    fun setUp() {
        mockkObject(SnapshotFloorPointStore)
        every { SnapshotFloorPointStore.getInstance(any()) } returns floorStore
    }

    @After
    fun tearDown() {
        unmockkObject(SnapshotFloorPointStore)
    }

    private fun snapshot(date: String, timestamp: Long) = AssetSnapshot(
        date = date,
        timestamp = timestamp,
        totalAssets = 100.0,
        totalLiabilities = 0.0,
        netAssets = 100.0
    )

    private fun floorAt(
        now: LocalDateTime,
        existing: AssetSnapshot?,
        created: AssetSnapshot? = snapshot(now.toLocalDate().toString(), 0L),
        trigger: FloorSnapshotTrigger = FloorSnapshotTrigger.WORKER_GIVE_UP
    ) = runBlocking {
        coEvery { snapshotRepository.getSnapshotByDate(any()) } returns existing
        coEvery { repository.createSnapshot(any()) } returns created
        saveFloorSnapshotAt(
            now = now,
            context = context,
            repository = repository,
            snapshotRepository = snapshotRepository,
            tag = "test",
            trigger = trigger
        )
    }

    @Test
    fun `21点39没点_不补`() {
        // 保底时刻之前不抢跑：21:30 补偿 / 21:40 兜底还有机会给出真正的收盘点。
        assertFalse(isFloorSnapshotWindow(LocalDateTime.of(2026, 12, 5, 21, 39)))
        assertFalse(isFloorSnapshotWindow(LocalDateTime.of(2026, 12, 5, 15, 0)))
        assertTrue(isFloorSnapshotWindow(LocalDateTime.of(2026, 12, 5, 21, 40)))
        assertTrue(isFloorSnapshotWindow(LocalDateTime.of(2026, 12, 5, 23, 59)))
    }

    @Test
    fun `21点39没点_落盘入口也不补`() {
        val saved = floorAt(
            now = LocalDateTime.of(2026, 12, 5, 21, 39),
            existing = null
        )

        assertFalse(saved)
        coVerify(exactly = 0) { repository.createSnapshot(any()) }
    }

    @Test
    fun `周六21点40没点_补一次并打保底标记`() {
        // 非交易日也补：当天完全没点时先给一个点，长期记录里缺一天比小偏差更糟。
        val saved = floorAt(
            now = LocalDateTime.of(2026, 12, 5, 21, 40),
            existing = null
        )

        assertTrue(saved)
        coVerify(exactly = 1) { repository.createSnapshot("2026-12-05") }
        verify(exactly = 1) { floorStore.mark("2026-12-05") }
    }

    @Test
    fun `已有收盘点_不再补保底_也不覆盖`() {
        // 21:30 补偿已落 21:30 的收盘点：保底点不得覆盖，也不重复写。
        val close = snapshot("2026-12-05", 1_765_000_000_000L)
        val saved = floorAt(
            now = LocalDateTime.of(2026, 12, 5, 21, 41),
            existing = close
        )

        assertFalse(saved)
        coVerify(exactly = 0) { repository.createSnapshot(any()) }
        verify(exactly = 0) { floorStore.mark(any()) }
    }

    @Test
    fun `非交易日只补一次_第二次看到当天已有点就不写`() {
        // 第一次：当天无点 → 补；第二次（同一天稍晚）：getSnapshotByDate 已能读到 → 不再补。
        val now = LocalDateTime.of(2026, 12, 6, 22, 10) // 周日
        val first = floorAt(now = now, existing = null)
        val second = floorAt(now = now.plusMinutes(20), existing = snapshot("2026-12-06", 0L))

        assertTrue(first)
        assertFalse(second)
        coVerify(exactly = 1) { repository.createSnapshot("2026-12-06") }
    }

    @Test
    fun `空组合_不落`() {
        // createSnapshot 对「没有任何非债务持仓」返回 null，保底点也不该落，更不该打标记。
        val saved = floorAt(
            now = LocalDateTime.of(2026, 12, 5, 21, 40),
            existing = null,
            created = null
        )

        assertFalse(saved)
        verify(exactly = 0) { floorStore.mark(any()) }
    }

    @Test
    fun `起点21点39_放弃时刻21点45_仍补`() {
        // M4：判定必须用「放弃这一刻」的时间。Worker 可能在 21:39 启动、21:45 才走到
        // 我的放弃分支；若沿用开头捕获的 now 会得出「还没到 21:40」而整天缺点。
        // 生产入口 saveFloorSnapshotIfDayEmpty 不自带 now，内部 nowShanghai()，
        // 这个用例用可注入版本模拟「放弃时刻」。
        assertFalse(
            "21:39 那一刻不补，把机会留给 21:40 兜底",
            floorAt(now = LocalDateTime.of(2026, 12, 5, 21, 39), existing = null)
        )
        val savedAtGiveUp = floorAt(
            now = LocalDateTime.of(2026, 12, 5, 21, 45),
            existing = null
        )

        assertTrue("放弃时刻已过 21:40，必须补", savedAtGiveUp)
        coVerify(exactly = 1) { repository.createSnapshot("2026-12-05") }
    }

    @Test
    fun `取消轮也补_但仍以保底点身份落`() {
        // H1：冷启动被取消/失败时仍补保底点（用户口径：宁可有点），
        // 身份必须是保底点——store 打标记，后续真收盘点才能覆盖它。
        val saved = floorAt(
            now = LocalDateTime.of(2026, 12, 6, 22, 10),
            existing = null,
            trigger = FloorSnapshotTrigger.COLD_START_CANCELLED
        )

        assertTrue(saved)
        verify(exactly = 1) { floorStore.mark("2026-12-06") }
    }

    @Test
    fun `表过期_保底点保守不补`() {
        // 2028-03-06 周一（表外年份）：宁可当天缺点，也不拿未知日期的旧价造错误点
        val expired = LocalDateTime.of(2028, 3, 6, 21, 40)
        assertFalse(shouldSaveFloorSnapshot(expired, hasSnapshotToday = false))
        val saved = floorAt(now = expired, existing = null)

        assertFalse(saved)
        coVerify(exactly = 0) { repository.createSnapshot(any()) }
        verify(exactly = 0) { floorStore.mark(any()) }
    }

    @Test
    fun `补保底点_不写今晚已完成标记`() {
        // 保底点是「当天完全没点」的强补，不是收盘点：一旦顺手写了「今晚已完成」，
        // 21:30 补偿与次日冷启动的真实收盘价就再也补不进来（当天永久停在这个点）。
        // 该标记只允许收盘补偿轮按自己的结果写（shouldMarkCloseRefreshComplete）。
        val prefs = mockk<PriceSyncPreferencesManager>(relaxed = true)
        mockkObject(PriceSyncPreferencesManager)
        every { PriceSyncPreferencesManager.getInstance(any()) } returns prefs
        try {
            val saved = floorAt(now = LocalDateTime.of(2026, 12, 5, 21, 40), existing = null)

            assertTrue("保底点本身要落下来", saved)
            verify(exactly = 0) { prefs.setLastCloseRefreshTimeMillis(any()) }
            verify(exactly = 0) { prefs.clearCloseRefreshAttempts() }
            verify(exactly = 0) { prefs.recordCloseRefreshAttempt(any()) }
        } finally {
            unmockkObject(PriceSyncPreferencesManager)
        }
    }
}
