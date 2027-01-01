package com.example.stockdiary.data.price

import com.example.stockdiary.network.Sp500ProxyApi

/**
 * 类型别名：把 network 层的取数结果类型以 data 层名字暴露给上层（VM），
 * 上层无需直接 import [Sp500ProxyApi]。data→network 方向引用既有架构本就接受。
 */
typealias Sp500ProxyOutcome = Sp500ProxyApi.Outcome
typealias Sp500ProxySnapshot = Sp500ProxyApi.Snapshot

/**
 * 标普500 **代理权重**的取数端口（审计 P2-4）。
 *
 * 持仓穿透页原先直接持有 network 层的 `Sp500ProxyApi` 单例，与「UI 不直接依赖
 * network 层」的既有收口方向（`AssetQuoteRepository`、QDII 取数契约同款）不一致。
 * VM 只依赖本契约；生产实现委托 [Sp500ProxyApi]——内存 48 小时缓存、
 * 失败负缓存 1 小时、磁盘 7 天失效等策略全部留在那边，一字不改。
 */
interface Sp500ProxySource {
    suspend fun load(forceRefresh: Boolean): Sp500ProxyOutcome

    companion object {
        /** 生产实现：委托 [Sp500ProxyApi]（缓存与负缓存都在那边）。 */
        val Default: Sp500ProxySource = object : Sp500ProxySource {
            override suspend fun load(forceRefresh: Boolean): Sp500ProxyOutcome =
                Sp500ProxyApi.load(forceRefresh)
        }
    }
}
