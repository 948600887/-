package com.example.stockdiary.data.repository

import androidx.room.withTransaction
import com.example.stockdiary.database.Asset
import com.example.stockdiary.database.AssetType
import com.example.stockdiary.database.StockDatabase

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
 * 抽成接口只为让它可被单测替换（见 `AmbiguousSymbolProbeRunTest` 里的三表假库），
 * 生产实现是 [RoomSymbolRenamePort]。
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
 * [SymbolRenamePort] 的生产实现：一个 Room 事务里改完三张表。
 *
 * 用 [com.example.stockdiary.database.AssetDao.updateSymbolAndTypeById] 而不是
 * `updateAsset(asset.copy(...))`：后者要先读整行再整行写回，启动期另一个协程刚写进去的
 * `currentPrice` 会被旧快照覆盖掉（写回丢失）。定向 UPDATE 只碰 symbol / type 两列。
 */
internal class RoomSymbolRenamePort(private val db: StockDatabase) : SymbolRenamePort {

    override suspend fun renameSymbol(
        assetId: Long,
        oldSymbol: String,
        newSymbol: String,
        newType: AssetType
    ) {
        val now = System.currentTimeMillis()
        db.withTransaction {
            db.assetDao().updateSymbolAndTypeById(
                id = assetId,
                symbol = newSymbol,
                type = newType,
                updateTime = now
            )
            // symbol 没变（只纠 type）时不必动流水：它们只认 symbol，改了反而是噪声
            if (oldSymbol != newSymbol) {
                // 不用 renameSymbolMerging：判定阶段已确认无同日冲突。万一并发下仍然撞了
                // (symbol,date) 唯一索引，这里抛错回滚整个事务 —— 调用方记 ERROR、
                // 不记结论、下次启动再试；宁可这次不做，也不删用户的分红行。
                db.dividendDao().renameSymbol(oldSymbol, newSymbol)
                db.transactionDao().renameSymbol(oldSymbol, newSymbol)
            }
        }
    }
}
