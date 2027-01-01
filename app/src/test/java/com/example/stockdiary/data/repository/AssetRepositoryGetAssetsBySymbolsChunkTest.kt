package com.example.stockdiary.data.repository

import android.content.Context
import com.example.stockdiary.database.Asset
import com.example.stockdiary.database.AssetDao
import com.example.stockdiary.database.AssetType
import com.example.stockdiary.database.SnapshotDao
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * `getAssetsBySymbols` 按 500 分片请求（避免 SQLite IN 绑定变量超限），
 * 并保证分片结果按原顺序合并、不丢不重。
 */
class AssetRepositoryGetAssetsBySymbolsChunkTest {

    @Test
    fun `1201个symbol按500分片为3批并正确合并`() = runBlocking {
        val assetDao = mockk<AssetDao>(relaxed = true)
        val snapshotDao = mockk<SnapshotDao>(relaxed = true)
        val context = mockk<Context>(relaxed = true)
        val ctor = AssetRepository::class.java.getDeclaredConstructor(
            AssetDao::class.java,
            SnapshotDao::class.java,
            Context::class.java
        )
        ctor.isAccessible = true
        val repository = ctor.newInstance(assetDao, snapshotDao, context)

        val symbols = (0 until 1201).map { "sh6%06d".format(it) }
        val capturedChunks = mutableListOf<List<String>>()
        coEvery { assetDao.getAssetsBySymbols(any()) } answers {
            val chunk = firstArg<List<String>>()
            capturedChunks += chunk
            chunk.map { symbol ->
                Asset(name = symbol, type = AssetType.STOCK, symbol = symbol, account = "默认")
            }
        }

        val result = repository.getAssetsBySymbols(symbols)

        assertEquals("应分 3 片：500 + 500 + 201", listOf(500, 500, 201), capturedChunks.map { it.size })
        assertEquals(symbols, capturedChunks.flatten())
        assertEquals("合并结果不丢不重且保持原顺序", symbols, result.map { it.symbol })
    }

    @Test
    fun `空symbol列表不查库`() = runBlocking {
        val assetDao = mockk<AssetDao>(relaxed = true)
        val snapshotDao = mockk<SnapshotDao>(relaxed = true)
        val context = mockk<Context>(relaxed = true)
        val ctor = AssetRepository::class.java.getDeclaredConstructor(
            AssetDao::class.java,
            SnapshotDao::class.java,
            Context::class.java
        )
        ctor.isAccessible = true
        val repository = ctor.newInstance(assetDao, snapshotDao, context)

        val result = repository.getAssetsBySymbols(emptyList())

        assertEquals(emptyList<Asset>(), result)
        io.mockk.coVerify(exactly = 0) { assetDao.getAssetsBySymbols(any()) }
    }
}
