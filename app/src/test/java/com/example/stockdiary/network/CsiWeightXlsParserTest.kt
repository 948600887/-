package com.example.stockdiary.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 中证权重 `.xls` 的最小 BIFF8 解析（2026-12-19 阶段 3）。
 *
 * 用例直接吃**真实文件**：`app/src/test/resources/csi/000300closeweight.xls` 是从
 * `oss-ch.csindex.com.cn/.../closeweight/000300closeweight.xls` 下下来的原样快照
 * （72,192 字节，权重日期 20261130，300 只成分券）。用真文件而不是自造字节流，
 * 是因为这里最容易错的正是真实文件的两个特征：
 * 1. 2710 个共享字符串跨 1 个 SST + 2 个 CONTINUE，**字符串会跨记录截断**；
 * 2. 权重列是 BIFF8 NUMBER（8 字节双精度），代码列是 LABELSST（字符串表索引）。
 *
 * 解析失败时本模块的契约是**返回 null 而不是抛异常**：阶段 3 只做权重对账、
 * 只提示不覆盖，拿不到就当没有提示，绝不能把穿透页拖挂。
 */
class CsiWeightXlsParserTest {

    @Test
    fun `真实权重文件_300只成分券与权重合计`() {
        val bytes = javaClass.classLoader!!.getResourceAsStream("csi/000300closeweight.xls")!!
            .use { it.readBytes() }

        val table = CsiWeightXlsParser.parse(bytes)

        assertNotNull(table)
        table!!
        assertEquals("000300", table.indexCode)
        assertEquals("沪深300", table.indexName)
        assertEquals("20261130", table.weightDate)
        assertEquals(300, table.constituents.size)
        assertEquals(0.506, table.constituents["000001"]!!, 0.0005)
        assertTrue(table.constituents.containsKey("600519"))
        // 权重合计应接近 100%（单只四舍五入到 0.001，整体留 0.5 个点的余量）
        assertEquals(100.0, table.constituents.values.sum(), 0.5)
    }

    @Test
    fun `非xls字节返回null而不是抛异常`() {
        assertEquals(null, CsiWeightXlsParser.parse("not an xls".toByteArray()))
        assertEquals(null, CsiWeightXlsParser.parse(ByteArray(0)))
    }
}
