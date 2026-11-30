package com.example.stockdiary.ui.dialogs

import com.example.stockdiary.database.Asset
import com.example.stockdiary.database.AssetType
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [duplicateHoldingWarning] 的判定口径与文案单测。
 *
 * 钉死两件事：
 * 1. 判定与保存时的合并口径一致——只按 (symbol, account)，**不带 type 过滤**。
 *    加 type 过滤会出现「提示不出现、保存却悄悄并进已有资产」的静默合并。
 * 2. 文案明确“不记交易流水”：产品定位是资产展示，不能承诺“记一笔买入”。
 */
class AddAssetDuplicateWarningTest {

    private fun asset(
        type: AssetType = AssetType.STOCK,
        symbol: String? = "sh600519",
        account: String = "华泰"
    ) = Asset(
        name = "测试持仓",
        type = type,
        symbol = symbol,
        account = account,
        balance = 100.0
    )

    @Test
    fun `同代码同账户但类型不同也要提示_不能静默合并`() {
        // 存量是股票，新增按基金录入同一个 6 位代码：
        // 保存时 addOrUpdateStockAsset 只按 symbol + account 查找，会并进已有资产，
        // 因此提示必须同样出现，否则用户以为新建了一条、实际被悄悄合并。
        val existing = listOf(asset(type = AssetType.STOCK, symbol = "sh600519"))
        val warning = duplicateHoldingWarning(AssetType.FUND, "600519", "华泰", existing)
        assertTrue(warning != null)
    }

    @Test
    fun `文案不承诺记一笔买入_明确不记交易流水`() {
        val existing = listOf(asset())
        val warning = duplicateHoldingWarning(AssetType.STOCK, "600519", "华泰", existing)
        requireNotNull(warning)
        assertFalse(warning.contains("记一笔买入"))
        assertTrue(warning.contains("不记交易流水"))
    }

    @Test
    fun `不同账户不提示`() {
        val existing = listOf(asset(account = "华泰"))
        assertNull(duplicateHoldingWarning(AssetType.STOCK, "600519", "招商", existing))
    }

    @Test
    fun `加密货币提示覆盖原持仓且不记交易`() {
        val existing = listOf(asset(type = AssetType.CRYPTO, symbol = "BTCUSDT", account = "币安"))
        val warning = duplicateHoldingWarning(AssetType.CRYPTO, "BTC-USDT", "币安", existing)
        requireNotNull(warning)
        assertTrue(warning.contains("覆盖原持仓"))
        assertTrue(warning.contains("不记交易"))
    }

    @Test
    fun `代码或账户为空不提示`() {
        val existing = listOf(asset())
        assertNull(duplicateHoldingWarning(AssetType.STOCK, "", "华泰", existing))
        assertNull(duplicateHoldingWarning(AssetType.STOCK, "600519", "", existing))
    }
}
