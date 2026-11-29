package com.example.stockdiary.data.repository

import com.example.stockdiary.database.Asset
import com.example.stockdiary.database.AssetType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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

    private fun applyFundPrefixType(assets: List<Asset>): List<Asset> {
        val updates = computeFundPrefixTypeRepairs(assets).updates
        return assets.map { updates[it.id]?.let { type -> it.copy(type = type) } ?: it }
    }

    @Test
    fun 启动调用顺序_场外归一先于两项转债修复() {
        // 直接读源码而不是只测纯函数：纯函数组合正确不代表 Application 真的按这个顺序调。
        val source = File("src/main/java/com/example/stockdiary/StockDiaryApplication.kt").readText()
        val otc = source.indexOf("repairOtcSymbolForms()")
        val cbSymbol = source.indexOf("repairConvertibleBondSymbolForms()")
        val cbType = source.indexOf("repairConvertibleBondTypeForms()")
        val fundPrefixType = source.indexOf("repairFundPrefixTypeForms()")
        assertTrue("源码里找不到四处调用", otc >= 0 && cbSymbol >= 0 && cbType >= 0 && fundPrefixType >= 0)
        assertTrue("OTC 归一必须在 CB symbol 修复之前", otc < cbSymbol)
        assertTrue("CB symbol 修复必须在 CB type 修复之前", cbSymbol < cbType)
        // 必须先让 CB 修复把明确的可转债污染形态（fund_127110 等）修回 STOCK，
        // 否则这里会把它们按 fund_ 前缀一律纠成 FUND
        assertTrue("fund_ 前缀类型修复必须在 CB type 修复之后", cbType < fundPrefixType)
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
    fun 碰撞跳过时日志必须是警告而非无需修复() {
        // L1：updates 空但 skipped 非空时，四个 repair 的空分支必须打 WARN；
        // 纯函数口径统一，避免各 repair 各写一套又漏掉 skipped
        assertNull(repairSkippedLogMessage("场外基金 symbol 形态修复", emptyList()))
        val log = repairSkippedLogMessage("场外基金 symbol 形态修复", listOf(7L, 9L))
        assertNotNull(log)
        assertTrue(log!!.contains("跳过 2 条"))
        assertTrue(log.contains("需手工处理"))
        assertTrue(log.contains("[7, 9]"))
        assertTrue(log.contains("场外基金 symbol 形态修复"))
    }

    @Test
    fun 四个有skipped的repair空分支都走警告口径() {
        // 静态钉死接线：纯函数写对了但空分支忘了调，等于没修
        val source = File("src/main/java/com/example/stockdiary/data/repository/AssetRepository.kt").readText()
        val labels = listOf("LD 脏符号修复", "场外基金 symbol 形态修复", "可转债 symbol 形态修复", "老三板 symbol 形态修复")
        labels.forEach { label ->
            assertTrue("$label 空分支未调用 repairSkippedLogMessage",
                source.contains("repairSkippedLogMessage(\"$label\", plan.skipped)"))
        }
    }

    @Test
    fun 空分支照常置守卫_避免每次启动全表查询() {
        // L2 回退：A4 曾让空库不置守卫，导致每次冷启动 5 次资产全表 + 1 次快照全表查询。
        // 恢复备份后能重跑靠 SettingsViewModel 恢复成功时调 resetRepairGuards（另有 VM 单测钉死），
        // 空分支这里必须照常置守卫，保住日常启动性能。
        val lines = File("src/main/java/com/example/stockdiary/data/repository/AssetRepository.kt").readLines()
        val emptyBranch = Regex("""if \((plan\.updates|duplicateIds)\.isEmpty\(\)\) \{""")
        var checked = 0
        for (i in lines.indices) {
            if (!emptyBranch.containsMatchIn(lines[i])) continue
            checked++
            val indent = lines[i].takeWhile { it == ' ' }
            var j = i + 1
            var hasGuard = false
            while (j < lines.size && lines[j] != indent + "}") {
                if (lines[j].contains("putBoolean(KEY_")) hasGuard = true
                j++
            }
            assertTrue("空分支应置守卫：${lines[i].trim()}", hasGuard)
            assertTrue("空分支大括号未闭合", j < lines.size)
        }
        assertEquals("应有七处空分支", 7, checked)
    }

    @Test
    fun fund前缀类型错配收敛为FUND() {
        // 旧版场外归一只改 symbol：fund_004502 + STOCK，同步走股票源永远无价。
        // 新修复只改 type，symbol 不动（分红/交易流水无需改名）。
        val result = applyFundPrefixType(
            listOf(asset(1L, "fund_004502", "某场外基金", AssetType.STOCK))
        ).single()
        assertEquals("fund_004502", result.symbol)
        assertEquals(AssetType.FUND, result.type)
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
