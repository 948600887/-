package com.example.stockdiary.data.sync

import com.example.stockdiary.data.price.SyncResult
import java.time.LocalDateTime

/**
 * 补今日快照的「**先判完整性、再写库**」闸门。
 *
 * ## 为什么需要这个类
 *
 * 从前这条约束只存在于 `StartupOrchestrator.fillMissingSnapshots` 的语句次序里：
 * 一个 `if (!shouldWriteSnapshotAfterColdStartRefresh(...)) { log; return }` 挡在
 * 最前面，后面 140 行里散布着三处 `createSnapshot` / 一处 `saveTodaySnapshotIfEligible`。
 * 于是「判定早于写库」这件事**没有任何可执行断言**——删掉那个 `if` 或把它挪到写库之后，
 * 编译照样过、单测照样绿，只有线上把「部分新价 + 部分旧价」固化成当日净值时才暴露
 * （¥382 那类事故）。
 *
 * 把「判定 + 写库」收进一个只做两件事的类之后，顺序变成**结构性质**：
 * `write` 是参数，判定没过就根本不会被调用。于是「判定不过 → 写库 0 次」
 * 从注释里的承诺变成可断言的事实（见 `ColdStartCatchUpOrderTest`）。
 *
 * ## 判据本身一个字都没改
 *
 * 默认 [judge] 就是 [shouldWriteSnapshotAfterColdStartRefresh]（取消 / 异常 /
 * 截断 / 全跳过 / 失败率过半一律拒绝；20:00 后基金仍 T-1 自 12-16 起不再拦落点）。
 * 允许注入只是为了测试能记录「判定发生了、而且早于写库」。
 */
internal class ColdStartSnapshotWriteGate(
    private val judge: (ColdStartRefreshOutcome, SyncResult?, LocalDateTime) -> Boolean =
        ::shouldWriteSnapshotAfterColdStartRefresh
) {

    /**
     * 判定通过才执行 [write]。
     *
     * @return true = 判定通过且 [write] 已执行；false = 判定否决，[write] **一次都没被执行**。
     */
    suspend fun run(
        outcome: ColdStartRefreshOutcome,
        lastFullSyncResult: SyncResult?,
        now: LocalDateTime,
        write: suspend () -> Unit
    ): Boolean {
        if (!judge(outcome, lastFullSyncResult, now)) return false
        write()
        return true
    }
}
