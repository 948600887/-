package com.example.stockdiary.data.export

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * 诊断导出文件名不许覆盖（P3：导出文件名只精确到秒）。
 *
 * 从前的写法是在 `LogDiagnostics.export` 里自己拼
 * `"${DIAGNOSTICS_FILE_PREFIX}${System.currentTimeMillis().toFileTimestamp()}.txt"`，
 * 秒级精度：同一秒内连点两次「导出诊断」算出同一个绝对路径 → 第二次覆盖第一次，
 * 而第一次已经分享出去的 FileProvider URI 指向的**仍是那个路径**，
 * 接收方点开看到的是第二次的内容。
 *
 * 现在诊断导出走 [diagnosticsFileName] → [exportFileName] → [dedupedFileName]，
 * 与 CSV 导出共用同一套「秒 + 3 位毫秒 + 撞名序号」规则。这里钉住四件事：
 * 同刻调用不重名、同秒不同毫秒不重名、序号会递增、文件名仍被判为诊断报告。
 *
 * 时间戳字符串依赖系统时区，**不断言具体值**，只断言「两次不同」「毫秒段等于注入值」
 * 与「形态符合正则」。
 */
class DiagnosticsFileNameTest {

    @get:Rule
    val tmp = TemporaryFolder()

    /** 形如 `goldvault_diagnostics_20261123_101500_123.txt`；第 1 组 = 毫秒段，第 2 组 = 序号 */
    private val shape = Regex("""^goldvault_diagnostics_\d{8}_\d{6}_(\d{3})(?:_(\d+))?\.txt$""")

    /** 整秒时间点：毫秒段应为 000，便于断言「毫秒段来自注入值」 */
    private val wholeSecond = 1_800_000_000_000L

    private fun millisOf(name: String): String =
        requireNotNull(shape.matchEntire(name)) { "文件名形态不符: $name" }.groupValues[1]

    private fun seqOf(name: String): String? =
        requireNotNull(shape.matchEntire(name)) { "文件名形态不符: $name" }
            .groupValues[2].ifBlank { null }

    @Test
    fun `同一毫秒两次调用得到不同文件名`() {
        val taken = mutableSetOf<String>()
        val first = diagnosticsFileName(wholeSecond) { it in taken }
        taken += first
        val second = diagnosticsFileName(wholeSecond) { it in taken }

        assertNotEquals(first, second)
        // 第一个不带序号，第二个递增到 _2 —— 而不是算出同一个路径
        assertNull(first, seqOf(first))
        assertEquals("2", seqOf(second))
        assertTrue(second, second.endsWith("_2.txt"))
        assertTrue(first, shape.matches(first))
        assertTrue(second, shape.matches(second))
    }

    @Test
    fun `同秒不同毫秒也得到不同文件名`() {
        val first = diagnosticsFileName(wholeSecond) { false }
        val second = diagnosticsFileName(wholeSecond + 137L) { false }
        val third = diagnosticsFileName(wholeSecond + 999L) { false }

        assertNotEquals(first, second)
        assertNotEquals(second, third)
        assertNotEquals(first, third)
        // 毫秒段固定 3 位、取自注入值（与时区无关），
        // 这样「同秒」不再是同一个名字
        assertEquals("000", millisOf(first))
        assertEquals("137", millisOf(second))
        assertEquals("999", millisOf(third))
    }

    @Test
    fun `连续五次同毫秒导出序号一路递增`() {
        val taken = mutableSetOf<String>()
        val names = (1..5).map {
            diagnosticsFileName(wholeSecond) { name -> name in taken }.also { name -> taken += name }
        }

        assertEquals(5, names.toSet().size)
        assertNull(names[0], seqOf(names[0]))
        assertEquals(listOf("2", "3", "4", "5"), names.drop(1).map { seqOf(it) })
        names.forEach { assertTrue(it, shape.matches(it)) }
    }

    /**
     * 毫秒/序号段不能把诊断报告挤出自己的保留分组。
     *
     * [exportRetentionGroup] / [classifyExportFile] 对诊断文件只看「前缀 + `.txt`」，
     * 不解析时间戳；这条断言把「加毫秒不会破坏独立保留配额」钉死 ——
     * 一旦重名逻辑改动导致前缀或扩展名变形，诊断报告会被归到 TEXT 组，
     * 被一次批量 CSV 导出挤掉（R02 的原始症状）。
     */
    @Test
    fun `生成的文件名仍被判为诊断报告`() {
        val taken = mutableSetOf<String>()
        val names = (1..3).map {
            diagnosticsFileName(wholeSecond) { name -> name in taken }.also { name -> taken += name }
        }

        names.forEach { name ->
            assertTrue(name, name.startsWith(DIAGNOSTICS_FILE_PREFIX))
            assertEquals(name, ExportFileGroup.DIAGNOSTICS, classifyExportFile(name))
            assertEquals(name, "DIAGNOSTICS", exportRetentionGroup(name))
        }
        // 对照组：同一时间戳段的 CSV 不该被误判成诊断
        assertEquals(ExportFileGroup.CSV, classifyExportFile("assets_20261123_101500_123.csv"))
    }

    /**
     * 真实目录上的行为：连续两次「同一时刻」导出，落盘应是**两个**文件，各留各的内容。
     *
     * 用真实 [File.exists]（而不是内存 Set）验证 `exists` 注入点接得对 ——
     * 内存集合不会因为「上一份文件真的在目录里」而返回 true，漏掉接线错误就测不出来。
     */
    @Test
    fun `真实目录里连续两次同刻导出不会覆盖前一份`() {
        val dir = tmp.newFolder("exports")
        val exists: (String) -> Boolean = { name -> File(dir, name).exists() }

        val firstName = diagnosticsFileName(wholeSecond, exists)
        File(dir, firstName).writeText("第一次诊断")

        val secondName = diagnosticsFileName(wholeSecond, exists)
        File(dir, secondName).writeText("第二次诊断")

        assertNotEquals(firstName, secondName)
        val files = dir.listFiles()?.filter { it.isFile } ?: emptyList()
        assertEquals(2, files.size)
        // 第一份内容必须还在（这正是「覆盖」被消除的证据）
        assertEquals("第一次诊断", File(dir, firstName).readText())
        assertEquals("第二次诊断", File(dir, secondName).readText())
    }
}
