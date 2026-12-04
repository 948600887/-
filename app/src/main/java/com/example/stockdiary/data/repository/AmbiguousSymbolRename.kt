package com.example.stockdiary.data.repository

import androidx.room.withTransaction
import com.example.stockdiary.database.Asset
import com.example.stockdiary.database.AssetDao
import com.example.stockdiary.database.AssetType
import com.example.stockdiary.database.DividendDao
import com.example.stockdiary.database.StockDatabase
import com.example.stockdiary.database.TransactionDao

/**
 * 一次 symbol 改写能不能安全落库。
 *
 * ## 为什么单独抽出来（本任务最高风险点）
 *
 * `dividend.symbol` 与 `transactions.symbol` 都是**字符串外键**（不是 assetId）。
 * `AssetRepository.kt:355` 那批老的一次性修复写作 `updateAsset(asset.copy(symbol = ...))`，
 * 靠各调用点自己补 `dividendDao().renameSymbol*` / `transactionDao().renameSymbol`；
 * 漏一处，用户的历史分红或交易流水就在改名的瞬间整段失联，而界面上只表现为
 * 「这只标的没有历史记录」——不会报错、不会崩，几乎无法回溯。所以判据必须是
 * **纯函数**、可被单测逐条钉死的，而不是散落在 if 里。
 *
 * ## 两类放弃条件
 *
 * - [SymbolTaken]：目标 symbol 已被**另一条**资产占用。合并持仓与成本需要用户确认，
 *   启动期绝不偷偷合并（与 [computeOtcSymbolRepairs] 的碰撞跳过同一口径）。
 * - [DividendConflict]：目标 symbol 下已有**同一除息日**的分红记录，`dividend` 表的
 *   `(symbol, date)` 唯一索引会被撞。此处刻意**不**用
 *   [com.example.stockdiary.database.DividendDao.renameSymbolMerging]（它会先删掉冲突行
 *   为改名让路）：分红是用户的真金白银记录，启动期后台任务无权删。撞了就放弃并 WARN。
 */
internal sealed interface RenameVerdict {
    /** 可以安全改写：目标 symbol 未被占用，且没有同日分红会撞唯一索引。 */
    data object Allowed : RenameVerdict

    /** 目标 symbol 已被这些资产占用，放弃改写（不覆盖、不合并）。 */
    data class SymbolTaken(val takenBy: List<Long>) : RenameVerdict

    /** 目标 symbol 下已有这些除息日的分红，改名会撞 `(symbol,date)` 唯一索引，放弃改写。 */
    data class DividendConflict(val dates: List<String>) : RenameVerdict
}

/**
 * 判定 [assetId] 的 symbol 从 [oldSymbol] 改到 [newSymbol] 是否安全（纯函数）。
 *
 * `oldSymbol == newSymbol`（例如 `sz127110 + FUND` 只把 type 改成 STOCK）时没有改名动作，
 * 天然不存在撞键与撞唯一索引的问题，直接 [RenameVerdict.Allowed]。
 *
 * @param assets 当前库内全部资产的快照（用于查目标 symbol 是否已被占用）
 * @param assetId 被改写的资产 id（自己不与自己撞）
 * @param oldSymbol 改写前的 symbol
 * @param newSymbol 改写后的 symbol
 * @param oldDividendDates [oldSymbol] 下已有的除息日集合
 * @param newDividendDates [newSymbol] 下已有的除息日集合；`oldSymbol == newSymbol` 时传空集
 */
internal fun checkSymbolRename(
    assets: List<Asset>,
    assetId: Long,
    oldSymbol: String,
    newSymbol: String,
    oldDividendDates: Set<String>,
    newDividendDates: Set<String>
): RenameVerdict {
    if (oldSymbol == newSymbol) return RenameVerdict.Allowed

    val takenBy = assets
        .filter { it.id != assetId && it.symbol == newSymbol }
        .map { it.id }
    if (takenBy.isNotEmpty()) return RenameVerdict.SymbolTaken(takenBy.sorted())

    val conflicting = oldDividendDates.intersect(newDividendDates).sorted()
    if (conflicting.isNotEmpty()) return RenameVerdict.DividendConflict(conflicting)

    return RenameVerdict.Allowed
}

/**
 * 落库侧：把一次已判定安全的 symbol 改写写成三张表的一致变更。
 *
 * 抽成接口是为了让 [AmbiguousSymbolProbe] 只依赖「能不能改」而不依赖 Room；
 * 生产实现是 [RoomSymbolRenamePort]，它自身也被单测完整覆盖（见 `AmbiguousSymbolRenameTest`）。
 */
internal interface SymbolRenamePort {
    /**
     * 在**同一事务**内更新 `assets.symbol` / `assets.type` / `dividend.symbol` /
     * `transactions.symbol`。
     *
     * 调用方必须先用 [checkSymbolRename] 判定为 [RenameVerdict.Allowed] 再调；
     * 本方法不做二次校验（事务内重查会引入 TOCTOU 之外的第二套判据）。
     */
    suspend fun renameSymbol(
        assetId: Long,
        oldSymbol: String,
        newSymbol: String,
        newType: AssetType
    )
}

/**
 * 三表级联改写的**窄 DAO 端口**：只暴露这次改写要用的三个写操作。
 *
 * ## 为什么需要这一层（不是为抽象而抽象）
 *
 * 本文件是整个任务里唯一「做错了用户会静默丢数据」的地方：`dividend.symbol` 与
 * `transactions.symbol` 是字符串外键，改资产 symbol 而漏改任一张表，历史分红或流水
 * 就在那一刻整段失联 —— 不报错、不崩溃，只表现为「这只标的没有历史记录」。
 *
 * 之前的写法（[RoomSymbolRenamePort] 直接调 `db.dividendDao().renameSymbol(...)`）
 * **无法被单测覆盖**：真 Room 要 Robolectric/真机，本项目没有 adb（见
 * `tools/check_invariants.py` 的 A7）。结果是「删掉级联那一行，2126 个用例全绿」——
 * 最高风险点成了唯一零覆盖点。
 *
 * 把三个写操作抽成这个窄接口后，单测可以注入记录型假实现，直接断言
 * 「三个方法都被调用、参数正确、顺序正确、都在事务内」；生产实现 [RoomSymbolCascadeDao]
 * 自己也被单测覆盖（构造注入三个 DAO、mockk 校验「dividend 走 dividendDao」），
 * 删掉任一行、或把两个同名 `renameSymbol` 写反，都会让测试红。
 */
internal interface SymbolCascadeDao {
    /** `UPDATE assets SET symbol, type WHERE id`（不整行写回，见 [RoomSymbolCascadeDao] 的说明）。 */
    suspend fun updateAssetSymbolAndType(
        assetId: Long,
        symbol: String,
        type: AssetType,
        updateTime: Long
    )

    /** `UPDATE dividend SET symbol = :newSymbol WHERE symbol = :oldSymbol`。 */
    suspend fun renameDividend(oldSymbol: String, newSymbol: String)

    /** `UPDATE transactions SET symbol = :newSymbol WHERE symbol = :oldSymbol`。 */
    suspend fun renameTransaction(oldSymbol: String, newSymbol: String)
}

/**
 * [SymbolCascadeDao] 的生产实现：三个方法各是一行 DAO 委托。
 *
 * ## 为什么构造注入三个 DAO，而不是直接拿 `StockDatabase`
 *
 * 这里是「最后一跳」：`dividend.symbol` 与 `transactions.symbol` 两个方法签名**完全一样**
 * （都是 `renameSymbol(old, new)`），把两行写反不会报错、不会崩，只会让用户的分红整段静默
 * 失联。QA 变异实测过这个缺口：把 `renameDividend` 改成去改 transactions 表，全量用例仍全绿。
 *
 * 所以三个 DAO 改为构造注入（[AssetDao] / [DividendDao] / [TransactionDao] 是互不相同的
 * 接口）：
 * - **测试**可以传 mockk 假 DAO，直接 `coVerify` 「调 renameDividend 时动的确实是
 *   dividendDao、参数是 old→new」，两个同名方法写反立刻红（见 `AmbiguousSymbolRenameTest`）；
 * - **生产**的 `db.assetDao() / db.dividendDao() / db.transactionDao()` 三个访问器类型不同，
 *   想「对调注入」根本**编译不过** —— 比让测试变红更强的一道保护。
 *
 * 剩下唯一无法在 JVM 单测里覆盖的，是 [forDatabase] 这一行把哪个 DAO 传给哪个参数；
 * 它由类型系统兜底（三个参数类型互不相同），无需也不能靠测试。
 *
 * 用 [com.example.stockdiary.database.AssetDao.updateSymbolAndTypeById] 而不是
 * `updateAsset(asset.copy(...))`：后者要先读整行再整行写回，启动期同步协程刚写进去的
 * `currentPrice` 会被旧快照覆盖掉（写回丢失）。定向 UPDATE 只碰 symbol / type 两列。
 *
 * 分红走 [com.example.stockdiary.database.DividendDao.renameSymbol] 而**不是**
 * `renameSymbolMerging`：后者会先 DELETE 同名同日的行来让路，启动期后台任务无权删用户的分红。
 */
internal class RoomSymbolCascadeDao(
    private val assetDao: AssetDao,
    private val dividendDao: DividendDao,
    private val transactionDao: TransactionDao
) : SymbolCascadeDao {

    /** 生产入口：真 DAO。三个参数类型互不相同，写反即编译错误。 */
    constructor(db: StockDatabase) : this(
        assetDao = db.assetDao(),
        dividendDao = db.dividendDao(),
        transactionDao = db.transactionDao()
    )

    override suspend fun updateAssetSymbolAndType(
        assetId: Long,
        symbol: String,
        type: AssetType,
        updateTime: Long
    ) {
        assetDao.updateSymbolAndTypeById(
            id = assetId,
            symbol = symbol,
            type = type,
            updateTime = updateTime
        )
    }

    override suspend fun renameDividend(oldSymbol: String, newSymbol: String) {
        dividendDao.renameSymbol(oldSymbol, newSymbol)
    }

    override suspend fun renameTransaction(oldSymbol: String, newSymbol: String) {
        transactionDao.renameSymbol(oldSymbol, newSymbol)
    }
}

/**
 * [SymbolRenamePort] 的生产实现：一个 Room 事务里改完三张表。
 *
 * 依赖全部收在 [SymbolCascadeDao] 与 [inTransaction] 两个窄口子上，因此本类
 * **可以被单测完整覆盖**（见 `AmbiguousSymbolRenameTest`）：注入记录型假 DAO 与
 * 直通事务执行器，就能断言三次调用的参数、顺序与事务边界。
 *
 * @param cascade 三个写操作的窄端口
 * @param inTransaction 事务执行器；生产是 `db.withTransaction { ... }`，
 *   单测注入直通实现 + 记录器即可断言「三张表都在同一个事务内改」
 */
internal class RoomSymbolRenamePort(
    private val cascade: SymbolCascadeDao,
    private val inTransaction: suspend (suspend () -> Unit) -> Unit
) : SymbolRenamePort {

    /** 生产入口：真 DAO + 真事务。 */
    constructor(db: StockDatabase) : this(
        cascade = RoomSymbolCascadeDao(db),
        inTransaction = { block -> db.withTransaction { block() } }
    )

    override suspend fun renameSymbol(
        assetId: Long,
        oldSymbol: String,
        newSymbol: String,
        newType: AssetType
    ) {
        val now = System.currentTimeMillis()
        inTransaction {
            // ① 资产：symbol + type
            cascade.updateAssetSymbolAndType(
                assetId = assetId,
                symbol = newSymbol,
                type = newType,
                updateTime = now
            )
            // symbol 没变（只纠 type）时不必动流水：它们只认 symbol，改了反而是噪声
            if (oldSymbol != newSymbol) {
                // ② 分红、③ 交易流水：字符串外键必须跟着改，漏一处就整段失联。
                // 万一并发下撞了 (symbol,date) 唯一索引，这里抛错回滚整个事务 ——
                // 调用方记 ERROR、不记结论、下次启动再试；宁可这次不做，也不删用户的分红行。
                cascade.renameDividend(oldSymbol, newSymbol)
                cascade.renameTransaction(oldSymbol, newSymbol)
            }
        }
    }
}
