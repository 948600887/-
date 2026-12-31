package com.example.stockdiary.data

import com.example.stockdiary.data.repository.AssetRepository
import com.example.stockdiary.data.importer.BinanceImportService
import com.example.stockdiary.data.importer.estimatedValueCny
import com.example.stockdiary.data.importer.mergeEarnIntoBalances
import com.example.stockdiary.data.importer.priceKeyFor
import com.example.stockdiary.data.importer.referencePriceForImport
import com.example.stockdiary.data.importer.stripLoanSuffix
import com.example.stockdiary.database.Asset
import com.example.stockdiary.database.AssetType
import com.example.stockdiary.network.BinanceAPI
import com.example.stockdiary.network.BinanceBalance
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * 币安持仓导入的回归。AssetRepository 是需 Context 的 final 类，用 MockK 伪造。
 *
 * 重点几条规则：dust 过滤、基础资产→交易对映射、NEW/UPDATE/UNCHANGED 判定、
 * 以及新建资产的字段口径（type=CRYPTO、currentPrice 留空、币种 USD）。
 */
class BinanceImportServiceTest {

    private val repo = mockk<AssetRepository>(relaxed = true)

    init {
        // 落库整批走事务：假仓库没有真 DB，直接执行块内容
        coEvery { repo.inTransaction(any<suspend () -> Any?>()) } coAnswers {
            firstArg<suspend () -> Any?>()()
        }
    }
    private val service = BinanceImportService(repo)

    private fun balance(asset: String, free: Double, locked: Double = 0.0) =
        BinanceBalance(asset = asset, free = free, locked = locked)

    /** 造一条库里已有的加密资产，symbol 用交易对形态（与落库/取价一致） */
    private fun cryptoAsset(
        id: Long,
        symbol: String,
        balance: Double,
        account: String = "币安"
    ) = Asset(
        id = id,
        name = symbol.removeSuffix("USDT"),
        type = AssetType.CRYPTO,
        symbol = symbol,
        account = account,
        balance = balance,
        purchasePrice = 0.0
    )

    // ---------- dust 过滤 ----------

    @Test
    fun dust零头被过滤掉() = runBlocking {
        val preview = service.buildPreview(
            balances = listOf(
                balance("BTC", free = 0.5),
                balance("SHIB", free = 0.0, locked = 0.0),      // 全零
                balance("DUST", free = 1e-9, locked = 1e-9)      // 低于 1e-8 阈值
            ),
            existingAssets = emptyList()
        )

        assertEquals(1, preview.items.size)
        assertEquals("BTCUSDT", preview.items[0].symbol)
    }

    @Test
    fun 刚好等于阈值的不算dust() = runBlocking {
        val preview = service.buildPreview(
            balances = listOf(balance("XRP", free = 1e-8)),
            existingAssets = emptyList()
        )
        assertEquals(1, preview.items.size)
    }

    // ---------- 三种状态 ----------

    @Test
    fun 库里没有的判为新增() = runBlocking {
        val preview = service.buildPreview(
            balances = listOf(balance("BTC", free = 0.5)),
            existingAssets = emptyList()
        )
        assertEquals(1, preview.newItems.size)
        assertEquals(0.5, preview.newItems[0].quantity, 1e-9)
        assertEquals(1, preview.pendingCount)
    }

    @Test
    fun 数量不同的判为覆盖() = runBlocking {
        val preview = service.buildPreview(
            balances = listOf(balance("BTC", free = 0.8)),
            existingAssets = listOf(cryptoAsset(7L, "BTCUSDT", balance = 0.5))
        )
        assertEquals(1, preview.updatedItems.size)
        assertEquals(0.8, preview.updatedItems[0].quantity, 1e-9)
        // delta 供界面提示「0.5 → 0.8」
        assertEquals(0.3, preview.updatedItems[0].delta, 1e-9)
    }

    @Test
    fun 数量一致的判为未变_不写库() = runBlocking {
        val preview = service.buildPreview(
            balances = listOf(balance("BTC", free = 0.5)),
            existingAssets = listOf(cryptoAsset(7L, "BTCUSDT", balance = 0.5))
        )
        assertEquals(1, preview.unchangedItems.size)
        assertEquals(0, preview.pendingCount)

        val result = service.commit(preview, account = "币安")
        assertEquals(0, result.inserted)
        assertEquals(0, result.updated)
        assertEquals(1, result.skipped)
        coVerify(exactly = 0) { repo.insertAssets(any()) }
        coVerify(exactly = 0) { repo.updateBalance(any(), any()) }
    }

    @Test
    fun free加locked才是持仓量() = runBlocking {
        val preview = service.buildPreview(
            balances = listOf(balance("ETH", free = 1.0, locked = 2.0)),
            existingAssets = emptyList()
        )
        assertEquals(3.0, preview.items[0].quantity, 1e-9)
    }

    // ---------- symbol 映射与匹配 ----------

    @Test
    fun 映射成交易对后才能匹配到库里已有的加密资产() = runBlocking {
        // 币安给裸 BTC，库存形态是 BTCUSDT。映射错了就会每次导入都造重复资产
        val preview = service.buildPreview(
            balances = listOf(balance("BTC", free = 0.8)),
            existingAssets = listOf(cryptoAsset(7L, "BTCUSDT", balance = 0.5))
        )
        assertEquals(0, preview.newItems.size)
        assertEquals(1, preview.updatedItems.size)
    }

    @Test
    fun 同名不同资产不会被错误合并() = runBlocking {
        // BTC 与 ETH 是两个不同条目，各自独立
        val preview = service.buildPreview(
            balances = listOf(balance("BTC", free = 1.0), balance("ETH", free = 2.0)),
            existingAssets = emptyList()
        )
        assertEquals(2, preview.items.size)
    }

    // ---------- 落库 ----------

    @Test
    fun 新建的加密资产字段口径正确() = runBlocking {
        val captured = slot<List<Asset>>()
        coEvery { repo.insertAssets(capture(captured)) } returns Unit

        val preview = service.buildPreview(
            balances = listOf(balance("BTC", free = 0.5)),
            existingAssets = emptyList()
        )
        service.commit(preview, account = "")

        val asset = captured.captured.single()
        assertEquals(AssetType.CRYPTO, asset.type)
        assertEquals("BTCUSDT", asset.symbol)
        // 现价留空让后续行情同步填；参考单价 0 不凭空造市值
        assertEquals(null, asset.currentPrice)
        assertEquals(0.0, asset.purchasePrice, 1e-9)
        // 币安现货以 USDT(≈美元)计价，标 USD 才能按美元汇率折算成人民币
        assertEquals("USD", asset.currency)
        // 账户留空走默认「币安」
        assertEquals(BinanceImportService.DEFAULT_ACCOUNT, asset.account)
    }

    @Test
    fun 覆盖时只改数量_不碰账户名称币种() = runBlocking {
        val existing = cryptoAsset(7L, "BTCUSDT", balance = 0.5, account = "我的币安")
        val balanceSlot = slot<Double>()
        coEvery { repo.updateBalance(7L, capture(balanceSlot)) } returns Unit

        val preview = service.buildPreview(
            balances = listOf(balance("BTC", free = 0.8)),
            existingAssets = listOf(existing)
        )
        val result = service.commit(preview, account = "别的账户")

        assertEquals(1, result.updated)
        assertEquals(0.8, balanceSlot.captured, 1e-9)
        // 只调 updateBalance：不 insert（会造重复）、不 updateAsset（会冲掉名称/账户）
        coVerify(exactly = 0) { repo.insertAssets(any()) }
        coVerify(exactly = 0) { repo.updateAsset(any()) }
    }

    @Test
    fun 新建与覆盖混在一起各自走对分支() = runBlocking {
        val captured = slot<List<Asset>>()
        coEvery { repo.insertAssets(capture(captured)) } returns Unit

        val preview = service.buildPreview(
            balances = listOf(
                balance("BTC", free = 0.8),   // 库里已有 → 覆盖
                balance("ETH", free = 2.0)    // 库里没有 → 新建
            ),
            existingAssets = listOf(cryptoAsset(7L, "BTCUSDT", balance = 0.5))
        )
        val result = service.commit(preview, account = "币安")

        assertEquals(1, result.inserted)
        assertEquals(1, result.updated)
        assertEquals(listOf("ETHUSDT"), captured.captured.map { it.symbol })
    }

    @Test
    fun 账户名留空时用默认账户兜底() = runBlocking {
        val captured = slot<List<Asset>>()
        coEvery { repo.insertAssets(capture(captured)) } returns Unit

        val preview = service.buildPreview(
            balances = listOf(balance("BTC", free = 0.5)),
            existingAssets = emptyList()
        )
        service.commit(preview, account = "   ")
        assertEquals(BinanceImportService.DEFAULT_ACCOUNT, captured.captured[0].account)
    }

    @Test
    fun 空结果不写库() = runBlocking {
        val preview = service.buildPreview(
            balances = listOf(balance("SHIB", free = 0.0)),
            existingAssets = emptyList()
        )
        assertTrue(preview.items.isEmpty())
        val result = service.commit(preview, account = "币安")
        assertEquals(0, result.inserted + result.updated + result.skipped)
        coVerify(exactly = 0) { repo.insertAssets(any()) }
    }

    // ---------- 市值估算 estimatedValueCny ----------

    @Test
    fun 稳定币按1美元估算_无需查价() = runBlocking {
        // USDT 锚定 1 美元，不查价；100 USDT × 1.0 × 7.25(USD汇率) = 725 元
        val value = estimatedValueCny("USDT", 100.0) { null }
        assertEquals(725.0, value!!, 1e-6)
    }

    @Test
    fun 普通币按交易对价估算() = runBlocking {
        val priceOf: (String) -> Double? = { if (it == "BTCUSDT") 67000.0 else null }
        // 0.01 BTC × 67000 美元 × 7.25 = 4857.5 元
        val value = estimatedValueCny("BTC", 0.01, priceOf)
        assertEquals(4857.5, value!!, 1e-6)
    }

    @Test
    fun 估不出价返回null而不猜() = runBlocking {
        // 查不到价 → null（调用方应保留，不能猜个价把持仓滤掉）
        val value = estimatedValueCny("NEWCOIN", 1000.0) { null }
        assertEquals(null, value)
    }

    @Test
    fun 查价键_稳定币为null_其它补USDT() {
        assertEquals(null, priceKeyFor("USDT"))
        assertEquals(null, priceKeyFor("usdc"))
        assertEquals("BTCUSDT", priceKeyFor("BTC"))
        assertEquals("SOLUSDT", priceKeyFor("sol"))
    }

    // ---------- 稳定币理财壳（LDUSDT 等）口径一致 ----------

    @Test
    fun 稳定币理财壳_LDUSDT_查价键为null() {
        // LDUSDT 剥掉 LD 后底层是稳定币 USDT，没有现货交易对 → 查价键 null
        assertEquals(null, priceKeyFor("LDUSDT"))
        assertEquals(null, priceKeyFor("ldusdt"))
    }

    @Test
    fun 稳定币理财壳_LDUSDT_导入参考价按1美元计() {
        // 查价键为 null 即按定义价 1.0 美元计（priceKeyFor 统一判定，不再单独判稳定币集合），
        // 与预览 estimatedValueCny 同口径——否则落库 currentPrice 留空 → 市值恒 0
        // （用户看到的「USDT 价格默认为 0」）。
        assertEquals(1.0, referencePriceForImport("LDUSDT", emptyMap())!!, 1e-9)
        assertEquals(1.0, referencePriceForImport("ldusdc", emptyMap())!!, 1e-9)
    }

    @Test
    fun 稳定币理财壳_LDUSDT_市值按1美元估算_与导入参考价一致() {
        // 100 LDUSDT × 1.0 × 7.25(USD 汇率) = 725 元；必须与上面的参考价口径一致，
        // 否则又回到「预览 1.0、落库 0」的分裂。
        val value = estimatedValueCny("LDUSDT", 100.0) { null }
        assertEquals(725.0, value!!, 1e-6)
    }

    // ---------- 导入即预填参考价 ----------

    @Test
    fun 新建时预填拉取阶段取到的价() = runBlocking {
        val captured = slot<List<Asset>>()
        coEvery { repo.insertAssets(capture(captured)) } returns Unit

        val preview = service.buildPreview(
            balances = listOf(balance("BTC", free = 0.5)),
            existingAssets = emptyList()
        )
        service.commit(preview, account = "币安", prices = mapOf("BTCUSDT" to 67000.0))

        val asset = captured.captured.single()
        // 现价当场就有：行情同步还没跑（或暂时连不上），总资产也已经是对的
        assertEquals(67000.0, asset.currentPrice!!, 1e-9)
        // 参考单价仍是 0（它是无行情兜底，不是成本），市值走 currentPrice
        assertEquals(0.0, asset.purchasePrice, 1e-9)
        assertEquals(33500.0, asset.totalValue, 1e-6)
    }

    @Test
    fun LD持仓落库原始LD代码_按底层价预填() = runBlocking {
        val captured = slot<List<Asset>>()
        coEvery { repo.insertAssets(capture(captured)) } returns Unit

        val preview = service.buildPreview(
            balances = listOf(balance("LDBNB", free = 2.0)),
            existingAssets = emptyList()
        )
        // 取价键仍是底层交易对 BNBUSDT（与拉取阶段 priceKeyFor 生成的请求列表一致），
        // 但落库 symbol 用原始 LD 代码，避免和现货 BNB 撞去重键（见 P1）
        service.commit(preview, account = "币安", prices = mapOf("BNBUSDT" to 600.0))

        val asset = captured.captured.single()
        // 落库 symbol 现为底层交易对 BNBUSDT（LD 前缀已剥，活期与现货合并为同一底层）；
        // name 同步剥前缀为 BNB。取价键仍是 BNBUSDT，按底层价预填
        assertEquals("BNBUSDT", asset.symbol)
        assertEquals("BNB", asset.name)
        assertEquals(600.0, asset.currentPrice!!, 1e-9)
        assertEquals(1200.0, asset.totalValue, 1e-9)
    }

    @Test
    fun LD壳与现货合并成同一底层行_数量求和() = runBlocking {
        // 活期理财壳（LDBNB）与现货 BNB 是同一底层资产的两个视图，现在合并成一行：
        // 数量 = 现货 1.0 + 活期 2.0 = 3.0，symbol 统一为底层交易对 BNBUSDT（不再有 LD 裸码）
        val preview = service.buildPreview(
            balances = listOf(balance("LDBNB", free = 2.0), balance("BNB", free = 1.0)),
            existingAssets = emptyList()
        )
        assertEquals(1, preview.items.size)
        assertEquals("BNBUSDT", preview.items[0].symbol)
        assertEquals(3.0, preview.items[0].quantity, 1e-9)
    }

    @Test
    fun 合并后落库symbol与name均不含LD前缀() = runBlocking {
        // LDBNB 活期壳与 BNB 现货合并后，预览的 symbol 应是底层交易对 BNBUSDT、name 为 BNB，
        // 不再出现 LD 裸码
        val preview = service.buildPreview(
            balances = listOf(balance("LDBNB", free = 2.0), balance("BNB", free = 1.0)),
            existingAssets = emptyList()
        )
        val item = preview.items.single()
        assertEquals("BNBUSDT", item.symbol)
        assertEquals("BNB", item.name)
    }

    @Test
    fun 白名单外稳定币_PYUSD_按1美元估_不再漏兜底() {
        // P2 修复：BINANCE_STABLECOINS 增补 PYUSD 等，查价键为 null → 按定义价 1.0 计，
        // 否则退化成裸码 PYUSD 去查价 → 查不到 → 市值显 0 / 价格待更新
        assertEquals(1.0, referencePriceForImport("PYUSD", emptyMap())!!, 1e-9)
        assertEquals(1.0, referencePriceForImport("pyusd", emptyMap())!!, 1e-9)
        // 100 PYUSD × 1.0 × 7.25(USD 汇率) = 725 元
        assertEquals(725.0, estimatedValueCny("PYUSD", 100.0) { null }!!, 1e-6)
    }

    @Test
    fun 命名规律兜底_白名单外USD稳定币按1美元估() {
        // Dim3 健壮性：白名单没来得及收的新稳定币（假设 NEWUSD），按「以 USD 收尾」的
        // 命名规律兜底成 1.0，不再退化成裸码查价 → 查不到 → 市值 0 / 价格待更新
        assertEquals(1.0, referencePriceForImport("NEWUSD", emptyMap())!!, 1e-9)
        assertEquals(725.0, estimatedValueCny("NEWUSD", 100.0) { null }!!, 1e-6)
        // 普通币不命中兜底：仍是查价路径，查不到返回 null（绝不猜成 1.0）
        assertEquals(null, referencePriceForImport("NEWCOIN", emptyMap()))
    }

    @Test
    fun isLikelyStablecoin_白名单与命名规律都识别() {
        // 白名单命中
        assertTrue(BinanceAPI.isLikelyStablecoin("USDT"))
        assertTrue(BinanceAPI.isLikelyStablecoin("PYUSD"))
        assertTrue(BinanceAPI.isLikelyStablecoin("USDG"))
        // 命名规律（小写也识别）
        assertTrue(BinanceAPI.isLikelyStablecoin("newusd"))
        // 非稳定币不命中：真实现货、理财壳走各自查价路径
        assertFalse(BinanceAPI.isLikelyStablecoin("BTC"))
        assertFalse(BinanceAPI.isLikelyStablecoin("NEWCOIN"))
        assertFalse(BinanceAPI.isLikelyStablecoin("LDBNB"))
        assertFalse(BinanceAPI.isLikelyStablecoin("LDO"))
    }

    @Test
    fun 覆盖时同样刷新现价() = runBlocking {
        val existing = cryptoAsset(7L, "BTCUSDT", balance = 0.5)
        val priceSlot = slot<Double>()
        coEvery { repo.updatePriceById(7L, capture(priceSlot)) } returns Unit

        val preview = service.buildPreview(
            balances = listOf(balance("BTC", free = 0.8)),
            existingAssets = listOf(existing)
        )
        service.commit(preview, account = "币安", prices = mapOf("BTCUSDT" to 67000.0))

        assertEquals(67000.0, priceSlot.captured, 1e-9)
    }

    @Test
    fun 查不到价不编造_留空等行情同步() = runBlocking {
        val captured = slot<List<Asset>>()
        coEvery { repo.insertAssets(capture(captured)) } returns Unit

        val preview = service.buildPreview(
            balances = listOf(balance("NEWCOIN", free = 1000.0)),
            existingAssets = emptyList()
        )
        // 取价失败降级为空 map：绝不写 0 以外的假数据，也不让导入失败
        service.commit(preview, account = "币安", prices = emptyMap())

        val asset = captured.captured.single()
        assertEquals(null, asset.currentPrice)
        assertEquals(0.0, asset.purchasePrice, 1e-9)
    }

    @Test
    fun 稳定币按1美元预填() = runBlocking {
        val captured = slot<List<Asset>>()
        coEvery { repo.insertAssets(capture(captured)) } returns Unit

        val preview = service.buildPreview(
            balances = listOf(balance("USDT", free = 100.0)),
            existingAssets = emptyList()
        )
        // 稳定币没有交易对可查但锚定 1 美元——不预填的话它的市值在同步前是 0
        service.commit(preview, account = "币安", prices = emptyMap())

        val asset = captured.captured.single()
        assertEquals(1.0, asset.currentPrice!!, 1e-9)
        assertEquals(100.0, asset.totalValue, 1e-9)
    }

    @Test
    fun 预填价拒绝非正数_按查不到价处理() {
        // getPrices 理论上只回正价，这里防御性钉住：0 / 负 / NaN 一律当查不到价
        assertEquals(null, referencePriceForImport("BTC", mapOf("BTCUSDT" to 0.0)))
        assertEquals(null, referencePriceForImport("BTC", mapOf("BTCUSDT" to -1.0)))
        assertEquals(null, referencePriceForImport("BTC", mapOf("BTCUSDT" to Double.NaN)))
        assertEquals(67000.0, referencePriceForImport("BTC", mapOf("BTCUSDT" to 67000.0))!!, 1e-9)
        // LD 走底层键；LDO 是真实现货走自己的交易对；LDUSDT 底层是稳定币 → 按 1.0 美元计
        // （修复前这里返回 null，导致落库 currentPrice 留空→市值恒 0，即「USDT 价格默认为 0」）
        assertEquals(600.0, referencePriceForImport("LDBNB", mapOf("BNBUSDT" to 600.0))!!, 1e-9)
        assertEquals(2.5, referencePriceForImport("LDO", mapOf("LDOUSDT" to 2.5))!!, 1e-9)
        assertEquals(1.0, referencePriceForImport("LDUSDT", emptyMap())!!, 1e-9)
        // 稳定币没有键也是 1.0（定义价，与行情同步同口径）
        assertEquals(1.0, referencePriceForImport("USDT", emptyMap())!!, 1e-9)
        // 冷门币查不到 → null
        assertEquals(null, referencePriceForImport("NEWCOIN", emptyMap()))
    }

    // ---------- 负余额（借币/欠币）必须留下 ----------

    @Test
    fun 负余额不被dust过滤丢掉() = runBlocking {
        // 借币在接口里就是 free+locked 为负。丢掉等于「只记资产不记负债」→ 净资产虚高。
        val preview = service.buildPreview(
            balances = listOf(
                balance("USDT", free = -30.0),   // 欠 30 USDT
                balance("BTC", free = 0.5)       // 正常持仓
            ),
            existingAssets = emptyList()
        )
        val bySymbol = preview.items.associateBy { it.symbol }
        assertEquals(-30.0, bySymbol["USDT"]!!.quantity, 1e-9)
        assertEquals(0.5, bySymbol["BTCUSDT"]!!.quantity, 1e-9)
    }

    @Test
    fun 同代码的负债与持仓合并为净额() = runBlocking {
        // 持有 100、欠 30 → 净 70（币安自己的净额口径），而不是 130 或 100
        val preview = service.buildPreview(
            balances = listOf(
                balance("USDT", free = 100.0),
                balance("USDT", free = -30.0)
            ),
            existingAssets = emptyList()
        )
        assertEquals(1, preview.items.size)
        assertEquals(70.0, preview.items[0].quantity, 1e-9)
    }

    @Test
    fun 借币负债带标记后预览独立成行_不与现货抵消() = runBlocking {
        // 关键回归：借币负债若不带标记会和现货 USDT 合并成净 91.7（用户看不到负债项，
        // 只会看到被抵消的净数字）。带 LOAN_DEBT 后映射成 USDT#loan 独立 symbol，
        // 与现货 USDT 142.52 各成一行、不再抵消——核对页能直接看到「借币负债 -50.80033811」。
        // 若有人把 kind 丢掉（退回纯负余额），align 又会按 symbol 合并抵消，正是本 bug。
        val merged = mergeEarnIntoBalances(
            balances = listOf(balance("USDT", free = 142.52)),
            earn = emptyList()
        ) + listOf(
            BinanceBalance(
                asset = "USDT",
                free = -50.80033811,
                locked = 0.0,
                kind = BinanceBalance.Kind.LOAN_DEBT
            )
        )

        val preview = service.buildPreview(merged, existingAssets = emptyList())
        val bySymbol = preview.items.associateBy { it.symbol }
        assertEquals(2, preview.items.size)
        assertEquals(142.52, bySymbol["USDT"]!!.quantity, 1e-9)
        assertEquals(-50.80033811, bySymbol["USDT#loan"]!!.quantity, 1e-9)
    }

    @Test
    fun 借币抵押与负债都带标记_预览各自独立成行() = runBlocking {
        // 抵押 0.5 BTC 借 50.80033811 USDT：预览里三者独立成行——
        // USDT 现货 142.52、USDT#loan 负债 -50.8、BTCUSDT#collateral 抵押 0.5，
        // 互相不抵消（用户能分别看到资产、负债、抵押，而非被并成净数字）。
        // 落库时 #loan / #collateral 后缀被 stripLoanSuffix 还原成真实交易对，
        // 负债与现货 USDT 仍按币安净额口径合并（净资产 = 资产 − 欠币）。
        val merged = mergeEarnIntoBalances(
            balances = listOf(balance("USDT", free = 142.52)),
            earn = emptyList()
        ) + listOf(
            BinanceBalance(
                asset = "USDT",
                free = -50.80033811,
                locked = 0.0,
                kind = BinanceBalance.Kind.LOAN_DEBT
            ),
            BinanceBalance(
                asset = "BTC",
                free = 0.0,
                locked = 0.5,
                kind = BinanceBalance.Kind.LOAN_COLLATERAL
            )  // 抵押资产（锁定态）
        )
        val preview = service.buildPreview(merged, existingAssets = emptyList())
        val bySymbol = preview.items.associateBy { it.symbol }
        assertEquals(3, preview.items.size)
        assertEquals(142.52, bySymbol["USDT"]!!.quantity, 1e-9)
        assertEquals(-50.80033811, bySymbol["USDT#loan"]!!.quantity, 1e-9)
        assertEquals(0.5, bySymbol["BTCUSDT#collateral"]!!.quantity, 1e-9)

        // 落库 symbol 还原：负债 / 抵押项都回到真实交易对，与现货合并、净值正确
        assertEquals("USDT", stripLoanSuffix("USDT#loan"))
        assertEquals("BTCUSDT", stripLoanSuffix("BTCUSDT#collateral"))
    }

    @Test
    fun 负余额commit落成数量为负的加密货币资产_不再崩溃() = runBlocking {
        // 端到端回归：纯负债（没有对应持仓的负余额）按设计落成一条数量为负的 CRYPTO 资产，
        // 参与净值计算自动扣减。修复前 Asset.init 的 require(balance >= 0) 会让 commit
        // 在构造 Asset 时抛 IllegalArgumentException，导入任何含借币的钱包直接崩溃；
        // 且 Room 每次读库也走构造器，负余额一旦写入后每次读取都会崩。
        val captured = slot<List<Asset>>()
        coEvery { repo.insertAssets(capture(captured)) } returns Unit

        val preview = service.buildPreview(
            balances = listOf(balance("USDT", free = -30.0)),
            existingAssets = emptyList()
        )
        assertEquals(-30.0, preview.items.single().quantity, 1e-9)

        service.commit(preview, account = "币安", prices = emptyMap())

        val asset = captured.captured.single()
        assertEquals(AssetType.CRYPTO, asset.type)
        assertEquals(-30.0, asset.balance, 1e-9)
        // 稳定币参考价按 1.0 美元预填，故总市值 = -30 美元（负，自动扣减净值）
        assertEquals(1.0, asset.currentPrice!!, 1e-9)
        assertEquals(-30.0, asset.totalValue, 1e-9)
    }

    // ---------- 理财持仓合并（现货+活期取较大值+定期直接相加，既不重复也不漏） ----------

    private fun earn(asset: String, amount: Double, locked: Boolean = false) =
        com.example.stockdiary.network.BinanceEarnPosition(
            asset = asset,
            amount = amount,
            locked = locked
        )

    @Test
    fun 理财为空时原样返回() {
        val balances = listOf(balance("BTC", free = 0.5))
        assertEquals(balances, mergeEarnIntoBalances(balances, emptyList()))
    }

    @Test
    fun 理财已在账户里时不会重复计() {
        // 活期理财以 LDUSDC 壳形式落在账户里（43.46），simple-earn 接口也报 43.46 →
        // 二者取较大值仍是 43.46，绝不能相加成 86.92（那等于把同一笔钱记两遍）
        val merged = mergeEarnIntoBalances(
            balances = listOf(balance("LDUSDC", free = 43.46)),
            earn = listOf(earn("USDC", 43.46))
        )
        assertEquals(1, merged.size)
        assertEquals(43.46, merged[0].total, 1e-9)
    }

    @Test
    fun 仅定期锁仓_现货无此笔_不再漏算() {
        // 真实场景：账户只有 USDT 现货 57.0，另有 34.5 在 Simple Earn 定期锁仓
        // （账户余额里没有、只在 simple-earn 接口返回）。旧 max(账户, 理财全量) 会取 57.0
        // 把定期漏掉；现在定期是独立金库直接相加 → 57.0 + 34.5 = 91.5
        val merged = mergeEarnIntoBalances(
            balances = listOf(balance("USDT", free = 57.0)),
            earn = listOf(earn("USDT", 34.5, locked = true))
        )
        assertEquals(1, merged.size)
        assertEquals(91.5, merged[0].total, 1e-9)
        assertTrue(merged[0].isEarnLocked)
    }

    @Test
    fun 现货只有一部分时用理财数量补齐() {
        // 现货钱包与活期理财是互不重叠的两间钱包：现货 57.4 与活期理财 91.75 各自独立，
        // 求和 = 149.15（而非取较大值 91.75，那样会把 57.4 现货整块漏掉）。
        val merged = mergeEarnIntoBalances(
            balances = listOf(balance("USDT", free = 57.4)),
            earn = listOf(earn("USDT", 91.75))
        )
        assertEquals(149.15, merged[0].total, 1e-9)
    }

    @Test
    fun 理财独有的资产被加进来() {
        // 现货里根本没有这个资产（纯理财持仓）
        val merged = mergeEarnIntoBalances(
            balances = listOf(balance("BTC", free = 0.5)),
            earn = listOf(earn("PAXG", 0.002474))
        )
        assertEquals(2, merged.size)
        assertEquals(0.002474, merged.first { it.asset == "PAXG" }.total, 1e-9)
    }

    @Test
    fun 同一资产的活期与定期先合计再比较() {
        // 现货 / 活期 / 定期是三间互不重叠的钱包：现货 5 + 活期 10 + 定期 30 = 45，
        // 三者独立求和（活期壳与理财接口同笔取 max 防重复，但现货不并入该 max、不被吞掉）。
        val merged = mergeEarnIntoBalances(
            balances = listOf(balance("USDT", free = 5.0)),
            earn = listOf(earn("USDT", 10.0), earn("USDT", 30.0, locked = true))
        )
        assertEquals(45.0, merged[0].total, 1e-9)
    }

    // ---------- 理财壳（LD 前缀）与底层币必须匹配得上 ----------

    @Test
    fun 理财壳用底层币的理财总量补齐() {
        // 实测账户：现货接口只给 LDUSDT 124.3460405（活期壳），
        // 对账单/理财接口的 USDT 总量是 141.023539（活期 + 定期）→ 壳必须补到 141.02
        val merged = mergeEarnIntoBalances(
            balances = listOf(balance("LDUSDT", free = 124.3460405)),
            earn = listOf(earn("USDT", 141.023539))
        )
        assertEquals(1, merged.size)
        assertEquals("LDUSDT", merged[0].asset)
        assertEquals(141.023539, merged[0].total, 1e-9)
    }

    @Test
    fun 理财壳已存在时不再重复插入底层币() {
        // 壳与底层归一后是同一条，绝不能一边保留 LDUSDT 124.35、一边又插一行 USDT 141.02
        val merged = mergeEarnIntoBalances(
            balances = listOf(balance("LDPAXG", free = 0.00007908)),
            earn = listOf(earn("PAXG", 0.002474))
        )
        assertEquals(1, merged.size)
        assertEquals("LDPAXG", merged[0].asset)
        assertEquals(0.002474, merged[0].total, 1e-12)
    }

    @Test
    fun 同一底层资产的现货与理财壳折叠成一行_其余归零() {
        // 旧口径「只抬高承载行、其余行原样保留」会让同一个币在列表里留两行且数值错配
        // （用户实测：USDCUSDT 43.56 + LDUSDC 0.0043，而官方只有 USDC 43.56723483 一条）。
        // 现在整组折叠成一行，被折掉的行归零，由 buildPreview 把库里对应的旧资产清零。
        val merged = mergeEarnIntoBalances(
            balances = listOf(
                balance("LDPAXG", free = 0.00007908),
                balance("PAXG", free = 0.0005)
            ),
            earn = listOf(earn("PAXG", 0.002474))
        )
        // 折叠后只剩一行有钱：数量 = 现货 0.0005 + max(账户活期壳 0.00007908, 理财活期 0.002474)
        assertEquals(0.002974, merged.single { it.total != 0.0 }.total, 1e-12)
        // 另一行必须归零（它是「已并入主行」的标记）
        assertEquals(0.0, merged.first { it.asset == "LDPAXG" }.total, 1e-12)
    }

    @Test
    fun LDO不是理财壳_按原资产名匹配() {
        // Lido DAO 的现货代号是 LDO，不能被当成「LD + O」的理财壳剥掉前缀；
        // 账户里的 LDO 是纯现货（没有 LD 壳），earn 也不会返回它，落库仍为裸 LDO、不被误并
        val merged = mergeEarnIntoBalances(
            balances = listOf(balance("LDO", free = 10.0)),
            earn = emptyList()
        )
        assertEquals(1, merged.size)
        assertEquals("LDO", merged[0].asset)
        assertEquals(10.0, merged[0].total, 1e-9)
    }

    // ---------- 活期/定期区分（isEarnLocked）必须随合并透传 ----------

    @Test
    fun 定期理财持仓把承载行标记为锁仓() {
        // 定期(locked=true) earn → 合并后的 LD 壳承载行 isEarnLocked 应为 true；
        // 活期壳 124.3460405 与定期锁仓 141.023539 是独立金库，求和 = 265.3695795（不可漏锁仓）
        val merged = mergeEarnIntoBalances(
            balances = listOf(balance("LDUSDT", free = 124.3460405)),
            earn = listOf(earn("USDT", 141.023539, locked = true))
        )
        assertEquals(1, merged.size)
        assertEquals("LDUSDT", merged[0].asset)
        assertEquals(265.3695795, merged[0].total, 1e-9)
        assertTrue("定期持仓应标记 isEarnLocked=true", merged[0].isEarnLocked)
    }

    @Test
    fun 活期理财持仓承载行标记为活期() {
        // 活期(locked=false) earn → 合并后的承载行 isEarnLocked 应为 false（不是锁仓）
        val merged = mergeEarnIntoBalances(
            balances = listOf(balance("LDUSDT", free = 124.3460405)),
            earn = listOf(earn("USDT", 141.023539, locked = false))
        )
        assertEquals(1, merged.size)
        assertFalse("活期持仓应保持 isEarnLocked=false", merged[0].isEarnLocked)
    }

    @Test
    fun 同资产活期与定期并存时标记为锁仓() {
        // 现货 5 + 活期 10 + 定期 30：三间钱包独立求和 = 45（不可漏定期），承载行标 true
        val merged = mergeEarnIntoBalances(
            balances = listOf(balance("USDT", free = 5.0)),
            earn = listOf(earn("USDT", 10.0), earn("USDT", 30.0, locked = true))
        )
        assertEquals(45.0, merged[0].total, 1e-9)
        assertTrue("含定期持仓应标记 isEarnLocked=true", merged[0].isEarnLocked)
    }

    @Test
    fun 纯现货无理财时保持默认未锁仓() {
        // 没有 earn 持仓的行不应被误标成锁仓
        val merged = mergeEarnIntoBalances(
            balances = listOf(balance("BTC", free = 0.5), balance("LDUSDT", free = 1.0)),
            earn = emptyList()
        )
        assertFalse(merged.first { it.asset == "BTC" }.isEarnLocked)
        assertFalse(merged.first { it.asset == "LDUSDT" }.isEarnLocked)
    }

    // ---------- 用户实测对账：数量必须和币安逐条一致，且 NPV 口径不被打破 ----------

    @Test
    fun 同一底层资产的现货与理财壳不再拆成两条() {
        // 用户实测：App 里出现 USDCUSDT 43.56238 与 LDUSDC 0.00430459 两行，
        // 而币安官方 Simple Earn 只有 USDC 43.56723483 一条（用户明确「我只有理财」）。
        // 分组折叠后：现货 USDC 43.56238 与活期壳 LDUSDC 0.00430459 合并成一行，
        // 数量 = 现货 + max(账户活期壳, 理财活期) = 43.56238 + 0.00430459 = 43.56668459。
        // （earn 的活期口径须是真实理财量 0.00430459，而非把 USDC 全部持仓当理财重算）
        val merged = mergeEarnIntoBalances(
            balances = listOf(
                balance("USDC", free = 43.56238),
                balance("LDUSDC", free = 0.00430459)
            ),
            earn = listOf(earn("USDC", 0.00430459))
        )
        assertEquals(1, merged.count { it.total != 0.0 })
        // 承载行是持仓量更大的现货行
        assertEquals("USDC", merged.first { it.total != 0.0 }.asset)
        assertEquals(43.56668459, merged.first { it.total != 0.0 }.total, 1e-9)
        assertEquals(0.0, merged.first { it.asset == "LDUSDC" }.total, 1e-12)
    }

    @Test
    fun 现货余额为空时仍导入理财持仓() {
        // /account 的 balances 为空、Simple Earn 只有定期/锁仓时，旧实现直接
        // return balances，整块真实资产被静默丢掉。合并必须把 earn 独有资产补进来。
        val merged = mergeEarnIntoBalances(
            balances = emptyList(),
            earn = listOf(
                earn("USDC", 43.56),
                earn("USDC", 10.0, locked = true)
            )
        )
        assertEquals(1, merged.size)
        assertEquals(53.56, merged.single().total, 1e-9)
        assertTrue("有定期持仓时应带锁仓标记", merged.single().isEarnLocked)
    }

    @Test
    fun 借币负债不再被现货抵消_净值仍然正确() = runBlocking {
        // 用户实测：官方 USDT 142.0590224，其中 17.4775654 是借来的。
        // 旧实现落成 124.58（把欠币抵消掉了，用户核对时对不上官方）。现在两者分列：
        // 主行与官方一致、欠币单独成行； summed 起来仍等于真实净资产，绝不能两边都不减。
        val merged = mergeEarnIntoBalances(
            balances = listOf(balance("LDUSDT", free = 124.581457)),
            earn = listOf(earn("USDT", 142.0590224))
        ) + listOf(
            BinanceBalance(
                asset = "USDT",
                free = -17.4775654,
                locked = 0.0,
                kind = BinanceBalance.Kind.LOAN_DEBT
            )
        )
        val preview = service.buildPreview(merged, existingAssets = emptyList())
        val bySymbol = preview.items.associateBy { it.symbol }
        assertEquals(142.0590224, bySymbol["USDT"]!!.quantity, 1e-9)
        assertEquals(-17.4775654, bySymbol["USDT#loan"]!!.quantity, 1e-9)
        // 核心不变量：分列 ≠ 虚增，净资产仍须等于净额口径 124.581457
        assertEquals(124.581457, preview.items.sumOf { it.quantity }, 1e-6)
    }

    @Test
    fun 重复导入不会每导一次多一条负债() = runBlocking {
        // 负债不再剥后缀落库，symbol 是稳定唯一键 USDT#loan：
        // 第二次导入应命中上一次写进去的那行（UPDATE/UNCHANGED），而不是再插一条负债。
        val loanRow = BinanceBalance(
            asset = "USDT",
            free = -17.4775654,
            locked = 0.0,
            kind = BinanceBalance.Kind.LOAN_DEBT
        )
        val first = service.buildPreview(listOf(loanRow), existingAssets = emptyList())
        assertEquals(BinanceImportService.ItemStatus.NEW, first.items.single().status)

        val stored = cryptoAsset(id = 1, symbol = "USDT#loan", balance = -17.4775654)
        val second = service.buildPreview(listOf(loanRow), existingAssets = listOf(stored))
        assertEquals(
            BinanceImportService.ItemStatus.UNCHANGED,
            second.items.single().status
        )
    }

    @Test
    fun 库内同币种多账户_合计相等判未变_合计不等判冲突不覆盖第一条() = runBlocking {
        // P2-07 回归：库里同一币种有两条（分属两账户）时，旧口径 multiAccountConflict=false
        // 会按「API 总量 ↦ 第一条」判 UPDATE，总持仓变成 新总量 + 旧第二条（虚增）。
        val btc = balance("BTC", free = 3.0)
        val split = listOf(
            cryptoAsset(id = 1, symbol = "BTCUSDT", balance = 1.0, account = "账户A"),
            cryptoAsset(id = 2, symbol = "BTCUSDT", balance = 2.0, account = "账户B")
        )
        val unchanged = service.buildPreview(listOf(btc), existingAssets = split)
        assertEquals(
            "合计 3.0 与币安一致 → 未变，一条都不动",
            BinanceImportService.ItemStatus.UNCHANGED,
            unchanged.items.single().status
        )

        val mismatch = split + listOf(
            cryptoAsset(id = 3, symbol = "BTCUSDT", balance = 1.0, account = "账户C")
        )
        val conflict = service.buildPreview(listOf(btc), existingAssets = mismatch)
        assertEquals(
            "合计 4.0 与币安 3.0 对不上 → 冲突（不动任何一条，绝不把总量覆盖进第一条）",
            BinanceImportService.ItemStatus.CONFLICT,
            conflict.items.single().status
        )
        assertEquals(listOf("BTCUSDT"), conflict.conflictItems.map { it.symbol })
        assertEquals("冲突项不得计入待落库条数", 0, conflict.pendingCount)
    }

    @Test
    fun 老口径落库的负债行被认领_不会与新版并存() = runBlocking {
        // 升级前负债按剥掉后缀的交易对落库（symbol=USDT、余额为负）。升级后 key 变成
        // USDT#loan，若不认领旧行就会新增一条，同一笔欠款记两遍。
        val loanRow = BinanceBalance(
            asset = "USDT",
            free = -17.4775654,
            locked = 0.0,
            kind = BinanceBalance.Kind.LOAN_DEBT
        )
        val legacy = cryptoAsset(id = 1, symbol = "USDT", balance = -17.4775654)
        val preview = service.buildPreview(listOf(loanRow), existingAssets = listOf(legacy))
        val item = preview.items.single()
        assertEquals(1L, item.existing!!.id)
        // 认领后走 UPDATE（值变了）或 UNCHANGED（值没变），绝不应该是 NEW
        assertFalse(
            "老负债行应被认领为 UPDATE，而不是新增一条",
            item.status == BinanceImportService.ItemStatus.NEW
        )
    }

    @Test
    fun 被折叠的零数量行不会混进预览() = runBlocking {
        // 现货 USDC 43.56238 与活期壳 LDUSDC 0.00430459 折叠成一行：数量 = 现货 + 活期壳
        // （壳即理财活期口径，与 simple-earn 接口一致）= 43.56668459。被折掉的 LDUSDC 0 行
        // 会被 dust 过滤挡掉，预览里只剩一条有数量的行。
        val merged = mergeEarnIntoBalances(
            balances = listOf(
                balance("USDC", free = 43.56238),
                balance("LDUSDC", free = 0.00430459)
            ),
            earn = listOf(earn("USDC", 0.00430459))
        )
        val preview = service.buildPreview(merged, existingAssets = emptyList())
        assertEquals(1, preview.items.size)
        assertEquals(43.56668459, preview.items.single().quantity, 1e-9)
    }

    /**
     * 借币负债行**绝不能**被当成「被折叠的旧行」清零。
     *
     * 真机组合：同一个 USDT 在币安被拆成现货行与活期壳行（会被折叠成一条、其余归零），
     * 同时用户还有一笔 USDT 借币负债、一笔 USDC 抵押。归组键会先剥掉 `#loan`/`#collateral`
     * 后缀，负债行与现货 USDT 因此同键 —— 一旦被折叠判定命中，负债行会被写成 0：
     * 净资产凭空虚高 50.8 USDT（欠币安的钱凭空消失）、抵押资产凭空少 43.57 USDC。
     *
     * ⚠️ 2026-11-01 更新：本用例原来断言「现货行 id=1 应被清零」——那**正是**真机 P0 的
     * 症状（commit 先把 USDT 主行写成 142.08、再被同一 id 的清零行写成 0，用户看到数量变 0，
     * 下次预览满屏「覆盖 0 → X」）。主行是本次导入的权威数据，绝不能被清零，
     * 因此这里改为断言清零名单为空，同时仍然钉住「负债/抵押行一动都不动」。
     */
    @Test
    fun 借币负债行不被当成被折叠的旧行清零() = runBlocking {
        val merged = mergeEarnIntoBalances(
            balances = listOf(
                balance("USDT", free = 0.0),
                balance("LDUSDT", free = 124.59510564),
                balance("USDC", free = 0.0),
                balance("LDUSDC", free = 0.0)
            ),
            earn = listOf(earn("USDT", 142.08565983), earn("USDC", 43.57300526))
        ) + listOf(
            BinanceBalance(
                asset = "USDT",
                free = -50.80033811,
                locked = 0.0,
                kind = BinanceBalance.Kind.LOAN_DEBT
            ),
            BinanceBalance(
                asset = "USDC",
                free = 0.0,
                locked = 43.56582541,
                kind = BinanceBalance.Kind.LOAN_COLLATERAL
            )
        )
        val spot = cryptoAsset(id = 1, symbol = "USDT", balance = 124.59510564)
        val debt = cryptoAsset(id = 2, symbol = "USDT#loan", balance = -50.80033811)
        val collateral = cryptoAsset(id = 3, symbol = "USDCUSDT#collateral", balance = 43.56582541)
        val preview = service.buildPreview(merged, existingAssets = listOf(spot, debt, collateral))

        assertEquals(
            "负债/抵押行必须留下；现货 USDT 主行是本次导入的权威数据，同样不得清零",
            emptyList<Long>(),
            preview.supersededAssets.map { it.id }
        )

        service.commit(preview, account = "币安", prices = emptyMap())
        // 负债/抵押行数量没变 → UNCHANGED 跳过，绝不能被写成 0
        coVerify(exactly = 0) { repo.updateBalance(2L, any()) }
        coVerify(exactly = 0) { repo.updateBalance(3L, any()) }
        // 主行数量必须被写成币安实际数量（而不是 0）——这正是 P0 的核心不变量
        coVerify(exactly = 1) { repo.updateBalance(1L, 142.08565983) }
        coVerify(exactly = 0) { repo.updateBalance(1L, 0.0) }
    }

    /**
     * 真机 P0 端到端回归：现货 + 活期理财壳折叠成一行时，上一轮写进库里的主行**不得被清零**。
     *
     * 故障现象（诊断日志 2026-11-01）：连续两次导入都是「共 145 条，新增 0，覆盖 136，未变 9」，
     * 两次完全一致；资产数量变 0，下次预览满屏「覆盖 0 → 0.00000299」。
     * 根因：折叠行剥掉 LD 前缀后与主行同 symbol，`findSupersededAssets` 把主行也当成旧行，
     * commit 于是「先写对、再清零」。
     */
    @Test
    fun 折叠后主行不被清零_数量按币安实际写入() = runBlocking {
        // 币安真实形状：现货 BNB 0.0006 + 活期理财壳 LDBNB，折叠成 BNBUSDT 一行
        val merged = mergeEarnIntoBalances(
            balances = listOf(
                balance("BNB", free = 0.0006),
                balance("LDBNB", free = 0.0)
            ),
            earn = emptyList()
        )
        // 上一轮导入写进库的主行（数量已是「被清零后」的 0，正是用户看到的现象）
        val mainRow = cryptoAsset(id = 11, symbol = "BNBUSDT", balance = 0.0)
        val preview = service.buildPreview(merged, existingAssets = listOf(mainRow))

        assertTrue(
            "主行 BNBUSDT 本次要落库，绝不能进清零名单",
            preview.supersededAssets.none { it.id == 11L }
        )
        assertEquals("BNBUSDT", preview.items.single().symbol)
        assertEquals(0.0006, preview.items.single().quantity, 1e-12)

        service.commit(preview, account = "币安", prices = emptyMap())
        // 唯一一次写入就是币安实际数量；绝不能出现同一 id 的 0 写入
        coVerify(exactly = 1) { repo.updateBalance(11L, 0.0006) }
        coVerify(exactly = 0) { repo.updateBalance(11L, 0.0) }
    }

    /**
     * 落库顺序契约：**清零行在前、主行在后**。
     *
     * `SnapshotAlignment.commit` 是按 rows 顺序逐行 `updateBalance`，同一个 id 出现两次
     * 就是「后写覆盖前写」。正常情况下同一个 id 不会同时出现在 `supersededAssets` 与
     * `items` 里（`findSupersededAssets` 已排除 importedSymbols），所以顺序是**最后一道
     * 防线**，没有任何真实数据能走到它——只能手工构造 Preview 来钉。
     *
     * 为什么值得钉：真机 P0 就是顺序错的后果（items 在先 → 写成 0）。这条用例把
     * 「新鲜数量最后落库」变成一条可执行的不变量，而不是注释里的承诺。
     */
    @Test
    fun 同一行既在清零名单又是主行时_主行数量最后落库() = runBlocking {
        // 旧壳余额给成非 0（这里 1.0）：buildZeroRows 只跳过 balance≈0 的「已被上一轮清零」壳，
        // 这条刻意造的、仍持有余额的壳必须照常进清零行，才能继续钉住「清空行先写、主行后写」的顺序契约。
        val row = cryptoAsset(id = 99L, symbol = "BNBUSDT", balance = 1.0)
        // 按调用顺序记下每次写入的数量，用来断言「谁覆盖了谁」
        val writes = mutableListOf<Double>()
        coEvery { repo.updateBalance(99L, any()) } coAnswers {
            writes.add(secondArg())
        }

        val preview = BinanceImportService.Preview(
            items = listOf(
                BinanceImportService.PreviewItem(
                    symbol = "BNBUSDT",
                    name = "BNB",
                    quantity = 0.0006,
                    existing = row,
                    status = BinanceImportService.ItemStatus.UPDATE
                )
            ),
            supersededAssets = listOf(row)
        )

        service.commit(preview, account = "币安", prices = emptyMap())

        assertEquals(
            "清零行必须先写、主行后写：最终落库值必须是币安实际数量，不能是 0",
            listOf(0.0, 0.0006),
            writes
        )
    }

    /**
     * 端到端「连续两次导入」收敛性：第二轮必须判为**未变**。
     *
     * 真机症状是「连续两次导入都是覆盖 136、未变 9，两次一模一样」——因为第一轮写进去的
     * 数量被同一轮的清零行覆盖成 0，第二轮看起来「每条都变了」。
     *
     * 这里用一个有状态的假仓库（记住上一轮实际写进去的值）把两轮串起来跑：第一轮落库
     * → 把落库结果当作第二轮的库内状态 → 第二轮必须是 UNCHANGED、且无待落库项。
     * 只要「写对再清零」复发，第二轮立刻重新变成 UPDATE，这条用例就会红。
     */
    @Test
    fun 连续两次导入时第二轮判为未变_不再满屏覆盖() = runBlocking {
        val store = mutableMapOf<Long, Double>(1L to 0.0)
        coEvery { repo.updateBalance(any(), any()) } coAnswers {
            store[firstArg<Long>()] = secondArg()
        }

        val merged = mergeEarnIntoBalances(
            balances = listOf(balance("BNB", free = 0.0006), balance("LDBNB", free = 0.0)),
            earn = emptyList()
        )

        // 第一轮：库里是「上一轮被清零后的 0」，正是用户真机的起点
        val round1 = service.buildPreview(merged, existingAssets = listOf(cryptoAsset(1L, "BNBUSDT", 0.0)))
        service.commit(round1, account = "币安", prices = emptyMap())
        assertEquals(
            "第一轮必须把币安实际数量写进库（而不是写 0）",
            0.0006,
            store.getValue(1L),
            1e-12
        )

        // 第二轮：库里已是上一轮写入的值
        val round2 = service.buildPreview(
            merged,
            existingAssets = listOf(cryptoAsset(1L, "BNBUSDT", store.getValue(1L)))
        )
        assertEquals(
            "第二轮应判为未变（收敛），不该再「覆盖」一次",
            BinanceImportService.ItemStatus.UNCHANGED,
            round2.items.single().status
        )
        assertEquals("第二轮不该有任何待落库项", 0, round2.pendingCount)
        assertTrue(
            "第二轮同样不得把主行清零",
            round2.supersededAssets.none { it.id == 1L }
        )
    }

    @Test
    fun 折叠后的旧行在库里被清零() = runBlocking {
        // 合并只改承载行的数量不足以让用户少看到一行：库里的旧 LDUSDC 必须被清零，
        // 否则同一个币仍是两行、同一笔钱被算两遍。
        val merged = mergeEarnIntoBalances(
            balances = listOf(
                balance("USDC", free = 43.56238),
                balance("LDUSDC", free = 0.00430459)
            ),
            earn = listOf(earn("USDC", 0.00430459))
        )
        val staleRow = cryptoAsset(id = 7, symbol = "LDUSDC", balance = 0.00430459)
        val preview = service.buildPreview(merged, existingAssets = listOf(staleRow))

        assertEquals(listOf(staleRow), preview.supersededAssets)

        service.commit(preview, account = "币安", prices = emptyMap())
        // 旧行被更新成 0：既少一行，也不重复计钱
        coVerify { repo.updateBalance(7L, 0.0) }
    }

    // ---------- 多页结果在导入侧汇总（network 层分页用例的导入侧对位） ----------

    /**
     * network 层 `BinanceAccountAPITest` 已钉住「活期理财持仓 > 单页上限时翻页拉全」，
     * 但那 6 个分页用例都停在解析层，导入侧从未验证「多页拼起来的全量 earn 列表」会被
     * 完整汇总。这里模拟第 1 页满 100 行 + 第 2 页 2 行，断言导入侧既不漏第 2 页、
     * 也不把页数当成重复数据吞掉；第 2 页的定期锁仓金额与标记还要能透传到合并结果。
     */
    @Test
    fun 多页理财持仓在导入侧汇总_不漏第2页() = runBlocking {
        val pageSize = 100 // 与 BinanceAccountAPITest 分页用例同口径（币安单页上限）
        val page1 = (0 until pageSize).map { earn("EARN$it", 1.0) }
        val page2 = listOf(
            earn("PAXG", 0.002474),
            earn("USDT", 144.99343452, locked = true)
        )
        val allPages = page1 + page2

        val merged = mergeEarnIntoBalances(
            balances = listOf(balance("USDT", free = 57.0)),
            earn = allPages
        )

        // 第 1 页最后一行与第 2 页两行都必须在合并结果里（只取第一页就会缺）
        assertEquals(1.0, merged.first { it.asset == "EARN99" }.total, 1e-9)
        assertEquals(0.002474, merged.first { it.asset == "PAXG" }.total, 1e-12)
        val usdt = merged.first { it.asset == "USDT" }
        assertEquals(
            "第 2 页的定期锁仓必须独立相加，不能被第 1 页覆盖或漏算",
            57.0 + 144.99343452,
            usdt.total,
            1e-9
        )
        assertTrue("第 2 页含定期持仓，承载行应标记 isEarnLocked", usdt.isEarnLocked)

        // 导入预览侧同样要看到全部页：100 个 EARN + PAXG + USDT = 102 行
        val preview = service.buildPreview(merged, existingAssets = emptyList())
        assertEquals(pageSize + 2, preview.items.size)
        val bySymbol = preview.items.associateBy { it.symbol }
        assertEquals(1.0, bySymbol["EARN99USDT"]!!.quantity, 1e-9)
        assertEquals(0.002474, bySymbol["PAXGUSDT"]!!.quantity, 1e-12)
        assertEquals(57.0 + 144.99343452, bySymbol["USDT"]!!.quantity, 1e-9)
    }
}
