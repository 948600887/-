package com.example.stockdiary.utils

/**
 * 生成 API Key 的展示掩码（设置页只显示它，绝不显示完整 Key）。
 *
 * 规则：
 * - 长度 ≥ 16：前 8 位 + `…` + 后 3 位；
 * - 6 < 长度 < 16：前 4 位 + `…` + 后 2 位（12 位 Key 旧规则露出 11/12 个字符，
 *   等于只遮了 1 位，这里统一收窄到露出 6 位）；
 * - 长度 ≤ 6：全掩成 `•`（前缀+后缀会拼出接近完整的短 Key）。
 *
 * 空白输入返回空串，调用方据此显示「未配置」空状态。
 */
internal fun maskApiKey(apiKey: String): String {
    val key = apiKey.trim()
    if (key.isEmpty()) return ""
    if (key.length <= 6) return "•".repeat(key.length)
    return if (key.length >= 16) {
        "${key.take(8)}…${key.takeLast(3)}"
    } else {
        "${key.take(4)}…${key.takeLast(2)}"
    }
}
