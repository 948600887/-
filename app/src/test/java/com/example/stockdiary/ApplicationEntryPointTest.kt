package com.example.stockdiary

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 应用入口的两条**无法行为化**的约束 —— 全条唯一保留的源码扫描（4 行）。
 *
 * ## 为什么这里不写行为测试
 *
 * `onCreate` 不返回任何东西，`registerActivityLifecycleCallbacks` 也不产生可观测副作用；
 * 要"真的"断言"打开 App 时补刷由 Activity.onStart 触发"，只能靠 Robolectric 或
 * Instrumentation。本项目 `compose.ui.test` 只在 `androidTestImplementation`，
 * `tools/check_gate.sh` 只跑 `testDebugUnitTest`，没有 Robolectric，且
 * `app/build.gradle.kts` 不允许改 —— 所以物理上做不到。
 *
 * 承认这一点，然后把靶心缩到最小：只防两件具体事，不重新写一个 Kotlin 解析器。
 *
 * ## 换掉了什么
 *
 * 原来这里（`ColdStartRefreshOrderTest`，289 行）有 7 个 @Test 带一个 80 行的
 * 注释/字符串抹除器 + 括号配对器，断言「源码里 `refreshPricesIfStale` 的下标小于
 * `fillMissingSnapshots`」「两调用落在同一个 `applicationScope.launch` 区间内」…
 * 那些**已经被行为测试接手**：
 * - 补刷先于补快照、取消仍走判定、取消不落点 → `ColdStartCatchUpChainTest`；
 * - 修复序列的顺序与 `join()` 语义 → `StartupPlanTest`。
 * 剩下的只有"接线在哪个回调里"，它没有别的证据来源。
 */
class ApplicationEntryPointTest {

    private val source: String by lazy {
        File("src/main/java/com/example/stockdiary/StockDiaryApplication.kt").readText()
    }

    /**
     * 去掉注释行后的源码（KDoc 的行以 `*` 开头，`//` 行直接跳过）。
     *
     * 不做括号配对、不保留下标映射——本类只做三处 `contains` 判断，不需要那些。
     */
    private val code: String by lazy {
        source.lines()
            .filterNot { line ->
                val t = line.trimStart()
                t.startsWith("//") || t.startsWith("*") || t.startsWith("/*")
            }
            .joinToString("\n")
    }

    private fun region(fromMarker: String, toMarker: String): String {
        val start = code.indexOf(fromMarker)
        assertTrue("源码里找不到 `$fromMarker`", start >= 0)
        val end = code.indexOf(toMarker, start)
        assertTrue("源码里找不到 `$toMarker`（函数顺序变了？）", end > start)
        return code.substring(start, end)
    }

    /**
     * `Application.onCreate` 不许直接触发冷启动补刷。
     *
     * 后果不是"慢一点"：`onCreate` 在 **WorkManager 拉起后台进程**时同样会执行，
     * 补刷挂在这里就会和 Worker 自己的同步并发跑两轮全量（514 限流，本仓库返工过多次）。
     */
    @Test
    fun onCreate不直接触发补刷() {
        val onCreate = region("override fun onCreate()", "override fun onTerminate()")
        assertFalse(
            "Application.onCreate 里出现了 catchUp —— 补刷只能由首个 Activity 的 onStart 触发，" +
                "否则 Worker 拉起的后台进程也会跑一轮全量",
            onCreate.contains("catchUp")
        )
        assertTrue(
            "onCreate 必须把后台工作起起来（否则一次性修复与探测整条链都不执行）",
            onCreate.contains("launchBackgroundWork()")
        )
    }

    /**
     * 补刷的唯一触发点是 `onActivityStarted`，且**只挂一次**。
     *
     * 顺便钉住 R8：不许改成 `onResume`。`onResume` 在每次回到前台都触发，
     * 虽然有一次性守卫兜着，但守卫被取消回滚后会变成"切来切去反复全量"。
     */
    @Test
    fun 补刷只在onActivityStarted里触发一次() {
        val expected = "onFirstForeground("
        val occurrences = Regex(Regex.escape(expected)).findAll(code).count()
        assertEquals(
            "`$expected` 在 Application 里应恰好出现 1 次（就是 onActivityStarted 那一次）；" +
                "多了说明有人在别的回调里也接了",
            1,
            occurrences
        )
        val started = region("override fun onActivityStarted", "override fun onActivityStopped")
        assertTrue(
            "补刷必须由 Activity onStart 触发（后台进程没有 Activity，自然不补刷）",
            started.contains(expected)
        )
        val resumed = region("override fun onActivityResumed", "override fun onActivityPaused")
        assertFalse(
            "不许把补刷接到 onResume：每次回前台都会过一遍判断，守卫回滚后会变成反复全量",
            resumed.contains(expected)
        )
    }
}
