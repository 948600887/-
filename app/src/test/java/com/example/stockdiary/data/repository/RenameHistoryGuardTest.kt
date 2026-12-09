package com.example.stockdiary.data.repository

import android.content.Context
import com.example.stockdiary.data.sync.MarketClock
import com.example.stockdiary.database.Asset
import com.example.stockdiary.database.AssetDao
import com.example.stockdiary.database.AssetType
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
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.time.LocalDateTime
import java.util.concurrent.Executor

/**
 * 编辑页改资产代码时，历史记录（分红 + 交易流水）的迁移契约。
 *
 * 用户拍板：只有「6 位代码相同 + 大类相同」的形态纠正才迁移；换成另一只标的时
 * 两者都留在原 symbol 下。这里用假 DAO 直接断言两条历史表的调用次数与 WARN 文案，
 * 而不是只测纯策略函数——纯函数绿不能证明调用方真的把两条表都放进了同一个 if。
 *
 * 事务执行器就地跑 Runnable，让 room-ktx 的 `withTransaction` 在 JVM 单测里真正
 * 进入事务块；没有它，写表断言根本走不到，容易变成假绿。
 */
class RenameHistoryGuardTest {

    private val ctx = mockk<Context>(relaxed = true)
    private val mockDb = mockk<StockDatabase>(relaxed = true)
    private val assetDao = mockk<AssetDao>(relaxed = true)
    private val dividendDao = mockk<DividendDao>(relaxed = true)
    private val transactionDao = mockk<TransactionDao>(relaxed = true)
    private val snapshotDao = mockk<SnapshotDao>(relaxed = true)
    private val txExecutor = mockk<Executor>()

    @Before
    fun setUp() {
        every { ctx.applicationContext } returns ctx
        every { txExecutor.execute(any()) } answers { firstArg<Runnable>().run() }

        mockkObject(StockDatabase)
        every { StockDatabase.getInstance(any()) } returns mockDb
        every { mockDb.assetDao() } returns assetDao
        every { mockDb.snapshotDao() } returns snapshotDao
        every { mockDb.dividendDao() } returns dividendDao
        every { mockDb.transactionDao() } returns transactionDao
        every { mockDb.transactionExecutor } returns txExecutor

        // 快照闸门关掉（10:00），让 updateAsset 末尾的 refreshTodayAfterAssetChange 早退，
        // 不把断言稀释到快照写入链路上。
        mockkObject(MarketClock)
        every { MarketClock.now() } returns LocalDateTime.of(2026, 12, 6, 10, 0)
        every { MarketClock.todayKey() } returns "2026-12-06"

        mockkObject(AppLogger)
        every { AppLogger.i(any<String>(), any<String>()) } just Runs
        every { AppLogger.w(any<String>(), any<String>()) } just Runs
    }

    @After
    fun tearDown() = unmockkAll()

    /** 绕开 getInstance 单例，确保每例用的是本例的假 DAO。 */
    private fun repository(): AssetRepository {
        val constructor = AssetRepository::class.java.getDeclaredConstructor(
            AssetDao::class.java,
            SnapshotDao::class.java,
            Context::class.java
        )
        constructor.isAccessible = true
        return constructor.newInstance(assetDao, snapshotDao, ctx)
    }

    private fun asset(symbol: String, type: AssetType = AssetType.FUND) = Asset(
        id = 1L,
        name = "测试持仓",
        type = type,
        symbol = symbol,
        account = "测试账户"
    )

    private fun update(oldSymbol: String, newSymbol: String, type: AssetType = AssetType.FUND) {
        coEvery { assetDao.getAssetById(1L) } returns asset(oldSymbol, type)
        runBlocking { repository().updateAsset(asset(newSymbol, type)) }
    }

    private fun assertNoWarn() {
        verify(exactly = 0) { AppLogger.w(any<String>(), any<String>()) }
    }

    @Test
    fun `换成另一只标的_分红与流水都不迁移`() {
        update("sz161226", "sz160719")

        coVerify(exactly = 0) { dividendDao.renameSymbolMerging(any(), any()) }
        coVerify(exactly = 0) { transactionDao.renameSymbol(any(), any()) }

        val warnings = mutableListOf<String>()
        verify(exactly = 1) { AppLogger.w(capture(warnings), any<String>()) }
        assertTrue(
            "WARN 应明确分红/流水都保留：$warnings",
            warnings.any {
                it.contains("改名未迁移历史记录（分红/流水均保留在原 symbol 下）") &&
                    it.contains("sz161226 → sz160719")
            }
        )
    }

    @Test
    fun `仅前缀形态纠正_分红与流水都迁移`() {
        update("161226", "fund_161226")

        coVerify(exactly = 1) { dividendDao.renameSymbolMerging("161226", "fund_161226") }
        coVerify(exactly = 1) { transactionDao.renameSymbol("161226", "fund_161226") }
        assertNoWarn()
    }

    @Test
    fun `同代码但跨大类_分红与流水都不迁移`() {
        update("sh600519", "fund_600519")

        coVerify(exactly = 0) { dividendDao.renameSymbolMerging(any(), any()) }
        coVerify(exactly = 0) { transactionDao.renameSymbol(any(), any()) }
        val warnings = mutableListOf<String>()
        verify(exactly = 1) { AppLogger.w(capture(warnings), any<String>()) }
        assertTrue(
            "WARN 应明确分红/流水都保留：$warnings",
            warnings.any { it.contains("改名未迁移历史记录（分红/流水均保留在原 symbol 下）") }
        )
    }
}
