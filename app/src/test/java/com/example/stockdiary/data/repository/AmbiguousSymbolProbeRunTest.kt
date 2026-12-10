package com.example.stockdiary.data.repository

import android.content.SharedPreferences
import com.example.stockdiary.database.Asset
import com.example.stockdiary.database.AssetType
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * 探测循环的端到端行为：预算、守卫、名称证据、以及**三表一致改写**。
 *
 * ## 这里的 renamer 是**生产实现**，不是假实现
 *
 * 本任务标为「最高风险点」的是 `dividend.symbol` / `transactions.symbol` 是字符串外键：
 * 改资产 symbol 而漏改任一张表，用户的历史分红/流水当场失联（不报错、不崩溃，
 * 只表现为「这只标的没有历史记录」）。
 *
 * 早先版本让假 store 自己实现了一份三表级联 —— 于是「删掉生产实现里 `renameDividend`
 * 那一行，全部用例仍然全绿」，最高风险点成了唯一零覆盖点。
 *
 * 现在注入链是：[AmbiguousSymbolProbe] → **真的** [RoomSymbolRenamePort] →
 * 记录型假 [SymbolCascadeDao] → 内存三张表。生产实现里删掉任意一条级联调用，
 * 内存表就不会跟着改名，下列断言直接红。
 *
 * ## 为什么用假 DAO 而不是真 Room
 *
 * 真 Room 要 Robolectric/真机，本项目没有 adb（`tools/check_invariants.py` 的 A7）。
 * 网络同样一律假实现：绝不真连（此前有过「mock 复用 Response 导致 Jsoup 真联网」的事故）。
 */
class AmbiguousSymbolProbeRunTest {

    // ---- 内存三表 + 记录型级联 DAO ------------------------------------------

    /** 三张表的假库。生产实现改的是 Room，这里改的是这三张内存表。 */
    private class FakeTables {
        val assets = mutableMapOf<Long, Asset>()
        val dividendDates = mutableMapOf<String, MutableList<String>>()
        val transactions = mutableMapOf<String, MutableList<String>>()

        /** [RoomSymbolRenamePort] 实际下发到 DAO 的**生效**调用，按顺序记录。 */
        val cascadeCalls = mutableListOf<String>()

        /** 条件更新被调用了几次（含命中 0 行的那次，用于断言「试过但没写」）。 */
        var assetUpdateAttempts = 0
    }

    /**
     * 假 store。除读表外还能在「判定阶段」插入副作用，用来模拟判定与落库之间的并发窗口
     * （复审第 1 条）：[checkSymbolRename] 读 [dividendDatesOf] 时才发生，而真正的写库在
     * `renameSymbol` 之后 —— 正是在这个空档里用户可能改了资产 / 新增了同 symbol 的资产。
     */
    private class FakeStore(
        private val tables: FakeTables,
        private val onDividendDates: (String) -> Unit = {}
    ) : AmbiguousSymbolStore {
        override suspend fun loadAssets(): List<Asset> = tables.assets.values.toList()

        override suspend fun dividendDatesOf(symbol: String): Set<String> {
            onDividendDates(symbol)
            return tables.dividendDates[symbol]?.toSet() ?: emptySet()
        }
    }

    /**
     * 记录型级联 DAO：把生产的写操作落到内存三张表上，并逐条记账。
     *
     * 条件更新按**真 SQL 的语义**实现（`WHERE id AND symbol = :oldSymbol` 命中 0 行就返回 0），
     * 目标符号复查按 `SELECT COUNT(*)` 的语义实现。这样「用户改了资产」「用户新增了同符号」
     * 可以用改内存表来模拟，不必真开两个线程。
     */
    private class RecordingCascadeDao(private val tables: FakeTables) : SymbolCascadeDao {

        override suspend fun updateAssetSymbolAndType(
            assetId: Long,
            oldSymbol: String,
            symbol: String,
            type: AssetType,
            updateTime: Long
        ): Int {
            tables.assetUpdateAttempts++
            val asset = tables.assets[assetId] ?: return 0
            // 真 SQL 是 `WHERE id = :id AND symbol = :oldSymbol`：symbol 已被改过就命中 0 行
            if (asset.symbol != oldSymbol) return 0
            tables.cascadeCalls += "asset:$assetId:$symbol:$type"
            tables.assets[assetId] = asset.copy(symbol = symbol, type = type)
            return 1
        }

        override suspend fun countAssetsWithSymbol(symbol: String, excludeAssetId: Long): Int =
            tables.assets.values.count { it.id != excludeAssetId && it.symbol == symbol }

        override suspend fun renameDividend(oldSymbol: String, newSymbol: String) {
            tables.cascadeCalls += "dividend:$oldSymbol->$newSymbol"
            tables.dividendDates.remove(oldSymbol)?.let {
                tables.dividendDates.getOrPut(newSymbol) { mutableListOf() }.addAll(it)
            }
        }

        override suspend fun renameTransaction(oldSymbol: String, newSymbol: String) {
            tables.cascadeCalls += "transaction:$oldSymbol->$newSymbol"
            tables.transactions.remove(oldSymbol)?.let {
                tables.transactions.getOrPut(newSymbol) { mutableListOf() }.addAll(it)
            }
        }
    }

    private class FakeProber(
        private val answers: Map<String, SourceProbe>,
        private val fallback: SourceProbe = SourceProbe.Miss("查无"),
        private val onCall: () -> Unit = {}
    ) : PriceProber {
        /**
         * 必须是并发安全的容器。
         *
         * `probeOne` 用三个 `async` 从 IO 池并发探测 sh / sz / fund，普通 `ArrayList`
         * 的 `add` 并发下会抛 `ArrayIndexOutOfBoundsException`（或静默丢元素），
         * 而 `safeProbe` 的 `catch (Exception)` 会把它吞成 `Unknown` —— 判定中途换道，
         * 于是出现「同一份代码跑 7 次偶发 1 次红、且报的是无关用例」的抖动。
         * 断言只依赖 `contains` 与 `size`、不依赖顺序，故用 CopyOnWriteArrayList。
         */
        val calls = CopyOnWriteArrayList<String>()

        override suspend fun probe(code: String, type: AssetType): SourceProbe {
            onCall()
            calls.add(code)
            return answers[code] ?: fallback
        }
    }

    private fun probe(
        tables: FakeTables,
        prober: PriceProber,
        guard: AmbiguousProbeGuardStore = AmbiguousProbeGuardStore.inMemory(),
        failedAssetIds: Set<Long> = emptySet(),
        nowMillis: () -> Long = { 0L },
        roundBudgetMillis: Long = AMBIGUOUS_PROBE_ROUND_BUDGET_MS,
        // 判定阶段（checkSymbolRename 读分红日期时）插入的副作用：
        // 用来模拟「判定之后、落库之前」用户改了资产 / 新增了同 symbol 的资产
        onDividendDates: (String) -> Unit = {},
        // 单候选超时：默认走生产常量，超时用例注入 50ms 把 3s 预算压成可观测
        perCandidateTimeoutMillis: Long = AMBIGUOUS_PROBE_PER_CANDIDATE_TIMEOUT_MS
    ) = AmbiguousSymbolProbe(
        store = FakeStore(tables, onDividendDates),
        // 生产实现 + 直通事务执行器：级联逻辑跑的是真代码，只有 DAO 与事务边界是假的
        renamer = RoomSymbolRenamePort(RecordingCascadeDao(tables)) { block -> block() },
        prober = prober,
        guard = guard,
        failedAssetIds = failedAssetIds,
        nowMillis = nowMillis,
        roundBudgetMillis = roundBudgetMillis,
        perCandidateTimeoutMillis = perCandidateTimeoutMillis
    )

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

    private fun tables(vararg assets: Asset) = FakeTables().apply {
        assets.forEach { this.assets[it.id] = it }
    }

    // ---- 三表一致 ----------------------------------------------------------

    @Test
    fun 唯一命中改符号时资产分红交易流水三张表的symbol必须一致() = runTest {
        val tables = tables(asset(1L, "fund_127110", AssetType.STOCK, "广核转债"))
        tables.dividendDates["fund_127110"] = mutableListOf("2026-01-05", "2026-06-20")
        tables.transactions["fund_127110"] = mutableListOf("t1", "t2")

        val prober = FakeProber(
            mapOf(
                "sz127110" to SourceProbe.Hit("有行情"),
                "sh127110" to SourceProbe.Miss("查无"),
                "127110" to SourceProbe.Miss("查无")
            )
        )
        val summary = probe(tables, prober).run()

        assertEquals(1, summary.rewritten)
        // 资产表
        assertEquals("sz127110", tables.assets.getValue(1L).symbol)
        assertEquals(AssetType.STOCK, tables.assets.getValue(1L).type)
        // 分红表：改了资产 symbol 而分红没改，历史分红会整段失联
        assertTrue("分红必须跟着改名", tables.dividendDates.containsKey("sz127110"))
        assertFalse("旧键必须清空", tables.dividendDates.containsKey("fund_127110"))
        assertEquals(listOf("2026-01-05", "2026-06-20"), tables.dividendDates["sz127110"])
        // 交易流水表
        assertTrue("交易流水必须跟着改名", tables.transactions.containsKey("sz127110"))
        assertFalse(tables.transactions.containsKey("fund_127110"))
        assertEquals(listOf("t1", "t2"), tables.transactions["sz127110"])
        // 三次级联调用的顺序：asset → dividend → transaction
        assertEquals(
            listOf(
                "asset:1:sz127110:STOCK",
                "dividend:fund_127110->sz127110",
                "transaction:fund_127110->sz127110"
            ),
            tables.cascadeCalls
        )
    }

    @Test
    fun 只纠type时不动流水_级联只发一次资产更新() = runTest {
        // sz127110 从 FUND 改成 STOCK：symbol 不变，流水/分红不该被碰
        val tables = tables(asset(1L, "sz127110", AssetType.FUND, "广核转债"))
        tables.transactions["sz127110"] = mutableListOf("t1")
        val prober = FakeProber(mapOf("sz127110" to SourceProbe.Hit("有行情")))
        val summary = probe(tables, prober).run()

        assertEquals(1, summary.rewritten)
        assertEquals(AssetType.STOCK, tables.assets.getValue(1L).type)
        assertEquals("sz127110", tables.assets.getValue(1L).symbol)
        assertEquals(listOf("t1"), tables.transactions["sz127110"])
        assertNull(tables.transactions["fund_127110"])
        assertEquals("symbol 没变就不该发分红/流水改名", listOf("asset:1:sz127110:STOCK"), tables.cascadeCalls)
    }

    @Test
    fun 目标符号已被另一条资产占用时放弃_原数据一个字节都不动() = runTest {
        val tables = tables(
            asset(1L, "fund_127110", AssetType.STOCK, "广核转债"),
            asset(2L, "sz127110", AssetType.STOCK, "广核转债（另一条）")
        )
        tables.dividendDates["fund_127110"] = mutableListOf("2026-01-05")
        tables.transactions["fund_127110"] = mutableListOf("t1")

        val prober = FakeProber(
            mapOf(
                "sz127110" to SourceProbe.Hit("有行情"),
                "127110" to SourceProbe.Miss("查无")
            )
        )
        val summary = probe(tables, prober).run()

        assertEquals("撞键必须放弃，不覆盖不合并", 0, summary.rewritten)
        assertEquals(1, summary.abandoned)
        assertEquals("fund_127110", tables.assets.getValue(1L).symbol)
        assertEquals(AssetType.STOCK, tables.assets.getValue(1L).type)
        assertEquals("sz127110", tables.assets.getValue(2L).symbol)
        assertTrue(tables.dividendDates.containsKey("fund_127110"))
        assertTrue(tables.transactions.containsKey("fund_127110"))
        assertTrue("放弃时不该发任何写操作", tables.cascadeCalls.isEmpty())
    }

    @Test
    fun 分红同日撞唯一索引时放弃_不删用户的分红行() = runTest {
        // dividend 表有 (symbol,date) 唯一索引：新旧两边都有 2026-01-05，直接改名会撞。
        // 生产实现刻意用 renameSymbol 而不是 renameSymbolMerging（后者靠 DELETE 让路），
        // 所以这里必须放弃。
        val tables = tables(asset(1L, "fund_127110", AssetType.STOCK, "广核转债"))
        tables.dividendDates["fund_127110"] = mutableListOf("2026-01-05", "2026-03-01")
        tables.dividendDates["sz127110"] = mutableListOf("2026-01-05")
        tables.transactions["fund_127110"] = mutableListOf("t1")

        val prober = FakeProber(
            mapOf(
                "sz127110" to SourceProbe.Hit("有行情"),
                "127110" to SourceProbe.Miss("查无")
            )
        )
        val summary = probe(tables, prober).run()

        assertEquals(0, summary.rewritten)
        assertEquals(1, summary.abandoned)
        assertEquals("fund_127110", tables.assets.getValue(1L).symbol)
        assertEquals("旧分红一行都不能少", 2, tables.dividendDates["fund_127110"]?.size)
        assertEquals("对方那行也不能被删", listOf("2026-01-05"), tables.dividendDates["sz127110"])
        assertTrue(tables.cascadeCalls.isEmpty())
    }

    // ---- 名称证据（防真基金被改成转债） -------------------------------------

    @Test
    fun 名称无转债证据时真基金不会被改成转债_且不永久定格() = runTest {
        // QA 实测的最坏路径：fund_110022 是易方达消费（真基金），若基金源一时查无、
        // 沪市恰好有 110022 的行情，纯双源判定会把真基金改成沪市转债。
        val tables = tables(asset(1L, "fund_110022", AssetType.FUND, "易方达消费行业"))
        val prober = FakeProber(
            mapOf(
                "sh110022" to SourceProbe.Hit("有行情"),
                "sz110022" to SourceProbe.Miss("查无"),
                "110022" to SourceProbe.Miss("查无")
            )
        )
        val guard = AmbiguousProbeGuardStore.inMemory()
        val summary = probe(tables, prober, guard).run()

        assertEquals("名称无转债证据时绝不改", 0, summary.rewritten)
        assertEquals("要单独计数，不能混进「无需改动」", 1, summary.noNameEvidence)
        assertEquals(0, summary.unchanged)
        assertEquals("fund_110022", tables.assets.getValue(1L).symbol)
        assertEquals(AssetType.FUND, tables.assets.getValue(1L).type)
        assertTrue("不动库就不该有写操作", tables.cascadeCalls.isEmpty())

        // 关键：**不**写 decided，只消耗一次额度 —— 用户把名字改成含「转债」后还能被重判。
        // 名称是全部判据里最不可靠的一条（用户可改的自由文本），把最不确定的一条做得
        // 最不可逆是反的；证据最可靠的「双命中 / 双查无」都已经 settle。
        assertEquals(1, guard.nameEvidenceAttempts(1L))
        assertFalse("名称证据不能永久定格", guard.isSettled(1L))

        val second = probe(tables, prober, guard).run()
        assertEquals("仍在 3 次额度内，必须继续参与探测", 1, second.candidates)
        assertEquals(2, guard.nameEvidenceAttempts(1L))
        assertFalse(guard.isSettled(1L))
    }

    @Test
    fun 名称改成含转债后额度内可以被重新判定并修正() = runTest {
        val tables = tables(asset(1L, "fund_110022", AssetType.FUND, "易方达消费行业"))
        val prober = FakeProber(
            mapOf(
                "sh110022" to SourceProbe.Hit("有行情"),
                "sz110022" to SourceProbe.Miss("查无"),
                "110022" to SourceProbe.Miss("查无")
            )
        )
        val guard = AmbiguousProbeGuardStore.inMemory()
        probe(tables, prober, guard).run()
        assertEquals("fund_110022", tables.assets.getValue(1L).symbol)

        // 用户把名字改成含「转债」（例如查到这其实是被污染的转债标的）
        tables.assets[1L] = tables.assets.getValue(1L).copy(name = "某转债")
        val summary = probe(tables, prober, guard).run()

        assertEquals("改名后同一份额度内可以被重新判定", 1, summary.rewritten)
        assertEquals("sh110022", tables.assets.getValue(1L).symbol)
        assertEquals(AssetType.STOCK, tables.assets.getValue(1L).type)
    }

    @Test
    fun 名称无证据连续三次后停止探测() = runTest {
        val tables = tables(asset(1L, "fund_110022", AssetType.FUND, "易方达消费行业"))
        val prober = FakeProber(
            mapOf(
                "sh110022" to SourceProbe.Hit("有行情"),
                "sz110022" to SourceProbe.Miss("查无"),
                "110022" to SourceProbe.Miss("查无")
            )
        )
        val guard = AmbiguousProbeGuardStore.inMemory()
        repeat(MAX_AMBIGUOUS_PROBE_ATTEMPTS) { probe(tables, prober, guard).run() }

        assertTrue("额度用尽后停止探测，不能每轮启动都白打 3 次网络", guard.isSettled(1L))
        assertEquals("fund_110022", tables.assets.getValue(1L).symbol)
        val callsBefore = prober.calls.size
        val after = probe(tables, prober, guard).run()
        assertEquals(0, after.candidates)
        assertEquals(callsBefore, prober.calls.size)
    }

    @Test
    fun 名称含转债时才允许按实测结果改成转债() = runTest {
        val tables = tables(asset(1L, "fund_110059", AssetType.FUND, "浦发转债"))
        val prober = FakeProber(
            mapOf(
                "sh110059" to SourceProbe.Hit("有行情"),
                "sz110059" to SourceProbe.Miss("查无"),
                "110059" to SourceProbe.Miss("查无")
            )
        )
        val summary = probe(tables, prober).run()

        assertEquals(1, summary.rewritten)
        assertEquals("sh110059", tables.assets.getValue(1L).symbol)
        assertEquals(AssetType.STOCK, tables.assets.getValue(1L).type)
    }

    @Test
    fun 市场前缀型候选不受名称证据约束() = runTest {
        // sz003537 + FUND 的矛盾是「市场前缀 × 基金类型」，与债号段无关：
        // 名称写成什么都必须按实测结果判定（名称只用来防「真基金变成转债」）
        val tables = tables(asset(1L, "sz003537", AssetType.FUND, "某场外基金"))
        val prober = FakeProber(
            mapOf(
                "sz003537" to SourceProbe.Hit("有行情"),
                "sh003537" to SourceProbe.Miss("查无"),
                "003537" to SourceProbe.Miss("查无")
            )
        )
        val summary = probe(tables, prober).run()

        assertEquals(1, summary.rewritten)
        assertEquals("sz003537", tables.assets.getValue(1L).symbol)
        assertEquals(AssetType.STOCK, tables.assets.getValue(1L).type)
    }

    // ---- 守卫 / 预算 / 饥饿 -------------------------------------------------

    @Test
    fun 双命中与双查无都不改资产_但记结论不再重复探测() = runTest {
        val tables = tables(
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
        val first = probe(tables, prober, guard).run()

        assertEquals(0, first.rewritten)
        assertEquals(1, first.bothHit)
        assertEquals(1, first.neitherHit)
        assertEquals("fund_127110", tables.assets.getValue(1L).symbol)
        assertEquals(AssetType.FUND, tables.assets.getValue(1L).type)
        assertEquals("sz003537", tables.assets.getValue(2L).symbol)
        // 有结论的判定立即定格，与网络类退避互不影响：不留 nextAttemptAt
        assertEquals(0L, guard.nextAttemptAt(1L))
        assertEquals(0L, guard.nextAttemptAt(2L))

        // 结论已记，第二次启动不再探测这两个资产
        val callsAfterFirst = prober.calls.size
        val second = probe(tables, prober, guard).run()
        assertEquals(0, second.candidates)
        assertEquals("已判定的候选不该再打网络", callsAfterFirst, prober.calls.size)
    }

    @Test
    fun 网络失败不改资产不记结论_只把下一次探测推到2小时后() = runTest {
        val tables = tables(asset(1L, "fund_127110", AssetType.FUND))
        val prober = FakeProber(
            answers = emptyMap(),
            fallback = SourceProbe.Unknown("timeout")
        )
        val guard = AmbiguousProbeGuardStore.inMemory()
        val clock = AtomicLong(0L)
        val first = probe(tables, prober, guard, nowMillis = { clock.get() }).run()

        assertEquals(0, first.rewritten)
        assertEquals(1, first.inconclusive)
        assertEquals("fund_127110", tables.assets.getValue(1L).symbol)
        assertEquals("网络失败不能记成「已判定」", 1, guard.inconclusiveAttempts(1L))
        assertFalse(guard.isSettled(1L))
        assertEquals("第一次退避 2 小时", AMBIGUOUS_PROBE_BACKOFF_FIRST_MS, guard.nextAttemptAt(1L))
        assertEquals("网络失败不动名称证据的额度", 0, guard.nameEvidenceAttempts(1L))

        // 退避未到期：不再白打网络
        val callsBefore = prober.calls.size
        val whileBackingOff = probe(tables, prober, guard, nowMillis = { clock.get() }).run()
        assertEquals(0, whileBackingOff.candidates)
        assertEquals(callsBefore, prober.calls.size)

        // 把时钟拨到 2 小时后：重新进入候选
        clock.set(AMBIGUOUS_PROBE_BACKOFF_FIRST_MS)
        val second = probe(tables, prober, guard, nowMillis = { clock.get() }).run()
        assertEquals("退避到期必须重新探测", 1, second.candidates)
        assertFalse("网络失败永不判死", guard.isSettled(1L))
    }

    @Test
    fun 网络失败三次后仍不放弃_退避梯度2小时6小时24小时封顶() = runTest {
        // 复审第 3 条：三次可能全落在同一段断网 / 启动期无网窗口里，
        // 「三次转 given_up」等于把一次网络抖动变成永久判死，而用户没有单资产重探入口。
        val tables = tables(asset(1L, "fund_127110", AssetType.FUND))
        val prober = FakeProber(answers = emptyMap(), fallback = SourceProbe.Unknown("timeout"))
        val guard = AmbiguousProbeGuardStore.inMemory()
        val clock = AtomicLong(0L)

        // 第 1 次：2 小时
        probe(tables, prober, guard, nowMillis = { clock.get() }).run()
        assertEquals(1, guard.inconclusiveAttempts(1L))
        assertEquals(AMBIGUOUS_PROBE_BACKOFF_FIRST_MS, guard.nextAttemptAt(1L))

        // 第 2 次：6 小时
        clock.set(AMBIGUOUS_PROBE_BACKOFF_FIRST_MS)
        probe(tables, prober, guard, nowMillis = { clock.get() }).run()
        assertEquals(2, guard.inconclusiveAttempts(1L))
        assertEquals(
            AMBIGUOUS_PROBE_BACKOFF_FIRST_MS + AMBIGUOUS_PROBE_BACKOFF_SECOND_MS,
            guard.nextAttemptAt(1L)
        )

        // 第 3 次：**不是 given_up**，而是 24 小时
        clock.set(AMBIGUOUS_PROBE_BACKOFF_FIRST_MS + AMBIGUOUS_PROBE_BACKOFF_SECOND_MS)
        val third = probe(tables, prober, guard, nowMillis = { clock.get() }).run()
        assertEquals("第三次仍要真的探测", 1, third.candidates)
        assertEquals(3, guard.inconclusiveAttempts(1L))
        assertFalse("网络失败三次绝不 given_up", guard.isSettled(1L))
        assertEquals(
            AMBIGUOUS_PROBE_BACKOFF_FIRST_MS + AMBIGUOUS_PROBE_BACKOFF_SECOND_MS +
                AMBIGUOUS_PROBE_BACKOFF_MAX_MS,
            guard.nextAttemptAt(1L)
        )

        // 第 4 次：仍是 24 小时（有上限，不会涨到「等于永久」）
        clock.set(
            AMBIGUOUS_PROBE_BACKOFF_FIRST_MS + AMBIGUOUS_PROBE_BACKOFF_SECOND_MS +
                AMBIGUOUS_PROBE_BACKOFF_MAX_MS
        )
        probe(tables, prober, guard, nowMillis = { clock.get() }).run()
        assertEquals(4, guard.inconclusiveAttempts(1L))
        assertFalse(guard.isSettled(1L))
        assertEquals(
            AMBIGUOUS_PROBE_BACKOFF_FIRST_MS + AMBIGUOUS_PROBE_BACKOFF_SECOND_MS +
                2 * AMBIGUOUS_PROBE_BACKOFF_MAX_MS,
            guard.nextAttemptAt(1L)
        )
        assertEquals("asset 一次都没被改", "fund_127110", tables.assets.getValue(1L).symbol)
    }

    @Test
    fun 已判定的前十条不再占名额_id大的第十一条必须探到() = runTest {
        // 饥饿回归：早先版本先 take(10) 再过滤已结算，库里 id 小的 10 条脏数据判完
        // 就永久占满预算，id 11 每轮 candidates 都是 0、一次请求也发不出去。
        val tables = FakeTables()
        (1L..11L).forEach { id ->
            tables.assets[id] = asset(id, "sz" + (350_000L + id), AssetType.FUND)
        }
        val guard = AmbiguousProbeGuardStore.inMemory()
        (1L..10L).forEach { guard.markSettled(it, AmbiguousSymbolProbe.REASON_BOTH_HIT) }

        val prober = FakeProber(
            mapOf("sz350011" to SourceProbe.Miss("查无")),
            fallback = SourceProbe.Miss("查无")
        )
        val summary = probe(tables, prober, guard).run()

        assertEquals("第 11 条必须进入本轮", 1, summary.candidates)
        assertTrue("必须真的发出请求", prober.calls.contains("sz350011"))
        assertFalse("前十条已结算，不该再探", prober.calls.contains("sz350001"))
    }

    @Test
    fun 单候选超时_三源全未定且不写任何结论() = runTest {
        // P2 欠账：3s 超时分支此前零覆盖。老用例用「假件直接返回 Unknown("timeout")」
        // 模拟网络失败，走的其实是判定层，withTimeoutOrNull 那段从没被执行过。
        // 这里注入 50ms 预算 + 真的会卡住的假 prober，让超时分支真的跑一次。
        val tables = tables(asset(1L, "fund_127110", AssetType.FUND))
        val answered = AtomicInteger(0)
        val slowProber = PriceProber { _, _ ->
            delay(1_000)
            answered.incrementAndGet()
            SourceProbe.Hit("超时后这个结果必须被丢弃，不能用来判定")
        }
        val guard = AmbiguousProbeGuardStore.inMemory()
        val summary = probe(
            tables = tables,
            prober = slowProber,
            guard = guard,
            perCandidateTimeoutMillis = 50L
        ).run()

        assertEquals("三源都超时：没有任何一个源给出证据", 0, answered.get())
        assertEquals(1, summary.candidates)
        assertEquals("三个源全 Unknown → 只能是无结论", 1, summary.inconclusive)
        assertEquals(0, summary.rewritten)
        assertEquals(0, summary.bothHit + summary.neitherHit + summary.unchanged)
        assertFalse("超时不是结论，绝不能写 decided（写了就永不再探）", guard.isSettled(1L))
        assertNull(guard.settledReason(1L))
        assertTrue("只记时间退避，下次启动还能重试", guard.nextAttemptAt(1L) > 0L)
        assertEquals("超时绝不动库", "fund_127110", tables.assets.getValue(1L).symbol)
        assertTrue("超时不该发任何写操作", tables.cascadeCalls.isEmpty())
    }

    @Test
    fun 整轮预算用尽后剩余候选留到下次() = runTest {
        val tables = tables(
            asset(1L, "fund_127110", AssetType.STOCK, "广核转债"),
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
        val summary = probe(tables, prober, guard, nowMillis = { clock.get() }).run()

        assertEquals("第一条必须修掉", 1, summary.rewritten)
        assertEquals("第二条被预算截断", 1, summary.truncated)
        assertEquals(listOf("fund_127110 → sz127110(STOCK)"), summary.changes)
        assertEquals("sz127110", tables.assets.getValue(1L).symbol)
        // 被截断的候选不记结论，下次启动继续
        assertFalse(guard.isSettled(2L))
        assertEquals("sz003537", tables.assets.getValue(2L).symbol)
    }

    @Test
    fun 同一轮内后一条候选会看到前一条刚改出来的符号() = runTest {
        // 两条都指向 sz127110：第一条（fund_127110）先改成 sz127110 + STOCK，
        // 第二条（sh127110）再撞上去必须放弃，否则库里会出现两行 sz127110
        // （快照按 symbol 分组会把持仓算错）。
        val tables = tables(
            asset(1L, "fund_127110", AssetType.FUND, "广核转债"),
            asset(2L, "sh127110", AssetType.FUND, "广核转债")
        )
        val prober = FakeProber(
            mapOf(
                "sz127110" to SourceProbe.Hit("有行情"),
                "sh127110" to SourceProbe.Miss("查无"),
                "127110" to SourceProbe.Miss("查无")
            )
        )
        val summary = probe(tables, prober).run()

        assertEquals(1, summary.rewritten)
        assertEquals(1, summary.abandoned)
        assertEquals("不能出现两行同符号", 1, tables.assets.values.count { it.symbol == "sz127110" })
    }

    @Test
    fun 实测结论与现状一致时不算改动() = runTest {
        // fund_127110 实测确实是基金：形态与类型都对，不该写库也不该算「放弃」
        val tables = tables(asset(1L, "fund_127110", AssetType.FUND, "某场外基金"))
        val prober = FakeProber(
            mapOf(
                "127110" to SourceProbe.Hit("有净值"),
                "sh127110" to SourceProbe.Miss("查无"),
                "sz127110" to SourceProbe.Miss("查无")
            )
        )
        val summary = probe(tables, prober).run()

        assertEquals(0, summary.rewritten)
        assertEquals(1, summary.unchanged)
        assertEquals(0, summary.abandoned)
        assertEquals("fund_127110", tables.assets.getValue(1L).symbol)
        assertEquals(AssetType.FUND, tables.assets.getValue(1L).type)
        assertTrue(tables.cascadeCalls.isEmpty())
    }

    // ---- 复审第 1 条：判定与落库之间的并发窗口 --------------------------------

    @Test
    fun 判定后资产被改过时放弃落库_不覆盖用户编辑也不整表迁移历史() = runTest {
        // 判定读的是轮次开始时的快照；用户完全可能在网络返回之后、写库之前到编辑页改掉这条资产。
        // 早先的写法按 id 无条件 UPDATE，会把用户的编辑按旧快照写回去，紧接着三张表按旧 symbol
        // 整表迁移 —— 用户编辑静默丢失、历史记录整体错位。
        val tables = tables(asset(1L, "fund_127110", AssetType.FUND, "广核转债"))
        tables.dividendDates["fund_127110"] = mutableListOf("2026-01-05")
        tables.transactions["fund_127110"] = mutableListOf("t1")
        val prober = FakeProber(
            mapOf(
                "sz127110" to SourceProbe.Hit("有行情"),
                "127110" to SourceProbe.Miss("查无")
            )
        )
        val guard = AmbiguousProbeGuardStore.inMemory()
        var edited = false
        val summary = probe(
            tables = tables,
            prober = prober,
            guard = guard,
            onDividendDates = {
                // 判定阶段（checkSymbolRename 读分红日期）插入用户编辑：资产被改成别的 symbol
                if (!edited) {
                    edited = true
                    tables.assets[1L] = tables.assets.getValue(1L).copy(symbol = "sh127110")
                }
            }
        ).run()

        assertEquals("DB 没被改成功，不该算改动", 0, summary.rewritten)
        assertEquals(1, summary.abandoned)
        // 用户的编辑必须原样保留（不是探测想写的 sz127110）
        assertEquals("sh127110", tables.assets.getValue(1L).symbol)
        assertEquals(AssetType.FUND, tables.assets.getValue(1L).type)
        // 关键：条件更新命中 0 行后，三张表级联一行都不许发
        assertTrue("资产已被改过时不许发生任何级联写", tables.cascadeCalls.isEmpty())
        assertTrue("必须真的试过条件更新（靠它拿到 0 行）", tables.assetUpdateAttempts > 0)
        assertTrue("旧 symbol 下的历史原地不动", tables.dividendDates.containsKey("fund_127110"))
        assertTrue(tables.transactions.containsKey("fund_127110"))
        // 记结论避免每次启动重试同一条已被用户改过的记录
        assertEquals(AmbiguousSymbolProbe.REASON_ASSET_CHANGED, guard.settledReason(1L))
    }

    @Test
    fun 判定后目标符号被新增时放弃落库_库里不会出现两行同符号() = runTest {
        // 判定用的快照里没有目标符号，但用户在判定之后新增了一条同 symbol 的资产；
        // assets.symbol 不是唯一索引，DB 不会拦 —— 只能靠事务内复查 count 挡下来。
        val tables = tables(asset(1L, "fund_127110", AssetType.STOCK, "广核转债"))
        tables.dividendDates["fund_127110"] = mutableListOf("2026-01-05")
        val prober = FakeProber(
            mapOf(
                "sz127110" to SourceProbe.Hit("有行情"),
                "127110" to SourceProbe.Miss("查无")
            )
        )
        val guard = AmbiguousProbeGuardStore.inMemory()
        var inserted = false
        val summary = probe(
            tables = tables,
            prober = prober,
            guard = guard,
            onDividendDates = {
                if (!inserted) {
                    inserted = true
                    tables.assets[9L] = asset(9L, "sz127110", AssetType.STOCK, "用户刚新增")
                }
            }
        ).run()

        assertEquals(0, summary.rewritten)
        assertEquals(1, summary.abandoned)
        // 库里仍然只有一条 sz127110（用户新增的那条），探测没有写出第二条
        assertEquals("不能出现两行同符号", 1, tables.assets.values.count { it.symbol == "sz127110" })
        assertEquals("旧资产原地不动", "fund_127110", tables.assets.getValue(1L).symbol)
        assertTrue("目标被占时不许发生任何级联写", tables.cascadeCalls.isEmpty())
        assertEquals(AmbiguousSymbolProbe.REASON_COLLISION, guard.settledReason(1L))
    }

    // ---- 复审第 2 条：同 symbol 多账户不能整表迁移 ----------------------------

    @Test
    fun 同一符号被两个账户持有时放弃改名_另一账户的分红流水原地不动() = runTest {
        // 两个账户各持有一条 fund_127110 是合法状态（资产按 symbol + account 查重）。
        // dividend / transactions 没有 account 列，按 oldSymbol 整表迁移会把另一账户的记录
        // 一起搬到 sz127110 上 —— 宁可这次修不掉，也不搬错数据。
        val tables = tables(
            asset(1L, "fund_127110", AssetType.STOCK, "广核转债").copy(account = "A 账户"),
            asset(2L, "fund_127110", AssetType.STOCK, "广核转债").copy(account = "B 账户")
        )
        tables.dividendDates["fund_127110"] = mutableListOf("2026-01-05")
        tables.transactions["fund_127110"] = mutableListOf("t1")
        val prober = FakeProber(
            mapOf(
                "sz127110" to SourceProbe.Hit("有行情"),
                "127110" to SourceProbe.Miss("查无")
            )
        )
        val guard = AmbiguousProbeGuardStore.inMemory()
        val summary = probe(tables, prober, guard).run()

        assertEquals("两条候选都应放弃", 0, summary.rewritten)
        assertEquals(2, summary.abandoned)
        // 资产一个都不许改
        assertEquals("fund_127110", tables.assets.getValue(1L).symbol)
        assertEquals("fund_127110", tables.assets.getValue(2L).symbol)
        // 三个 rename 零调用（连资产行条件更新都不该发生：判定阶段就放弃了）
        assertTrue("共用符号时必须零写操作", tables.cascadeCalls.isEmpty())
        assertEquals("判定阶段放弃，不该走到写库", 0, tables.assetUpdateAttempts)
        // 历史记录原地不动：没有被搬到 sz127110
        assertEquals(listOf("2026-01-05"), tables.dividendDates["fund_127110"])
        assertNull("绝不能出现在新符号下", tables.dividendDates["sz127110"])
        assertEquals(listOf("t1"), tables.transactions["fund_127110"])
        assertNull(tables.transactions["sz127110"])
    }

    // ---- 汇总日志 ----------------------------------------------------------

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

        // 名称证据否决是一条独立的计数，不能混进「无需改动」
        val rejected = summary.copy(rewritten = 0, bothHit = 0, neitherHit = 0, noNameEvidence = 1)
        val rejectedLine = rejected.toLogLine()
        assertTrue(rejectedLine.contains("名称无转债证据 1"))
        assertTrue(rejectedLine.contains("跳过 1 条"))
    }

    // ---- 守卫落盘 / 恢复备份清理 -------------------------------------------

    /** 内存版 SharedPreferences：只实现守卫用到的 getString / edit 语义。 */
    private class FakePrefs : SharedPreferences {
        val values = mutableMapOf<String, String>()

        override fun getString(key: String?, defValue: String?): String? = values[key] ?: defValue
        override fun edit(): SharedPreferences.Editor = FakeEditor(values)
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            defValues

        override fun getInt(key: String?, defValue: Int): Int = defValue
        override fun getLong(key: String?, defValue: Long): Long = defValue
        override fun getFloat(key: String?, defValue: Float): Float = defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = defValue
        override fun contains(key: String?): Boolean = values.containsKey(key)
        override fun getAll(): MutableMap<String, Any?> = HashMap<String, Any?>(values)
        override fun registerOnSharedPreferenceChangeListener(
            l: SharedPreferences.OnSharedPreferenceChangeListener?
        ) = Unit

        override fun unregisterOnSharedPreferenceChangeListener(
            l: SharedPreferences.OnSharedPreferenceChangeListener?
        ) = Unit
    }

    private class FakeEditor(private val values: MutableMap<String, String>) : SharedPreferences.Editor {
        override fun putString(key: String, value: String?): SharedPreferences.Editor {
            if (value == null) values.remove(key) else values[key] = value
            return this
        }

        override fun putStringSet(key: String, value: MutableSet<String>?): SharedPreferences.Editor = this
        override fun putInt(key: String, value: Int): SharedPreferences.Editor = this
        override fun putLong(key: String, value: Long): SharedPreferences.Editor = this
        override fun putFloat(key: String, value: Float): SharedPreferences.Editor = this
        override fun putBoolean(key: String, value: Boolean): SharedPreferences.Editor = this
        override fun remove(key: String): SharedPreferences.Editor {
            values.remove(key)
            return this
        }

        override fun clear(): SharedPreferences.Editor {
            values.clear()
            return this
        }

        override fun commit(): Boolean = true
        override fun apply() = Unit
    }

    @Test
    fun 恢复备份按前缀清守卫_退避键与名称证据键也一起清干净() {
        // resetRepairGuards() 按 AmbiguousProbeGuardStore.KEY_PREFIX 扫前缀清键
        // （键带资产 id，列不进 RepairGuardKeys.all）。新增的退避 / 计数子键若不落在
        // 这个前缀下，恢复备份后会残留：新库里的资产 id 恰好命中旧键，就被当成
        // 「还在退避」或「已用完额度」而漏探。
        val prefs = FakePrefs()
        val guard = AmbiguousProbeGuardStore(prefs)

        guard.markSettled(2L, AmbiguousSymbolProbe.REASON_BOTH_HIT)
        guard.recordNameEvidenceAttempt(1L)
        guard.recordInconclusiveAttempt(1L)
        guard.deferUntil(1L, 7_200_000L)

        // 四类键（结论 / 名称证据 / 网络计数 / 退避时刻）都写出来了
        assertEquals(4, prefs.values.size)
        assertTrue(
            "所有守卫键都必须以 KEY_PREFIX 开头，恢复备份才清得掉：${prefs.values.keys}",
            prefs.values.keys.all { it.startsWith(AmbiguousProbeGuardStore.KEY_PREFIX) }
        )

        // 复刻 AssetRepository.resetRepairGuards 的前缀清理
        val editor = prefs.edit()
        prefs.all.keys
            .filter { it.startsWith(AmbiguousProbeGuardStore.KEY_PREFIX) }
            .forEach { editor.remove(it) }
        editor.apply()

        assertTrue("恢复备份后守卫必须清空，否则新资产会被旧键挡住：${prefs.values}", prefs.values.isEmpty())
    }

    // 启动接线（「探测必须等一次性修复跑完」）的守护**不在这里**。
    //
    // 早先这里有一条 `File(...).readText() + indexOf` 的用例，断言 `dedup < join < probe`。
    // QA 实测它的落点是：dedup -> line 125（真调用点）、join -> line 143（注释里的文字）、
    // probe -> line 354（私有函数定义体，不是 onCreate 里的调用点）—— 断言退化成
    // 「125 < 143 < 354」，与调用点无关：删掉真正的 join() 只留注释，用例照样全绿。
    //
    // 现在改由 `tools/check_invariants.py` 的 A10 守：按 launch 块做括号配对、先剔除注释，
    // 再要求「同一个 `applicationScope.launch` 块内，可执行的 repairJob.join() 早于
    // probeAmbiguousSymbols() 调用」。它跑在校验闸门的第一步（早于 gradle），
    // 并且有负向反证：`check_invariants_selftest.py` 里有一条「删掉 join() 行必须 FAIL」的坏样本。
}
