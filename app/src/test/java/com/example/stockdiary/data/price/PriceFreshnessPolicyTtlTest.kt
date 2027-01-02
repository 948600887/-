package com.example.stockdiary.data.price

import com.example.stockdiary.common.PriceFreshnessPolicy
import java.time.LocalDate
import java.time.LocalDateTime
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 股票持久价动态 TTL 的交易日口径单测。
 *
 * 修的是：本文件原来自带一套「只数星期几」的判据，法定节假日的白天会被当成交易时段，
 * 于是 10-01 这样的日子每 5 分钟白请求一次。现在表内年份口径唯一来自
 * [com.example.stockdiary.data.contract.TradingCalendar]；表外年份（表过期）在行情刷新侧
 * 显式回落「只认周末」，避免 TTL=MAX 永久不刷新（快照落点侧另有保守闸门）。
 *
 * 纯函数：日期全部由入参注入，不碰时钟。
 */
class PriceFreshnessPolicyTtlTest {

    private fun at(date: String, hour: Int, minute: Int = 0): LocalDateTime =
        LocalDate.parse(date).atTime(hour, minute)

    @Test
    fun `交易日盘中仍是5分钟TTL`() {
        assertEquals(
            PriceFreshnessPolicy.STOCK_TRADING_TTL_MS,
            PriceFreshnessPolicy.stockPriceTtl(at("2026-11-30", 10, 0))
        )
        // 收盘价锚点之后不变：15:00 起锁到次日
        assertEquals(
            PriceFreshnessPolicy.STOCK_AFTER_CLOSE_TTL_MS,
            PriceFreshnessPolicy.stockPriceTtl(at("2026-11-30", 16, 0))
        )
        // 盘前
        assertEquals(
            PriceFreshnessPolicy.STOCK_PRE_MARKET_TTL_MS,
            PriceFreshnessPolicy.stockPriceTtl(at("2026-11-30", 8, 30))
        )
    }

    @Test
    fun `周末走周末TTL`() {
        assertEquals(
            PriceFreshnessPolicy.STOCK_WEEKEND_TTL_MS,
            PriceFreshnessPolicy.stockPriceTtl(at("2026-11-28", 10, 0)) // 周六
        )
        assertEquals(
            PriceFreshnessPolicy.STOCK_WEEKEND_TTL_MS,
            PriceFreshnessPolicy.stockPriceTtl(at("2026-11-29", 10, 0)) // 周日
        )
    }

    @Test
    fun `法定节假日的白天不再按交易时段白请求`() {
        // 2026-10-01 周四：内置表里是国庆首日，旧逻辑（只数星期几）会给出 5 分钟 TTL
        assertEquals(
            PriceFreshnessPolicy.STOCK_WEEKEND_TTL_MS,
            PriceFreshnessPolicy.stockPriceTtl(at("2026-10-01", 10, 0))
        )
        // 春节假期内的工作日：2026-02-16 周一
        assertEquals(
            PriceFreshnessPolicy.STOCK_WEEKEND_TTL_MS,
            PriceFreshnessPolicy.stockPriceTtl(at("2026-02-16", 10, 0))
        )
        // 2027-01-01 周五（跨年后第一件事）
        assertEquals(
            PriceFreshnessPolicy.STOCK_WEEKEND_TTL_MS,
            PriceFreshnessPolicy.stockPriceTtl(at("2027-01-01", 10, 0))
        )
    }

    @Test
    fun `表外年份回落为只认周末_行情保持刷新不会永久锁死`() {
        // 2028 年内置表覆盖不到：行情刷新侧必须仍是交易时段 TTL（不能变成 MAX 永久不刷新；
        // 快照落点侧有独立保守闸门，表过期不落点，不会因为刷新活跃而产出错误点）
        assertEquals(
            PriceFreshnessPolicy.STOCK_TRADING_TTL_MS,
            PriceFreshnessPolicy.stockPriceTtl(at("2028-03-06", 10, 0)) // 周一
        )
        assertEquals(
            PriceFreshnessPolicy.STOCK_WEEKEND_TTL_MS,
            PriceFreshnessPolicy.stockPriceTtl(at("2028-03-04", 10, 0)) // 周六
        )
        // 2027-12-31（表内最后一天）仍按表内交易日口径
        assertEquals(
            PriceFreshnessPolicy.STOCK_TRADING_TTL_MS,
            PriceFreshnessPolicy.stockPriceTtl(at("2027-12-31", 10, 0)) // 周五
        )
    }
}
