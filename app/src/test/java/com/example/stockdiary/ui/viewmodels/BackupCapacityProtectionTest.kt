package com.example.stockdiary.ui.viewmodels

import com.example.stockdiary.data.backup.BackupCodec
import com.example.stockdiary.data.backup.BackupPayload
import com.example.stockdiary.data.backup.InvalidBackupException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream

/**
 * 备份容量/堆保护的三条边界：动态上限、导出流超限、恢复读取（BOM/截断/超限）。
 *
 * 只依赖 JDK 流与纯函数，不需 Android Context / Room / 真机。
 */
class BackupCapacityProtectionTest {

    // ---------------- effectiveBackupLimitBytes ----------------

    @Test
    fun `动态上限_小堆保底 1MB`() {
        val oneMb = 1024L * 1024
        assertEquals(oneMb, effectiveBackupLimitBytes(0L))
        assertEquals(oneMb, effectiveBackupLimitBytes(oneMb))
        assertEquals(oneMb, effectiveBackupLimitBytes(4 * oneMb))
        assertEquals(oneMb, effectiveBackupLimitBytes(4 * oneMb - 1))
    }

    @Test
    fun `动态上限_按可用堆四分之一下调`() {
        val oneMb = 1024L * 1024
        assertEquals(2 * oneMb, effectiveBackupLimitBytes(8 * oneMb))
        assertEquals(8 * oneMb, effectiveBackupLimitBytes(32 * oneMb))
        assertEquals(16 * oneMb, effectiveBackupLimitBytes(64 * oneMb))
    }

    @Test
    fun `动态上限_大堆封顶 32MB`() {
        val maxMb = MAX_BACKUP_BYTES / (1024 * 1024)
        assertEquals(32L, maxMb)
        assertEquals(MAX_BACKUP_BYTES, effectiveBackupLimitBytes(128L * 1024 * 1024))
        assertEquals(MAX_BACKUP_BYTES, effectiveBackupLimitBytes(Long.MAX_VALUE))
    }

    // ---------------- LimitedBackupOutputStream ----------------

    @Test
    fun `导出流_恰好等于上限允许写完`() {
        val out = ByteArrayOutputStream()
        val limited = LimitedBackupOutputStream(out, limitBytes = 5) { IllegalStateException("exceed:$it") }

        limited.write(byteArrayOf(1, 2), 0, 2)
        limited.write(3)
        limited.write(byteArrayOf(4, 5), 0, 2)
        limited.flush()

        assertEquals(5L, limited.bytesWritten)
        assertEquals(listOf<Byte>(1, 2, 3, 4, 5), out.toByteArray().toList())
    }

    @Test
    fun `导出流_单字节越界抛错且不写脏数据`() {
        val out = ByteArrayOutputStream()
        val limited = LimitedBackupOutputStream(out, limitBytes = 3) { IllegalStateException("exceed:$it") }

        limited.write(byteArrayOf(1, 2, 3))
        val error = assertThrows(IllegalStateException::class.java) { limited.write(4) }

        assertEquals("exceed:4", error.message)
        assertEquals(3L, limited.bytesWritten)
        assertEquals(listOf<Byte>(1, 2, 3), out.toByteArray().toList())
    }

    @Test
    fun `导出流_批量越界整块拒绝不写部分字节`() {
        val out = ByteArrayOutputStream()
        val limited = LimitedBackupOutputStream(out, limitBytes = 5) { IllegalStateException("exceed:$it") }

        limited.write(byteArrayOf(1, 2, 3))
        val error = assertThrows(IllegalStateException::class.java) {
            limited.write(ByteArray(3) { (it + 4).toByte() })
        }

        assertEquals("exceed:6", error.message)
        assertEquals(3L, limited.bytesWritten)
        assertEquals(listOf<Byte>(1, 2, 3), out.toByteArray().toList())
    }

    @Test
    fun `导出流_零长度写入不触发越界且偏移切片正确`() {
        val out = ByteArrayOutputStream()
        val limited = LimitedBackupOutputStream(out, limitBytes = 2) { IllegalStateException("exceed:$it") }
        val flushClose = TrackingOutputStream()

        limited.write(byteArrayOf(9, 8, 7, 6), 1, 2)
        // 已满后零长度写入仍是 no-op（不应抛）
        limited.write(byteArrayOf(), 0, 0)
        limited.write(byteArrayOf(1), 0, 0)
        assertEquals(2L, limited.bytesWritten)
        assertEquals(listOf<Byte>(8, 7), out.toByteArray().toList())

        val tracking = LimitedBackupOutputStream(flushClose, limitBytes = 10) { IllegalStateException() }
        tracking.flush()
        tracking.close()
        assertTrue(flushClose.flushed)
        assertTrue(flushClose.closed)
    }

    // ---------------- readBackupTextFromStream ----------------

    @Test
    fun `读取_普通 UTF8 文本按字节计数`() {
        val text = "{\"formatVersion\":1,\"名称\":\"贵州茅台\"}"
        val bytes = text.toByteArray(Charsets.UTF_8)
        val result = readBackupTextFromStream(ByteArrayInputStream(bytes), declaredSize = bytes.size.toLong(), limitBytes = 1024)

        assertEquals(text, result.text)
        assertEquals(bytes.size.toLong(), result.byteCount)
    }

    @Test
    fun `读取_去掉 UTF8 BOM 且字节数包含 BOM`() {
        val body = "{\"assets\":[]}"
        val bom = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())
        val bytes = bom + body.toByteArray(Charsets.UTF_8)

        val result = readBackupTextFromStream(ByteArrayInputStream(bytes), declaredSize = -1L, limitBytes = 1024)

        assertEquals(body, result.text)
        assertEquals(bytes.size.toLong(), result.byteCount)
    }

    @Test
    fun `读取_声明大小超限在读流前直接拒绝`() {
        val stream = ByteArrayInputStream("{}".toByteArray())
        val error = assertThrows(InvalidBackupException::class.java) {
            readBackupTextFromStream(stream, declaredSize = 101L, limitBytes = 100L)
        }
        assertTrue(error.message.orEmpty().contains("备份文件过大"))
    }

    @Test
    fun `读取_实际字节超限立刻中止`() {
        val bytes = "0123456789".toByteArray(Charsets.UTF_8)
        val error = assertThrows(InvalidBackupException::class.java) {
            readBackupTextFromStream(ByteArrayInputStream(bytes), declaredSize = -1L, limitBytes = 5L)
        }
        assertTrue(error.message.orEmpty().contains("备份文件过大"))
    }

    @Test
    fun `读取_恰好等于上限允许读完`() {
        val bytes = "12345".toByteArray(Charsets.UTF_8)
        val result = readBackupTextFromStream(ByteArrayInputStream(bytes), declaredSize = 5L, limitBytes = 5L)
        assertEquals("12345", result.text)
        assertEquals(5L, result.byteCount)
    }

    @Test
    fun `读取_截断的 JSON 文本不抛读取异常但后续 decode 必须拒绝`() {
        val full = BackupCodec.encode(
            BackupPayload(
                formatVersion = 1,
                dbVersion = 18,
                exportedAt = 1L,
                assets = emptyList()
            )
        )
        val truncated = full.take(full.length / 2)
        val result = readBackupTextFromStream(
            ByteArrayInputStream(truncated.toByteArray(Charsets.UTF_8)),
            declaredSize = -1L,
            limitBytes = 1024 * 1024
        )
        assertEquals(truncated, result.text)
        assertThrows(InvalidBackupException::class.java) {
            BackupCodec.summary(result.text)
        }
    }

    @Test
    fun `读取_流中 IO 异常向上传播`() {
        val broken = object : ByteArrayInputStream(ByteArray(10)) {
            override fun read(b: ByteArray, off: Int, len: Int): Int = throw IOException("io boom")
        }
        val error = assertThrows(IOException::class.java) {
            readBackupTextFromStream(broken, declaredSize = -1L, limitBytes = 1024L)
        }
        assertEquals("io boom", error.message)
    }

    private class TrackingOutputStream : OutputStream() {
        var flushed = false
        var closed = false
        override fun write(b: Int) = Unit
        override fun flush() { flushed = true }
        override fun close() { closed = true }
    }
}
