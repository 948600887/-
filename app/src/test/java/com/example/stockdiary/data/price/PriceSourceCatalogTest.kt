package com.example.stockdiary.data.price

import com.example.stockdiary.common.ApiManager
import com.example.stockdiary.network.EastmoneySkillApi
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 候选链唯一配置表。
 *
 * 这里钉的是「三处读同一份顺序」的前提：逐标的、批量、体检都调用
 * [PriceSourceCatalog.configuredStockSources] / [PriceSourceCatalog.preferredBatchStockSource]，
 * 不再各自维护一份 list。
 */
class PriceSourceCatalogTest {

    @After
    fun tearDown() {
        EastmoneySkillApi.apiKey = ""
    }

    @Test
    fun `未配置妙想Key_候选链为新浪腾讯`() {
        EastmoneySkillApi.apiKey = ""
        assertEquals(
            listOf(ApiManager.API_SINA, ApiManager.API_TENCENT),
            PriceSourceCatalog.candidateSourceNames()
        )
    }

    @Test
    fun `配置妙想Key_候选链自动置首`() {
        EastmoneySkillApi.apiKey = "test-key"
        assertEquals(
            listOf(ApiManager.API_SKILL, ApiManager.API_SINA, ApiManager.API_TENCENT),
            PriceSourceCatalog.candidateSourceNames()
        )
    }

    @Test
    fun `批量源只挑支持批量的已配置源_当前恒为新浪`() {
        EastmoneySkillApi.apiKey = "test-key"
        // 妙想虽在逐标的链首位，但只有逐只接口，不能拿来当批量源。
        assertEquals(ApiManager.API_SINA, PriceSourceCatalog.preferredBatchStockSource()?.apiName)

        EastmoneySkillApi.apiKey = ""
        assertEquals(ApiManager.API_SINA, PriceSourceCatalog.preferredBatchStockSource()?.apiName)
    }
}
