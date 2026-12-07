package com.example.stockdiary.data

import com.example.stockdiary.data.importer.ImageTextRecognizer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * OCR 几何参数的回归：降采样预算、同行判定阈值、长截图分块区间。
 *
 * ## 为什么要给这三件事写测试
 *
 * 这三个数是**踩坑踩出来的**，改一点点就出事，但原先全是 `private`、
 * 又藏在 `ImageTextRecognizer`（构造函数私有 + 要 Context）里，JVM 测不着一行：
 *
 * | 参数 | 搞错的表现 |
 * |---|---|
 * | 降采样上限 `MAX_DECODE_PIXELS` | 降过头 → 每个字只剩几像素，整张图认不出；降不够 → OOM 崩在导入页 |
 * | 同行阈值 `SAME_ROW_OVERLAP_RATIO` | 判宽了 → 相邻两笔粘成一行，配对全错；判严了 → 一笔被拆成 6 行 |
 * | 分块区间 `computeBlockRanges` | 块边界算错 → 边界处整行重复或整段丢失，看起来像「OCR 认不准」 |
 *
 * 本类只测**纯计算**，不碰 Bitmap / ML Kit / Context，所以能在 JVM 上跑。
 * 位图那层怎么用这些值的，仍由 `ImageTextGeometryTest` 之外的等价对照守着（见
 * `分块区间与抽取前的循环逐值等价`）。
 *
 * 相关：[OcrBlockMergeTest] 测块拼接（`mergeBlockLines`），两者合起来才是「分块 → 识别 → 拼回」
 * 这条链的全部纯逻辑。
 */
class ImageTextGeometryTest {

    // 直接引用生产常量（已从 private 改为 internal），不再写死测试自己的副本。
    // 这样改生产常量会让相关用例立刻受影响，逼改参数的人重新审视这张表；
    // 参数化能力仍由下面显式传参的用例单独测试（计算逻辑与生产取值解耦）。
    private val maxDecodePixels = ImageTextRecognizer.MAX_DECODE_PIXELS
    private val maxBlockHeight = ImageTextRecognizer.MAX_BLOCK_HEIGHT
    private val blockOverlap = ImageTextRecognizer.BLOCK_OVERLAP
    private val sameRowOverlapRatio = ImageTextRecognizer.SAME_ROW_OVERLAP_RATIO

    // ---------------- 降采样：按「总像素预算」而不是最长边 ----------------

    @Test
    fun 普通截图不降采样() {
        // 常见手机截图 1080×2400 = 2.6M 像素，远低于 12M 预算
        assertEquals(1, ImageTextRecognizer.calculateInSampleSize(1080, 2400))
        assertEquals(1, ImageTextRecognizer.calculateInSampleSize(1080, 1920))
    }

    @Test
    fun 恰好等于像素预算时不降采样() {
        // 预算边界是 `>` 不是 `>=`：等于预算仍然算合规，不该白白降一半精度
        assertEquals(1, ImageTextRecognizer.calculateInSampleSize(3000, 4000))
        assertEquals(2, ImageTextRecognizer.calculateInSampleSize(3000, 4001))
    }

    @Test
    fun 长截图按总像素比例降采样() {
        // 实测那张 1024×17256 的基金E账户长截图：17.7M > 12M → 降到 2 次采样后 4.4M
        assertEquals(2, ImageTextRecognizer.calculateInSampleSize(1024, 17256))
        // 更长的截图会继续翻倍（4 的倍数）
        assertEquals(4, ImageTextRecognizer.calculateInSampleSize(1080, 60000))
    }

    @Test
    fun 极端长图也要满足像素预算_且是最小的那个采样率() {
        val width = 1080
        val height = 17256
        val sample = ImageTextRecognizer.calculateInSampleSize(width, height)
        val pixels = width.toLong() * height.toLong()

        // ① 降完必须在预算内
        assertTrue(
            "降采样后仍有 ${pixels / (sample.toLong() * sample)} 像素，超了预算",
            pixels / (sample.toLong() * sample) <= maxDecodePixels
        )
        // ② 且必须是**最小**的合规采样率：再小一档就超预算（不是「一降到底」）
        val half = sample / 2
        assertTrue(
            "还能再少降一档，说明当前把长图降过头了（精度白扔）",
            half < 1 || pixels / (half.toLong() * half) > maxDecodePixels
        )
        // ③ 长截图不该被压扁到认不出字：1080 宽降到 2 档后仍有 540 像素宽
        assertEquals(2, sample)
    }

    @Test
    fun 采样率只取二的幂() {
        // inSampleSize 只认 2 的幂，返回别的值 BitmapFactory 会静默四舍五入
        listOf(1080 to 2400, 1080 to 17256, 4000 to 8000, 999 to 9999).forEach { (w, h) ->
            val sample = ImageTextRecognizer.calculateInSampleSize(w, h)
            assertTrue("${w}x$h 的采样率 $sample 不是 2 的幂", sample > 0 && sample and (sample - 1) == 0)
        }
    }

    // ---------------- 同行判定：0.6 阈值两侧 ----------------

    @Test
    fun 完全重叠的两个片段算同一行() {
        assertEquals(1.0f, ImageTextRecognizer.verticalOverlapRatio(100, 200, 100, 200), 0f)
    }

    @Test
    fun 阈值两侧_059不算同行_061算同行() {
        // 两个片段同为 100 高，错开 59 / 61 像素
        val ratio059 = ImageTextRecognizer.verticalOverlapRatio(100, 200, 141, 241)
        val ratio061 = ImageTextRecognizer.verticalOverlapRatio(100, 200, 139, 239)

        assertEquals(0.59f, ratio059, 1e-6f)
        assertEquals(0.61f, ratio061, 1e-6f)
        // 这就是 SAME_ROW_OVERLAP_RATIO 这个判据：跨过去才算同一行。
        // 阈值引用生产常量——改了它这两条立刻红（从前写死 0.6f 时改生产常量全绿）。
        assertTrue("0.59 不该被判成同一行", !(ratio059 >= sameRowOverlapRatio))
        assertTrue("0.61 必须判成同一行", ratio061 >= sameRowOverlapRatio)
    }

    @Test
    fun 相邻行几乎不重叠_比例为0() {
        // 上一行 100..199、下一行 200..299：边界相接但无重叠
        assertEquals(0f, ImageTextRecognizer.verticalOverlapRatio(100, 199, 200, 299), 0f)
    }

    @Test
    fun 零高度区间不除零也不返回NaN() {
        // 拿不到 boundingBox 的片段 top==bottom==0（见 extractSortedLines），
        // 这时候绝不能算出 NaN/Infinity——NaN 参与比较恒 false，会让整行判定静默失效
        val zeroZero = ImageTextRecognizer.verticalOverlapRatio(0, 0, 0, 0)
        val oneZero = ImageTextRecognizer.verticalOverlapRatio(500, 500, 400, 600)

        assertEquals(0f, zeroZero, 0f)
        assertTrue("零高度不能返回 NaN", !zeroZero.isNaN())
        assertEquals(0f, oneZero, 0f)
        assertTrue("单侧零高度不能返回 NaN", !oneZero.isNaN())
    }

    @Test
    fun 半重叠的比例() {
        // 100..200（高 100）与 150..250（高 100）重叠 50 像素 → 50/100
        assertEquals(0.5f, ImageTextRecognizer.verticalOverlapRatio(100, 200, 150, 250), 1e-6f)
    }

    @Test
    fun 分母是较矮者的高度_不是较高者() {
        // 一高一矮：a 高 100（100..200）、b 高 250（150..400），重叠 50 像素。
        // 按 0.6 阈值判同行时，分子分母取错会给出完全不同的结论：
        // - 占较矮者 100 → 0.5（不是同一行）
        // - 占较高者 250 → 0.2
        // 这条用例把「较矮者」这个语义钉死：改成 maxOf 会让它红。
        assertEquals(0.5f, ImageTextRecognizer.verticalOverlapRatio(100, 200, 150, 400), 1e-6f)
        // 反过来传也一样（函数对顺序不敏感）
        assertEquals(0.5f, ImageTextRecognizer.verticalOverlapRatio(150, 400, 100, 200), 1e-6f)
        // 矮片段被完整包含时比例为 1.0（较矮者 50 全在较长区间里）
        assertEquals(1.0f, ImageTextRecognizer.verticalOverlapRatio(100, 300, 150, 200), 1e-6f)
    }

    // ---------------- 分块区间 ----------------

    @Test
    fun 短图只有一块() {
        assertEquals(listOf(0..999), ImageTextRecognizer.computeBlockRanges(1000, maxBlockHeight, blockOverlap))
    }

    @Test
    fun 恰好等于块高时只有一块() {
        // 2400 是「单块整图识别」这条最稳路径的上界，等于它不该切
        assertEquals(listOf(0..2399), ImageTextRecognizer.computeBlockRanges(2400, maxBlockHeight, blockOverlap))
    }

    @Test
    fun 超出块高一个像素就切两块_且重叠量正确() {
        val ranges = ImageTextRecognizer.computeBlockRanges(2401, maxBlockHeight, blockOverlap)
        assertEquals(2, ranges.size)
        assertEquals(0..2399, ranges[0])
        // 第二块从 2400-120 开始，被裁到图尾
        assertEquals(2280..2400, ranges[1])
        // 重叠 121 行（2400 - 2280 + 1）：块边界落在行中间时不至于整行丢失
        assertEquals(blockOverlap + 1, ranges[1].last - ranges[1].first + 1)
    }

    @Test
    fun 实测长截图5888按三块切开_区间连续覆盖无空洞() {
        // 1080×5888 是项目里真实出现过的长截图尺寸。
        // 注意：不是两块——0..2399 / 2280..4679 / 4560..5887 三块才能盖到 5887。
        val total = 5888
        val ranges = ImageTextRecognizer.computeBlockRanges(total, maxBlockHeight, blockOverlap)

        assertEquals(listOf(0..2399, 2280..4679, 4560..5887), ranges)
        assertEquals(3, ranges.size)

        // 连续覆盖：第一块从 0 开始，相邻块必有重叠，最后一块盖到最后一个像素
        assertEquals(0, ranges.first().first)
        assertEquals(total - 1, ranges.last().last)
        ranges.zipWithNext().forEach { (a, b) ->
            assertTrue("块之间出现空洞：${a.last} → ${b.first}", b.first <= a.last)
            assertEquals("块间重叠量必须是 $blockOverlap", blockOverlap, a.last - b.first + 1)
        }
    }

    @Test
    fun 极端高度也要在块数预算内且盖到最后一像素() {
        // 极端高度（iOS/安卓滚动截图的量级）：不能因为块数失控把内存吃光
        val total = 100_000
        val ranges = ImageTextRecognizer.computeBlockRanges(total, maxBlockHeight, blockOverlap)
        val step = maxBlockHeight - blockOverlap

        assertEquals(total - 1, ranges.last().last)
        assertEquals(0, ranges.first().first)
        // 每块起步进 step，块数上限 = ceil(total / step) + 1（最后一块可能被裁短，多给一块余量）
        val budget = (total + step - 1) / step + 1
        assertTrue("块数 ${ranges.size} 超出预算 $budget", ranges.size <= budget)
        ranges.forEach { range ->
            val h = range.last - range.first + 1
            assertTrue("块高 $h 超出 $maxBlockHeight", h <= maxBlockHeight)
            assertTrue("出现空块 $range", h > 0)
        }
    }

    @Test
    fun 分块区间与抽取前的循环逐值等价() {
        // 这是本笔重构的**行为等价自证**：把抽取前 recognizeAll 里那段 while 原样抄一遍，
        // 与 computeBlockRanges 逐值对照。若哪天有人"顺手优化"了边界，这里立刻红。
        val heights = listOf(
            0, 1, 2399, 2400, 2401, 4799, 4800, 4801, 5888, 17256, 30_000, 100_000
        )
        heights.forEach { total ->
            assertEquals(
                "totalHeight=$total 的分块区间与原循环不一致",
                originalBlockRanges(total, maxBlockHeight, blockOverlap),
                ImageTextRecognizer.computeBlockRanges(total, maxBlockHeight, blockOverlap)
            )
        }
    }

    @Test
    fun 参数退化时返回空而不是死循环() {
        // 0 高 / 负高 / 块高非正：一个块都不给
        assertTrue(ImageTextRecognizer.computeBlockRanges(0, maxBlockHeight, blockOverlap).isEmpty())
        assertTrue(ImageTextRecognizer.computeBlockRanges(-1, maxBlockHeight, blockOverlap).isEmpty())
        assertTrue(ImageTextRecognizer.computeBlockRanges(1000, 0, blockOverlap).isEmpty())
    }

    @Test
    fun 重叠量不小于块高时仍能收敛() {
        // 步进有 max(steps, 1) 的兜底：即便有人把 overlap 调到 ≥ blockHeight，
        // 也必须终止且盖到最后一像素（不能死循环，也不能少切）
        val ranges = ImageTextRecognizer.computeBlockRanges(
            totalHeight = 300,
            blockHeight = 100,
            overlap = 150
        )
        assertEquals(0, ranges.first().first)
        assertEquals(299, ranges.last().last)
        assertTrue(ranges.size <= 300)
    }

    // ---------------- 生产接线：常量取值与调用点 ----------------

    @Test
    fun 生产几何常量与测试夹具同值() {
        // 这道断言是「改参数的人先看这张表」的机械兑现：四个数任何一个被改，这条立刻红，
        // 逼改的人重新评估降采样 / 分块 / 同行的取舍。上面的纯函数用例只测算法逻辑，
        // 测不出「生产实际用的是哪个值」，必须靠这条钉死设计值。
        assertEquals(12_000_000L, ImageTextRecognizer.MAX_DECODE_PIXELS)
        assertEquals(2400, ImageTextRecognizer.MAX_BLOCK_HEIGHT)
        assertEquals(120, ImageTextRecognizer.BLOCK_OVERLAP)
        assertEquals(0.6f, ImageTextRecognizer.SAME_ROW_OVERLAP_RATIO, 0f)
    }

    @Test
    fun 生产调用点用默认块高_测试夹具不得与生产脱钩() {
        // recognizeAll 必须走 computeBlockRanges(bitmap.height) 的默认参数
        // （默认参数就是 MAX_BLOCK_HEIGHT / BLOCK_OVERLAP）。若有人显式传了别的数，
        // 分块行为已经变了但纯函数用例照样全绿——这条源码断言钉住该接线。
        val source = File("src/main/java/com/example/stockdiary/data/importer/ImageTextRecognizer.kt").readText()
        val code = stripCommentsAndStrings(source)
        assertTrue(
            "recognizeAll 应调用 computeBlockRanges(bitmap.height)（默认块高）",
            code.contains("computeBlockRanges(bitmap.height)")
        )
        assertFalse(
            "recognizeAll 不得给 computeBlockRanges 显式传块高/重叠，否则测试夹具与生产参数脱钩",
            Regex("""computeBlockRanges\s*\(\s*bitmap\.height\s*,""").containsMatchIn(code)
        )
    }

    /** 抹掉注释与字符串字面量（换成空格，长度与下标不变），避免命中 KDoc 里的同名文字。 */
    private fun stripCommentsAndStrings(text: String): String {
        val out = StringBuilder(text.length)
        var i = 0
        while (i < text.length) {
            val c = text[i]
            when {
                c == '/' && i + 1 < text.length && text[i + 1] == '/' -> {
                    while (i < text.length && text[i] != '\n') { out.append(' '); i++ }
                }
                c == '/' && i + 1 < text.length && text[i + 1] == '*' -> {
                    while (i < text.length &&
                        !(text[i] == '*' && i + 1 < text.length && text[i + 1] == '/')
                    ) {
                        out.append(if (text[i] == '\n') '\n' else ' '); i++
                    }
                    repeat(2) { if (i < text.length) { out.append(' '); i++ } }
                }
                c == '"' && text.startsWith("\"\"\"", i) -> {
                    out.append("   "); i += 3
                    while (i < text.length && !text.startsWith("\"\"\"", i)) {
                        out.append(if (text[i] == '\n') '\n' else ' '); i++
                    }
                    repeat(3) { if (i < text.length) { out.append(' '); i++ } }
                }
                c == '"' || c == '\'' -> {
                    val quote = c
                    out.append(' '); i++
                    while (i < text.length && text[i] != quote) {
                        if (text[i] == '\\' && i + 1 < text.length) { out.append(' '); i++ }
                        out.append(if (text[i] == '\n') '\n' else ' '); i++
                    }
                    if (i < text.length) { out.append(' '); i++ }
                }
                else -> { out.append(c); i++ }
            }
        }
        return out.toString()
    }

    /**
     * 抽取前 `recognizeAll` 里那段 while 循环的**逐字复制**（只把「切图 + 识别」换成记区间）。
     *
     * 保留它是为了对照，不要在「顺手整理测试」时把它改成调用生产函数——
     * 那样两边同源，等价性证明就失效了（测试会变成同义反复）。
     */
    private fun originalBlockRanges(
        totalHeight: Int,
        blockHeight: Int,
        overlap: Int
    ): List<IntRange> {
        if (totalHeight <= 0 || blockHeight <= 0) return emptyList()
        val ranges = mutableListOf<IntRange>()
        var y = 0
        while (y < totalHeight) {
            val h = minOf(blockHeight, totalHeight - y)
            ranges.add(y until (y + h))
            if (y + h >= totalHeight) break
            y += maxOf(h - overlap, 1)
        }
        return ranges
    }
}
