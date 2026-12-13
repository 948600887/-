package com.example.stockdiary.data.price

import android.content.Context
import android.content.SharedPreferences
import com.example.stockdiary.network.EastmoneySkillApi
import io.mockk.every
import io.mockk.mockk
import io.mockk.unmockkAll
import io.mockk.verify
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 妙想 Key 的覆盖 / 回落优先级，以及用户 Key 的存取清除。
 *
 * 未配置用户的既有行为必须一字不变：`userApiKey` 为空时 `effectiveApiKey()` 仍返回
 * BuildConfig 注入值（[EastmoneySkillApi.apiKey]）。
 */
class SkillKeyPriorityTest {

    private val originalApiKey = EastmoneySkillApi.apiKey

    @After
    fun tearDown() {
        EastmoneySkillApi.apiKey = originalApiKey
        EastmoneySkillApi.applyUserApiKey(null)
        unmockkAll()
    }

    @Test
    fun `用户Key优先于内置Key`() {
        EastmoneySkillApi.apiKey = "builtin-key"
        EastmoneySkillApi.applyUserApiKey("user-key")

        assertEquals("user-key", EastmoneySkillApi.effectiveApiKey())
        assertTrue(EastmoneySkillApi.isApiKeyConfigured())
    }

    @Test
    fun `清除用户Key后回落到内置Key`() {
        EastmoneySkillApi.apiKey = "builtin-key"
        EastmoneySkillApi.applyUserApiKey("user-key")
        EastmoneySkillApi.applyUserApiKey(null)

        assertEquals("builtin-key", EastmoneySkillApi.effectiveApiKey())
        assertTrue(EastmoneySkillApi.isApiKeyConfigured())
    }

    @Test
    fun `两者都为空时妙想不参与候选链`() {
        EastmoneySkillApi.apiKey = ""
        EastmoneySkillApi.applyUserApiKey("")

        assertEquals("", EastmoneySkillApi.effectiveApiKey())
        assertFalse(EastmoneySkillApi.isApiKeyConfigured())
    }

    @Test
    fun `保存后能读回_清除后返回null`() {
        var stored: String? = null
        val context = mockk<Context>(relaxed = true)
        every { context.applicationContext } returns context
        val prefs = mockk<SharedPreferences>(relaxed = true)
        val editor = mockk<SharedPreferences.Editor>(relaxed = true)
        every { prefs.edit() } returns editor
        every { prefs.getString(KEY_SKILL_USER_API_KEY, null) } answers { stored }
        every { editor.putString(KEY_SKILL_USER_API_KEY, any()) } answers {
            stored = secondArg<String>()
            editor
        }
        every { editor.remove(KEY_SKILL_USER_API_KEY) } answers {
            stored = null
            editor
        }
        every { editor.commit() } returns true

        val manager = SkillCredentialsManager.createForTest(context) { prefs }

        assertTrue(manager.saveApiKey("  sk-user  "))
        assertEquals("sk-user", manager.loadApiKey())

        assertTrue(manager.clearApiKey())
        assertNull(manager.loadApiKey())
        verify(exactly = 2) { editor.commit() }
    }
}
