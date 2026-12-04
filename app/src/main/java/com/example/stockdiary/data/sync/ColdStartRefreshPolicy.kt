package com.example.stockdiary.data.sync

/**
 * 冷启动「数据过期就补一轮」的判定。
 *
 * ## 为什么需要它（这是设备侧限制，代码改不了系统行为）
 *
 * 2026-12-04 真机实测：21:33 打开 App 看到净资产 ¥271234.49，手动刷新后变 ¥270851.15（差 ¥382）。
 * 日志证据：15:07 / 19:10 两轮后台同步都跑过，但 19:10 那轮基金的 `navDate` 还是前一天的
 * （当日净值 20:00 才公布）；**21:30 那轮完全没有执行**（没有任何 `PriceSyncWorker` 记录），
 * 尽管调度日志 20:35 写着「下一轮提前到 21:30」——OPPO 的后台管理把 WorkManager 压了。
 * 用户直到 21:47 手动刷新（`forceRefresh=true`）才拿到当天净值。
 *
 * 系统限制改不了，所以加**前台兜底**：用户主动打开 App 时，如果手上的数据已经过期，
 * 就趁这次前台机会补一轮。代价是「打开 App 即有网络请求」，阈值因此取得不激进。
 *
 * ## 为什么阈值是 2 小时
 *
 * - 后台周期在非交易时段本来就是 4 小时一轮，2 小时意味着「明显比正常节奏更旧」才补；
 * - 场外基金净值 20:00 后才公布，晚上打开 App 时距 19:10 那轮可能只有 1~2 小时，
 *   阈值大于 2 小时会把「刚跨过净值公布时刻」这段最常见的痛点漏掉；
 * - 阈值太小时，用户频繁开关 App 会每次都触发一轮全量网络请求，
 *   在限流（514）面前属于主动制造风险。
 *
 * 与交易时段无关：要解决的恰恰是**非交易时段**（晚间净值公布后）打开 App 看不到新数据。
 */

/** 冷启动补刷的过期阈值：距上次成功同步超过 2 小时 */
internal const val STALE_ON_COLD_START_MS = 2 * 60 * 60 * 1000L

/**
 * 冷启动这一刻要不要补一轮价格同步。纯函数，JVM 单测可直接钉死边界。
 *
 * @param lastSyncMillis 上次**成功**同步的持久化时间戳（`PriceSyncPreferencesManager`），
 *        0 表示从未同步过
 * @param nowMillis 当前时间戳，默认取系统时钟；显式传入是为了单测
 * @param thresholdMs 过期阈值，默认 [STALE_ON_COLD_START_MS]
 *
 * 口径：
 * - **从未同步过 → true**：没有任何可用的新数据，打开就该补；
 * - **恰好等于阈值 → true**（`>=`）：避免「差 1 毫秒就不补」这种在边界上抖动的行为；
 * - **时间戳在未来 → true**：设备时钟被改过（或时区/时间被手动设置）时数据的新鲜度不可判，
 *   宁可补一轮——补完会把时间戳重写成当前时钟，下一次判定就恢复正常，不会反复触发。
 */
internal fun shouldRefreshOnColdStart(
    lastSyncMillis: Long,
    nowMillis: Long = System.currentTimeMillis(),
    thresholdMs: Long = STALE_ON_COLD_START_MS
): Boolean {
    if (lastSyncMillis <= 0L) return true
    if (thresholdMs <= 0L) return true
    val elapsed = nowMillis - lastSyncMillis
    // 负数 = 上次同步时间戳落在未来：时钟被改过，新鲜度不可判，补一轮即自愈
    if (elapsed < 0L) return true
    return elapsed >= thresholdMs
}
