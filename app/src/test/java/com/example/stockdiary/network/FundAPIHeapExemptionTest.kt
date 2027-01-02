package com.example.stockdiary.network

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [shouldRejectLegacyDownloadForHeap] 堆水位护栏 × 串号静默窗豁免的真值表（2027-01-02）。
 *
 * 钉死三条：
 * 1. 堆超水位 + 非静默 → 拒绝（护栏与 2026-12-31 LMK 扫尾前完全一致）；
 * 2. 堆超水位 + 静默窗中 → 放行（静默窗内 legacy 是唯一新鲜净值来源，成本让位于正确性；
 *    豁免的只是「直接拒绝」，并发闸与熔断照常）；
 * 3. 堆未超水位 → 放行（无论是否静默，与现状一致）。
 *
 * 抽成纯函数的意义：护栏本体埋在 `fetchFundInfoLegacy` 的 `withPermit` 深处，
 * 直接驱动它需要 mock 整条网络链路；纯函数把「水位 × 静默 → 是否拒绝」这条
 * 决策逻辑单独钉死，实现处只负责取值与执行。
 */
class FundAPIHeapExemptionTest {

    @Test
    fun `堆超水位且非静默窗_拒绝legacy下载`() {
        assertTrue(
            "护栏语义不变：堆超水位、不在静默窗时必须拒绝",
            shouldRejectLegacyDownloadForHeap(heapOverWatermark = true, quarantined = false)
        )
    }

    @Test
    fun `堆超水位但在静默窗中_豁免拒绝照常放行`() {
        assertFalse(
            "静默窗豁免：堆超水位也让 legacy 下载放行，净值不在静默窗里停在旧值",
            shouldRejectLegacyDownloadForHeap(heapOverWatermark = true, quarantined = true)
        )
    }

    @Test
    fun `堆未超水位_一律放行与是否静默无关`() {
        assertFalse(
            "堆未超水位：非静默期照常下载",
            shouldRejectLegacyDownloadForHeap(heapOverWatermark = false, quarantined = false)
        )
        assertFalse(
            "堆未超水位：静默期同样放行（豁免与否都不影响）",
            shouldRejectLegacyDownloadForHeap(heapOverWatermark = false, quarantined = true)
        )
    }
}
