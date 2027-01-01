package com.example.stockdiary.ui.viewmodels

import com.example.stockdiary.common.MarketClock
import com.example.stockdiary.data.calculator.SnapshotAmountInput
import com.example.stockdiary.data.prefs.DashboardPreferences
import com.example.stockdiary.data.prefs.DashboardPreferencesManager
import com.example.stockdiary.data.repository.AssetRepository
import com.example.stockdiary.data.repository.SnapshotRepository
import com.example.stockdiary.database.Asset
import com.example.stockdiary.database.AssetSnapshot
import com.example.stockdiary.database.AssetType
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test
import java.time.LocalDate

/**
 * 历史页读取链路的两条回归：
 * 1. Room/磁盘异常不能被当成「没有历史数据」——页面要进入错误态并允许重试；
 * 2. 保存快照的真实异常不能被 createSnapshot 吞成 null 后误报成「当天没有持仓」。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class HistoryViewModelTest {

    companion object {
        private val mainDispatcher = UnconfinedTestDispatcher()

        @BeforeClass
        @JvmStatic
        fun setupMain() {
            Dispatchers.setMain(mainDispatcher)
        }

        @AfterClass
        @JvmStatic
        fun resetMainDispatcher() {
            Dispatchers.resetMain()
        }
    }

    private val assetRepository = mockk<AssetRepository>(relaxed = true)
    /** 快照读写改由快照仓库本身提供（体检第 7 条：不再经 AssetRepository 的一行转发） */
    private val snapshotRepository = mockk<SnapshotRepository>(relaxed = true)
    private val preferencesManager = mockk<DashboardPreferencesManager>(relaxed = true)

    private val asset = Asset(
        name = "长江电力", type = AssetType.STOCK, symbol = "600900",
        account = "默认", balance = 1000.0
    )

    private fun stubPreferences() {
        every { preferencesManager.preferences } returns MutableStateFlow(DashboardPreferences())
    }

    private fun stubEmptySnapshotFlows() {
        every { snapshotRepository.getSnapshotsInDateRange(any(), any()) } returns flowOf(emptyList())
        every { snapshotRepository.getInvalidDateSnapshots() } returns flowOf(emptyList())
        every { snapshotRepository.getSnapshotBeforeDate(any()) } returns flowOf(null)
        every { snapshotRepository.getSnapshotCountFlow() } returns flowOf(1)
    }

    @Test
    fun `快照读取流异常时进入错误态而不是空数据`() = runBlocking {
        stubPreferences()
        every { assetRepository.getAllAssets() } returns flowOf(listOf(asset))
        every { snapshotRepository.getSnapshotsInDateRange(any(), any()) } returns
            flow { throw RuntimeException("database is locked") }
        every { snapshotRepository.getInvalidDateSnapshots() } returns flowOf(emptyList())
        every { snapshotRepository.getSnapshotBeforeDate(any()) } returns flowOf(null)
        every { snapshotRepository.getSnapshotCountFlow() } returns flowOf(1)

        val vm = HistoryViewModel(assetRepository, snapshotRepository, preferencesManager)

        val state = withTimeout(5_000) {
            vm.uiState.first { it.snapshotsFrameReady }
        }

        assertFalse("读取失败时不能继续显示加载态", state.isLoading)
        assertNotNull("读取失败必须暴露页面级错误", state.loadError)
        assertTrue("错误态下不应把空列表当成功结果", state.filteredSnapshots.isEmpty())
    }

    @Test
    fun `体检缓存脏日期为0时_跳过getInvalidDateSnapshots全表扫描`() = runBlocking {
        stubPreferences()
        stubEmptySnapshotFlows()
        every { assetRepository.getAllAssets() } returns flowOf(listOf(asset))

        val vm = HistoryViewModel(
            assetRepository,
            snapshotRepository,
            preferencesManager,
            cachedInvalidSnapshotDates = { 0 }
        )
        val state = withTimeout(5_000) {
            vm.uiState.first { it.snapshotsFrameReady }
        }

        verify(exactly = 0) { snapshotRepository.getInvalidDateSnapshots() }
        assertFalse(state.isLoading)
    }

    @Test
    fun `保存快照的真实异常不会被误报成当天没有持仓`() = runBlocking {
        stubPreferences()
        every { assetRepository.getAllAssets() } returns flowOf(listOf(asset))
        every { snapshotRepository.getSnapshotsInDateRange(any(), any()) } returns flowOf(emptyList())
        every { snapshotRepository.getInvalidDateSnapshots() } returns flowOf(emptyList())
        every { snapshotRepository.getSnapshotBeforeDate(any()) } returns flowOf(null)
        every { snapshotRepository.getSnapshotCountFlow() } returns flowOf(1)
        coEvery { assetRepository.createSnapshot(any()) } throws RuntimeException("disk full")

        val vm = HistoryViewModel(assetRepository, snapshotRepository, preferencesManager)
        vm.saveSnapshot()

        val state = withTimeout(5_000) {
            vm.uiState.first { it.saveResult != null }
        }
        val result = state.saveResult!!
        assertTrue(result.isFailure)
        assertEquals("disk full", result.exceptionOrNull()?.message)
        assertNotEquals(
            "当天没有持仓，未保存快照",
            state.errorMessage
        )
    }

    @Test
    fun `五项资产全为 0 时拒绝保存并提示`() = runBlocking {
        stubPreferences()
        every { assetRepository.getAllAssets() } returns flowOf(listOf(asset))
        every { snapshotRepository.getSnapshotsInDateRange(any(), any()) } returns flowOf(emptyList())
        every { snapshotRepository.getInvalidDateSnapshots() } returns flowOf(emptyList())
        every { snapshotRepository.getSnapshotBeforeDate(any()) } returns flowOf(null)
        every { snapshotRepository.getSnapshotCountFlow() } returns flowOf(1)

        val vm = HistoryViewModel(assetRepository, snapshotRepository, preferencesManager)
        vm.setSnapshotManagerVisible(true)
        vm.updateManagedSnapshot("2026-11-01", SnapshotAmountInput())

        val state = withTimeout(5_000) {
            vm.uiState.first { it.managerError != null }
        }
        assertEquals("编辑快照失败：至少填写一项资产金额", state.managerError)
        assertNull("管理动作失败不应再写页面级 Snackbar 状态", state.errorMessage)
        coVerify(exactly = 0) { assetRepository.updateSnapshotAmounts(any(), any()) }
    }

    @Test
    fun `HIS02 快照管理删除失败写 managerError 且不发页面错误`() = runBlocking {
        stubPreferences()
        every { assetRepository.getAllAssets() } returns flowOf(listOf(asset))
        stubEmptySnapshotFlows()
        coEvery { snapshotRepository.deleteSnapshotsByDate("2026-11-01") } throws
            RuntimeException("db locked")

        val vm = HistoryViewModel(assetRepository, snapshotRepository, preferencesManager)
        vm.setSnapshotManagerVisible(true)
        vm.deleteManagedSnapshot("2026-11-01")

        val state = withTimeout(5_000) { vm.uiState.first { it.managerError != null } }
        assertEquals("删除快照失败：db locked", state.managerError)
        assertNull(state.errorMessage)
        assertFalse(state.isManagerOperating)
    }

    @Test
    fun `HIS02 快照管理更新返回 false 时必须给失败回执`() = runBlocking {
        stubPreferences()
        every { assetRepository.getAllAssets() } returns flowOf(listOf(asset))
        stubEmptySnapshotFlows()
        val input = SnapshotAmountInput(stock = 100.0)
        coEvery { assetRepository.updateSnapshotAmounts("2026-11-01", input) } returns false

        val vm = HistoryViewModel(assetRepository, snapshotRepository, preferencesManager)
        vm.setSnapshotManagerVisible(true)
        vm.updateManagedSnapshot("2026-11-01", input)

        val state = withTimeout(5_000) { vm.uiState.first { it.managerError != null } }
        assertTrue(
            "写入被拒绝时必须明确提示而不是静默成功：${state.managerError}",
            state.managerError!!.contains("写入被拒绝")
        )
        assertNull(state.managerNotice)
        assertFalse(state.isManagerOperating)
    }

    @Test
    fun `HIS02 快照管理操作在途时拒绝重入并给成功回执`() = runBlocking {
        stubPreferences()
        every { assetRepository.getAllAssets() } returns flowOf(listOf(asset))
        stubEmptySnapshotFlows()
        val gate = CompletableDeferred<Unit>()
        coEvery { snapshotRepository.deleteSnapshotsByDate("2026-11-01") } coAnswers { gate.await() }

        val vm = HistoryViewModel(assetRepository, snapshotRepository, preferencesManager)
        vm.setSnapshotManagerVisible(true)
        vm.deleteManagedSnapshot("2026-11-01")
        assertTrue("第一个动作在途时应处于操作态", vm.uiState.value.isManagerOperating)
        vm.deleteManagedSnapshot("2026-11-01")
        coVerify(exactly = 1) { snapshotRepository.deleteSnapshotsByDate("2026-11-01") }

        gate.complete(Unit)
        val state = withTimeout(5_000) {
            vm.uiState.first { !it.isManagerOperating && it.managerNotice != null }
        }
        assertEquals("已删除 2026-11-01 的快照", state.managerNotice)
        assertNull(state.managerError)
    }

    @Test
    fun `HIS03 全部分页读完前不标记完成 完成后才给完整窗口`() = runBlocking {
        stubPreferences()
        every { assetRepository.getAllAssets() } returns flowOf(listOf(asset))
        every { snapshotRepository.getSnapshotsInDateRange(any(), any()) } returns flowOf(emptyList())
        every { snapshotRepository.getInvalidDateSnapshots() } returns flowOf(emptyList())
        every { snapshotRepository.getSnapshotBeforeDate(any()) } returns flowOf(null)
        every { snapshotRepository.getSnapshotCountFlow() } returns flowOf(501)
        every { snapshotRepository.getSnapshotMaxTimestampFlow() } returns flowOf(501L)
        val firstPage = List(500) { index ->
            AssetSnapshot(
                date = java.time.LocalDate.of(2025, 1, 1).plusDays(index.toLong()).toString(),
                timestamp = index.toLong(),
                totalAssets = 100.0 + index,
                totalLiabilities = 0.0,
                netAssets = 100.0 + index
            )
        }
        val lastSnapshot = AssetSnapshot(
            date = "2026-05-16",
            timestamp = 999L,
            totalAssets = 900.0,
            totalLiabilities = 0.0,
            netAssets = 900.0
        )
        val gate = CompletableDeferred<Unit>()
        coEvery { snapshotRepository.getSnapshotsPage(500, 0) } returns firstPage
        coEvery { snapshotRepository.getSnapshotsPage(500, 500) } coAnswers {
            gate.await()
            listOf(lastSnapshot)
        }

        val vm = HistoryViewModel(assetRepository, snapshotRepository, preferencesManager)
        vm.selectPeriod("ALL")

        val intermediate = withTimeout(5_000) {
            vm.uiState.first { it.selectedPeriod == "ALL" && !it.isSnapshotsPagedComplete }
        }
        assertFalse("分页中间态不能标记为已完成", intermediate.isSnapshotsPagedComplete)
        assertFalse(intermediate.isLoading)

        gate.complete(Unit)
        val done = withTimeout(10_000) {
            vm.uiState.first { it.selectedPeriod == "ALL" && it.isSnapshotsPagedComplete }
        }
        assertEquals(501, done.filteredSnapshots.size)
        assertTrue(done.isSnapshotsPagedComplete)
        assertFalse(done.isLoading)
    }

    @Test
    fun `HIS03 快照数正好是页大小整数倍时也能标记完成`() = runBlocking {
        stubPreferences()
        every { assetRepository.getAllAssets() } returns flowOf(listOf(asset))
        every { snapshotRepository.getSnapshotsInDateRange(any(), any()) } returns flowOf(emptyList())
        every { snapshotRepository.getInvalidDateSnapshots() } returns flowOf(emptyList())
        every { snapshotRepository.getSnapshotBeforeDate(any()) } returns flowOf(null)
        every { snapshotRepository.getSnapshotCountFlow() } returns flowOf(500)
        every { snapshotRepository.getSnapshotMaxTimestampFlow() } returns flowOf(500L)
        val firstPage = List(500) { index ->
            AssetSnapshot(
                date = java.time.LocalDate.of(2025, 1, 1).plusDays(index.toLong()).toString(),
                timestamp = index.toLong(),
                totalAssets = 100.0 + index,
                totalLiabilities = 0.0,
                netAssets = 100.0 + index
            )
        }
        coEvery { snapshotRepository.getSnapshotsPage(500, 0) } returns firstPage
        coEvery { snapshotRepository.getSnapshotsPage(500, 500) } returns emptyList()

        val vm = HistoryViewModel(assetRepository, snapshotRepository, preferencesManager)
        vm.selectPeriod("ALL")

        val done = withTimeout(10_000) {
            vm.uiState.first { it.selectedPeriod == "ALL" && it.isSnapshotsPagedComplete }
        }
        assertEquals(500, done.filteredSnapshots.size)
        assertTrue("整页快照读完后下一空页必须补发完成帧", done.isSnapshotsPagedComplete)
    }

    @Test
    fun `HIS05 读取失败时重置今日快照标记`() = runBlocking {
        stubPreferences()
        val today = MarketClock.today().toString()
        val todaySnapshot = AssetSnapshot(
            date = today,
            timestamp = 1L,
            totalAssets = 100.0,
            totalLiabilities = 0.0,
            netAssets = 100.0
        )
        var fail = false
        every { assetRepository.getAllAssets() } returns flowOf(listOf(asset))
        every { snapshotRepository.getSnapshotsInDateRange(any(), any()) } answers {
            if (fail) flow { throw RuntimeException("disk damaged") } else flowOf(listOf(todaySnapshot))
        }
        every { snapshotRepository.getInvalidDateSnapshots() } returns flowOf(emptyList())
        every { snapshotRepository.getSnapshotBeforeDate(any()) } returns flowOf(null)
        every { snapshotRepository.getSnapshotCountFlow() } returns flowOf(1)

        val vm = HistoryViewModel(assetRepository, snapshotRepository, preferencesManager)
        val ok = withTimeout(5_000) {
            vm.uiState.first { it.snapshotsFrameReady && it.isSnapshotsPagedComplete }
        }
        assertTrue("首次读取成功时应识别今天快照已保存", ok.hasTodaySnapshot)

        fail = true
        vm.refresh()
        val failed = withTimeout(5_000) { vm.uiState.first { it.loadError != null } }
        assertFalse("读取失败后不能保留上一次的今日已保存结论", failed.hasTodaySnapshot)
    }

    // ---------- 自定义区间（2026-12-31） ----------

    private fun snap(date: LocalDate, net: Double) = AssetSnapshot(
        date = date.toString(),
        timestamp = date.toTimestampForHistoryTest(),
        totalAssets = net,
        totalLiabilities = 0.0,
        netAssets = net
    )

    private fun LocalDate.toTimestampForHistoryTest(): Long =
        atStartOfDay(com.example.stockdiary.common.MarketClock.zone).toInstant().toEpochMilli()

    /** 按请求区间返回快照的子集（模拟 Room 的 date 范围查询） */
    private fun stubRangeQueries(all: List<AssetSnapshot>) {
        every { snapshotRepository.getSnapshotsInDateRange(any(), any()) } answers {
            val start = LocalDate.parse(firstArg<String>())
            val end = LocalDate.parse(secondArg<String>())
            flowOf(
                all.filter { snap ->
                    snap.date.toLocalDateForHistoryTest()?.let { it in start..end } == true
                }
            )
        }
    }

    private fun String.toLocalDateForHistoryTest(): LocalDate? =
        runCatching { LocalDate.parse(this) }.getOrNull()

    @Test
    fun `自定义区间_首次选中默认本月并按区间查询与展示`() = runBlocking {
        stubPreferences()
        val today = MarketClock.today()
        val monthStart = today.withDayOfMonth(1)
        val all = listOf(
            snap(monthStart.minusDays(1), 100.0),
            snap(monthStart, 110.0),
            snap(today, 140.0)
        ).distinctBy { it.date }
        every { assetRepository.getAllAssets() } returns flowOf(listOf(asset))
        stubRangeQueries(all)
        every { snapshotRepository.getInvalidDateSnapshots() } returns flowOf(emptyList())
        every { snapshotRepository.getSnapshotBeforeDate(any()) } returns flowOf(null)
        every { snapshotRepository.getSnapshotCountFlow() } returns flowOf(all.size)

        val vm = HistoryViewModel(assetRepository, snapshotRepository, preferencesManager)
        vm.selectPeriod("CUSTOM")

        val state = withTimeout(5_000) {
            vm.uiState.first {
                it.selectedPeriod == "CUSTOM" &&
                    it.customStartDate == monthStart &&
                    it.customEndDate == today &&
                    it.snapshotsFrameReady
            }
        }
        assertEquals("自定义默认本月 1 号到今天", monthStart, state.customStartDate)
        assertEquals(today, state.customEndDate)
        val expectedDates = all.filter { LocalDate.parse(it.date) in monthStart..today }
            .map { it.date }
        assertEquals("只展示区间内的快照（含两端）", expectedDates, state.filteredSnapshots.map { it.date })
        if (expectedDates.size >= 2) {
            assertTrue("区间内至少 2 份快照应有统计", state.statistics != null)
        }
        verify { snapshotRepository.getSnapshotsInDateRange(monthStart.toString(), today.toString()) }
    }

    @Test
    fun `自定义区间_应用新起止后按新范围重算且今日标记不受区间不含今天影响`() = runBlocking {
        stubPreferences()
        val today = MarketClock.today()
        val start = today.minusDays(10)
        val end = today.minusDays(1)
        val all = listOf(
            snap(start.minusDays(1), 100.0),
            snap(start, 110.0),
            snap(end, 130.0),
            snap(today, 150.0)
        )
        every { assetRepository.getAllAssets() } returns flowOf(listOf(asset))
        stubRangeQueries(all)
        every { snapshotRepository.getInvalidDateSnapshots() } returns flowOf(emptyList())
        every { snapshotRepository.getSnapshotBeforeDate(any()) } returns flowOf(null)
        every { snapshotRepository.getSnapshotCountFlow() } returns flowOf(all.size)
        coEvery { snapshotRepository.getSnapshotByDate(today.toString()) } returns snap(today, 150.0)

        val vm = HistoryViewModel(assetRepository, snapshotRepository, preferencesManager)
        vm.applyCustomRange(start, end)

        val state = withTimeout(5_000) {
            vm.uiState.first {
                it.selectedPeriod == "CUSTOM" &&
                    it.customStartDate == start &&
                    it.customEndDate == end &&
                    it.snapshotsFrameReady
            }
        }
        assertEquals(listOf(start.toString(), end.toString()), state.filteredSnapshots.map { it.date })
        assertTrue("自定义区间不含今天时，顶栏今日已保存仍应准确", state.hasTodaySnapshot)
        verify { snapshotRepository.getSnapshotsInDateRange(start.toString(), end.toString()) }
        coVerify { snapshotRepository.getSnapshotByDate(today.toString()) }
    }

    @Test
    fun `自定义区间校验_起止倒置或未来日期不生效并提示`() = runBlocking {
        stubPreferences()
        val today = MarketClock.today()
        every { assetRepository.getAllAssets() } returns flowOf(listOf(asset))
        stubRangeQueries(emptyList())
        every { snapshotRepository.getInvalidDateSnapshots() } returns flowOf(emptyList())
        every { snapshotRepository.getSnapshotBeforeDate(any()) } returns flowOf(null)
        every { snapshotRepository.getSnapshotCountFlow() } returns flowOf(0)

        val vm = HistoryViewModel(assetRepository, snapshotRepository, preferencesManager)
        vm.applyCustomRange(today.minusDays(1), today.minusDays(3))
        assertEquals("开始日期不能晚于结束日期", vm.uiState.value.errorMessage)
        assertNull("校验失败不得应用区间", vm.uiState.value.customStartDate)

        vm.clearError()
        vm.applyCustomRange(today.minusDays(2), today.plusDays(1))
        assertEquals("结束日期不能晚于今天", vm.uiState.value.errorMessage)
        assertNull("未来日期不得应用", vm.uiState.value.customEndDate)

        vm.clearError()
        vm.applyCustomRange(today.minusDays(2), today)
        val ok = withTimeout(5_000) {
            vm.uiState.first {
                it.selectedPeriod == "CUSTOM" && it.customEndDate == today && it.snapshotsFrameReady
            }
        }
        assertNull(ok.errorMessage)
        assertEquals(today.minusDays(2), ok.customStartDate)
    }

    // ---------- 2027-01-01 复查 P3 修复回归（HST-02/03/04/05） ----------

    @Test
    fun `HST02 管理弹窗关闭后在途操作完成不写旧回执_重新打开也干净`() = runBlocking {
        stubPreferences()
        every { assetRepository.getAllAssets() } returns flowOf(listOf(asset))
        every { snapshotRepository.getAllSnapshots() } returns flowOf(emptyList())
        stubEmptySnapshotFlows()
        val gate = CompletableDeferred<Unit>()
        coEvery { snapshotRepository.deleteSnapshotsByDate("2026-11-01") } coAnswers { gate.await() }

        val vm = HistoryViewModel(assetRepository, snapshotRepository, preferencesManager)
        vm.setSnapshotManagerVisible(true)
        vm.deleteManagedSnapshot("2026-11-01")
        assertTrue("操作应先进入在途态", vm.uiState.value.isManagerOperating)

        // 模拟弹窗被系统取消/关闭（UI 已禁关，这里兜底）：完成时不应把回执写给已关闭的弹窗
        vm.setSnapshotManagerVisible(false)
        gate.complete(Unit)
        val closed = withTimeout(5_000) { vm.uiState.first { !it.isManagerOperating } }
        assertNull("弹窗已关，成功回执不得写回：${closed.managerNotice}", closed.managerNotice)
        assertNull(closed.managerError)

        vm.setSnapshotManagerVisible(true)
        val reopened = vm.uiState.value
        assertNull("重新打开时不应带出上一次的旧回执", reopened.managerNotice)
        assertNull(reopened.managerError)
    }

    @Test
    fun `HST03 SQL初筛结果与脏日期列表都按timestamp复验_日历非法日期不漏不误收`() = runBlocking {
        stubPreferences()
        val today = MarketClock.today()
        every { assetRepository.getAllAssets() } returns flowOf(listOf(asset))
        val valid = snap(today.minusDays(1), 120.0)
        // SQL 按 date 字符串范围把「2026-13-01」初筛进来，但 timestamp 在 1 月窗口外 → 必须剔除
        val excludedByTimestamp = AssetSnapshot(
            date = "2026-13-01",
            timestamp = today.minusDays(90).toTimestampForHistoryTest(),
            totalAssets = 200.0, totalLiabilities = 0.0, netAssets = 200.0
        )
        // 日历非法日期（GLOB 通过但 toLocalDate 解析失败，如月份 00），timestamp 在窗口内
        // → 脏列表兜底按创建时刻纳入
        val includedByTimestamp = AssetSnapshot(
            date = "2026-00-15",
            timestamp = today.toTimestampForHistoryTest(),
            totalAssets = 80.0, totalLiabilities = 0.0, netAssets = 80.0
        )
        every { snapshotRepository.getSnapshotsInDateRange(any(), any()) } returns
            flowOf(listOf(excludedByTimestamp, valid))
        every { snapshotRepository.getInvalidDateSnapshots() } returns
            flowOf(listOf(excludedByTimestamp, includedByTimestamp))
        every { snapshotRepository.getSnapshotBeforeDate(any()) } returns flowOf(null)
        every { snapshotRepository.getSnapshotCountFlow() } returns flowOf(3)

        val vm = HistoryViewModel(assetRepository, snapshotRepository, preferencesManager)
        val state = withTimeout(5_000) {
            vm.uiState.first { it.snapshotsFrameReady && !it.isLoading }
        }

        val dates = state.filteredSnapshots.map { it.date }
        assertFalse(
            "SQL 初筛误收但 timestamp 在窗口外的日历非法行必须剔除：$dates",
            excludedByTimestamp.date in dates
        )
        assertTrue(
            "timestamp 在窗口内的日历非法行应由脏列表兜底纳入：$dates",
            includedByTimestamp.date in dates
        )
        assertTrue("正常行应保留：$dates", valid.date in dates)
        assertEquals("同一行同时出现在两条查询里也只能出现一次", dates.size, dates.distinct().size)
    }

    @Test
    fun `HST04 保存快照在途时重复触发被忽略_只创建一次`() = runBlocking {
        stubPreferences()
        every { assetRepository.getAllAssets() } returns flowOf(listOf(asset))
        stubEmptySnapshotFlows()
        val gate = CompletableDeferred<Unit>()
        val created = snap(MarketClock.today(), 150.0)
        coEvery { assetRepository.createSnapshot(any()) } coAnswers {
            gate.await()
            created
        }

        val vm = HistoryViewModel(assetRepository, snapshotRepository, preferencesManager)
        vm.saveSnapshot()
        assertTrue("第一次保存应进入保存态", vm.uiState.value.isSaving)
        vm.saveSnapshot()
        gate.complete(Unit)
        val done = withTimeout(5_000) { vm.uiState.first { !it.isSaving && it.saveResult != null } }
        assertTrue("保存应成功：${done.saveResult}", done.saveResult!!.isSuccess)
        coVerify(exactly = 1) { assetRepository.createSnapshot(any()) }
    }

    @Test
    fun `HST05 快照管理列表保留前导零资产快照_展示口径仍剔除`() = runBlocking {
        stubPreferences()
        every { assetRepository.getAllAssets() } returns flowOf(listOf(asset))
        stubEmptySnapshotFlows()
        val zero = AssetSnapshot(
            date = "2026-10-01",
            timestamp = LocalDate.of(2026, 10, 1).toTimestampForHistoryTest(),
            totalAssets = 0.0, totalLiabilities = 0.0, netAssets = 0.0
        )
        val a = snap(LocalDate.of(2026, 10, 2), 100.0)
        val b = snap(LocalDate.of(2026, 10, 3), 110.0)
        every { snapshotRepository.getAllSnapshots() } returns flowOf(listOf(b, zero, a))

        val vm = HistoryViewModel(assetRepository, snapshotRepository, preferencesManager)
        vm.setSnapshotManagerVisible(true)
        val list = withTimeout(5_000) { vm.managerSnapshots.first { it.isNotEmpty() } }

        assertEquals(
            "前导零资产快照也应在快照管理可见（升序，供用户删除）：${list.map { it.date }}",
            listOf("2026-10-01", "2026-10-02", "2026-10-03"),
            list.map { it.date }
        )
    }
}
