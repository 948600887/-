package com.example.stockdiary.data.importer

import com.example.stockdiary.data.repository.AssetRepository
import com.example.stockdiary.database.Asset
import com.example.stockdiary.database.AssetType
import com.example.stockdiary.utils.AppLogger
import com.example.stockdiary.utils.StockCodeManager

/**
 * 持仓快照导入：把解析出来的持仓与库里已有的资产对齐，产出预览、确认后落库。
 *
 * ## 与交割单导入的区别（为什么要单独一个服务）
 *
 * [BrokerageImportService] 吃的是**流水**，按日期回放：买入合并加权成本、卖出减仓。
 * 持仓截图给的是**当前余额快照**——它不关心你怎么买到的，只说明「现在有多少」。
 * 拿快照去走回放流程是错的（一笔「卖出」会因为找不到对应持仓而被跳过）。
 *
 * ## 对齐规则（用户拍板）
 *
 * - 同代码跨券商**合并成一条**：中国结算按托管机构分行显示，同一只票可能出现在多行，
 *   数量相加后作为这一条的数量。
 * - 库里已有同代码时**覆盖数量**（以官方数据为准），不追加。
 *   追加只在「把 App 当成额外仓位记录本」时才对，那会让数量越导越多。
 * - 覆盖只动数量：**名称与账户保持库里原样**，避免把用户自己整理过的分类打乱。
 *
 * ## 代码形态：必须走 [StockCodeManager.normalizeSymbol]
 *
 * 全项目存库的代码是这个 **带市场前缀** 的形态（600519 → `sh600519`），
 * 这在 BrokerageImportService 里写成了约定。截图里给的是裸的 6 位码，
 * 直接拿去查库一条都匹配不上——表现为「每次导入都在造重复资产」，而且新行的
 * 行情同步、分红匹配也全跟着失效。所以这里统一规范化后再查库、再落库。
 *
 * ## 对齐算法在哪
 *
 * 「按代码合并 → 与库存匹配 → NEW/UPDATE/UNCHANGED/CONFLICT 判定 → 落库」这套内核
 * 与币安导入共用，见 [SnapshotAlignment]（同构度约 80%，两处各写一遍必然漂移）。
 * 本类退化成薄壳，只负责：把截图/xlsx 解析结果映射成内核的 [RawHolding]，
 * 基金来源特有的 nav/navDate/currency 透传，以及 `fund_` 前缀的类型推断。
 */
class HoldingSnapshotService(
    private val assetRepository: AssetRepository
) {

    /** 内核写入口（适配仓库的三个 suspend 写操作） */
    private val writer: SnapshotAlignment.SnapshotAssetWriter =
        assetRepository.asSnapshotAssetWriter()

    /** 本链路的落库策略：默认账户名、资产类型推断、币种兜底 */
    private val commitPolicy = SnapshotAlignment.CommitPolicy(
        defaultAccount = DEFAULT_ACCOUNT,
        assetTypeOf = ::assetTypeFor,
        defaultCurrency = DEFAULT_CURRENCY
    )

    enum class ItemStatus {
        /** 库里没有，要新建 */
        NEW,

        /** 库里已有，数量不同，按快照覆盖 */
        UPDATE,

        /** 库里已有且数量一致，不用动 */
        UNCHANGED,

        /**
         * 库里同一代码有**多条**（分属不同账户），而这张快照只有一个总数——
         * 分不清该把这份额算到哪条上。这种情况一条都不敢动：
         * 挑一条覆盖会凭空多出一份持仓，比不动错得更离谱。
         */
        CONFLICT
    }

    /**
     * 预览里的一项。
     *
     * [sources] 是合并前的原始条目——同代码多券商时会有多条，
     * 预览页要让用户看得见「这条其实是两笔加起来的」。
     */
    data class SnapshotItem(
        val symbol: String,
        val name: String,
        val quantity: Double,
        val rawQuantity: String,
        val existing: Asset?,
        val status: ItemStatus,
        val sources: List<ParsedHolding>,
        /** 库里同代码命中的**全部**账户：[ItemStatus.CONFLICT] 时要告诉用户是哪几个在抢 */
        val matchedAccounts: List<String> = emptyList(),
        /**
         * 净值。只有基金E账户的导出里有。
         * 落库时直接写进 `currentPrice`——它是官方给的数，不是凭空造的，
         * 市值得等一次行情同步才显示属于无谓的等待。
         */
        val nav: Double? = null,
        /**
         * 净值日期。与 [Preview.dataDate] 不一致时界面要提示——
         * 实测 QDII 的净值会比其它基金更旧，不能让用户以为全是同一天的数。
         */
        val navDate: String? = null,
        /**
         * 结算币种代码。为 null 表示同一代码的多条来源币种不一致，
         * 这时不该猜一个用——界面要标出来让用户自己处理。
         */
        val currency: String? = null
    ) {
        /** 数量变化量；新建时就是全部数量 */
        val delta: Double
            get() = quantity - (existing?.balance ?: 0.0)
    }

    /**
     * 「本次识别条数 < 库里已有条数」的结论。
     *
     * 只在**库中本来就有同类资产**、且差额够大时才产出（判定见 [shouldWarnTruncation]）。
     * 它是一句**提示**，不是闸门：用户真的可能删过持仓，所以照常允许导入。
     */
    data class TruncationHint(
        /** 本次识别/解析出的条数 */
        val recognized: Int,
        /** 库里已有的场外基金条数 */
        val libraryCount: Int
    ) {
        /** 疑似漏掉的条数 */
        val missing: Int get() = libraryCount - recognized
    }

    data class Preview(
        val items: List<SnapshotItem>,
        val dataDate: String?,
        /** 认得出代码却没配全的行（截图被裁、OCR 漏行），原样带给界面提示 */
        val incomplete: List<String>,
        /**
         * 「份额 × 净值」与「资产情况」对不上的行，原样带给界面提示。
         *
         * 与 [incomplete] 分开传：处置方式不同——[incomplete] 要重截，
         * [suspicious] 要逐条核对数字。合成一个列表会让界面只能说一句含糊的「有问题」。
         */
        val suspicious: List<String> = emptyList(),
        /**
         * 疑似截图未截全。null 表示没有这个结论：首次导入（库里没有同类资产）、
         * 差额没到阈值、或本次来源不是截图（导出文件天然完整）。
         */
        val truncation: TruncationHint? = null,
        /** 本次识别/解析出的原始条数，供账户变更后重算截断比对（含合并前的重复账户行）。 */
        val recognizedCount: Int = 0,
        /** 本预览是否启用了条数比对；导出文件/证券截图不启用，账户变更时也不应重算。 */
        val checkTruncation: Boolean = false
    ) {
        val newItems: List<SnapshotItem> get() = items.filter { it.status == ItemStatus.NEW }
        val updatedItems: List<SnapshotItem> get() = items.filter { it.status == ItemStatus.UPDATE }
        val unchangedItems: List<SnapshotItem> get() = items.filter { it.status == ItemStatus.UNCHANGED }
        val conflictItems: List<SnapshotItem> get() = items.filter { it.status == ItemStatus.CONFLICT }

        /**
         * 需要落库的条数。
         *
         * 显式只数 NEW + UPDATE，不放任 CONFLICT 混进来——它是「没法处理」，
         * 不是「处理完」；一旦计入，界面上的「导入 N 条」就会变成一句假承诺。
         */
        val pendingCount: Int
            get() = items.count { it.status == ItemStatus.NEW || it.status == ItemStatus.UPDATE }
    }

    data class CommitResult(
        val inserted: Int,
        val updated: Int,
        val skipped: Int,
        /** 因库里同代码有多条而不敢动的条数 */
        val conflicts: Int = 0
    )

    /**
     * 把解析结果对齐到库里的资产，产出预览。**不写库**。
     *
     * @param checkTruncation 是否比对「本次识别条数」与「库里已有场外基金条数」，
     *        用来提示「疑似截图未截全」。**只对基金E账户截图这条路过**——
     *        导出文件是完整明细，一码通那批是证券、跟场外基金不是同一类资产。
     * @param account 本次导入的目标账户。条数比对只在这个账户范围内进行；
     *        为空（首次导入、账户未知）时不做比对，避免拿其它账户的基金数误报。
     */
    suspend fun buildPreview(
        parsed: HoldingSnapshotResult,
        checkTruncation: Boolean = false,
        account: String = ""
    ): Preview {
        // 一次批量查完，避免每个代码查一次库（截图几十条会变成几十次查询）。
        // 分片是因为 SQLite 的 IN 子句有变量个数上限；长截图上百条，不能赌「用户不会截那么长」
        val existing = parsed.holdings
            .map { StockCodeManager.normalizeSymbol(it.symbol) }
            .distinct()
            .chunked(SQL_IN_CHUNK)
            .flatMap { assetRepository.getAssetsBySymbols(it) }

        val items = SnapshotAlignment.align(
            rows = parsed.holdings,
            existing = existing,
            // 库里同一代码可能分属多个账户，而快照只有一个总数：
            // 合计对不上时不猜，判冲突交给用户手动处理
            multiAccountConflict = true
        ) { holding ->
            SnapshotAlignment.RawHolding(
                // 顺手把裸码规范成库存形态（600519 → sh600519），否则查库一条都匹配不上
                symbol = StockCodeManager.normalizeSymbol(holding.symbol),
                name = holding.name,
                quantity = holding.quantity,
                rawQuantity = holding.rawQuantity,
                nav = holding.nav,
                navDate = holding.navDate,
                currency = holding.currency
            )
        }.map { aligned ->
            SnapshotItem(
                symbol = aligned.symbol,
                // 名称以库里为准：覆盖只动数量，用户自己整理过的名字不被 OCR 结果冲掉
                name = aligned.matched.singleOrNull()?.name ?: aligned.name,
                quantity = aligned.quantity,
                rawQuantity = aligned.rawQuantity,
                // 同代码多条时不猜：existing 只在唯一命中时给出
                existing = aligned.matched.singleOrNull(),
                status = aligned.status.toUiStatus(),
                sources = aligned.sources,
                matchedAccounts = aligned.matchedAccounts,
                nav = aligned.nav,
                navDate = aligned.navDate,
                currency = aligned.currency
            )
        }

        AppLogger.i(
            "持仓快照对齐完成：共 ${items.size} 条，新增 ${items.count { it.status == ItemStatus.NEW }}，" +
                "覆盖 ${items.count { it.status == ItemStatus.UPDATE }}，" +
                "未变 ${items.count { it.status == ItemStatus.UNCHANGED }}，" +
                "冲突 ${items.count { it.status == ItemStatus.CONFLICT }}",
            "HoldingSnapshot"
        )

        val truncation =
            if (checkTruncation) detectTruncation(parsed.holdings.size, account) else null
        if (truncation != null) {
            AppLogger.w(
                "疑似截图未截全：本次识别 ${truncation.recognized} 条，" +
                    "库中已有 ${truncation.libraryCount} 条场外基金",
                "HoldingSnapshot"
            )
        }

        return Preview(
            items = items,
            dataDate = parsed.dataDate,
            incomplete = parsed.incomplete,
            suspicious = parsed.suspicious,
            truncation = truncation,
            recognizedCount = parsed.holdings.size,
            checkTruncation = checkTruncation
        )
    }

    /**
     * 账户在预览页被修改后重算「疑似未截全」结论（P2-6）。
     *
     * 条数比对的参照物是**当前账户**下的场外基金；用户在预览页把账户从 A 改成 B 后，
     * 原来的提示既可能误报也可能漏报。这里用 [Preview.recognizedCount] 重新查库，
     * 只替换 [Preview.truncation]，不动 items/勾稽结果。
     *
     * 未启用条数比对（导出文件、证券截图）的预览原样返回，不查库。
     * 账户为空时 [detectTruncation] 自然返回 null（静默，不猜）。
     */
    suspend fun recomputeTruncation(preview: Preview, account: String): Preview {
        if (!preview.checkTruncation) return preview
        return preview.copy(truncation = detectTruncation(preview.recognizedCount, account))
    }

    /**
     * 条数比对：本次识别 [recognized] 条 vs 库里已有场外基金条数。
     *
     * ## 为什么要比
     *
     * 一张长截图约装 50 张卡片，而导出明细有 136 条——**每张卡都完整解析、
     * 只是根本没截到**时，用户以为导完了，持仓少一半。这种情况既没有
     * [Preview.incomplete]（没有读不懂的行），也没有勾稽可疑行，静默无声。
     *
     * ## 为什么要阈值（不是差一条就报警）
     *
     * 用户确实会卖光一只基金，库里的条数天然会多出来。差 1 条就弹「疑似没截全」
     * 会让这个提示天天出现，最后被无视。差额取 `max(3, 库中条数 × 10%)`：
     * 136 条要差 14 条才提示，30 条要差 3 条。
     *
     * ## 为什么依赖「库中已有条数」且只数当前账户
     *
     * 首次导入（库里 0 条场外基金）没有任何参照物，不能猜——静默返回 null。
     * 多账户时，其它账户的基金与这张截图没有可比性：拿全库条数当参照会把
     * 「本账户只有 20 支」误报成「少截了 100 支」。所以只数 [account] 下的场外基金；
     * 账户未知时不比（宁可没有提示，也不误报）。
     */
    private suspend fun detectTruncation(recognized: Int, account: String): TruncationHint? {
        if (account.isBlank()) return null
        // 走既有 Repository 查询（getAssetsByTypes），不新开 SQL 层：
        // 「场外基金」的判定必须用 StockCodeManager.isOTCFund（含 fund_ 前缀这条），
        // 号段那套规则判不出 400030/420102 这类真基金
        val libraryCount = assetRepository.getAssetsByTypes(listOf(AssetType.FUND))
            .count { StockCodeManager.isOTCFund(it.symbol) && it.account == account }
        return if (shouldWarnTruncation(recognized, libraryCount)) {
            TruncationHint(recognized = recognized, libraryCount = libraryCount)
        } else {
            null
        }
    }

    /**
     * 落库。只处理 [ItemStatus.NEW] 与 [ItemStatus.UPDATE]，未变的跳过。
     *
     * @param account 用户输入的账户名，只用于**新建**的资产；
     *                已存在的资产保持它原来的账户，不跟着改。
     */
    suspend fun commit(preview: Preview, account: String): CommitResult {
        val result = SnapshotAlignment.commit(
            rows = preview.items.map { it.toCommitRow() },
            writer = writer,
            account = account,
            policy = commitPolicy
        )

        AppLogger.i(
            "持仓快照落库：新增 ${result.inserted}，覆盖 ${result.updated}，" +
                "跳过 ${result.skipped}，冲突 ${result.conflicts}",
            "HoldingSnapshot"
        )

        return CommitResult(
            inserted = result.inserted,
            updated = result.updated,
            skipped = result.skipped,
            conflicts = result.conflicts
        )
    }

    /**
     * 决定落库时的资产类型。
     *
     * **带 `fund_` 前缀的一律是场外基金**，不能用 [StockCodeManager.classifyCode] 去推：
     * 场外基金与深市股票共用 00xxxx 号段，而 classifyCode 只把「004xxx-009xxx」当场外，
     * 于是 `000001`（华夏成长混合）会被判成股票、`002001`（华夏回报）也一样。
     * 这些早年发行的基金代码恰好都落在那段里，是历史上绕不开的坑。
     */
    private fun assetTypeFor(symbol: String): AssetType =
        if (symbol.startsWith(FundEStatementParser.SYMBOL_PREFIX, ignoreCase = true)) {
            AssetType.FUND
        } else {
            StockCodeManager.classifyCode(symbol).toAssetType()
        }

    /** 预览项 → 内核行视图。status 映射回内核枚举，其余字段原样带 */
    private fun SnapshotItem.toCommitRow(): SnapshotAlignment.CommitRow =
        SnapshotAlignment.CommitRow(
            symbol = symbol,
            name = name,
            quantity = quantity,
            status = status.toKernelStatus(),
            existing = existing,
            nav = nav,
            currency = currency
        )

    /** 内核状态 → 本链路 UI 状态（两边枚举常量一一对应） */
    private fun SnapshotAlignment.ItemStatus.toUiStatus(): ItemStatus = when (this) {
        SnapshotAlignment.ItemStatus.NEW -> ItemStatus.NEW
        SnapshotAlignment.ItemStatus.UPDATE -> ItemStatus.UPDATE
        SnapshotAlignment.ItemStatus.UNCHANGED -> ItemStatus.UNCHANGED
        SnapshotAlignment.ItemStatus.CONFLICT -> ItemStatus.CONFLICT
    }

    /** 本链路 UI 状态 → 内核状态 */
    private fun ItemStatus.toKernelStatus(): SnapshotAlignment.ItemStatus = when (this) {
        ItemStatus.NEW -> SnapshotAlignment.ItemStatus.NEW
        ItemStatus.UPDATE -> SnapshotAlignment.ItemStatus.UPDATE
        ItemStatus.UNCHANGED -> SnapshotAlignment.ItemStatus.UNCHANGED
        ItemStatus.CONFLICT -> SnapshotAlignment.ItemStatus.CONFLICT
    }

    companion object {
        /** 用户没填账户名时的兜底，跟交割单导入那边保持一致 */
        const val DEFAULT_ACCOUNT = "默认账户"

        /** 结算币种兜底：多来源币种不一致时不猜，回落人民币 */
        private const val DEFAULT_CURRENCY = "CNY"

        /**
         * 单次 IN 查询的代码个数上限。
         *
         * SQLite 的 IN 子句变量个数上限是 999，取 500 留出余量。
         * 超过就分批查再合并——长截图上百条持仓是真实存在的场景。
         */
        private const val SQL_IN_CHUNK = 500

        /** 「疑似未截全」至少要差这么多条才提示（见 [detectTruncation] 的说明） */
        internal const val MIN_TRUNCATION_MISSING = 3

        /** 差额占库中条数的比例下限，与 [MIN_TRUNCATION_MISSING] 取较大者 */
        internal const val TRUNCATION_RATIO = 0.10

        /**
         * 条数比对是否够格提示「疑似截图未截全」。纯函数，便于直接单测。
         *
         * 阈值 = `max(3, libraryCount × 10%)`，差额达到阈值才提示。
         * 库中一条都没有（首次导入）时恒为 false：没有参照物，不能猜。
         */
        internal fun shouldWarnTruncation(recognized: Int, libraryCount: Int): Boolean {
            if (libraryCount <= 0) return false
            val missing = libraryCount - recognized
            if (missing < MIN_TRUNCATION_MISSING) return false
            return missing >= libraryCount * TRUNCATION_RATIO
        }
    }
}
