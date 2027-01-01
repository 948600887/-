package com.example.stockdiary.ui.components

import com.example.stockdiary.database.Asset
import com.example.stockdiary.database.AssetType
import org.junit.Assert.assertEquals
import org.junit.Test

class AssetCardDisplayTest {

    @Test
    fun `信用卡负债类型按 isDebt 取正展示`() {
        val card = Asset(
            id = 1, name = "信用卡", type = AssetType.CREDIT_CARD,
            account = "银行", balance = 5000.0
        )
        assertEquals(5000.0, assetCardDisplayValueCny(card), 1e-9)
    }

    @Test
    fun `loan 借币负余额按 isDebt 取正展示_与组头口径一致`() {
        val loan = Asset(
            id = 2, name = "借币", type = AssetType.CRYPTO, symbol = "USDT#loan",
            account = "币安", balance = -50.0, currentPrice = 7.0
        )
        // 旧口径 type.isLiability=false 会让它原样显示 -350，与负债组头取正不一致
        assertEquals(350.0, assetCardDisplayValueCny(loan), 1e-9)
    }

    @Test
    fun `普通资产保持原值不取正`() {
        val stock = Asset(
            id = 3, name = "股票", type = AssetType.STOCK, symbol = "sh600900",
            account = "默认", balance = 100.0, currentPrice = 10.0
        )
        assertEquals(1000.0, assetCardDisplayValueCny(stock), 1e-9)
    }
}
