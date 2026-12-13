package com.example.stockdiary.data.dividend

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import com.example.stockdiary.data.importer.commitSync
import com.example.stockdiary.utils.AppLogger

/** 扶摇 API Key 在 SharedPreferences 里的键。 */
internal const val KEY_FUYAO_API_KEY = "api_key"

private const val PREFS_NAME_ENCRYPTED = "fuyao_api_enc"
private const val PREFS_NAME_PLAINTEXT = "fuyao_api"
private const val MASTER_KEY_ALIAS = "fuyao_master_key"
private const val TAG = "FuyaoCredentials"

private fun createEncryptedPrefs(context: Context): SharedPreferences =
    EncryptedSharedPreferences.create(
        PREFS_NAME_ENCRYPTED,
        MASTER_KEY_ALIAS,
        context,
        EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
        EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
    )

/**
 * 同花顺扶摇 API Key 的本地存储。
 *
 * ## 为什么只在「已配置」时才参与分红链
 *
 * 扶摇是可选的补充源（没有累计净值，不能做净值对账；已知还存在整只基金缺失）。
 * 用户没配 Key 时它必须**完全不出现**：不请求、不计入源统计、不喂熔断、不弹提示。
 * 因此仓库层只通过 [hasApiKey] 判断是否进入这一顺位。
 *
 * ## 形状照 [com.example.stockdiary.data.importer.BinanceCredentialsManager]
 *
 * - 优先 [EncryptedSharedPreferences]（Keystore + AES-256），Keystore 不可用时退回普通
 *   SharedPreferences，**绝不因密钥存储不可用而让分红链崩掉**。
 * - 同步 commit 落盘，返回值告诉调用方是否真的写盘成功。
 * - 密钥绝不进日志/异常信息。
 */
class FuyaoCredentialsManager private constructor(
    context: Context,
    private val encryptedPrefsProvider: (Context) -> SharedPreferences = ::createEncryptedPrefs
) {

    private val appContext = context.applicationContext

    private val prefs: SharedPreferences = try {
        encryptedPrefsProvider(appContext)
    } catch (e: Exception) {
        // 与币安同款兜底：Keystore 不可用就退回明文，功能可用性优先。
        // 只记「回退」这件事，不记任何密钥内容。
        AppLogger.w("扶摇密钥加密存储不可用，回退明文 SharedPreferences", TAG)
        appContext.getSharedPreferences(PREFS_NAME_PLAINTEXT, Context.MODE_PRIVATE)
    }

    /** 用户是否配置过 Key（空白串按未配置处理）。 */
    fun hasApiKey(): Boolean = loadApiKey() != null

    /** 读取 Key；未配置/空白返回 null。调用方不得把它写进日志。 */
    fun loadApiKey(): String? = prefs.getString(KEY_FUYAO_API_KEY, null)
        ?.trim()
        ?.takeIf { it.isNotEmpty() }

    /** 保存 Key（同步落盘）。返回是否真的写盘成功。 */
    fun saveApiKey(apiKey: String): Boolean {
        val trimmed = apiKey.trim()
        if (trimmed.isEmpty()) return clearApiKey()
        return commitSync(prefs.edit().putString(KEY_FUYAO_API_KEY, trimmed))
    }

    /** 清除 Key（同步落盘）。返回是否真的写盘成功。 */
    fun clearApiKey(): Boolean = commitSync(prefs.edit().remove(KEY_FUYAO_API_KEY))

    companion object {
        @Volatile
        private var instance: FuyaoCredentialsManager? = null

        fun getInstance(context: Context): FuyaoCredentialsManager {
            return instance ?: synchronized(this) {
                instance ?: FuyaoCredentialsManager(context.applicationContext).also { instance = it }
            }
        }

        /** 单测注入替身用；生产路径不得调用。 */
        internal fun createForTest(
            context: Context,
            encryptedPrefsProvider: (Context) -> SharedPreferences
        ): FuyaoCredentialsManager =
            FuyaoCredentialsManager(context.applicationContext, encryptedPrefsProvider)
    }
}
