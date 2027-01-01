package com.example.stockdiary.ui.dialogs

import com.example.stockdiary.database.Asset
import com.example.stockdiary.database.AssetType
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EditAssetIdentityTest {

    private val stock = Asset(
        id = 1,
        name = "茅台",
        type = AssetType.STOCK,
        symbol = "sh600519",
        account = "a",
        balance = 100.0,
        purchasePrice = 1000.0,
        currentPrice = 1100.0
    )

    @Test
    fun `代码变化时判定为身份变化需清空现价和万份收益`() {
        assertTrue(isEditIdentityChanged(stock, AssetType.STOCK, "sh600520"))
    }

    @Test
    fun `类型变化时判定为身份变化`() {
        assertTrue(isEditIdentityChanged(stock, AssetType.FUND, "sh600519"))
    }

    @Test
    fun `代码和类型都未变时不清空现价`() {
        assertFalse(isEditIdentityChanged(stock, AssetType.STOCK, "sh600519"))
    }

    @Test
    fun `基金改代码时覆盖百万份收益一并清空`() {
        val fund = stock.copy(type = AssetType.FUND, symbol = "110011", currentPrice = 1.5, millionCopiesIncome = 0.5)
        assertTrue(isEditIdentityChanged(fund, AssetType.FUND, "110022"))
        assertFalse(isEditIdentityChanged(fund, AssetType.FUND, "110011"))
    }
}
