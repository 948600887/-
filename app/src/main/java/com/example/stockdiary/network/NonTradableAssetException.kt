package com.example.stockdiary.network

/**
 * 「该标的根本没有可交易的行情」——币安理财/锁仓（LD 前缀）这类持仓是典型：
 * 它是真实资产、要继续出现在持仓里，但 `LD` 只是 Simple Earn / Locked Staking
 * 的持仓壳层标记，**不是现货交易对**，币安没有 `LDLTCUSDT` 这种市场。
 *
 * ## [invalidSymbol] 与「撞码回退」的关系
 *
 * 只有币安**明确回 400 + `-1121 Invalid symbol`**（即「没有这个交易对」）时，
 * [invalidSymbol] 才为 true。代币化美股（SPY 等）只在这种确定性结论下才允许
 * 回退美股源；网络失败、451/403、429/5xx 都不是「没有这个交易对」的证据，
 * 回退会把一段网络故障静默伪装成成功，旧价与「上次更新未成功」标记也会被错误清除。
 *
 * 调用方约定：
 * - 不要为它发任何取价请求（发了也必然失败，纯属浪费一次连接）；
 * - **不计同步失败**：既不算成功也不算失败。它不像 [QuoteSuspendedException]
 *   那样「暂时没报价」，也不是网络故障——是「本就没有行情可取」，
 *   计进 `failedCount` 会让用户收到「同步失败，请检查网络」的通知。
 * - 价格保持上一次的值不动。
 */
class NonTradableAssetException(
    message: String,
    /** 是否由币安明确「无此交易对」（400 -1121）得出；只有它为 true 才允许回退其它源 */
    val invalidSymbol: Boolean = false
) : Exception(message) {

    companion object {
        /** 供只拿到 Throwable 的记账处判断（手动刷新等其它路径也会拿到这个异常） */
        fun isNonTradable(e: Throwable?): Boolean {
            var error: Throwable? = e
            while (error != null) {
                if (error is NonTradableAssetException) return true
                error = error.cause
            }
            return false
        }

        /** 是否「币安明确没有这个交易对」，供代币化美股决定要不要回退美股源 */
        fun isInvalidSymbol(e: Throwable?): Boolean =
            (e as? NonTradableAssetException)?.invalidSymbol == true
    }
}
