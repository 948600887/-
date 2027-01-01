package com.example.stockdiary.utils

import com.example.stockdiary.diagnostics.crashFileName
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * 崩溃报告文件名不许覆盖（P3：文件名只精确到秒）。
 *
 * 这处比导出更值得修：最需要崩溃报告的场合恰恰是「启动即崩」的循环 ——
 * App 崩 → 系统拉起 → 又崩，两次崩溃很可能落在同一秒，后一次把前一次的报告
 * **整个覆盖**掉，而排障时最想知道的正是「第一次崩在哪」。
 *
 * 与诊断导出同一套命名（[com.example.stockdiary.data.export.dedupedFileName]）：
 * 秒 + 3 位毫秒 + 撞名序号。区别只在**必须有硬上限** —— 这段代码跑在
 * `catch (Throwable)` 里，不允许存在理论上不结束的循环，所以候选名探测
 * 1000 次用尽就返 null（调用方放弃落盘并记日志），而不是继续探下去。
 */
class CrashFileNameTest {

    @get:Rule
    val tmp = TemporaryFolder()

    /** 形如 `crash_20261123_101500_123.log`；第 1 组 = 毫秒段，第 2 组 = 序号 */
    private val shape = Regex("""^crash_\d{8}_\d{6}_(\d{3})(?:_(\d+))?\.log$""")

    private val wholeSecond = 1_800_000_000_000L

    private fun millisOf(name: String): String =
        requireNotNull(shape.matchEntire(name)) { "文件名形态不符: $name" }.groupValues[1]

    private fun seqOf(name: String): String? =
        requireNotNull(shape.matchEntire(name)) { "文件名形态不符: $name" }
            .groupValues[2].ifBlank { null }

    @Test
    fun `同一毫秒两次调用得到不同文件名`() {
        val taken = mutableSetOf<String>()
        val first = crashFileName(wholeSecond) { it in taken }!!
        taken += first
        val second = crashFileName(wholeSecond) { it in taken }!!

        assertNotEquals(first, second)
        assertNull(first, seqOf(first))
        assertEquals("2", seqOf(second))
        assertTrue(second, second.endsWith("_2.log"))
    }

    @Test
    fun `同秒不同毫秒也得到不同文件名`() {
        val first = crashFileName(wholeSecond) { false }!!
        val second = crashFileName(wholeSecond + 137L) { false }!!
        val third = crashFileName(wholeSecond + 999L) { false }!!

        assertNotEquals(first, second)
        assertNotEquals(second, third)
        assertNotEquals(first, third)
        assertEquals("000", millisOf(first))
        assertEquals("137", millisOf(second))
        assertEquals("999", millisOf(third))
    }

    @Test
    fun `连续五次同毫秒崩溃序号一路递增`() {
        val taken = mutableSetOf<String>()
        val names = (1..5).map {
            val name = crashFileName(wholeSecond) { candidate -> candidate in taken }!!
            taken += name
            name
        }

        assertEquals(5, names.toSet().size)
        assertNull(names[0], seqOf(names[0]))
        assertEquals(listOf("2", "3", "4", "5"), names.drop(1).map { seqOf(it) })
        names.forEach { assertTrue(it, shape.matches(it)) }
    }

    /**
     * 候选名被占满时必须**确定性地放弃**，不能无限探下去。
     *
     * `exists` 恒 true 模拟「目录里 1000 个候选名全占着」；`timeout` 是用来钉死
     * 「这段代码不允许死循环」的 —— 崩溃现场跑在 `catch (Throwable)` 里，
     * 卡在这里的表现就是从「闪退」变成 ANR / 黑屏。
     */
    @Test(timeout = 10_000L)
    fun `候选名探测耗尽后返回null而不是死循环`() {
        var probes = 0
        val name = crashFileName(wholeSecond) {
            probes++
            true
        }

        assertNull(name)
        assertEquals(1000, probes)
    }

    /**
     * 崩溃报告目录按**文件名倒序**取最近几份（`pruneCrashFiles` / `LogDiagnostics.collect`），
     * 所以新命名必须仍然「字典序 = 时间序」，否则会把最新那份裁掉、把第一次崩溃留下。
     *
     * 这里只钉住**能证明**的两点：不同毫秒按毫秒段排序；同一毫秒的第 2 份排在无序号之后。
     * 不去断言「第 10 份排在第 2 份之后」—— 字典序下 `_10` < `_2`，那是不成立的，
     * 而且现实里也不可能（一次崩溃即进程终止，重启必然跨毫秒）。宁可少钉一条，
     * 也不写一条注释比实现强的断言。
     */
    @Test
    fun `文件名字典序仍等于时间序`() {
        val early = crashFileName(wholeSecond) { false }!!
        val late = crashFileName(wholeSecond + 1L) { false }!!
        assertTrue("$early 应排在 $late 之前", early < late)

        val taken = mutableSetOf(early)
        val secondInSameMillis = crashFileName(wholeSecond) { it in taken }!!
        // 同一毫秒的第二份：'.'(0x2E) < '_'(0x5F)，因此排在原名字**之后**
        assertTrue("$early 应排在 $secondInSameMillis 之前", early < secondInSameMillis)

        // 前一份的毫秒段小，即使它带序号、后一份没有，也必须排在后一份前面 —— 时间优先于序号
        val earlierMillisWithSeq =
            crashFileName(wholeSecond - 1L) { name -> name.endsWith("_999.log") }!!
        assertTrue(earlierMillisWithSeq, earlierMillisWithSeq.endsWith("_999_2.log"))
        assertTrue("$earlierMillisWithSeq 应排在 $early 之前", earlierMillisWithSeq < early)

        // 倒序（= 目录里取最近几份用的顺序）应把更新的排在前面：
        // late 比同毫秒那份晚 1 毫秒，所以它排最前
        val descending = listOf(early, late, secondInSameMillis).sortedByDescending { it }
        assertEquals(late, descending.first())
        assertEquals(secondInSameMillis, descending[1])
        assertEquals(early, descending.last())
    }

    /**
     * 真实目录上的行为：连续两次「同一时刻」崩溃，落盘应是**两个**报告，内容各留各的。
     */
    @Test
    fun `真实目录里连续两次同刻崩溃不会覆盖前一份`() {
        val dir = tmp.newFolder("crash_reports")
        val exists: (String) -> Boolean = { name -> File(dir, name).exists() }

        val firstName = crashFileName(wholeSecond, exists)!!
        File(dir, firstName).writeText("第一次崩溃")

        val secondName = crashFileName(wholeSecond, exists)!!
        File(dir, secondName).writeText("第二次崩溃")

        assertNotEquals(firstName, secondName)
        assertEquals(2, dir.listFiles()?.size ?: 0)
        assertEquals("第一次崩溃", File(dir, firstName).readText())
        assertEquals("第二次崩溃", File(dir, secondName).readText())
    }
}
