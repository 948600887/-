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
     * 一次性修复「未收敛」的统一记账。
     *
     * 两种未收敛：`plan.updates` 为空（可能真的没脏数据，也可能有 skipped），或确实
     * 修了一部分但仍有 skipped。两种情况都**不能立刻置完成守卫**——否则下一轮启动
     * 永远不会再检查，「恢复备份后仍有脏数据」就彻底卡死。这里累计尝试次数，
     * 达到 [REPAIR_MAX_ATTEMPTS] 才置守卫并打 WARN，兼顾「不漏修」与「不每次冷启动
     * 都全表扫描」。
     *
     * @return true 表示本次已达到上限并置了守卫，调用方无需再处理
     */
    private fun recordRepairAttempt(
        prefs: SharedPreferences,
        doneKey: String,
        label: String,
        skipped: List<Long>
    ): Boolean {
        val attemptKey = repairAttemptKey(doneKey)
        val attempts = prefs.getInt(attemptKey, 0) + 1
        if (attempts >= REPAIR_MAX_ATTEMPTS) {
            prefs.edit()
                .putInt(attemptKey, attempts)
                .putBoolean(doneKey, true)
                .apply()
            val detail = if (skipped.isEmpty()) "" else "；未修复资产 id=$skipped，请到编辑页确认"
            AppLogger.w(
                "$label：连续 $attempts 次未收敛，不再自动重试$detail",
                "AssetRepository"
            )
            return true
        }
        prefs.edit().putInt(attemptKey, attempts).apply()
        val detail = if (skipped.isEmpty()) "无需修复" else "仍有 ${skipped.size} 条需人工确认，资产 id=$skipped"
        AppLogger.i(
            "$label：第 $attempts/$REPAIR_MAX_ATTEMPTS 次检查未收敛（$detail），下轮启动继续",
            "AssetRepository"
        )
        return false
    }

    /** 修复彻底完成：置守卫并清掉尝试计数，避免下次误判为「之前失败过」 */
    private fun markRepairDone(prefs: SharedPreferences, doneKey: String) {
        prefs.edit()
            .putBoolean(doneKey, true)
            .remove(repairAttemptKey(doneKey))
            .apply()
    }

    /**
     * 一次性修复已存的 LD 锁仓脏符号（见 [computeLdRepairs]）。
     *
     * ## 为什么需要它
     *
     * 旧版币安导入把 `LDBCH` 落库成 `LDBCHUSDT`（盲加 USDT），币安无此交易对，
     * 导致之后每次行情同步都 400。导入路径已修（BinanceImportService），但库里
     * **已经**按错符号落库的资产仍会继续 400，必须一次性把它们的 symbol 改成底层
     * 交易对（如 `LDBCHUSDT` → `BCHUSDT`）。
     *
     * ## 幂等 & 零数据丢失
     *
     * - 用 SharedPreferences 守卫，保证每个安装只跑一次；即使守卫失效重复调用，
     *   [computeLdRepairs] 本身是幂等纯函数，已修过的库 updates 为空，不会重复改动。
     * - 只改 symbol 字段；碰撞的条目整体跳过（记 AppLogger.w），绝不覆盖、不丢数据。
     *
     * @return [LdRepairSummary]：实际改了几条、跳了几条、是否因守卫而跳过
     */
    suspend fun repairLdDirtySymbols(): LdRepairSummary {
        val prefs = context.getSharedPreferences(REPAIR_PREFS, Context.MODE_PRIVATE)
        if (prefs.getBoolean(KEY_LD_REPAIR_DONE, false)) {
            AppLogger.d("LD 脏符号修复已执行过，跳过", "AssetRepository")
            return LdRepairSummary(updated = 0, skipped = 0, alreadyDone = true)
        }

        // 只检查加密货币资产：LD 脏符号只可能出现在加密持仓里
        val cryptoAssets = assetDao.getAssetsByTypes(listOf(AssetType.CRYPTO))
        val plan = computeLdRepairs(cryptoAssets)

        if (plan.updates.isEmpty()) {
            val skippedLog = repairSkippedLogMessage("LD 脏符号修复", plan.skipped)
            if (skippedLog != null) AppLogger.w(skippedLog, "AssetRepository")
            else AppLogger.i("LD 脏符号修复：无需修复（库中无 LD 脏符号）", "AssetRepository")
            // 空 plan 不再立刻置守卫：还有可能下一轮出现新导入的脏数据；
            // 累计 3 次仍干净才停止扫描。
            recordRepairAttempt(prefs, KEY_LD_REPAIR_DONE, "LD 脏符号修复", plan.skipped)
            return LdRepairSummary(updated = 0, skipped = plan.skipped.size, alreadyDone = false)
        }

        val byId = cryptoAssets.associateBy { it.id }
        try {
            StockDatabase.getInstance(context).withTransaction {
                for ((id, newSymbol) in plan.updates) {
                    val asset = byId[id] ?: continue
                    assetDao.updateAsset(asset.copy(symbol = newSymbol))
                }
            }
            // 碰撞跳过的条目记警告：不覆盖、不丢数据，留给用户手工处理
            plan.skipped.forEach { id ->
                val sym = byId[id]?.symbol
                AppLogger.w("LD 脏符号修复跳过（目标底层交易对已存在，不覆盖）：$id $sym", "AssetRepository")
            }
            AppLogger.i(
                "LD 脏符号修复完成：改 ${plan.updates.size} 条，跳过 ${plan.skipped.size} 条",
                "AssetRepository"
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.e("LD 脏符号修复失败: ${e.message}", e, "AssetRepository")
            // 失败也要标记已尝试？不标：下次启动可重试，避免脏数据永久卡在守卫外
            return LdRepairSummary(updated = 0, skipped = plan.skipped.size, alreadyDone = false)
        }

        if (plan.skipped.isEmpty()) {
            markRepairDone(prefs, KEY_LD_REPAIR_DONE)
        } else {
            // 有一部分确实修不了（碰撞）：保留重试，达到上限才放弃并 WARN
            recordRepairAttempt(prefs, KEY_LD_REPAIR_DONE, "LD 脏符号修复", plan.skipped)
        }
        return LdRepairSummary(updated = plan.updates.size, skipped = plan.skipped.size, alreadyDone = false)
    }

    /**
     * 一次性修复「同一只场外基金在库里两种形态」的历史数据：
     * 把纯数字形态（`004502`）统一成 `fund_` 形态（`fund_004502`）。
     *
     * ## 背景
     *
     * [StockCodeManager.normalizeSymbol] 从前对场外号段的纯数字代码**原样返回**，
     * 而基金E账户导入与基金持仓截图一律拼 `fund_` 前缀。两种形态
     * [StockCodeManager.isOTCFund] 都认，但字符串不相等 —— 快照对齐按 symbol 精确
     * 分组，于是同一只基金被判成两只：落两条资产、持仓翻倍，还分别显示在「场内/
     * 场外」两个分组里。normalizeSymbol 现在统一输出 `fund_` 形态（新数据不再分裂），
     * 这里修的是已经按纯数字落库的历史数据。
     *
     * ## 幂等 & 零数据丢失
     *
     * - SharedPreferences 守卫保证每个安装只跑一次；即使守卫失效重复调用，
     *   [computeOtcSymbolRepairs] 本身是幂等纯函数，已修过的库 updates 为空。
     * - 只改 symbol 字段；改的同时把 dividend / transactions 里的同名记录一起改过去，
     *   否则分红与交易流水会因为 symbol 对不上而整段失联。
     * - 碰撞的条目整体跳过（记 AppLogger.w），绝不覆盖、不丢数据。
     *
     * @return [OtcRepairSummary]：实际改了几条、跳了几条、是否因守卫而跳过
     */
    suspend fun repairOtcSymbolForms(): OtcRepairSummary {
        val prefs = context.getSharedPreferences(REPAIR_PREFS, Context.MODE_PRIVATE)
        if (prefs.getBoolean(KEY_OTC_SYMBOL_REPAIR_DONE, false)) {
            AppLogger.d("场外基金 symbol 形态修复已执行过，跳过", "AssetRepository")
            return OtcRepairSummary(updated = 0, skipped = 0, alreadyDone = true)
        }

        // 只查基金与股票：场外基金只可能落在这两类里（加密/存款的 symbol 不会命中场外号段）
        val assets = assetDao.getAssetsByTypes(listOf(AssetType.FUND, AssetType.STOCK))
        val plan = computeOtcSymbolRepairs(assets)

        if (plan.updates.isEmpty()) {
            val skippedLog = repairSkippedLogMessage("场外基金 symbol 形态修复", plan.skipped)
            if (skippedLog != null) AppLogger.w(skippedLog, "AssetRepository")
            else AppLogger.i("场外基金 symbol 形态修复：无需修复（库中无纯数字场外 symbol）", "AssetRepository")
            recordRepairAttempt(prefs, KEY_OTC_SYMBOL_REPAIR_DONE, "场外基金 symbol 形态修复", plan.skipped)
            return OtcRepairSummary(updated = 0, skipped = plan.skipped.size, alreadyDone = false)
        }

        val byId = assets.associateBy { it.id }
        val db = StockDatabase.getInstance(context)
        try {
            db.withTransaction {
                for ((id, fix) in plan.updates) {
                    val asset = byId[id] ?: continue
                    val oldSymbol = asset.symbol ?: continue
                    // 只改 symbol 不改 type 会拿 fund_ 代码去问股票源，取价永久失败
                    assetDao.updateAsset(asset.copy(symbol = fix.symbol, type = fix.type))
                    // 分红与交易流水按 symbol 关联，必须跟着改名，否则整段失联
                    db.dividendDao().renameSymbolMerging(oldSymbol, fix.symbol)
                    db.transactionDao().renameSymbol(oldSymbol, fix.symbol)
                }
            }
            // 碰撞跳过的记警告：不覆盖、不丢数据，留给用户手工处理
            plan.skipped.forEach { id ->
                AppLogger.w(
                    "场外基金 symbol 形态修复跳过（规范形态已存在，不覆盖）：${byId[id]?.symbol}",
                    "AssetRepository"
                )
            }
            AppLogger.i(
                "场外基金 symbol 形态修复完成：改 ${plan.updates.size} 条，跳过 ${plan.skipped.size} 条",
                "AssetRepository"
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.e("场外基金 symbol 形态修复失败: ${e.message}", e, "AssetRepository")
            // 失败不标记已完成：下次启动可重试，避免脏数据永久卡在守卫外
            return OtcRepairSummary(updated = 0, skipped = plan.skipped.size, alreadyDone = false)
        }

        if (plan.skipped.isEmpty()) {
            markRepairDone(prefs, KEY_OTC_SYMBOL_REPAIR_DONE)
        } else {
            recordRepairAttempt(prefs, KEY_OTC_SYMBOL_REPAIR_DONE, "场外基金 symbol 形态修复", plan.skipped)
        }
        return OtcRepairSummary(updated = plan.updates.size, skipped = plan.skipped.size, alreadyDone = false)
    }

    /**
     * 找出「被旧版写成 `fund_` 形态的可转债」候选，并在启动时提醒用户手工确认。
     *
     * 两类猜测（名称含「转债」、123/127/128 无真基金）已删除，本修复**不再自动改
     * 任何类型**：`computeConvertibleBondSymbolRepairs` 的 updates 恒为空，只有
     * skipped 清单。这里沿用统一的重试记账：连续 3 次仍未清空后置守卫并 WARN 列出
     * 资产 id，避免每次冷启动都扫全表，也不让脏数据被静默吞掉。
     *
     * @return 改了 0 条、跳过几条、是否因守卫而跳过
     */
    suspend fun repairConvertibleBondSymbolForms(): OtcRepairSummary {
        val prefs = context.getSharedPreferences(REPAIR_PREFS, Context.MODE_PRIVATE)
        if (prefs.getBoolean(KEY_CB_SYMBOL_REPAIR_DONE, false)) {
            AppLogger.d("可转债 symbol 形态修复已执行过，跳过", "AssetRepository")
            return OtcRepairSummary(updated = 0, skipped = 0, alreadyDone = true)
        }

        val assets = assetDao.getAssetsByTypes(listOf(AssetType.FUND, AssetType.STOCK))
        val plan = computeConvertibleBondSymbolRepairs(assets)

        val skippedLog = repairSkippedLogMessage("可转债 symbol 形态修复", plan.skipped)
        if (skippedLog != null) AppLogger.w(skippedLog, "AssetRepository")
        else AppLogger.i("可转债 symbol 形态修复：无需修复", "AssetRepository")
        recordRepairAttempt(
            prefs,
            KEY_CB_SYMBOL_REPAIR_DONE,
            "可转债 symbol 形态修复",
            plan.skipped
        )
        return OtcRepairSummary(updated = 0, skipped = plan.skipped.size, alreadyDone = false)
    }

    /**
     * 修复「symbol 已是 `sz/sh` 可转债、type 却还是 FUND」的存量资产。
     *
     * 上一轮转债修复只认 `fund_` 形态，这批资产没被覆盖；编辑页又禁止保存
     * FUND + 转债代码，用户连份额都改不了。用独立守卫键（KEY_CB_TYPE_REPAIR_DONE），
     * 老用户已经跑过 symbol 修复也能执行这一次。只改 type，不碰 symbol，
     * 因此分红/交易流水不需要改名，也不存在碰撞覆盖问题。
     */
    suspend fun repairConvertibleBondTypeForms(): OtcRepairSummary {
        val prefs = context.getSharedPreferences(REPAIR_PREFS, Context.MODE_PRIVATE)
        if (prefs.getBoolean(KEY_CB_TYPE_REPAIR_DONE, false)) {
            AppLogger.d("可转债类型错配修复已执行过，跳过", "AssetRepository")
            return OtcRepairSummary(updated = 0, skipped = 0, alreadyDone = true)
        }

        val assets = assetDao.getAssetsByTypes(listOf(AssetType.FUND, AssetType.STOCK))
        val plan = computeConvertibleBondTypeRepairs(assets)
        if (plan.updates.isEmpty()) {
            AppLogger.i("可转债类型错配修复：无需修复", "AssetRepository")
            recordRepairAttempt(prefs, KEY_CB_TYPE_REPAIR_DONE, "可转债类型错配修复", emptyList())
            return OtcRepairSummary(updated = 0, skipped = 0, alreadyDone = false)
        }

        val byId = assets.associateBy { it.id }
        val db = StockDatabase.getInstance(context)
        try {
            db.withTransaction {
                for ((id, newType) in plan.updates) {
                    val asset = byId[id] ?: continue
                    assetDao.updateAsset(asset.copy(type = newType))
                }
            }
            AppLogger.i("可转债类型错配修复完成：改 ${plan.updates.size} 条", "AssetRepository")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.e("可转债类型错配修复失败: ${e.message}", e, "AssetRepository")
            // 失败不标记已完成：下次启动可重试
            return OtcRepairSummary(updated = 0, skipped = 0, alreadyDone = false)
        }

        markRepairDone(prefs, KEY_CB_TYPE_REPAIR_DONE)
        return OtcRepairSummary(updated = plan.updates.size, skipped = 0, alreadyDone = false)
    }

    /**
     * 修复「symbol 已是 `fund_` 前缀、type 却不是 FUND」的存量资产。
     *
     * 旧版场外归一（[repairOtcSymbolForms] 的前身）只改 symbol、不改 type，留下
     * `fund_004502 + STOCK` —— 同步按 type 分派到股票源，`fund_004502` 既非纯数字也无
     * sh/sz 前缀，行情接口查无此码，价格永久为 0。现有 [repairOtcSymbolForms] 虽会纠 type，
     * 但被旧守卫键挡住、且纯函数对已带前缀的行直接跳过，这批数据永远修不到。
     *
     * 用独立守卫键，只改 type、不碰 symbol，因此没有碰撞覆盖问题，分红/交易流水
     * 也无需改名。可转债权段与真基金号段重叠（`fund_110022` vs `fund_110059`），
     * 纯函数不再猜，统一放进 skipped 交给用户确认；其余非撞码形态仍纠成 FUND。
     */
    suspend fun repairFundPrefixTypeForms(): OtcRepairSummary {
        val prefs = context.getSharedPreferences(REPAIR_PREFS, Context.MODE_PRIVATE)
        if (prefs.getBoolean(KEY_FUND_PREFIX_TYPE_REPAIR_DONE, false)) {
            AppLogger.d("fund_ 前缀类型错配修复已执行过，跳过", "AssetRepository")
            return OtcRepairSummary(updated = 0, skipped = 0, alreadyDone = true)
        }

        val assets = assetDao.getAssetsByTypes(listOf(AssetType.FUND, AssetType.STOCK))
        val plan = computeFundPrefixTypeRepairs(assets)
        if (plan.updates.isEmpty()) {
            val skippedLog = repairSkippedLogMessage("fund_ 前缀类型错配修复", plan.skipped)
            if (skippedLog != null) AppLogger.w(skippedLog, "AssetRepository")
            else AppLogger.i("fund_ 前缀类型错配修复：无需修复", "AssetRepository")
            recordRepairAttempt(
                prefs,
                KEY_FUND_PREFIX_TYPE_REPAIR_DONE,
                "fund_ 前缀类型错配修复",
                plan.skipped
            )
            return OtcRepairSummary(updated = 0, skipped = plan.skipped.size, alreadyDone = false)
        }

        val byId = assets.associateBy { it.id }
        val db = StockDatabase.getInstance(context)
        try {
            db.withTransaction {
                for ((id, newType) in plan.updates) {
                    val asset = byId[id] ?: continue
                    assetDao.updateAsset(asset.copy(type = newType))
                }
            }
            AppLogger.i("fund_ 前缀类型错配修复完成：改 ${plan.updates.size} 条", "AssetRepository")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.e("fund_ 前缀类型错配修复失败: ${e.message}", e, "AssetRepository")
            // 失败不标记已完成：下次启动可重试
            return OtcRepairSummary(updated = 0, skipped = 0, alreadyDone = false)
        }

        if (plan.skipped.isEmpty()) {
            markRepairDone(prefs, KEY_FUND_PREFIX_TYPE_REPAIR_DONE)
        } else {
            recordRepairAttempt(
                prefs,
                KEY_FUND_PREFIX_TYPE_REPAIR_DONE,
                "fund_ 前缀类型错配修复",
                plan.skipped
            )
        }
        return OtcRepairSummary(updated = plan.updates.size, skipped = plan.skipped.size, alreadyDone = false)
    }

    /**
     * 一次性修复「历史库里形态不规范的老三板（退市股）symbol」：
     * 把 `sh400030` / 裸 `400030` 统一归一成 `bj400xxx`。
     *
     * ## 背景
     *
     * 老三板代码段 400xxx / 420xxx 在同步链路被 [com.example.stockdiary.utils.StockCodeManager.isDelistedForSync]
     * 主动跳过（有意设计），但历史数据里可能存在形态不规范的退市 symbol（带 `sh` 前缀、
     * 或裸纯数字）。这些形态 `isDelistedForSync` 能正确识别并跳过，同步不会炸；但 symbol
     * 形态不统一会造成快照对齐把同一只判成两只、持仓页市场分组错乱、分红/交易流水按
     * symbol 关联对不上等隐患。这里把它们归一成 `bj400xxx`，与 [repairOtcSymbolForms]
     * 同源不同标的（标的是老三板退市股而非场外基金）。
     *
     * ## 幂等 & 零数据丢失
     *
     * - SharedPreferences 守卫保证每个安装只跑一次；即使守卫失效重复调用，
     *   [computeDelistedSymbolRepairs] 本身是幂等纯函数，已修过的库 updates 为空。
     * - 只改 symbol 字段；改的同时把 dividend / transactions 里的同名记录一起改过去，
     *   否则分红与交易流水会因为 symbol 对不上而整段失联。
     * - 碰撞的条目整体跳过（记 AppLogger.w），绝不覆盖、不丢数据。
     *
     * @return [DelistedRepairSummary]：实际改了几条、跳了几条、是否因守卫而跳过
     */
    suspend fun repairDelistedSymbolForms(): DelistedRepairSummary {
        val prefs = context.getSharedPreferences(REPAIR_PREFS, Context.MODE_PRIVATE)
        if (prefs.getBoolean(KEY_DELISTED_SYMBOL_REPAIR_DONE, false)) {
            AppLogger.d("老三板 symbol 形态修复已执行过，跳过", "AssetRepository")
            return DelistedRepairSummary(updated = 0, skipped = 0, alreadyDone = true)
        }

        // 只查股票与基金：老三板是 STOCK；FUND 也查以防类型错配
        val assets = assetDao.getAssetsByTypes(listOf(AssetType.STOCK, AssetType.FUND))
        val plan = computeDelistedSymbolRepairs(assets)

        if (plan.updates.isEmpty()) {
            val skippedLog = repairSkippedLogMessage("老三板 symbol 形态修复", plan.skipped)
            if (skippedLog != null) AppLogger.w(skippedLog, "AssetRepository")
            else AppLogger.i("老三板 symbol 形态修复：无需修复（库中无形态不规范的老三板 symbol）", "AssetRepository")
            recordRepairAttempt(prefs, KEY_DELISTED_SYMBOL_REPAIR_DONE, "老三板 symbol 形态修复", plan.skipped)
            return DelistedRepairSummary(updated = 0, skipped = plan.skipped.size, alreadyDone = false)
        }

        val byId = assets.associateBy { it.id }
        val db = StockDatabase.getInstance(context)
        try {
            db.withTransaction {
                for ((id, newSymbol) in plan.updates) {
                    val asset = byId[id] ?: continue
                    val oldSymbol = asset.symbol ?: continue
                    assetDao.updateAsset(asset.copy(symbol = newSymbol))
                    // 分红与交易流水按 symbol 关联，必须跟着改名，否则整段失联
                    db.dividendDao().renameSymbolMerging(oldSymbol, newSymbol)
                    db.transactionDao().renameSymbol(oldSymbol, newSymbol)
                }
            }
            // 碰撞跳过的记警告：不覆盖、不丢数据，留给用户手工处理
            plan.skipped.forEach { id ->
                AppLogger.w(
                    "老三板 symbol 形态修复跳过（规范形态已存在，不覆盖）：${byId[id]?.symbol}",
                    "AssetRepository"
                )
            }
            AppLogger.i(
                "老三板 symbol 形态修复完成：改 ${plan.updates.size} 条，跳过 ${plan.skipped.size} 条",
                "AssetRepository"
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.e("老三板 symbol 形态修复失败: ${e.message}", e, "AssetRepository")
            // 失败不标记已完成：下次启动可重试，避免脏数据永久卡在守卫外
            return DelistedRepairSummary(updated = 0, skipped = plan.skipped.size, alreadyDone = false)
        }

        if (plan.skipped.isEmpty()) {
            markRepairDone(prefs, KEY_DELISTED_SYMBOL_REPAIR_DONE)
        } else {
            recordRepairAttempt(prefs, KEY_DELISTED_SYMBOL_REPAIR_DONE, "老三板 symbol 形态修复", plan.skipped)
        }
        return DelistedRepairSummary(updated = plan.updates.size, skipped = plan.skipped.size, alreadyDone = false)
    }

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
     * 存量行在这里清掉。
     *
     * SharedPreferences 守卫保证每个安装只跑一次；失败不标记已完成，下次启动重试
     * （与 repairDelistedSymbolForms 同模式，绝不因修复失败拖垮启动）。
     *
     * @return 删掉的行数；无需修复或已修复过返回 0
     */
    suspend fun repairDuplicateSnapshots(): Int {
        val prefs = context.getSharedPreferences(REPAIR_PREFS, Context.MODE_PRIVATE)
        if (prefs.getBoolean(KEY_DUP_SNAPSHOT_REPAIR_DONE, false)) return 0
        return try {
            val all = snapshotDao.getAllSnapshotsSync()
            val duplicateIds = planSnapshotDedup(all)
            if (duplicateIds.isEmpty()) {
                recordRepairAttempt(prefs, KEY_DUP_SNAPSHOT_REPAIR_DONE, "快照同日多行去重", emptyList())
                return 0
            }
            val byId = all.associateBy { it.id }
            var deleted = 0
            StockDatabase.getInstance(context).withTransaction {
                duplicateIds.forEach { id ->
                    byId[id]?.let {
                        snapshotDao.deleteSnapshot(it)
                        deleted++
                    }
                }
            }
            AppLogger.i(
                "快照同日多行去重完成：删除 $deleted 行，涉及 ${duplicateIds.size} 个日期",
                "AssetRepository"
            )
            markRepairDone(prefs, KEY_DUP_SNAPSHOT_REPAIR_DONE)
            deleted
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.e("快照同日多行去重失败: ${e.message}", e, "AssetRepository")
            0
        }
    }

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

        /**
         * 一次性修复守卫：空库/干净库也先跑，但**最多 3 次**冷启动后置位。
         *
         * 早前为了「恢复含脏数据的旧备份后修复被跳过」让空库不置位，代价是每次冷启动
         * 都做 5 次资产全表 + 1 次快照全表查询（A4 已回退成无条件置位）。现在的折中：
         * 空 plan / 仍有 skipped 时累计尝试次数，达到 [REPAIR_MAX_ATTEMPTS] 才停止扫描；
         * 只修了一部分且无 skipped 时立即完成。恢复备份仍由 [resetRepairGuards] 清守卫。
         */
        private const val REPAIR_PREFS = "stock_diary_repair"

        /** 一次性修复在「未收敛」状态下允许的冷启动重试次数 */
        private const val REPAIR_MAX_ATTEMPTS = 3

        /** 每个修复守卫的尝试计数键，避免用布尔值一刀切 */
        private fun repairAttemptKey(doneKey: String): String = "${doneKey}_attempts"

        /** 标记「LD 脏符号修复」已执行过的 key，保证每个安装只跑一次 */
        private const val KEY_LD_REPAIR_DONE = "ld_dirty_symbol_repair_done"

        /** 标记「场外基金 symbol 形态归一」已执行过的 key，保证每个安装只跑一次 */
        private const val KEY_OTC_SYMBOL_REPAIR_DONE = "otc_symbol_form_repair_done"

        /**
         * 标记「被误写成场外形态的可转债修复」已执行过的 key。
         * 与旧 key 分开：老用户早已跑过场外修复，复用旧键会永远跳过这次修复。
         * v2 的原因：旧版启动顺序是 CB→CB→OTC，老库纯数字 127110 被 CB 两道守卫
         * 跳过并置位，随后 OTC 归一才写成 fund_127110 —— 守卫虽已置位，那条资产
         * 实际没修到。换键让老用户在顺序修正后再跑一次（修复本身幂等且带证据守卫）。
         */
        private const val KEY_CB_SYMBOL_REPAIR_DONE = "convertible_bond_symbol_repair_v2_done"

        /**
         * 标记「可转债类型错配修复」已执行过的 key。
         * 与 symbol 修复的守卫分开；v2 原因同上，顺序颠倒时这批资产同样被误置位。
         */
        private const val KEY_CB_TYPE_REPAIR_DONE = "convertible_bond_type_repair_v2_done"

        /**
         * 标记「`fund_` 前缀但 type 不是 FUND」修复已执行过的 key。
         *
         * 必须与 [KEY_OTC_SYMBOL_REPAIR_DONE] 分开：老用户的场外归一守卫早已置位，
         * 复用旧键会让这批「只改了 symbol、没改 type」的存量行永远修不到。
         */
        private const val KEY_FUND_PREFIX_TYPE_REPAIR_DONE = "fund_prefix_type_repair_done"

        /** 标记「老三板 symbol 形态归一」已执行过的 key，保证每个安装只跑一次 */
        private const val KEY_DELISTED_SYMBOL_REPAIR_DONE = "delisted_symbol_repair_done"

        /** 标记「快照同日多行去重」已执行过的 key，保证每个安装只跑一次 */
        private const val KEY_DUP_SNAPSHOT_REPAIR_DONE = "dup_snapshot_repair_done"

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
        val editor = context.getSharedPreferences(REPAIR_PREFS, Context.MODE_PRIVATE).edit()
            .remove(KEY_LD_REPAIR_DONE)
            .remove(KEY_OTC_SYMBOL_REPAIR_DONE)
            .remove(KEY_CB_SYMBOL_REPAIR_DONE)
            .remove(KEY_CB_TYPE_REPAIR_DONE)
            .remove(KEY_FUND_PREFIX_TYPE_REPAIR_DONE)
            .remove(KEY_DELISTED_SYMBOL_REPAIR_DONE)
            .remove(KEY_DUP_SNAPSHOT_REPAIR_DONE)
        // 尝试计数也必须一起清：否则恢复备份后只剩最后一次机会，
        // 3 次语义会变成「累计历史启动次数」，与重置的意图相悖。
        clearRepairAttemptKeys(editor)
        editor.apply()
    }

    /** 给七个一次性修复的守卫键统一清掉尝试计数，语义见 [repairAttemptKey]。 */
    private fun clearRepairAttemptKeys(editor: SharedPreferences.Editor) {
        listOf(
            KEY_LD_REPAIR_DONE,
            KEY_OTC_SYMBOL_REPAIR_DONE,
            KEY_CB_SYMBOL_REPAIR_DONE,
            KEY_CB_TYPE_REPAIR_DONE,
            KEY_FUND_PREFIX_TYPE_REPAIR_DONE,
            KEY_DELISTED_SYMBOL_REPAIR_DONE,
            KEY_DUP_SNAPSHOT_REPAIR_DONE
        ).forEach { editor.remove(repairAttemptKey(it)) }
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
