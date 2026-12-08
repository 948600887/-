package com.example.stockdiary.network

import com.example.stockdiary.utils.AppLogger
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * 抓取响应的身份判定结果。
 *
 * - [MATCH]：响应里能找到身份字段，且与请求的标的/代码一致；
 * - [MISMATCH]：响应明确属于另一个标的，必须丢弃；
 * - [UNVERIFIABLE]：响应里没有可用的身份字段，不能据此写新数据（保留旧数据）。
 */
internal enum class SourceIdentity { MATCH, MISMATCH, UNVERIFIABLE }

internal data class SourceIdentityCheck(
    val status: SourceIdentity,
    val requestedCode: String,
    val observedCode: String? = null,
    val pageTitle: String? = null,
    val detail: String = ""
)

/**
 * 各抓取入口共用的“响应是不是我要的标的”校验。
 *
 * 背景：天天基金 fhsp 分红页、基金净值 JSON、股票行情报文都可能因为源端缓存/串页/
 * 批量返回多标的原因，把另一只基金/股票的数据混进来。旧解析器只认列结构，不认身份，
 * 于是错误数据会被写进当前 symbol，且空结果策略让它永久留存。
 *
 * 这里只做纯函数判定与计数，不碰网络、不碰数据库：
 * - 分红页从 `<title>` 里提取最后一个 6 位代码；
 * - 净值/行情用“规范化代码”比较（6 位数字优先，其次小写字符串，兼容 usSPY 这类无 6 位代码）；
 * - 找不到身份字段时返回 [SourceIdentity.UNVERIFIABLE]，由调用方决定保留旧值、不写新值。
 */
internal object SourceIdentityGuard {

    private const val TAG = "SourceIdentity"
    private const val FINGERPRINT_HEX_LEN = 16

    private val sixDigits = Regex("\\d{6}")
    private val titleRegex = Regex("<title[^>]*>(.*?)</title>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))

    private val mismatchCounts = ConcurrentHashMap<String, AtomicLong>()
    private val unverifiableCounts = ConcurrentHashMap<String, AtomicLong>()

    /**
     * 比较请求代码与响应代码。
     *
     * 兼容 `fund_160719`、`sz160719`、`SZ.160719` 与纯 6 位代码；没有 6 位数字时退化为
     * 忽略大小写的字符串比较，以覆盖 `usSPY` 这类标的。
     */
    fun checkCode(requested: String, observed: String?): SourceIdentity {
        if (observed.isNullOrBlank()) return SourceIdentity.UNVERIFIABLE
        val a = canonical(requested)
        val b = canonical(observed)
        if (a == null || b == null) return SourceIdentity.UNVERIFIABLE
        return if (a == b) SourceIdentity.MATCH else SourceIdentity.MISMATCH
    }

    /** 从分红页 HTML 的 `<title>` 提取基金代码并与请求代码比对。 */
    fun checkFundPage(html: String, requestedCode: String): SourceIdentityCheck {
        val title = titleRegex.find(html)?.groupValues?.getOrNull(1)?.trim()
        if (title.isNullOrEmpty()) {
            return SourceIdentityCheck(
                status = SourceIdentity.UNVERIFIABLE,
                requestedCode = requestedCode,
                detail = "页面缺少 title，无法确认基金身份"
            )
        }
        val observed = sixDigits.findAll(title).lastOrNull()?.value
        if (observed == null) {
            return SourceIdentityCheck(
                status = SourceIdentity.UNVERIFIABLE,
                requestedCode = requestedCode,
                pageTitle = title,
                detail = "title 中没有 6 位基金代码"
            )
        }
        val status = checkCode(requestedCode, observed)
        return SourceIdentityCheck(
            status = status,
            requestedCode = requestedCode,
            observedCode = observed,
            pageTitle = title,
            detail = if (status == SourceIdentity.MATCH) "基金代码一致" else "页面基金代码与请求不一致"
        )
    }

    /**
     * 页面指纹：用于把“同一份错页”写入的多条记录归组，便于按来源批量纠错。
     * 不保存完整 HTML（体积/隐私），只对标题、代码、行数、首尾日期做 SHA-256 截断。
     */
    fun fingerprint(
        source: String,
        requestedCode: String,
        observedCode: String?,
        title: String?,
        rowCount: Int,
        firstDate: String?,
        lastDate: String?
    ): String {
        val payload = buildString {
            append(source).append('|')
            append("req=").append(requestedCode).append('|')
            append("obs=").append(observedCode ?: "-").append('|')
            append("title=").append(title ?: "-").append('|')
            append("rows=").append(rowCount).append('|')
            append("first=").append(firstDate ?: "-").append('|')
            append("last=").append(lastDate ?: "-")
        }
        return try {
            val digest = MessageDigest.getInstance("SHA-256").digest(payload.toByteArray(Charsets.UTF_8))
            digest.take(FINGERPRINT_HEX_LEN / 2).joinToString("") { "%02x".format(it) }
        } catch (e: Exception) {
            Integer.toHexString(payload.hashCode())
        }
    }

    /** 记录一次身份不符/无法验证，并输出带请求码与响应码的 WARN 日志。 */
    fun record(
        source: String,
        requestedCode: String,
        observedCode: String?,
        status: SourceIdentity,
        detail: String
    ) {
        val key = "$source:$requestedCode"
        when (status) {
            SourceIdentity.MISMATCH -> {
                mismatchCounts.computeIfAbsent(key) { AtomicLong() }.incrementAndGet()
                AppLogger.w(
                    "来源身份不符[$source] requested=$requestedCode observed=${observedCode ?: "-"} $detail",
                    TAG
                )
            }
            SourceIdentity.UNVERIFIABLE -> {
                unverifiableCounts.computeIfAbsent(key) { AtomicLong() }.incrementAndGet()
                AppLogger.w(
                    "来源身份无法确认[$source] requested=$requestedCode $detail（保留旧数据，不写新数据）",
                    TAG
                )
            }
            SourceIdentity.MATCH -> Unit
        }
    }

    /** 批量响应里出现未被请求的代码：不属于任何请求标的，直接忽略并计数。 */
    fun recordUnrequested(source: String, observedCode: String) {
        mismatchCounts.computeIfAbsent("$source:batch") { AtomicLong() }.incrementAndGet()
        AppLogger.w("来源返回未请求的代码[$source] observed=$observedCode，已忽略", TAG)
    }

    /** 测试/诊断读数：按 source:requested 汇总的身份不符次数。 */
    fun mismatchSnapshot(): Map<String, Long> =
        mismatchCounts.mapValues { it.value.get() }

    /** 测试/诊断读数：按 source:requested 汇总的无法验证次数。 */
    fun unverifiableSnapshot(): Map<String, Long> =
        unverifiableCounts.mapValues { it.value.get() }

    internal fun resetForTesting() {
        mismatchCounts.clear()
        unverifiableCounts.clear()
    }

    private fun canonical(raw: String): String? {
        val digits = sixDigits.find(raw)?.value
        if (digits != null) return digits
        return raw.trim().lowercase().takeIf { it.isNotEmpty() }
    }
}
