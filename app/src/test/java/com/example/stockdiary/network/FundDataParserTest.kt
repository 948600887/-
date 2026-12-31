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

    // ---------- LMK 护栏扫尾（2026-12-31）：extractJsVar 线性扫描 ----------
    //
    // 旧实现是 Regex("(\w+)\s*=\s*\"([^\"]+)\"") + findAll().find{组1==varName}：
    // 在 0.5~2MB 的 legacy 文件上每个 `x = "y"` 都要建一个 MatchResult、还要扫两遍。
    // 改成一次 indexOf 线性扫描，语义必须与旧正则逐条对齐（下面每条都是一个语义点）。

    @Test
    fun `extractJsVar_取到指定变量的值`() {
        val js = """var fS_name = "易方达蓝筹";var fS_code = "005827";"""
        assertEquals("易方达蓝筹", FundDataParser.extractJsVar(js, "fS_name"))
        assertEquals("005827", FundDataParser.extractJsVar(js, "fS_code"))
    }

    @Test
    fun `extractJsVar_变量名必须独立_不能切在更长标识符中间`() {
        val js = """var xfS_name = "别人的名字";"""
        assertNull("fS_name 在 xfS_name 里出现的只是后缀，不算独立变量名", FundDataParser.extractJsVar(js, "fS_name"))
    }

    @Test
    fun `extractJsVar_变量名后紧跟单词字符不算`() {
        val js = """var fS_name2 = "二号";"""
        assertNull("fS_name2 不是 fS_name", FundDataParser.extractJsVar(js, "fS_name"))
    }

    @Test
    fun `extractJsVar_空值不算匹配`() {
        val js = """var fS_name = "";var fS_code = "000001";"""
        assertNull("旧正则要求 [^\"]+（非空），空串必须跳过", FundDataParser.extractJsVar(js, "fS_name"))
        assertEquals("后面的同名变量仍能取到", "000001", FundDataParser.extractJsVar(js, "fS_code"))
    }

    @Test
    fun `extractJsVar_等号必须只有一个_比较表达式不算`() {
        val js = """var fS_name == "不是赋值";"""
        assertNull(FundDataParser.extractJsVar(js, "fS_name"))
    }

    @Test
    fun `extractJsVar_值不是字符串时不匹配`() {
        assertNull(FundDataParser.extractJsVar("""var fS_name = 12345;""", "fS_name"))
    }

    @Test
    fun `extractJsVar_取第一个匹配_空白随意`() {
        val js = "var fS_name   =   \"甲\";\nvar fS_name = \"乙\";"
        assertEquals("甲", FundDataParser.extractJsVar(js, "fS_name"))
        assertNull("没有这个变量返回 null", FundDataParser.extractJsVar(js, "fS_nope"))
    }

    // ---------- 尾部对象匹配失败时的兜底（不物化整段数组） ----------

    @Test
    fun `尾部对象不匹配时兜底取数组内最后一个有效数据点`() {
        // 最后一个 {...} 是脏数据（缺 y），尾部单点匹配失败 → 兜底在边界内扫一遍取上一个
        val fake = """var Data_netWorthTrend = [{"x":1700000000000,"y":2.345,"equityReturn":1.2},{"bad":"x"}];"""
        val result = FundDataParser.parseNawData(fake)
        assertEquals(2.345, result.naw, 0.0001)
        assertEquals(1.2, result.equityReturn!!, 0.0001)
    }

    @Test
    fun `兜底只扫数组边界内_数组之后的数据点不算`() {
        val fake = """var Data_netWorthTrend = [{"x":1700000000000,"y":2.345,"equityReturn":1.2},{"bad":1}];""" +
            """var Other = [{"x":1790000000000,"y":999.0,"equityReturn":9.9}];"""
        val result = FundDataParser.parseNawData(fake)
        assertEquals("兜底不得越出 Data_netWorthTrend 的边界", 2.345, result.naw, 0.0001)
    }

    @Test
    fun `货币基金尾部脏对时兜底取最后一对有效收益`() {
        val fake = """var Data_millionCopiesIncome = [[1700000000000,1.0113],[1700086400000,1.0224],["bad"]];"""
        val result = FundDataParser.parseNawData(fake)
        assertEquals(1.0, result.naw, 0.0001)
        assertEquals(1.0224, result.millionCopiesIncome!!, 0.0001)
    }

    @Test
    fun `空走势数组_按没有数据点处理`() {
        // 空数组 `[]` 的边界是 first > last 的空区间：prices 路径返回 NawData()，不能拿去反问货币基金
        assertEquals(0.0, FundDataParser.parseNawData("""var Data_netWorthTrend = [];""").naw, 0.0001)
        val money = FundDataParser.parseNawData("""var Data_millionCopiesIncome = [];""")
        assertEquals("货币基金单位净值恒为 1.0", 1.0, money.naw, 0.0001)
        assertNull("空数组没有万份收益", money.millionCopiesIncome)
    }
}
