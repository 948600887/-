package com.example.stockdiary.data.repository

import android.content.Context
import android.content.SharedPreferences
import com.example.stockdiary.database.Asset
import com.example.stockdiary.database.AssetDao
import com.example.stockdiary.database.AssetType
import com.example.stockdiary.database.Dividend
import com.example.stockdiary.database.DividendDao
import com.example.stockdiary.database.SnapshotDao
import com.example.stockdiary.database.StockDatabase
import com.example.stockdiary.database.TransactionDao
import com.example.stockdiary.utils.AppLogger
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkAll
import io.mockk.verify
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * AI-B 复审第 5 条：3 个会改 symbol 的启动修复收口到新 Port 口径。
 *
 * 判定来自 [checkSymbolRename]（含 SymbolShared 多账户否决），写回来自
 * [RoomSymbolRenamePort]（定向条件 UPDATE + 同事务三表级联）。撞键时**一行都不写**、
 * 打 WARN、记独立守卫，下一轮启动不再重试；正常路径仍要三表一致。
 *
 * 这里直接驱动 [SymbolRepairRunner]（注入假 DAO / 假 preferences / 直通事务），而不是
 * 只测纯函数：守卫与 WARN 正是这次要新增的行为，只测判定函数会漏掉「每轮重试」回归。
 */
class StartupSymbolRenameRepairTest {

    @After
    fun tearDown() = unmockkAll()

    /** 用 mockk 包一层内存 SharedPreferences，能检查守卫键是否真的写进去。 */
    private class Fixture {
        val store = mutableMapOf<String, Any?>()
        val assetDao = mockk<AssetDao>(relaxed = true)
        val dividendDao = mockk<DividendDao>(relaxed = true)
        val transactionDao = mockk<TransactionDao>(relaxed = true)
        val snapshotDao = mockk<SnapshotDao>(relaxed = true)
        val db = mockk<StockDatabase>(relaxed = true)

        val prefs: SharedPreferences = run {
            val editor = mockk<SharedPreferences.Editor>(relaxed = true)
            every { editor.putBoolean(any(), any()) } answers {
                store[firstArg<String>()] = secondArg<Boolean>()
                editor
            }
            every { editor.putString(any(), any<String>()) } answers {
                store[firstArg<String>()] = secondArg<String>()
                editor
            }
            every { editor.putInt(any(), any()) } answers {
                store[firstArg<String>()] = secondArg<Int>()
                editor
            }
            every { editor.remove(any()) } answers { store.remove(firstArg<String>()); editor }
            every { editor.apply() } just Runs

            mockk<SharedPreferences>(relaxed = true).also { prefs ->
                every { prefs.getBoolean(any(), any()) } answers {
                    store[firstArg<String>()] as? Boolean ?: secondArg()
                }
                every { prefs.getString(any(), any()) } answers {
                    store[firstArg<String>()] as? String ?: secondArg()
                }
                every { prefs.getInt(any(), any()) } answers {
                    store[firstArg<String>()] as? Int ?: secondArg()
                }
                every { prefs.edit() } returns editor
            }
        }

        val runner = SymbolRepairRunner(
            context = mockk<Context>(relaxed = true).also { ctx ->
                every { ctx.getSharedPreferences(any(), any()) } returns prefs
            },
            assetDao = assetDao,
            snapshotDao = snapshotDao,
            dbProvider = { db },
            // 3 个启动修复本来就在 runner 的事务里，这里直通即可，不必套 Room 嵌套事务
            inTransaction = { block -> block() }
        )

        init {
            every { db.assetDao() } returns assetDao
            every { db.dividendDao() } returns dividendDao
            every { db.transactionDao() } returns transactionDao
        }

        /** 默认全放行：各用例只覆写自己要验证的那一条。 */
        fun stubDefaults(allAssets: List<Asset>) {
            coEvery { assetDao.getAllAssetsSync() } returns allAssets
            coEvery { dividendDao.getBySymbol(any()) } returns emptyList()
            coEvery { assetDao.countAssetsBySymbolExcludingId(any(), any()) } returns 0
            coEvery {
                assetDao.updateSymbolAndTypeByIdIfUnchanged(any(), any(), any(), any(), any())
            } returns 1
        }

        fun assertNoWrites() {
            coVerify(exactly = 0) { assetDao.updateAsset(any()) }
            coVerify(exactly = 0) {
                assetDao.updateSymbolAndTypeByIdIfUnchanged(any(), any(), any(), any(), any())
            }
            coVerify(exactly = 0) { dividendDao.renameSymbol(any(), any()) }
            coVerify(exactly = 0) { dividendDao.renameSymbolMerging(any(), any()) }
            coVerify(exactly = 0) { transactionDao.renameSymbol(any(), any()) }
        }
    }

    private fun asset(
        id: Long,
        symbol: String,
        type: AssetType = AssetType.FUND,
        account: String = "默认"
    ) = Asset(
        id = id,
        name = symbol,
        type = type,
        symbol = symbol,
        account = account,
        balance = 1.0
    )

    private fun dividend(symbol: String, date: String) = Dividend(
        symbol = symbol,
        name = symbol,
        amount = 1.0,
        date = date
    )

    /** 与生产 3 处 repair 的 spec 接线保持一致；接线本身由最后的源码钉子用例兜底。 */
    private fun otcSpec() = AssetRepairSpec(
        doneKey = RepairGuardKeys.OTC_SYMBOL,
        label = "场外基金 symbol 形态修复",
        emptyMessage = "无需修复",
        types = listOf(AssetType.FUND, AssetType.STOCK),
        plan = { assets -> computeOtcSymbolRepairs(assets).let { RepairPlan(it.updates, it.skipped) } },
        rename = { env, asset, fix -> renameWithSymbolAndType(env, asset, fix.symbol, fix.type) }
    )

    private fun szSpec() = AssetRepairSpec(
        doneKey = RepairGuardKeys.SZ_PREFIX_FUND,
        label = "sz 前缀基金 symbol 形态修复",
        emptyMessage = "无需修复",
        types = listOf(AssetType.FUND),
        plan = { assets -> computeSzPrefixedFundRepairs(assets).let { RepairPlan(it.updates, it.skipped) } },
        rename = { env, asset, fix -> renameWithSymbolAndType(env, asset, fix.symbol, fix.type) }
    )

    private fun delistedSpec() = AssetRepairSpec(
        doneKey = RepairGuardKeys.DELISTED_SYMBOL,
        label = "老三板 symbol 形态修复",
        emptyMessage = "无需修复",
        types = listOf(AssetType.STOCK, AssetType.FUND),
        plan = { assets -> computeDelistedSymbolRepairs(assets).let { RepairPlan(it.updates, it.skipped) } },
        rename = { env, asset, newSymbol -> renameWithSymbolAndType(env, asset, newSymbol, asset.type) }
    )

    /** 与生产 [AssetRepository.repairConvertibleBondTypeForms] 一致的 apply 口径。 */
    private fun cbTypeSpec() = AssetRepairSpec(
        doneKey = RepairGuardKeys.CB_TYPE,
        label = "可转债类型错配修复",
        emptyMessage = "无需修复",
        types = listOf(AssetType.FUND, AssetType.STOCK),
        plan = { assets -> computeConvertibleBondTypeRepairs(assets).let { RepairPlan(it.updates) } },
        apply = { db, asset, newType ->
            asset.symbol?.let { oldSymbol ->
                db.assetDao().updateTypeByIdIfUnchanged(
                    id = asset.id,
                    oldSymbol = oldSymbol,
                    type = newType,
                    updateTime = System.currentTimeMillis()
                )
            } ?: 0
        }
    )

    private fun captureWarn() {
        mockkObject(AppLogger)
        every { AppLogger.w(any<String>(), any<String>()) } just Runs
    }

    private fun assertCollisionWarn(label: String) {
        val warnings = mutableListOf<String>()
        verify { AppLogger.w(capture(warnings), any<String>()) }
        assertTrue(
            "应打撞键 WARN：$warnings",
            warnings.any { it.contains("${label}撞键放弃") && it.contains("不迁三表") }
        )
    }

    private suspend fun assertGuardAndNoRetry(fixture: Fixture, spec: AssetRepairSpec<*>, doneKey: String) {
        val guardKey = RepairGuardKeys.collisionKey(doneKey)
        assertNotNull("撞键必须记守卫，否则每轮启动重复 WARN", fixture.store[guardKey])
        assertFalse("撞键不是「修好」，不置 doneKey", fixture.store[doneKey] as? Boolean ?: false)
        val second = fixture.runner.runAssetRepair(spec)
        assertTrue("已判定撞键的修复下一轮必须直接跳过", second.alreadyDone)
        coVerify(exactly = 1) { fixture.assetDao.getAssetsByTypes(any()) }
    }

    /** M4：可恢复的并发结果不置永久守卫，下一轮仍要重算并重试。 */
    private suspend fun assertNoGuardAndRetries(
        fixture: Fixture,
        spec: AssetRepairSpec<*>,
        doneKey: String
    ) {
        assertNull(
            "ASSET_CHANGED / TARGET_TAKEN 是并发竞态，不能永久放弃",
            fixture.store[RepairGuardKeys.collisionKey(doneKey)]
        )
        assertFalse("也不能当成「已修好」", fixture.store[doneKey] as? Boolean ?: false)
        val second = fixture.runner.runAssetRepair(spec)
        assertFalse("下一轮必须重试，不能 alreadyDone", second.alreadyDone)
        coVerify(exactly = 2) { fixture.assetDao.getAssetsByTypes(any()) }
    }

    // ---- 三个启动修复各自的撞键放弃 -----------------------------------------

    @Test
    fun OTC同日分红撞键时放弃_三表不变_记守卫且下轮不重试() = runTest {
        val f = Fixture()
        val dirty = asset(1L, "004502")
        f.stubDefaults(listOf(dirty))
        coEvery { f.assetDao.getAssetsByTypes(any()) } returns listOf(dirty)
        coEvery { f.dividendDao.getBySymbol("004502") } returns listOf(dividend("004502", "2026-01-05"))
        coEvery { f.dividendDao.getBySymbol("fund_004502") } returns
            listOf(dividend("fund_004502", "2026-01-05"))
        captureWarn()

        val summary = f.runner.runAssetRepair(otcSpec())

        assertEquals(0, summary.updated)
        assertEquals(1, summary.skipped)
        f.assertNoWrites()
        assertCollisionWarn("场外基金 symbol 形态修复")
        assertGuardAndNoRetry(f, otcSpec(), RepairGuardKeys.OTC_SYMBOL)
    }

    @Test
    fun sz前缀基金同日分红撞键时放弃_三表不变_记守卫且下轮不重试() = runTest {
        val f = Fixture()
        val dirty = asset(2L, "sz003537")
        f.stubDefaults(listOf(dirty))
        coEvery { f.assetDao.getAssetsByTypes(any()) } returns listOf(dirty)
        coEvery { f.dividendDao.getBySymbol("sz003537") } returns listOf(dividend("sz003537", "2026-03-01"))
        coEvery { f.dividendDao.getBySymbol("fund_003537") } returns
            listOf(dividend("fund_003537", "2026-03-01"))
        captureWarn()

        val summary = f.runner.runAssetRepair(szSpec())

        assertEquals(0, summary.updated)
        assertEquals(1, summary.skipped)
        f.assertNoWrites()
        assertCollisionWarn("sz 前缀基金 symbol 形态修复")
        assertGuardAndNoRetry(f, szSpec(), RepairGuardKeys.SZ_PREFIX_FUND)
    }

    @Test
    fun 老三板同日分红撞键时放弃_三表不变_记守卫且下轮不重试() = runTest {
        val f = Fixture()
        val dirty = asset(3L, "sh400030", type = AssetType.STOCK)
        f.stubDefaults(listOf(dirty))
        coEvery { f.assetDao.getAssetsByTypes(any()) } returns listOf(dirty)
        coEvery { f.dividendDao.getBySymbol("sh400030") } returns listOf(dividend("sh400030", "2026-02-02"))
        coEvery { f.dividendDao.getBySymbol("bj400030") } returns listOf(dividend("bj400030", "2026-02-02"))
        captureWarn()

        val summary = f.runner.runAssetRepair(delistedSpec())

        assertEquals(0, summary.updated)
        assertEquals(1, summary.skipped)
        f.assertNoWrites()
        assertCollisionWarn("老三板 symbol 形态修复")
        assertGuardAndNoRetry(f, delistedSpec(), RepairGuardKeys.DELISTED_SYMBOL)
    }

    // ---- P2-5：apply 型条件 UPDATE 命中 0 行不能算 applied / 置完成守卫 ----

    @Test
    fun 条件UPDATE命中0行_不计applied_不置守卫_下轮重试() = runTest {
        val f = Fixture()
        // sz127110 + FUND：computeConvertibleBondTypeRepairs 会产出「只改 type」的更新
        val dirty = asset(10L, "sz127110", type = AssetType.FUND)
        f.stubDefaults(listOf(dirty))
        coEvery { f.assetDao.getAssetsByTypes(any()) } returns listOf(dirty)
        // 资产在事务内已被并发改过：条件 UPDATE 命中 0 行
        coEvery {
            f.assetDao.updateTypeByIdIfUnchanged(any(), any(), any(), any())
        } returns 0

        val summary = f.runner.runAssetRepair(cbTypeSpec())

        assertEquals("0 行更新不能计入 applied", 0, summary.updated)
        assertEquals(1, summary.skipped)
        assertNull(
            "可恢复的并发结果不能置永久撞键守卫",
            f.store[RepairGuardKeys.collisionKey(RepairGuardKeys.CB_TYPE)]
        )
        assertFalse(
            "更不能置「已修好」守卫，否则仍处于错误 type 的资产被永久跳过",
            f.store[RepairGuardKeys.CB_TYPE] as? Boolean ?: false
        )
        val second = f.runner.runAssetRepair(cbTypeSpec())
        assertFalse("下一轮必须重试，不能 alreadyDone", second.alreadyDone)
        coVerify(exactly = 2) { f.assetDao.getAssetsByTypes(any()) }
    }

    // ---- 正常路径 / 多账户共用 / 并发条件失败 ---------------------------------

    @Test
    fun 无撞键时仍按定向UPDATE修资产并迁移分红流水_三表一致() = runTest {
        val f = Fixture()
        val dirty = asset(7L, "004502")
        f.stubDefaults(listOf(dirty))
        coEvery { f.assetDao.getAssetsByTypes(any()) } returns listOf(dirty)

        val summary = f.runner.runAssetRepair(otcSpec())

        assertEquals(1, summary.updated)
        assertEquals(0, summary.skipped)
        assertEquals(true, f.store[RepairGuardKeys.OTC_SYMBOL])
        coVerify(exactly = 1) {
            f.assetDao.updateSymbolAndTypeByIdIfUnchanged(
                id = 7L,
                oldSymbol = "004502",
                symbol = "fund_004502",
                type = AssetType.FUND,
                updateTime = any()
            )
        }
        // 不带旧值条件的整行写回会覆盖用户/同步并发写入的 currentPrice
        coVerify(exactly = 0) { f.assetDao.updateAsset(any()) }
        coVerify(exactly = 1) { f.dividendDao.renameSymbol("004502", "fund_004502") }
        coVerify(exactly = 1) { f.transactionDao.renameSymbol("004502", "fund_004502") }
        // 新口径不删用户的分红行
        coVerify(exactly = 0) { f.dividendDao.deleteDatesConflictingWithTarget(any(), any()) }
        coVerify(exactly = 0) { f.dividendDao.renameSymbolMerging(any(), any()) }
    }

    @Test
    fun 源符号被多账户共用时放弃_整表迁移会搬走另一账户的历史() = runTest {
        val f = Fixture()
        val first = asset(1L, "004502", account = "A 账户")
        val second = asset(2L, "004502", account = "B 账户")
        f.stubDefaults(listOf(first, second))
        coEvery { f.assetDao.getAssetsByTypes(any()) } returns listOf(first, second)
        captureWarn()

        val summary = f.runner.runAssetRepair(otcSpec())

        assertEquals(0, summary.updated)
        assertEquals(2, summary.skipped)
        f.assertNoWrites()
        val warnings = mutableListOf<String>()
        verify { AppLogger.w(capture(warnings), any<String>()) }
        assertTrue("多账户共用必须 WARN：$warnings", warnings.any {
            it.contains("共用") && it.contains("无法区分归属")
        })
        // 源符号被共用依赖其它资产行存在（用户删掉/改名另一账户后即可消解），
        // 不能一次撞键就永久停掉整个修复 spec；改为计入 3 次未收敛上限。
        assertNoGuardAndRetries(f, otcSpec(), RepairGuardKeys.OTC_SYMBOL)
    }

    @Test
    fun 事务内条件更新命中0行时放弃_用户编辑不被覆盖也不迁流水() = runTest {
        val f = Fixture()
        val dirty = asset(7L, "004502")
        f.stubDefaults(listOf(dirty))
        coEvery { f.assetDao.getAssetsByTypes(any()) } returns listOf(dirty)
        coEvery {
            f.assetDao.updateSymbolAndTypeByIdIfUnchanged(any(), any(), any(), any(), any())
        } returns 0
        captureWarn()

        val summary = f.runner.runAssetRepair(otcSpec())

        assertEquals(0, summary.updated)
        coVerify(exactly = 1) {
            f.assetDao.updateSymbolAndTypeByIdIfUnchanged(any(), any(), any(), any(), any())
        }
        coVerify(exactly = 0) { f.dividendDao.renameSymbol(any(), any()) }
        coVerify(exactly = 0) { f.transactionDao.renameSymbol(any(), any()) }
        val warnings = mutableListOf<String>()
        verify { AppLogger.w(capture(warnings), any<String>()) }
        assertTrue("条件更新 0 行必须 WARN：$warnings", warnings.any {
            it.contains("资产在判定后被改过")
        })
        assertNoGuardAndRetries(f, otcSpec(), RepairGuardKeys.OTC_SYMBOL)
    }

    @Test
    fun 事务内复查目标被占用时放弃_可恢复不置永久守卫_下轮重试() = runTest {
        val f = Fixture()
        val dirty = asset(7L, "004502")
        f.stubDefaults(listOf(dirty))
        coEvery { f.assetDao.getAssetsByTypes(any()) } returns listOf(dirty)
        // 事务内复查发现目标已被并发新增的资产占用
        coEvery { f.assetDao.countAssetsBySymbolExcludingId(any(), any()) } returns 1
        captureWarn()

        val summary = f.runner.runAssetRepair(otcSpec())

        assertEquals(0, summary.updated)
        assertEquals(1, summary.skipped)
        val warnings = mutableListOf<String>()
        verify { AppLogger.w(capture(warnings), any<String>()) }
        assertTrue("目标被占必须 WARN：$warnings", warnings.any {
            it.contains("目标 symbol 已被占用")
        })
        coVerify(exactly = 0) { f.dividendDao.renameSymbol(any(), any()) }
        assertNoGuardAndRetries(f, otcSpec(), RepairGuardKeys.OTC_SYMBOL)
    }

    /** 假 spec 与生产接线可能悄悄漂移，这里读源码钉死 3 处都用 rename、都不再调合并改名。 */
    @Test
    fun 生产代码的三个修复确实走rename口径_且不再调用renameSymbolMerging() {
        val source = File("src/main/java/com/example/stockdiary/data/repository/AssetRepository.kt").readText()
        val functions = listOf(
            "repairOtcSymbolForms",
            "repairSzPrefixedFundForms",
            "repairDelistedSymbolForms"
        )
        functions.forEach { name ->
            val from = source.indexOf("suspend fun $name(")
            assertTrue("找不到 $name", from >= 0)
            val to = source.indexOf("suspend fun ", from + 1).let { if (it < 0) source.length else it }
            val body = source.substring(from, to)
            assertTrue("$name 未接入新口径 rename", body.contains("rename = { env, asset"))
            assertFalse("$name 仍在用会删分红的 renameSymbolMerging", body.contains("renameSymbolMerging"))
        }
        // 用户主动编辑路径刻意保留合并语义，不能被本次收口误伤
        val updateAssetBody = source.substring(
            source.indexOf("suspend fun updateAsset("),
            source.indexOf("suspend fun updatePriceBySymbol(")
        )
        assertTrue("updateAsset() 的合并语义必须保留", updateAssetBody.contains("renameSymbolMerging"))
    }
}
