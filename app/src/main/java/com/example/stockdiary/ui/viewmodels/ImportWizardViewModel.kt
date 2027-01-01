package com.example.stockdiary.ui.viewmodels

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.stockdiary.data.repository.AssetRepository
import com.example.stockdiary.utils.AppLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 导入向导 ViewModel 公共基类。
 *
 * 持仓截图、币安、交割单三个导入向导是同一个模式写了三遍：Step 枚举 +
 * UiState + 状态流 + `launch(Dispatchers.IO)` 里 try/catch + 复位保留账户
 * 上下文。本类收掉其中**纯机械**的部分，来源特有的字段与步骤留在子类。
 *
 * ## 托管什么
 * - 状态流管道：`uiState`（读）/ [updateState]（写）
 * - IO 协程 catch 模板 [launchIo]：CancellationException 原样重抛 +
 *   AppLogger.e + 调用方落状态
 * - 已知账户预填 [loadKnownAccounts]
 *
 * ## 不托管什么（刻意，克制优先于整齐）
 * - **Step 枚举与来源特有字段**：三者 Step 取值不同（一码通没有 FETCHING、
 *   交割单多一个 MAPPING），UiState 字段重叠不过半。合成一个大 UiState 或
 *   上 sealed 状态机，只会让每个子类多背一堆用不上的字段和 when 分支——
 *   那是造框架，不是消灭复制粘贴。
 * - **reset() 的保留策略**：持仓截图留账户、币安还留密钥、交割单全清外加
 *   取消防抖 Job。三者差异大于共性，各自写清楚比套模板更好读。
 * - **Factory**：三个构造参数不同，留在各自子类；容器侧调用方式不变。
 */
abstract class ImportWizardViewModel<S>(initialState: S) : ViewModel() {

    /**
     * 子类 UiState 的单一事实来源（审计 P3-4：收私有，子类读走 [uiState].value、
     * 写走 [updateState]，不再直接摸可变流）。
     */
    private val _uiState = MutableStateFlow(initialState)

    /** 暴露给 UI 的状态流。UI 收集到的仍是各子类的 UiState 类型，字段与迁移前一致 */
    val uiState: StateFlow<S> = _uiState.asStateFlow()

    /** 当前在途 IO 协程句柄。用于取消（关弹窗/离开时）与取消回归测试。 */
    protected var activeJob: Job? = null

    /** 所有状态写入口。集中一处，便于日后统一加日志或断言 */
    protected fun updateState(transform: (S) -> S) {
        _uiState.update(transform)
    }

    /**
     * 统一的 IO 协程模板，取代三个 VM 里重复了十几遍的：
     * ```
     * viewModelScope.launch(Dispatchers.IO) {
     *     try { ... }
     *     catch (e: CancellationException) { throw e }
     *     catch (e: Exception) { AppLogger.e(...); _uiState.update { ... } }
     * }
     * ```
     *
     * @param logTag 日志 tag，按类名字面量（项目惯例）
     * @param logMessage 失败日志文案。日志写给排障的人，可与界面提示不同
     * @param onError 把异常落成用户可见的状态；界面文案在这里说清楚
     * @param onCancel 协程被取消时回调（默认空）。用于复位进度态——
     *   取消不吞（仍原样重抛 CancellationException，守项目铁律），只是多复位一次，
     *   避免拉取/写入进行中关弹窗导致 `fetching`/`recognizing`/`committing`/step
     *   永久卡住、弹窗停在转圈页。
     * @param block 业务主体，在 Dispatchers.IO 上执行。**必须放在最后**：
     *   调用方用 `) { … }` 尾随 lambda 传它，尾随 lambda 永远绑给最后一个参数，
     *   若把它放在带默认值的 `onCancel` 之前，`) { … }` 会被误绑到 `onCancel` 导致编译失败。
     */
    protected fun launchIo(
        logTag: String,
        logMessage: (Exception) -> String,
        onError: (Exception) -> Unit,
        onCancel: () -> Unit = {},
        block: suspend () -> Unit,
    ) {
        // P2-09（2026-12-31）：同一向导同一时刻只允许一轮在途 IO。
        // 启动新 IO 前先取消上一轮并作废它的回调代际——否则旧解析/旧识别的结果晚到，
        // 会覆盖新一轮刚写入的状态（典型现场：切编码后立刻点下一步，预览按旧编码生成；
        // 或连续选两张图，前一张的识别结果后到把后一张的预览覆盖）。
        // 注意顺序：cancelActiveJob 先递增 resetEpoch 再取消，旧协程的 onCancel/onError
        // 因代际不符被作废；本次的 myEpoch 取的是递增后的新值。
        cancelActiveJob()
        val myEpoch = resetEpoch.get()
        activeJob = viewModelScope.launch(Dispatchers.IO) {
            try {
                block()
            } catch (e: CancellationException) {
                // 必须第一个 catch：吞掉取消会出诡异的跨线程 bug（项目铁律）
                // 取消时先复位进度态再原样重抛——复位避免弹窗卡在转圈，
                // 重抛则不吞取消（调用方仍感知到取消）。
                // 但若这一轮已被 reset 作废（代际不符），就不要再改状态。
                if (resetEpoch.get() == myEpoch) onCancel()
                throw e
            } catch (e: Exception) {
                AppLogger.e(logMessage(e), e, logTag)
                if (resetEpoch.get() == myEpoch) onError(e)
            }
        }
    }

    /**
     * 作废在途 IO 的回调代际号。
     *
     * 取消是**异步**的：`cancel()` 返回时被取消的协程还没跑完 catch 块。
     * 若 reset 先复位了状态、该协程随后执行 `onCancel` 又写一遍，
     * 重开的对话框就会落在上一轮的中间态（币安空白预览页 / 交割单 0 行）。
     */
    protected val resetEpoch = java.util.concurrent.atomic.AtomicInteger(0)

    /** 取消当前在途 IO 协程。关弹窗/离开时调用，避免陈旧结果回头覆盖 [reset]。 */
    protected fun cancelActiveJob() {
        // 先递增代际：让被取消协程的 onCancel/onError 全部作废
        resetEpoch.incrementAndGet()
        activeJob?.cancel()
        activeJob = null
    }

    /**
     * 读库里已有的账户名，供界面做快捷选择。
     *
     * 查询失败降级为空列表：预填不成功不该挡住导入本身。
     */
    protected suspend fun loadKnownAccounts(repository: AssetRepository): List<String> =
        withContext(Dispatchers.IO) {
            try {
                repository.getAllAccounts()
            } catch (e: CancellationException) {
                // 必须第一个 catch：吞掉取消会出诡异的跨线程 bug（项目铁律）
                throw e
            } catch (e: Exception) {
                AppLogger.e("loadKnownAccounts 失败，降级为空列表", e, "ImportWizardViewModel")
                emptyList()
            }
        }.filter { it.isNotBlank() }
}
