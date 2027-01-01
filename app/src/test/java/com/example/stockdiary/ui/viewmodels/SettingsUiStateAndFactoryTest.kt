package com.example.stockdiary.ui.viewmodels

import android.content.Context
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.CreationExtras
import com.example.stockdiary.common.PriceCacheMaintenance
import com.example.stockdiary.data.backup.BackupManager
import com.example.stockdiary.data.dividend.FuyaoCredentialsManager
import com.example.stockdiary.data.export.DataExporter
import com.example.stockdiary.data.prefs.DashboardPreferences
import com.example.stockdiary.data.prefs.DashboardPreferencesManager
import com.example.stockdiary.data.price.SkillCredentialsManager
import com.example.stockdiary.data.repository.AssetRepository
import com.example.stockdiary.data.repository.DividendRepository
import com.example.stockdiary.data.repository.PriceSyncPreferencesManager
import com.example.stockdiary.data.repository.SnapshotRepository
import com.example.stockdiary.data.repository.TransactionRepository
import com.example.stockdiary.di.AppContainer
import io.mockk.every
import io.mockk.mockk
import io.mockk.unmockkAll
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test

/**
 * SettingsUiState 状态初始化/组合属性 与 SettingsViewModelFactory 构建用例。
 * 纯 JVM mock 构造，不触碰数据库/网络/真机。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SettingsUiStateAndFactoryTest {

    companion object {
        private val mainDispatcher = UnconfinedTestDispatcher()

        @BeforeClass
        @JvmStatic
        fun setUpMain() {
            Dispatchers.setMain(mainDispatcher)
        }

        @AfterClass
        @JvmStatic
        fun tearDownMain() {
            Dispatchers.resetMain()
        }
    }

    @After
    fun tearDown() {
        unmockkAll()
    }

    @Test
    fun `SettingsUiState 默认值全部为未加载初始态`() {
        val state = SettingsUiState()

        assertEquals(0, state.assetCount)
        assertEquals(0, state.snapshotCount)
        assertEquals(0, state.transactionCount)
        assertEquals(0, state.totalTransactionCount)
        assertEquals(0, state.totalDividendCount)
        assertFalse(state.isExporting)
        assertFalse(state.isDeleting)
        assertFalse(state.isCheckingHealth)
        assertFalse(state.isBackingUp)
        assertEquals(null, state.dataSourceHealth)
        assertEquals(null, state.dataSourceHealthSummary)
        assertFalse(state.fuyaoKeyConfigured)
        assertEquals("", state.fuyaoKeyMasked)
        assertFalse(state.skillKeyUsingOverride)
        assertEquals("", state.skillKeyMasked)
        assertFalse(state.skillKeyBuiltInConfigured)
        assertEquals(0.0, state.usdRate, 0.0)
        assertEquals(0L, state.usdRateUpdatedAt)
        assertFalse(state.isRefreshingRate)
        assertEquals(null, state.exportResult)
        assertEquals(null, state.backupResult)
        assertEquals(null, state.pendingRestore)
        assertEquals(null, state.deleteResult)
        assertEquals(null, state.deletePartialNotice)
        assertEquals(null, state.errorMessage)
        assertFalse(state.autoPriceSyncEnabled)
        assertEquals(0L, state.lastPriceSyncTime)
        assertFalse(state.stockIntradaySyncEnabled)
        assertFalse(state.cryptoAutoSyncEnabled)
        assertFalse(state.isBusy)
    }

    @Test
    fun `SettingsUiState isBusy 覆盖导出备份删除三类写操作`() {
        assertTrue(SettingsUiState(isExporting = true).isBusy)
        assertTrue(SettingsUiState(isBackingUp = true).isBusy)
        assertTrue(SettingsUiState(isDeleting = true).isBusy)
        assertFalse(SettingsUiState(isCheckingHealth = true, isRefreshingRate = true).isBusy)
    }

    @Test
    fun `SettingsViewModelFactory 能从容器构建 SettingsViewModel 并读取初始快照`() {
        val context = mockk<Context>()
        val assetRepository = mockk<AssetRepository>()
        val snapshotRepository = mockk<SnapshotRepository>()
        val dividendRepository = mockk<DividendRepository>()
        val transactionRepository = mockk<TransactionRepository>()
        val dataExporter = mockk<DataExporter>()
        val dashboardPreferencesManager = mockk<DashboardPreferencesManager>()
        val priceSyncPreferencesManager = mockk<PriceSyncPreferencesManager>()
        val priceCacheMaintenance = mockk<PriceCacheMaintenance>()
        val backupManager = mockk<BackupManager>()
        val fuyaoCredentialsManager = mockk<FuyaoCredentialsManager>()
        val skillCredentialsManager = mockk<SkillCredentialsManager>()

        every { assetRepository.getAllAssets() } returns flowOf(emptyList())
        every { assetRepository.getAssetSymbolsFlow() } returns flowOf(emptyList())
        every { snapshotRepository.getAllSnapshots() } returns flowOf(emptyList())
        every { dividendRepository.getCountsBySymbolFlow() } returns flowOf(emptyList())
        every { transactionRepository.getCountsBySymbolFlow() } returns flowOf(emptyList())
        every { dashboardPreferencesManager.preferences } returns MutableStateFlow(DashboardPreferences())
        every { priceSyncPreferencesManager.isAutoSyncEnabled() } returns true
        every { priceSyncPreferencesManager.getLastSyncTimeMillis() } returns 1_700_000_000_000L
        every { priceSyncPreferencesManager.isStockIntradaySyncEnabled() } returns true
        every { priceSyncPreferencesManager.isCryptoAutoSyncEnabled() } returns true
        every { fuyaoCredentialsManager.loadApiKey() } returns null
        every { skillCredentialsManager.loadApiKey() } returns null
        every { skillCredentialsManager.hasBuiltInApiKey() } returns false

        val container = mockk<AppContainer>()
        every { container.applicationContext } returns context
        every { container.assetRepository } returns assetRepository
        every { container.snapshotRepository } returns snapshotRepository
        every { container.dividendRepository } returns dividendRepository
        every { container.transactionRepository } returns transactionRepository
        every { container.dataExporter } returns dataExporter
        every { container.dashboardPreferencesManager } returns dashboardPreferencesManager
        every { container.priceSyncPreferencesManager } returns priceSyncPreferencesManager
        every { container.priceCacheMaintenance } returns priceCacheMaintenance
        every { container.backupManager } returns backupManager
        every { container.fuyaoCredentialsManager } returns fuyaoCredentialsManager
        every { container.skillCredentialsManager } returns skillCredentialsManager

        val factory = createSettingsViewModelFactory(container)
        val vm = factory.create(SettingsViewModel::class.java, CreationExtras.Empty)

        assertNotNull(vm)
        val state = vm.uiState.value
        assertTrue(state.autoPriceSyncEnabled)
        assertEquals(1_700_000_000_000L, state.lastPriceSyncTime)
        assertTrue(state.stockIntradaySyncEnabled)
        assertTrue(state.cryptoAutoSyncEnabled)
        assertFalse(state.fuyaoKeyConfigured)
        assertFalse(state.skillKeyUsingOverride)
        assertFalse(state.skillKeyBuiltInConfigured)
        assertFalse(state.isBusy)
    }
}
