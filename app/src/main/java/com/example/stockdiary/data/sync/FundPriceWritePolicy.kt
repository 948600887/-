package com.example.stockdiary.data.sync

import com.example.stockdiary.network.model.FundData

/**
 * 基金落库前的一道判定：这次拿到的是不是「缓存里复用的上一交易日净值」。
 *
 * ## 为什么不能落库
 *
 * 场外基金净值 T+1，当日净值约 20:00 才公布。`FundAPI` 会直接复用持久化里的
 * 上一交易日净值（`shouldReusePersistentNav` 的 T3「交易日未到公布时点」与
 * T2「非交易日」，两者都返回 `isFromCache = true`）。
 * 这份净值本身没有变化，若照常写库会把 `Asset.lastSyncTime` 刷成「今天 15:00 后」，
 * 于是 15:10 兜底 / 冷启动补快照会把昨日净值当成今日收盘价固化进历史曲线。
 *
 * 判定与 `isStale` 分开：`isStale` 是「刷新失败/被节流回退旧值」，这里是「主动复用、
 * 没有新数据」，两者在同步统计里都应按「跳过」记账，但不该混淆语义。
 *
 * 真正下载到的新净值（`isFromCache = false`）即使净值日期不是今天也照常落库：
 * QDII 等基金本就 T+1/T+2 公布，拒写会让它们的净值永远更新不了。
 *
 * @param todayKey 北京时间今天（yyyy-MM-dd），由调用方注入便于单测
 */
internal fun isReusedOldFundNav(data: FundData, todayKey: String): Boolean =
    data.isFromCache &&
        !data.isStale &&
        data.netWorthDate != null &&
        data.netWorthDate != todayKey
