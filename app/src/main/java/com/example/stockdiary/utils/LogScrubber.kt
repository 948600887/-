package com.example.stockdiary.utils

/**
 * 日志**凭证脱敏**器（2027-01-01 P3-3 拆分，自 `utils/AppLogger.kt` 迁入）。
 *
 * 职责只有一件：把日志文本里的凭据类参数（`signature` / `token` / `apiKey` / `secret`
 * 家族等）的值抹掉，以及超长行的「保尾截断」。判定与替换规则一字未改。
 *
 * 对外入口不变：`AppLogger.sanitizeForLog` / `AppLogger.sanitizeMessage` 仍是原签名，
 * 内部委托到这里；调用方（NetworkClient、FundAPI、GlobalExceptionHandler 等）零修改。
 */
internal object LogScrubber {

    /**
     * 通用脱敏（2026-12-21 改口径）：**只抹凭据类参数的值**，其余 query 原样保留。
     *
     * 为什么不再整段删 query：从前 `?…` 整段抹掉，于是「基金代码 / 日期 / 轮次」这些
     * 排查必需的参数也一起没了——一条 `GET https://…/jjcc` 既看不出查的是哪只基金、
     * 也看不出哪一期，等于白记。真实风险只在凭据：`signature` / `token` / `apiKey`
     * （以及 secret 家族）才需要遮蔽。
     *
     * 截断改为**保留尾部**：耗时 / 字节 / 状态码这些判断依据都在行尾，
     * 从前 `take(120)` 恰好把最有用的那段切掉。实现是「头留一小段 + 省略号 + 尾部」，
     * 头部那段只为辨认「这是哪个请求」，超长时优先保尾巴。
     */
    internal fun sanitizeForLog(message: String): String =
        truncateKeepingTail(maskCredentialParams(message))

    /**
     * 只抹凭据参数、**不截断**的脱敏版（崩溃报告这类需要保留完整异常文案的场景）。
     */
    internal fun sanitizeMessage(message: String): String = maskCredentialParams(message)

    /**
     * 凭据类 query 参数：`key=value` 整对替换成 `key=***`，其余参数一字不动。
     *
     * 覆盖 `signature` / `token` / `apiKey` / `api_key` / `secret` 家族与 `access_token`，
     * 大小写不敏感；值到 `&` / 空白 / `#` 为止（日志里后面常接空格再接其他字段）。
     */
    private fun maskCredentialParams(message: String): String =
        CREDENTIAL_PARAM_REGEX.replace(message) { match ->
            "${match.groupValues[1]}=***"
        }

    private val CREDENTIAL_PARAM_REGEX = Regex(
        "(?i)\\b(signature|sign|token|access_token|refresh_token|api_?key|secret|secretkey)=([^&\\s#]*)"
    )

    /**
     * 超长行截断：**优先保留尾部**（耗时 / 字节 / 状态都在末尾），
     * 头部只留 [TRUNCATE_HEAD_CHARS] 个字符用于辨认「这是哪个请求」。
     *
     * `internal`：除脱敏截断外，`AppLogger.skip` 的折叠行明细也用同一套保尾截断。
     */
    internal fun truncateKeepingTail(text: String, max: Int = MAX_LOG_URL_LENGTH): String {
        if (text.length <= max) return text
        val head = text.take(TRUNCATE_HEAD_CHARS)
        val tailLen = (max - TRUNCATE_HEAD_CHARS - 1).coerceAtLeast(0)
        return head + "…" + text.takeLast(tailLen)
    }

    private const val MAX_LOG_URL_LENGTH = 160
    private const val TRUNCATE_HEAD_CHARS = 40
}
