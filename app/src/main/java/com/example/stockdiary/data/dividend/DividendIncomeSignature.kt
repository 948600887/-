package com.example.stockdiary.data.dividend

import com.example.stockdiary.data.sync.MarketClock
import com.example.stockdiary.database.Asset
import java.security.MessageDigest

/**
 * 分红/利息收入的输入签名：**唯一**实现。
 *
 * 原先这段拼接散在四处（`dividendInputFingerprint`、`recordsDigest`、
 * `DividendIncomeLoader.computeDataHash`、`DividendIncomeUseCase.requestKey`），
 * 各处字段集合略有出入，于是同一个「这批数据变没变」的判断在不同层给出不同答案：
 * 缓存该失效时没失效、该复用的又被判成不同而重算。
 *
 * 现在只保留三种签名，调用方按用途挑：
 * - [holdings]：资产侧输入（代码/类型/数量/利率/万份收益/币种/年份/汇率版本）；
 * - [records]：分红记录内容；
 * - [combined]：两者 + 汇率版本，用于持久化缓存的 dataHash。
 *
 * [records] / [combined] 都可能是长串，对外用 [digest] 收敛成稳定摘要。
 * **不再用 `toString().hashCode()`**：32 位 Int 哈希存在碰撞可能，一旦撞上就会
 * 复用另一批数据的缓存结果（静默算错）。
 */
object DividendIncomeSignature {

    /**
     * 资产侧签名。
     *
     * 只取能改变年化收入的字段：代码（存款无代码时用 id）、类型、数量、利率、
     * 万份收益、币种、年份、汇率版本。刻意不含 currentPrice / lastSyncTime——
     * 现价不参与收入计算，加进去会让每次行情同步都触发重算。
     */
    fun holdings(assets: List<Asset>): String {
        val year = MarketClock.today().year
        val rateVersion = exchangeRateVersion()
        return assets.map { asset ->
            "A:${asset.symbol ?: "id:${asset.id}"}" +
                "|t=${asset.type.name}" +
                "|bal=${asset.balance}" +
                "|cur=${asset.currency}" +
                "|ir=${asset.interestRate ?: -1.0}" +
                "|mci=${asset.millionCopiesIncome ?: -1.0}" +
                "|$year|$rateVersion"
        }.sorted().joinToString(",")
    }

    /**
     * 分红记录内容签名。
     *
     * 按 symbol 排序，每只再按（除息日, 每股分红）排序，与抓取 / 序列化顺序无关；
     * 用户手动增删改一条分红后签名必然变化。
     */
    fun records(recordsBySymbol: Map<String, List<DividendRecord>>): String {
        val sb = StringBuilder()
        recordsBySymbol.keys.sorted().forEach { symbol ->
            sb.append(symbol).append('|')
            recordsBySymbol[symbol]
                ?.sortedWith(compareBy({ it.exDividendDate }, { it.dividendPerShare }))
                ?.forEach { record ->
                    sb.append(record.exDividendDate).append('=').append(record.dividendPerShare).append(';')
                }
            sb.append('\n')
        }
        return sb.toString()
    }

    /** 持久化缓存的完整输入签名：汇率版本 + 分红记录 + 资产侧。 */
    fun combined(
        assets: List<Asset>,
        recordsBySymbol: Map<String, List<DividendRecord>>
    ): String = buildString {
        append("R:").append(exchangeRateVersion()).append('\n')
        append(records(recordsBySymbol))
        append(holdings(assets))
    }

    /** 稳定摘要（SHA-256 小写十六进制）：跨进程 / 跨版本稳定，碰撞概率可忽略。 */
    fun digest(value: String): String {
        val bytes = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
        val hex = CharArray(bytes.size * 2)
        val digits = "0123456789abcdef"
        bytes.forEachIndexed { index, byte ->
            val v = byte.toInt() and 0xff
            hex[index * 2] = digits[v ushr 4]
            hex[index * 2 + 1] = digits[v and 0x0f]
        }
        return String(hex)
    }
}
