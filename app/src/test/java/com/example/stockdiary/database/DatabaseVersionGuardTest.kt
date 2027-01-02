package com.example.stockdiary.database

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/** 升级前备份的命名与初始状态契约（v19 修复：不再写死 v18、默认不阻断）。 */
class DatabaseVersionGuardTest {

    @Test
    fun `备份文件名按支持版本命名_不再写死v18`() {
        assertEquals("stock_diary_db.pre_v19.bak", DatabaseVersionGuard.backupDbNameFor(19))
    }

    @Test
    fun `未触发高版本检测前不处于阻断态`() {
        assertFalse(DatabaseVersionGuard.isHighVersionBlocked())
    }
}
