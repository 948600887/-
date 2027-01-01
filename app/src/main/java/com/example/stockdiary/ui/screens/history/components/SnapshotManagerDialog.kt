package com.example.stockdiary.ui.screens.history.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.example.stockdiary.data.calculator.SnapshotAmountInput
import com.example.stockdiary.database.AssetSnapshot
import com.example.stockdiary.ui.theme.AppTheme
import com.example.stockdiary.utils.format
import com.example.stockdiary.utils.formatDateLabel
import com.example.stockdiary.utils.toLocalDate
import com.example.stockdiary.utils.toProfitDisplay
import com.example.stockdiary.ui.theme.profitColor
import java.time.temporal.ChronoUnit

/**
 * 快照管理：按日期倒序列出历史快照，行内可编辑、用当前持仓重存、删除。
 *
 * 入口只在历史页右上角；趋势图不承担编辑入口。
 * 三个操作都必须二次确认——编辑逐项列出新旧值，重存会用当前持仓覆盖历史点
 * （汇率按重存时刻冻结）。
 */
@Composable
fun SnapshotManagerDialog(
    snapshots: List<AssetSnapshot>,
    onDelete: (String) -> Unit,
    onResave: (String) -> Unit,
    onUpdate: (String, SnapshotAmountInput) -> Unit,
    onDismiss: () -> Unit,
    isOperating: Boolean = false,
    operationError: String? = null,
    operationNotice: String? = null
) {
    // HST-01：只保存可序列化的 date/动作类型/编辑目标日期，旋屏重建后确认框与编辑框能复原
    // （PendingAction / AssetSnapshot 本身不进 Bundle；编辑目标按 date 从列表反查）。
    var pendingActionKind by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingActionDate by rememberSaveable { mutableStateOf<String?>(null) }
    val pendingAction = pendingActionDate?.let { date ->
        when (pendingActionKind) {
            ACTION_DELETE -> PendingAction.Delete(date)
            ACTION_RESAVE -> PendingAction.Resave(date)
            else -> null
        }
    }
    var editingDate by rememberSaveable { mutableStateOf<String?>(null) }
    val editingSnapshot = editingDate?.let { date -> snapshots.firstOrNull { it.date == date } }
    val clearPending = {
        pendingActionKind = null
        pendingActionDate = null
    }

    // HST-02：操作在途时不允许用返回键/点外部关闭弹窗（否则结果回执丢失且可能串到下次打开）
    Dialog(
        onDismissRequest = { if (!isOperating) onDismiss() },
        properties = DialogProperties(
            dismissOnBackPress = !isOperating,
            dismissOnClickOutside = !isOperating
        )
    ) {
        Surface(
            shape = MaterialTheme.shapes.large,
            color = AppTheme.colors.surface,
            // 深色下不做 tonal 抬升：surfaceTint 是品牌绿，6dp 会把 #121212 叠成偏绿的灰，
            // 看起来「不是暗色」。浅色维持 6dp，外观零变化。
            tonalElevation = if (AppTheme.colors.isDark) 0.dp else 6.dp
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text(
                    text = "快照管理",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "按日期倒序。重存会使用当前持仓覆盖该历史点。",
                    style = MaterialTheme.typography.bodySmall,
                    color = AppTheme.colors.onSurfaceVariant
                )
                // 管理动作的错误/成功回执必须画在弹窗内：页面级 Snackbar 会被前台
                // 模态弹窗的遮罩盖住，用户只看到「点了没反应」。
                if (operationError != null) {
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = operationError,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
                if (operationNotice != null) {
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = operationNotice,
                        style = MaterialTheme.typography.bodySmall,
                        color = AppTheme.colors.primary
                    )
                }
                if (isOperating) {
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = "处理中…",
                        style = MaterialTheme.typography.bodySmall,
                        color = AppTheme.colors.onSurfaceVariant
                    )
                }
                Spacer(modifier = Modifier.height(12.dp))

                if (snapshots.isEmpty()) {
                    Box(
                        modifier = Modifier.fillMaxWidth().height(120.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            "暂无快照",
                            style = MaterialTheme.typography.bodyMedium,
                            color = AppTheme.colors.onSurfaceVariant
                        )
                    }
                } else {
                    // normalizeForDisplay 是升序；展示反转为倒序，涨跌仍用升序里的前一条。
                    //
                    // 用 `asReversed()`（List 的**视图**，不拷贝）+ `key = { it.date }`：
                    //  - 原来的 `items(ascending.indices.reversed().toList())` 每次重组都新建
                    //    一个 List<Int>，且删掉一条后下标整体前移 → 可见区整段重建（行内
                    //    的展开态/编辑态全部丢）;
                    //  - date 是业务唯一键：managerSnapshots 走 SnapshotAnalyzer.normalizeForDisplay，
                    //    里面 `distinctBy { it.date }` 已保证同日只有一条（同日多行的存量数据由
                    //    AssetRepository.repairDuplicateSnapshots 清掉），所以不会撞 key。
                    //
                    // `previous`（涨跌的基准）在**倒序视图**里是当前行的下一条：
                    // 原逻辑 `ascending[index - 1]` 等价于 `descending[i + 1]`。
                    // 用 itemsIndexed 只为取这个邻位，不再依赖下标做 key。
                    val ascending = snapshots
                    val descending = ascending.asReversed()
                    LazyColumn(modifier = Modifier.heightIn(max = 420.dp)) {
                        itemsIndexed(
                            items = descending,
                            key = { _, snapshot -> snapshot.date }
                        ) { index, snapshot ->
                            val previous = descending.getOrNull(index + 1)
                            SnapshotManagerRow(
                                snapshot = snapshot,
                                previous = previous,
                                enabled = !isOperating,
                                onEdit = { editingDate = snapshot.date },
                                onDelete = {
                                    pendingActionKind = ACTION_DELETE
                                    pendingActionDate = snapshot.date
                                },
                                onResave = {
                                    pendingActionKind = ACTION_RESAVE
                                    pendingActionDate = snapshot.date
                                }
                            )
                            HorizontalDivider(color = AppTheme.colors.outlineVariant)
                        }
                    }
                }

                Spacer(modifier = Modifier.height(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End
                ) {
                    TextButton(onClick = onDismiss, enabled = !isOperating) { Text("关闭") }
                }
            }
        }
    }

    pendingAction?.let { action ->
        AlertDialog(
            onDismissRequest = { if (!isOperating) clearPending() },
            title = { Text(if (action is PendingAction.Delete) "删除快照" else "重存快照") },
            text = {
                Text(
                    if (action is PendingAction.Delete) {
                        "确定删除 ${action.date} 的快照？该日数据将从历史页消失。"
                    } else {
                        "确定用当前持仓覆盖 ${action.date} 的快照？当天原有数据会被替换。"
                    }
                )
            },
            confirmButton = {
                TextButton(
                    enabled = !isOperating,
                    onClick = {
                        if (isOperating) return@TextButton
                        when (action) {
                            is PendingAction.Delete -> onDelete(action.date)
                            is PendingAction.Resave -> onResave(action.date)
                        }
                        clearPending()
                    }
                ) {
                    Text(if (action is PendingAction.Delete) "删除" else "重存")
                }
            },
            dismissButton = {
                TextButton(
                    enabled = !isOperating,
                    onClick = { clearPending() }
                ) { Text("取消") }
            }
        )
    }

    editingSnapshot?.let { snapshot ->
        SnapshotEditDialog(
            snapshot = snapshot,
            onDismiss = { editingDate = null },
            onConfirm = { input ->
                onUpdate(snapshot.date, input)
                editingDate = null
            }
        )
    }
}

private const val ACTION_DELETE = "delete"
private const val ACTION_RESAVE = "resave"

private sealed interface PendingAction {
    val date: String

    data class Delete(override val date: String) : PendingAction
    data class Resave(override val date: String) : PendingAction
}

@Composable
private fun SnapshotManagerRow(
    snapshot: AssetSnapshot,
    previous: AssetSnapshot?,
    enabled: Boolean,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    onResave: () -> Unit
) {
    // 与上一条**已有**快照的差。缺日时它跨了不止一天，文案必须把跨度说出来，
    // 否则「当日涨跌」会把三天的变化说成一天——显示层误导，不是数据错误。
    val dailyChange = previous?.let { snapshot.netAssets - it.netAssets }
    val dailyRate = previous?.takeIf { it.netAssets > 0 }
        ?.let { (snapshot.netAssets - it.netAssets) / it.netAssets * 100 }
    val spanDays = previous?.let { prev ->
        val prevDate = prev.date.toLocalDate()
        val currDate = snapshot.date.toLocalDate()
        if (prevDate != null && currDate != null) {
            ChronoUnit.DAYS.between(prevDate, currDate).toInt()
        } else {
            null
        }
    }
    // 相邻日（或日期是脏数据）沿用「当日涨跌」；跨多日改成「较 MM-dd · 跨 N 天」，
    // 日期解析不出来时退回「较上一条快照」，绝不把多日变化标成当日。
    val changeLabel = when {
        previous == null -> "当日涨跌"
        spanDays == null -> "较上一条快照"
        spanDays <= 1 -> "当日涨跌"
        else -> "较 ${previous.date.formatDateLabel()} · 跨 $spanDays 天"
    }

    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = snapshot.date,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium
            )
            Text(
                text = "净资产 ¥${snapshot.netAssets.format(2)}",
                fontSize = 12.sp,
                color = AppTheme.colors.onSurfaceVariant
            )
            Text(
                text = when {
                    dailyChange == null -> "$changeLabel —"
                    dailyRate == null -> "$changeLabel ${dailyChange.toProfitDisplay("¥")}"
                    else -> "$changeLabel ${dailyChange.toProfitDisplay("¥")} " +
                        "(${if (dailyRate >= 0) "+" else ""}${dailyRate.format(2)}%)"
                },
                fontSize = 12.sp,
                color = if (dailyChange != null) dailyChange.profitColor() else AppTheme.colors.onSurfaceVariant
            )
        }
        TextButton(onClick = onEdit, enabled = enabled) { Text("编辑", fontSize = 12.sp) }
        TextButton(onClick = onResave, enabled = enabled) { Text("重存", fontSize = 12.sp) }
        TextButton(onClick = onDelete, enabled = enabled) {
            Text("删除", fontSize = 12.sp, color = MaterialTheme.colorScheme.error)
        }
    }
}
