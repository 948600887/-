package com.example.stockdiary.data.repository

import com.example.stockdiary.database.Asset
import com.example.stockdiary.database.AssetType
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.atomic.AtomicLong

/**
 * 探测循环的端到端行为：预算、守卫、以及**三表一致改写**。
 *
 * ## 为什么用假库而不是真 Room
 *
 * 本项目没有 adb（`tools/check_invariants.py` 的 A7 锁 Room v18 也是同一原因），
 * 真 Room 需要 Robolectric/真机才能跑，单测里跑不了。而这里要钉死的恰恰是
 * 「改 symbol 的三张表必须一起改」——这是本任务最高风险点：`dividend.symbol` 与
 * `transactions.symbol` 都是字符串外键，漏改一处，用户的历史分红/流水当场失联，
 * 而且不报错、不崩溃。所以把「读」与「写」抽成两个端口
 * （[AmbiguousSymbolStore] / [SymbolRenamePort]），在这里用三张内存表替身跑，
 * 断言三张表的 symbol 始终一致；生产实现 [RoomSymbolRenamePort] 与它逐行对应
 * （同一个事务里 asset + dividend + transaction）。
 *
 * 网络一律假实现：绝不真连（此前有过「mock 复用 Response 导致 Jsoup 真联网」的事故）。
 */
class AmbiguousSymbolProbeRunTest {

    // ---- 三表假库 ----------------------------------------------------------

    private class FakeStore(
        val assets: MutableMap<Long, Asset>,
        val dividendDates: MutableMap<String, MutableList<String>>,
        val transactions: MutableMap<String, MutableList<String>>
    ) : AmbiguousSymbolStore, SymbolRenamePort {

        override suspend fun loadAssets(): List<Asset> = assets.values.toList()

        override suspend fun dividendDatesOf(symbol: String): Set<String> =
            dividendDates[symbol]?.toSet() ?: emptySet()

        /** 与 `RoomSymbolRenamePort` 对应：同一「事务」里改三张表。 */
        override suspend fun renameSymbol(
            assetId: Long,
            oldSymbol: String,
            newSymbol: String,
            newType: AssetType
        ) {
            val asset = assets.getValue(assetId)
            assets[assetId] = asset.copy(symbol = newSymbol, type = newType)
            if (oldSymbol != newSymbol) {
                dividendDates.remove(oldSymbol)?.let {
                    dividendDates.getOrPut(newSymbol) { mutableListOf() }.addAll(it)
                }
                transactions.remove(oldSymbol)?.let {
                    transactions.getOrPut(newSymbol) { mutableListOf() }.addAll(it)
                }
            }
        }
    }

    private class FakeProber(
        private val answers: Map<String, SourceProbe>,
        private val fallback: SourceProbe = SourceProbe.Miss("查无"),
        private val onCall: () -> Unit = {}
    ) : PriceProber {
        val calls = mutableListOf<String>()

        override suspend fun probe(code: String, type: AssetType): SourceProbe {
            onCall()
            calls.add(code)
            return answers[code] ?: fallback
        }
    }

    private fun asset(
        id: Long,
        symbol: String,
        type: AssetType = AssetType.FUND,
        name: String = symbol
    ) = Asset(
        id = id,
        name = name,
        type = type,
        symbol = symbol,
        account = "默认",
        balance = 1.0
    )

    private fun store(vararg assets: Asset) = FakeStore(
        assets = assets.associateBy { it.id }.toMutableMap(),
        dividendDates = mutableMapOf(),
        transactions = mutableMapOf()
    )

    private fun probe(
        store: FakeStore,
        prober: PriceProber,
        guard: AmbiguousProbeGuardStore = AmbiguousProbeGuardStore.inMemory(),
        failedAssetIds: Set<Long> = emptySet(),
        nowMillis: () -> Long = { 0L },
        roundBudgetMillis: Long = AMBIGUOUS_PROBE_ROUND_BUDGET_MS
    ) = AmbiguousSymbolProbe(
        store = store,
        renamer = store,
        prober = prober,
        guard = guard,
        failedAssetIds = failedAssetIds,
        nowMillis = nowMillis,
        roundBudgetMillis = roundBudgetMillis,
        perCandidateTimeoutMillis = AMBIGUOUS_PROBE_PER_CANDIDATE_TIMEOUT_MS
    )

    // ---- 用例 --------------------------------------------------------------

    @Test
    fun 唯一命中改符号时资产分红交易流水三张表的symbol必须一致() = runTest {
        val store = store(asset(1L, "fund_127110", AssetType.STOCK, "广核转债"))
        store.dividendDates["fund_127110"] = mutableListOf("2026-01-05", "2026-06-20")
        store.transactions["fund_127110"] = mutableListOf("t1", "t2")

        val prober = FakeProber(
            mapOf(
                "sz127110" to SourceProbe.Hit("有行情"),
                "sh127110" to SourceProbe.Miss("查无"),
                "127110" to SourceProbe.Miss("查无")
            )
        )
        val summary = probe(store, prober).run()

        assertEquals(1, summary.rewritten)
        assertEquals("sz127110", store.assets.getValue(1L).symbol)
        assertEquals(AssetType.STOCK, store.assets.getValue(1L).type)
        // 三张表一致：改了资产 symbol 而流水/分红没改，历史记录会整段失联
        assertTrue("分红必须跟着改名", store.dividendDates.containsKey("sz127110"))
        assertFalse("旧键必须清空", store.dividendDates.containsKey("fund_127110"))
        assertEquals(listOf("2026-01-05", "2026-06-20"), store.dividendDates["sz127110"])
        assertTrue("交易流水必须跟着改名", store.transactions.containsKey("sz127110"))
        assertFalse(store.transactions.containsKey("fund_127110"))
        assertEquals(listOf("t1", "t2"), store.transactions["sz127110"])
    }

    @Test
    fun 目标符号已被另一条资产占用时放弃_原数据一个字节都不动() = runTest {
        val store = store(
            asset(1L, "fund_127110", AssetType.STOCK, "广核转债"),
            asset(2L, "sz127110", AssetType.STOCK, "广核转债（另一条）")
        )
        store.dividendDates["fund_127110"] = mutableListOf("2026-01-05")
        store.transactions["fund_127110"] = mutableListOf("t1")

        val prober = FakeProber(
            mapOf(
                "sz127110" to SourceProbe.Hit("有行情"),
                "127110" to SourceProbe.Miss("查无")
            )
        )
        val summary = probe(store, prober).run()

        assertEquals("撞键必须放弃，不覆盖不合并", 0, summary.rewritten)
        assertEquals(1, summary.abandoned)
        assertEquals("fund_127110", store.assets.getValue(1L).symbol)
        assertEquals(AssetType.STOCK, store.assets.getValue(1L).type)
        assertEquals("sz127110", store.assets.getValue(2L).symbol)
        assertTrue(store.dividendDates.containsKey("fund_127110"))
        assertTrue(store.transactions.containsKey("fund_127110"))
    }

    @Test
    fun 分红同日撞唯一索引时放弃_不删用户的分红行() = runTest {
        // dividend 表有 (symbol,date) 唯一索引：新旧两边都有 2026-01-05，
        // 直接改名会撞索引。生产实现刻意用 renameSymbol 而不是 renameSymbolMerging
        // （后者靠 DELETE 让路），所以这里必须放弃。
        val store = store(asset(1L, "fund_127110", AssetType.STOCK, "广核转债"))
        store.dividendDates["fund_127110"] = mutableListOf("2026-01-05", "2026-03-01")
        store.dividendDates["sz127110"] = mutableListOf("2026-01-05")
        store.transactions["fund_127110"] = mutableListOf("t1")

        val prober = FakeProber(
            mapOf(
                "sz127110" to SourceProbe.Hit("有行情"),
                "127110" to SourceProbe.Miss("查无")
            )
        )
        val summary = probe(store, prober).run()

        assertEquals(0, summary.rewritten)
        assertEquals(1, summary.abandoned)
        assertEquals("fund_127110", store.assets.getValue(1L).symbol)
        assertEquals("旧分红一行都不能少", 2, store.dividendDates["fund_127110"]?.size)
        assertEquals("对方那行也不能被删", listOf("2026-01-05"), store.dividendDates["sz127110"])
    }

    @Test
    fun 双命中与双查无都不改资产_但记结论不再重复探测() = runTest {
        val store = store(
            asset(1L, "fund_127110", AssetType.FUND, "广核转债"),
            asset(2L, "sz003537", AssetType.FUND)
        )
        val prober = FakeProber(
            mapOf(
                "sz127110" to SourceProbe.Hit("有行情"),
                "127110" to SourceProbe.Hit("有净值"),   // 双命中
                "sz003537" to SourceProbe.Miss("查无"),
                "sh003537" to SourceProbe.Miss("查无"),
                "003537" to SourceProbe.Miss("查无")     // 双查无
            )
        )
        val guard = AmbiguousProbeGuardStore.inMemory()
        val first = probe(store, prober, guard).run()

        assertEquals(0, first.rewritten)
        assertEquals(1, first.bothHit)
        assertEquals(1, first.neitherHit)
        assertEquals("fund_127110", store.assets.getValue(1L).symbol)
        assertEquals(AssetType.FUND, store.assets.getValue(1L).type)
        assertEquals("sz003537", store.assets.getValue(2L).symbol)

        // 结论已记，第二次启动不再探测这两个资产
        val callsAfterFirst = prober.calls.size
        val second = probe(store, prober, guard).run()
        assertEquals(0, second.candidates)
        assertEquals("已判定的候选不该再打网络", callsAfterFirst, prober.calls.size)
    }

    @Test
    fun 网络失败不改资产且不记结论_下次启动还能重试() = runTest {
        val store = store(asset(1L, "fund_127110", AssetType.FUND))
        val prober = FakeProber(
            answers = emptyMap(),
            fallback = SourceProbe.Unknown("timeout")
        )
        val guard = AmbiguousProbeGuardStore.inMemory()
        val first = probe(store, prober, guard).run()

        assertEquals(0, first.rewritten)
        assertEquals(1, first.inconclusive)
        assertEquals("fund_127110", store.assets.getValue(1L).symbol)
        assertEquals("网络失败不能记成「已判定」", 1, guard.attempts(1L))
        assertFalse(guard.isSettled(1L))

        // 下次启动仍然参与探测
        val second = probe(store, prober, guard).run()
        assertEquals(1, second.candidates)
    }

    @Test
    fun 连续三次没有结论后停止探测_避免每轮启动白打网络() = runTest {
        val store = store(asset(1L, "fund_127110", AssetType.FUND))
        val prober = FakeProber(answers = emptyMap(), fallback = SourceProbe.Unknown("timeout"))
        val guard = AmbiguousProbeGuardStore.inMemory()

        // 前两次只是累计次数，不算结论：下次启动还要重试
        repeat(MAX_AMBIGUOUS_PROBE_ATTEMPTS - 1) { probe(store, prober, guard).run() }
        assertEquals(MAX_AMBIGUOUS_PROBE_ATTEMPTS - 1, guard.attempts(1L))
        assertFalse(guard.isSettled(1L))

        // 第三次达到上限：记结论
        probe(store, prober, guard).run()
        assertTrue("达到上限后记结论", guard.isSettled(1L))

        val callsBefore = prober.calls.size
        val after = probe(store, prober, guard).run()
        assertEquals(0, after.candidates)
        assertEquals("已放弃的资产不该再探测", callsBefore, prober.calls.size)
    }

    @Test
    fun 整轮预算用尽后剩余候选留到下次() = runTest {
        val store = store(
            asset(1L, "fund_127110", AssetType.STOCK),
            asset(2L, "sz003537", AssetType.FUND)
        )
        // 假时钟：每发一次请求走 4 秒，一条候选要发 3 次 = 12 秒 > 10 秒整轮预算。
        // 用 AtomicLong 而不是普通 var：三个源是并发探测的，普通 var 的 += 会丢更新，
        // 时钟可能只走到 4 秒，预算永远不会被触发（这个用例就变成了假绿）。
        val clock = AtomicLong(0L)
        val prober = FakeProber(
            mapOf(
                "sz127110" to SourceProbe.Hit("有行情"),
                "sz003537" to SourceProbe.Hit("有行情")
            ),
            onCall = { clock.addAndGet(4_000L) }
        )
        val guard = AmbiguousProbeGuardStore.inMemory()
        val summary = probe(store, prober, guard, nowMillis = { clock.get() }).run()

        assertEquals("第一条必须修掉", 1, summary.rewritten)
        assertEquals("第二条被预算截断", 1, summary.truncated)
        assertEquals(listOf("fund_127110 → sz127110(STOCK)"), summary.changes)
        assertEquals("sz127110", store.assets.getValue(1L).symbol)
        // 被截断的候选不记结论，下次启动继续
        assertFalse(guard.isSettled(2L))
        assertEquals("sz003537", store.assets.getValue(2L).symbol)
    }

    @Test
    fun 同一轮内后一条候选会看到前一条刚改出来的符号() = runTest {
        // 两条都指向 sz127110：第一条（fund_127110）先改成 sz127110 + STOCK，
        // 第二条（sh127110）再撞上去必须放弃，否则库里会出现两行 sz127110
        // （快照按 symbol 分组会把持仓算错）。
        val store = store(
            asset(1L, "fund_127110", AssetType.FUND),
            asset(2L, "sh127110", AssetType.FUND)
        )
        val prober = FakeProber(
            mapOf(
                "sz127110" to SourceProbe.Hit("有行情"),
                "sh127110" to SourceProbe.Miss("查无"),
                "127110" to SourceProbe.Miss("查无")
            )
        )
        val summary = probe(store, prober).run()

        assertEquals(1, summary.rewritten)
        assertEquals(1, summary.abandoned)
        assertEquals("不能出现两行同符号", 1, store.assets.values.count { it.symbol == "sz127110" })
    }

    @Test
    fun 实测结论与现状一致时不算改动() = runTest {
        // fund_127110 实测确实是基金：形态与类型都对，不该写库也不该算「放弃」
        val store = store(asset(1L, "fund_127110", AssetType.FUND))
        val prober = FakeProber(
            mapOf(
                "127110" to SourceProbe.Hit("有净值"),
                "sh127110" to SourceProbe.Miss("查无"),
                "sz127110" to SourceProbe.Miss("查无")
            )
        )
        val summary = probe(store, prober).run()

        assertEquals(0, summary.rewritten)
        assertEquals(1, summary.unchanged)
        assertEquals(0, summary.abandoned)
        assertEquals("fund_127110", store.assets.getValue(1L).symbol)
        assertEquals(AssetType.FUND, store.assets.getValue(1L).type)
    }

    @Test
    fun 汇总日志包含候选改动跳过与耗时四类信息() {
        val summary = AmbiguousProbeSummary(
            candidates = 3,
            rewritten = 1,
            unchanged = 0,
            bothHit = 1,
            neitherHit = 1,
            inconclusive = 0,
            abandoned = 0,
            truncated = 0,
            elapsedMillis = 1234
        )
        val line = summary.toLogLine()
        assertTrue(line.contains("候选 3 个"))
        assertTrue(line.contains("改动 1 条"))
        assertTrue(line.contains("跳过 2 条"))
        assertTrue(line.contains("双命中 1"))
        assertTrue(line.contains("双查无 1"))
        assertTrue(line.contains("耗时 1234ms"))
        assertFalse("没有改动就不该有明细段", line.contains("改动明细"))

        val withChanges = summary.copy(changes = listOf("fund_127110 → sz127110(STOCK)"))
        assertTrue(withChanges.toLogLine().contains("改动明细 fund_127110 → sz127110(STOCK)"))
    }

    @Test
    fun 符号没变的改写不动流水() = runTest {
        // sz127110 从 FUND 改成 STOCK：symbol 不变，流水/分红不该被碰
        val store = store(asset(1L, "sz127110", AssetType.FUND, "广核转债"))
        store.transactions["sz127110"] = mutableListOf("t1")
        val prober = FakeProber(mapOf("sz127110" to SourceProbe.Hit("有行情")))
        val summary = probe(store, prober).run()

        assertEquals(1, summary.rewritten)
        assertEquals(AssetType.STOCK, store.assets.getValue(1L).type)
        assertEquals("sz127110", store.assets.getValue(1L).symbol)
        assertEquals(listOf("t1"), store.transactions["sz127110"])
        assertNull(store.transactions["fund_127110"])
    }

    @Test
    fun 探测入口接在全部一次性修复与快照去重之后_且不走runAssetRepair脚手架() {
        val app = File("src/main/java/com/example/stockdiary/StockDiaryApplication.kt").readText()
        val dedup = app.indexOf("repairDuplicateSnapshots()")
        val probe = app.indexOf("container.assetRepository.probeAmbiguousSymbols()")
        assertTrue("源码里找不到两处调用（dedup=$dedup probe=$probe）", dedup >= 0 && probe >= 0)
        // 探测读的是修复后的形态，判撞键依赖已经迁移好的分红行 → 必须排在最后
        assertTrue("歧义符号探测必须排在快照去重之后", dedup < probe)

        val repo = File("src/main/java/com/example/stockdiary/data/repository/AssetRepository.kt").readText()
        assertTrue(
            "探测必须自己实现，不能套用同步纯函数脚手架",
            repo.contains("suspend fun probeAmbiguousSymbols(): AmbiguousProbeSummary = ambiguousSymbolProbe.run()")
        )
        assertFalse(
            "探测不得接入 runAssetRepair（那个契约是同步纯函数 + 幂等 + 可重放）",
            repo.contains("probeAmbiguousSymbols(): AmbiguousProbeSummary = symbolRepairRunner")
        )
    }
}
