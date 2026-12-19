package com.example.stockdiary.network

/**
 * 中证指数「样本权重」`.xls` 的**最小解析器**（BIFF8 / OLE2 复合文档）。
 *
 * ## 为什么不用 Apache POI
 *
 * 需要的只有一张 72KB、301 行×10 列的表，且只读两种单元格（文本 / 数值）。
 * POI（`poi` + `poi-ooxml`）会带来 3MB+ APK 体积与两万多方法数，还要额外维护
 * R8 keep 规则；这里 300 行左右的只读解析就够，且**解析失败可以直接降级**
 * （阶段 3 只做指数权重对账、只提示不覆盖，拿不到就是不提示）。
 *
 * ## 支持范围（按中证实际文件裁剪，2026-12-19 实测）
 *
 * - OLE2 容器：只读常规 FAT 流（中证的 Workbook 流约 70KB，不会落到 mini stream）；
 * - BIFF8 记录：`BOUNDSHEET` / `SST`(+`CONTINUE`) / `LABELSST` / `LABEL` /
 *   `NUMBER` / `RK` / `MULRK` / `EOF`，只取**第一个工作表**；
 * - 不支持：加密、BIFF5（`Book` 流）、多工作表合并、公式求值。
 *
 * 任何不认识的形态一律返回 null，由调用方按「对账不可用」处理 —— 本模块不在
 * 主链路上，宁可没有提示，也不能因为一个二进制格式把穿透页拖挂。
 */
internal object CsiWeightXlsParser {

    /** 一行成分券：代码 + 权重（百分数值）。 */
    data class Constituent(val code: String, val weightPercent: Double)

    /** 解析结果：指数代码 / 名称 / 权重日期 + 成分券权重。 */
    data class WeightTable(
        val indexCode: String,
        val indexName: String,
        val weightDate: String,
        val constituents: Map<String, Double>
    )

    /** 单文件最多接受多少行：中证最大的指数约 1000 只，留 4 倍余量。 */
    private const val MAX_ROWS = 4000

    /**
     * 解析中证权重文件。
     *
     * 列是固定的 10 列（实测表头）：
     * `日期Date | 指数代码 | 指数名称 | 英文名 | 成份券代码 | 成份券名称 | 英文名 |
     *  交易所 | 交易所英文名 | 权重(%)weight`。
     * 这里按**表头文字**定位「成份券代码」与「权重」，不写死下标 —— 中证改列序时
     * 只会解析失败，不会把名称当代码算进偏差。
     */
    fun parse(bytes: ByteArray): WeightTable? {
        val sheet = readFirstSheet(bytes) ?: return null
        val header = sheet[0] ?: return null

        fun findColumn(keyword: String): Int? = header.entries.firstOrNull { entry ->
            val cell = entry.value
            cell is Cell.Text && cell.text.contains(keyword)
        }?.key

        val codeColumn = findColumn("成份券代码")
            ?: findColumn("成分券代码")
            ?: return null
        val weightColumn = findColumn("权重") ?: return null

        var indexCode = ""
        var indexName = ""
        var weightDate = ""
        val constituents = LinkedHashMap<String, Double>()

        for (rowIndex in 1 until minOf(sheet.size, MAX_ROWS)) {
            val row = sheet[rowIndex] ?: continue
            val code = (row[codeColumn] as? Cell.Text)?.text?.trim().orEmpty()
            val weight = (row[weightColumn] as? Cell.Number)?.value ?: continue
            if (code.isEmpty() || !weight.isFinite() || weight < 0.0) continue
            constituents[code] = weight
            if (indexCode.isEmpty()) {
                indexCode = (row[1] as? Cell.Text)?.text?.trim().orEmpty()
                indexName = (row[2] as? Cell.Text)?.text?.trim().orEmpty()
                weightDate = (row[0] as? Cell.Text)?.text?.trim().orEmpty()
            }
        }
        if (constituents.isEmpty()) return null
        return WeightTable(
            indexCode = indexCode,
            indexName = indexName,
            weightDate = weightDate,
            constituents = constituents
        )
    }

    /** 单元格：只有文本与数值两种，样式/公式一概不读。 */
    internal sealed interface Cell {
        data class Text(val text: String) : Cell
        data class Number(val value: Double) : Cell
    }

    // ------------------------------------------------------------------ OLE2 容器

    private const val FREE = 0xFFFFFFFF.toInt()
    private const val END_OF_CHAIN = 0xFFFFFFFE.toInt()

    private fun readFirstSheet(bytes: ByteArray): Map<Int, Map<Int, Cell>>? {
        val stream = readOleStream(bytes, "Workbook") ?: readOleStream(bytes, "Book") ?: return null
        return readBiffSheet(stream)
    }

    /** 从 OLE2 复合文档里读出指定名字的流；结构不认识返回 null。 */
    private fun readOleStream(bytes: ByteArray, name: String): ByteArray? {
        if (bytes.size < 1024) return null
        if (u32(bytes, 0) != 0xE011CFD0.toInt() || u32(bytes, 4) != 0xE11AB1A1.toInt()) return null

        val sectorShift = u16(bytes, 30)
        if (sectorShift != 9 && sectorShift != 12) return null
        val sectorSize = 1 shl sectorShift
        val fatSectorCount = u32(bytes, 44)
        val directoryStart = u32(bytes, 48)
        val miniCutoff = u32(bytes, 56)
        if (fatSectorCount <= 0 || fatSectorCount > 1_000_000) return null

        fun sector(index: Int): ByteArray? {
            val offset = 512 + index * sectorSize
            if (index < 0 || offset < 0 || offset + sectorSize > bytes.size) return null
            return bytes.copyOfRange(offset, offset + sectorSize)
        }

        val fatSectors = ArrayList<Int>()
        for (i in 0 until 109) {
            val entry = u32(bytes, 76 + i * 4)
            if (entry == FREE) break
            fatSectors += entry
        }
        var difat = u32(bytes, 68)
        var guard = 0
        while (difat != FREE && difat != END_OF_CHAIN && guard++ < 256) {
            val sector = sector(difat) ?: break
            for (i in 0 until sectorSize / 4 - 1) {
                val entry = u32(sector, i * 4)
                if (entry != FREE) fatSectors += entry
            }
            difat = u32(sector, sectorSize - 4)
        }

        val fat = ArrayList<Int>(fatSectors.size * (sectorSize / 4))
        fatSectors.take(fatSectorCount).forEach { index ->
            val sector = sector(index) ?: return@forEach
            for (i in 0 until sectorSize / 4) fat += u32(sector, i * 4)
        }
        if (fat.isEmpty()) return null

        fun chain(start: Int): List<Int> {
            val out = ArrayList<Int>()
            var current = start
            while (current != END_OF_CHAIN && current != FREE && current in fat.indices) {
                out += current
                if (out.size > 200_000) return emptyList()
                current = fat[current]
            }
            return out
        }

        val directory = chain(directoryStart).mapNotNull(::sector).fold(ByteArray(0)) { acc, it -> acc + it }
        if (directory.isEmpty()) return null

        for (offset in directory.indices step 128) {
            if (offset + 128 > directory.size) break
            val nameLength = u16(directory, offset + 64)
            if (nameLength < 2 || nameLength > 64) continue
            val entryName = String(directory, offset, nameLength - 2, Charsets.UTF_16LE)
            if (!entryName.equals(name, ignoreCase = true)) continue
            val type = directory[offset + 66].toInt() and 0xFF
            if (type != 2) continue
            val start = u32(directory, offset + 116)
            val size = u32(directory, offset + 120)
            if (size <= 0) return null
            // 小于 miniCutoff 的流在 mini stream 里，本模块不支持（中证的 Workbook 远大于它）。
            if (size < miniCutoff) return null
            val data = chain(start).mapNotNull(::sector).fold(ByteArray(0)) { acc, it -> acc + it }
            if (data.size < size) return null
            return data.copyOfRange(0, size)
        }
        return null
    }

    // ------------------------------------------------------------------ BIFF8 记录

    private class Cursor(val data: ByteArray, var position: Int = 0) {
        fun hasData(): Boolean = position + 4 <= data.size

        fun u8(): Int {
            if (position >= data.size) return 0
            return data[position++].toInt() and 0xFF
        }

        fun u16(): Int {
            if (position + 2 > data.size) return 0
            val value = (data[position].toInt() and 0xFF) or ((data[position + 1].toInt() and 0xFF) shl 8)
            position += 2
            return value
        }

        fun u32(): Int {
            if (position + 4 > data.size) return 0
            val value = (data[position].toInt() and 0xFF) or
                ((data[position + 1].toInt() and 0xFF) shl 8) or
                ((data[position + 2].toInt() and 0xFF) shl 16) or
                ((data[position + 3].toInt() and 0xFF) shl 24)
            position += 4
            return value
        }

        fun double(): Double {
            val low = u32().toLong() and 0xFFFFFFFFL
            val high = u32().toLong() and 0xFFFFFFFFL
            return Double.fromBits(low or (high shl 32))
        }
    }

    private data class RecordRef(val type: Int, val start: Int, val length: Int)

    private fun readBiffSheet(stream: ByteArray): Map<Int, Map<Int, Cell>>? {
        val records = ArrayList<RecordRef>()
        var position = 0
        while (position + 4 <= stream.size) {
            val type = u16(stream, position)
            val length = u16(stream, position + 2)
            if (position + 4 + length > stream.size) break
            records += RecordRef(type, position + 4, length)
            position += 4 + length
        }
        if (records.isEmpty()) return null

        val strings = readSst(stream, records) ?: emptyList()
        val sheetStart = records.firstOrNull { it.type == 0x0085 }
            ?.let { u32(stream, it.start) }
            ?: 0

        val cells = LinkedHashMap<Int, MutableMap<Int, Cell>>()
        var index = records.indexOfFirst { it.start >= sheetStart && it.type == 0x0809 }
        if (index < 0) index = 0
        for (i in index until records.size) {
            val record = records[i]
            if (i > index && record.type == 0x000A) break // EOF：第一个工作表结束
            when (record.type) {
                0x00FD -> { // LABELSST
                    val cursor = Cursor(stream.subarray(record.start, record.length))
                    val row = cursor.u16()
                    val column = cursor.u16()
                    cursor.u16() // xf
                    val stringIndex = cursor.u32()
                    strings.getOrNull(stringIndex)?.let { put(cells, row, column, Cell.Text(it)) }
                }
                0x0204 -> { // LABEL（内联字符串）
                    val cursor = Cursor(stream.subarray(record.start, record.length))
                    val row = cursor.u16()
                    val column = cursor.u16()
                    cursor.u16() // xf
                    val text = readUnicodeString(cursor)
                    if (text.isNotEmpty()) put(cells, row, column, Cell.Text(text))
                }
                0x0203 -> { // NUMBER
                    val cursor = Cursor(stream.subarray(record.start, record.length))
                    val row = cursor.u16()
                    val column = cursor.u16()
                    cursor.u16() // xf
                    put(cells, row, column, Cell.Number(cursor.double()))
                }
                0x027E -> { // RK
                    val cursor = Cursor(stream.subarray(record.start, record.length))
                    val row = cursor.u16()
                    val column = cursor.u16()
                    cursor.u16() // xf
                    put(cells, row, column, Cell.Number(rkValue(cursor.u32())))
                }
                0x00BD -> { // MULRK
                    val cursor = Cursor(stream.subarray(record.start, record.length))
                    val row = cursor.u16()
                    var column = cursor.u16()
                    val lastColumn = u16(stream, record.start + record.length - 2)
                    while (column <= lastColumn && column < 4096) {
                        cursor.u16() // xf
                        put(cells, row, column, Cell.Number(rkValue(cursor.u32())))
                        column++
                    }
                }
            }
        }
        if (cells.isEmpty()) return null
        return cells
    }

    private fun put(
        cells: MutableMap<Int, MutableMap<Int, Cell>>,
        row: Int,
        column: Int,
        cell: Cell
    ) {
        if (row !in 0 until MAX_ROWS || column !in 0 until 256) return
        cells.getOrPut(row) { LinkedHashMap() }[column] = cell
    }

    /** RK 压缩数值：低 2 位是标志（乘 100 / 整数），其余是高位截断的双精度。 */
    private fun rkValue(raw: Int): Double {
        val multiplied = (raw and 0x01) != 0
        val isInteger = (raw and 0x02) != 0
        val value: Double = if (isInteger) {
            (raw shr 2).toDouble()
        } else {
            Double.fromBits(((raw.toLong() and 0xFFFFFFFCL) shl 32))
        }
        return if (multiplied) value / 100.0 else value
    }

    /**
     * 读取 SST（共享字符串表）。
     *
     * 中证的权重文件里 2710 个字符串跨 1 个 SST + 2 个 CONTINUE，**字符串会跨记录截断**，
     * 且每个 CONTINUE 开头有一个字节表示「剩余字符用 8 位还是 16 位编码」。这里把
     * SST 与其后的 CONTINUE 串成一条虚拟流，跨段时重读这个标志位。
     */
    private fun readSst(stream: ByteArray, records: List<RecordRef>): List<String>? {
        val sstIndex = records.indexOfFirst { it.type == 0x00FC }
        if (sstIndex < 0) return emptyList()
        val segments = ArrayList<ByteArray>()
        segments += stream.subarray(records[sstIndex].start, records[sstIndex].length)
        var i = sstIndex + 1
        while (i < records.size && records[i].type == 0x003C) {
            segments += stream.subarray(records[i].start, records[i].length)
            i++
        }
        val reader = SegmentReader(segments)
        reader.u32() // 总引用数
        val unique = reader.u32()
        if (unique <= 0 || unique > 1_000_000) return emptyList()
        val out = ArrayList<String>(unique)
        repeat(unique) {
            val text = reader.readRichString() ?: return out
            out += text
        }
        return out
    }

    /** 跨 CONTINUE 的字节读者：每次跨段都吃掉「编码标志」这一个字节。 */
    private class SegmentReader(private val segments: List<ByteArray>) {
        private var segmentIndex = 0
        private var position = 0

        private fun remaining(): Int =
            if (segmentIndex >= segments.size) 0 else segments[segmentIndex].size - position

        private fun advanceSegmentIfNeeded() {
            while (segmentIndex < segments.size && position >= segments[segmentIndex].size) {
                segmentIndex++
                position = 0
            }
        }

        fun u8(): Int {
            advanceSegmentIfNeeded()
            if (segmentIndex >= segments.size) return 0
            return segments[segmentIndex][position++].toInt() and 0xFF
        }

        fun u16(): Int = u8() or (u8() shl 8)

        fun u32(): Int = u16() or (u16() shl 16)

        fun skip(count: Int) {
            var left = count
            while (left > 0 && segmentIndex < segments.size) {
                val step = minOf(left, remaining())
                if (step <= 0) {
                    segmentIndex++
                    position = 0
                    continue
                }
                position += step
                left -= step
                advanceSegmentIfNeeded()
            }
        }

        fun readRichString(): String? {
            advanceSegmentIfNeeded()
            if (segmentIndex >= segments.size) return null
            val characters = u16()
            if (characters < 0 || characters > 4096) return null
            val flags = u8()
            var high = (flags and 0x01) != 0
            val rich = (flags and 0x08) != 0
            val extended = (flags and 0x04) != 0
            val runCount = if (rich) u16() else 0
            val extendedSize = if (extended) u32() else 0

            val builder = StringBuilder(characters)
            var left = characters
            while (left > 0) {
                if (segmentIndex >= segments.size) return null
                // 只有**真的跨过记录边界**时才读「剩余字符编码」标志字节：
                // 字符串刚好在段尾结束时，下一段直接是下一个字符串的数据，没有标志位。
                if (position >= segments[segmentIndex].size) {
                    segmentIndex++
                    position = 0
                    if (segmentIndex >= segments.size) return null
                    high = (segments[segmentIndex][position++].toInt() and 0x01) != 0
                    continue
                }
                val availableChars = if (high) remaining() / 2 else remaining()
                if (availableChars <= 0) {
                    position = segments[segmentIndex].size
                    continue
                }
                val take = minOf(left, availableChars)
                val bytes = segments[segmentIndex]
                if (high) {
                    for (k in 0 until take) {
                        val low = bytes[position].toInt() and 0xFF
                        val hi = bytes[position + 1].toInt() and 0xFF
                        builder.append(((hi shl 8) or low).toChar())
                        position += 2
                    }
                } else {
                    for (k in 0 until take) {
                        builder.append((bytes[position].toInt() and 0xFF).toChar())
                        position++
                    }
                }
                left -= take
            }
            skip(runCount * 4 + extendedSize)
            return builder.toString()
        }
    }

    /** 内联字符串（LABEL 记录）：与 SST 的字符编码规则一致，但不跨段。 */
    private fun readUnicodeString(cursor: Cursor): String {
        val characters = cursor.u16()
        if (characters <= 0 || characters > 4096) return ""
        val flags = cursor.u8()
        val high = (flags and 0x01) != 0
        val runCount = if ((flags and 0x08) != 0) cursor.u16() else 0
        val extendedSize = if ((flags and 0x04) != 0) cursor.u32() else 0
        val builder = StringBuilder(characters)
        for (i in 0 until characters) {
            val char = if (high) cursor.u16() else cursor.u8()
            builder.append(char.toChar())
        }
        cursor.position += runCount * 4 + extendedSize
        return builder.toString()
    }

    // ------------------------------------------------------------------ 字节工具

    private fun u16(bytes: ByteArray, offset: Int): Int {
        if (offset < 0 || offset + 2 > bytes.size) return 0
        return (bytes[offset].toInt() and 0xFF) or ((bytes[offset + 1].toInt() and 0xFF) shl 8)
    }

    private fun u32(bytes: ByteArray, offset: Int): Int {
        if (offset < 0 || offset + 4 > bytes.size) return 0
        return (bytes[offset].toInt() and 0xFF) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 3].toInt() and 0xFF) shl 24)
    }

    private fun ByteArray.subarray(offset: Int, length: Int): ByteArray {
        val end = minOf(size, offset + length)
        if (offset < 0 || offset >= end) return ByteArray(0)
        return copyOfRange(offset, end)
    }
}
