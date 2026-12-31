package com.example.stockdiary.data.sync

import com.example.stockdiary.data.contract.PendingPriceWrite
import com.example.stockdiary.data.repository.AssetRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.just
import io.mockk.Runs
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * F-01：批量落价器的维护期写闸。
 *
 * 逐标的落价包在 `withContext(NonCancellable)` 里，取消信号拦不住它；
 * 清空数据/恢复备份期间必须靠 `canWrite` 在真正落库前再查一次，缓冲区里的旧价格也要丢弃。
 */
class SyncPriceWriterMaintenanceTest {

    private val repository = mockk<AssetRepository>(relaxed = true)
    private val write = PendingPriceWrite(symbol = "sh600519", price = 1500.0)

    @Test
    fun `写闸关闭时 write 与 flushAll 都不落库`() = runBlocking {
        coEvery { repository.updatePricesInTransaction(any()) } just Runs
        val writer = SyncPriceWriter(repository, batchSize = 2, canWrite = { false })

        writer.write(write)
        writer.flushAll()

        coVerify(exactly = 0) { repository.updatePricesInTransaction(any()) }
    }

    @Test
    fun `缓冲期间写闸关闭_收尾 flushAll 丢弃待落库价格`() = runBlocking {
        coEvery { repository.updatePricesInTransaction(any()) } just Runs
        var allow = true
        val writer = SyncPriceWriter(repository, batchSize = 8, canWrite = { allow })

        writer.write(write) // 攒在缓冲区（未满一批）
        allow = false
        writer.flushAll()

        coVerify(exactly = 0) { repository.updatePricesInTransaction(any()) }
    }

    @Test
    fun `写闸正常时照常落库`() = runBlocking {
        coEvery { repository.updatePricesInTransaction(any()) } just Runs
        val writer = SyncPriceWriter(repository, batchSize = 8, canWrite = { true })

        writer.write(write)
        writer.flushAll()

        coVerify(exactly = 1) { repository.updatePricesInTransaction(listOf(write)) }
        assertEquals(1500.0, write.price, 0.0)
    }
}
