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

    // ---- 顺序断言已迁到 data/sync/StartupPlanTest.kt ----
    //
    // 从前这里有两个 @Test 靠 `File(...).readText() + indexOf` 比字符偏移：
    // 注释里多写一句就能把下标挪位，删掉真正的调用只留注释照样绿（A10 的 KDoc 记着
    // QA 实测过这件事）。2026-12-11 启动编排外提到 `data/sync/StartupSteps.kt` 之后，
    // 顺序变成**数据**（`startupRepairPlan()` 的 id 列表）＋**真执行**（手写 recorder 的
    // 调用序列），两条原断言被 `StartupPlanTest` 的全等断言接手，且更强：
    // 它连「某个 step 的 lambda 偷换了接口方法」都抓得住。
    //
    // 仓储层那条与启动编排无关，扫的是 `AssetRepository.kt` 的实现体（属 AI-B 修复链），
    // 原样保留在这里。

    @Test
    fun 仓储层的快照去重仍压在全部资产类修复之后() {
        // runAssetRepair × 7 全部先于唯一的 runSnapshotDedup。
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
