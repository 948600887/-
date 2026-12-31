package com.example.stockdiary.data.importer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

/**
 * [XlsxTableReader.columnIndex] 的越界防护回归（P3-08）。
 *
 * 畸形列号（如 `ZZZZZZ1`）此前无上限累加，[XlsxTableReader] 会按约 3.2 亿的宽度
 * 分配一整行空串直接 OOM 闪退。正常列号与缺失 `r` 的兼容行为保持不变。
 */
class XlsxTableReaderColumnTest {

    @Test
    fun `正常列号按字母换算`() {
        assertEquals(0, XlsxTableReader.columnIndex(null))
        assertEquals(0, XlsxTableReader.columnIndex(""))
        assertEquals(2, XlsxTableReader.columnIndex("B6"))
        assertEquals(16384, XlsxTableReader.columnIndex("XFD1"))
    }

    @Test
    fun `畸形大列号抛中文异常而不是分配上亿空串`() {
        val ex = assertThrows(IllegalArgumentException::class.java) {
            XlsxTableReader.columnIndex("ZZZZZZ1")
        }
        assertEquals("表格列号超出上限（最多 16384 列），文件可能已损坏", ex.message)
    }
}
