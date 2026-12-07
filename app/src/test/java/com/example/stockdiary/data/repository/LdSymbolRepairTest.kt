package com.example.stockdiary.data.repository

import com.example.stockdiary.database.Asset
import com.example.stockdiary.database.AssetDao
import com.example.stockdiary.database.AssetType
import com.example.stockdiary.database.DividendDao
import com.example.stockdiary.database.StockDatabase
import com.example.stockdiary.database.TransactionDao
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * LD 锁仓脏符号修复的纯函数回归。
 *
 * 重点是 [computeLdRepairs]：把 `LDBCHUSDT` 这类盲加 USDT 的脏符号映射回底层交易对
 * `BCHUSDT`，同时正确处理 LDO 例外（真实现货，不变）与碰撞保护。
 */
class LdSymbolRepairTest {

    private fun asset(id: Long, symbol: String) = Asset(
        id = id,
        name = symbol,
        type = AssetType.CRYPTO,
        symbol = symbol,
        account = "币安",
        balance = 1.0
    )

    @Test
    fun LD脏符号映射到底层交易对_LDO与普通不变() {
        val assets = listOf(
            asset(1L, "LDBCHUSDT"), // → BCHUSDT
            asset(2L, "LDOUSDT"),   // 例外(Lido DAO 真实现货)，不变
            asset(3L, "BTCUSDT")    // 普通交易对，不变
        )
        val plan = computeLdRepairs(assets)
        // 只有 LDBCHUSDT 需要改成 BCHUSDT
        assertEquals(mapOf(1L to "BCHUSDT"), plan.updates)
        assertTrue("无碰撞，skipped 应为空", plan.skipped.isEmpty())
    }

    @Test
    fun 目标底层已存在时跳过该条_不覆盖() {
        val assets = listOf(
            asset(1L, "LDBCHUSDT"), // 想改到 BCHUSDT
            asset(2L, "BCHUSDT")    // 已存在 BCHUSDT → 碰撞，跳过 id=1
        )
        val plan = computeLdRepairs(assets)
        assertTrue("碰撞条目不应出现在 updates 里（不覆盖）", plan.updates.isEmpty())
        assertEquals(listOf(1L), plan.skipped)
    }

    @Test
    fun 剥不出底层的LD壳与例外都不动() {
        val assets = listOf(
            asset(10L, "LDOUSDT"),  // 例外：真实现货，不变
            asset(11L, "LDUSDT"),   // 稳定币壳，earnUnderlyingPair 返回 null，不动
            asset(12L, "ETHUSDT")   // 普通，不动
        )
        val plan = computeLdRepairs(assets)
        assertTrue(plan.updates.isEmpty())
        assertTrue(plan.skipped.isEmpty())
    }

    @Test
    fun 无LD资产时无任何改动() {
        val assets = listOf(
            asset(1L, "BTCUSDT"),
            asset(2L, "ETHUSDT"),
            asset(3L, "USDT")
        )
        val plan = computeLdRepairs(assets)
        assertTrue(plan.updates.isEmpty())
        assertTrue(plan.skipped.isEmpty())
    }

    @Test
    fun LD改名必须同时改资产分红与流水三张表_缺任一级联都算回归() = runTest {
        // AI-B 复审第 4 条：apply 原先只改 assets.symbol。当前 CRYPTO 主路径不记交易，
        // 但 recordTransaction 是 public 且 transactions 无类型约束，别的入口一旦记过
        // CRYPTO 流水，LD 改名就会让它们按旧 symbol 失联。这里用假 DAO 钉死三跳都在。
        val db = mockk<StockDatabase>(relaxed = true)
        val assetDao = mockk<AssetDao>(relaxed = true)
        val dividendDao = mockk<DividendDao>(relaxed = true)
        val transactionDao = mockk<TransactionDao>(relaxed = true)
        every { db.assetDao() } returns assetDao
        every { db.dividendDao() } returns dividendDao
        every { db.transactionDao() } returns transactionDao
        coEvery {
            assetDao.updateSymbolAndTypeByIdIfUnchanged(any(), any(), any(), any(), any())
        } returns 1

        applyLdSymbolRename(db, asset(1L, "LDBCHUSDT"), "BCHUSDT")

        // L1：必须定向条件更新，不能整行 updateAsset(copy) 覆盖补刷并发写入的价格
        coVerify(exactly = 1) {
            assetDao.updateSymbolAndTypeByIdIfUnchanged(
                id = 1L,
                oldSymbol = "LDBCHUSDT",
                symbol = "BCHUSDT",
                type = any(),
                updateTime = any()
            )
        }
        coVerify(exactly = 0) { assetDao.updateAsset(any()) }
        // 分红走老口径（合并同日行），流水走整表改名；两处缺一都会让历史按旧 symbol 失联
        coVerify(exactly = 1) { dividendDao.renameSymbolMerging("LDBCHUSDT", "BCHUSDT") }
        coVerify(exactly = 1) { transactionDao.renameSymbol("LDBCHUSDT", "BCHUSDT") }
        // 分红走的是合并口径，不是裸改名；把两行写反会让同日分红处理语义改变
        coVerify(exactly = 0) { dividendDao.renameSymbol(any(), any()) }
    }

    @Test
    fun LD资产已被并发修改时_不迁分红与流水() = runTest {
        val db = mockk<StockDatabase>(relaxed = true)
        val assetDao = mockk<AssetDao>(relaxed = true)
        val dividendDao = mockk<DividendDao>(relaxed = true)
        val transactionDao = mockk<TransactionDao>(relaxed = true)
        every { db.assetDao() } returns assetDao
        every { db.dividendDao() } returns dividendDao
        every { db.transactionDao() } returns transactionDao
        coEvery {
            assetDao.updateSymbolAndTypeByIdIfUnchanged(any(), any(), any(), any(), any())
        } returns 0

        applyLdSymbolRename(db, asset(1L, "LDBCHUSDT"), "BCHUSDT")

        // 条件更新 0 行 = 用户已改过这条资产，按旧 symbol 迁三表会让历史错位
        coVerify(exactly = 0) { dividendDao.renameSymbolMerging(any(), any()) }
        coVerify(exactly = 0) { transactionDao.renameSymbol(any(), any()) }
    }
}
