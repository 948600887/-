package com.example.stockdiary.common

import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * F-01 数据维护闸门（恢复备份 / 清空数据）的语义契约。
 *
 * 闸门是进程级 AtomicInteger 深度计数：所有写入口都靠 [DataMaintenanceGate.isActive]
 * 判断要不要让行，计数错一次（负值/提前归零）就会把整条维护期保护打穿。
 */
class DataMaintenanceGateTest {

    @After
    fun tearDown() {
        DataMaintenanceGate.resetForTesting()
    }

    @Test
    fun `默认未激活_成对 begin end 后恢复未激活`() {
        assertFalse(DataMaintenanceGate.isActive())
        DataMaintenanceGate.begin()
        assertTrue(DataMaintenanceGate.isActive())
        DataMaintenanceGate.end()
        assertFalse(DataMaintenanceGate.isActive())
    }

    @Test
    fun `嵌套 begin 时内层 end 不会提前关闸`() {
        DataMaintenanceGate.begin()
        DataMaintenanceGate.begin()
        DataMaintenanceGate.end()
        assertTrue("还有一层未结束，必须仍然激活", DataMaintenanceGate.isActive())
        DataMaintenanceGate.end()
        assertFalse(DataMaintenanceGate.isActive())
    }

    @Test
    fun `多调 end 不会把计数降成负数`() {
        DataMaintenanceGate.end()
        DataMaintenanceGate.end()
        assertFalse(DataMaintenanceGate.isActive())
        // 负计数会让下一次 begin 后仍不为 0 —— 必须从 0 起算
        DataMaintenanceGate.begin()
        assertTrue(DataMaintenanceGate.isActive())
        DataMaintenanceGate.end()
        assertFalse(DataMaintenanceGate.isActive())
    }

    @Test
    fun `resetForTesting 无条件归零`() {
        DataMaintenanceGate.begin()
        DataMaintenanceGate.begin()
        DataMaintenanceGate.resetForTesting()
        assertFalse(DataMaintenanceGate.isActive())
    }
}
