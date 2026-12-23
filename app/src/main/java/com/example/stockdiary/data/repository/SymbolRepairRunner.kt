package com.example.stockdiary.data.repository

import android.content.Context
import android.content.SharedPreferences
import androidx.room.withTransaction
import com.example.stockdiary.data.contract.planSnapshotDedup
import com.example.stockdiary.database.Asset
import com.example.stockdiary.database.AssetDao
import com.example.stockdiary.database.AssetType
import com.example.stockdiary.database.SnapshotDao
import com.example.stockdiary.database.StockDatabase
import com.example.stockdiary.utils.AppLogger
import kotlinx.coroutines.CancellationException

/**
 * 七个启动一次性修复的统一结果。
 *
 * 从前的 `LdRepairSummary` / `OtcRepairSummary` / `DelistedRepairSummary` 字段完全一样，
 * 只是名字不同；调用方（Application / 设置页）也只看 updated / skipped / alreadyDone。
 * 统一成一个类型，类型别名保留旧名字避免调用点大改。
 */
data class RepairSummary(
    val updated: Int = 0,
    val skipped: Int = 0,
    val alreadyDone: Boolean = false
)

typealias LdRepairSummary = RepairSummary
typealias OtcRepairSummary = RepairSummary
typealias DelistedRepairSummary = RepairSummary

/** 一次性修复守卫的 SharedPreferences 键。集中一处，恢复备份时不会漏清。 */
internal object RepairGuardKeys {
    const val PREFS = "stock_diary_repair"

    const val LD = "ld_dirty_symbol_repair_done"
    const val OTC_SYMBOL = "otc_symbol_form_repair_done"
    const val CB_SYMBOL = "convertible_bond_symbol_repair_v2_done"
    const val CB_TYPE = "convertible_bond_type_repair_v2_done"
    const val FUND_PREFIX_TYPE = "fund_prefix_type_repair_done"
    const val SZ_PREFIX_FUND = "sz_prefix_fund_repair_done"
    const val DELISTED_SYMBOL = "delisted_symbol_repair_done"
    const val DUP_SNAPSHOT = "dup_snapshot_repair_done"

    /**
     * 撞键放弃的独立守卫键后缀。
     *
     * 为什么不直接置 `doneKey`：`doneKey` 表示「已修好」，撞键放弃是另一种结论
     * （数据保持原样、需要用户确认）。分开存，诊断时才能区分两者；语义与歧义符号
     * 探测的 `decided:collision` 一致 —— 持久冲突不再每轮启动重试打 WARN。
     * 两个键都放进 [all]，恢复备份时一起清掉，与既有守卫口径不分裂。
     */
    const val COLLISION_SUFFIX = "_collision_abandoned"

    fun collisionKey(doneKey: String): String = doneKey + COLLISION_SUFFIX

    val all: List<String> = listOf(
        LD, OTC_SYMBOL, CB_SYMBOL, CB_TYPE, FUND_PREFIX_TYPE,
        SZ_PREFIX_FUND, DELISTED_SYMBOL, DUP_SNAPSHOT,
        collisionKey(OTC_SYMBOL), collisionKey(SZ_PREFIX_FUND), collisionKey(DELISTED_SYMBOL)
    )

    /** 每个守卫的尝试计数键，避免用布尔值一刀切。 */
    fun attemptsKey(doneKey: String): String = "${doneKey}_attempts"
}

/** 纯函数的产出：id → 修正值；skipped 为无法自动处理、需用户确认的 id。 */
internal data class RepairPlan<T>(
    val updates: Map<Long, T> = emptyMap(),
    val skipped: List<Long> = emptyList()
)

/**
 * 一次资产类修复的描述：守卫键、日志名、查询类型、纯函数计划、事务内应用。
 *
 * [apply] 与 [rename] 二选一：前者是老口径（自己写库 + 自己级联），后者是新口径
 * （[checkSymbolRename] 判定 + [SymbolRenamePort] 三表一致改写 + 撞键放弃）。只改 3 个
 * 会改 symbol 的启动修复走 [rename]，其余修复不动，避免把只纠 type 的路径也拖进来。
 *
 * [apply] 返回**实际改动的行数**：条件 UPDATE 命中 0 行（资产已被并发改过）时不能算
 * `applied`，否则会误导日志并可能提前置「已修好」守卫，把仍处于错误形态的资产永久跳过。
 */
internal class AssetRepairSpec<T>(
    val doneKey: String,
    val label: String,
    val emptyMessage: String,
    val types: List<AssetType>,
    val plan: (List<Asset>) -> RepairPlan<T>,
    val apply: (suspend (db: StockDatabase, asset: Asset, fix: T) -> Int)? = null,
    val rename: (suspend (env: RenameRepairEnv, asset: Asset, fix: T) -> StartupRenameOutcome)? = null
) {
    init {
        require((apply == null) != (rename == null)) { "apply 与 rename 必须且只能给一个" }
    }
}

/**
 * 启动一次性修复的执行器。
 *
 * 七个修复原先在 [AssetRepository] 里各写一遍同样的脚手架：
 * 读守卫 → 查表 → 跑纯函数 → 空分支记 WARN/INFO + 累计尝试 → 事务内逐条应用
 * → skipped 警告 → 成功日志 → 置守卫或累计尝试。任何一处漏了某步（尤其是空分支忘了
 * 累计尝试、或失败后误置守卫），那个修复就永远修不到。
 *
 * 现在脚手架只在这里有一份；每个修复只提供「查哪些类型 + 纯函数 + 事务里怎么改」。
 * 执行顺序仍由 [com.example.stockdiary.StockDiaryApplication] 的调用顺序决定，
 * `StartupRepairOrderTest` 继续钉死「OTC → CB symbol → CB type → fund_ 前缀」。
 */
internal class SymbolRepairRunner(
    private val context: Context,
    private val assetDao: AssetDao,
    private val snapshotDao: SnapshotDao,
    /** 测试注入假 DB；生产照旧走单例。 */
    private val dbProvider: () -> StockDatabase = { StockDatabase.getInstance(context) },
    /**
     * 测试注入直通事务执行器；生产用 Room 真事务。
     *
     * 注意新口径的 [RoomSymbolRenamePort] 在这里传的是**直通**执行器：3 个启动修复
     * 本来就在这个事务里（不是本轮要改的点），再开一层嵌套事务没有收益。
     */
    private val inTransaction: suspend (suspend () -> Unit) -> Unit = { block ->
        dbProvider().withTransaction { block() }
    }
) {
    private val prefs: SharedPreferences
        get() = context.getSharedPreferences(RepairGuardKeys.PREFS, Context.MODE_PRIVATE)

    private val db: StockDatabase
        get() = dbProvider()

    suspend fun <T> runAssetRepair(spec: AssetRepairSpec<T>): RepairSummary {
        // 撞键放弃与「已修好」一样是结论：下次启动不再重试打 WARN
        if (prefs.getBoolean(spec.doneKey, false) ||
            prefs.getString(RepairGuardKeys.collisionKey(spec.doneKey), null) != null
        ) {
            AppLogger.d("${spec.label}：已执行过或已判定撞键放弃，跳过", TAG)
            return RepairSummary(alreadyDone = true)
        }

        val assets = assetDao.getAssetsByTypes(spec.types)
        val plan = spec.plan(assets)

        if (plan.updates.isEmpty()) {
            val skippedLog = repairSkippedLogMessage(spec.label, plan.skipped)
            if (skippedLog != null) AppLogger.w(skippedLog, TAG)
            else AppLogger.i("${spec.label}：${spec.emptyMessage}", TAG)
            // 空 plan 不再立刻置守卫：可能下一轮出现新导入的脏数据；累计 3 次仍干净才停止扫描。
            recordRepairAttempt(spec.doneKey, spec.label, plan.skipped)
            return RepairSummary(skipped = plan.skipped.size)
        }

        val byId = assets.associateBy { it.id }
        val renameFn = spec.rename
        val applyFn = spec.apply
        val renameEnv = if (renameFn != null) buildRenameEnv() else null
        var applied = 0
        // id / 原因 / 是否确定性撞键
        val abandoned = mutableListOf<Triple<Long, String, Boolean>>()
        try {
            inTransaction {
                for ((id, fix) in plan.updates) {
                    val asset = byId[id] ?: continue
                    if (renameEnv != null && renameFn != null) {
                        when (val outcome = renameFn.invoke(renameEnv, asset, fix)) {
                            StartupRenameOutcome.APPLIED -> applied++
                            is StartupRenameOutcome.Abandoned ->
                                abandoned += Triple(id, outcome.reason, outcome.permanent)
                        }
                    } else {
                        // 条件 UPDATE 命中 0 行 = 资产已被并发改过，不能计入 applied，
                        // 也不能置「已修好」守卫；按可恢复放弃处理，下次启动重算计划再试。
                        val changed = applyFn!!.invoke(db, asset, fix)
                        if (changed > 0) {
                            applied++
                        } else {
                            abandoned += Triple(id, "条件更新命中 0 行（资产已被并发修改）", false)
                        }
                    }
                }
            }
            // 碰撞跳过的记警告：不覆盖、不丢数据，留给用户手工处理
            plan.skipped.forEach { id ->
                AppLogger.w("${spec.label}跳过（目标形态已存在，不覆盖）：${byId[id]?.symbol}", TAG)
            }
            abandoned.forEach { (id, reason, permanent) ->
                if (permanent) {
                    AppLogger.w(
                        "${spec.label}撞键放弃（不迁三表）：资产 id=$id symbol=${byId[id]?.symbol} 原因=$reason",
                        TAG
                    )
                } else {
                    AppLogger.w(
                        "${spec.label}本轮放弃但不置永久守卫（并发可恢复，下次启动重试）：" +
                            "资产 id=$id symbol=${byId[id]?.symbol} 原因=$reason",
                        TAG
                    )
                }
            }
            AppLogger.i(
                "${spec.label}完成：改 $applied 条，跳过 ${plan.skipped.size} 条，" +
                    "放弃 ${abandoned.size} 条（其中确定性撞键 ${abandoned.count { it.third }} 条）",
                TAG
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.e("${spec.label}失败: ${e.message}", e, TAG)
            // 失败不置守卫：下次启动可重试，避免脏数据永久卡在守卫外
            return RepairSummary(skipped = plan.skipped.size)
        }

        val permanentAbandoned = abandoned.filter { it.third }
        val recoverableAbandoned = abandoned.filterNot { it.third }
        when {
            // 只有确定性撞键才值得永久放弃：多账户共用 / 目标被占 / 同日分红，再试也不会变
            permanentAbandoned.isNotEmpty() ->
                markCollisionAbandoned(
                    spec.doneKey,
                    permanentAbandoned.map { it.first to it.second }
                )
            plan.skipped.isNotEmpty() ->
                recordRepairAttempt(spec.doneKey, spec.label, plan.skipped)
            recoverableAbandoned.isNotEmpty() ->
                // ASSET_CHANGED / TARGET_TAKEN / SymbolTaken / SymbolShared 可由后续操作消解：
                // 不置永久撞键守卫，但计入「连续未收敛」次数（3 次后停，避免每轮启动反复刷 WARN）。
                recordRepairAttempt(spec.doneKey, spec.label, recoverableAbandoned.map { it.first })
            else -> markRepairDone(spec.doneKey)
        }
        return RepairSummary(updated = applied, skipped = plan.skipped.size + abandoned.size)
    }

    /**
     * 新口径判定所需的全量快照与三表端口；只读，可在事务外准备。
     *
     * L5 复核：快照在事务外构建没有实际撞车风险——每轮 `runAssetRepair` 都重新取一次；
     * 同一 spec 内 `updates` 的 id 互不相同；各修复的新 symbol 由旧 symbol 确定映射，
     * 不会两条更新落到同一个目标（多账户共用会先被 `checkSymbolRename` 的 SymbolShared 整条否决）。
     */
    private suspend fun buildRenameEnv(): RenameRepairEnv = RenameRepairEnv(
        allAssets = assetDao.getAllAssetsSync(),
        dividendDatesOf = { symbol ->
            db.dividendDao().getBySymbol(symbol).map { it.date }.toSet()
        },
        renamer = RoomSymbolRenamePort(RoomSymbolCascadeDao(db)) { block -> block() }
    )

    /**
     * 撞键放弃记独立守卫：结论持久，避免每次启动重试同一条冲突。
     *
     * 与 [recordRepairAttempt] 的「3 次未收敛才停」不同：撞键是确定性结论（多账户共用、
     * 目标被占、同日分红），再试一百次也不会变，重试除了刷 WARN 没有收益。
     */
    private fun markCollisionAbandoned(doneKey: String, abandoned: List<Pair<Long, String>>) {
        val detail = abandoned.joinToString("; ") { (id, reason) -> "id=$id:$reason" }
        prefs.edit()
            .putString(RepairGuardKeys.collisionKey(doneKey), detail)
            .remove(RepairGuardKeys.attemptsKey(doneKey))
            .apply()
    }

    /** 快照同日多行去重：与资产类修复共享守卫 / 重试 / 失败不置守卫的脚手架。 */
    suspend fun runSnapshotDedup(doneKey: String, label: String): Int {
        if (prefs.getBoolean(doneKey, false)) return 0
        return try {
            val all = snapshotDao.getAllSnapshotsSync()
            val duplicateIds = planSnapshotDedup(all)
            if (duplicateIds.isEmpty()) {
                recordRepairAttempt(doneKey, label, emptyList())
                return 0
            }
            val byId = all.associateBy { it.id }
            var deleted = 0
            inTransaction {
                duplicateIds.forEach { id ->
                    byId[id]?.let {
                        snapshotDao.deleteSnapshot(it)
                        deleted++
                    }
                }
            }
            AppLogger.i("${label}完成：删除 $deleted 行，涉及 ${duplicateIds.size} 个日期", TAG)
            markRepairDone(doneKey)
            deleted
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.e("${label}失败: ${e.message}", e, TAG)
            // 失败不置守卫：下次启动重试（绝不因修复失败拖垮启动）
            0
        }
    }

    /**
     * 「未收敛」的统一记账。
     *
     * updates 为空（可能真干净、也可能有 skipped）或修了一部分仍有 skipped 时都**不能**
     * 立刻置完成守卫——否则下一轮启动永远不会再检查，「恢复备份后仍有脏数据」就彻底卡死。
     * 累计尝试次数，达到 [REPAIR_MAX_ATTEMPTS] 才置守卫并 WARN。
     */
    private fun recordRepairAttempt(doneKey: String, label: String, skipped: List<Long>) {
        val attemptKey = RepairGuardKeys.attemptsKey(doneKey)
        val attempts = prefs.getInt(attemptKey, 0) + 1
        if (attempts >= REPAIR_MAX_ATTEMPTS) {
            prefs.edit()
                .putInt(attemptKey, attempts)
                .putBoolean(doneKey, true)
                .apply()
            val detail = if (skipped.isEmpty()) "" else "；未修复资产 id=$skipped，请到编辑页确认"
            AppLogger.w("$label：连续 $attempts 次未收敛，不再自动重试$detail", TAG)
            return
        }
        prefs.edit().putInt(attemptKey, attempts).apply()
        val detail = if (skipped.isEmpty()) "无需修复" else "仍有 ${skipped.size} 条需人工确认，资产 id=$skipped"
        AppLogger.i("$label：第 $attempts/$REPAIR_MAX_ATTEMPTS 次检查未收敛（$detail），下轮启动继续", TAG)
    }

    /** 修复彻底完成：置守卫并清掉尝试计数，避免下次误判为「之前失败过」。 */
    private fun markRepairDone(doneKey: String) {
        prefs.edit()
            .putBoolean(doneKey, true)
            .remove(RepairGuardKeys.attemptsKey(doneKey))
            .apply()
    }

    companion object {
        const val TAG = "AssetRepository"

        /** 一次性修复在「未收敛」状态下允许的冷启动重试次数 */
        const val REPAIR_MAX_ATTEMPTS = 3
    }
}
