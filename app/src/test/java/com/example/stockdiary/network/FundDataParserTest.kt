package com.example.stockdiary.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * FundDataParser.parseNawData 的回归测试。
 *
 * 重点钉死「货币基金（货币基金）不再被误丢弃」这一修复：
 * 货币基金没有 Data_netWorthTrend，只有 Data_millionCopiesIncome，
 * 其单位净值恒为 1.0000。修复前 parseNawData 找不到走势数组会返回
 * NawData()（naw=0.0），随后被 FundAPI 的 `naw <= 0.0` 判定为无效而丢弃。
 */
class FundDataParserTest {

    @Test
    fun 货币基金无Data_netWorthTrend_返回单位净值1_0() {
        val fake = """var Data_millionCopiesIncome = [[1700000000000,1.0113]];"""
        val result = FundDataParser.parseNawData(fake)
        assertEquals(1.0, result.naw, 0.0001)
        // 货币基金同时解析出每万份收益（最后一个数据点的第二个值）
        assertEquals(1.0113, result.millionCopiesIncome!!, 0.0001)
    }

    @Test
    fun 普通基金_每万份收益为null() {
        val fake = """var Data_netWorthTrend = [{"x":1700000000000,"y":2.345,"equityReturn":1.2}];"""
        assertNull(FundDataParser.parseNawData(fake).millionCopiesIncome)
    }

    @Test
    fun 普通基金_仍按Data_netWorthTrend取最后一条() {
        val fake = """var Data_netWorthTrend = [{"x":1700000000000,"y":2.345,"equityReturn":1.2}];"""
        assertEquals(2.345, FundDataParser.parseNawData(fake).naw, 0.0001)
    }

    @Test
    fun 既无走势也无万份收益_返回0_0() {
        val fake = """var fS_name = "测试";"""
        assertEquals(0.0, FundDataParser.parseNawData(fake).naw, 0.0001)
    }

    @Test
    fun 末条equityReturn为null时仍取末条而不是回退到上一条() {
        val fake = """var Data_netWorthTrend = [{"x":1700000000000,"y":2.345,"equityReturn":1.2},{"x":1700086400000,"y":2.400,"equityReturn":null}];"""
        val result = FundDataParser.parseNawData(fake)
        assertEquals("末条净值必须命中，不能回退到上一条", 2.400, result.naw, 0.0001)
        assertNull("null 回报解析为 null", result.equityReturn)
    }

    @Test
    fun 货币基金_万份收益格式异常_超长数字解析成Infinity时按缺失处理() {
        val huge = "9".repeat(400)
        val fake = """var Data_millionCopiesIncome = [[1700000000000,$huge]];"""
        val result = FundDataParser.parseNawData(fake)
        assertEquals("单位净值仍恒为 1.0", 1.0, result.naw, 0.0001)
        assertNull("非有限的万份收益不能落进 FundData", result.millionCopiesIncome)
    }

    @Test
    fun `大量数据点只取最后一条_多行缩进与尾部分号也能解析`() {
        // 2026-12-31 LMK 之后 legacy 解析改成「只摘最后一个对象」，这里钉住多行/缩进/
        // 末尾带空白与分号的真实 JS 形态仍然取到末条，不退回全量正则物化。
        val many = buildString {
            append("var Data_netWorthTrend = [\n")
            repeat(3000) { i ->
                append("  {\"x\":").append(1700000000000L + i * 86_400_000L)
                append(",\"y\":").append(1.0 + i * 0.001)
                append(",\"equityReturn\":0.5},\n")
            }
            append("  {\"x\":1790000000000,\"y\":2.5,\"equityReturn\":-0.2} \n];\nvar fS_name = \"x\";")
        }
        val result = FundDataParser.parseNawData(many)
        assertEquals(2.5, result.naw, 1e-9)
        assertEquals(-0.2, result.equityReturn!!, 1e-9)
        assertEquals("2026-09-21", result.date)
    }

    @Test
    fun 普通基金_净值格式异常_Infinity按解析失败返回0() {
        val huge = "9".repeat(400)
        val fake = """var Data_netWorthTrend = [{"x":1700000000000,"y":$huge,"equityReturn":1.2}];"""
        val result = FundDataParser.parseNawData(fake)
        assertEquals("非有限净值必须按解析失败处理（上层按 <=0 丢弃）", 0.0, result.naw, 0.0001)
    }
}
