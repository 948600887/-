package com.example.stockdiary.ui.screens.settings.components

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.material.icons.Icons
import androidx.compose.material3.FilterChip
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.example.stockdiary.utils.AppLogger
import com.example.stockdiary.diagnostics.LogDiagnostics
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 运行日志与崩溃报告。
 *
 * ## 为什么 App 里要有这个入口
 *
 * 日志和崩溃报告都写在 `getExternalFilesDir()` 下（`Android/data/...`），
 * 而**从 Android 11 起这个目录对用户不可见**：系统文件管理器进不去、
 * 第三方文件管理器进不去、USB 传文件时也不显示。
 * 于是「把 app.log 发给我」是一句用户执行不了的话，闪退排障就断在这儿。
 *
 * App 自己读写这个目录则完全正常。所以正确的解法不是教用户挖文件，
 * 而是 App 把内容读出来、显示出来、再用系统分享送出去。
 *
 * ## 为什么不做成"自动上报"
 *
 * 日志里有持仓、代码、净值，是要给用户看的私密数据。
 * 由他**主动点分享、自己选发给谁**，和后台悄悄上传是两回事。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LogViewerDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var report by remember { mutableStateOf<LogDiagnostics.Report?>(null) }
    var text by remember { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var askClear by remember { mutableStateOf(false) }
    /**
     * 清空没能**确认**完成（日志清理任务仍在后台排队）。
     *
     * 不能复用 [message]：那个弹窗的标题写死「没能分享」，用在清空上会张冠李戴。
     */
    var clearPending by remember { mutableStateOf(false) }
    var levelFilter by remember { mutableStateOf(LogLevelFilter.ALL) }
    var keyword by remember { mutableStateOf("") }
    var roundFilter by remember { mutableStateOf<Int?>(null) }
    /**
     * 轮次索引：先给「哪一轮有多少失败/跳过」，再让用户点某一轮过滤，
     * 比在几千行里 grep 快得多。
     *
     * 它是**状态**而不是 `remember { buildRoundIndex(rawLog) }` 的原因：算出它要先
     * `joinToString` 最多 9.5MB 的日志再逐行跑正则，从前这段在**组合期（主线程）**跑，
     * 每次重组（切 chip、keyword 逐字输入、loading 变化、父级刷状态）都重扫一遍。
     * 现在跟着 [reload] 一起在 `Dispatchers.IO` 里算，组合期只读这个状态。
     */
    var roundIndex by remember { mutableStateOf<List<LogDiagnostics.RoundIndexEntry>>(emptyList()) }
    /**
     * 过滤后的可见行。由下方 `LaunchedEffect` 在 `Dispatchers.IO` 里算出来。
     *
     * 它是**状态**而不是 `remember(text, levelFilter, keyword, roundFilter) { ... }` 的原因：
     * 后者会在**组合期（主线程）**跑一遍 `split('\n') + 逐行正则过滤`（几千行 / 9.5MB 上限），
     * 切 chip、loading 变化、父级刷状态、关键词每敲一个字都要重跑一次。
     */
    var visibleLines by remember { mutableStateOf<List<String>>(emptyList()) }

    fun reload() {
        scope.launch {
            loading = true
            try {
                val loaded = withContext(Dispatchers.IO) {
                    // 读文件 + 拼装都在 IO：app.log 被截到 5000 行，字符串处理在主线程会掉帧。
                    // 环境信息（版本/机型/系统）也在这里取——界面上看到的和分享出去的都带它
                    val collected = LogDiagnostics.collect(context)
                    // join + 逐行正则一并留在这里：上限 9.5MB，绝不能回组合期
                    val source = LogDiagnostics.buildViewerSource(collected)
                    val composed = LogDiagnostics.composeReport(
                        collected,
                        envInfo = LogDiagnostics.environmentInfo(context),
                        // 界面只显示崩溃堆栈尾部，避免长堆栈拖垮渲染；分享出口传 MAX_VALUE 给完整版
                        crashMaxLines = LogDiagnostics.DISPLAY_CRASH_STACK_LINES
                    )
                    LoadedLogReport(collected, source.roundIndex, composed)
                }
                // 先落索引、再落正文：正文由 null 变非空才触发内容区从转圈切成正文，
                // 顺序反过来会先渲染出正文、再补上轮次条，出现一次可见的跳变
                roundIndex = loaded.roundIndex
                report = loaded.report
                text = loaded.text
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // 读文件失败（权限 / 存储不可用）不能让界面永远停在转圈：给出可读的错误。
                // 索引同时清空：留着上一轮的索引去过滤「读取失败」这一行没有意义
                roundIndex = emptyList()
                text = "读取日志失败：${e.message ?: e::class.java.simpleName}"
            } finally {
                loading = false
            }
        }
    }

    LaunchedEffect(Unit) { reload() }

    /**
     * 正文过滤下移到 IO。
     *
     * 三个**实体**过滤条件（正文 / 级别 / 轮次）作为 effect 的重启键：它们变化时立刻重算，
     * 不会等到下次 `reload()`（否则点了「ERROR」chip 却还是旧列表）。
     *
     * 关键词走 `snapshotFlow` + `collectLatest`：逐字输入时**上一次计算被取消**，
     * 只有最后一次输入的结果会落进 [visibleLines]（不会出现两个协程互相覆盖、
     * 也不会出现先到的旧关键词结果把新结果盖掉）。这里刻意不用 `Flow.debounce`：
     * 它在本项目钉住的 coroutines 1.7.3 里仍标 `@FlowPreview`，为一个可选的小优化
     * 引入 opt-in 不划算；`collectLatest` 已满足「最后一次输入赢」。
     *
     * 语义与从前逐字一致：级别过滤 → 关键词（忽略大小写、trim 后为空视为不过滤）→
     * 轮次过滤，顺序与短路条件都没变（[filterLogLines]）。
     */
    LaunchedEffect(text, levelFilter, roundFilter) {
        val source = text ?: run {
            // 还在读文件 / 读取失败：没有正文可过滤
            visibleLines = emptyList()
            return@LaunchedEffect
        }
        snapshotFlow { keyword.trim() }
            .collectLatest { kw ->
                visibleLines = withContext(Dispatchers.IO) {
                    filterLogLines(source, levelFilter, kw, roundFilter)
                }
            }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(modifier = Modifier.fillMaxSize()) {
            Scaffold(
                topBar = {
                    TopAppBar(
                        title = { Text("运行日志与崩溃报告", fontWeight = FontWeight.Bold) },
                        navigationIcon = {
                            IconButton(onClick = onDismiss) {
                                Icon(Icons.Default.Close, contentDescription = "关闭")
                            }
                        }
                    )
                },
                bottomBar = {
                    Column(modifier = Modifier.fillMaxWidth().padding(12.dp)) {
                        Row(modifier = Modifier.fillMaxWidth()) {
                            OutlinedButton(
                                onClick = { reload() },
                                enabled = !loading,
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(Icons.Default.Refresh, null, modifier = Modifier.height(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("刷新")
                            }
                            Spacer(Modifier.width(8.dp))
                            OutlinedButton(
                                onClick = { askClear = true },
                                enabled = !loading,
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(Icons.Default.DeleteSweep, null, modifier = Modifier.height(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("清空")
                            }
                        }
                        Spacer(Modifier.height(8.dp))
                        // 默认主出口走 zip：流式写盘、包含 app.log* 与 app.verbose.log* 全部全文，
                        // 没有文本导出的 24MB 截断与 VERBOSE 缺失问题（完整日志的可达路径）。
                        Button(
                            onClick = {
                                scope.launch {
                                    val current = report ?: return@launch
                                    val uri = withContext(Dispatchers.IO) {
                                        LogDiagnostics.exportZip(context, current)
                                    }
                                    if (uri != null) {
                                        LogDiagnostics.shareZip(context, uri)
                                    } else {
                                        AppLogger.e("诊断包导出失败", null, "LogViewer")
                                        message = "没能生成 zip 诊断包，请重试。"
                                    }
                                }
                            },
                            enabled = !loading && report != null,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Icon(Icons.Default.Share, null, modifier = Modifier.height(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Text("分享诊断包（完整日志+流水，zip）")
                        }
                        Spacer(Modifier.height(8.dp))
                        // 文本报告作为备选出口：上限 24MB，不含 VERBOSE 正文，超限时在报告头写明省略量。
                        OutlinedButton(
                            onClick = {
                                scope.launch {
                                    val current = report ?: return@launch
                                    val uri = withContext(Dispatchers.IO) {
                                        LogDiagnostics.export(context, current)
                                    }
                                    if (uri != null) {
                                        LogDiagnostics.share(context, uri)
                                    } else {
                                        AppLogger.e("诊断报告导出失败", null, "LogViewer")
                                        message = "没能生成可分享的文件，请重试。"
                                    }
                                }
                            },
                            enabled = !loading && report != null,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Icon(Icons.Default.Share, null, modifier = Modifier.height(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Text("分享文本报告（≤24MB，不含流水）")
                        }
                    }
                }
            ) { padding ->
                Column(modifier = Modifier.fillMaxSize().padding(padding)) {
                    // 级别过滤：只过滤带 [LEVEL/TAG] 前缀的 app.log 行；
                    // 头部（=== ...）、崩溃段、分隔行没有该前缀，始终保留，不会被误删
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        enumValues<LogLevelFilter>().forEach { f ->
                            FilterChip(
                                selected = levelFilter == f,
                                onClick = { levelFilter = f },
                                label = { Text(f.label) },
                                modifier = Modifier.weight(1f)
                            )
                        }
                    }
                    // 关键词：定位「某只票/某个源」；轮次索引：先看本轮有多少失败/跳过，再点进去
                    OutlinedTextField(
                        value = keyword,
                        onValueChange = { keyword = it },
                        singleLine = true,
                        placeholder = { Text("关键词：股票代码 / 数据源 / 原因", fontSize = 12.sp) },
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp)
                    )
                    RoundIndexRow(
                        entries = roundIndex,
                        selected = roundFilter,
                        onSelect = { roundFilter = it }
                    )
                    Box(modifier = Modifier.fillMaxSize().weight(1f)) {
                        when {
                            loading || text == null -> {
                                CircularProgressIndicator(modifier = Modifier.align(Alignment.Center))
                            }

                            else -> {
                                // 过滤结果由下方 LaunchedEffect 在 Dispatchers.IO 里算好放进这个状态。
                                // **不能**写成 remember(...) { text.split('\n').filter { ... } }：那是
                                // 主线程上的 O(行数) 扫描，关键词每敲一个字都要把几千行重扫一遍。
                                // LazyColumn 只布局可见项，几千行日志 / 长崩溃堆栈也不会一次性卡掉主线程
                                SelectionContainer {
                                    LazyColumn(
                                        modifier = Modifier.fillMaxSize().padding(12.dp)
                                    ) {
                                        items(visibleLines) { line ->
                                            Text(
                                                text = line,
                                                style = MaterialTheme.typography.bodySmall.copy(
                                                    fontFamily = FontFamily.Monospace,
                                                    fontSize = 11.sp,
                                                    lineHeight = 15.sp
                                                )
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (askClear) {
        AlertDialog(
            onDismissRequest = { askClear = false },
            title = { Text("清空日志？", fontWeight = FontWeight.Bold) },
            text = {
                Text(
                    "会删掉全部运行日志（含轮转归档 app.log.1~.3）与全部崩溃报告，删了就没了。\n\n" +
                        "如果只是想把这次闪退的线索留下来，应该先点「分享」再清。"
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        askClear = false
                        scope.launch {
                            // clear 返回 false 说明**没能确认**清空（日志清理任务超时、仍在后台排队）。
                            // 此时绝不能 reload：读到的还是旧日志，用户会以为没清掉、反复点。
                            // 什么都不显示同样是坏结果（「点了没反应」），所以给一条待完成提示。
                            val cleared = withContext(Dispatchers.IO) { LogDiagnostics.clear(context) }
                            if (cleared) {
                                reload()
                            } else {
                                clearPending = true
                            }
                        }
                    }
                ) { Text("清空") }
            },
            dismissButton = {
                TextButton(onClick = { askClear = false }) { Text("取消") }
            }
        )
    }

    if (clearPending) {
        AlertDialog(
            onDismissRequest = { clearPending = false },
            title = { Text("清理中", fontWeight = FontWeight.Bold) },
            text = {
                Text(
                    "日志清理已提交，后台正在执行。稍后重新打开即可看到最新状态。\n\n" +
                        "没有立刻刷新列表，是为了不把旧内容当成「没清掉」再给你看一遍。\n\n" +
                        "点「好」会立即刷新一次；若后台仍未执行完，列表里可能还是旧内容。"
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        clearPending = false
                        // 用户点「好」时可能已经清完：允许主动刷新一次，拿到最新状态
                        reload()
                    }
                ) { Text("好") }
            }
        )
    }

    message?.let { msg ->
        AlertDialog(
            onDismissRequest = { message = null },
            title = { Text("没能分享", fontWeight = FontWeight.Bold) },
            text = { Text(msg) },
            confirmButton = { TextButton(onClick = { message = null }) { Text("知道了") } }
        )
    }
}

/** 日志行级别 → 优先级，用于界面级别过滤。未知级别按可见处理。 */
private val LOG_LEVEL_PRIORITY = mapOf(
    // VERBOSE 与 DEBUG 同为最低档：它是「高频流水」（逐标的/逐请求的成功行），
    // 必须在 ALL 里可见、在 INFO+/WARN+/ERROR 里被滤掉。
    // 不登记的后果见 [isLogLineVisible] 的 `?: return true`：未知级别一律可见，
    // 于是切到 WARN+ 还满屏都是「成功 XXX」——正是本次降噪要消灭的那批行。
    "VERBOSE" to 0, "DEBUG" to 0, "INFO" to 1, "API" to 1, "DB" to 1, "WARN" to 2, "ERROR" to 3
)

/**
 * 轮次索引条：`全部轮次` + 每个 roundId 的 `失败 N / 跳过 N`。
 *
 * 日志里最多几千行、十几轮，横向 chip 比下拉框更快；点已选中的轮次可取消过滤。
 */
@Composable
private fun RoundIndexRow(
    entries: List<LogDiagnostics.RoundIndexEntry>,
    selected: Int?,
    onSelect: (Int?) -> Unit
) {
    if (entries.isEmpty()) return
    LazyRow(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        item {
            FilterChip(
                selected = selected == null,
                onClick = { onSelect(null) },
                label = { Text("全部轮次") }
            )
        }
        items(entries, key = { it.roundId }) { entry ->
            FilterChip(
                selected = selected == entry.roundId,
                onClick = { onSelect(if (selected == entry.roundId) null else entry.roundId) },
                label = { Text("#${entry.roundId} 失败${entry.failures}/跳过${entry.skips}") }
            )
        }
    }
}

/** 取日志行里的轮次号；没有 `[轮次#N]` 前缀时返回 null（非同步路径的日志） */
private fun roundIdOf(line: String): Int? =
    LOG_LINE_ROUND_REGEX.find(line)?.groupValues?.get(1)?.toIntOrNull()

private val LOG_LINE_ROUND_REGEX = Regex("\\[轮次#(\\d+)]")

/**
 * [LogViewerDialog] 一次 `reload()` 在 IO 线程算出来的三个状态值。
 *
 * 打成一个对象是为了「算完再一次性落盘」：读文件、join + 轮次索引、拼报告都在 IO 里
 * 跑完才回来写状态，中途不会出现「正文有了、索引还没算好」这类中间态。
 *
 * @param report 原始收集结果（分享出口要用）
 * @param roundIndex 基于拼好的原始日志算出的轮次索引
 * @param text 界面显示的正文（含环境信息头，崩溃堆栈只留尾部）
 */
private data class LoadedLogReport(
    val report: LogDiagnostics.Report,
    val roundIndex: List<LogDiagnostics.RoundIndexEntry>,
    val text: String
)

/** 匹配 app.log 行的 `[LEVEL/TAG]` 前缀，提取 LEVEL。 */
private val LOG_LINE_LEVEL_REGEX = Regex("^\\[[^\\]]*\\]\\[([A-Z]+)/")

internal enum class LogLevelFilter(val label: String, val minPriority: Int) {
    ALL("全部", 0),
    INFO("INFO+", 1),
    WARN("WARN+", 2),
    ERROR("ERROR", 3)
}

/**
 * 级别过滤：只隐藏低于所选阈值的 app.log 行。
 * 头部（=== ...）、崩溃段、分隔行没有 `[LEVEL/TAG]` 前缀，[LOG_LINE_LEVEL_REGEX] 匹配不到，
 * 始终返回 true（可见），不会被误删。
 */
private fun isLogLineVisible(line: String, filter: LogLevelFilter): Boolean {
    if (filter == LogLevelFilter.ALL) return true
    val m = LOG_LINE_LEVEL_REGEX.find(line) ?: return true
    val prio = LOG_LEVEL_PRIORITY[m.groupValues[1]] ?: return true
    return prio >= filter.minPriority
}

/**
 * 日志正文 → 可见行列表。
 *
 * 纯函数（不碰 Compose、不碰文件），所以能直接在 JVM 单测里钉住过滤语义；
 * 调用方 [LogViewerDialog] 负责把它放进 `Dispatchers.IO`（整段是 O(行数) 的扫描，
 * 上限 23.5MB（文本导出 ≤24MB；完整日志走 zip 诊断包），**绝不能**回组合期跑）。
 *
 * 三级过滤的**顺序与短路条件**必须与改造前逐字一致：
 * 1. 级别：[isLogLineVisible]（无 `[LEVEL/TAG]` 前缀的行始终可见）；
 * 2. 关键词：[keyword] 已由调用方 trim；空串表示不过滤，忽略大小写做包含匹配；
 * 3. 轮次：[roundId] 为 null 表示不过滤；否则只留 `[轮次#N]` 前缀里 N 匹配的行。
 *
 * @param text 已是「界面正文」（含环境信息头 + 崩溃堆栈尾部）
 * @param keyword 已 trim 的关键词，空串 = 不过滤
 * @param roundId 选中的轮次号，null = 全部轮次
 */
internal fun filterLogLines(
    text: String,
    levelFilter: LogLevelFilter,
    keyword: String,
    roundId: Int?
): List<String> = text.split('\n').filter { line ->
    isLogLineVisible(line, levelFilter) &&
        (keyword.isEmpty() || line.contains(keyword, ignoreCase = true)) &&
        (roundId == null || roundIdOf(line) == roundId)
}
