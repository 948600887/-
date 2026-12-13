package com.example.stockdiary.data.price

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import com.example.stockdiary.data.importer.commitSync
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

    private val prefs: SharedPreferences = try {
        encryptedPrefsProvider(appContext)
    } catch (e: Exception) {
        AppLogger.w("妙想密钥加密存储不可用，回退明文 SharedPreferences", TAG)
        appContext.getSharedPreferences(PREFS_NAME_PLAINTEXT, Context.MODE_PRIVATE)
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
