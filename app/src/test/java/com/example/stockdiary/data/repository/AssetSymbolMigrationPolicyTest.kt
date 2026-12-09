package com.example.stockdiary.data.repository

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 手动改资产代码时的历史记录（分红 + 交易流水）迁移规则回归。
 *
 * 只有「6 位代码相同 + 大类相同」的形态纠正才迁移；
 * 换成另一只标的（代码不同/跨大类）不迁移——否则会把旧标的历史记录搬到新标的头上，
 * 这正是 161226/160719 被污染的来源之一。
 */
class AssetSymbolMigrationPolicyTest {

    @Test
    fun `同代码补前缀或换市场前缀_允许迁移`() {
        assertTrue(AssetSymbolMigrationPolicy.shouldMigrateHistory("160719", "fund_160719"))
        assertTrue(AssetSymbolMigrationPolicy.shouldMigrateHistory("sz160719", "fund_160719"))
        assertTrue(AssetSymbolMigrationPolicy.shouldMigrateHistory("sz160719", "sh160719"))
        assertTrue(AssetSymbolMigrationPolicy.shouldMigrateHistory("600519", "sh600519"))
    }

    @Test
    fun `换成另一只标的_禁止迁移`() {
        assertFalse(AssetSymbolMigrationPolicy.shouldMigrateHistory("sz161226", "sz160719"))
        assertFalse(AssetSymbolMigrationPolicy.shouldMigrateHistory("fund_160719", "fund_007161"))
        assertFalse(AssetSymbolMigrationPolicy.shouldMigrateHistory("sh600519", "sz000001"))
    }

    @Test
    fun `同代码但跨大类_禁止迁移`() {
        // 600519 是股票代码；加了 fund_ 前缀就会被当成场外基金，不能把股票分红搬过去
        assertFalse(AssetSymbolMigrationPolicy.shouldMigrateHistory("sh600519", "fund_600519"))
    }

    @Test
    fun `非 6 位代码或空值_禁止迁移`() {
        assertFalse(AssetSymbolMigrationPolicy.shouldMigrateHistory("usSPY", "usQQQ"))
        assertFalse(AssetSymbolMigrationPolicy.shouldMigrateHistory(null, "sz160719"))
        assertFalse(AssetSymbolMigrationPolicy.shouldMigrateHistory("sz160719", null))
        assertFalse(AssetSymbolMigrationPolicy.shouldMigrateHistory("  ", "sz160719"))
        // 代码没变时本条规则不触发（调用方也不会进入迁移分支）
        assertFalse(AssetSymbolMigrationPolicy.shouldMigrateHistory("sz160719", "sz160719"))
    }

    @Test
    fun `六位代码提取兼容各种前缀`() {
        assertEquals("160719", AssetSymbolMigrationPolicy.sixDigitCode("sz160719"))
        assertEquals("160719", AssetSymbolMigrationPolicy.sixDigitCode("fund_160719"))
        assertEquals("600519", AssetSymbolMigrationPolicy.sixDigitCode("sh600519"))
        assertNull(AssetSymbolMigrationPolicy.sixDigitCode("usSPY"))
        assertNull(AssetSymbolMigrationPolicy.sixDigitCode("btc"))
    }
}
