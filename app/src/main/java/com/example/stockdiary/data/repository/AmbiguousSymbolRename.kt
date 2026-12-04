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
 * ## 三类放弃条件
 *
 * - [SymbolTaken]：目标 symbol 已被**另一条**资产占用。合并持仓与成本需要用户确认，
 *   启动期绝不偷偷合并（与 [computeOtcSymbolRepairs] 的碰撞跳过同一口径）。
 * - [SymbolShared]：**源** symbol 还被另一条资产用着（同 symbol 多账户是支持的）。
 *   `dividend` / `transactions` 没有 `account` / `assetId` 列，按 `oldSymbol` 整表迁移
 *   会把这另一账户的历史一起搬走 —— 宁可这次修不掉，也不搬错数据。
 * - [DividendConflict]：目标 symbol 下已有**同一除息日**的分红记录，`dividend` 表的
 *   `(symbol, date)` 唯一索引会被撞。此处刻意**不**用
 *   [com.example.stockdiary.database.DividendDao.renameSymbolMerging]（它会先删掉冲突行
 *   为改名让路）：分红是用户的真金白银记录，启动期后台任务无权删。撞了就放弃并 WARN。
 */
internal sealed interface RenameVerdict {
    /** 可以安全改写：目标 symbol 未被占用，源 symbol 不被共用，且没有同日分红会撞唯一索引。 */
    data object Allowed : RenameVerdict

    /** 目标 symbol 已被这些资产占用，放弃改写（不覆盖、不合并）。 */
    data class SymbolTaken(val takenBy: List<Long>) : RenameVerdict

    /**
     * 源 symbol 还被这些资产（`id != 当前资产`）用着，放弃改写。
     *
     * `dividend` / `transactions` 只按 symbol 归属，没有 `account` / `assetId` 列，
     * 无法区分「这行历史属于哪个账户」；此时整表迁移会把另一账户的记录一起搬走。
     * 彻底修复要给两张表加 `account` 或 `assetId`（含数据回填迁移，成本高，另开任务）。
     */
    data class SymbolShared(val sharedWith: List<Long>) : RenameVerdict

    /** 目标 symbol 下已有这些除息日的分红，改名会撞 `(symbol,date)` 唯一索引，放弃改写。 */
    data class DividendConflict(val dates: List<String>) : RenameVerdict
}

/**
 * 判定 [assetId] 的 symbol 从 [oldSymbol] 改到 [newSymbol] 是否安全（纯函数）。
 *
 * `oldSymbol == newSymbol`（例如 `sz127110 + FUND` 只把 type 改成 STOCK）时没有改名动作，
 * 天然不存在撞键、撞唯一索引与「按 symbol 整表迁移」的问题，直接 [RenameVerdict.Allowed]。
 *
 * ## 判定顺序：先看「迁移本身会不会搬错」，再看「目标键能不能落」
 *
 * 先查 [RenameVerdict.SymbolShared]（源 symbol 被共用）：它否决的是「三表迁移」这件事本身，
 * 与目标符号无关；先判它，WARN 文案才能准确说清放弃的真实原因。
 *
 * @param assets 当前库内全部资产的快照（用于查目标 symbol 是否已被占用、源 symbol 是否被共用）
 * @param assetId 被改写的资产 id（自己不与自己撞、也不算「被共用」）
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

    // 源 symbol 被别的资产共用：分红/流水没有 account 列，按 oldSymbol 整表迁移无法区分归属，
    // 会把另一账户的历史一起搬走（同 symbol 多账户是支持的，见 addStockAsset 按 symbol+account 查重）
    val sharedWith = assets
        .filter { it.id != assetId && it.symbol == oldSymbol }
        .map { it.id }
    if (sharedWith.isNotEmpty()) return RenameVerdict.SymbolShared(sharedWith.sorted())

    val takenBy = assets
        .filter { it.id != assetId && it.symbol == newSymbol }
        .map { it.id }
    if (takenBy.isNotEmpty()) return RenameVerdict.SymbolTaken(takenBy.sorted())

    val conflicting = oldDividendDates.intersect(newDividendDates).sorted()
    if (conflicting.isNotEmpty()) return RenameVerdict.DividendConflict(conflicting)

    return RenameVerdict.Allowed
}

/**
 * 一次改写落库的结局。
 *
 * 三个值都表示「事务已正常提交或干净回滚」，事务**抛异常**（例如撞 `(symbol,date)`
 * 唯一索引）不在枚举里 —— 那种情况由实现外抛，调用方记 ERROR、不记结论、下次启动再试。
 */
internal enum class RenameApplyResult {
    /** 三张表都已改写。 */
    APPLIED,

    /**
     * 事务内的条件更新命中 0 行：这条资产在判定之后被改过（用户编辑 / 同步写回），
     * **三张表级联一次都没发**，数据保持用户编辑后的样子。
     */
    ASSET_CHANGED,

    /**
     * 事务内复查发现目标 symbol 已被另一条资产占用（快照没看见的新增），
     * **三张表级联一次都没发**，库内不会出现两行同 symbol。
     */
    TARGET_TAKEN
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
     * 调用方必须先用 [checkSymbolRename] 判定为 [RenameVerdict.Allowed] 再调。
     * 但那一步读的是**内存快照**，与真正写库之间没有锁，所以本方法在事务内还有两道
     * 只读一次就不再信任快照的复查（见 [RoomSymbolRenamePort]）：
     * 资产行是否仍是判定时那一行、目标 symbol 是否已被别人占用。
     *
     * @return [RenameApplyResult.APPLIED] 三表已改；[RenameApplyResult.ASSET_CHANGED] /
     *   [RenameApplyResult.TARGET_TAKEN] 表示**一行都没写**（级联未发），调用方应放弃
     */
    suspend fun renameSymbol(
        assetId: Long,
        oldSymbol: String,
        newSymbol: String,
        newType: AssetType
    ): RenameApplyResult
}

/**
 * 三表级联改写的**窄 DAO 端口**：只暴露这次改写要用的几个读写操作。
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
 * 把写操作抽成这个窄接口后，单测可以注入记录型假实现，直接断言
 * 「三个方法都被调用、参数正确、顺序正确、都在事务内」；生产实现 [RoomSymbolCascadeDao]
 * 自己也被单测覆盖（构造注入三个 DAO、mockk 校验「dividend 走 dividendDao」），
 * 删掉任一行、或把两个同名 `renameSymbol` 写反，都会让测试红。
 */
internal interface SymbolCascadeDao {
    /**
     * `UPDATE assets SET symbol, type WHERE id AND symbol = :oldSymbol`，返回受影响行数。
     *
     * 0 行的语义见 [com.example.stockdiary.database.AssetDao.updateSymbolAndTypeByIdIfUnchanged]：
     * 资产已被改过，调用方必须放弃级联。不整行写回，见 [RoomSymbolCascadeDao] 的说明。
     */
    suspend fun updateAssetSymbolAndType(
        assetId: Long,
        oldSymbol: String,
        symbol: String,
        type: AssetType,
        updateTime: Long
    ): Int

    /** 除 [excludeAssetId] 外还有几条资产用着 [symbol]（事务内复查目标符号是否被占）。 */
    suspend fun countAssetsWithSymbol(symbol: String, excludeAssetId: Long): Int

    /** `UPDATE dividend SET symbol = :newSymbol WHERE symbol = :oldSymbol`。 */
    suspend fun renameDividend(oldSymbol: String, newSymbol: String)

    /** `UPDATE transactions SET symbol = :newSymbol WHERE symbol = :oldSymbol`。 */
    suspend fun renameTransaction(oldSymbol: String, newSymbol: String)
}

/**
 * [SymbolCascadeDao] 的生产实现：每个方法各是一行 DAO 委托。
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
 * 用 [com.example.stockdiary.database.AssetDao.updateSymbolAndTypeByIdIfUnchanged] 而不是
 * `updateAsset(asset.copy(...))`：后者要先读整行再整行写回，启动期同步协程刚写进去的
 * `currentPrice` 会被旧快照覆盖掉（写回丢失）；前者只碰 symbol / type 两列，
 * 且带 `AND symbol = :oldSymbol` 条件，不会覆盖用户的编辑。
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
        oldSymbol: String,
        symbol: String,
        type: AssetType,
        updateTime: Long
    ): Int = assetDao.updateSymbolAndTypeByIdIfUnchanged(
        id = assetId,
        oldSymbol = oldSymbol,
        symbol = symbol,
        type = type,
        updateTime = updateTime
    )

    override suspend fun countAssetsWithSymbol(symbol: String, excludeAssetId: Long): Int =
        assetDao.countAssetsBySymbolExcludingId(symbol = symbol, excludeId = excludeAssetId)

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
 * ## 事务内两道复查（补「检查与改名不在同一事务」的窗口）
 *
 * [checkSymbolRename] 读的是轮次开始时的内存快照，与写库之间隔着网络探测：
 * 1. **目标 symbol 是否已被占用**：用户可能刚新增了一条同 symbol 的资产（`assets.symbol`
 *    只是普通索引，DB 不会拦），按旧快照写进去就是两行同 symbol。命中即
 *    [RenameApplyResult.TARGET_TAKEN]。
 * 2. **资产行是否仍是判定时那一行**：条件更新命中 0 行 → [RenameApplyResult.ASSET_CHANGED]，
 *    用户刚改的 symbol / type 一列都不覆盖，三张表级联一行都不发。
 *
 * 两道复查都在写第一列之前/之后紧接着判定，且整个块在一个事务里：任一步决定放弃就
 * **一行都不写**（第 1 道在任何写之前，第 2 道在写资产行返回 0 时立即返回，级联尚未开始）。
 *
 * **已知剩余窗口（记录在案，不在本轮修）**：第 1 道复查与随后的资产行 UPDATE 之间仍有
 * 极短空档，理论上能被另一个写入方插入同 symbol 的资产。彻底堵住需要
 * `(symbol, account)` 唯一索引（Room 迁移 + 存量重复数据清理，另开任务）。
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
    ): RenameApplyResult {
        val now = System.currentTimeMillis()
        val renamed = oldSymbol != newSymbol
        var result = RenameApplyResult.APPLIED
        inTransaction {
            // ① 目标符号是否已被别人占用：快照可能没看见用户刚新增的那条
            if (renamed) {
                val taken = cascade.countAssetsWithSymbol(newSymbol, assetId)
                if (taken > 0) {
                    result = RenameApplyResult.TARGET_TAKEN
                    return@inTransaction
                }
            }
            // ② 资产行：symbol + type，且要求 symbol 仍是判定时的旧值
            val updated = cascade.updateAssetSymbolAndType(
                assetId = assetId,
                oldSymbol = oldSymbol,
                symbol = newSymbol,
                type = newType,
                updateTime = now
            )
            if (updated == 0) {
                // 资产已被改过：一列都不覆盖，三张表级联一行都不发
                result = RenameApplyResult.ASSET_CHANGED
                return@inTransaction
            }
            // symbol 没变（只纠 type）时不必动流水：它们只认 symbol，改了反而是噪声
            if (renamed) {
                // ③ 分红、④ 交易流水：字符串外键必须跟着改，漏一处就整段失联。
                // 万一并发下撞了 (symbol,date) 唯一索引，这里抛错回滚整个事务 ——
                // 调用方记 ERROR、不记结论、下次启动再试；宁可这次不做，也不删用户的分红行。
                cascade.renameDividend(oldSymbol, newSymbol)
                cascade.renameTransaction(oldSymbol, newSymbol)
            }
        }
        return result
    }
}
