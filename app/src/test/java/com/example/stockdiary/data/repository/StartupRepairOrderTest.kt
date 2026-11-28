package com.example.stockdiary.data.repository

import com.example.stockdiary.database.Asset
import com.example.stockdiary.database.AssetType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 启动一次性修复的顺序与端到端行为。
 *
 * 三个纯函数各自都是对的，但调用顺序决定老库里「纯数字转债」能否收敛：
 * 先跑 CB 会跳过并置守卫，后跑 OTC 才写成 fund_ 形态，下一轮守卫已生效就
 * 永远修不回来。这里把「顺序」与「顺序正确时的结果」一起钉死。
 */
class StartupRepairOrderTest {

    private fun asset(id: Long, symbol: String, name: String, type: AssetType = AssetType.FUND) = Asset(
        id = id,
        name = name,
        type = type,
        symbol = symbol,
        account = "默认",
        balance = 1.0
    )

    private fun applyOtc(assets: List<Asset>): List<Asset> {
        val updates = computeOtcSymbolRepairs(assets).updates
        return assets.map { updates[it.id]?.let { fix -> it.copy(symbol = fix.symbol, type = fix.type) } ?: it }
    }

    private fun applyCbSymbol(assets: List<Asset>): List<Asset> {
        val updates = computeConvertibleBondSymbolRepairs(assets).updates
        return assets.map { updates[it.id]?.let { fix -> it.copy(symbol = fix.symbol, type = fix.type) } ?: it }
    }

    private fun applyCbType(assets: List<Asset>): List<Asset> {
        val updates = computeConvertibleBondTypeRepairs(assets).updates
        return assets.map { updates[it.id]?.let { type -> it.copy(type = type) } ?: it }
    }

    @Test
    fun 启动调用顺序_场外归一先于两项转债修复() {
        // 直接读源码而不是只测纯函数：纯函数组合正确不代表 Application 真的按这个顺序调。
        val source = File("src/main/java/com/example/stockdiary/StockDiaryApplication.kt").readText()
        val otc = source.indexOf("repairOtcSymbolForms()")
        val cbSymbol = source.indexOf("repairConvertibleBondSymbolForms()")
        val cbType = source.indexOf("repairConvertibleBondTypeForms()")
        assertTrue("源码里找不到三处调用", otc >= 0 && cbSymbol >= 0 && cbType >= 0)
        assertTrue("OTC 归一必须在 CB symbol 修复之前", otc < cbSymbol)
        assertTrue("CB symbol 修复必须在 CB type 修复之前", cbSymbol < cbType)
    }

    @Test
    fun 老库纯数字转债_按正确顺序一轮收敛到sz前缀加STOCK() {
        val initial = listOf(asset(1L, "127110", "广核转债"))
        val result = applyCbType(applyCbSymbol(applyOtc(initial))).single()
        assertEquals("sz127110", result.symbol)
        assertEquals(AssetType.STOCK, result.type)
    }

    @Test
    fun 反证_旧顺序会把纯数字转债永久卡在fund形态() {
        val initial = listOf(asset(1L, "127110", "广核转债"))
        val result = applyOtc(applyCbType(applyCbSymbol(initial))).single()
        assertEquals("旧顺序下 CB 先跳过、OTC 后写成 fund_ 形态", "fund_127110", result.symbol)
        assertEquals(AssetType.FUND, result.type)
    }

    @Test
    fun 空分支不置修复守卫_恢复旧备份后才能重跑() {
        // 纯静态断言：六个 repair 的「无需修复」分支不能再写守卫，
        // 否则空库首次启动就把守卫置死，恢复含脏数据的旧备份后全部静默跳过。
        val lines = File("src/main/java/com/example/stockdiary/data/repository/AssetRepository.kt").readLines()
        val emptyBranch = Regex("""if \((plan\.updates|duplicateIds)\.isEmpty\(\)\) \{""")
        var checked = 0
        for (i in lines.indices) {
            if (!emptyBranch.containsMatchIn(lines[i])) continue
            checked++
            val indent = lines[i].takeWhile { it == ' ' }
            var j = i + 1
            while (j < lines.size && lines[j] != indent + "}") {
                assertTrue("空分支不该置守卫：${lines[j].trim()}", !lines[j].contains("putBoolean(KEY_"))
                j++
            }
            assertTrue("空分支大括号未闭合", j < lines.size)
        }
        assertEquals("应有六处空分支", 6, checked)
    }

    @Test
    fun 正确顺序不误伤真场外基金() {
        val initial = listOf(
            asset(1L, "110022", "易方达消费行业股票"),
            asset(2L, "100038", "富国天惠成长混合"),
            asset(3L, "121003", "华夏成长混合")
        )
        val result = applyCbType(applyCbSymbol(applyOtc(initial)))
        assertEquals(listOf("fund_110022", "fund_100038", "fund_121003"), result.map { it.symbol })
        assertTrue(result.all { it.type == AssetType.FUND })
    }
}
