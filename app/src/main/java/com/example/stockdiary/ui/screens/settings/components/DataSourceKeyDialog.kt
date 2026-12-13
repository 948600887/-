package com.example.stockdiary.ui.screens.settings.components

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/**
 * 数据源 API Key 的输入弹窗（扶摇 / 妙想共用）。
 *
 * - 输入框**不回填**已保存的 Key，只在标题下显示掩码；避免把完整密钥重新塞进 UI 状态。
 * - [emptySaveHint] 非空时允许空串保存（妙想：空 = 清除覆盖、回落内置 Key）；
 *   扶摇不传它，空串只能走「清除」。
 */
@Composable
fun DataSourceKeyDialog(
    title: String,
    description: String,
    configuredMask: String?,
    onSave: (String) -> Boolean,
    onClear: (() -> Boolean)?,
    onDismiss: () -> Unit,
    emptySaveHint: String? = null
) {
    var value by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column {
                Text(description, style = MaterialTheme.typography.bodySmall)
                if (configuredMask != null) {
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        "当前：$configuredMask",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Spacer(modifier = Modifier.height(10.dp))
                OutlinedTextField(
                    value = value,
                    onValueChange = {
                        value = it
                        error = null
                    },
                    label = { Text("API Key") },
                    placeholder = { Text("粘贴 API Key") },
                    singleLine = true,
                    isError = error != null,
                    supportingText = error?.let { message -> { Text(message) } }
                )
                if (emptySaveHint != null) {
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        emptySaveHint,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    if (onSave(value)) onDismiss() else error = "保存失败，请重试"
                },
                enabled = value.isNotBlank() || emptySaveHint != null
            ) {
                Text("保存")
            }
        },
        dismissButton = {
            Column {
                if (onClear != null) {
                    TextButton(
                        onClick = {
                            if (onClear()) onDismiss() else error = "清除失败，请重试"
                        }
                    ) {
                        Text("清除", color = MaterialTheme.colorScheme.error)
                    }
                }
                TextButton(onClick = onDismiss) { Text("取消") }
            }
        }
    )
}
