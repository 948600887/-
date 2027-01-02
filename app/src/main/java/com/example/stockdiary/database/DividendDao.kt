package com.example.stockdiary.database

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

@Dao
interface DividendDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(dividend: Dividend): Long

    @Update
    suspend fun update(dividend: Dividend)

    @Delete
    suspend fun delete(dividend: Dividend)

    @Query("DELETE FROM dividend WHERE id = :id")
    suspend fun deleteById(id: Long)

    @Query("SELECT * FROM dividend ORDER BY date DESC")
    fun getAllFlow(): Flow<List<Dividend>>

    @Query("SELECT * FROM dividend ORDER BY date DESC")
    suspend fun getAll(): List<Dividend>

    @Query("SELECT * FROM dividend WHERE symbol = :symbol ORDER BY date DESC")
    fun getBySymbolFlow(symbol: String): Flow<List<Dividend>>

    @Query("SELECT * FROM dividend WHERE symbol = :symbol ORDER BY date DESC")
    suspend fun getBySymbol(symbol: String): List<Dividend>

    @Query("SELECT SUM(amount) FROM dividend WHERE symbol = :symbol")
    suspend fun getTotalDividendBySymbol(symbol: String): Double?

    @Query("SELECT symbol, COUNT(*) AS count FROM dividend GROUP BY symbol")
    fun getCountsBySymbolFlow(): Flow<List<SymbolCount>>

    @Query("SELECT SUM(amount) FROM dividend WHERE date BETWEEN :startDate AND :endDate")
    suspend fun getDividendsBetweenDates(startDate: String, endDate: String): Double?

    @Query("DELETE FROM dividend WHERE symbol = :symbol")
    suspend fun deleteBySymbol(symbol: String)

    @Query("DELETE FROM dividend WHERE symbol = :symbol AND isManual = 0")
    suspend fun deleteNonManualBySymbol(symbol: String)
    
    @Query("SELECT * FROM dividend WHERE symbol IN (:symbols) ORDER BY date DESC")
    suspend fun getBySymbols(symbols: List<String>): List<Dividend>

    /**
     * 整表改 symbol。只给「场外基金两种存库形态归一」这类一次性修复用 ——
     * 分红是按 symbol 查的，资产改了 symbol 而分红没改，历史分红会整段失联。
     */
    @Query("UPDATE dividend SET symbol = :newSymbol WHERE symbol = :oldSymbol")
    suspend fun renameSymbol(oldSymbol: String, newSymbol: String)

    /**
     * 整表改 symbol，**先清掉与新 symbol 撞 `(symbol,date)` 唯一索引的行**。
     *
     * 裸 UPDATE 在「新 symbol 已有同一除息日的记录」时会抛约束错误 —— 而调用方
     * （场外基金形态归一）跑在一个事务里，一旦抛就整个事务回滚、守卫不置位，
     * 于是每次冷启动都重试、每次都失败，且只留一行日志。
     *
     * 冲突时保留**新 symbol 的原有记录**（它是规范形态，且通常内容相同）：
     * 分红表不被快照明细引用，删任一侧都不影响账目，留规范侧更好排查。
     */
    @androidx.room.Transaction
    suspend fun renameSymbolMerging(oldSymbol: String, newSymbol: String) {
        deleteDatesConflictingWithTarget(oldSymbol, newSymbol)
        renameSymbol(oldSymbol, newSymbol)
    }

    /** 删掉 [oldSymbol] 中「与 [newSymbol] 同日」的行，为改名让路。 */
    @Query(
        "DELETE FROM dividend WHERE symbol = :oldSymbol " +
            "AND date IN (SELECT date FROM dividend WHERE symbol = :newSymbol)"
    )
    suspend fun deleteDatesConflictingWithTarget(oldSymbol: String, newSymbol: String)
    
    @Query("SELECT * FROM dividend ORDER BY date DESC, id DESC")
    suspend fun getAllSync(): List<Dividend>

    @Query("SELECT * FROM dividend ORDER BY date DESC, id DESC LIMIT :limit OFFSET :offset")
    suspend fun getDividendsPaged(offset: Int, limit: Int): List<Dividend>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(dividends: List<Dividend>)
    
    @Query("DELETE FROM dividend")
    suspend fun deleteAll()
    
    @Query("SELECT * FROM dividend WHERE symbol = :symbol AND date = :date LIMIT 1")
    suspend fun getBySymbolAndDate(symbol: String, date: String): Dividend?

    /**
     * 同一天同一标的的**全部**记录（2027-01-02 v19 唯一键扩容后同日允许多行）。
     *
     * 显式排序把「手动记录优先、其次 id 小的自动记录」固定下来：Writer 的覆盖/合并
     * 不再依赖 `LIMIT 1` 的未定义顺序（手动与自动同日并存时曾可能挑错行）。
     */
    @Query(
        "SELECT * FROM dividend WHERE symbol = :symbol AND date = :date " +
            "ORDER BY isManual DESC, id ASC"
    )
    suspend fun getAllBySymbolAndDate(symbol: String, date: String): List<Dividend>
}
