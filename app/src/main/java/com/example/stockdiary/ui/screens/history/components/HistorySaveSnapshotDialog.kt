package com.example.stockdiary.ui.screens.history.components

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.stockdiary.database.Asset
import com.example.stockdiary.ui.theme.AppTheme
import com.example.stockdiary.utils.PortfolioTotals
import com.example.stockdiary.utils.format

@Composable
fun HistorySaveSnapshotDialog(
    assets: List<Asset>,
    isSaving: Boolean,
    warnIntradayPrice: Boolean,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit
) {
    // 负债口径与首页/持仓/导出/快照落库统一走 PortfolioTotals：
    // 负余额借币算负债而不是负资产，分项与保存后的快照对得上。
    val totals = PortfolioTotals.of(assets)
    val totalValue = totals.totalAssets
    val totalLiabilities = totals.totalLiabilities
    val netAssets = totals.netAssets

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("保存快照") },
        text = {
            Column {
                Text("确定要保存当前资产快照吗？")
                if (warnIntradayPrice) {
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        "当前价格可能不是今日收盘价：交易日盘中/隔夜价，或非交易日复用的上一交易日价。" +
                            "保存后会被记为今日快照。",
                        color = MaterialTheme.colorScheme.error
                    )
                }
                Spacer(modifier = Modifier.height(8.dp))

                Text("净资产: ¥${netAssets.format(2)}", fontWeight = FontWeight.Bold)
                if (totalLiabilities > 0) {
                    Text("负债: ¥${totalLiabilities.format(2)}", color = AppTheme.colors.profitGreen)
                }
                Text("总资产: ¥${totalValue.format(2)}")
            }
        },
        confirmButton = {
            Button(
                onClick = onConfirm,
                enabled = !isSaving
            ) {
                if (isSaving) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(16.dp),
                        strokeWidth = 2.dp
                    )
                } else {
                    Text("保存")
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        }
    )
}
