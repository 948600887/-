package com.example.stockdiary.data.sync

import android.content.ComponentCallbacks2
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * onTrimMemory 归类的回归：
 * - UI_HIDDEN / 后台 BACKGROUND 属于生命周期「进入后台」，不是内存压力；
 * - 前台收到 40（onResume 后 68ms 误报）必须忽略后台判定；
 * - RUNNING_* / COMPLETE 才是内存压力。
 */
class SyncMemoryDiagnosticsTest {

    @Test
    fun 后台收到UI_HIDDEN归为进入后台而非内存压力() {
        val c = SyncMemoryDiagnostics.classifyTrimMemory(
            ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN, inForeground = false
        )
        assertEquals(SyncMemoryDiagnostics.TrimCategory.ENTER_BACKGROUND, c.category)
        assertEquals("[进入后台]", c.categoryTag)
        assertFalse(c.memoryPressure)
    }

    @Test
    fun 后台收到BACKGROUND归为进入后台LRU() {
        val c = SyncMemoryDiagnostics.classifyTrimMemory(
            ComponentCallbacks2.TRIM_MEMORY_BACKGROUND, inForeground = false
        )
        assertEquals(SyncMemoryDiagnostics.TrimCategory.ENTER_BACKGROUND, c.category)
        assertTrue("说明里要写明后台 LRU: ${c.message}", c.message.contains("后台 LRU"))
        assertFalse(c.memoryPressure)
    }

    @Test
    fun 前台收到BACKGROUND40忽略后台判定_不再误报进程进入后台LRU() {
        // 真机：onResume 后 68ms 收到 level=40，旧实现直接打「进程进入后台 LRU」
        val c = SyncMemoryDiagnostics.classifyTrimMemory(
            ComponentCallbacks2.TRIM_MEMORY_BACKGROUND, inForeground = true
        )
        assertEquals(SyncMemoryDiagnostics.TrimCategory.IGNORED_BACKGROUND_SIGNAL, c.category)
        assertEquals("[忽略后台判定]", c.categoryTag)
        assertFalse(c.memoryPressure)
        assertFalse("不能再说进程进入后台 LRU: ${c.message}", c.message.contains("进程进入后台 LRU"))
    }

    @Test
    fun 前台收到延迟UI_HIDDEN同样忽略后台判定() {
        val c = SyncMemoryDiagnostics.classifyTrimMemory(
            ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN, inForeground = true
        )
        assertEquals(SyncMemoryDiagnostics.TrimCategory.IGNORED_BACKGROUND_SIGNAL, c.category)
        assertFalse(c.memoryPressure)
    }

    @Test
    fun 前台低内存等级全部归为内存压力() {
        listOf(
            ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE,
            ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW,
            ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL,
            ComponentCallbacks2.TRIM_MEMORY_COMPLETE
        ).forEach { level ->
            val c = SyncMemoryDiagnostics.classifyTrimMemory(level, inForeground = true)
            assertEquals("level=$level 应为内存压力", SyncMemoryDiagnostics.TrimCategory.MEMORY_PRESSURE, c.category)
            assertEquals("[内存压力]", c.categoryTag)
            assertTrue(c.memoryPressure)
        }
    }

    @Test
    fun 后台MODERATE_BACKGROUND60与COMPLETE80属于内存压力() {
        val moderate = SyncMemoryDiagnostics.classifyTrimMemory(60, inForeground = false)
        assertEquals(SyncMemoryDiagnostics.TrimCategory.MEMORY_PRESSURE, moderate.category)
        assertTrue(moderate.memoryPressure)
        val complete = SyncMemoryDiagnostics.classifyTrimMemory(
            ComponentCallbacks2.TRIM_MEMORY_COMPLETE, inForeground = false
        )
        assertEquals(SyncMemoryDiagnostics.TrimCategory.MEMORY_PRESSURE, complete.category)
        assertTrue(complete.memoryPressure)
    }

    @Test
    fun 未知等级不冒充进入后台或内存压力() {
        val c = SyncMemoryDiagnostics.classifyTrimMemory(999, inForeground = true)
        assertEquals(SyncMemoryDiagnostics.TrimCategory.UNKNOWN, c.category)
        assertFalse(c.memoryPressure)
    }
}
