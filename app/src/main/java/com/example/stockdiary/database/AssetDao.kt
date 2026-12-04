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
     * 只改 symbol + type 两列（歧义符号探测改写的唯一写入口）。
     *
     * 为什么不走 `updateAsset(asset.copy(...))`：那要先读整行、再整行写回，
     * 启动期同步协程刚刚写进去的 `currentPrice` / `lastSyncTime` 会被旧快照覆盖
     * （读-改-写丢失）。这里定向 UPDATE 只碰这两列，`currentPrice` 原样保留 ——
     * 改符号不该让已经取到的价格回退。
     */
    @Query("UPDATE assets SET symbol = :symbol, type = :type, lastUpdateTime = :updateTime WHERE id = :id")
    suspend fun updateSymbolAndTypeById(id: Long, symbol: String, type: AssetType, updateTime: Long)
    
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
