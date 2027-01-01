package com.example.stockdiary.ui.viewmodels

import com.example.stockdiary.common.Result
import com.example.stockdiary.data.price.DataSourceHealth

/**
 * 设置页状态机（原 [SettingsViewModel] 的嵌套 UiState，抽出为独立顶层类型）。
 *
 * 原为「SettingsUiState(10 字段) + 9 个附加流」混用：数据类列表/导出/删除/体检走 SettingsUiState，
 * 而价格同步的 4 个快照字段各自为政（开关 ×3、上次同步时间），写入点散落在
 * setAutoPriceSyncEnabled / refreshPriceSyncState 等处；UI 同层 collect 多条流，
 * 一次 refreshPriceSyncState 要连发多次、整页重组多遍。
 *
 * 合流判断：
 * - 4 个同步快照字段并入本 SettingsUiState——它们同属「持久化设置的内存镜像」，
 *   由 [SettingsViewModel.refreshPriceSyncState] 整组刷新、由设置页同一个 remember 块整组消费，
 *   合起来后一次刷新只发射一次（原来多次）；
 * - [SettingsViewModel.dashboardPreferences] **刻意保留独立流**：它是跨页面共享的整块偏好
 *   （日历写月度生活费、仪表盘/持仓写分红缓存），与 Dashboard/Portfolio 两个 VM
 *   保持同样的「preferences 独立流」先例；且它的写入路径（config sheet 整块提交）
 *   与 SettingsUiState 其余字段（一次性动作驱动）语义不同，混在一起只会让「谁改了什么」更难读。
 */
data class SettingsUiState(
    /**
     * 只保留计数，不保留整表。
     *
     * 设置页真正只需要「清除数据」确认框里的资产条数；导出时再按需查库。
     * 原先把 assets/snapshots/transactions 三张全量表常驻在这里，
     * 老用户（几百天快照、上千条交易）会白占内存、且每次发信整页重组。
     */
    val assetCount: Int = 0,
    val snapshotCount: Int = 0,
    /**
     * 「我的」页展示用的交易笔数：**只数当前资产 symbol 下的记录**（孤儿不计）。
     * 不要拿它给导出对话框用——导出是全量的，见 [totalTransactionCount]。
     */
    val transactionCount: Int = 0,
    /**
     * 交易流水**全表**行数（含孤儿），专供导出对话框：导出写的是整张表，
     * 对话框的「(N 条)」与「选项是否出现」必须与真实导出服从同一口径，
     * 否则会出现「显示 N 笔、CSV 是 N+孤儿 行」，甚至记录只剩孤儿时选项直接消失。
     */
    val totalTransactionCount: Int = 0,
    /** 分红**全表**行数（含孤儿），专供导出对话框，口径同上 */
    val totalDividendCount: Int = 0,
    val isExporting: Boolean = false,
    val isDeleting: Boolean = false,
    val isCheckingHealth: Boolean = false,
    val dataSourceHealth: List<DataSourceHealth>? = null,
    /** 体检结果摘要（列表行 subtitle 用）；未体检时为 null */
    val dataSourceHealthSummary: String? = null,
    // ---- 数据源 Key（只存掩码与是否配置，绝不把完整 Key 放进 UI 状态） ----
    /** 扶摇 API Key 是否已配置（可选分红补充源） */
    val fuyaoKeyConfigured: Boolean = false,
    /** 扶摇 Key 掩码，如 `sk-fuyao…WXb`；未配置为空串 */
    val fuyaoKeyMasked: String = "",
    /** 妙想是否在用用户覆盖 Key（false 时回落到 BuildConfig 内置 Key） */
    val skillKeyUsingOverride: Boolean = false,
    /** 妙想用户覆盖 Key 的掩码；未覆盖为空串 */
    val skillKeyMasked: String = "",
    /** BuildConfig 是否注入了内置妙想 Key（未注入且无覆盖时妙想会自动跳过） */
    val skillKeyBuiltInConfigured: Boolean = false,
    /** 汇率快照：放大后的可观察状态，刷新后界面才会重组（原先直接读单例，刷新不反映） */
    val usdRate: Double = 0.0,
    val usdRateUpdatedAt: Long = 0L,
    val isRefreshingRate: Boolean = false,
    val exportResult: Result<String>? = null,
    // ---- 全量备份 / 恢复：与既有 6 种 CSV 导出相互独立的一组状态 ----
    /** 备份导出 / 读取 / 恢复进行中，禁止连点与并发写库 */
    val isBackingUp: Boolean = false,
    /** 备份动作的一次性结果，Snackbar 消费后清空 */
    val backupResult: Result<String>? = null,
    /**
     * 待恢复的备份（Uri + 只读摘要），**原子地**由 ViewModel 设置：非 null 时设置页弹二次确认框。
     *
     * B2：Uri 必须与摘要一起放进程内 ViewModel 状态，不能留在 Composable 的 `remember` 里 ——
     * 本 App 的 Activity 未声明 orientation 的 configChanges，旋转屏幕会重建并丢掉 remember，
     * 确认框因摘要还在而重新显示，但 Uri 已丢失，点「确认恢复」会静默什么都不做。
     *
     * 刻意只存摘要、不缓存解析出的整份 payload：确认后 ViewModel 会重新读流 + decode，
     * 并把重算摘要与这里缓存的摘要比对，不信任确认期间可能被替换的文件。
     */
    val pendingRestore: PendingRestore? = null,
    val deleteResult: Result<Unit>? = null,
    /**
     * 「清除所有数据」的**部分完成**提示（一次性，Snackbar 消费后清空）。
     *
     * 库、偏好、缓存都清完了，只有运行日志没能确认删掉（清理任务超时、仍在后台排队）。
     * 这类残留不该让整条流程报失败——数据确实清干净了，日志只是卫生问题；
     * 但也不能报纯成功，否则用户以为日志也没了。所以单独一条「已知未完成项」。
     */
    val deletePartialNotice: String? = null,
    val errorMessage: String? = null,
    // ---- 价格同步快照：与 PriceSyncPreferencesManager 磁盘值一一对应 ----
    val autoPriceSyncEnabled: Boolean = false,
    val lastPriceSyncTime: Long = 0L,
    /** 盘中是否也自动刷股票/场内基金。关=仅盘后刷(默认) */
    val stockIntradaySyncEnabled: Boolean = false,
    /** 盘中是否也自动刷虚拟货币。关=非交易时段随自动同步刷新，交易时段不刷(默认) */
    val cryptoAutoSyncEnabled: Boolean = false
) {
    /**
     * F-02：任一「数据写操作」在途（导出 / 备份与恢复 / 清空）。
     * 三类操作都动库或偏好，必须互斥：ViewModel 入口守卫与界面按钮禁用共用这一口径。
     */
    val isBusy: Boolean get() = isDeleting || isExporting || isBackingUp
}
