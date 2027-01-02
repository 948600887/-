package com.example.stockdiary.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

/**
 * 名称匹配的繁→简归一契约（2027-01-02 真机：繁体资产名导致商品基金被误标成纯债）。
 */
class NameMatchTextTest {

    @Test
    fun `繁体基金名归一为简体_商品与债券关键词能命中`() {
        assertEquals("国投白银LOF", NameMatchText.simplify("国投白銀LOF"))
        assertEquals("嘉实黄金LOF", NameMatchText.simplify("嘉实黃金LOF"))
        assertEquals("浦发转债A", NameMatchText.simplify("浦發轉債A"))
        assertEquals("货币基金", NameMatchText.simplify("貨幣基金"))
    }

    @Test
    fun `简体串原样返回_不改变内容`() {
        val plain = "国投瑞银白银期货(LOF)A"
        assertEquals(plain, NameMatchText.simplify(plain))
        assertSame(plain, NameMatchText.simplify(plain))
    }

    @Test
    fun `空串与未收录字符保持原样_不做同义或模糊匹配`() {
        assertEquals("", NameMatchText.simplify(""))
        assertEquals("囍", NameMatchText.simplify("囍"))
    }
}
