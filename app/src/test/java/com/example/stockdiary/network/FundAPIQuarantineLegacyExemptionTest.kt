package com.example.stockdiary.network

import java.time.DayOfWeek
import java.time.LocalDate
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * fundmobapi 串号静默窗内 **legacy 护栏豁免** 的回归（2027-01-02）。
 *
 * 静默窗（[FundMobileGuard.QUARANTINE_MS] = 15min）内轻量源被整体跳过，legacy
 * （fund.eastmoney.com，与 fundmobapi.eastmoney.com 不同域名/不同出口配额）是
 * 唯一的新鲜净值来源。此时两个 legacy 护栏要**豁免「拒绝」**，否则净值会停在
 * 旧值 15 分钟 —— 延迟是数据正确性问题，护栏是成本问题，成本让位于正确性：
 *
 * 1. per-fund 30min 下载节流（[shouldThrottleNavDownloadUnlessQuarantined]）：
 *    静默窗内不拦截；非静默期与现状完全一致。
 * 2. **不动**的底线：HostTrafficGate（HOST_FUND_LEGACY 2/s + 45min 熔断）在静默窗内
 *    照常生效，豁免绝不绕过它。
 *
 * 豁免路径走正常下载流程，persistNav 照常推进 fetchedAt —— 静默窗结束后第一次
 * 正常请求不会被旧时间戳顶掉（见 `静默窗豁免节流后_下载成功照常推进fetchedAt`）。
 */
class FundAPIQuarantineLegacyExemptionTest {

    /** 与 FundNavCachePolicyTest 同一套配套日期，钉死「我认为的星期」。 */
    private val wednesday = DayOfWeek.WEDNESDAY

    private val today = "2026-10-14"

    /** 指定日期 + 时刻 → 毫秒时间戳（系统时区），构造假时间节流用例。 */
    private fun epochAt(date: String, hour: Int, minute: Int): Long {
        return LocalDate.parse(date)
            .atTime(hour, minute)
            .atZone(java.time.ZoneId.systemDefault())
            .toInstant()
            .toEpochMilli()
    }

    @Before
    fun setUp() {
        FundAPI.resetNavSourcesForTest()
        FundAPI.init(null)
    }

    @After
    fun tearDown() {
        FundAPI.init(null)
        FundAPI.resetNavSourcesForTest()
    }

    private fun fundInfo(code: String, name: String, date: String) = FundAPI.FundInfo(
        name = name,
        code = code,
        price = 1.2345,
        netWorth = 1.2345,
        changePercent = null,
        date = date
    )

    /** 十分钟前刚下载过、净值日期很旧的库存行：非静默期必被 30min 节流顶回。 */
    private fun stalePersistedRow(nowMillis: Long) = FundNavSnapshot(
        code = "016718",
        name = "测试基金",
        nav = 1.0,
        navDate = "2020-01-01", // 日期足够旧：任何复用窗口都不命中，一定走到节流判定
        fetchedAt = nowMillis - 10 * 60 * 1000L
    )

    /** 可记录 upsert 的端口假实现：验证豁免路径照常推进 fetchedAt。 */
    private class RecordingNavStore(private val row: FundNavSnapshot?) : FundNavCacheStore {
        val upserted = mutableListOf<FundNavSnapshot>()
        override suspend fun get(code: String): FundNavSnapshot? = row
        override suspend fun upsert(row: FundNavSnapshot) {
            upserted += row
        }
        override suspend fun clear() = Unit
    }

    // ==================== a) 静默窗激活：30min 节流不拦截（假时间） ====================

    @Test
    fun `节流判定_静默窗激活时_30分钟内刚下过也不节流`() {
        val fetchedAt = epochAt(today, 10, 0)
        val now = fetchedAt + 10 * 60 * 1000L
        assertFalse(
            "静默窗内 legacy 是唯一新鲜来源，节流必须放行",
            shouldThrottleNavDownloadUnlessQuarantined(
                quarantined = true,
                today = today,
                dayOfWeek = wednesday,
                hourOfDay = 10,
                fetchedAt = fetchedAt,
                nowMillis = now
            )
        )
    }

    @Test
    fun `节流判定_静默窗激活时_任何时刻都不节流_含16点前各档`() {
        val fetchedAt = epochAt(today, 9, 30)
        for (minute in listOf(1L, 15L, 29L)) {
            assertFalse(
                shouldThrottleNavDownloadUnlessQuarantined(
                    quarantined = true,
                    today = today,
                    dayOfWeek = wednesday,
                    hourOfDay = 9,
                    fetchedAt = fetchedAt,
                    nowMillis = fetchedAt + minute * 60 * 1000L
                )
            )
        }
    }

    // ==================== b) 非静默期：与现状完全一致 ====================

    @Test
    fun `节流判定_非静默期与现状节流口径完全一致`() {
        // 同一组假时间参数，豁免函数（quarantined=false）必须与原函数逐条相等，
        // 钉死「豁免只作用于静默窗，非静默期一个分支都不改」。
        val fetchedAt = epochAt(today, 10, 0)
        val cases = listOf(
            // 10 分钟前刚下过 → 节流
            fetchedAt + 10 * 60 * 1000L,
            // 29 分 59 秒 → 仍在节流窗内
            fetchedAt + 29 * 60 * 1000L + 59_000L,
            // 满 30 分钟 → 不节流
            fetchedAt + 30 * 60 * 1000L,
            // 时钟回拨 → 不节流
            fetchedAt - 5 * 60 * 1000L,
            // 从未下载过 → 不节流
            0L
        )
        for (now in cases) {
            assertEquals(
                shouldThrottleNavDownload(
                    today = today,
                    dayOfWeek = wednesday,
                    hourOfDay = 10,
                    fetchedAt = fetchedAt,
                    nowMillis = now
                ),
                shouldThrottleNavDownloadUnlessQuarantined(
                    quarantined = false,
                    today = today,
                    dayOfWeek = wednesday,
                    hourOfDay = 10,
                    fetchedAt = fetchedAt,
                    nowMillis = now
                )
            )
        }
    }

    @Test
    fun `节流判定_非静默期_16点后照旧不节流`() {
        val fetchedAt = epochAt(today, 15, 55)
        assertFalse(
            shouldThrottleNavDownloadUnlessQuarantined(
                quarantined = false,
                today = today,
                dayOfWeek = wednesday,
                hourOfDay = 16,
                fetchedAt = fetchedAt,
                nowMillis = fetchedAt + 10 * 60 * 1000L
            )
        )
    }

    // ==================== 豁免路径集成：节流放行 + fetchedAt 照常推进 ====================

    @Test
    fun `静默窗豁免节流后_legacy照常下载且不标stale`() = runBlocking {
        val store = RecordingNavStore(stalePersistedRow(System.currentTimeMillis()))
        FundAPI.init(store)
        var lightweightCalls = 0
        var legacyCalls = 0
        FundAPI.lightweightNavSource = {
            lightweightCalls++
            fundInfo(it, "轻量源基金", LocalDate.now().toString())
        }
        FundAPI.legacyNavSource = {
            legacyCalls++
            fundInfo(it, "legacy源基金", LocalDate.now().toString())
        }
        FundMobileGuard.markIdentityMismatch("fund_nav", "016718", "161226")
        assertTrue(FundMobileGuard.isQuarantined())

        val result = FundAPI.getFundInfoWithCache("016718")

        val info = result.getOrNull()
        assertNotNull("静默窗内节流豁免后应由 legacy 拿到净值", info)
        assertFalse("豁免拿到的是刚下载的新值，绝不是 isStale 的旧值", info!!.isStale)
        assertEquals("静默窗内不应请求轻量源", 0, lightweightCalls)
        assertEquals("豁免后 legacy 应真实下载一次", 1, legacyCalls)
        assertEquals(
            "豁免路径应走正常 persistNav 写库（而不是复用/节流分支直接返回）",
            1, store.upserted.size
        )
    }

    @Test
    fun `静默窗豁免节流后_下载成功照常推进fetchedAt`() = runBlocking {
        val before = System.currentTimeMillis() - 10 * 60 * 1000L
        val store = RecordingNavStore(stalePersistedRow(before))
        FundAPI.init(store)
        FundAPI.legacyNavSource = {
            fundInfo(it, "legacy源基金", LocalDate.now().toString())
        }
        FundMobileGuard.markIdentityMismatch("fund_nav", "016718", "161226")

        FundAPI.getFundInfoWithCache("016718")

        assertEquals("豁免路径应走正常 persistNav 写库", 1, store.upserted.size)
        val row = store.upserted.single()
        assertTrue(
            "fetchedAt 必须推进到本次下载时刻（否则静默窗结束后第一次正常请求又被旧时间戳顶掉）",
            row.fetchedAt >= before + 10 * 60 * 1000L
        )
    }

    // ==================== c) 静默窗内 HostTrafficGate 熔断仍生效 ====================

    @Test
    fun `静默窗内_legacy熔断仍生效_不豁免HostTrafficGate`() = runBlocking {
        var legacyCalls = 0
        FundAPI.legacyNavSource = {
            legacyCalls++
            fundInfo(it, "legacy源基金", LocalDate.now().toString())
        }
        FundMobileGuard.markIdentityMismatch("fund_nav", "016718", "161226")
        // 防封号底线：HOST_FUND_LEGACY 2/s + 45min 熔断在静默窗内照常生效
        HostTrafficGate.markThrottled(
            HostTrafficGate.HOST_FUND_LEGACY,
            "nav-legacy:016718",
            HostTrafficGate.THROTTLE_HTTP_CODE
        )
        assertTrue(HostTrafficGate.isBlocked(HostTrafficGate.HOST_FUND_LEGACY))

        val info = FundAPI.fetchFundInfo("016718")

        assertNull("熔断期内即使静默窗豁免也绝不能发 legacy 请求", info)
        assertEquals("熔断是底线，豁免分支不得绕过", 0, legacyCalls)
        assertTrue(
            "熔断剩余时间应来自 45min 窗口",
            HostTrafficGate.remainingCooldownSeconds(HostTrafficGate.HOST_FUND_LEGACY) > 0
        )
    }
}
