package com.example.stockdiary.data

import com.example.stockdiary.data.importer.FundSnapshotParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 基金E账户**截图**解析的回归。测试数据取自真实截图（1024×17256 长截图）的逐行转写。
 *
 * 与 [FundEStatementParserTest] 的区别：那条路读的是导出文件，代码是独立一列；
 * 这条走 OCR，要自己从名称后面的括号里抠代码，并且应付四个坑。
 */
class FundSnapshotParserTest {

    /** 截图顶部的噪声：标题、总资产、tab、数据日期 */
    private val noise = listOf(
        "公募基金查询",
        "总资产",
        "人民币",
        "99,731.62",
        "我的账户 添加账户",
        "数据日期：2026年10月08日 筛选",
        "按产品展示 按账户展示"
    )

    // ---------- 卡片三行结构 ----------

    @Test
    fun 标准卡片三行解析出来() {
        val r = FundSnapshotParser.parse(
            noise + listOf(
                "中银如意宝货币A (004502)",
                "持有份额 参考净值 资产情况",
                "10,025.31 1.0000 10,025.31"
            )
        )
        assertEquals(1, r.holdings.size)
        val h = r.holdings[0]
        assertEquals("中银如意宝货币A", h.name)
        assertEquals("fund_004502", h.symbol)
        assertEquals(10025.31, h.quantity, 0.001)
        assertEquals(1.0000, h.nav ?: 0.0, 1e-9)
    }

    @Test
    fun 数据日期被提取出来() {
        val r = FundSnapshotParser.parse(
            noise + listOf(
                "中银如意宝货币A (004502)",
                "持有份额 参考净值 资产情况",
                "10,025.31 1.0000 10,025.31"
            )
        )
        assertEquals("2026年10月08日", r.dataDate)
    }

    @Test
    fun 数据日期是脏月份时不当成数据日期() {
        // 「2026年13月45日」形态合法但日历不存在：OCR 脏数据不能当数据日期展示
        // （与分红除息日同一个坑，见 DividendDateValidator）。持仓照常解析
        val r = FundSnapshotParser.parse(
            listOf("数据日期：2026年13月45日 筛选") + listOf(
                "中银如意宝货币A (004502)",
                "持有份额 参考净值 资产情况",
                "10,025.31 1.0000 10,025.31"
            )
        )
        assertNull(r.dataDate)
        assertEquals(1, r.holdings.size)
        assertNull(r.holdings[0].navDate)
    }

    @Test
    fun 数据日期脏行不占位_后面的真日期仍能认出来() {
        val r = FundSnapshotParser.parse(
            listOf("数据日期：2026年13月45日 筛选", "数据日期：2026年10月08日 筛选") + listOf(
                "中银如意宝货币A (004502)",
                "持有份额 参考净值 资产情况",
                "10,025.31 1.0000 10,025.31"
            )
        )
        assertEquals("2026年10月08日", r.dataDate)
    }

    // ---------- 坑一：括号全角半角混用 ----------

    @Test
    fun 全角括号也要认() {
        val r = FundSnapshotParser.parse(
            noise + listOf(
                "汇添富货币市场基金A（519518）",
                "持有份额 参考净值 资产情况",
                "189.37 1.1093 210.07"
            )
        )
        assertEquals("fund_519518", r.holdings[0].symbol)
        assertEquals("汇添富货币市场基金A", r.holdings[0].name)
    }

    // ---------- 坑二：名称里自带的 (LOF) 不是代码 ----------

    @Test
    fun 名称里的LOF括号不能被当成代码() {
        // 「兴全商业模式优选混合型证券投资基金(LOF)」——括号里是字母不是数字，
        // 若按「括号里有什么」判定，这里会读出一个不存在的代码
        val r = FundSnapshotParser.parse(
            noise + listOf(
                "兴全商业模式优选混合型证券投资基金(LOF)",
                "(163415)",
                "持有份额 参考净值 资产情况",
                "84.75 4.7090 399.09"
            )
        )
        assertEquals(1, r.holdings.size)
        assertEquals("fund_163415", r.holdings[0].symbol)
        assertEquals(84.75, r.holdings[0].quantity, 0.001)
        assertEquals(4.7090, r.holdings[0].nav ?: 0.0, 1e-9)
    }

    // ---------- 坑三：长名称换行，代码单独成段 ----------

    @Test
    fun 长名称换行后代码单独一行也要配对() {
        val r = FundSnapshotParser.parse(
            noise + listOf(
                "易方达稳健收益债券型证券投资基金B类",
                "(110008)",
                "持有份额 参考净值 资产情况",
                "40.16 1.4184 56.96"
            )
        )
        assertEquals(1, r.holdings.size)
        assertEquals("易方达稳健收益债券型证券投资基金B类", r.holdings[0].name)
        assertEquals("fund_110008", r.holdings[0].symbol)
        assertTrue(r.incomplete.isEmpty())
    }

    // ---------- 坑四：千分位与小数位 ----------

    @Test
    fun 千分位份额与四位小数净值() {
        val r = FundSnapshotParser.parse(
            noise + listOf(
                "中银如意宝货币A (004502)",
                "持有份额 参考净值 资产情况",
                "10,025.31 1.0000 10,025.31"
            )
        )
        assertEquals(10025.31, r.holdings[0].quantity, 0.001)
        // 净值 4 位：按 2 位显示会看不出差别，而「净值一模一样」
        // 恰恰是判断有没有读错列的最直接依据
        assertEquals(1.0000, r.holdings[0].nav ?: 0.0, 1e-9)
    }

    // ---------- 噪声 ----------

    @Test
    fun 总资产与tab名不能被当成持仓() {
        val r = FundSnapshotParser.parse(
            noise + listOf(
                "中银如意宝货币A (004502)",
                "持有份额 参考净值 资产情况",
                "10,025.31 1.0000 10,025.31"
            )
        )
        assertEquals(1, r.holdings.size)
        assertTrue(r.incomplete.isEmpty())
    }

    // ---------- 多个卡片 ----------

    @Test
    fun 多张卡片各自结算() {
        val r = FundSnapshotParser.parse(
            noise + listOf(
                "中银如意宝货币A (004502)",
                "持有份额 参考净值 资产情况",
                "10,025.31 1.0000 10,025.31",
                "招商招利宝货币A (003537)",
                "持有份额 参考净值 资产情况",
                "10,020.68 1.0000 10,020.68",
                "富国信用债债券A/B (000191)",
                "持有份额 参考净值 资产情况",
                "94.04 1.3627 128.15"
            )
        )
        assertEquals(3, r.holdings.size)
        assertEquals(
            listOf("fund_004502", "fund_003537", "fund_000191"),
            r.holdings.map { it.symbol }
        )
        assertTrue(r.incomplete.isEmpty())
    }

    // ---------- 勾稽校验：份额 × 净值 ≈ 资产情况 ----------

    @Test
    fun 勾稽对得上时不标可疑() {
        // 189.37 × 1.1093 = 210.068 → 截图给 210.07，四舍五入的正常误差
        val r = parseSingle("189.37 1.1093 210.07")
        assertEquals(1, r.holdings.size)
        assertTrue(r.suspicious.isEmpty())
    }

    @Test
    fun 勾稽超容差时标可疑但保留该行() {
        // 前两列读对、第三列错位：189.37 × 1.1093 = 210.07，而截图读到 120.07（差 42%）。
        // 这种行**必须保留**：解析是成功的，可疑的只是数字，用户可能真有特殊份额。
        val r = parseSingle("189.37 1.1093 120.07")
        assertEquals("超容差也必须保留这条，只是标记", 1, r.holdings.size)
        assertEquals(listOf("189.37 1.1093 120.07"), r.suspicious)
        assertTrue("勾稽失败不该进 incomplete（处置是核对不是重裁）", r.incomplete.isEmpty())
    }

    @Test
    fun 勾稽容差边界_恰好百分之一内通过_超过则可疑() {
        // 份额 100、净值 1，资产 100 → 差 1% 恰好等于容差，按 <= 判为通过
        assertTrue(FundSnapshotParser.valuationMatches(100.0, 1.0, 101.0))
        // 差 1.01% 已超容差
        assertTrue(!FundSnapshotParser.valuationMatches(100.0, 1.0, 101.01))
    }

    @Test
    fun 勾稽校验_极小份额不会因除零被误判() {
        // 0.01 × 0.0001 = 1e-6，分母取 max(expected, 0.01) 后 0.005 元的差额仍是 50%，
        // 但绝不允许出现 NaN/Infinity 这种「永远判失败」的形态
        assertTrue(FundSnapshotParser.valuationMatches(0.01, 0.0001, 0.000001))
        assertTrue(!FundSnapshotParser.valuationMatches(0.01, 0.0001, 0.5))
    }

    @Test
    fun 数值行不是三个数时整行跳过_既不进holdings也不进suspicious() {
        // 刻意「宁可放过别硬猜」：少一个数就无从勾稽，也不该把残行报成可疑
        val r = FundSnapshotParser.parse(
            noise + listOf(
                "中银如意宝货币A (004502)",
                "持有份额 参考净值 资产情况",
                "10,025.31 1.0000"
            )
        )
        assertTrue(r.holdings.isEmpty())
        assertTrue(r.suspicious.isEmpty())
        assertTrue(r.incomplete.isEmpty())
    }

    private fun parseSingle(valueLine: String) = FundSnapshotParser.parse(
        noise + listOf(
            "汇添富货币市场基金A（519518）",
            "持有份额 参考净值 资产情况",
            valueLine
        )
    )

    // ---------- 辅助函数 ----------

    @Test
    fun 独立代码行的判定() {
        assertTrue(FundSnapshotParser.looksLikeStandaloneCode("(163415)"))
        assertTrue(FundSnapshotParser.looksLikeStandaloneCode("（163415）"))
        assertTrue(!FundSnapshotParser.looksLikeStandaloneCode("兴全商业模式优选混合型证券投资基金(LOF)"))
    }

    @Test
    fun 空输入不炸() {
        val r = FundSnapshotParser.parse(emptyList())
        assertTrue(r.holdings.isEmpty())
        assertNull(r.dataDate)
    }
}
