package com.example.stockdiary.data.repository

import android.content.Context
import com.example.stockdiary.database.StockDatabase
import com.example.stockdiary.database.Transaction
import com.example.stockdiary.database.TransactionDao
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.slot
import io.mockk.unmockkAll
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.IOException

/** TransactionRecorder：写入字段、短时间窗去重维度、写库失败/取消撤指纹。 */
class TransactionRecorderTest {

    private val context = mockk<Context>()
    private val db = mockk<StockDatabase>()
    private val dao = mockk<TransactionDao>()
    private val recorder = TransactionRecorder(context)

    private fun setUpDb() {
        mockkObject(StockDatabase)
        every { StockDatabase.getInstance(context) } returns db
        every { db.transactionDao() } returns dao
    }

    @After
    fun tearDown() {
        unmockkAll()
    }

    @Test
    fun `record 写入完整交易字段并调用 insertAll`() = runBlocking {
        setUpDb()
        val inserted = slot<List<Transaction>>()
        coEvery { dao.insertAll(capture(inserted)) } just Runs

        recorder.record(
            symbol = "sh600519",
            name = "贵州茅台",
            type = "BUY",
            quantity = 100.0,
            price = 1688.88,
            fee = 5.0,
            account = "默认账户"
        )

        coVerify(exactly = 1) { dao.insertAll(any()) }
        val row = inserted.captured.single()
        assertEquals("sh600519", row.symbol)
        assertEquals("贵州茅台", row.name)
        assertEquals("BUY", row.type)
        assertEquals(100.0, row.quantity, 0.0)
        assertEquals(1688.88, row.price, 0.0)
        assertEquals(5.0, row.fee, 0.0)
        assertEquals(true, row.date.matches(Regex("\\d{4}-\\d{2}-\\d{2}")))
    }

    @Test
    fun `record 窗口内完全相同交易只落库一次`() = runBlocking {
        setUpDb()
        coEvery { dao.insertAll(any()) } just Runs

        recorder.record("sh600519", "贵州茅台", "BUY", 100.0, 1688.88, 5.0, "默认账户")
        recorder.record("sh600519", "贵州茅台", "BUY", 100.0, 1688.88, 5.0, "默认账户")

        coVerify(exactly = 1) { dao.insertAll(any()) }
    }

    @Test
    fun `record 不同账户或手续费不误判为重复`() = runBlocking {
        setUpDb()
        coEvery { dao.insertAll(any()) } just Runs

        recorder.record("sh600519", "贵州茅台", "BUY", 100.0, 1688.88, 5.0, "账户A")
        recorder.record("sh600519", "贵州茅台", "BUY", 100.0, 1688.88, 5.0, "账户B")
        recorder.record("sh600519", "贵州茅台", "BUY", 100.0, 1688.88, 6.0, "账户A")

        coVerify(exactly = 3) { dao.insertAll(any()) }
    }

    @Test
    fun `record 写库失败撤掉指纹_立即重试可成功`() = runBlocking {
        setUpDb()
        var attempts = 0
        coEvery { dao.insertAll(any()) } answers {
            attempts++
            if (attempts == 1) throw IOException("disk full")
        }

        val error = assertThrows(IOException::class.java) {
            runBlocking {
                recorder.record("sh600519", "贵州茅台", "BUY", 100.0, 1688.88, 5.0, "默认账户")
            }
        }
        assertEquals("disk full", error.message)

        // 失败后指纹必须撤销，否则 5 秒内重试会被当重复静默跳过
        recorder.record("sh600519", "贵州茅台", "BUY", 100.0, 1688.88, 5.0, "默认账户")
        coVerify(exactly = 2) { dao.insertAll(any()) }
    }

    @Test
    fun `record 取消异常同样撤销指纹并原样重抛`() = runBlocking {
        setUpDb()
        var attempts = 0
        coEvery { dao.insertAll(any()) } answers {
            attempts++
            if (attempts == 1) throw CancellationException("cancel")
        }

        val error = assertThrows(CancellationException::class.java) {
            runBlocking {
                recorder.record("sh600519", "贵州茅台", "BUY", 100.0, 1688.88, 5.0, "默认账户")
            }
        }
        assertEquals("cancel", error.message)

        recorder.record("sh600519", "贵州茅台", "BUY", 100.0, 1688.88, 5.0, "默认账户")
        coVerify(exactly = 2) { dao.insertAll(any()) }
    }
}
