package com.example.stockdiary.data.repository

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import com.example.stockdiary.utils.AppLogger
import com.example.stockdiary.utils.ExchangeRateManager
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
import com.example.stockdiary.database.Transaction
import com.example.stockdiary.database.TransactionType
import com.example.stockdiary.data.contract.PendingPriceWrite
import com.example.stockdiary.data.contract.planSnapshotDedup
import com.example.stockdiary.data.calculator.SnapshotAmountEditor
import com.example.stockdiary.data.calculator.SnapshotAmountInput
import com.example.stockdiary.data.prefs.SnapshotManualAdjustmentStore
import com.example.stockdiary.data.sync.MarketClock
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.CancellationException
import java.util.Collections
import kotlin.math.abs

class AssetRepository private constructor(
    private val assetDao: AssetDao,
    private val snapshotDao: SnapshotDao,
    private val context: Context
) {

    /** 启动一次性修复的共用脚手架：守卫、重试计数、空分支、事务、日志。 */
    private val symbolRepairRunner by lazy {
        SymbolRepairRunner(context, assetDao, snapshotDao)
    }
    
    fun getAllAssets(): Flow<List<Asset>> = assetDao.getAllAssets()

    /** 日历等只关心部分资产类型的场景：把类型过滤下推到 SQL，避免全表拉取后在内存里 filter */
    fun getAssetsByTypesFlow(types: List<AssetType>): Flow<List<Asset>> = assetDao.getAssetsByTypesFlow(types)
    
    fun getAssetsByType(type: AssetType): Flow<List<Asset>> = assetDao.getAssetsByType(type)
    
    suspend fun getAssetById(id: Long): Asset? = assetDao.getAssetById(id)
    
    suspend fun getAssetBySymbol(symbol: String): Asset? = assetDao.getAssetBySymbol(symbol)
    
    suspend fun getAssetsBySymbols(symbols: List<String>): List<Asset> = 
        assetDao.getAssetsBySymbols(symbols)
    
    suspend fun getAllAccounts(): List<String> = assetDao.getAllAccounts()
    
    /**
     * 写入侧合法性兜底（对应 [Asset.init] 已移除的 require 校验）。
     *
     * 历史脏行可能在库里（空白 name、负值 purchasePrice、非加密类的负 balance），
     * 读路径必须永远安全；合法性改在这里落库前把关：空白 name 用 symbol 兜底、
     * 负参考单价归零、非加密类的负数量归零。对合法数据是无操作。
     */
    private fun Asset.sanitizeForWrite(): Asset {
        var a = this
        // 存储边界统一代码形态：insert / update / import 全部经过这里，
        // 新写入一律落成 [StockCodeManager.normalizeSymbolForType] 的结果。
        // 存量不回填、不做迁移：旧形态仍靠既有 repair 任务处理，读侧（如日历聚合）
        // 自己按归一键分组兜住。
        a.symbol?.let { raw ->
            val trimmed = raw.trim()
            // 加密行里 `#loan` / `#collateral` 是库内**稳定唯一键**（重复导入必须命中同一行）。
            // normalizeSymbolForType 对 CRYPTO 做字母数字过滤，会把 `#` 和后缀一起剥掉，
            // 于是每次导入都插一条新的负债行、净值随导入次数线性崩坏。带后缀的一律原样保留。
            val normalized = when {
                a.type == AssetType.STOCK || a.type == AssetType.FUND ->
                    StockCodeManager.normalizeSymbolForType(a.type, trimmed)
                a.type == AssetType.CRYPTO && '#' !in trimmed ->
                    StockCodeManager.normalizeSymbolForType(a.type, trimmed)
                else -> trimmed
            }
            a = a.copy(symbol = normalized.takeIf { it.isNotBlank() })
        }
        if (a.name.isBlank()) a = a.copy(name = a.symbol ?: "未命名资产")
        // 数值边界：只钳「非有限」与「荒谬量级」，不碰正常负数之外语义（加密的负 balance 是负债）。
        // 为什么必须有这一层：totalValue = balance × price。输入 1e308 会让它溢出成 Infinity，
        // 一旦写进快照的 REAL 列就永久固化 —— SUM 掺入 Infinity 后**所有历史点一起失真**，
        // 而且 BackupCodec.requireFinitePayload 会永远拒绝这份备份（提示是
        // 「snapshotXXX.netAssets 非有限值」，用户根本想不到是自己输的数造成的）。
        // 价格路径（updatePriceBySymbol / updatePricesInTransaction）已有 isFinite 护栏，
        // 这里补的是数量/参考价这一侧 —— 同一份代码里两侧口径要一致。
        if (!a.purchasePrice.isFinite() || a.purchasePrice > MAX_SANE_PRICE || a.purchasePrice < 0) {
            a = a.copy(purchasePrice = 0.0)
        }
        if (!a.balance.isFinite() || abs(a.balance) > MAX_SANE_BALANCE) {
            a = a.copy(balance = 0.0)
        } else if (a.balance < 0 && a.type != AssetType.CRYPTO) {
            a = a.copy(balance = 0.0)
        }
        return a
    }

    suspend fun insertAsset(asset: Asset): Long {
        val id = try {
            assetDao.insertAsset(asset.sanitizeForWrite())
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
     * 只在「今天已有快照」时覆盖刷新；没保存过快照的日子不擅自新建（自动快照另有
     * 新鲜度门槛，见 SnapshotWorker）。createSnapshot 对空组合返回 null 且不删旧行，
     * 因此清空最后一笔资产不会抹掉已有快照。
     *
     * 快照是附属动作：刷新失败只记日志，不能把资产保存/删除本身打成失败。
     */
    private suspend fun refreshTodaySnapshotAfterAssetChange() {
        try {
            // 快照 date 是键型日期，统一按北京时间（出国/跨零点也归北京这一日）
            val today = MarketClock.todayKey()
            if (snapshotDao.getSnapshotByDate(today) == null) return
            createSnapshot(today)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.e("刷新当日快照失败（不影响资产变更）: ${e.message}", e, "AssetRepository")
        }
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
        val normalizedSymbol = StockCodeManager.normalizeSymbolForType(AssetType.CRYPTO, asset.symbol ?: "")
        val id = StockDatabase.getInstance(context).withTransaction {
            val now = System.currentTimeMillis()
            val existing = if (normalizedSymbol.isNotBlank()) {
                assetDao.getAssetBySymbolAndAccount(normalizedSymbol, asset.account)
                    // 兼容升级前的旧数据：当时 CRYPTO 代码未归一（库里可能是 BTC/USDT），
                    // 精确匹配不到，按归一化后的代码在内存里再找一次，否则仍会插出第二条
                    ?: assetDao.getAllAssets().first().firstOrNull { candidate ->
                        candidate.type == AssetType.CRYPTO &&
                            candidate.account == asset.account &&
                            StockCodeManager.normalizeSymbolForType(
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
                    purchasePrice = asset.purchasePrice,
                    currentPrice = asset.currentPrice,
                    currency = asset.currency,
                    dueDate = asset.dueDate,
                    notes = asset.notes,
                    interestRate = asset.interestRate,
                    lastUpdateTime = now
                )
                assetDao.updateAsset(updated.sanitizeForWrite())
                existing.id
            } else {
                val newAsset = asset.copy(symbol = normalizedSymbol.takeIf { it.isNotBlank() })
                assetDao.insertAsset(newAsset.sanitizeForWrite())
            }
        }
        refreshTodaySnapshotAfterAssetChange()
        return id
    }
    
    suspend fun insertAssets(assets: List<Asset>) = assetDao.insertAssets(assets.map { it.sanitizeForWrite() })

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
     * 更新资产。编辑页改了代码时，**分红与交易记录必须跟着改 symbol**。
     *
     * 分红/交易按 symbol 关联：只改 assets 会让人工编辑过的代码与历史记录脱钩——
     * 详情页分红消失、日历漏掉已持有的标的、导出留下当前持仓已不存在的孤儿记录。
     * 合并语义与启动修复完全一致：[DividendDao.renameSymbolMerging] 把同日重复分红
     * 合并到目标代码，[TransactionDao.renameSymbol] 迁移交易流水，不另起一套策略。
     */
    suspend fun updateAsset(asset: Asset) {
        // 与 insert/import 同一边界：更新也走归一，避免编辑后写回旧形态
        val sanitized = asset.sanitizeForWrite()
        val oldSymbol = assetDao.getAssetById(asset.id)?.symbol
        val newSymbol = sanitized.symbol
        if (oldSymbol != null && newSymbol != null && oldSymbol != newSymbol) {
            val db = StockDatabase.getInstance(context)
            db.withTransaction {
                assetDao.updateAsset(sanitized)
                db.dividendDao().renameSymbolMerging(oldSymbol, newSymbol)
                db.transactionDao().renameSymbol(oldSymbol, newSymbol)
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
            }
        }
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
        assetDao.deleteAsset(asset)
        refreshTodaySnapshotAfterAssetChange()
    }
    
    suspend fun deleteAssetById(id: Long) {
        assetDao.deleteAssetById(id)
        refreshTodaySnapshotAfterAssetChange()
    }

    suspend fun deleteAllAssets() = assetDao.deleteAllAssets()

    suspend fun deleteAssetsByIds(ids: Set<Long>) {
        assetDao.deleteAssetsByIds(ids)
        // 批量删除同样是用户在资产页发起的删除，和单删一样要把今天的快照跟上
        refreshTodaySnapshotAfterAssetChange()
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
            // 分红"抓过/没分红"的负缓存同样要清：否则旧标的被认为 7 天内抓过且无分红，
            // 清完库后最长 7 天不再真正重抓，分红一直空白（见 DividendRepository.clearFetchState）。
            DividendRepository.getInstance(context).clearFetchState()
        }
        // 快照都没了，手动修正标记也没有指向对象
        SnapshotManualAdjustmentStore.getInstance(context).clearAll()
    }
    
    suspend fun getAssetsByTypes(types: List<AssetType>): List<Asset> {
        return assetDao.getAssetsByTypes(types)
    }

    /**
     * 一次性修复已存的 LD 锁仓脏符号（`LDBCHUSDT` → `BCHUSDT`）。
     * 脚手架（守卫、重试、空分支、事务、日志）见 [SymbolRepairRunner]。
     */
    suspend fun repairLdDirtySymbols(): LdRepairSummary = symbolRepairRunner.runAssetRepair(
        AssetRepairSpec(
            doneKey = RepairGuardKeys.LD,
            label = "LD 脏符号修复",
            emptyMessage = "无需修复（库中无 LD 脏符号）",
            types = listOf(AssetType.CRYPTO),
            plan = { assets -> computeLdRepairs(assets).let { RepairPlan(it.updates, it.skipped) } },
            apply = { db, asset, newSymbol -> db.assetDao().updateAsset(asset.copy(symbol = newSymbol)) }
        )
    )

    /** 场外基金 `004502` → `fund_004502`，同时迁移分红/交易流水（否则整段失联）。 */
    suspend fun repairOtcSymbolForms(): OtcRepairSummary = symbolRepairRunner.runAssetRepair(
        AssetRepairSpec(
            doneKey = RepairGuardKeys.OTC_SYMBOL,
            label = "场外基金 symbol 形态修复",
            emptyMessage = "无需修复（库中无纯数字场外 symbol）",
            types = listOf(AssetType.FUND, AssetType.STOCK),
            plan = { assets -> computeOtcSymbolRepairs(assets).let { RepairPlan(it.updates, it.skipped) } },
            apply = { db, asset, fix ->
                val oldSymbol = asset.symbol
                if (oldSymbol != null) {
                    // 只改 symbol 不改 type 会拿 fund_ 代码去问股票源，取价永久失败
                    db.assetDao().updateAsset(asset.copy(symbol = fix.symbol, type = fix.type))
                    // 分红与交易流水按 symbol 关联，必须跟着改名，否则整段失联
                    db.dividendDao().renameSymbolMerging(oldSymbol, fix.symbol)
                    db.transactionDao().renameSymbol(oldSymbol, fix.symbol)
                }
            }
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
            apply = { _, _, _ -> }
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
            apply = { db, asset, newType -> db.assetDao().updateAsset(asset.copy(type = newType)) }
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
            apply = { db, asset, newType -> db.assetDao().updateAsset(asset.copy(type = newType)) }
        )
    )

    /** 老三板 `sh400030` / `400030` → `bj400030`，同时迁移分红/交易流水。 */
    suspend fun repairDelistedSymbolForms(): DelistedRepairSummary = symbolRepairRunner.runAssetRepair(
        AssetRepairSpec(
            doneKey = RepairGuardKeys.DELISTED_SYMBOL,
            label = "老三板 symbol 形态修复",
            emptyMessage = "无需修复（库中无形态不规范的老三板 symbol）",
            types = listOf(AssetType.STOCK, AssetType.FUND),
            plan = { assets -> computeDelistedSymbolRepairs(assets).let { RepairPlan(it.updates, it.skipped) } },
            apply = { db, asset, newSymbol ->
                val oldSymbol = asset.symbol
                if (oldSymbol != null) {
                    db.assetDao().updateAsset(asset.copy(symbol = newSymbol))
                    db.dividendDao().renameSymbolMerging(oldSymbol, newSymbol)
                    db.transactionDao().renameSymbol(oldSymbol, newSymbol)
                }
            }
        )
    )
    /**
     * 创建快照。如果指定日期已存在快照，则先删除**全部**同日旧行再插入新快照，
     * 确保同一天只有一条记录，避免图表上出现多个重叠点。
     *
     * 空组合（一个持仓都没有）返回 null 且不落库：净资产 0 的「空快照」不是真实
     * 数据点，落在序列开头会被 dropLeadingEmptySnapshots 砍掉，落在**中段**
     * （清库后重建数据的场景）会把最大回撤打成 100%、月度收益做出假暴跌。
     */
    suspend fun createSnapshot(date: String): AssetSnapshot? {
        val created = try {
            StockDatabase.getInstance(context).withTransaction {
                // 先取持仓、确认非空，才删同日旧行。
                //
                // 顺序反过来的后果很隐蔽：从前是先 deleteSnapshotsByDate 再判空，而这里的
                // return@withTransaction null 只是让 lambda 正常返回、**不会回滚事务**，删除照旧提交
                // —— 于是清仓后点「保存快照」，当天原本正常的快照被静默抹掉，用户只看到
                // 「创建快照失败」，历史曲线白白少一个点。
                val assets = assetDao.getAllAssets().first()
                // 用 isDebt 而不是 type.isLiability：后者只看类型，而「余额为负的加密借币」
                // 是 CRYPTO 类型 + balance<0，也算负债。只按类型判的话，组合里只剩负余额残行时
                // 守卫仍认为「有资产」→ 落一条 totalAssets=0 / netAssets<0 的假快照，
                // 而快照汇总本身用的是 isDebt —— 两套口径会让最大回撤被打成 100%。
                if (assets.none { !it.isDebt }) {
                    AppLogger.i("无持仓，跳过创建快照（不删当天已有行）: $date", "AssetRepository")
                    return@withTransaction null
                }
                // 未知币种一旦落库，历史里就会固化一份按 1:1 猜出来的假账。
                // 保存前整体拒绝（手动保存会把这个异常原文弹给用户；自动快照只记日志），
                // 绝不按 1:1 估算后写入。
                val unknownCurrencies = assets
                    .map { it.currency.uppercase() }
                    .filterNot { ExchangeRateManager.isKnownCurrency(it) }
                    .distinct()
                if (unknownCurrencies.isNotEmpty()) {
                    throw IllegalStateException(
                        "币种 ${unknownCurrencies.joinToString("、")} 没有可用汇率，" +
                            "请先在设置中确认币种或改为人民币"
                    )
                }
                snapshotDao.deleteSnapshotsByDate(date)
                val previousSnapshot = snapshotDao.getLatestSnapshot()
                val snapshot = AssetSnapshot.fromAssets(assets, date, previousSnapshot)
                val snapshotId = snapshotDao.insertSnapshot(snapshot)
                AppLogger.i("Snapshot created: ${snapshot.date}, netAssets=${snapshot.netAssets}, totalAssets=${snapshot.totalAssets}")
                snapshot.copy(id = snapshotId)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // 真正的失败必须抛出去，不能吞成 null：调用方把 null 解释为「当天没有持仓」，
            // 磁盘满/DB 锁等异常会被误报成「没有持仓，未保存快照」，用户按提示反复重试也没用。
            // null 的语义从此只有一个：确实没有可计入的持仓，主动跳过。
            AppLogger.e("Failed to create snapshot: ${e.message}", e)
            throw e
        }
        // 重存/自动快照覆盖都是机器重算，该日原来的「手动修正」标记不再成立。
        // 失败或主动跳过（null）不动标记：库里那一行并没有被覆盖。
        created?.let { SnapshotManualAdjustmentStore.getInstance(context).clear(date) }
        return created
    }

    /**
     * 快照编辑：直接改写某一天的五个分类金额并重算总资产/净资产。
     *
     * 只改金额与汇总字段，`date`/`timestamp`/历史成本列原样保留（快照日期不可改）。
     * 与旧值完全一致时直接返回 false，不写库也不打标记。
     *
     * @return 是否真的写入了一行
     */
    suspend fun updateSnapshotAmounts(date: String, input: SnapshotAmountInput): Boolean {
        val snapshot = snapshotDao.getSnapshotByDate(date) ?: return false
        val updated = SnapshotAmountEditor.apply(snapshot, input)
        if (updated == snapshot) return false
        snapshotDao.updateSnapshot(updated)
        SnapshotManualAdjustmentStore.getInstance(context).mark(date)
        AppLogger.i(
            "Snapshot edited: $date, totalAssets=${updated.totalAssets}, netAssets=${updated.netAssets}",
            "AssetRepository"
        )
        return true
    }

    /** 库里有没有任何资产。用于冷启动决定要不要排自动快照（清库后不排，导入资产后自然恢复） */
    suspend fun hasAnyAsset(): Boolean = assetDao.getAssetCount() > 0

    /** 全部分红记录（含手动添加），按除息日倒序。供设置页「导出分红 CSV」一次性落盘 */
    suspend fun getAllDividends(): List<Dividend> =
        StockDatabase.getInstance(context).dividendDao().getAll()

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
    /**
     * 替换指定日期的快照（语义与 createSnapshot 相同，保留别名供价格同步调用）
     */
    suspend fun replaceSnapshotForDate(date: String): AssetSnapshot? {
        return createSnapshot(date)
    }

    suspend fun getLatestSnapshot(): AssetSnapshot? = snapshotDao.getLatestSnapshot()

    suspend fun getSnapshotByDate(date: String): AssetSnapshot? = snapshotDao.getSnapshotByDate(date)

    fun getAllSnapshots(): Flow<List<AssetSnapshot>> = snapshotDao.getAllSnapshots()

    /** 历史页按所选周期查询窗口内的快照（date 范围，含今天） */
    fun getSnapshotsInDateRange(startDate: String, endDate: String): Flow<List<AssetSnapshot>> =
        snapshotDao.getSnapshotsInDateRange(startDate, endDate)

    /** 周期窗口前最近的一条基准点 */
    fun getSnapshotBeforeDate(startDate: String): Flow<AssetSnapshot?> =
        snapshotDao.getSnapshotBeforeDate(startDate)

    /** date 非法的历史脏行，供窗口过滤时按 timestamp 兜底 */
    fun getInvalidDateSnapshots(): Flow<List<AssetSnapshot>> =
        snapshotDao.getInvalidDateSnapshots()

    /** 「全部」周期分页读取的失效信号 */
    fun getSnapshotCountFlow(): Flow<Int> = snapshotDao.getSnapshotCountFlow()

    fun getSnapshotMaxTimestampFlow(): Flow<Long?> = snapshotDao.getSnapshotMaxTimestampFlow()

    /** 「全部」周期分批读取的一页（按 timestamp 升序） */
    suspend fun getSnapshotsPage(limit: Int, offset: Int): List<AssetSnapshot> =
        snapshotDao.getSnapshotsPaged(offset = offset, limit = limit)

    fun getSnapshotsSince(startTime: Long): Flow<List<AssetSnapshot>> = 
        snapshotDao.getSnapshotsSince(startTime)

    /** 导出用：同步取全部快照（避免 ViewModel 直连 DAO） */
    suspend fun getAllSnapshotsSync(): List<AssetSnapshot> = snapshotDao.getAllSnapshotsSync()

    /** 日历用：取某时刻之后的快照（挂起版，避免 ViewModel 直连 DAO） */
    suspend fun getSnapshotsSinceSync(startTime: Long): List<AssetSnapshot> =
        snapshotDao.getSnapshotsSinceSync(startTime)
    
    fun getRecentSnapshots(limit: Int): Flow<List<AssetSnapshot>> = 
        snapshotDao.getRecentSnapshots(limit)
    
    suspend fun deleteSnapshot(snapshot: AssetSnapshot) = snapshotDao.deleteSnapshot(snapshot)

    /** 快照管理用：删掉某一天的全部快照行（同日多行一并清掉） */
    suspend fun deleteSnapshotsByDate(date: String) {
        snapshotDao.deleteSnapshotsByDate(date)
        // 该日已不存在，手动修正标记一并清掉，避免删除后重新自动生成时误标
        SnapshotManualAdjustmentStore.getInstance(context).clear(date)
    }
    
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
                val newPurchasePrice = if (newBalance > 0) {
                    ((existingAsset.balance * existingAsset.purchasePrice) + (balance * price) + fee) / newBalance
                } else {
                    price
                }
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
                    purchasePrice = if (balance > 0) price + fee / balance else price,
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
                val newId = assetDao.insertAsset(newAsset)
                newAsset.copy(id = newId)
            }

            // 在同一事务中写入交易记录，失败时整体回滚。
            // recordTransaction 默认 true（加仓/补仓记交易）；手动「添加」路径传 false，
            // 否则补录历史持仓会被记成「今天按市价买入」，误导对账单（#5）。
            if (recordTransaction) {
                recordTransactionInternal(normalizedSymbol, name, TransactionType.BUY.value, balance, price, fee)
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
    suspend fun sellStockAsset(asset: Asset, quantity: Double, fee: Double = 0.0): Asset? {
        val now = System.currentTimeMillis()

        val result = StockDatabase.getInstance(context).withTransaction {
            if (quantity >= asset.balance) {
                assetDao.deleteAsset(asset)
                recordTransactionInternal(
                    asset.symbol ?: "",
                    asset.name,
                    TransactionType.SELL.value,
                    asset.balance,
                    asset.currentPrice ?: asset.purchasePrice,
                    fee
                )
                null
            } else {
                val newBalance = asset.balance - quantity
                assetDao.updateBalance(asset.id, newBalance, now)
                recordTransactionInternal(
                    asset.symbol ?: "",
                    asset.name,
                    TransactionType.SELL.value,
                    quantity,
                    asset.currentPrice ?: asset.purchasePrice,
                    fee
                )
                asset.copy(balance = newBalance, lastUpdateTime = now)
            }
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
     * 注意：当与资产变更一起调用时，应优先使用 [recordTransactionInternal] 以避免事务嵌套。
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
            recordTransactionInternal(symbol, name, type, quantity, price, fee)
        }
    }

    /**
     * 进程内「刚记录过」的交易指纹 → 时间戳，用于短时间窗内的重复调用去重。
     *
     * 旧口径是按 (symbol,type,quantity,price,date) 五元组**持久化**判重
     * （transactionDao.findDuplicate）：用户同一天、同价位、同数量的两笔真实分批买入
     * （例如两笔各 100 股）会被当成重复而静默丢弃 —— 交易流水与持仓数量凭空少计。
     * 改成进程内 + 短时间窗后：误触两次仍被吃掉，真实分批买入能正常入账。
     */
    private val recentTransactionKeys = Collections.synchronizedMap(mutableMapOf<String, Long>())

    /**
     * 登记一条交易指纹。[key] 在 [TRANSACTION_DEDUP_WINDOW_MS] 内重复出现即判为重复。
     * @return true 表示这条不是重复（已登记，可以落库）
     */
    private fun markTransactionRecent(key: String, now: Long): Boolean {
        synchronized(recentTransactionKeys) {
            val last = recentTransactionKeys[key]
            if (last != null && now - last < TRANSACTION_DEDUP_WINDOW_MS) return false
            recentTransactionKeys[key] = now
            // 顺手清掉过期项，避免长期驻留的进程把这张表撑大
            if (recentTransactionKeys.size > 200) {
                recentTransactionKeys.entries.removeIf { now - it.value > TRANSACTION_DEDUP_WINDOW_MS }
            }
            return true
        }
    }

    private suspend fun recordTransactionInternal(
        symbol: String,
        name: String,
        type: String,
        quantity: Double,
        price: Double,
        fee: Double = 0.0
    ) {
        val db = StockDatabase.getInstance(context)
        // 交易日期是写入型日期：按北京时间归属，不跟随设备时区
        val date = MarketClock.todayKey()
        // 只在极短时间窗内去重（详见 [markTransactionRecent] 的说明）
        val now = System.currentTimeMillis()
        val key = "$symbol|$type|$quantity|$price|$date|$fee"
        if (!markTransactionRecent(key, now)) {
            AppLogger.d("跳过重复交易记录: $symbol $type $quantity@$price $date", "AssetRepository")
            return
        }
        val transaction = Transaction(
            symbol = symbol,
            name = name,
            type = type,
            quantity = quantity,
            price = price,
            date = date,
            fee = fee
        )
        db.transactionDao().insertAll(listOf(transaction))
    }
    
    companion object {
        /** 交易去重的短时间窗（毫秒）：窗口内完全相同的交易才判为误触重复 */
        private const val TRANSACTION_DEDUP_WINDOW_MS = 5_000L

        /**
         * 参考单价的上界。取 1e12：比特币量级的价格也只有 1e5，任何真实标的都远低于此。
         * 超过它的一律视为脏输入（含 `1e308` 这类手滑），避免 `balance × price` 溢出成 Infinity。
         */
        private const val MAX_SANE_PRICE = 1e12

        /**
         * 持仓数量的上界。取 1e18：meme 币的天量持仓也在 1e15 量级；
         * 1e18 × 1e12 = 1e30，离 Double 上界（1.8e308）还有 278 个数量级，
         * 足以保证 totalValue 不会因为「两个合法上限值相乘」而溢出。
         */
        private const val MAX_SANE_BALANCE = 1e18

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
        val editor = context.getSharedPreferences(RepairGuardKeys.PREFS, Context.MODE_PRIVATE).edit()
        RepairGuardKeys.all.forEach { editor.remove(it) }
        // 尝试计数也必须一起清：否则恢复备份后只剩最后一次机会，
        // 3 次语义会变成「累计历史启动次数」，与重置的意图相悖。
        clearRepairAttemptKeys(editor)
        editor.apply()
    }

    /** 给七个一次性修复的守卫键统一清掉尝试计数，语义见 RepairGuardKeys.attemptsKey。 */
    private fun clearRepairAttemptKeys(editor: SharedPreferences.Editor) {
        RepairGuardKeys.all.forEach { editor.remove(RepairGuardKeys.attemptsKey(it)) }
    }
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
