package com.example.stockdiary.data.repository

import com.example.stockdiary.database.Asset
import com.example.stockdiary.database.AssetType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
    fun 老库纯数字撞码转债不再自动改_任何顺序都留给用户确认() {
        val initial = listOf(asset(1L, "127110", "广核转债"))
        val result = applyCbType(applyCbSymbol(applyOtc(initial))).single()
        assertEquals("撞码无法离线判断，保持原 symbol 不动", "127110", result.symbol)
        assertEquals("类型也不自动改", AssetType.FUND, result.type)
        assertEquals(
            "场外归一不再猜撞码，只登记待确认",
            listOf(1L),
            computeOtcSymbolRepairs(initial).skipped
        )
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
    fun 未收敛的空分支走累计重试_不再无条件置守卫() {
        // 空 plan / 仍有 skipped 时保留重试，累计 3 次才置守卫并 WARN；
        // 恢复备份时 resetRepairGuards 要连尝试计数一起清。
        val source = File("src/main/java/com/example/stockdiary/data/repository/AssetRepository.kt").readText()
        assertTrue("缺少重试上限常量", source.contains("REPAIR_MAX_ATTEMPTS = 3"))
        assertTrue("缺少统一的重试记账", source.contains("recordRepairAttempt("))
        assertTrue("达到上限后才置守卫", source.contains("putBoolean(doneKey, true)"))
        assertTrue("恢复备份要清尝试计数", source.contains("clearRepairAttemptKeys(editor)"))
        assertFalse(
            "不应再有空分支直接置守卫",
            Regex("""putBoolean\(KEY_[A-Z_]+""").containsMatchIn(source)
        )

        val lines = File("src/main/java/com/example/stockdiary/data/repository/AssetRepository.kt").readLines()
        val emptyBranch = Regex("""if \((plan\.updates|duplicateIds)\.isEmpty\(\)\) \{""")
        var checked = 0
        for (i in lines.indices) {
            if (!emptyBranch.containsMatchIn(lines[i])) continue
            checked++
            val indent = lines[i].takeWhile { it == ' ' }
            var j = i + 1
            var hasAttempt = false
            while (j < lines.size && lines[j] != indent + "}") {
                if (lines[j].contains("recordRepairAttempt(")) hasAttempt = true
                j++
            }
            assertTrue("空分支应走累计重试：${lines[i].trim()}", hasAttempt)
            assertTrue("空分支大括号未闭合", j < lines.size)
        }
        // CB symbol 修复已不再有「updates 为空」分支（它恒定只登记撞码清单），
        // 其余六处空分支都必须走累计重试。
        assertEquals("应有六处空分支", 6, checked)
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
    fun 正确顺序不误伤真场外基金_撞码号段保持原样() {
        val initial = listOf(
            asset(1L, "110022", "易方达消费行业股票"),
            asset(2L, "100038", "富国天惠成长混合"),
            asset(3L, "121003", "华夏成长混合")
        )
        val result = applyCbType(applyCbSymbol(applyOtc(initial)))
        // 110022 落在沪市转债权段，与转债撞码：不再猜，保持原样等用户确认；
        // 100038 / 121003 不在转债权段，仍按无歧义形态归一成 fund_。
        assertEquals(listOf("110022", "fund_100038", "fund_121003"), result.map { it.symbol })
        assertTrue(result.all { it.type == AssetType.FUND })
    }
}
