package com.example.stockdiary.utils

import org.junit.Assert.assertEquals
import org.junit.Test

class ApiKeyMaskTest {

    @Test
    fun `长Key按示例格式保留前8后3`() {
        assertEquals("sk-fuyao…WXb", maskApiKey("sk-fuyao-123456789WXb"))
    }

    @Test
    fun `中等长度Key保留前4后2`() {
        assertEquals("abcd…yz", maskApiKey("abcdefghyz"))
    }

    @Test
    fun `短Key全部掩掉_避免拼出接近完整的Key`() {
        assertEquals("••••••", maskApiKey("abc123"))
    }

    @Test
    fun `空白输入返回空串_供UI显示未配置`() {
        assertEquals("", maskApiKey(""))
        assertEquals("", maskApiKey("   "))
    }

    @Test
    fun `前后空格不影响掩码`() {
        assertEquals("sk-fuyao…WXb", maskApiKey("  sk-fuyao-123456789WXb  "))
    }

    @Test
    fun `12到15位Key不再露出11位`() {
        // 12 位若按旧规则前8后3 会露出 11/12 个字符，等于只遮 1 位
        assertEquals("abcd…kl", maskApiKey("abcdefghijkl"))
        assertEquals("abcd…no", maskApiKey("abcdefghijklmno"))
        // 16 位起仍保留前 8 后 3
        assertEquals("abcdefgh…nop", maskApiKey("abcdefghijklmnop"))
    }
}
