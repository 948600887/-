package com.example.stockdiary.data.sync

import com.example.stockdiary.data.price.SyncProgress
import com.example.stockdiary.database.Asset

/**
 * 统一同步入口的「请求契约」。
 *
 * G4/G5 起由 [PriceSyncCoordinator] 消费：7 个 UI/Worker 调用点统一构造本对象，
 * 由 [PriceSyncRequest.scenario] 推导 forceRefresh 与日志文案，再委托给
 * [AssetSyncManager.syncAllAssets]。不要再在调用方直接传 9 个散参数。
 */
enum class SyncScenario(val triggerLabel: String) {
    /** 后台 WorkManager 周期同步 */
    BACKGROUND_PERIODIC("后台周期同步"),

    /**
     * 21:30 后的收盘后补偿同步：强制重抓，同时拿股票收盘价与基金当日净值。
     *
     * 与 [BACKGROUND_PERIODIC] 的区别只在 [PriceSyncCoordinator.deriveForceRefresh]：
     * 补偿必须绕过 TTL 缓存，否则拿到的还是午间/隔夜旧价。
     */
    CLOSE_REFRESH_COMPENSATION("收盘后补偿同步"),

    /** 币安导入保存时的回填同步 */
    BINANCE_IMPORT_BACKFILL("币安导入保存"),

    /** 资产详情页手动刷新 */
    ASSET_DETAIL_REFRESH("资产详情页刷新"),

    /** 仪表盘（首页）手动刷新 */
    DASHBOARD_FULL_REFRESH("仪表盘刷新"),

    /** 持仓页手动刷新 */
    PORTFOLIO_FULL_REFRESH("持仓页刷新"),

    /** 持仓页批量刷新 */
    PORTFOLIO_BATCH_REFRESH("持仓页批量刷新"),

    /** 导入持仓快照保存 */
    HOLDING_SNAPSHOT_IMPORT("持仓快照保存"),

    /**
     * 冷启动兜底补刷：数据已过期（见 [shouldRefreshOnColdStart]）时，趁前台补一轮。
     *
     * 存在的理由是被系统压掉的主路径：21:30 的 WorkManager 唤醒在部分机型（实测 OPPO）
     * 完全不执行，当晚基金净值永远进不来。这条兜底走 `forceRefresh=true`
     * （见 [PriceSyncCoordinator.deriveForceRefresh]）——非 force 会因净值 TTL 还在有效期内
     * 被判「跳过(基金净值未更新)」，等于没补，与用户手动刷新同一条路。
     */
    COLD_START_STALE_REFRESH("冷启动补刷（数据过期）"),

    /**
     * 每日兜底快照（21:40）在「关闭自动价格同步」时自己发起的一轮补刷。
     *
     * 15:10 时基金只能拿到 T-1 净值，落点注定混合；挪到 21:40（20:00 公布之后）
     * 并由 Worker 自己补一次股票/基金，才能保证这类用户每天仍有一个
     * 「收盘价 + 当日净值」的准确点。强制刷新理由同 [CLOSE_REFRESH_COMPENSATION]。
     */
    SNAPSHOT_NIGHT_REFRESH("夜间快照补刷")
}

/**
 * 一次同步请求的完整描述。
 *
 * @param scenario 触发场景，决定 [SyncScenario.triggerLabel] 文案与策略分支
 * @param assets 本次要同步的资产列表
 * @param onProgress 进度回调（默认空实现，UI 注入真实回调）
 * @param startTime 同步起点时间戳；<= 0 表示 UI 手动触发（走互斥 + 默认预算）
 * @param timeLimitMs 时间预算上限（毫秒）；<= 0 表示不限制
 * @param correctNames 是否顺带校正资产名称
 */
data class PriceSyncRequest(
    val scenario: SyncScenario,
    val assets: List<Asset>,
    val onProgress: (SyncProgress) -> Unit = {},
    val startTime: Long = 0L,
    val timeLimitMs: Long = 0L,
    val correctNames: Boolean = false
)
