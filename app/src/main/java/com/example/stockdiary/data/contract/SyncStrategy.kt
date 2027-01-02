package com.example.stockdiary.data.contract

import com.example.stockdiary.common.FailureClassifier
import com.example.stockdiary.common.FailureKind
import com.example.stockdiary.common.MarketClock
import com.example.stockdiary.common.TradingCalendar
import com.example.stockdiary.database.AssetType
import java.time.LocalDateTime
import java.time.LocalTime
import kotlin.math.min

/**
 * 同步策略（交易时段判定 / 错误分类 / 退避重试），原位于 [com.example.stockdiary.data.sync.SyncStrategy]。
 *
 * 抽到中立的 data.contract 包是因为它同时被 **network 层**（`DataModels` 做「是否盘中」展示）
 * 与 **data.sync 层** 依赖。原先 network.model 直接 import `data.sync.SyncStrategy`，
 * 造成「网络层 → 数据层」的层级倒置；抽到共享内核叶子包后，network 只依赖 contract，
 * 不再触及 data.sync。
 */

/**
 * 同步错误类型
 */
enum class SyncErrorType {
    NETWORK,      // 网络不可用/超时/DNS 解析失败
    SERVER,       // 服务端返回 5xx 或空数据
    DATA,         // 数据解析失败或代码不存在
    UNKNOWN       // 其他未知错误
}

/**
 * 智能同步策略
 * 用于识别交易时段、分类错误、计算退避重试间隔
 */
object SyncStrategy {

    // A 股交易时段（北京时间）
    private val MORNING_START = LocalTime.of(9, 30)
    private val MORNING_END = LocalTime.of(11, 30)
    private val AFTERNOON_START = LocalTime.of(13, 0)

    // 收盘时点引用 [MarketClock.marketCloseTime]，不再自建一份 15:00：收盘时刻只允许有
    // 一处定义（体检第 5 条）。将来改收盘（如科创板盘后固定价格交易）只改 MarketClock。
    private val AFTERNOON_END = MarketClock.marketCloseTime

    // 与 MarketClock.zone 是同一个时区对象：时区口径只允许有一处定义（体检第 16 条）。
    // 从前这里自己写了一遍 ZoneId.of("Asia/Shanghai")，是「交易时段判定」里唯一的重复源。
    private val ZONE_SHANGHAI = MarketClock.zone

    /**
     * 判断当前是否处于 A 股交易时段（**交易日**的 9:30-11:30、13:00-15:00）。
     *
     * 「今天是不是交易日」一律交给 [TradingCalendar]：从前这里只判周六日，法定节假日白天
     * （如国庆 10-01 周四）会被当成交易时段，[com.example.stockdiary.data.sync.PriceSyncWorker]
     * 于是按 15 分钟档空转一整天——那一轮轮里 A 股根本没有行情可刷。
     *
     * 表外年份（2028 起）[TradingCalendar.isTradingDay] 保守返回 false：不再按 15 分钟档
     * 空转（行情刷新仍按非交易时段的 4 小时档正常进行），宁可少一次盘中轮询也不猜交易日。
     *
     * 这是热路径（Worker 每次调度、每次排期都调），但 [TradingCalendar.isTradingDay] 只是
     * 一次 `HashSet` 查找 + 一次枚举比较，无 I/O、无分配，量级与原来的 `dayOfWeek ==` 相当。
     */
    fun isInTradingHours(dateTime: LocalDateTime = LocalDateTime.now(ZONE_SHANGHAI)): Boolean {
        if (!TradingCalendar.isTradingDay(dateTime.toLocalDate())) return false

        val time = dateTime.toLocalTime()
        val inMorning = !time.isBefore(MORNING_START) && !time.isAfter(MORNING_END)
        val inAfternoon = !time.isBefore(AFTERNOON_START) && !time.isAfter(AFTERNOON_END)
        return inMorning || inAfternoon
    }

    /**
     * 获取当前建议的同步间隔（毫秒）。
     *
     * 15 分钟档只在「这一轮确实有资产要在盘中自动刷」时才用：交易时段 **且**
     * 用户打开了 `stockIntradaySync` 或 `cryptoAutoSync`。
     *
     * 默认两个开关都关，[shouldAutoSyncType] 会把 STOCK/FUND/CRYPTO 在交易时段全部过滤掉
     * （非交易时段三类都刷）；此时若仍按 15 分钟唤醒，每轮只是读一遍库、把所有资产过滤掉再睡，
     * 纯属白耗电、白扰动系统。所以默认盘中直接沿用 4 小时档，与文案「盘中不自动刷新」保持一致。
     *
     * 用户打开任一盘中同步开关后必须恢复 15 分钟（系统周期下限），这条路径不受影响。
     */
    fun getCurrentSyncIntervalMillis(
        isInTradingHours: Boolean = isInTradingHours(),
        intradaySyncActive: Boolean = false
    ): Long {
        return if (isInTradingHours && intradaySyncActive) {
            TRADING_INTERVAL_MILLIS
        } else {
            NON_TRADING_INTERVAL_MILLIS
        }
    }

    /**
     * 某类资产当前是否应被后台自动同步（按用户偏好 + 交易时段分频）。
     *
     * 三类的市场时钟本就不同，不该被 A 股时钟一刀切：
     * - **STOCK / FUND**：默认**仅盘后 / 非交易时段**刷（捕获收盘价即止），
     *   盘中要刷需打开 `stockIntradaySync`；
     * - **CRYPTO**：与股票/基金**同口径**——非交易时段随自动同步刷新（4 小时档），
     *   交易时段默认不刷，打开 `cryptoAutoSync`（界面「盘中同步虚拟货币」）才盘中刷；
     * - 其它类型：后台从不自动同步。
     *
     * 抽成纯函数便于单测跨时段 / 偏好组合；[com.example.stockdiary.data.sync.PriceSyncWorker]
     * 每轮按它过滤资产。手动刷新不受此约束（用户显式要求，照旧全刷）。
     */
    fun shouldAutoSyncType(
        type: AssetType,
        inTradingHours: Boolean,
        stockIntradaySync: Boolean,
        cryptoAutoSync: Boolean
    ): Boolean = when (type) {
        AssetType.STOCK, AssetType.FUND -> stockIntradaySync || !inTradingHours
        AssetType.CRYPTO -> cryptoAutoSync || !inTradingHours
        else -> false
    }

    /**
     * 分类同步异常。
     *
     * 分类逻辑已收口到 [FailureClassifier.classify]（唯一入口），这里只做
     * [FailureKind] → [SyncErrorType] 的公开 API 映射，保证既有调用方零改动。
     */
    fun classifyError(error: Throwable?): SyncErrorType = when (FailureClassifier.classify(error)) {
        FailureKind.NETWORK -> SyncErrorType.NETWORK
        FailureKind.SERVER -> SyncErrorType.SERVER
        FailureKind.DATA -> SyncErrorType.DATA
        FailureKind.UNKNOWN -> SyncErrorType.UNKNOWN
    }

    /**
     * 计算下次重试延迟（指数退避，按错误类型区分上限）
     * @param consecutiveFailures 连续失败次数
     * @param errorType 错误类型
     */
    fun calculateRetryDelayMillis(
        consecutiveFailures: Int,
        errorType: SyncErrorType
    ): Long {
        val baseDelay = when (errorType) {
            SyncErrorType.NETWORK -> NETWORK_BASE_DELAY_MILLIS
            SyncErrorType.SERVER -> SERVER_BASE_DELAY_MILLIS
            SyncErrorType.DATA -> DATA_BASE_DELAY_MILLIS
            SyncErrorType.UNKNOWN -> UNKNOWN_BASE_DELAY_MILLIS
        }
        val maxDelay = when (errorType) {
            SyncErrorType.NETWORK -> NETWORK_MAX_DELAY_MILLIS
            SyncErrorType.SERVER -> SERVER_MAX_DELAY_MILLIS
            SyncErrorType.DATA -> DATA_MAX_DELAY_MILLIS
            SyncErrorType.UNKNOWN -> UNKNOWN_MAX_DELAY_MILLIS
        }
        val exponential = baseDelay * (1 shl consecutiveFailures.coerceAtMost(6))
        return min(exponential, maxDelay)
    }

    /**
     * 判断某类错误是否值得重试
     */
    fun isRetryable(errorType: SyncErrorType): Boolean {
        return errorType != SyncErrorType.DATA
    }

    /** 盘中自动刷新档：WorkManager 周期任务下限就是 15 分钟，写更小会被静默夹取 */
    private const val TRADING_INTERVAL_MILLIS = 15 * 60 * 1000L       // 15 分钟
    private const val NON_TRADING_INTERVAL_MILLIS = 4 * 60 * 60 * 1000L // 4 小时

    /** 交易时段同步间隔（分钟），供 UI 文案与调度器引用，避免各处硬编码「15」 */
    const val TRADING_INTERVAL_MINUTES = TRADING_INTERVAL_MILLIS / 60_000L

    /** 非交易时段同步间隔（小时），供 UI 文案引用，避免各处硬编码「4」 */
    const val NON_TRADING_INTERVAL_HOURS = NON_TRADING_INTERVAL_MILLIS / 3_600_000L

    /**
     * 调度器使用的最小同步间隔下限（分钟）。WorkManager 退避下限是 10 分钟，
     * 这里取与交易时段一致的 15，作为「间隔不低于多少」的唯一真相源。
     */
    const val MIN_SYNC_INTERVAL_MINUTES = 15

    private const val NETWORK_BASE_DELAY_MILLIS = 10_000L
    private const val NETWORK_MAX_DELAY_MILLIS = 5 * 60 * 1000L

    private const val SERVER_BASE_DELAY_MILLIS = 30_000L
    private const val SERVER_MAX_DELAY_MILLIS = 10 * 60 * 1000L

    private const val DATA_BASE_DELAY_MILLIS = 60_000L
    private const val DATA_MAX_DELAY_MILLIS = 60_000L

    private const val UNKNOWN_BASE_DELAY_MILLIS = 30_000L
    private const val UNKNOWN_MAX_DELAY_MILLIS = 5 * 60 * 1000L
}
