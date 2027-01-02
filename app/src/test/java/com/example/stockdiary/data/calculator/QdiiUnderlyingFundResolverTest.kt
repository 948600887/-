package com.example.stockdiary.data.calculator

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class QdiiUnderlyingFundResolverTest {

    @Test
    fun `首批核验的三只境内ETF能解析出基金代码`() {
        assertEquals("159995", QdiiUnderlyingFundResolver.domesticFundCode("华夏国证半导体芯片ETF"))
        assertEquals("159560", QdiiUnderlyingFundResolver.domesticFundCode("景顺长城中证芯片产业ETF"))
        assertEquals("512760", QdiiUnderlyingFundResolver.domesticFundCode("国泰CES半导体芯片行业ETF"))
        // 013402 季报「华夏恒生科技ETF（QDII）」→ 目标基金主代码 513180
        assertEquals("513180", QdiiUnderlyingFundResolver.domesticFundCode("华夏恒生科技ETF（QDII）"))
    }

    @Test
    fun `空白与括号大小写规范化后仍命中`() {
        assertEquals("159995", QdiiUnderlyingFundResolver.domesticFundCode(" 华夏国证半导体芯片 ETF "))
        assertEquals("512760", QdiiUnderlyingFundResolver.domesticFundCode("国泰CES半导体芯片行业etf"))
        assertEquals("513180", QdiiUnderlyingFundResolver.domesticFundCode(" 华夏恒生科技etf(qdii) "))
    }

    @Test
    fun `海外基金与未收录名称不做模糊匹配`() {
        assertNull(QdiiUnderlyingFundResolver.domesticFundCode("ARK Innovation ETF"))
        assertNull(QdiiUnderlyingFundResolver.domesticFundCode("Invesco QQQ Trust Series 1"))
        assertNull(QdiiUnderlyingFundResolver.domesticFundCode("华夏国证半导体芯片ETF联接A"))
        assertNull(QdiiUnderlyingFundResolver.domesticFundCode(""))
    }
}
