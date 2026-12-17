package com.example.stockdiary.network

import com.example.stockdiary.common.APIEndpoints
import com.example.stockdiary.common.BoundedTtlCache
import com.example.stockdiary.common.CacheConfig
import com.example.stockdiary.common.Result
import com.example.stockdiary.common.ThreeStateCircuitBreaker
import com.example.stockdiary.utils.AppLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request

/**
 * 基金前十大持仓明细的取数入口：**纯内存缓存**，不落 Room、不建 DAO、不升库版本。
 *
 * ## 为什么是纯内存缓存
 *
 * 持仓明细是**可重抓的派生数据**（季报披露的前十大，纯 JSON 约 2KB/只），
 * 不是用户资产。为它加一张表就要走 v18→v19 migration，而 A7 门禁明确锁死
 * 「本机无 adb，v19 迁移无法真机端到端验证」——这类不可验证的改动不值得。
 * 进程重启后缓存清空，进页面重新抓即可，UI 无需提示。
 *
 * ## 缓存与新鲜度
 *
 * - key = 基金代码，value = [FundHoldingParser.Snapshot]（含报告期 + 抓取时刻）；
 * - TTL 取 [CacheConfig.FUND_HOLDING_TTL_MS]（6 小时，季度数据不需要更短）；
 * - 上限 64 只，超限时 [BoundedTtlCache.trim] 按过期 / 写入时间淘汰；
 * - `forceRefresh=true` 跳过 TTL 直接回源，手动刷新按钮走这条路。
 *
 * ## 熔断是**本链路自己**的
 *
 * 连续失败计数 / 进程级禁用闸都是本对象独有的实例，**不与净值源
 * [FundAPI] 共享**。理由：两个接口、两种频度、两种失败含义，净值源熔断
 * 不该让穿透页也拿不到数据，反之亦然。
 */
interface FundHoldingLoader {
    suspend fun getHoldings(fundCode: String, forceRefresh: Boolean = false): Result<FundHoldingParser.Snapshot>
}

object FundHoldingAPI : FundHoldingLoader {
    const val TAG = "FundHoldingAPI"

    /** 内存缓存上限：用户池里的基金数量远小于 64，真超了说明有脏数据，淘汰最旧即可。 */
    internal const val MAX_ENTRIES = 64

    /** 连续失败阈值：与净值源同口径（3 次），但计数实例独立。 */
    private const val FAILURE_THRESHOLD = 3

    /** 失败时间窗：两次失败间隔超过 10 分钟就不算同一轮故障。 */
    private const val FAILURE_WINDOW_MS = 10 * 60 * 1000L

    private val client = NetworkClient.fundClient
    private val cache = BoundedTtlCache<String, FundHoldingParser.Snapshot>(MAX_ENTRIES)
    private val failureWindow = ConsecutiveFailureWindow(
        threshold = FAILURE_THRESHOLD,
        windowMs = FAILURE_WINDOW_MS
    )
    private val gate = ThreeStateCircuitBreaker(
        cooldownMs = 0L,
        probeTimeoutMs = 0L,
        allowProbe = { false } // 进程级粘死：重启才自愈，与净值源轻量源同口径
    )

    /**
     * 回源注入点，默认走真实网络。JVM 单测替换成假源即可钉死缓存 / 熔断语义。
     *
     * 生产代码永不改写它；[resetForTesting] 负责在用例之间恢复出厂值。
     */
    @Volatile
    internal var holdingSource: suspend (String) -> FundHoldingParser.Snapshot = { code ->
        fetchFromNetwork(code)
    }

    override suspend fun getHoldings(
        fundCode: String,
        forceRefresh: Boolean
    ): Result<FundHoldingParser.Snapshot> = withContext(Dispatchers.IO) {
        val code = fundCode.trim()
        if (code.isEmpty()) {
            return@withContext Result.failure("基金代码为空，无法抓取持仓")
        }

        val now = System.currentTimeMillis()
        val cached = cache.get(code)
        if (!forceRefresh && cached != null && now - cached.timestamp < CacheConfig.FUND_HOLDING_TTL_MS) {
            return@withContext Result.success(cached.value.copy(isFromCache = true))
        }

        if (gate.isUnavailable()) {
            return@withContext Result.failure(
                IllegalStateException("基金持仓源连续失败 $FAILURE_THRESHOLD 次，本进程已熔断（重启后恢复）")
            )
        }

        try {
            val snapshot = holdingSource(code)
            failureWindow.recordSuccess()
            cache.put(code, snapshot, now)
            cache.trim(now - CacheConfig.FUND_HOLDING_TTL_MS)
            Result.success(snapshot)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val failures = failureWindow.recordFailure()
            if (failures >= FAILURE_THRESHOLD && !gate.isUnavailable()) {
                gate.tryOpenIfClosed(now)
                AppLogger.w(
                    "基金持仓源连续失败 $failures 次（最后一只 $code），本进程停止重试: ${e.message}",
                    TAG
                )
            }
            AppLogger.w("抓取基金持仓失败: $code ${e.message}", TAG)
            Result.failure(e)
        }
    }

    /** 清掉内存缓存（进程重启等价物）；手动「清空缓存」入口与单测复位共用。 */
    fun clearCache() {
        cache.clear()
    }

    /**
     * 单测专用：把源、缓存、失败计数、熔断闸一起恢复出厂值。
     *
     * 这些是进程级单例状态，一个用例改了不还原会污染同批其它用例。
     */
    internal fun resetForTesting() {
        holdingSource = { code -> fetchFromNetwork(code) }
        failureWindow.reset()
        gate.reset()
        cache.clear()
    }

    /** 当前连续失败次数（单测用） */
    internal fun failureCount(): Int = failureWindow.count()

    /** 本链路是否已熔断（单测用） */
    internal fun isDisabled(): Boolean = gate.isUnavailable()

    /** 真实回源：只带 UA + Referer，不额外塞 Accept / Accept-Encoding（主链路口径不动）。 */
    private suspend fun fetchFromNetwork(code: String): FundHoldingParser.Snapshot {
        val url = APIEndpoints.Eastmoney.MOBILE_BASE_URL +
            APIEndpoints.Eastmoney.FUND_HOLDINGS_PATH +
            "?FCODE=$code&deviceid=Wap&plat=Wap&product=EFund&version=2.0.0"
        AppLogger.v(AppLogger.sanitizeForLog("GET $url"), TAG)

        val request = Request.Builder()
            .url(url)
            .addHeader("User-Agent", APIEndpoints.Headers.USER_AGENT)
            .addHeader("Referer", APIEndpoints.Headers.EASTMONEY_REFERER)
            .build()

        val response = client.newCall(request).execute()
        response.use {
            if (!it.isSuccessful) {
                throw FundHoldingParser.FundHoldingParseException(
                    "持仓源 HTTP ${it.code}: fundCode=$code"
                )
            }
            val body = ResponseBodyLimits.readTextLimited(it.body)
                ?: throw FundHoldingParser.FundHoldingParseException(
                    "持仓响应体为空或超过大小上限: fundCode=$code"
                )
            return FundHoldingParser.parse(body, code)
        }
    }
}
