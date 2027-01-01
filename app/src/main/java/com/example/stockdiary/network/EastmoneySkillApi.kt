package com.example.stockdiary.network

import com.example.stockdiary.BuildConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import com.example.stockdiary.common.Result as AppResult
import com.example.stockdiary.common.Timeouts
import com.example.stockdiary.utils.AppLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive

object EastmoneySkillApi {
    
    private const val TAG = "EastmoneySkillApi"
    private const val BASE_URL = "https://mkapi2.dgcfs.com/finskillshub/api/claw/"
    // ⚠️ 安全提示：此 Key 在编译期注入 BuildConfig，会随 APK 一同分发，逆向即可提取、冒用开发者配额。
    // 真正的根治方案是改为「App 调用自家后端、由服务端持钥代理转发」——纯客户端无法消除该暴露面。
    // 这里保留运行时可覆盖（var），便于后续接入远端配置下发；当前为空时 [isApiKeyConfigured] 自动移出候选源。
    internal var apiKey: String = BuildConfig.EASTMONEY_SKILL_API_KEY

    /**
     * 用户在设置页填写的覆盖 Key（进程内镜像）。
     *
     * 为空时 [effectiveApiKey] 回落到 [apiKey]（BuildConfig 注入值），所以**未配置用户的
     * 行为一字不变**；配置后优先使用用户 Key。启动时由 `StockDiaryApplication` 从
     * [com.example.stockdiary.data.price.SkillCredentialsManager] 读回。
     */
    @Volatile
    internal var userApiKey: String = ""

    /** 实际用于请求的 Key：用户覆盖优先，空则回落 BuildConfig。 */
    fun effectiveApiKey(): String = userApiKey.ifEmpty { apiKey }

    /** 设置页保存/清除后同步进程内镜像；传 null 或空串即回落 BuildConfig。 */
    fun applyUserApiKey(apiKey: String?) {
        userApiKey = apiKey?.trim().orEmpty()
    }

    /**
     * 启动时后台加载用户 Key 的就绪闸门。
     *
     * 2027-01-02：`EncryptedSharedPreferences.create()` 会触发 Keystore 初始化，原先在
     * `Application.onCreate` 主线程同步执行；现改为后台协程加载，所有首次取价/候选链入口
     * 通过 [awaitUserApiKeyLoaded] 等它完成，保证「第一次取价前 key 已应用」的时序不变。
     * 单测不启动 Application 时该闸门为 null，等待立即返回。
     */
    @Volatile
    private var userApiKeyLoadGate: CompletableDeferred<Unit>? = null

    fun startUserApiKeyLoad(scope: CoroutineScope, loader: () -> String?) {
        val gate = CompletableDeferred<Unit>()
        userApiKeyLoadGate = gate
        scope.launch(Dispatchers.IO) {
            try {
                applyUserApiKey(loader())
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLogger.w("加载妙想用户 Key 失败: ${e.message}", TAG)
            } finally {
                gate.complete(Unit)
            }
        }.invokeOnCompletion { cause ->
            if (cause != null) gate.complete(Unit)
        }
    }

    internal suspend fun awaitUserApiKeyLoaded() {
        userApiKeyLoadGate?.await()
    }

    internal var client: OkHttpClient = NetworkClient.defaultClient.newBuilder()
        .connectTimeout(Timeouts.CONNECT_MS.toLong(), TimeUnit.MILLISECONDS)
        .readTimeout(Timeouts.READ_MS.toLong(), TimeUnit.MILLISECONDS)
        .writeTimeout(Timeouts.WRITE_MS.toLong(), TimeUnit.MILLISECONDS)
        .build()

    /**
     * 进程级主机退避窗口（毫秒时间戳）。
     *
     * 弱网下每只股票各自走 StockDataManager → [NetworkRetryHelper] 的 3 次重试，
     * 请求会短时间堆叠成雪崩；一旦命中限流(403/429)/超时/连接失败，在此时间戳之前，
     * [SkillDataSource.getStockData] 直接短路返回、不再向该主机发请求、也不再触发重试——
     * 既避免重复猛打同一个被限流/超时主机，也避免连续 3 次失败后整源被禁用 30 分钟、
     * 把流量一股脑甩给 Sina/Tencent 放大另一源的请求。退避时长与 FundDividendApiService
     * 同量级（60s）。这是防御性的：不改 Skill 默认首选源优先级，也不动 StockDataManager
     * 既有的「3 次失败禁 30 分钟」逻辑。
     */
    @Volatile
    internal var skillHostBlockedUntil: Long = 0L

    /** 主机退避时长：60s，覆盖绝大多数限流/超时窗口，与 FundDividendApiService.RATE_LIMIT_BACKOFF_MS 同量级 */
    private const val SKILL_BACKOFF_MS = 60_000L

    /** 退避窗口内返回 true —— 调用方应短路、不再向该主机发请求 */
    fun isSkillHostBlocked(): Boolean = System.currentTimeMillis() < skillHostBlockedUntil

    /**
     * 测试专用复位：清掉进程级主机退避窗口。
     *
     * ## 为什么必须有（体检第 9 条）
     *
     * [EastmoneySkillApi] 是 `object`，`skillHostBlockedUntil` 是**真正的进程级**状态：
     * 一条用例（如「命中 403 触发退避」）把它置位后，同一 JVM 里**所有后续用例**都会在
     * 顶部短路、零网络直接失败，只能靠进程重启恢复。同族 8 处都有
     * `resetForTesting()`（`BinanceHostGate:175`、`SourceCircuitBreaker:116`、
     * `StockDataManager:772`、`FundAPI:1088,1156`、`FundDividendApiService:279`），
     * 这里照抄同一命名与 `internal` 可见性，让 `@After` 有一处明确入口可调
     * （此前 `EastmoneySkillApiBackoffTest` 是直接赋值 `skillHostBlockedUntil = 0L`，
     * 能用但把复位口径散在用例里）。
     *
     * 只复位窗口时间戳，**不动退避时长**（[SKILL_BACKOFF_MS]）与 [isSkillHostBlocked] 的判定。
     */
    internal fun resetForTesting() {
        skillHostBlockedUntil = 0L
        userApiKeyLoadGate = null
        HostTrafficGate.resetHostForTesting(HostTrafficGate.HOST_EM_SKILL)
    }

    /**
     * 是否已配置 API Key。
     *
     * 供 [com.example.stockdiary.data.price.StockDataManager] 在组候选源时判断：未配置则把妙想
     * 移出候选链，避免每次刷新都白试一遍、还计入源级禁用计数（[executeApi] 对空 Key 直接返回
     * 「未配置东方财富 Skill API Key」）。用户**显式**选中妙想时不静默移除，由调用方另行处理。
     */
    fun isApiKeyConfigured(): Boolean = effectiveApiKey().isNotEmpty()

    /** 标记主机进入退避：置退避窗口结束时间戳 */
    private fun markSkillHostBlocked() {
        skillHostBlockedUntil = System.currentTimeMillis() + SKILL_BACKOFF_MS
    }
    
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()
    
    private suspend fun executeApi(endpoint: String, query: String): AppResult<String> = withContext(Dispatchers.IO) {
        awaitUserApiKeyLoaded()
        val key = effectiveApiKey()
        if (key.isEmpty()) {
            return@withContext AppResult.Error(Exception("未配置东方财富 Skill API Key"))
        }
        if (isSkillHostBlocked() || HostTrafficGate.isBlocked(HostTrafficGate.HOST_EM_SKILL)) {
            return@withContext AppResult.Error(Exception("妙想Skill主机退避中"))
        }
        try {
            HostTrafficGate.acquire(HostTrafficGate.HOST_EM_SKILL, TrafficPriority.BACKGROUND)
            val json = JSONObject().put("toolQuery", query).toString()
            val request = Request.Builder()
                .url("${BASE_URL}$endpoint")
                .post(json.toRequestBody(jsonMediaType))
                .addHeader("Content-Type", "application/json")
                .addHeader("apikey", key)
                .build()
            client.newCall(request).awaitResponse(Timeouts.REQUEST_HARD_DEADLINE_MS).use { response ->
                if (response.isSuccessful) {
                    AppResult.Success(response.body?.string() ?: "")
                } else {
                    // 限流（403/429）：标记主机退避并直接失败，绝不再对同一个被限流主机补刀重试
                    if (response.code == 403 || response.code == 429) {
                        AppLogger.w("妙想Skill限流（${response.code}），本周期进程级退避", TAG)
                        markSkillHostBlocked()
                        HostTrafficGate.markThrottled(
                            HostTrafficGate.HOST_EM_SKILL,
                            "skill:$endpoint",
                            response.code
                        )
                    }
                    AppResult.Error(Exception("请求失败: ${response.code}"))
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.e("API请求失败: ${e.message}", e, TAG)
            // 取消时 OkHttp 也抛 IOException("Canceled")：那不是主机故障，不能因此把 Skill 源
            // 退回 60s（同 UnifiedPriceService 的 isCancellationArtifact 守卫）。
            val cancellationArtifact =
                !currentCoroutineContext().isActive || isCancellationArtifact(e)
            // 超时/连接类失败（弱网典型）：标记主机退避，避免 StockDataManager 的 3 次重试
            // 让每个标的都去猛打同一个已经超时/不可达的主机，请求量瞬间堆叠成雪崩。
            if (!cancellationArtifact &&
                (e is ConnectException || e is SocketTimeoutException ||
                    e is UnknownHostException || e is IOException)
            ) {
                AppLogger.w("妙想Skill网络异常（${e.javaClass.simpleName}），本周期进程级退避", TAG)
                markSkillHostBlocked()
            }
            AppResult.Error(e)
        }
    }
    
    suspend fun queryStock(query: String): AppResult<String> = executeApi("query", query)
    
    suspend fun searchNews(keyword: String): AppResult<String> = executeApi("news-search", keyword)
    
    suspend fun stockScreen(condition: String): AppResult<String> = executeApi("stock-screen", condition)
    
    suspend fun manageWatchlist(action: String, stockCode: String): AppResult<String> =
        executeApi("watchlist", "$action $stockCode")
    
    suspend fun managePortfolio(action: String, details: String): AppResult<String> =
        executeApi("portfolio", "$action $details")
}
