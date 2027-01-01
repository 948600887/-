package com.example.stockdiary.data

import com.example.stockdiary.data.price.StockDataManager
import com.example.stockdiary.data.importer.BrokerageImportService
import android.content.Context
import com.example.stockdiary.database.Asset
import com.example.stockdiary.database.AssetDao
import com.example.stockdiary.database.AssetType
import com.example.stockdiary.database.StockDatabase
import com.example.stockdiary.database.Transaction
import com.example.stockdiary.database.TransactionDao
import com.example.stockdiary.database.TransactionType
import com.example.stockdiary.utils.StockCodeManager
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkAll
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.nio.charset.Charset
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicReference

/**
 * 交割单导入服务 [BrokerageImportService] 的回归。
 *
 * 策略：沿用项目惯例，直接测纯函数 / 内部方法，不为了测而引入 DI 或 Room in-memory。
 * 数据库访问通过 `mockkObject(StockDatabase)` 把 `getInstance` 换成 relaxed mock，
 * DAO 调用全部由 MockK 接管；这样能确定性地验证：
 *  - 加权成本随多次买入累积（[applyBuy] / [BrokerageImportService.commitTransaction] 回放）
 *  - 卖出减仓 / 卖光清仓（[applySell]）
 *  - commit 去重（同标的+同方向+同数量+同价格+同日期 → 跳过）与异常行/用户跳过计数
 *  - 编码 / BOM 探测（[BrokerageImportService.detectCharset]）
 *  - 行级原子性：savepoint 的**语句顺序与成对性**由测试钉住；**真回滚需仪器测试**
 *    （JVM 单测无连接/无 session，当前无设备、未覆盖 —— 见下一条「覆盖边界」）
 *
 * ## 行级 savepoint 在 JVM 层能做到什么（别再退回假绿）
 *
 * [commit] 用 `withTransaction` 包住整批、再用 SQLite savepoint 给**每一行**划原子边界。
 * 光断言「某行失败后该行零残留」证明不了它：失败点若落在 `transactionDao.insert` 之前/之中，
 * 持仓本来就还没被动过，「零残留」不靠 savepoint 也成立 —— 删掉 savepoint 那段代码，
 * 用例照样绿（这就是上一版的假绿）。
 *
 * 本文件现在用两个补丁把**指令层**钉住：
 *  1. 生产侧留了 `BrokerageImportService.holdingWriteHook`（`internal`、默认 null），
 *     能把异常注入在「流水已落库、持仓待改」**之间**——这是 savepoint 唯一能救的方向；
 *  2. [installStatefulStore] 的桩**有事务语义**：`SAVEPOINT` 时快照持仓与流水长度，
 *     `ROLLBACK TO` 时**真的还原**（不是只记录一次 execSQL 字符串），`RELEASE` 时丢弃快照。
 *     没有这一步，任何「回滚真的发生了」的断言在 JVM 里都不可能成立。
 *
 * 验收用例是 `commit 流水写成功后持仓写入失败_*` 与 `commit 持仓写入已落地后报错_*`：
 * 把生产代码里的 `SAVEPOINT` / `ROLLBACK TO` 注释掉，它们**必红**（期望 vs 实际见各用例注释）；
 * 恢复后必绿。改这两个用例的断言前请先做一遍这个变异验证。
 *
 * ## 覆盖边界（AI_GUIDE §7-15：注释不得比实现强）
 *
 * 上面那两条用例证明的是「生产代码在正确的时机发出了 `SAVEPOINT` / `ROLLBACK TO`，
 * 且该指令被按 SQLite 语义正确解释」—— 也就是**人造回滚语义**：`FakeStore` 按 SQLite 语义
 * 还原了持仓与流水。它**不等于**真实 SQLite 的事务回滚：JVM 单测里没有连接、没有 session，
 * 真正的 `ROLLBACK TO` 由 SQLite 引擎执行这件事**没有被覆盖**，需要仪器测试（`androidTest` +
 * 真设备/模拟器），当前无设备、**未覆盖**，见 `docs/HANDOFF.md`。
 * 换句话说：本文件钉住「指令正确 + 成对 + 名字唯一 + 语义解释正确」，
 * 钉不住「SQLite 真的把那一行退回去了」。
 *
 * ## 桩与线程
 *
 * `withTransaction`（room-ktx 2.6.1）把事务块交给 `transactionExecutor` 执行，由
 * `startTransactionCoroutine` 里 `transactionExecutor.execute { runBlocking(...) }` 那个
 * `runBlocking` 在**那个 executor 线程**上跑完（不是调用线程，调用线程只是挂起等结果）。
 * 这里把 `transactionExecutor` 换成一个「就地跑 Runnable」的 mockk Executor：既让事务块同步执行，
 * 又能被 `verify` 断言它确实被调用（`commit 批量路径…` 那条），避免它退化成「删了也不影响、
 * 却能误导后人」的无用桩。`openHelper.writableDatabase` 则换成可断言的 mock，
 * 让 savepoint 的三条语句都能被记录/应答（不依赖真机 / 真 Room）。
 */
class BrokerageImportServiceTest {

    private val ctx = mockk<Context>(relaxed = true)
    private val mockDb = mockk<StockDatabase>(relaxed = true)
    private val mockHelper = mockk<SupportSQLiteOpenHelper>(relaxed = true)
    private val mockWritableDb = mockk<SupportSQLiteDatabase>(relaxed = true)
    private val assetDao = mockk<AssetDao>(relaxed = true)
    private val txDao = mockk<TransactionDao>(relaxed = true)
    private val stockDataManager = mockk<com.example.stockdiary.data.price.StockDataManager>(relaxed = true)

    /**
     * `withTransaction` 用的 `transactionExecutor`：不是 relaxed mock，而是**就地跑 Runnable**
     * 的真桩 —— 事务块由它 execute 的那个 `runBlocking` 跑完，跑在调用线程上只是因为我们让它
     * 就地执行（生产是 executor 自己的线程）。留成可 verify 的对象，是为了让
     * 「这个桩到底有没有参与」有一条断言兜住，而不是靠注释说故事。
     */
    private val txExecutor = mockk<Executor>()
    private lateinit var service: BrokerageImportService

    @Before
    fun setUp() {
        every { ctx.applicationContext } returns ctx
        mockkObject(StockDatabase)
        every { StockDatabase.getInstance(any()) } returns mockDb
        every { mockDb.assetDao() } returns assetDao
        every { mockDb.transactionDao() } returns txDao
        // commit 在事务里用 SQLite 原生 savepoint 给每行划原子边界（见 commit 的 KDoc），
        // 走的是 db.openHelper.writableDatabase.execSQL。这里给一条可断言的链路：
        // 真实 Room 会把这些语句打到事务所用的那一条连接上，桩只需记录调用顺序/内容。
        // 注意：这里**只**建链路，真正让 SAVEPOINT/ROLLBACK TO 有语义的应答在
        // installStatefulStore 里（它会把 mockWritableDb.execSQL 换成「快照 + 还原」）。
        every { mockHelper.writableDatabase } returns mockWritableDb
        every { mockDb.openHelper } returns mockHelper
        mockkObject(StockDataManager)
        every { StockDataManager.getInstance(any()) } returns stockDataManager
        // withTransaction（room-ktx 2.6.1）把事务块交给 transactionExecutor：
        // startTransactionCoroutine 里 `transactionExecutor.execute { runBlocking(…) { … } }`。
        // 桩把它执行成「就地跑」，于是事务块同步跑完、JVM 单测能走通整批路径。
        // 它是**必需的**桩（去掉它事务块根本不会开始执行），`commit 批量路径…` 那条
        // 用 verify 把「它确实被调用了 1 次」钉住，免得后人以为这里可以删。
        every { txExecutor.execute(any()) } answers { firstArg<Runnable>().run() }
        every { mockDb.transactionExecutor } returns txExecutor
        service = BrokerageImportService(ctx)
    }

    @After
    fun tearDown() = unmockkAll()

    // ---------- 构造辅助 ----------

    private fun tx(
        date: String = "2024-01-01",
        symbol: String = "sh600519",
        name: String = "贵州茅台",
        type: String = TransactionType.BUY.value,
        quantity: Double = 100.0,
        price: Double = 10.0,
        fee: Double = 0.0,
        account: String = "默认账户",
        rowNumber: Int = 1,
        errors: List<String> = emptyList(),
        isDuplicate: Boolean = false,
        skip: Boolean = false
    ) = BrokerageImportService.ParsedTransaction(
        date, symbol, name, type, quantity, price, fee, account, rowNumber, errors, isDuplicate, skip
    )

    /** 库里已存在的一条同名交易，用于让 findDuplicate 命中（Transaction 必填字段较多，统一在这里构造） */
    private fun duplicateTx() = Transaction(
        symbol = "sh600519",
        name = "贵州茅台",
        type = TransactionType.BUY.value,
        quantity = 100.0,
        price = 10.0,
        date = "2024-01-01"
    )

    // ============================================================
    // 纯函数：列映射 / CSV / 买卖方向 / 日期 / 代码归一化 / 编码探测
    // ============================================================

    @Test
    fun `guessColumnMapping 自动识别中英文列`() {
        val headers = listOf("证券代码", "证券名称", "成交日期", "买卖", "成交数量", "成交价格", "手续费", "资金账号")
        val m = service.guessColumnMapping(headers)
        assertEquals(0, m.symbolCol)
        assertEquals(1, m.nameCol)
        assertEquals(2, m.dateCol)
        assertEquals(3, m.typeCol)
        assertEquals(4, m.quantityCol)
        assertEquals(5, m.priceCol)
        assertEquals(6, m.feeCol)
        assertEquals(7, m.accountCol)
    }

    @Test
    fun `parseCsvText 支持引号包裹字段_转义引号_引号内逗号`() {
        val csv = "a,b,c\n1,2,3\n\"x,y\",\"q\"\"z\"\n"
        val parsed = service.parseCsvText(csv)
        assertEquals(listOf("a", "b", "c"), parsed.headers)
        // 第三行：第一个字段 "x,y"（含逗号），第二个字段 "q""z" → 转义成 q"z
        //
        // 原来的写法是 `rows.last()` 之后只比 row[0] / row[1] 两格，两个洞：
        // 1）解析器多吐一列（例如把末尾换行当成第 3 格）不会红；2）行数错了也不会有损
        // —— `.last()` 永远只挑最后一行。这里改成「行数 + 整行等值」，两个洞一起堵上。
        assertEquals("表头之外应有 2 行数据（引号行不能被吞或被拆成多行）", 2, parsed.rows.size)
        assertEquals(listOf("1", "2", "3"), parsed.rows.first())
        assertEquals(listOf("x,y", "q\"z"), parsed.rows.last())
    }

    @Test
    fun `parseType 识别买与卖的各种写法`() {
        assertEquals(TransactionType.BUY.value, service.parseType("买入"))
        assertEquals(TransactionType.BUY.value, service.parseType("买"))
        assertEquals(TransactionType.BUY.value, service.parseType("B"))
        assertEquals(TransactionType.BUY.value, service.parseType("BUY"))
        assertEquals(TransactionType.SELL.value, service.parseType("卖出"))
        assertEquals(TransactionType.SELL.value, service.parseType("卖"))
        assertEquals(TransactionType.SELL.value, service.parseType("S"))
        assertEquals(TransactionType.SELL.value, service.parseType("SELL"))
        assertNull(service.parseType("分红"))
        assertNull(service.parseType(""))
    }

    @Test
    fun `parseDate 归一化为 yyyy-MM-dd`() {
        assertEquals("2024-01-05", service.parseDate("2024-01-05"))
        assertEquals("2024-01-05", service.parseDate("2024/01/05"))
        assertEquals("2024-01-05", service.parseDate("2024.01.05"))
        assertEquals("2024-01-05", service.parseDate("20240105"))
        assertEquals("2024-01-05", service.parseDate("2024年1月5日"))
        assertEquals("2024-01-05", service.parseDate("2024-01-05 09:30:00"))
        assertNull(service.parseDate("乱码一串"))
    }

    @Test
    fun `normalizedSymbol 裸码补齐市场前缀_空串保持空`() {
        assertEquals("sh600519", service.normalizedSymbol("600519"))
        assertEquals("sz000858", service.normalizedSymbol("000858"))
        assertEquals("", service.normalizedSymbol(""))
        assertEquals(StockCodeManager.normalizeSymbol("600519"), service.normalizedSymbol("600519"))
    }

    @Test
    fun `detectCharset 带 BOM 的 UTF-8 正确探测`() {
        val bom = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte(), 0x41, 0x42)
        assertEquals(Charset.forName("UTF-8"), service.detectCharset(bom))
    }

    @Test
    fun `detectCharset 带 BOM 的 UTF-16LE 正确探测`() {
        val bom = byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0x41, 0x00)
        assertEquals(Charset.forName("UTF-16LE"), service.detectCharset(bom))
    }

    @Test
    fun `detectCharset 无 BOM 的合法 UTF-8 直接判 UTF-8`() {
        val bytes = "hello中文".toByteArray(Charset.forName("UTF-8"))
        assertEquals(Charset.forName("UTF-8"), service.detectCharset(bytes))
    }

    @Test
    fun `detectCharset 无 BOM 的 GBK 字节回退 GBK`() {
        // 0xC4 0xE3 是 GBK 的「你」，对 UTF-8 严格解码会失败 → 回退 GBK
        val gbk = byteArrayOf(0xC4.toByte(), 0xE3.toByte())
        assertEquals(Charset.forName("GBK"), service.detectCharset(gbk))
    }

    // ============================================================
    // applyBuy：加权成本累积
    // ============================================================

    @Test
    fun `applyBuy 新建资产时手续费摊入参考单价`() = runBlocking {
        coEvery { assetDao.getAssetBySymbolAndAccount(any(), any()) } returns null
        val slot = io.mockk.slot<Asset>()
        coEvery { assetDao.insertAsset(capture(slot)) } returns 1L

        // 100 股 @10 元，手续费 5 元 → 成本价 = 10 + 5/100 = 10.05
        service.applyBuy(tx(quantity = 100.0, price = 10.0, fee = 5.0), now = 1L)

        val a = slot.captured
        assertEquals("sh600519", a.symbol)
        assertEquals(100.0, a.balance, 1e-9)
        assertEquals(10.05, a.purchasePrice, 1e-9)
    }

    @Test
    fun `applyBuy 多次买入加权成本正确累积`() = runBlocking {
        val current = AtomicReference<Asset?>(
            Asset(id = 1L, name = "贵州茅台", type = AssetType.STOCK, symbol = "sh600519",
                account = "默认账户", balance = 100.0, purchasePrice = 10.0, lastUpdateTime = 0L)
        )
        coEvery { assetDao.getAssetBySymbolAndAccount(any(), any()) } coAnswers { current.get() }
        coEvery { assetDao.updateBalanceAndPrice(any(), any(), any(), any()) } coAnswers {
            current.set(current.get()!!.copy(balance = secondArg(), purchasePrice = thirdArg()))
            Unit
        }

        // 已有 100 股 @10；再买 100 股 @10 → 成本 (100*10 + 100*10)/200 = 10
        service.applyBuy(tx(quantity = 100.0, price = 10.0, fee = 0.0), now = 1L)
        // 再买 100 股 @20 含手续费 10 → 成本 (200*10 + 100*20 + 10)/300 = 4010/300 ≈ 13.3667
        service.applyBuy(tx(quantity = 100.0, price = 20.0, fee = 10.0), now = 2L)

        assertEquals(300.0, current.get()!!.balance, 1e-9)
        assertEquals(4010.0 / 300.0, current.get()!!.purchasePrice, 1e-9)
    }

    // ============================================================
    // applySell：减仓 / 清仓
    // ============================================================

    @Test
    fun `applySell 部分卖出只减仓不清仓`() = runBlocking {
        val current = AtomicReference<Asset?>(
            Asset(id = 1L, name = "贵州茅台", type = AssetType.STOCK, symbol = "sh600519",
                account = "默认账户", balance = 100.0, purchasePrice = 10.0, lastUpdateTime = 0L)
        )
        coEvery { assetDao.getAssetBySymbolAndAccount(any(), any()) } coAnswers { current.get() }
        val balSlot = io.mockk.slot<Double>()
        coEvery { assetDao.updateBalance(any(), capture(balSlot), any()) } returns Unit

        service.applySell(tx(type = TransactionType.SELL.value, quantity = 30.0), now = 1L)

        assertEquals(70.0, balSlot.captured, 1e-9)
        coVerify(exactly = 0) { assetDao.deleteAsset(any()) }
    }

    @Test
    fun `applySell 卖光等于持仓时清仓`() = runBlocking {
        val current = AtomicReference<Asset?>(
            Asset(id = 1L, name = "贵州茅台", type = AssetType.STOCK, symbol = "sh600519",
                account = "默认账户", balance = 100.0, purchasePrice = 10.0, lastUpdateTime = 0L)
        )
        coEvery { assetDao.getAssetBySymbolAndAccount(any(), any()) } coAnswers { current.get() }
        coEvery { assetDao.deleteAsset(any()) } returns Unit

        service.applySell(tx(type = TransactionType.SELL.value, quantity = 100.0), now = 1L)

        coVerify(exactly = 1) { assetDao.deleteAsset(any()) }
        coVerify(exactly = 0) { assetDao.updateBalance(any(), any(), any()) }
    }

    @Test
    fun `applySell 无持仓时静默跳过不崩`() = runBlocking {
        coEvery { assetDao.getAssetBySymbolAndAccount(any(), any()) } returns null

        service.applySell(tx(type = TransactionType.SELL.value, quantity = 50.0), now = 1L)

        coVerify(exactly = 0) { assetDao.deleteAsset(any()) }
        coVerify(exactly = 0) { assetDao.updateBalance(any(), any(), any()) }
    }

    // ============================================================
    // commitTransaction：去重 + 写流水
    // ============================================================

    @Test
    fun `commitTransaction 库内已存在相同记录时去重跳过`() = runBlocking {
        coEvery { txDao.getAll() } returns listOf(duplicateTx())
        val r = service.commitTransaction(tx())

        assertFalse("命中重复应返回 false（跳过）", r)
        coVerify(exactly = 0) { assetDao.insertAsset(any()) }
        coVerify(exactly = 0) { assetDao.updateBalanceAndPrice(any(), any(), any(), any()) }
        coVerify(exactly = 0) { txDao.insert(any()) }
        coVerify(exactly = 0) { txDao.findDuplicate(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `commitTransaction 无重复时写持仓与流水`() = runBlocking {
        coEvery { txDao.getAll() } returns emptyList()
        coEvery { txDao.insert(any()) } returns 1L
        coEvery { assetDao.insertAsset(any()) } returns 1L
        coEvery { assetDao.getAssetBySymbolAndAccount(any(), any()) } returns null

        val r = service.commitTransaction(tx())

        assertTrue("无重复应返回 true（写入）", r)
        coVerify(exactly = 1) { txDao.insert(any()) }
    }

    // ============================================================
    // commit 端到端：按日期升序回放 + 计数器
    // ============================================================

    /**
     * 状态化桩的「库」：[asset] 是唯一的持仓行（本服务对一个 symbol+account 只维护一行），
     * [ledger] 是已落库的流水。断言「这一行零残留」时要同时看这两个面。
     */
    private class FakeStore(
        val asset: AtomicReference<Asset?>,
        val ledger: MutableList<Transaction>
    )

    /**
     * 进入某个 savepoint 那一刻的「库」快照：`ROLLBACK TO` 就是按它把两个面还原回去。
     * 只记流水**长度**就够——[FakeStore.ledger] 只会在尾部追加，回滚等于截断。
     */
    private class SavepointSnapshot(val asset: Asset?, val ledgerSize: Int)

    /** 只要持仓句柄的旧签名，保留给不关心流水内容的用例。 */
    private fun installStatefulAsset(seed: List<Transaction> = emptyList()): AtomicReference<Asset?> =
        installStatefulStore(seed).asset

    /**
     * 安装一组「状态化」DAO 桩：持仓余额随写入累积，交易流水记进一个内部集合。
     *
     * `getAll` / `findDuplicate` 都不再恒返回空/null（旧桩是假绿来源）：
     *  - `getAll` 返回 [seed] + 本测试已插入的流水 —— [BrokerageImportService.commit] 现在
     *    就用它**一次**读出全表的去重键，之后全程内存判断（见 commit 的 KDoc）；
     *  - `findDuplicate` 按 [TransactionDao] 的真实 SQL 只比 symbol|type|quantity|price|date
     *    五字段，从同一个集合里查命中 —— 单笔路径（`commitTransaction`）仍走它，
     *    两个口径由 `duplicateKeyOf` 统一，桩必须同时喂饱两条路径才不会假绿。
     *
     * @param seed 视为「库内已存在」的流水（用于验证跨批次去重）
     * @param beforeInsert 写流水**之前**的钩子，用来模拟「这一行写库失败 / 被取消」：
     *        抛异常时不会落进 [FakeStore.ledger]，与真实 Room 里 insert 抛异常一致。
     *
     * ## 返回的桩**有事务语义**（这是「savepoint 有效性」能被测住的前提）
     *
     * 真实 SQLite 里 `SAVEPOINT` / `ROLLBACK TO` / `RELEASE` 是**改数据**的语句。上一版只在
     * mock 上记录一次 `execSQL` 字符串，`ROLLBACK TO` 不会把 `AtomicReference` 改回去，
     * 于是任何「回滚真的发生了」的断言都不可能成立（也因为如此，那条「单行失败零残留」的用例
     * 在删掉 savepoint 后照样绿）。这里按 SQLite 语义实现三层（**人造语义**：由桩自己按 SQLite
     * 的规则还原数据，**不是** SQLite 引擎执行 —— 真回滚需仪器测试，见类 KDoc「覆盖边界」）：
     *  - `SAVEPOINT x`：把当前持仓 + 流水长度压栈；
     *  - `ROLLBACK TO x`：把两个面**真的还原**到 x 的快照（x 自身保留，嵌套在其后的丢弃，
     *    与 SQLite 一致：`ROLLBACK TO` 不释放目标 savepoint）；
     *  - `RELEASE x`：丢弃 x 及其后的快照（数据不动）。
     *
     * 找不到同名快照时按 **no-op** 处理（真实 SQLite 会报错）。这是刻意选的：
     * 变异验证时把生产代码的 `SAVEPOINT` 行注释掉，桩不应该替生产代码抛异常，
     * 而应如实表现为「什么都没有被回滚」——于是用例变红，正是我们要的证据。
     * savepoint 名字写错这类问题由 `commit 每行一个 savepoint_*` 的 execSQL 断言兜住。
     */
    private fun installStatefulStore(
        seed: List<Transaction> = emptyList(),
        beforeInsert: (Transaction) -> Unit = {}
    ): FakeStore {
        val current = AtomicReference<Asset?>(null)
        val stored = mutableListOf<Transaction>()
        stored.addAll(seed)
        val store = FakeStore(current, stored)
        coEvery { txDao.getAll() } coAnswers { stored.toList() }
        coEvery { assetDao.getAssetBySymbolAndAccount(any(), any()) } coAnswers { current.get() }
        coEvery { assetDao.insertAsset(any()) } coAnswers {
            val a = firstArg<Asset>()
            current.set(a.copy(id = 1L))
            1L
        }
        coEvery { assetDao.updateBalanceAndPrice(any(), any(), any(), any()) } coAnswers {
            current.set(current.get()!!.copy(balance = secondArg(), purchasePrice = thirdArg()))
            Unit
        }
        coEvery { assetDao.updateBalance(any(), any(), any()) } coAnswers {
            current.set(current.get()!!.copy(balance = secondArg()))
            Unit
        }
        coEvery { assetDao.deleteAsset(any()) } coAnswers { current.set(null) }
        coEvery { txDao.insert(any()) } coAnswers {
            val row = firstArg<Transaction>()
            beforeInsert(row)
            stored.add(row)
            1L
        }
        coEvery { txDao.findDuplicate(any(), any(), any(), any(), any()) } coAnswers {
            val args = invocation.args
            val symbol = args[0] as String
            val type = args[1] as String
            val quantity = args[2] as Double
            val price = args[3] as Double
            val date = args[4] as String
            // 对齐 TransactionDao.kt:74 的 SQL：五字段，无 account / fee / name。
            stored.firstOrNull {
                it.symbol == symbol && it.type == type &&
                    it.quantity == quantity && it.price == price && it.date == date
            }
        }

        // savepoint 栈：SQLite 的 savepoint 是嵌套/覆盖语义，用有序列表模拟。
        val savepoints = mutableListOf<Pair<String, SavepointSnapshot>>()
        fun dropAbove(keepCount: Int) {
            while (savepoints.size > keepCount) savepoints.removeAt(savepoints.size - 1)
        }
        every { mockWritableDb.execSQL(any()) } answers {
            val sql = firstArg<String>().trim()
            when {
                sql.startsWith("SAVEPOINT ") -> savepoints.add(
                    sql.removePrefix("SAVEPOINT ").trim() to
                        SavepointSnapshot(store.asset.get(), store.ledger.size)
                )
                sql.startsWith("ROLLBACK TO ") -> {
                    val name = sql.removePrefix("ROLLBACK TO ").trim()
                    val idx = savepoints.indexOfLast { it.first == name }
                    if (idx >= 0) {
                        val snap = savepoints[idx].second
                        // 两个面一起还原 —— 这正是 savepoint 与「只写流水」/「只改持仓」的区别
                        store.asset.set(snap.asset)
                        while (store.ledger.size > snap.ledgerSize) {
                            store.ledger.removeAt(store.ledger.size - 1)
                        }
                        dropAbove(idx + 1) // 目标 savepoint 本身保留（SQLite 语义）
                    }
                }
                sql.startsWith("RELEASE ") -> {
                    val name = sql.removePrefix("RELEASE ").trim()
                    val idx = savepoints.indexOfLast { it.first == name }
                    if (idx >= 0) dropAbove(idx)
                }
                else -> Unit
            }
        }
        return store
    }

    @Test
    fun `commit 多次买入按日期升序回放_加权成本正确累积`() = runBlocking {
        val current = installStatefulAsset()

        val tx1 = tx(date = "2024-01-01", type = TransactionType.BUY.value, quantity = 100.0, price = 10.0, fee = 0.0)
        val tx2 = tx(date = "2024-01-02", type = TransactionType.BUY.value, quantity = 100.0, price = 20.0, fee = 0.0)

        val result = service.commit(listOf(tx2, tx1)) // 故意乱序传入，commit 内部会按日期排序

        assertEquals(2, result.successCount)
        assertEquals(200.0, current.get()!!.balance, 1e-9)
        // ((100*10) + (100*20)) / 200 = 15
        assertEquals(15.0, current.get()!!.purchasePrice, 1e-9)
    }

    @Test
    fun `commit 异常行与用户跳过分别计数_去重行单独计数`() = runBlocking {
        // 库里已存在「2024-01-05 / 999 股 / 1 元」这笔 → dup 行必须被去重跳过。
        // commit 现在从 getAll() 一次性读全表建去重键集合，所以种子走 getAll 的桩，
        // 而不是再对 findDuplicate 单独打桩（那条路径 commit 已经不再调用）。
        installStatefulAsset(
            seed = listOf(
                Transaction(
                    symbol = "sh600519",
                    name = "贵州茅台",
                    type = TransactionType.BUY.value,
                    quantity = 999.0,
                    price = 1.0,
                    date = "2024-01-05"
                )
            )
        )

        val buy = tx(date = "2024-01-01", type = TransactionType.BUY.value, quantity = 10.0, price = 1.0)
        val sell = tx(date = "2024-01-02", type = TransactionType.SELL.value, quantity = 5.0, price = 1.0)
        val err = tx(date = "2024-01-03", type = TransactionType.BUY.value, quantity = 1.0, price = 1.0, errors = listOf("日期无法解析"))
        val skip = tx(date = "2024-01-04", type = TransactionType.BUY.value, quantity = 1.0, price = 1.0, skip = true)
        val dup = tx(date = "2024-01-05", type = TransactionType.BUY.value, quantity = 999.0, price = 1.0)

        val result = service.commit(listOf(buy, sell, err, skip, dup))

        assertEquals(2, result.successCount)     // buy + sell 成功写入
        assertEquals(1, result.skippedDuplicate)   // dup 命中库内重复
        assertEquals(1, result.skippedByUser)      // skip 行由用户取消
        assertEquals(1, result.skippedError)     // err 行带异常被自动跳过
        assertEquals(0, result.failedCount)
    }

    @Test
    fun `commit 同一文件内完全重复的两行只回放一次_持仓不翻倍`() = runBlocking {
        val current = installStatefulAsset()

        val first = tx(date = "2024-01-01", quantity = 100.0, price = 10.0, rowNumber = 1)
        val second = tx(date = "2024-01-01", quantity = 100.0, price = 10.0, rowNumber = 2)

        val result = service.commit(listOf(first, second))

        assertEquals(1, result.successCount)
        assertEquals(1, result.skippedDuplicate)
        // 若两行都回放，这里会是 200（持仓翻倍）
        assertEquals(100.0, current.get()!!.balance, 1e-9)
    }

    @Test
    fun `commit 当前限制_不同账户同价同量同日第二笔被库内去重跳过`() = runBlocking {
        val current = installStatefulAsset()

        val accountA = tx(date = "2024-01-01", quantity = 100.0, price = 10.0, account = "账户A", rowNumber = 1)
        val accountB = tx(date = "2024-01-01", quantity = 100.0, price = 10.0, account = "账户B", rowNumber = 2)

        val result = service.commit(listOf(accountA, accountB))

        // 当前限制（不升 Room v19、不给 transactions 加 account 列）：seenInFile 的 7 字段键
        // 放行两笔，但库内去重只比 5 字段（无 account/fee），第一笔落库后第二笔被误判为重复。
        // 状态化桩如实复现真实 Room 行为，不再是假绿。
        assertEquals(1, result.successCount)
        assertEquals(1, result.skippedDuplicate)
        assertEquals(100.0, current.get()!!.balance, 1e-9)
    }

    // ============================================================
    // commit 的 N+1 消除：一次全表读 + 内存去重 + 整批一个事务
    // ============================================================

    @Test
    fun `duplicateKeyOf 与 findDuplicate 同为五字段口径_不含name与fee`() {
        // 口径跑偏就会让「批量路径」和「单笔路径」给出不同去重结论，这条把两者钉在一起：
        // name / fee 不同 → 键必须相同（TransactionDao.findDuplicate 的 SQL 里没有这两列）。
        val a = service.duplicateKeyOf("sh600519", "BUY", 100.0, 10.0, "2024-01-01")
        val b = service.duplicateKeyOf("sh600519", "BUY", 100.0, 10.0, "2024-01-01")
        assertEquals(a, b)
        // 五个字段中任一不同 → 键必须不同（数量/价格是小数，不能取整比较）
        assertNotEquals(a, service.duplicateKeyOf("sh600520", "BUY", 100.0, 10.0, "2024-01-01"))
        assertNotEquals(a, service.duplicateKeyOf("sh600519", "SELL", 100.0, 10.0, "2024-01-01"))
        assertNotEquals(a, service.duplicateKeyOf("sh600519", "BUY", 100.4, 10.0, "2024-01-01"))
        assertNotEquals(a, service.duplicateKeyOf("sh600519", "BUY", 100.0, 10.5, "2024-01-01"))
        assertNotEquals(a, service.duplicateKeyOf("sh600519", "BUY", 100.0, 10.0, "2024-01-02"))
    }

    @Test
    fun `commit 批量路径不再逐行查库_只读一次全表且只开一个事务`() = runBlocking {
        installStatefulAsset()

        val rows = (1..50).map {
            tx(
                date = "2024-01-${(it % 28 + 1).toString().padStart(2, '0')}",
                quantity = it.toDouble(),
                price = 10.0,
                rowNumber = it
            )
        }
        val result = service.commit(rows)

        assertEquals(50, result.successCount)
        // N+1 的两个来源都必须消失：
        //  1) 逐行 findDuplicate（transactions 表无索引 → 每行一次全表扫）；
        //  2) 逐行 withTransaction（每行一次 fsync）。
        coVerify(exactly = 0) { txDao.findDuplicate(any(), any(), any(), any(), any()) }
        coVerify(exactly = 1) { txDao.getAll() }
        // Room 的 withTransaction 就是 beginTransaction/endTransaction 包一层：
        // 整批只 begin 一次 = 整批一个事务。
        verify(exactly = 1) { mockDb.beginTransaction() }
        // 事务块是被 transactionExecutor execute 出去的那个 Runnable 里跑的（见类 KDoc「桩与线程」）。
        // 这条同时防止后人把这个桩当成「无用遗留」删掉 —— 删了事务块不会开始执行，用例会挂死。
        verify(exactly = 1) { txExecutor.execute(any()) }
    }

    @Test
    fun `commit 单行抛异常不影响其余行_已写行不回滚计数继续`() = runBlocking {
        installStatefulAsset()
        // 第 2 行（数量 2.0）在写流水时炸掉，模拟单行写库失败
        val inserted = mutableListOf<Transaction>()
        coEvery { txDao.insert(any()) } coAnswers {
            val t = firstArg<Transaction>()
            if (t.quantity == 2.0) throw IllegalStateException("模拟单行写库失败")
            inserted.add(t)
            1L
        }

        val result = service.commit(
            listOf(
                tx(date = "2024-01-01", quantity = 1.0, price = 10.0, rowNumber = 1),
                tx(date = "2024-01-02", quantity = 2.0, price = 10.0, rowNumber = 2),
                tx(date = "2024-01-03", quantity = 3.0, price = 10.0, rowNumber = 3)
            )
        )

        // 大事务内逐行 try/catch：坏行计入 failures，好行照常成功（不是整批回滚）
        assertEquals(2, result.successCount)
        assertEquals(1, result.failedCount)
        assertEquals(2, result.failures.first().rowNumber)
        assertTrue(result.failures.first().reason.contains("模拟单行写库失败"))
        // 只有坏行没写流水；好行两笔都落了库
        assertEquals(2, inserted.size)
        assertEquals(listOf(1.0, 3.0), inserted.map { it.quantity })
    }

    // ============================================================
    // 行级原子性：单行失败 = 该行零残留（持仓与流水一起不留痕）
    // ============================================================

    /**
     * 钉的是**行内写库顺序**：可失败的那一步（写流水）先落，于是失败行的残留方向只剩
     * 「流水已写、持仓未改」一个（另一个方向在上一版是真实存在的：先改持仓再写流水，
     * insert 抛异常被逐行 catch 之后，持仓把这一行算进去了、流水里却没有它，
     * 用户看到 6 股而台账只有 1 + 3 = 4 股）。
     *
     * **这条用例不能证明 savepoint 有效**，别再当它是验收：失败注入点在 `insert` 之中，
     * 异常发生持仓本来就还没动过，把生产的 `SAVEPOINT` / `ROLLBACK TO` 整段删掉它照样绿。
     * 真正盯住 savepoint 的是下面两条
     * `commit 流水写成功后持仓写入失败_*` 与 `commit 持仓写入已落地后报错_*`。
     */
    @Test
    fun `commit 单行写流水失败_该行零残留_持仓不含失败行数量`() = runBlocking {
        val store = installStatefulStore(beforeInsert = {
            if (it.quantity == 2.0) throw IllegalStateException("模拟单行写库失败")
        })

        val result = service.commit(
            listOf(
                tx(date = "2024-01-01", quantity = 1.0, price = 10.0, rowNumber = 1),
                tx(date = "2024-01-02", quantity = 2.0, price = 10.0, rowNumber = 2),
                tx(date = "2024-01-03", quantity = 3.0, price = 10.0, rowNumber = 3)
            )
        )

        assertEquals(2, result.successCount)
        assertEquals(1, result.failedCount)
        assertEquals(2, result.failures.single().rowNumber)

        // ① 流水只有成功那两笔
        assertEquals(listOf(1.0, 3.0), store.ledger.map { it.quantity })
        // ② 持仓 = 第 1、3 行之和；含第 2 行就会是 6.0（修前正是 6.0）
        assertEquals(4.0, store.asset.get()!!.balance, 1e-9)
    }

    /**
     * **savepoint 有效性的验收用例 ①**：失败落在 `insert` 之后、持仓写入之前。
     *
     * 这正是上一版一个用例都没覆盖的方向：「流水已经写进库了、持仓还没改」。没有行级
     * savepoint 时，第 2 行会永久留下**一条流水却没有对应持仓**（台账 1+2+3 股、持仓只有
     * 1+3 股，用户拿流水对持仓永远对不上）。
     *
     * 失败通过 [BrokerageImportService.holdingWriteHook] 注入（`internal`、生产默认 null），
     * 位置就是 `commitTransactionOutcome` 里 `transactionDao.insert` 与 `applyBuy` 之间。
     *
     * 变异验证（本用例唯一的存在理由，改断言前必须重做）：
     * 把 `commit` 里的 `SAVEPOINT` 与 `rollbackRow` 里的 `ROLLBACK TO` 两行注释掉 →
     * **必红**，红在流水那条断言：
     * `expected:<[1.0, 3.0]> but was:<[1.0, 2.0, 3.0]>`（第 2 行的流水留下来了）；
     * 恢复后必绿。持仓那条断言在两种情况下都是 4.0（第 2 行的持仓写入压根没执行），
     * 所以真正咬住 savepoint 的是流水断言 —— 见下一条用例，那条连持仓一侧也能咬住。
     *
     * **覆盖边界（别把它当闭环）**：这里证明的是「生产在正确的时机发出了正确的 `ROLLBACK TO`，
     * 且 `FakeStore` 按 SQLite 语义解释了它」——**人造回滚语义**，不等于真实 SQLite 事务回滚
     * （JVM 单测里没有连接、没有 session）。真回滚需仪器测试，当前无设备、未覆盖，
     * 见本类「覆盖边界」一节与 `docs/HANDOFF.md`。
     */
    @Test
    fun `commit 流水写成功后持仓写入失败_该行流水被savepoint回滚_持仓不含该行`() = runBlocking {
        val store = installStatefulStore()
        // 注入点：流水已落库、持仓即将变动。
        service.holdingWriteHook = { t ->
            if (t.quantity == 2.0) throw IllegalStateException("模拟持仓写入失败")
        }

        val result = service.commit(
            listOf(
                tx(date = "2024-01-01", quantity = 1.0, price = 10.0, rowNumber = 1),
                tx(date = "2024-01-02", quantity = 2.0, price = 10.0, rowNumber = 2),
                tx(date = "2024-01-03", quantity = 3.0, price = 10.0, rowNumber = 3)
            )
        )

        assertEquals(2, result.successCount)
        assertEquals(1, result.failedCount)
        assertEquals(2, result.failures.single().rowNumber)
        assertTrue(result.failures.single().reason.contains("模拟持仓写入失败"))

        // ① 流水：第 2 行 insert 成功过，必须被 ROLLBACK TO 撤销。
        //    断言写成完整列表而不只是 size —— 值错了同样要红。
        assertEquals(listOf(1.0, 3.0), store.ledger.map { it.quantity })
        // ② 持仓：第 1、3 行之和。
        assertEquals(4.0, store.asset.get()!!.balance, 1e-9)
        // ③ 结构上确认回滚的是第 2 行自己的 savepoint
        verify(exactly = 1) { mockWritableDb.execSQL("ROLLBACK TO imp_row_2") }
    }

    /**
     * **savepoint 有效性的验收用例 ②**：持仓写入「先落地、再报错」。
     *
     * 用例 ① 的失败点在持仓写入**之前**，所以它只能咬住流水一侧。这条把失败点放到持仓写入
     * **之后**（存储层错误在语句已生效之后才浮出来，真实存在：写成功但提交/连接层报错），
     * 于是第 2 行在**两个面**上都留下了痕迹，只有 `ROLLBACK TO` 能把它们一起还原：
     *  - 流水多了第 2 笔 → 需要把 ledger 截断回行前；
     *  - 持仓余额已被改成 3.0（1+2）→ 需要把 Asset 还原回行前（1.0）。
     * 桩的 savepoint 快照必须同时管住这两面，否则这条会红 —— 这也是「桩要有事务语义」的由来。
     *
     * 变异验证：注释掉 `SAVEPOINT` / `ROLLBACK TO` → **必红**，
     * 流水断言 `expected:<[1.0, 3.0]> but was:<[1.0, 2.0, 3.0]>`，
     * 持仓断言 `expected:<4.0> but was:<6.0>`（第 2 行把余额推到 3.0，第 3 行继续累加到 6.0）；
     * 恢复后必绿。
     *
     * **覆盖边界（别把它当闭环）**：同上一条 —— 桩的回滚是**人造语义**（按 SQLite 语义实现，
     * 不是 SQLite 自己执行），证明的是「指令正确 + 语义解释正确」，真回滚需仪器测试（未覆盖）。
     */
    @Test
    fun `commit 持仓写入已落地后报错_该行流水与持仓一起被savepoint还原`() = runBlocking {
        val store = installStatefulStore()
        // 覆盖持仓写入桩：先落地、再抛异常（第 2 行会让余额从 1.0 变成 3.0）
        coEvery { assetDao.updateBalanceAndPrice(any(), any(), any(), any()) } coAnswers {
            store.asset.set(
                store.asset.get()!!.copy(balance = secondArg(), purchasePrice = thirdArg())
            )
            if (secondArg<Double>() == 3.0) throw IllegalStateException("模拟持仓写入已落地后报错")
            Unit
        }

        val result = service.commit(
            listOf(
                tx(date = "2024-01-01", quantity = 1.0, price = 10.0, rowNumber = 1),
                tx(date = "2024-01-02", quantity = 2.0, price = 10.0, rowNumber = 2),
                tx(date = "2024-01-03", quantity = 3.0, price = 10.0, rowNumber = 3)
            )
        )

        assertEquals(2, result.successCount)
        assertEquals(1, result.failedCount)
        assertEquals(2, result.failures.single().rowNumber)

        // 持仓先断言：这条用例相对用例①多出来的价值就是「持仓一侧也被还原」，
        // 放在前面，变异验证时红的正是这一条（expected:<4.0> but was:<6.0>）。
        assertEquals(4.0, store.asset.get()!!.balance, 1e-9)
        assertEquals(listOf(1.0, 3.0), store.ledger.map { it.quantity })
    }

    /**
     * 结构检查（**不是**语义验收）：savepoint 的三条语句是否按「每行一个、名字唯一」发出去。
     *
     * 它只能证明生产代码发了正确的 SQL 序列，证明不了「回滚真的把数据退回去了」——
     * 后者由上面两条用例负责。两者互补：这条管「名字/顺序写错」，上面两条管「机制真的有效」。
     */
    @Test
    fun `commit 每行一个 savepoint_失败行回滚到行前并继续下一行`() = runBlocking {
        installStatefulStore(beforeInsert = {
            if (it.quantity == 2.0) throw IllegalStateException("模拟单行写库失败")
        })

        service.commit(
            listOf(
                tx(date = "2024-01-01", quantity = 1.0, price = 10.0, rowNumber = 1),
                tx(date = "2024-01-02", quantity = 2.0, price = 10.0, rowNumber = 2),
                tx(date = "2024-01-03", quantity = 3.0, price = 10.0, rowNumber = 3)
            )
        )

        // 每行都开了自己的 savepoint，成功行 RELEASE、失败行 ROLLBACK TO + RELEASE。
        // savepoint 名按行序号唯一：同名嵌套在 SQLite 里是「覆盖」语义，串了就会回滚错行。
        verify(exactly = 1) { mockWritableDb.execSQL("SAVEPOINT imp_row_1") }
        verify(exactly = 1) { mockWritableDb.execSQL("RELEASE imp_row_1") }
        verify(exactly = 1) { mockWritableDb.execSQL("SAVEPOINT imp_row_2") }
        verify(exactly = 1) { mockWritableDb.execSQL("ROLLBACK TO imp_row_2") }
        verify(exactly = 1) { mockWritableDb.execSQL("RELEASE imp_row_2") }
        verify(exactly = 1) { mockWritableDb.execSQL("SAVEPOINT imp_row_3") }
        verify(exactly = 1) { mockWritableDb.execSQL("RELEASE imp_row_3") }
        // 失败行只有一个；成功行绝不能被回滚
        verify(exactly = 0) { mockWritableDb.execSQL("ROLLBACK TO imp_row_1") }
        verify(exactly = 0) { mockWritableDb.execSQL("ROLLBACK TO imp_row_3") }
    }

    /**
     * 取消（[CancellationException]）= 整批回滚，不能用「逐行 catch」把它吃掉。
     *
     * 这正是「整批一个事务」相对「逐行一个事务」唯一且有益的语义变化：从前取消会留下
     * 「已提交的前 N 行」，现在要么全进要么全不进。用 `setTransactionSuccessful` 是否被调用
     * 来钉：它一旦被调用，`endTransaction` 就是提交而不是回滚。
     */
    @Test
    fun `commit 取消时整批回滚_不调用setTransactionSuccessful且异常继续上抛`() = runBlocking {
        installStatefulStore(beforeInsert = {
            if (it.quantity == 2.0) throw CancellationException("用户取消导入")
        })

        var thrown: CancellationException? = null
        try {
            service.commit(
                listOf(
                    tx(date = "2024-01-01", quantity = 1.0, price = 10.0, rowNumber = 1),
                    tx(date = "2024-01-02", quantity = 2.0, price = 10.0, rowNumber = 2),
                    tx(date = "2024-01-03", quantity = 3.0, price = 10.0, rowNumber = 3)
                )
            )
        } catch (e: CancellationException) {
            thrown = e
        }

        // ② 异常没被 `catch (e: Exception)` 吞掉，继续向上抛给调用方
        assertNotNull("取消必须继续上抛，不能被逐行 catch 吞掉", thrown)
        assertEquals("用户取消导入", thrown!!.message)
        // ① 事务没有被标记成功 → endTransaction 走回滚
        verify(exactly = 0) { mockDb.setTransactionSuccessful() }
        verify(exactly = 1) { mockDb.endTransaction() }
        // 取消发生在第 2 行，第 3 行不该再跑
        verify(exactly = 0) { mockWritableDb.execSQL("SAVEPOINT imp_row_3") }
    }
}
