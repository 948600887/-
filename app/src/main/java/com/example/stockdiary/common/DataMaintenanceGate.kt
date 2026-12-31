package com.example.stockdiary.common

import java.util.concurrent.atomic.AtomicInteger

/**
 * 进程内「数据维护期」闸门：恢复备份 / 清空所有数据执行期间为 true。
 *
 * ## 为什么需要它（F-01）
 *
 * 恢复备份与清空数据都在 IO 协程里替换/删除 7 张表，但同进程里的价格同步
 * （手动刷新轮 + 后台 Worker）、快照写入、分红预取、代理权重写缓存仍在并行推进：
 * - 手动同步在 `withContext(NonCancellable)` 里调用 [SyncPriceWriter.write]，取消也拦不住它落价；
 * - Worker 同步不登记在 [com.example.stockdiary.data.sync.AssetSyncManager] 的手动 job 集合里，
 *   `cancelActiveManualSync` 根本碰不到它；
 * - 分红预取被取消后仍在 NonCancellable 里 flush 抓取状态，或把刚抓到的分红写进库。
 *
 * 结果是「恢复/清空刚完成，旧同步又把价格/快照/分红写回来」。只在恢复入口取消一次不够——
 * 取消是协作式的，且 `NonCancellable` 段不响应取消。
 *
 * 这里放一个**纯内存、无依赖**的进程级开关，所有写库入口（同步落价器 / 快照仓库 /
 * 快照策略 / 同步与快照 Worker / 分红写库与预取）在写之前检查它，维护期一律拒绝写入并记日志。
 * 用计数而不是布尔：嵌套调用也能正确配对释放（`begin` 与 `end` 必须成对）。
 *
 * 只覆盖**进程内**；跨进程场景（WorkManager 在独立进程）本 App 没有，不引入跨进程同步。
 */
object DataMaintenanceGate {

    private val depth = AtomicInteger(0)

    /** 当前是否处于数据维护期（恢复备份 / 清空所有数据）。 */
    fun isActive(): Boolean = depth.get() > 0

    /** 进入维护期。必须与 [end] 成对调用（放在 `finally` 里）。 */
    fun begin() {
        depth.incrementAndGet()
    }

    /** 退出维护期；多退时钳回 0，避免异常路径把计数器打成负数后永久放行。 */
    fun end() {
        val remaining = depth.decrementAndGet()
        if (remaining < 0) depth.compareAndSet(remaining, 0)
    }

    /** 单测复位：进程级单例在用例之间不能残留。 */
    internal fun resetForTesting() {
        depth.set(0)
    }
}
