package com.example.stockdiary.ui.viewmodels

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.lifecycle.viewModelScope
import com.example.stockdiary.data.sync.PriceSyncCoordinator
import com.example.stockdiary.data.sync.PriceSyncRequest
import com.example.stockdiary.data.sync.SyncScenario
import com.example.stockdiary.data.dividend.DividendRecord
import com.example.stockdiary.data.repository.ambiguousProbeHintFor
import com.example.stockdiary.data.repository.staleDividendHint
import com.example.stockdiary.data.repository.AssetRepository
import com.example.stockdiary.data.repository.DividendRepository
import com.example.stockdiary.database.Asset
import com.example.stockdiary.database.AssetType
import com.example.stockdiary.di.AppContainer
import android.content.Context
import com.example.stockdiary.utils.AppLogger
import com.example.stockdiary.utils.StockCodeManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.CancellationException

class AssetDetailViewModel(
    private val assetRepository: AssetRepository,
    private val dividendRepository: DividendRepository,
    private val appContext: Context,
    private val assetId: Long
) : ViewModel() {

    /**
     * 资产详情页状态机：一次「进场加载 / 下拉刷新 / 编辑 / 加减仓」先后推进哪些字段，全在这里。
     *
     * 合并前是各自为政的 MutableStateFlow（资产、分红记录、首屏 loading、
     * 分红 loading、错误、刷新态），写入点散落在 loadAssetData / loadDividendData /
     * refreshData / 异常处理里；UI 同层 collect，任一个发射都整体重组。
     * 合并不损失重组粒度，只是少几次订阅，且「加载到底改了什么」一处可答。
     *
     * 字段全部由一次性加载/刷新动作驱动（本 VM 没有 Room 派生流：
     * 资产走 getAssetById、分红走 dividendRepository.getDividendsBySymbol，
     * 都是一次性 suspend 查询），因此用纯 MutableStateFlow 承载，不强行 combine。
     *
     * 注意 [isLoading] 初值为 true：进场即首屏加载中；其余字段的初始值与
     * 合并前各流初值逐一对应（asset=null、列表为空、两个 loading=false、
     * errorMessage=null、isRefreshing=false）。
     *
     * 说明：交易流水（transactions）此前在此页加载却从未被任何 UI 消费，属于死代码，
     * 已整体移除（#18）。删除后本页只关心资产本身 + 分红，不再触碰 transactions 表。
     */
    data class AssetDetailUiState(
        val asset: Asset? = null,
        val dividends: List<DividendRecord> = emptyList(),
        /**
         * 分红陈旧提示：最近一次抓取未取到、当前沿用 N 天前的旧记录时非空。
         * 空结果保留旧值是刻意的数据策略（不清库），但用户必须能看见，
         * 否则年化收入会长期沿用旧值而毫无提示。
         */
        val dividendStaleHint: String? = null,
        /**
         * 歧义符号探测已落定的结论（双命中 / 双查无），纯读持久化守卫，不联网。
         *
         * 这两类结论刻意不改库，从前只有 WARN 日志：用户只看到「价格一直不更新」，
         * 却不知道是因为「代码在股票源与基金源都查不到 / 都能查到」。
         */
        val ambiguousSymbolHint: String? = null,
        val isLoading: Boolean = true,
        val isDividendLoading: Boolean = false,
        /** 整页加载失败（资产读不出来才用）；价格同步失败走 [refreshError] */
        val errorMessage: String? = null,
        /** 最近一次刷新的失败提示（Snackbar 展示、消费后清空），不影响已加载的资产内容 */
        val refreshError: String? = null,
        val isRefreshing: Boolean = false,
    )

    private val _uiState = MutableStateFlow(AssetDetailUiState())
    val uiState: StateFlow<AssetDetailUiState> = _uiState.asStateFlow()

    // P3-13（2026-12-31）：原先这里 init 调一次 loadAssetData()，同时 AssetDetailScreen 的
    // LaunchedEffect(viewModel) 又调一次（「每次进入都重读本地库」——VM 挂在 Activity 级
    // ViewModelStore 上，返回后实例不销毁），首次进入并发两遍读库 + 两遍分红加载。
    // 加载入口唯一收口到页面的 LaunchedEffect：首屏进组合即加载（isLoading 初值 true），
    // 从详情页返回再进也会重读，语义不变。
    //
    // 说明：不要为了省调用方而重新在 init 里加加载——那会让首次进入双调复发。

    /** 分红加载代际号：只让最新一轮写回 dividends / isDividendLoading（P3-13） */
    private var dividendLoadGeneration = 0L

    fun loadAssetData(forceRefreshDividend: Boolean = false) {
        viewModelScope.launch {
            // P2-08（2026-12-31）：错误页点「重试」时 asset 还是 null，必须先切回 loading 并清掉
            // 旧错误文案——否则等待期间无任何加载提示，再失败写入同一句「加载失败，请稍后重试」
            // 时 StateFlow 内容相等不发射，界面完全没变化，用户以为按钮坏了。
            // 正常进页/已有内容的后台重读不置 loading，避免把已显示的资产内容整页闪成转圈。
            if (_uiState.value.asset == null) {
                _uiState.update { it.copy(isLoading = true, errorMessage = null) }
            }
            try {
                loadAssetDataSuspending(forceRefreshDividend)
            } finally {
                _uiState.update { it.copy(isLoading = false, isRefreshing = false) }
            }
        }
    }

    /**
     * 真正加载资产与分红（R-02：供 [loadAssetData] 与 [refreshData] 共用）。
     *
     * 失败只写页面级 [AssetDetailUiState.errorMessage]（整页错误页）；刷新失败请用
     * [AssetDetailUiState.refreshError]。返回是否加载成功，便于 [refreshData] 等它
     * 完成后再写刷新错误，避免被本方法的 `errorMessage = null` 清掉。
     */
    private suspend fun loadAssetDataSuspending(forceRefreshDividend: Boolean): Boolean {
        return try {
            val foundAsset = assetRepository.getAssetById(assetId)
            _uiState.update {
                it.copy(
                    asset = foundAsset,
                    errorMessage = null,
                    refreshError = null,
                    ambiguousSymbolHint = foundAsset?.let { asset -> ambiguousSymbolHintOf(asset) }
                )
            }
            if (foundAsset != null) {
                loadDividendData(forceRefresh = forceRefreshDividend)
            }
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            _uiState.update { it.copy(errorMessage = "加载失败，请稍后重试") }
            AppLogger.e("加载资产详情失败: ${e.message}", e, "AssetDetailVM")
            false
        }
    }

    /**
     * 读该资产的歧义符号提示。
     *
     * 失败一律返回 null：这是**附加信息**，读不到偏好不该把整页打成「加载失败，请稍后重试」
     * （外层 catch 会那样做）。数据来源是已持久化的 `decided:` 键，不触发任何探测。
     */
    private fun ambiguousSymbolHintOf(asset: Asset): String? = try {
        ambiguousProbeHintFor(appContext, asset.id)
    } catch (e: Exception) {
        AppLogger.w("读取歧义符号提示失败: ${e.message}", "AssetDetailVM")
        null
    }

    private suspend fun loadDividendData(forceRefresh: Boolean = false) {
        val currentAsset = _uiState.value.asset
        if (currentAsset == null || (currentAsset.type != AssetType.STOCK && currentAsset.type != AssetType.FUND)) return

        // P3-13：代际守卫。loadDividendData 会被 loadAssetData（进场/重试）与 refreshData 并发调用，
        // 旧轮 finally 无条件清 isDividendLoading 会让新轮的转圈提前消失；旧轮结果晚到还会覆盖
        // 新轮刚写入的分红记录。只有最新一轮能写 dividends / 收 isDividendLoading。
        val generation = ++dividendLoadGeneration
        _uiState.update { it.copy(isDividendLoading = true) }
        try {
            val rawSymbol = currentAsset.symbol ?: ""
            val symbol = StockCodeManager.normalizeSymbol(rawSymbol)

            if (symbol.isNotBlank()) {
                val result = dividendRepository.getDividendsBySymbol(symbol, forceRefresh = forceRefresh)
                // 取数之后再看新鲜度：本轮若正好「空结果保留旧值」，这里就能立刻提示；
                // 正常取到新数据时 staleDividendHint 会返回 null，提示自动消失。
                val staleHint = staleDividendHint(
                    freshness = dividendRepository.dividendFreshness(symbol),
                    now = System.currentTimeMillis()
                )
                if (generation == dividendLoadGeneration) {
                    _uiState.update { it.copy(dividends = result, dividendStaleHint = staleHint) }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.e("加载分红数据异常: ${e.message}", tag = "AssetDetailVM")
        } finally {
            if (generation == dividendLoadGeneration) {
                _uiState.update { it.copy(isDividendLoading = false) }
            }
        }
    }

    fun refreshData() {
        viewModelScope.launch {
            _uiState.update { it.copy(isRefreshing = true, refreshError = null) }
            // 同步失败的提示必须等加载真正跑完再写（R-02：原先是异步 launch，下面的
            // errorMessage = null 会把刚写的错误清掉；现在改 await 并用独立的 refreshError）
            var syncErrorMessage: String? = null
            try {
                val currentAsset = _uiState.value.asset
                // 加密货币详情页同样走单独刷新（同步引擎 CRYPTO 分支见
                // AssetSyncManager.syncSingleAsset:536，币安取价 + 主机熔断 + LD 1:1 计价）。
                // 银行存款无实时行情，不同步
                if (currentAsset != null && (currentAsset.type == AssetType.STOCK || currentAsset.type == AssetType.FUND || currentAsset.type == AssetType.CRYPTO)) {
                    try {
                        // 统一入口：ASSET_DETAIL_REFRESH → 场景推导出 forceRefresh=true（手动刷新必须强制）。
                        PriceSyncCoordinator.sync(
                            context = appContext,
                            repository = assetRepository,
                            request = PriceSyncRequest(
                                scenario = SyncScenario.ASSET_DETAIL_REFRESH,
                                assets = listOf(currentAsset),
                                // 手动刷新必须强制：门面在非强制时直接返回 60 秒内的缓存，
                                // 于是 60 秒内连点刷新 = 转圈结束、价格没变，用户以为「刷新了但没变化」。
                                onProgress = { }
                            )
                        )
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        AppLogger.w("资产详情页同步失败: ${e.message}", "AssetDetailViewModel")
                        // 先存局部，等 loadAssetDataSuspending 真正跑完后再写独立的 refreshError：
                        // 不占用页面级 errorMessage（整页错误页），也不会被加载完成时的置空清掉。
                        syncErrorMessage = "价格同步失败: ${e.localizedMessage ?: e.message}"
                    }
                }
                loadAssetDataSuspending(forceRefreshDividend = true)
                syncErrorMessage?.let { msg ->
                    _uiState.update { it.copy(refreshError = msg) }
                }
            } finally {
                _uiState.update { it.copy(isRefreshing = false) }
            }
        }
    }

    /** 页面消费完刷新失败提示（Snackbar）后调用 */
    fun clearRefreshError() {
        _uiState.update { it.copy(refreshError = null) }
    }

    suspend fun deleteAsset() {
        _uiState.value.asset?.let { assetRepository.deleteAsset(it) }
    }

    suspend fun updateAsset(updatedAsset: Asset) {
        assetRepository.updateAsset(updatedAsset)
        _uiState.update { it.copy(asset = updatedAsset) }
    }

    suspend fun adjustPosition(updatedAsset: Asset) {
        val currentAsset = _uiState.value.asset ?: return
        val delta = updatedAsset.balance - currentAsset.balance
        if (delta > 0) {
            // UI 传进来的 purchasePrice 已经是"加仓后摊薄的新成本"，
            // 而 addOrUpdateStockAsset 会自己再按余额做一次加权平均 ——
            // 直接把它当成交单价传下去就是双重加权，成本会被算错（越加越偏低）。
            // 这里反解出本次这笔的成交单价：新增总金额 / 增量数量。
            val blendedCost = updatedAsset.purchasePrice
            val incrementalPrice = if (blendedCost.isFinite()) {
                val derived = (blendedCost * updatedAsset.balance -
                    currentAsset.balance * currentAsset.purchasePrice) / delta
                if (derived.isFinite() && derived > 0) derived else blendedCost
            } else {
                updatedAsset.currentPrice ?: currentAsset.purchasePrice
            }
            assetRepository.addOrUpdateStockAsset(
                symbol = currentAsset.symbol ?: "",
                name = currentAsset.name,
                balance = delta,
                price = incrementalPrice,
                account = currentAsset.account,
                assetType = currentAsset.type
            )
        } else if (delta < 0) {
            assetRepository.sellStockAsset(currentAsset, kotlin.math.abs(delta))
        } else {
            // 数量没变（用户只改了成本价）。此前落进「减仓」分支，
            // 会用 0 数量写一条卖出流水，而用户真正改动的成本价反而不保存。
            assetRepository.updateAsset(updatedAsset)
        }
        _uiState.update { it.copy(asset = assetRepository.getAssetById(currentAsset.id)) }
    }

    companion object {
        /**
         * 工厂统一用 lifecycle 的 viewModelFactory DSL：initializer 按请求的 modelClass 自动匹配，
         * 免去手写 create(modelClass) 逐个 cast 的样板（原 9 个 VM 各一份，漏改一个就是运行期 ClassCastException）。
         */
        fun factory(container: AppContainer, assetId: Long): ViewModelProvider.Factory = viewModelFactory {
            initializer {
                AssetDetailViewModel(
                    assetRepository = container.assetRepository,
                    dividendRepository = container.dividendRepository,
                    appContext = container.applicationContext,
                    assetId = assetId
                )
            }
        }
    }
}
