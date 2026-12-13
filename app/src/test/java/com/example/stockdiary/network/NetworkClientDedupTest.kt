package com.example.stockdiary.network

import org.junit.Assert.assertSame
import org.junit.Test

/**
 * 三个字面相同的客户端已合并成一个实例。
 *
 * 新浪/腾讯原本各自 `newBuilder().build()`，但没有任何独立配置；合并后行为不变，
 * 只是少两个 OkHttpClient 对象。这里用引用相等钉住，防止以后又有人复制一份。
 */
class NetworkClientDedupTest {

    @Test
    fun `新浪客户端就是通用客户端实例`() {
        assertSame(NetworkClient.defaultClient, NetworkClient.sinaClient)
    }

    @Test
    fun `腾讯客户端就是通用客户端实例`() {
        assertSame(NetworkClient.defaultClient, NetworkClient.tencentClient)
    }
}
