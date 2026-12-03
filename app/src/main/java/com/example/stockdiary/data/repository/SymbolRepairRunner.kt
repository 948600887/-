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

    val all: List<String> = listOf(
        LD, OTC_SYMBOL, CB_SYMBOL, CB_TYPE, FUND_PREFIX_TYPE,
        SZ_PREFIX_FUND, DELISTED_SYMBOL, DUP_SNAPSHOT
    )

    /** 每个守卫的尝试计数键，避免用布尔值一刀切。 */
    fun attemptsKey(doneKey: String): String = "${doneKey}_attempts"
}

/** 纯函数的产出：id → 修正值；skipped 为无法自动处理、需用户确认的 id。 */
internal data class RepairPlan<T>(
    val updates: Map<Long, T> = emptyMap(),
    val skipped: List<Long> = emptyList()
)

/** 一次资产类修复的描述：守卫键、日志名、查询类型、纯函数计划、事务内应用。 */
internal class AssetRepairSpec<T>(
    val doneKey: String,
    val label: String,
    val emptyMessage: String,
    val types: List<AssetType>,
    val plan: (List<Asset>) -> RepairPlan<T>,
    val apply: suspend (db: StockDatabase, asset: Asset, fix: T) -> Unit
)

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
    private val snapshotDao: SnapshotDao
) {
    private val prefs: SharedPreferences
        get() = context.getSharedPreferences(RepairGuardKeys.PREFS, Context.MODE_PRIVATE)

    private val db: StockDatabase
        get() = StockDatabase.getInstance(context)

    suspend fun <T> runAssetRepair(spec: AssetRepairSpec<T>): RepairSummary {
        if (prefs.getBoolean(spec.doneKey, false)) {
            AppLogger.d("${spec.label}：已执行过，跳过", TAG)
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
        try {
            db.withTransaction {
                for ((id, fix) in plan.updates) {
                    val asset = byId[id] ?: continue
                    spec.apply(db, asset, fix)
                }
            }
            // 碰撞跳过的记警告：不覆盖、不丢数据，留给用户手工处理
            plan.skipped.forEach { id ->
                AppLogger.w("${spec.label}跳过（目标形态已存在，不覆盖）：${byId[id]?.symbol}", TAG)
            }
            AppLogger.i(
                "${spec.label}完成：改 ${plan.updates.size} 条，跳过 ${plan.skipped.size} 条",
                TAG
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.e("${spec.label}失败: ${e.message}", e, TAG)
            // 失败不置守卫：下次启动可重试，避免脏数据永久卡在守卫外
            return RepairSummary(skipped = plan.skipped.size)
        }

        if (plan.skipped.isEmpty()) markRepairDone(spec.doneKey)
        else recordRepairAttempt(spec.doneKey, spec.label, plan.skipped)
        return RepairSummary(updated = plan.updates.size, skipped = plan.skipped.size)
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
            db.withTransaction {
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
