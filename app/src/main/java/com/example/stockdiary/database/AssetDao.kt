package com.example.stockdiary.database

import androidx.room.*
import kotlinx.coroutines.flow.Flow

@Dao
interface AssetDao {
    
    @Query("SELECT * FROM assets ORDER BY type, name")
    fun getAllAssets(): Flow<List<Asset>>
    
    @Query("SELECT * FROM assets ORDER BY type, name")
    suspend fun getAllAssetsSync(): List<Asset>
    
    @Query("SELECT * FROM assets WHERE type = :type ORDER BY name")
    fun getAssetsByType(type: AssetType): Flow<List<Asset>>
    
    @Query("SELECT * FROM assets WHERE id = :id")
    suspend fun getAssetById(id: Long): Asset?
    
    @Query("SELECT * FROM assets WHERE symbol = :symbol LIMIT 1")
    suspend fun getAssetBySymbol(symbol: String): Asset?

    @Query("SELECT * FROM assets WHERE symbol = :symbol AND account = :account LIMIT 1")
    suspend fun getAssetBySymbolAndAccount(symbol: String, account: String): Asset?
    
    @Query("SELECT * FROM assets WHERE symbol IN (:symbols)")
    suspend fun getAssetsBySymbols(symbols: List<String>): List<Asset>
    
    @Query("SELECT * FROM assets WHERE type IN (:types) ORDER BY type, name")
    suspend fun getAssetsByTypes(types: List<AssetType>): List<Asset>

    @Query("SELECT * FROM assets WHERE type IN (:types) ORDER BY type, name")
    fun getAssetsByTypesFlow(types: List<AssetType>): Flow<List<Asset>>
    
    @Query("SELECT DISTINCT account FROM assets")
    suspend fun getAllAccounts(): List<String>

    /** 设置页计算「当前持仓范围内」笔数用：只发 symbol 字符串，不读整行资产。 */
    @Query("SELECT DISTINCT symbol FROM assets WHERE symbol IS NOT NULL AND symbol != ''")
    fun getDistinctSymbolsFlow(): Flow<List<String>>

    /** 删资产后判断该 symbol 是否还有其它资产在用（用于决定是否清价格/分红缓存 key）。 */
    @Query("SELECT COUNT(*) FROM assets WHERE symbol = :symbol")
    suspend fun countAssetsBySymbol(symbol: String): Int

    @Query("SELECT * FROM assets WHERE id IN (:ids)")
    suspend fun getAssetsByIds(ids: Set<Long>): List<Asset>

    /** 资产总数。冷启动用它决定要不要排自动快照（清库后为 0，不排） */
    @Query("SELECT COUNT(*) FROM assets")
    suspend fun getAssetCount(): Int
    
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAsset(asset: Asset): Long
    
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAssets(assets: List<Asset>)
    
    @Update
    suspend fun updateAsset(asset: Asset)
    
    @Query("UPDATE assets SET currentPrice = :price, millionCopiesIncome = COALESCE(:millionCopiesIncome, millionCopiesIncome), lastSyncTime = :syncTime WHERE symbol = :symbol")
    suspend fun updatePriceBySymbol(symbol: String, price: Double, syncTime: Long, millionCopiesIncome: Double? = null)
    
    @Query("UPDATE assets SET currentPrice = :price, lastSyncTime = :syncTime WHERE id = :id")
    suspend fun updatePriceById(id: Long, price: Double, syncTime: Long)

    @Query("UPDATE assets SET name = :name, lastSyncTime = :syncTime WHERE id = :id")
    suspend fun updateNameById(id: Long, name: String, syncTime: Long)
    
    @Query("UPDATE assets SET balance = :balance, lastUpdateTime = :updateTime WHERE id = :id")
    suspend fun updateBalance(id: Long, balance: Double, updateTime: Long)

    @Query("UPDATE assets SET isEarnLocked = :locked, lastUpdateTime = :updateTime WHERE id = :id")
    suspend fun updateEarnLocked(id: Long, locked: Boolean, updateTime: Long)

    /**
     * 只改 symbol + type 两列，**且要求 symbol 仍是判定时的旧值**（歧义符号探测的唯一写入口）。
     *
     * ## 为什么要带 `AND symbol = :oldSymbol`
     *
     * 判据（[com.example.stockdiary.data.repository.checkSymbolRename]）读的是内存快照，
     * 与真正写库之间隔着一次网络探测 + 若干毫秒：用户完全可能在这中间到编辑页把 symbol
     * 或 type 改掉。不带旧值条件时，这条 UPDATE 会**按旧快照把用户的编辑写回去**，
     * 紧接着三张表按旧 symbol 整表迁移 —— 用户编辑静默丢失、历史记录整体错位。
     *
     * 带条件后，`WHERE id AND symbol = :oldSymbol` 命中 0 行就说明「这条记录已经不是
     * 判定时那条了」，调用方据此跳过级联（见
     * [com.example.stockdiary.data.repository.RoomSymbolRenamePort]）。
     * `assets.symbol` 只是普通索引、**不是唯一索引**，所以这条条件更新是当前唯一能挡住
     * 「按旧 symbol 覆盖用户编辑、再把三张表整表迁走」的保护，不能省。
     *
     * **已知剩余窗口**：条件只覆盖 `symbol`，**不覆盖 `type`**。用户若在判定与写库之间
     * 只改了 type（symbol 没动），这里仍会命中 1 行并把 type 写成探测实测的类型。
     * 该情形不会触发分红/流水的整表迁移（symbol 没变就不发级联），代价仅限于「type 被
     * 实测结果覆盖」；要彻底区分「用户刚改的 type」需要把 `oldType` 也加进条件，本轮不做。
     *
     * 为什么不走 `updateAsset(asset.copy(...))`：那要先读整行、再整行写回，
     * 启动期同步协程刚刚写进去的 `currentPrice` / `lastSyncTime` 会被旧快照覆盖
     * （读-改-写丢失）。这里定向 UPDATE 只碰这两列，`currentPrice` 原样保留 ——
     * 改符号不该让已经取到的价格回退。
     *
     * @return 受影响行数：1 = 已按判定写库；0 = 该 id 的记录已被改过（symbol 不再是
     *   [oldSymbol]）或已不存在，调用方必须放弃级联
     */
    @Query(
        "UPDATE assets SET symbol = :symbol, type = :type, lastUpdateTime = :updateTime " +
            "WHERE id = :id AND symbol = :oldSymbol"
    )
    suspend fun updateSymbolAndTypeByIdIfUnchanged(
        id: Long,
        oldSymbol: String,
        symbol: String,
        type: AssetType,
        updateTime: Long
    ): Int

    /**
     * 只改 `type` 一列，且要求 `symbol` 仍是判定时的旧值。
     *
     * 可转债 / `fund_` 前缀两个启动修复只需要改类型，不能用
     * `updateAsset(asset.copy(type = ...))` 整行写回：那会把启动期补刷并发写入的
     * `currentPrice` / `lastSyncTime` 用旧快照覆盖（读-改-写丢失）。带旧 symbol 条件
     * 同时保证用户刚改过符号时不再按旧快照改类型。
     *
     * @return 受影响行数：0 = 已被并发修改，调用方跳过即可
     */
    @Query(
        "UPDATE assets SET type = :type, lastUpdateTime = :updateTime " +
            "WHERE id = :id AND symbol = :oldSymbol"
    )
    suspend fun updateTypeByIdIfUnchanged(
        id: Long,
        oldSymbol: String,
        type: AssetType,
        updateTime: Long
    ): Int

    /**
     * 除 [excludeId] 外，还有几条资产用着 [symbol]。
     *
     * 事务内复查目标符号是否已被占用：判定用的是轮次开始时的快照，
     * 用户可能刚新增了一条同 symbol 的资产（`assets.symbol` 非唯一，DB 不会拦）。
     * 命中 > 0 就放弃本次改写，避免库里出现两行同 symbol（快照聚合会把持仓算错）。
     */
    @Query("SELECT COUNT(*) FROM assets WHERE symbol = :symbol AND id != :excludeId")
    suspend fun countAssetsBySymbolExcludingId(symbol: String, excludeId: Long): Int
    
    @Delete
    suspend fun deleteAsset(asset: Asset)
    
    @Query("DELETE FROM assets WHERE id = :id")
    suspend fun deleteAssetById(id: Long)
    
    @Query("DELETE FROM assets")
    suspend fun deleteAllAssets()

    @Query("UPDATE assets SET balance = :balance, purchasePrice = :purchasePrice, lastUpdateTime = :updateTime WHERE id = :id")
    suspend fun updateBalanceAndPrice(id: Long, balance: Double, purchasePrice: Double, updateTime: Long)

    @Query("DELETE FROM assets WHERE id IN (:ids)")
    suspend fun deleteAssetsByIds(ids: Set<Long>)

    @Query("UPDATE assets SET account = :account, lastUpdateTime = :updateTime WHERE id IN (:ids)")
    suspend fun updateAccountForAssets(ids: Set<Long>, account: String, updateTime: Long)
}
