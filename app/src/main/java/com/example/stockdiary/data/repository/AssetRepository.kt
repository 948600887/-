package com.example.stockdiary.data.repository

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import com.example.stockdiary.utils.AppLogger
import com.example.stockdiary.utils.StockCodeManager
import com.example.stockdiary.utils.SymbolPolicy
import androidx.room.withTransaction
import com.example.stockdiary.database.Asset
import com.example.stockdiary.database.AssetDao
import com.example.stockdiary.database.AssetSnapshot
import com.example.stockdiary.database.AssetType
import com.example.stockdiary.database.Dividend
import com.example.stockdiary.database.StockDatabase
import com.example.stockdiary.database.SnapshotDao
import com.example.stockdiary.database.TransactionType
import com.example.stockdiary.data.contract.PendingPriceWrite
import com.example.stockdiary.data.calculator.SnapshotAmountInput
import com.example.stockdiary.data.calculator.computeWeightedPurchasePrice
import com.example.stockdiary.data.calculator.resolvePositionTradePrice
import com.example.stockdiary.data.prefs.QuoteAsOfStore
import com.example.stockdiary.data.prefs.SnapshotFloorPointStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.CancellationException

class AssetRepository private constructor(
    private val assetDao: AssetDao,
    private val snapshotDao: SnapshotDao,
    private val context: Context
) {

    /** 启动一次性修复的共用脚手架：守卫、重试计数、空分支、事务、日志。 */
    /** 快照读写已拆成独立仓库；这里保留同名门面，调用点无需改动。 */
    private val snapshotRepository by lazy { SnapshotRepository.getInstance(context) }

    /** 行情 as-of 日期（symbol → yyyy-MM-dd），快照准入用；写入口径见 [updatePricesInTransaction] */
    private val quoteAsOfStore by lazy { QuoteAsOfStore.getInstance(context) }

    /** 删资产时同步清掉该 symbol 的分红抓取状态簿记（SharedPreferences，非 Room 数据）。 */
    private val dividendFetchStateStore by lazy { DividendFetchStateStore(context) }

    private val symbolRepairRunner by lazy {
        SymbolRepairRunner(context, assetDao, snapshotDao)
    }

    /** 交易流水写入与短时间窗去重（进程内口径，见 [TransactionRecorder]）。 */
    private val transactionRecorder by lazy { TransactionRecorder(context) }
    
    fun getAllAssets(): Flow<List<Asset>> = assetDao.getAllAssets()

    /** 设置页计数用：只订阅资产代码集合（SQL DISTINCT），不拉整行资产。 */
    fun getAssetSymbolsFlow(): Flow<List<String>> = assetDao.getDistinctSymbolsFlow()

    /**
     * 当前各标的的行情 as-of 日期（symbol → yyyy-MM-dd）。
     * 快照准入一次取完，避免在判定里逐资产读 SharedPreferences。
     */
    fun getQuoteAsOfDates(): Map<String, String> = quoteAsOfStore.readAll()

    /** 日历等只关心部分资产类型的场景：把类型过滤下推到 SQL，避免全表拉取后在内存里 filter */
    fun getAssetsByTypesFlow(types: List<AssetType>): Flow<List<Asset>> = assetDao.getAssetsByTypesFlow(types)
    
    fun getAssetsByType(type: AssetType): Flow<List<Asset>> = assetDao.getAssetsByType(type)
    
    suspend fun getAssetById(id: Long): Asset? = assetDao.getAssetById(id)
    
    suspend fun getAssetBySymbol(symbol: String): Asset? = assetDao.getAssetBySymbol(symbol)
    
    /**
     * 按 symbol 批量查询资产。按 [SQL_IN_CHUNK]（500）分片，避免 symbol 很多时
     * 一次 IN 绑定变量超过 SQLite 上限；分片结果顺序拼接、不丢不重。
     */
    suspend fun getAssetsBySymbols(symbols: List<String>): List<Asset> {
        if (symbols.isEmpty()) return emptyList()
        return symbols.chunked(SQL_IN_CHUNK).flatMap { chunk ->
            assetDao.getAssetsBySymbols(chunk)
        }
    }
    
    suspend fun getAllAccounts(): List<String> = assetDao.getAllAccounts()
    
    suspend fun insertAsset(asset: Asset): Long {
        val id = try {
            assetDao.insertAsset(AssetWriteSanitizer.sanitize(asset))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.e("Failed to insert asset: ${e.message}", e)
            throw e
        }
        refreshTodaySnapshotAfterAssetChange()
        return id
    }

    /**
     * 手动新增/编辑/删除资产成功后，刷新「今天」这一条快照。
     *
     * 历史页只读快照，资产变更不会自动改动「今天」那个点：用户改完持仓回历史页，
     * 今日点仍是旧值，与首页数字对不上（本次审计的缺陷 #1）。
     * 判据用快照时间戳与本次修改时间：没有当日快照、或快照更早 → 保存一次；
     * 快照更晚（已经反映最新持仓）→ 不重复保存。这条路径从来不看「手改」标记，
     * 12-19 起其它同步/补偿链路也一样：刷新只改价格，份额由用户自己记。
     * createSnapshot 对空组合返回 null 且不删旧行，因此清空最后一笔资产不会抹掉已有快照。
     *
     * 快照是附属动作：刷新失败只记日志，不能把资产保存/删除本身打成失败。
     */
    private suspend fun refreshTodaySnapshotAfterAssetChange() {
        snapshotRepository.refreshTodayAfterAssetChange()
    }

    /**
     * 加密货币按 (symbol, account) 去重落库（#21）。
     *
     * 手动添加加密货币时，若同账户已存在同名代码（归一化后），直接**更新**那条，
     * 而不是再插一条 —— 否则同一持仓在列表里出现两行、市值被重复计入。
     * 归一化口径与表单落库一致（去 /- 空白并转大写），否则 BTCUSDT 与 BTC-USDT
     * 被判成两条。
     *
     * 仅用于加密货币；存款/负债等无代码（symbol 为 null）的资产仍走 [insertAsset]。
     */
    suspend fun upsertCryptoAsset(asset: Asset): Long {
        // 与 AssetWriteSanitizer 共用同一份归一口径：`#loan` / `#collateral` 后缀必须原样保留，
        // 否则 `USDT#loan` 会被剥成 `USDT`，与同账户现货行撞键合并（重复导入还会越插越多）。
        val normalizedSymbol = AssetWriteSanitizer.normalizeStoredSymbol(
            AssetType.CRYPTO,
            asset.symbol ?: ""
        )
        val id = StockDatabase.getInstance(context).withTransaction {
            val now = System.currentTimeMillis()
            val existing = if (normalizedSymbol.isNotBlank()) {
                assetDao.getAssetBySymbolAndAccount(normalizedSymbol, asset.account)
                    // 兼容升级前的旧数据：当时 CRYPTO 代码未归一（库里可能是 BTC/USDT），
                    // 精确匹配不到，按归一化后的代码在内存里再找一次，否则仍会插出第二条
                    ?: assetDao.getAllAssetsSync().firstOrNull { candidate ->
                        candidate.type == AssetType.CRYPTO &&
                            candidate.account == asset.account &&
                            AssetWriteSanitizer.normalizeStoredSymbol(
                                AssetType.CRYPTO,
                                candidate.symbol ?: ""
                            ) == normalizedSymbol
                    }
            } else {
                null
            }
            if (existing != null) {
                val updated = existing.copy(
                    // 顺手把历史未归一的代码改正，后续同步/去重都按新形态走
                    symbol = normalizedSymbol,
                    name = asset.name,
                    balance = asset.balance,
                    // 再次「添加」同一加密货币是补录/加仓语义：表单在 CRYPTO 类型下拿不到行情，
                    // currentPrice 恒等于参考单价（留空则 null）、purchasePrice 留空回落 0。
                    // 无条件覆盖会把既有现价清空（市值当场变 0）并把成本价清 0，
                    // 所以只在表单确实给了有效值时更新，其余保留既有值（与股票合并分支同口径）。
                    purchasePrice = if (asset.purchasePrice > 0.0) asset.purchasePrice else existing.purchasePrice,
                    currentPrice = asset.currentPrice ?: existing.currentPrice,
                    currency = asset.currency,
                    dueDate = asset.dueDate ?: existing.dueDate,
                    notes = asset.notes?.takeIf { it.isNotBlank() } ?: existing.notes,
                    interestRate = asset.interestRate ?: existing.interestRate,
                    lastUpdateTime = now
                )
                assetDao.updateAsset(AssetWriteSanitizer.sanitize(updated))
                existing.id
            } else {
                val newAsset = asset.copy(symbol = normalizedSymbol.takeIf { it.isNotBlank() })
                assetDao.insertAsset(AssetWriteSanitizer.sanitize(newAsset))
            }
        }
        refreshTodaySnapshotAfterAssetChange()
        return id
    }
    
    suspend fun insertAssets(assets: List<Asset>) =
        assetDao.insertAssets(assets.map { AssetWriteSanitizer.sanitize(it) })

    /**
     * 把一段写库操作包进 Room 事务：要么全成，要么全不成。
     *
     * 导入落库必须整批原子：[com.example.stockdiary.data.importer.SnapshotAlignment.commit]
     * 先逐条 updateBalance / updatePriceById，最后一次性 insertAssets。中途炸掉
     * （SQLITE_FULL、约束冲突、进程被回收）留下的是**半套数据** —— 已有标的数量改了、
     * 新标的没进来，用户当下看到的总资产是错的。重导一次能收敛，但那一屏不该是错的。
     */
    suspend fun <T> inTransaction(block: suspend () -> T): T =
        StockDatabase.getInstance(context).withTransaction(block)
    
    /**
     * 更新资产。编辑页改了代码时，按「是不是同一只标的」决定历史记录是否跟着改 symbol。
     *
     * 分红/交易流水都按 symbol 关联：只改 assets 会让人工编辑过的代码与历史记录脱钩——
     * 详情页分红消失、日历漏掉已持有的标的、导出留下当前持仓已不存在的孤儿记录。
     * 但「改成另一只标的」不是同一个问题：把旧标的的历史记录搬过去就是污染。
     * 因此分红与交易流水都受 [AssetSymbolMigrationPolicy] 约束（6 位代码相同且大类相同才迁移），
     * 换标的时两者都留在原 symbol 下。合并语义与启动修复一致：
     * [DividendDao.renameSymbolMerging] 把同日重复分红合并到目标代码。
     */
    suspend fun updateAsset(asset: Asset) {
        // 与 insert/import 同一边界：更新也走归一，避免编辑后写回旧形态
        val sanitized = AssetWriteSanitizer.sanitize(asset)
        val oldSymbol = assetDao.getAssetById(asset.id)?.symbol
        val newSymbol = sanitized.symbol
        if (oldSymbol != null && newSymbol != null && oldSymbol != newSymbol) {
            // 只有「6 位代码相同 + 大类相同」的形态纠正才迁移历史记录；
            // 换成另一只标的（代码不同/跨大类）绝不把旧分红/流水搬过去，见 AssetSymbolMigrationPolicy。
            val migrateHistory = AssetSymbolMigrationPolicy.shouldMigrateHistory(oldSymbol, newSymbol)
            val db = StockDatabase.getInstance(context)
            db.withTransaction {
                assetDao.updateAsset(sanitized)
                if (migrateHistory) {
                    db.dividendDao().renameSymbolMerging(oldSymbol, newSymbol)
                    db.transactionDao().renameSymbol(oldSymbol, newSymbol)
                }
            }
            if (!migrateHistory) {
                AppLogger.w(
                    "改名未迁移历史记录（分红/流水均保留在原 symbol 下）：$oldSymbol → $newSymbol" +
                        "（6 位代码或大类不一致）",
                    "AssetRepository"
                )
            }
        } else {
            assetDao.updateAsset(sanitized)
        }
        refreshTodaySnapshotAfterAssetChange()
    }
    
    /**
     * 更新现价。拒绝写入非正价格：行情/净值解析失败时常返回 0.0，
     * 直接落库会把持仓市值清零并污染总资产曲线，此处统一拦截。
     */
    suspend fun updatePriceBySymbol(symbol: String, price: Double, millionCopiesIncome: Double? = null) {
        // !isFinite 是必须的：NaN 参与的任何比较都返回 false，`price <= 0` 拦不住 NaN
        if (!price.isFinite() || price <= 0.0) {
            AppLogger.w("拒绝写入非正价格: $symbol = $price（可能为解析失败）", "AssetRepository")
            return
        }
        assetDao.updatePriceBySymbol(symbol, price, System.currentTimeMillis(), millionCopiesIncomeToPersist(millionCopiesIncome))
    }

    /**
     * **批量**落价：把一批 Update 收进**一个 Room 事务**（[inTransaction]）。
     *
     * ## 为什么必须批
     *
     * [getAllAssets] 是 Room 的 Flow，assets 表每写一行 Room 就通知观察查询整表重查、
     * 重发一次；同步一轮要写上百个标的，「逐个写」= 上百次全表重查 + 上百次整页重组，
     * 这正是「点刷新就卡」的引擎（日历页同类问题已在 CalendarViewModel 实测到
     * 「一次全量刷新白跑 20+ 次」）。放进同一个事务后，Room **只在事务提交时失效一次**，
     * 发射次数降到约 N/批大小。
     *
     * 为什么不干脆把整轮同步的所有写都塞进一个事务：那样一旦进程中途被杀或被
     * 停止（看门狗截断 / 退后台取消），已抓取的价格会全部丢失；分批在中途落盘，
     * 最坏只丢最后不足一批的几个。这里只负责「怎么批」，批多大由调用方决定。
     *
     * @param writes 待落库的落价意图；内部照样逐条做非正价格拦截，与 [updatePriceBySymbol] 同口径
     */
    suspend fun updatePricesInTransaction(writes: List<PendingPriceWrite>) {
        if (writes.isEmpty()) return
        val startedAt = System.nanoTime()
        // as-of 更新移出 Room 事务：prefs 写失败不该回滚已落库的价格；
        // 本轮先收集，事务提交成功后合并一次 markAll（一次 apply）。
        val quoteMarks = LinkedHashMap<String, String>()
        var writtenCount = 0
        inTransaction {
            writes.forEach { write ->
                // 与单条版本完全相同的护栏：一次拽回来的 0.0 / NaN 不能把市值清零
                if (!write.price.isFinite() || write.price <= 0.0) {
                    AppLogger.w(
                        "拒绝写入非正价格: ${write.symbol} = ${write.price}（可能为解析失败）",
                        "AssetRepository"
                    )
                    return@forEach
                }
                val mci = millionCopiesIncomeToPersist(write.millionCopiesIncome)
                if (mci != null) {
                    // R5：万份收益是货基年化收入的直接输入，且在 dividendInputFingerprint 里。
                    // 真机日志此前「万份收益」0 命中，无法区分「mci 变了导致重算」
                    // 与「分红集合变了导致重算」；落价时补一行便于下一轮诊断。
                    AppLogger.d("同步写入万份收益: ${write.symbol} mci=$mci", "AssetRepository")
                } else {
                    // 0 / 负值 / NaN / Infinity 这些「被过滤」的情形恰恰最需要排障：
                    // 以前只有有效值才打日志，日志里「万份收益」反而 0 命中，看不出是接口
                    // 返回 0 还是解析降级。这里连同原始值与过滤原因一并输出（DAO 侧 COALESCE
                    // 会保留上一次有效值）。不改放行判据、不改 DAO SQL。
                    //
                    // incoming == null（该标的本就没有万份收益，股票/加密/退市股都是这样）
                    // 不记日志：每只资产每轮各刷一行会挤占环形缓冲，反而冲掉真正要看的
                    // WARN 与轮次汇总。
                    filteredMciLogMessage(write.symbol, write.millionCopiesIncome)?.let {
                        AppLogger.d(it, "AssetRepository")
                    }
                }
                assetDao.updatePriceBySymbol(
                    write.symbol,
                    write.price,
                    System.currentTimeMillis(),
                    mci
                )
                writtenCount++
                // 只有真的写进库的价格才记 as-of：周末/节假日命中的缓存价也会带
                // 上一个交易日的报价日，快照准入据此拒绝「拿周五的价给今天造点」。
                write.asOfDate?.takeIf { it.isNotBlank() }?.let { asOf ->
                    quoteMarks[write.symbol] = asOf
                }
            }
        }
        // 事务外一次性写入本轮全部 as-of 日期（一次 apply）
        if (quoteMarks.isNotEmpty()) {
            quoteAsOfStore.markAll(quoteMarks)
        }
        val elapsedMs = (System.nanoTime() - startedAt) / 1_000_000
        AppLogger.i(
            "批量落价事务完成：请求 ${writes.size} 行，实际写入 $writtenCount 行，asOf ${quoteMarks.size} 条，耗时 ${elapsedMs}ms",
            "AssetRepository"
        )
    }

    suspend fun updatePriceById(id: Long, price: Double) {
        if (!price.isFinite() || price <= 0.0) {
            AppLogger.w("拒绝写入非正价格: id=$id price=$price（可能为解析失败）", "AssetRepository")
            return
        }
        assetDao.updatePriceById(id, price, System.currentTimeMillis())
    }

    /**
     * 按代码校正证券名（只「导入后同步」链路调用）。
     *
     * 只改 name、不动其它字段；该不该改由调用方判断（见 [AssetSyncManager.nameCorrectionOrNull]）——
     * 普通行情同步不走这里，避免把用户故意改过的名字冲掉。
     */
    suspend fun updateNameById(id: Long, name: String) {
        assetDao.updateNameById(id, name, System.currentTimeMillis())
    }
    
    suspend fun updateBalance(id: Long, balance: Double) = 
        assetDao.updateBalance(id, balance, System.currentTimeMillis())
    
    /** 更新「是否币安定期/锁仓理财」标记（币安 LD 壳专用）。与 updateBalance 同理走即时时间戳 */
    suspend fun updateEarnLocked(id: Long, locked: Boolean) =
        assetDao.updateEarnLocked(id, locked, System.currentTimeMillis())
    
    suspend fun deleteAsset(asset: Asset) {
        val symbol = asset.symbol
        assetDao.deleteAsset(asset)
        clearSymbolRuntimeCaches(symbol)
        refreshTodaySnapshotAfterAssetChange()
    }
    
    suspend fun deleteAssetById(id: Long) {
        val symbol = assetDao.getAssetById(id)?.symbol
        assetDao.deleteAssetById(id)
        clearSymbolRuntimeCaches(symbol)
        refreshTodaySnapshotAfterAssetChange()
    }

    suspend fun deleteAllAssets() = assetDao.deleteAllAssets()

    suspend fun deleteAssetsByIds(ids: Set<Long>) {
        val symbols = if (ids.isEmpty()) emptyList() else {
            assetDao.getAssetsByIds(ids).mapNotNull { it.symbol }
        }
        assetDao.deleteAssetsByIds(ids)
        symbols.forEach { clearSymbolRuntimeCaches(it) }
        // 批量删除同样是用户在资产页发起的删除，和单删一样要把今天的快照跟上
        refreshTodaySnapshotAfterAssetChange()
    }

    /**
     * 删除资产后清理该 symbol 的进程外缓存键（as-of 日期 / 分红抓取状态）。
     * 若库里仍有其它资产使用同一 symbol（同标的多账户），保留这些 key。
     */
    private suspend fun clearSymbolRuntimeCaches(symbol: String?) {
        val trimmed = symbol?.trim().orEmpty()
        if (trimmed.isEmpty()) return
        val remaining = runCatching { assetDao.countAssetsBySymbol(trimmed) }.getOrNull()
        if (remaining != null && remaining > 0) return
        runCatching { quoteAsOfStore.remove(trimmed) }
            .onFailure { AppLogger.w("清理行情 as-of key 失败: $trimmed (${it.message})", "AssetRepository") }
        runCatching { dividendFetchStateStore.clearForSymbol(trimmed) }
            .onFailure { AppLogger.w("清理分红抓取状态 key 失败: $trimmed (${it.message})", "AssetRepository") }
    }

    suspend fun updateAccountForAssets(ids: Set<Long>, account: String) =
        assetDao.updateAccountForAssets(ids, account, System.currentTimeMillis())

    /**
     * 清空所有数据（资产、快照、快照详情、投资组合、分红、交易记录）。
     * 使用事务保证原子性，避免中间状态导致数据不一致。
     */
    suspend fun deleteAllData() {
        val db = StockDatabase.getInstance(context)
        db.withTransaction {
            assetDao.deleteAllAssets()
            snapshotDao.deleteAllSnapshotDetails()
            snapshotDao.deleteAllSnapshots()
            db.dividendDao().deleteAll()
            db.transactionDao().deleteAllTransactions()
            // 净值持久化缓存也算「所有数据」：留着它，清完数据后下一次刷新
            // 会直接复用库里的旧净值 —— 用户以为清干净了，数字却原样回来。
            db.fundNavCacheDao().clear()
            // 基金名称→代码字典同样属于用户数据（恢复备份时 BackupManager 会清并写回），
            // 清库两路保持对称，避免重录同一标的时仍命中旧库学到的名称。
            db.stockBasicDao().clearAll()
        }
        // 分红"抓过/没分红"的负缓存同样要清：否则旧标的被认为 7 天内抓过且无分红，
        // 清完库后最长 7 天不再真正重抓，分红一直空白（见 DividendRepository.clearFetchState）。
        // 这是 SharedPreferences 写入，移出 Room 事务，避免事务内做非数据库 IO。
        DividendRepository.getInstance(context).clearFetchState()
        // as-of 日期同样指向已不存在的持仓，留着只会在重新录入同代码时误判「今天有收盘价」
        quoteAsOfStore.clearAll()
        // 快照行清空了，保底点身份也必须一起清（M2 清理路径 ②）：否则下次同一天补点时，
        // 日期还在集合里就会被当成「已有保底点/非收盘点」，实际库中一行都没有。
        SnapshotFloorPointStore.getInstance(context).clearAll()
    }
    
    suspend fun getAssetsByTypes(types: List<AssetType>): List<Asset> {
        return assetDao.getAssetsByTypes(types)
    }

    /**
     * 一次性修复已存的 LD 锁仓脏符号（`LDBCHUSDT` → `BCHUSDT`）。
     * 脚手架（守卫、重试、空分支、事务、日志）见 [SymbolRepairRunner]；
     * 三表改名（含分红/流水级联）见 [applyLdSymbolRename]。
     */
    suspend fun repairLdDirtySymbols(): LdRepairSummary = symbolRepairRunner.runAssetRepair(
        AssetRepairSpec(
            doneKey = RepairGuardKeys.LD,
            label = "LD 脏符号修复",
            emptyMessage = "无需修复（库中无 LD 脏符号）",
            types = listOf(AssetType.CRYPTO),
            plan = { assets -> computeLdRepairs(assets).let { RepairPlan(it.updates, it.skipped) } },
            apply = { db, asset, newSymbol -> applyLdSymbolRename(db, asset, newSymbol) } // 返回实际改动行数
        )
    )

    /**
     * 场外基金 `004502` → `fund_004502`，同时迁移分红/交易流水。
     *
     * 撞键（共用源符号 / 目标被占 / 同日分红冲突）按新 Port 口径放弃并 WARN，
     * 不删用户的分红行；符号与 type 一起改，避免拿 fund_ 代码去问股票源。
     * 脚手架与守卫见 [SymbolRepairRunner]。
     */
    suspend fun repairOtcSymbolForms(): OtcRepairSummary = symbolRepairRunner.runAssetRepair(
        AssetRepairSpec(
            doneKey = RepairGuardKeys.OTC_SYMBOL,
            label = "场外基金 symbol 形态修复",
            emptyMessage = "无需修复（库中无纯数字场外 symbol）",
            types = listOf(AssetType.FUND, AssetType.STOCK),
            plan = { assets -> computeOtcSymbolRepairs(assets).let { RepairPlan(it.updates, it.skipped) } },
            rename = { env, asset, fix -> renameWithSymbolAndType(env, asset, fix.symbol, fix.type) }
        )
    )

    /**
     * `fund_` 形态的可转债只登记 skipped，不再自动改类型（撞码无法离线判断）；
     * 空分支与重试记账由 [SymbolRepairRunner] 统一处理。
     */
    suspend fun repairConvertibleBondSymbolForms(): OtcRepairSummary = symbolRepairRunner.runAssetRepair(
        AssetRepairSpec(
            doneKey = RepairGuardKeys.CB_SYMBOL,
            label = "可转债 symbol 形态修复",
            emptyMessage = "无需修复",
            types = listOf(AssetType.FUND, AssetType.STOCK),
            plan = { assets ->
                computeConvertibleBondSymbolRepairs(assets).let { RepairPlan(it.updates, it.skipped) }
            },
            // 该 spec 只登记 skipped（updates 为空），这里不会真正执行；返回 0 更保守。
            apply = { _, _, _ -> 0 }
        )
    )

    /** `sz127110 + FUND` → STOCK：只改 type，不动 symbol（分红/流水无需改名）。 */
    suspend fun repairConvertibleBondTypeForms(): OtcRepairSummary = symbolRepairRunner.runAssetRepair(
        AssetRepairSpec(
            doneKey = RepairGuardKeys.CB_TYPE,
            label = "可转债类型错配修复",
            emptyMessage = "无需修复",
            types = listOf(AssetType.FUND, AssetType.STOCK),
            plan = { assets -> computeConvertibleBondTypeRepairs(assets).let { RepairPlan(it.updates) } },
            // 只改 type 列：整行 copy 写回会覆盖补刷并发写入的 currentPrice/lastSyncTime
            apply = { db, asset, newType ->
                asset.symbol?.let { oldSymbol ->
                    db.assetDao().updateTypeByIdIfUnchanged(
                        id = asset.id,
                        oldSymbol = oldSymbol,
                        type = newType,
                        updateTime = System.currentTimeMillis()
                    )
                } ?: 0
            }
        )
    )

    /** `fund_004502 + STOCK` → FUND：只改 type，不动 symbol。 */
    suspend fun repairFundPrefixTypeForms(): OtcRepairSummary = symbolRepairRunner.runAssetRepair(
        AssetRepairSpec(
            doneKey = RepairGuardKeys.FUND_PREFIX_TYPE,
            label = "fund_ 前缀类型错配修复",
            emptyMessage = "无需修复",
            types = listOf(AssetType.FUND, AssetType.STOCK),
            plan = { assets -> computeFundPrefixTypeRepairs(assets).let { RepairPlan(it.updates, it.skipped) } },
            apply = { db, asset, newType ->
                asset.symbol?.let { oldSymbol ->
                    db.assetDao().updateTypeByIdIfUnchanged(
                        id = asset.id,
                        oldSymbol = oldSymbol,
                        type = newType,
                        updateTime = System.currentTimeMillis()
                    )
                } ?: 0
            }
        )
    )

    /**
     * 6 位场外基金代码被写成 `sz` 前缀（`sz003537` → `fund_003537`），
     * 同时迁移分红/交易流水。只处理 type=FUND，ETF/LOF/REIT/转债跳过。
     * 撞键放弃口径与 [repairOtcSymbolForms] 一致（判定看全库资产，不只 FUND 类型）。
     */
    suspend fun repairSzPrefixedFundForms(): OtcRepairSummary = symbolRepairRunner.runAssetRepair(
        AssetRepairSpec(
            doneKey = RepairGuardKeys.SZ_PREFIX_FUND,
            label = "sz 前缀基金 symbol 形态修复",
            emptyMessage = "无需修复（库中无 sz 前缀的场外基金）",
            types = listOf(AssetType.FUND),
            plan = { assets ->
                computeSzPrefixedFundRepairs(assets).let { RepairPlan(it.updates, it.skipped) }
            },
            rename = { env, asset, fix -> renameWithSymbolAndType(env, asset, fix.symbol, fix.type) }
        )
    )

    /**
     * 老三板 `sh400030` / `400030` → `bj400030`，同时迁移分红/交易流水。
     * 只改 symbol、type 保持原值；撞键放弃口径与 [repairOtcSymbolForms] 一致。
     */
    suspend fun repairDelistedSymbolForms(): DelistedRepairSummary = symbolRepairRunner.runAssetRepair(
        AssetRepairSpec(
            doneKey = RepairGuardKeys.DELISTED_SYMBOL,
            label = "老三板 symbol 形态修复",
            emptyMessage = "无需修复（库中无形态不规范的老三板 symbol）",
            types = listOf(AssetType.STOCK, AssetType.FUND),
            plan = { assets -> computeDelistedSymbolRepairs(assets).let { RepairPlan(it.updates, it.skipped) } },
            rename = { env, asset, newSymbol ->
                renameWithSymbolAndType(env, asset, newSymbol, asset.type)
            }
        )
    )
    /**
     * 创建快照（门面）：写入逻辑已拆到 [SnapshotRepository]。
     * 空组合返回 null 且不删旧行；未知币种整体拒绝；失败原样抛出。
     */
    suspend fun createSnapshot(date: String): AssetSnapshot? =
        snapshotRepository.createSnapshot(date)
    /** 快照编辑（门面）：改金额 + 重算汇总，实现见 [SnapshotRepository.updateSnapshotAmounts]。 */
    suspend fun updateSnapshotAmounts(date: String, input: SnapshotAmountInput): Boolean =
        snapshotRepository.updateSnapshotAmounts(date, input)
    /** 库里有没有任何资产。用于冷启动决定要不要排自动快照（清库后不排，导入资产后自然恢复） */
    suspend fun hasAnyAsset(): Boolean = assetDao.getAssetCount() > 0

    /** 全部分红记录（含手动添加），按除息日倒序。供设置页「导出分红 CSV」一次性落盘 */
    suspend fun getAllDividends(): List<Dividend> =
        StockDatabase.getInstance(context).dividendDao().getAll()

    /**
     * 歧义符号双源探测：用**股票源与基金源的实测结果**判定
     * 「`fund_` + 可转债权段」「sh/sz 前缀 + FUND 类型」这类离线无法判定的存量资产。
     *
     * ## 为什么不进 [SymbolRepairRunner]
     *
     * 那个脚手架的契约是「同步纯函数 + 幂等 + 可重放」，一次读全表、跑纯函数、开一个事务
     * 全部应用完。探测是 suspend 网络 + 逐条三态判定 + 逐条独立事务：混进去会让网络卡住时
     * 整个事务挂在那儿，也会让 `StartupRepairOrderTest` 钉死的「7 个资产类修复」失真。
     * 所以它是独立的一步，由 [com.example.stockdiary.StockDiaryApplication] 在全部一次性
     * 修复（含快照去重）之后单独起一个协程跑。
     *
     * ## 判据
     *
     * 见 [decideAmbiguousProbe]：唯一命中才改，双命中 / 双查无都不改，网络失败不记结论。
     * 守卫逐候选记录（[AmbiguousProbeGuardStore]），已判定完成的候选下次启动不再探测。
     *
     * @return 本轮汇总（候选数 / 改动数 / 跳过数 / 耗时），调用方只打一行日志
     */
    suspend fun probeAmbiguousSymbols(): AmbiguousProbeSummary = ambiguousSymbolProbe.run()

    /** 探测器是重对象（要 DB + 守卫），按需创建一次即可 */
    private val ambiguousSymbolProbe by lazy {
        val db = StockDatabase.getInstance(context)
        AmbiguousSymbolProbe(
            store = RoomAmbiguousSymbolStore(db),
            renamer = RoomSymbolRenamePort(db),
            prober = UnifiedPriceProber,
            guard = AmbiguousProbeGuardStore.create(context),
            // 最近一次同步失败的资产排前面：预算只有 10 个，先修用户看得见的问题。
            // 只影响顺序，不影响「谁有资格入选」（理由见 computeAmbiguousSymbolCandidates）
            failedAssetIds = AssetSyncFailureStore.getInstance(context).failedAssetIds.value
        )
    }

    /**
     * 一次性修复：快照表同日多行去重（保留 timestamp 最大的一条）。
     *
     * 历史成因：2026-10-18 前的 fillMissingSnapshots 逐日回填补快照（date 写被补的
     * 那天、timestamp 写补的时刻），叠加 getSnapshotByDate 无 ORDER BY 只删一条，
     * 用户库里可能存在同 date 多行。createSnapshot 已改为按 date 删全量防止再生产，
     * 存量行在这里清掉。守卫 / 重试 / 失败不置守卫与资产类修复共用 [SymbolRepairRunner]。
     *
     * @return 删掉的行数；无需修复或已修复过返回 0
     */
    suspend fun repairDuplicateSnapshots(): Int =
        symbolRepairRunner.runSnapshotDedup(
            doneKey = RepairGuardKeys.DUP_SNAPSHOT,
            label = "快照同日多行去重"
        )
    /** 替换指定日期的快照（同 createSnapshot 的别名，供价格同步调用） */
    suspend fun replaceSnapshotForDate(date: String): AssetSnapshot? =
        snapshotRepository.replaceSnapshotForDate(date)

    // ==================== 快照读取 / 删除：不再经本类转发（体检第 7 条）====================
    //
    // 12-09 拆出 SnapshotRepository 时，这里有 **17 条**一行转发到它的纯委托；本次下线 16 条，
    // 只留 1 条（原因见末段）。下线的 15 条是：getAllSnapshots /
    // getSnapshotsInDateRange / getSnapshotBeforeDate / getInvalidDateSnapshots /
    // getSnapshotCountFlow / getSnapshotMaxTimestampFlow / getSnapshotsPage / getAllSnapshotsSync /
    // getSnapshotsSinceSync / deleteSnapshotsByDate（以上 10 条按调用方迁移）、
    // getLatestSnapshot / getSnapshotByDate（这 2 条随 StartupOrchestrator / SnapshotWorker 一起迁移），
    // 以及 getSnapshotsSince / getRecentSnapshots / deleteSnapshot（这 3 条全仓零调用方，直接删除）。
    // 第 16 条 isSnapshotManuallyAdjusted 随 2026-12-19「手改保护作废」一并删除。
    //
    // 为什么必须收口：纯委托没有任何附加语义，却让「改快照写入/读取」的人必须同时读两个文件，
    // 也让「谁在读快照」只能靠两层 grep（12-09 只拆了文件、调用图没变）。
    // 现在的调用方：DashboardViewModel / HistoryViewModel / SettingsViewModel / CalendarViewModel
    // 直接持有 `container.snapshotRepository`；StartupOrchestrator 用 `container.snapshotRepository`，
    // SnapshotWorker 用 `SnapshotRepository.getInstance(context)`（同一条单例链路）。
    //
    // **仍未下线的 1 条**（replaceSnapshotForDate）有真实调用方，且经 SyncSnapshotPolicy 的
    // `repository: AssetRepository` 形参传入（该形参由 saveTodaySnapshotIfEligible /
    // refreshTodaySnapshotAfterImport 的 5 个生产调用点传入）。收掉它要连带改这两个签名 +
    // PriceSyncWorker / StartupOrchestrator / 两个导入 VM / TwoPhaseRefreshRunner + 3 个测试类，
    // 属下一轮，见 HANDOFF 的余项清单。

    /**
     * 添加或合并股票/基金资产（替代旧 Portfolio 逻辑）
     * 如果已存在同 symbol 且同 account 的资产，则合并数量并重新计算加权成本价；
     * 不同账户的持仓独立核算，不跨账户合并。
     * 资产变更与交易记录写入在同一事务中执行，确保数据一致。
     */
    suspend fun addOrUpdateStockAsset(
        symbol: String,
        name: String,
        balance: Double,
        price: Double,
        account: String,
        assetType: AssetType = AssetType.STOCK,
        fee: Double = 0.0,
        currency: String = "CNY",
        dueDate: String? = null,
        notes: String? = null,
        interestRate: Double? = null,
        currentPrice: Double? = null,
        /**
         * 是否同步写入一笔 BUY 交易记录。默认 true（加仓/补仓路径应记交易）。
         * 手动「添加资产」路径传 false：否则补录一笔历史持仓会被记成「今天按市价买入」，
         * 误导导出对账单与交易流水（#5）。加密货币走 [upsertCryptoAsset] 本身就不记交易。
         */
        recordTransaction: Boolean = true
    ): Asset {
        val now = System.currentTimeMillis()
        // 存储边界强制统一代码形态与类型：与新增表单、编辑页共用 SymbolPolicy.resolve。
        // 只归一 symbol 不改 type 会留下 STOCK + fund_ 这类取不到价的坏行；
        // 该函数对已规范化的输入幂等，调用方提前归一过也不会有变化。
        val resolved = SymbolPolicy.resolve(assetType, symbol)
        val normalizedSymbol = resolved.symbol
        val resolvedType = resolved.type

        val result = StockDatabase.getInstance(context).withTransaction {
            // 按 symbol + account 查找：不同账户的同名持仓独立核算，不跨账户合并
            val existingAsset = assetDao.getAssetBySymbolAndAccount(normalizedSymbol, account)

            val resultAsset = if (existingAsset != null) {
                val newBalance = existingAsset.balance + balance
                // 成本含买入手续费（与券商 App「摊薄成本」口径一致），全项目统一此口径
                val newPurchasePrice = computeWeightedPurchasePrice(
                    existingBalance = existingAsset.balance,
                    existingPurchasePrice = existingAsset.purchasePrice,
                    addedQuantity = balance,
                    tradePrice = price,
                    fee = fee
                )
                assetDao.updateBalanceAndPrice(existingAsset.id, newBalance, newPurchasePrice, now)
                existingAsset.copy(
                    balance = newBalance,
                    purchasePrice = newPurchasePrice,
                    lastUpdateTime = now
                )
            } else {
                val newAsset = Asset(
                    name = name,
                    type = resolvedType,
                    symbol = normalizedSymbol,
                    account = account,
                    balance = balance,
                    // 新建成仓时同样把手续费摊入成本
                    purchasePrice = computeWeightedPurchasePrice(
                        existingBalance = 0.0,
                        existingPurchasePrice = 0.0,
                        addedQuantity = balance,
                        tradePrice = price,
                        fee = fee
                    ),
                    // 新建分支：把表单里的币种/到期日/备注/利率/现价一并落库，
                    // 否则外币（如美股 USD）会被静默重置成 CNY、到期日存了看不到。
                    currency = currency,
                    dueDate = dueDate,
                    notes = notes,
                    interestRate = interestRate,
                    currentPrice = currentPrice,
                    // 表单里带入的 currentPrice 是实时抓到的行情/净值；有值即视为已同步一次，
                    // 否则自动快照的新鲜度门槛会把刚添加的资产判成“从未同步”。
                    lastSyncTime = if (currentPrice != null && currentPrice > 0.0) now else 0L,
                    lastUpdateTime = now
                )
                // 与 insertAsset / updateAsset / upsertCryptoAsset 同口径：
                // 新建分支此前整条绕过 sanitize，balance/purchasePrice/currentPrice 的数值钳制全不生效。
                val sanitized = AssetWriteSanitizer.sanitize(newAsset)
                // currentPrice 被钳掉时不能保留「已同步」的 lastSyncTime（否则自动快照新鲜度误判）。
                val safeNewAsset = if (sanitized.currentPrice != null && sanitized.currentPrice > 0.0) {
                    sanitized
                } else {
                    sanitized.copy(lastSyncTime = 0L)
                }
                val newId = assetDao.insertAsset(safeNewAsset)
                safeNewAsset.copy(id = newId)
            }

            // 在同一事务中写入交易记录，失败时整体回滚。
            // recordTransaction 默认 true（加仓/补仓记交易）；手动「添加」路径传 false，
            // 否则补录历史持仓会被记成「今天按市价买入」，误导对账单（#5）。
            if (recordTransaction) {
                transactionRecorder.record(
                    normalizedSymbol, name, TransactionType.BUY.value, balance, price, fee, account = account
                )
            }
            resultAsset
        }
        refreshTodaySnapshotAfterAssetChange()
        return result
    }

    /**
     * 卖出股票/基金资产
     * 如果数量 >= 持有量，则删除资产；否则减少数量。
     * 资产变更与交易记录写入在同一事务中执行，确保数据一致。
     */
    suspend fun sellStockAsset(
        asset: Asset,
        quantity: Double,
        fee: Double = 0.0,
        price: Double? = null
    ): Asset? {
        val now = System.currentTimeMillis()
        // 成交价由调用方显式传入（用户填写的成交价或回退后的参考价）；
        // 未传时才回退到 currentPrice ?: purchasePrice，避免落库与流水价格不一致。
        val tradePrice = resolvePositionTradePrice(
            inputPrice = price,
            currentPrice = asset.currentPrice,
            purchasePrice = asset.purchasePrice
        )

        var deletedSymbol: String? = null
        val result = StockDatabase.getInstance(context).withTransaction {
            if (quantity >= asset.balance) {
                assetDao.deleteAsset(asset)
                deletedSymbol = asset.symbol
                transactionRecorder.record(
                    asset.symbol ?: "",
                    asset.name,
                    TransactionType.SELL.value,
                    asset.balance,
                    tradePrice,
                    fee,
                    account = asset.account
                )
                null
            } else {
                val newBalance = asset.balance - quantity
                assetDao.updateBalance(asset.id, newBalance, now)
                transactionRecorder.record(
                    asset.symbol ?: "",
                    asset.name,
                    TransactionType.SELL.value,
                    quantity,
                    tradePrice,
                    fee,
                    account = asset.account
                )
                asset.copy(balance = newBalance, lastUpdateTime = now)
            }
        }
        if (deletedSymbol != null) {
            clearSymbolRuntimeCaches(deletedSymbol)
        }
        refreshTodaySnapshotAfterAssetChange()
        return result
    }

    /**
     * 更新资产的基本信息（数量和成本价）
     */
    suspend fun updateAssetPosition(asset: Asset, newBalance: Double, newPurchasePrice: Double) {
        val now = System.currentTimeMillis()
        assetDao.updateBalanceAndPrice(asset.id, newBalance, newPurchasePrice, now)
        refreshTodaySnapshotAfterAssetChange()
    }

    /**
     * 公开方法：在独立事务中记录交易。
     * 注意：当与资产变更一起调用时，应优先使用 [TransactionRecorder.record] 以避免事务嵌套。
     */
    suspend fun recordTransaction(
        symbol: String,
        name: String,
        type: String,
        quantity: Double,
        price: Double,
        fee: Double = 0.0
    ) {
        StockDatabase.getInstance(context).withTransaction {
            transactionRecorder.record(symbol, name, type, quantity, price, fee)
        }
    }

    companion object {
        @SuppressLint("StaticFieldLeak")
        @Volatile
        private var instance: AssetRepository? = null

        // 一次性修复的守卫键 / 尝试计数键 / 重试语义统一在 RepairGuardKeys 与
        // SymbolRepairRunner（见 SymbolRepairRunner.kt）；这里只保留恢复备份时的清守卫入口。
        fun getInstance(context: Context): AssetRepository {
            return instance ?: synchronized(this) {
                instance ?: AssetRepository(
                    assetDao = StockDatabase.getInstance(context).assetDao(),
                    snapshotDao = StockDatabase.getInstance(context).snapshotDao(),
                    context = context.applicationContext
                ).also { instance = it }
            }
        }
    }

    /**
     * 备份恢复成功后清掉全部一次性修复守卫，让下一轮启动重新检查刚写回的旧数据。
     * 不在这里直接跑修复：恢复是在 ViewModel 的事务后执行的，修复要排在启动链路里
     * 与其它 repair 保持同一顺序；清守卫只是打开下一轮的大门，幂等且无副作用。
     */
    fun resetRepairGuards() {
        val prefs = context.getSharedPreferences(RepairGuardKeys.PREFS, Context.MODE_PRIVATE)
        val editor = prefs.edit()
        RepairGuardKeys.all.forEach { editor.remove(it) }
        // 尝试计数也必须一起清：否则恢复备份后只剩最后一次机会，
        // 3 次语义会变成「累计历史启动次数」，与重置的意图相悖。
        clearRepairAttemptKeys(editor)
        // 歧义符号探测的守卫键带资产 id（键数量随资产变化），无法列进 RepairGuardKeys.all，
        // 按前缀扫出来一起清：不同步清掉的话，恢复备份后新库里的资产 id 恰好命中旧键，
        // 会被当成「已有结论」而永不探测。
        prefs.all.keys
            .filter { it.startsWith(AmbiguousProbeGuardStore.KEY_PREFIX) }
            .forEach { editor.remove(it) }
        editor.apply()
    }

    /** 给七个一次性修复的守卫键统一清掉尝试计数，语义见 RepairGuardKeys.attemptsKey。 */
    private fun clearRepairAttemptKeys(editor: SharedPreferences.Editor) {
        RepairGuardKeys.all.forEach { editor.remove(RepairGuardKeys.attemptsKey(it)) }
    }
}

/**
 * LD 脏符号改名的三表级联（在 [SymbolRepairRunner] 的事务内调用）。
 *
 * 为什么补级联：历史主路径里 CRYPTO 不记交易（`upsertCryptoAsset` 绕过 `recordTransaction`），
 * 但 [recordTransaction] 是 public、`transactions` 表也没有资产类型约束。只要别的入口给
 * CRYPTO 记过一笔流水，只改 `assets.symbol` 就会让那些记录按旧 symbol 失联。分红与流水
 * 都按字符串 symbol 关联，改名要一起改，口径与另 3 个启动修复当时一致：分红走
 * [com.example.stockdiary.database.DividendDao.renameSymbolMerging]、流水走
 * [com.example.stockdiary.database.TransactionDao.renameSymbol]。
 *
 * `oldSymbol` 为空时不写任何表：没有可以按旧键迁移的历史。
 */
internal suspend fun applyLdSymbolRename(db: StockDatabase, asset: Asset, newSymbol: String): Int {
    val oldSymbol = asset.symbol ?: return 0
    // 定向条件更新：整行 updateAsset(copy) 会覆盖补刷并发写入的 currentPrice/lastSyncTime；
    // 0 行说明资产已被用户改过，不再按旧 symbol 迁走分红/流水。
    val updated = db.assetDao().updateSymbolAndTypeByIdIfUnchanged(
        id = asset.id,
        oldSymbol = oldSymbol,
        symbol = newSymbol,
        type = asset.type,
        updateTime = System.currentTimeMillis()
    )
    if (updated != 1) {
        AppLogger.w(
            "LD 符号改名跳过级联：资产已被并发修改（id=${asset.id}）",
            "AssetRepository"
        )
        return 0
    }
    db.dividendDao().renameSymbolMerging(oldSymbol, newSymbol)
    db.transactionDao().renameSymbol(oldSymbol, newSymbol)
    return 1
}

/**
 * 落库前决定「万份收益」是否可写。
 *
 * 货基万份收益是年化收入的直接输入；某天接口返回 0（新基金首日/数据未更新）或解析降级成
 * null 时，若照写会覆盖上一次有效值，导致该货基年化收入一直显示 0，直到下次成功解析。
 * 因此只有「有限且大于 0」才算有效，其余返回 null —— DAO 侧用 COALESCE 保留旧值。
 *
 * **保守取舍（已知局限）**：这里没有时间戳，也不做「连续 N 次 0 才认定真的归零」的判定，
 * 只要本轮取值无效就保留上一次有效值。若某货基万份收益**真的降为 0**（不再派息），
 * 旧值会被一直沿用，年化收入可能虚高。宁可虚高也不静默掉到 0（后者会触发用户可见的
 * 「分红跳动」），真要区分需引入带时间戳的连续性判定，本轮不动。
 */
internal fun millionCopiesIncomeToPersist(incoming: Double?): Double? =
    incoming?.takeIf { it.isFinite() && it > 0.0 }

/**
 * 「万份收益被过滤」的诊断日志文案；不需要打印时返回 null。
 *
 * 只有「本来就带了值、但被判无效」（0 / 负值 / NaN / Infinity）才值得记一行：
 * `incoming == null` 表示该标的本就没有万份收益（股票、加密货币、退市股都由
 * `PendingPriceWrite(symbol, price)` 不传 mci），每只资产每轮各打一行会挤占
 * app.log 环形缓冲，反而冲掉真正要看的 WARN 与轮次汇总。
 */
internal fun filteredMciLogMessage(symbol: String, incoming: Double?): String? {
    if (incoming == null) return null
    if (millionCopiesIncomeToPersist(incoming) != null) return null
    return "万份收益被过滤、保留上一次有效值: $symbol incoming=$incoming 原因=仅放行有限且大于0的值"
}

/**
 * 一次性修复「无需改动 / 未收敛」分支的日志文案。
 *
 * `updates` 为空或仍有 `skipped` 有两种完全不同的情况：真的没脏数据，或有条目因
 * 碰撞/撞码无法自动处理（库里同时存在 `004502` 与 `fund_004502`，或 `fund_110059`
 * 无法离线判断是转债还是真基金）。后者必须打 WARN 告诉排查者「需要手工确认」——
 * 早前四个 repair 的空分支一律打 INFO「无需修复」并直接 return，把信号完全吞掉。
 *
 * 抽成纯函数让各 repair 共用同一口径，且可直接单测，不必起 Android 上下文。
 * @return null 表示没有跳过，调用方打 INFO「无需修复」；非 null 是要打 WARN 的文案
 */
internal fun repairSkippedLogMessage(label: String, skipped: List<Long>): String? =
    if (skipped.isEmpty()) null
    else "$label：跳过 ${skipped.size} 条（规范形态已存在或撞码需人工确认），需手工处理，资产 id=$skipped"
