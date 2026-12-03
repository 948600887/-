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
    fun 新增的sz前缀基金修复没有打乱既有顺序_快照去重仍在最后() {
        // 029073e 追加了第 7 个资产类修复（sz 前缀场外基金）。新增项允许扩展，
        // 但不允许打乱既有约定：① 它必须排在前六个之后（不抢 CB/fund_ 前缀修复的活）；
        // ② 老三板归一仍在它之后；③ 快照去重（唯一一个非资产类修复）必须压在最后。
        val app = File("src/main/java/com/example/stockdiary/StockDiaryApplication.kt").readText()
        val indices = listOf(
            "repairOtcSymbolForms()",
            "repairConvertibleBondSymbolForms()",
            "repairConvertibleBondTypeForms()",
            "repairFundPrefixTypeForms()",
            "repairSzPrefixedFundForms()",
            "repairDelistedSymbolForms()",
            "repairDuplicateSnapshots()"
        ).map { app.indexOf(it) }
        assertTrue(
            "源码里找不到全部七处调用（含快照去重）: $indices",
            indices.all { it >= 0 }
        )
        indices.zipWithNext().forEachIndexed { i, (prev, next) ->
            assertTrue(
                "调用顺序被打乱：第 ${i + 1} 处必须早于第 ${i + 2} 处（$indices）",
                prev < next
            )
        }

        // 同一份顺序在仓储层再钉一次：runAssetRepair × 7 全部先于唯一的 runSnapshotDedup。
        val repo = File("src/main/java/com/example/stockdiary/data/repository/AssetRepository.kt").readText()
        val lastAssetRepair = repo.lastIndexOf("symbolRepairRunner.runAssetRepair(")
        val snapshotDedup = repo.indexOf("symbolRepairRunner.runSnapshotDedup(")
        assertTrue("快照去重调用缺失", snapshotDedup >= 0)
        assertTrue("快照去重必须排在全部资产类修复之后", lastAssetRepair in 0 until snapshotDedup)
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
    fun 四个有skipped的repair都接入统一警告口径() {
        // 脚手架抽到 SymbolRepairRunner 后，「skipped 非空必须打 WARN」只写一处；
        // 这里钉死这处接线，以及四个会产生 skipped 的修复确实把正确的 label 传了进去。
        val runner = File("src/main/java/com/example/stockdiary/data/repository/SymbolRepairRunner.kt").readText()
        assertTrue(
            "脚手架未调用 repairSkippedLogMessage",
            runner.contains("repairSkippedLogMessage(spec.label, plan.skipped)")
        )
        val source = File("src/main/java/com/example/stockdiary/data/repository/AssetRepository.kt").readText()
        listOf("LD 脏符号修复", "场外基金 symbol 形态修复", "可转债 symbol 形态修复", "老三板 symbol 形态修复")
            .forEach { label ->
                assertTrue("$label 未接入统一脚手架", source.contains("label = \"$label\""))
            }
    }

    @Test
    fun 七个修复都走统一脚手架_未收敛时累计重试() {
        // 空 plan / 仍有 skipped 时保留重试，累计 3 次才置守卫并 WARN；
        // 恢复备份时 resetRepairGuards 要连尝试计数一起清。
        val runner = File("src/main/java/com/example/stockdiary/data/repository/SymbolRepairRunner.kt").readText()
        assertTrue("缺少重试上限常量", runner.contains("REPAIR_MAX_ATTEMPTS = 3"))
        assertTrue("缺少统一的重试记账", runner.contains("recordRepairAttempt("))
        assertTrue("达到上限后才置守卫", runner.contains("putBoolean(doneKey, true)"))

        val source = File("src/main/java/com/example/stockdiary/data/repository/AssetRepository.kt").readText()
        assertTrue("恢复备份要清尝试计数", source.contains("clearRepairAttemptKeys(editor)"))
        assertFalse(
            "不应再有空分支直接置守卫",
            Regex("""putBoolean\(KEY_[A-Z_]+""").containsMatchIn(source + runner)
        )

        // 七个修复必须全部经由执行器：七个资产类 + 一个快照去重。
        // 少接一个，该修复就退回各自手写的旧脚手架（漏记账/漏置位没人能发现）。
        // 第 7 个（sz 前缀场外基金，029073e）是 6 位基金代码被写成 sz003537/sz003316
        // 的存量修复：股票源查无此码、行情永久失败。它是**追加**的独立修复，
        // 没有改动前六个的接线方式，所以这里只调数量。
        assertEquals(
            "应有七个资产类修复接入 runAssetRepair",
            7,
            Regex("""symbolRepairRunner\.runAssetRepair\(""").findAll(source).count()
        )
        assertEquals(
            "快照去重也必须接入执行器",
            1,
            Regex("""symbolRepairRunner\.runSnapshotDedup\(""").findAll(source).count()
        )

        val lines = File("src/main/java/com/example/stockdiary/data/repository/SymbolRepairRunner.kt").readLines()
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
        // 资产类修复的 updates 空分支 + 快照去重的 duplicateIds 空分支，各一处。
        assertEquals("应有两处空分支", 2, checked)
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
