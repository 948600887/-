package com.example.stockdiary.data.repository

import com.example.stockdiary.database.Asset
import com.example.stockdiary.database.AssetType
import com.example.stockdiary.utils.StockCodeManager
import kotlin.math.abs

/**
 * 资产落库前的合法性兜底（对应 [Asset.init] 已移除的 require 校验）。
 *
 * 历史脏行可能在库里（空白 name、负值 purchasePrice、非加密类的负 balance），
 * 读路径必须永远安全；合法性改在落库前把关：空白 name 用 symbol 兜底、
 * 负参考单价归零、非加密类的负数量归零。对合法数据是无操作。
 *
 * 从 [AssetRepository] 外提：这里只依赖符号归一与数值边界，不碰事务与编排，
 * 所有写入入口（insert / update / import / 加密去重）共用同一份口径。
 */
internal object AssetWriteSanitizer {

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

    /** 年利率上界（10000%）：真实存款/贷款利率远低于此，超过视为脏输入。 */
    private const val MAX_SANE_RATE = 1e4

    /**
     * 落库符号的统一归一（所有写入入口共用这一份，含 [AssetRepository.upsertCryptoAsset] 的去重键）。
     *
     * 加密行里 `#loan` / `#collateral` 是库内**稳定唯一键**（重复导入必须命中同一行）。
     * [StockCodeManager.normalizeSymbolForType] 对 CRYPTO 做字母数字过滤，会把 `#` 和后缀一起剥掉，
     * 于是每次导入都插一条新的负债行、净值随导入次数线性崩坏；更危险的是 `USDT#loan`
     * 会被归一成 `USDT`，与同账户的现货行撞键合并。带后缀的一律原样保留（仅 trim）。
     */
    fun normalizeStoredSymbol(type: AssetType, raw: String): String {
        val trimmed = raw.trim()
        return when {
            type == AssetType.STOCK || type == AssetType.FUND ->
                StockCodeManager.normalizeSymbolForType(type, trimmed)
            type == AssetType.CRYPTO && '#' !in trimmed ->
                StockCodeManager.normalizeSymbolForType(type, trimmed)
            else -> trimmed
        }
    }

    fun sanitize(asset: Asset): Asset {
        var a = asset
        // 存储边界统一代码形态：insert / update / import 全部经过这里，
        // 新写入一律落成 [normalizeStoredSymbol] 的结果。
        // 存量不回填、不做迁移：旧形态仍靠既有 repair 任务处理，读侧（如日历聚合）
        // 自己按归一键分组兜住。
        a.symbol?.let { raw ->
            val normalized = normalizeStoredSymbol(a.type, raw)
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
        // 现价同样决定 totalValue（balance × currentPrice）；表单/编辑页会把输入直接落到
        // currentPrice，粘贴超长数字可解析成 Infinity，一旦写进快照就会让 BackupCodec
        // 永久拒绝导出该用户的备份。异常现价按「无行情」处理（回落 purchasePrice 兜底）。
        val currentPrice = a.currentPrice
        if (currentPrice != null &&
            (!currentPrice.isFinite() || currentPrice > MAX_SANE_PRICE || currentPrice < 0)
        ) {
            a = a.copy(currentPrice = null)
        }
        // 年利率参与年化收入计算，非有限值同样会污染派生金额。
        val rate = a.interestRate
        if (rate != null && (!rate.isFinite() || rate > MAX_SANE_RATE || rate < 0)) {
            a = a.copy(interestRate = null)
        }
        val millionCopiesIncome = a.millionCopiesIncome
        if (millionCopiesIncome != null &&
            (!millionCopiesIncome.isFinite() || millionCopiesIncome <= 0)
        ) {
            a = a.copy(millionCopiesIncome = null)
        }
        if (!a.balance.isFinite() || abs(a.balance) > MAX_SANE_BALANCE) {
            a = a.copy(balance = 0.0)
        } else if (a.balance < 0 && a.type != AssetType.CRYPTO) {
            a = a.copy(balance = 0.0)
        }
        return a
    }
}
