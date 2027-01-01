package com.example.stockdiary.data.price

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import com.example.stockdiary.common.commitSync
import com.example.stockdiary.network.EastmoneySkillApi
import com.example.stockdiary.utils.AppLogger

/** 妙想 Skill 用户覆盖 Key 在 SharedPreferences 里的键。 */
internal const val KEY_SKILL_USER_API_KEY = "api_key"

private const val PREFS_NAME_ENCRYPTED = "skill_api_enc"
private const val PREFS_NAME_PLAINTEXT = "skill_api"
private const val MASTER_KEY_ALIAS = "skill_master_key"
private const val TAG = "SkillCredentials"

private fun createEncryptedPrefs(context: Context): SharedPreferences =
    EncryptedSharedPreferences.create(
        PREFS_NAME_ENCRYPTED,
        MASTER_KEY_ALIAS,
        context,
        EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
        EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
    )

/**
 * 妙想 Skill 的**用户覆盖 Key**（可选）。
 *
 * ## 优先级
 *
 * 用户填了就用用户的；没填（或清除后）回落到 `BuildConfig.EASTMONEY_SKILL_API_KEY`。
 * 现有「未配置用户」的行为必须一字不变：他们的 `apiKey` 仍是构建注入值，候选链、
 * 体检与退避逻辑都不受影响。
 *
 * ## 存储
 *
 * 与扶摇/币安同款：优先 EncryptedSharedPreferences，Keystore 不可用退回普通
 * SharedPreferences；同步 commit；密钥绝不进日志。
 */
class SkillCredentialsManager private constructor(
    context: Context,
    private val encryptedPrefsProvider: (Context) -> SharedPreferences = ::createEncryptedPrefs
) {

    private val appContext = context.applicationContext

    /**
     * 懒加载加密偏好：构造本类时不再触发 `EncryptedSharedPreferences.create()`（Keystore 初始化），
     * 首次真正读写 Key 时才打开；启动路径由后台协程首次触发，不再占用主线程。
     */
    private val prefs: SharedPreferences by lazy {
        try {
            encryptedPrefsProvider(appContext)
        } catch (e: Exception) {
            AppLogger.w("妙想密钥加密存储不可用，回退明文 SharedPreferences", TAG)
            appContext.getSharedPreferences(PREFS_NAME_PLAINTEXT, Context.MODE_PRIVATE)
        }
    }

    /** 用户是否配置了覆盖 Key（空白串按未配置处理）。 */
    fun hasUserApiKey(): Boolean = loadApiKey() != null

    /** 读取用户覆盖 Key；未配置返回 null。 */
    fun loadApiKey(): String? = prefs.getString(KEY_SKILL_USER_API_KEY, null)
        ?.trim()
        ?.takeIf { it.isNotEmpty() }

    /** 保存用户覆盖 Key（空串等价于清除）。返回是否真的写盘成功。 */
    fun saveApiKey(apiKey: String): Boolean {
        val trimmed = apiKey.trim()
        if (trimmed.isEmpty()) return clearApiKey()
        return commitSync(prefs.edit().putString(KEY_SKILL_USER_API_KEY, trimmed))
    }

    /** 清除用户覆盖 Key（随后回落到 BuildConfig）。返回是否真的写盘成功。 */
    fun clearApiKey(): Boolean = commitSync(prefs.edit().remove(KEY_SKILL_USER_API_KEY))

    /**
     * 把磁盘上的用户 Key 同步到 `EastmoneySkillApi` 的进程内镜像
     * （审计 P2-4b：保存/清除 Key 后由设置页调用）。用户优先，未配置回落 BuildConfig。
     */
    fun syncApiKeyToRuntime() {
        EastmoneySkillApi.applyUserApiKey(loadApiKey())
    }

    /**
     * 复位进程内镜像为「未配置」状态（审计 P2-4b）：磁盘 Key 已随「清除所有数据」
     * 一并清掉时调用，回落到 BuildConfig 注入值。
     */
    fun resetApiKeyToRuntime() {
        EastmoneySkillApi.applyUserApiKey(null)
    }

    /** 内置 Key（BuildConfig 注入值）是否已配置；只用于设置页展示，完整 Key 永不外泄。 */
    fun hasBuiltInApiKey(): Boolean = EastmoneySkillApi.apiKey.isNotEmpty()

    companion object {
        @Volatile
        private var instance: SkillCredentialsManager? = null

        fun getInstance(context: Context): SkillCredentialsManager {
            return instance ?: synchronized(this) {
                instance ?: SkillCredentialsManager(context.applicationContext).also { instance = it }
            }
        }

        /** 单测注入替身用；生产路径不得调用。 */
        internal fun createForTest(
            context: Context,
            encryptedPrefsProvider: (Context) -> SharedPreferences
        ): SkillCredentialsManager =
            SkillCredentialsManager(context.applicationContext, encryptedPrefsProvider)
    }
}
