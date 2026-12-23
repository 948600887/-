package com.example.stockdiary.data.repository

import com.example.stockdiary.database.Asset
import com.example.stockdiary.database.AssetType

/**
 * 启动修复里一次「改名 + 三表级联」的结局。
 *
 * 与 [RenameApplyResult] 的区别：那边描述的是**落库层**的三种正常结局，这里把判定层的
 * 放弃也收进同一个返回值，调用方（[SymbolRepairRunner]）据此打 WARN 并记守卫，不需要
 * 靠异常穿过事务来传信号。
 */
internal sealed interface StartupRenameOutcome {
    /** 资产行与分红/流水已按新口径写完。 */
    data object APPLIED : StartupRenameOutcome

    /**
     * 放弃：一行都没写，原因原样带给日志与守卫。
     *
     * 原因来自 [checkSymbolRename] 的否决（源符号共用 / 目标被占 / 分红同日撞键），
     * 或事务内复查失败（资产已被改过 / 目标被并发占用）。
     *
     * @param permanent 是否是「再试一百次也不会变」的确定性结论。
     *        只有判定层的撞键（[RenameVerdict.SymbolTaken] / [RenameVerdict.SymbolShared] /
     *        [RenameVerdict.DividendConflict]）才置永久守卫；
     *        [RenameApplyResult.ASSET_CHANGED] / [RenameApplyResult.TARGET_TAKEN] 是并发竞态，
     *        下一次启动重算计划可能就消失了，不能永久放弃。
     */
    data class Abandoned(val reason: String, val permanent: Boolean) : StartupRenameOutcome
}

/** 启动修复改名所需的外部依赖；由 [SymbolRepairRunner] 在每轮开始时构造一次。 */
internal class RenameRepairEnv(
    /** 全库资产快照（不是 `spec.types` 过滤后的子集）：判定共用/占用必须看全部类型。 */
    val allAssets: List<Asset>,
    /** 某 symbol 下已有的除息日集合，供 [checkSymbolRename] 查同日分红冲突。 */
    val dividendDatesOf: suspend (String) -> Set<String>,
    /** 真正的三表改写端口（判定通过后调用）。 */
    val renamer: SymbolRenamePort
)

/**
 * 把 3 个启动修复的「判定 + 落库」收口到歧义符号探测的同一口径：
 * [checkSymbolRename] 不通过就放弃，通过后走 [SymbolRenamePort.renameSymbol]。
 *
 * ## 为什么放弃而不是沿用 `renameSymbolMerging`
 *
 * 老口径会先 DELETE 目标 symbol 下同除息日的分红行给改让路。启动期后台任务无权删用户的
 * 分红记录；撞键改为「放弃 + WARN + 记守卫」，留给用户到编辑页确认。用户主动编辑路径
 * （`AssetRepository.updateAsset()`）刻意保留合并语义，不在这里收口。
 *
 * @return [StartupRenameOutcome.APPLIED] 三表已改；[StartupRenameOutcome.Abandoned] 时
 *   三张表一行都没动（判定层在调用 renamer 之前就返回，落库层在条件更新 0 行 / 目标被占时
 *   整个事务不写任何一行）
 */
internal suspend fun applyCheckedStartupRename(
    renamer: SymbolRenamePort,
    allAssets: List<Asset>,
    asset: Asset,
    newSymbol: String,
    newType: AssetType,
    oldDividendDates: Set<String>,
    newDividendDates: Set<String>
): StartupRenameOutcome {
    val oldSymbol = asset.symbol
        ?: return StartupRenameOutcome.Abandoned(
            "资产 symbol 为空，无法按旧键迁移",
            permanent = false
        )

    val verdict = checkSymbolRename(
        assets = allAssets,
        assetId = asset.id,
        oldSymbol = oldSymbol,
        newSymbol = newSymbol,
        oldDividendDates = oldDividendDates,
        newDividendDates = newDividendDates
    )
    if (verdict != RenameVerdict.Allowed) {
        // 同日分红撞唯一索引是旧数据决定的，重试不会变 → 永久放弃。
        // SymbolTaken / SymbolShared 依赖其它资产行的存在（用户删掉/改名占位行即可消解），
        // 一次撞键就永久停掉整个 spec 会让清理后的脏 symbol 再也不被自动修；
        // 标为可恢复，由 SymbolRepairRunner 按 3 次未收敛上限处理。
        return StartupRenameOutcome.Abandoned(
            describeStartupRenameVerdict(verdict),
            permanent = verdict is RenameVerdict.DividendConflict
        )
    }

    return when (
        renamer.renameSymbol(
            assetId = asset.id,
            oldSymbol = oldSymbol,
            newSymbol = newSymbol,
            newType = newType
        )
    ) {
        RenameApplyResult.APPLIED -> StartupRenameOutcome.APPLIED
        RenameApplyResult.ASSET_CHANGED ->
            StartupRenameOutcome.Abandoned(
                "资产在判定后被改过（条件更新 0 行），不覆盖用户编辑",
                permanent = false
            )
        RenameApplyResult.TARGET_TAKEN ->
            StartupRenameOutcome.Abandoned(
                "事务内复查目标 symbol 已被占用，不写重复资产",
                permanent = false
            )
    }
}

/** 放弃原因的日志文案；与探测器的 `describe` 同义，只在这里独立一份避免跨文件耦合。 */
internal fun describeStartupRenameVerdict(verdict: RenameVerdict): String = when (verdict) {
    RenameVerdict.Allowed -> "允许改写"
    is RenameVerdict.SymbolTaken -> "目标 symbol 已被资产 ${verdict.takenBy} 占用"
    is RenameVerdict.SymbolShared ->
        "该 symbol 被 ${verdict.sharedWith.size + 1} 条资产共用（另有 ${verdict.sharedWith}），" +
            "分红/流水无 account 列无法区分归属"
    is RenameVerdict.DividendConflict ->
        "目标 symbol 下已有同除息日分红 ${verdict.dates}，撞 (symbol,date) 唯一索引"
}

/**
 * 一条「symbol + type 一起改」的启动修复（OTC / sz 前缀基金）共用的适配：
 * 取旧 symbol 查分红日期后走新口径判定与落库。
 */
internal suspend fun renameWithSymbolAndType(
    env: RenameRepairEnv,
    asset: Asset,
    newSymbol: String,
    newType: AssetType
): StartupRenameOutcome {
    val oldSymbol = asset.symbol
        ?: return StartupRenameOutcome.Abandoned(
            "资产 symbol 为空，无法按旧键迁移",
            permanent = false
        )
    return applyCheckedStartupRename(
        renamer = env.renamer,
        allAssets = env.allAssets,
        asset = asset,
        newSymbol = newSymbol,
        newType = newType,
        oldDividendDates = env.dividendDatesOf(oldSymbol),
        newDividendDates = env.dividendDatesOf(newSymbol)
    )
}
