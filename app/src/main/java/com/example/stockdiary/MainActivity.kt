package com.example.stockdiary

import android.os.Bundle
import android.view.Choreographer
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.example.stockdiary.di.LocalAppContainer
import com.example.stockdiary.data.sync.AssetSyncManager
import com.example.stockdiary.ui.navigation.GoldVaultNavHost
import com.example.stockdiary.ui.theme.GoldVaultTheme
import com.example.stockdiary.diagnostics.GlobalExceptionHandler
import com.example.stockdiary.database.DatabaseVersionGuard
import com.example.stockdiary.diagnostics.StartupTrace
import com.example.stockdiary.utils.NotificationPermissionGate

/** 崩溃恢复弹窗的冷却窗口：距上次崩溃小于此时长才弹出恢复提示（毫秒） */
private const val CRASH_RECOVERY_WINDOW_MS = 60_000

/** 高版本数据库（本机数据由更新版本创建）时的阻断页：不展示空库假界面，避免误写/误恢复。 */
@Composable
private fun DatabaseVersionBlockedScreen() {
    Box(
        modifier = Modifier.fillMaxSize().padding(24.dp),
        contentAlignment = Alignment.Center
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(
                text = "数据库版本过高，无法打开",
                style = MaterialTheme.typography.titleLarge
            )
            Text(
                text = "本机数据由更新版本的应用创建，当前安装的版本过旧，无法读取。\n\n" +
                    "磁盘上的原始数据库没有被改动。请安装最新版本应用后继续使用；" +
                    "如已降级，请升级回新版本，或清除应用数据后从备份文件恢复。",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // targetSdk 35（Android 15）强制边到边：系统不再为状态栏/导航栏预留空间，
        // 内容会延伸到系统栏之下。enableEdgeToEdge 把系统栏背景设为透明并关闭
        // decorFitsSystemWindows。系统栏避让由两层 Scaffold 分工，**切勿都用默认 systemBars**：
        // 嵌套 Scaffold 若各算一遍 systemBars，顶部/底部会各多出一大块空白（已修回归）。
        //   - 外层 GoldVaultNavHost Scaffold：WindowInsets.navigationBars（只管底部导航栏）
        //   - 各页面 Scaffold：WindowInsets.statusBars（只管顶部状态栏，bottomBar 交给外层）
        enableEdgeToEdge()

        // 初始化已全部收敛到 StockDiaryApplication.onCreate（AppLogger / 崩溃处理 / DI 容器）。
        // 原先这里还有一份 initializeApp()：重复 init GlobalExceptionHandler + AppLogger。
        // 因 GlobalExceptionHandler.initialize 有幂等守卫、Application 先跑，那次调用是空操作——
        // 已删除。深色/配置变化改由 Compose 经 LocalConfiguration 重组平滑处理，
        // 不再 onConfigurationChanged→recreate()（见 manifest 的 configChanges="uiMode"）。

        setContent {
            val darkTheme = isSystemInDarkTheme()
            val view = LocalView.current
            // 系统栏前景色随主题切换：亮色主题用暗色图标、深色主题用亮色图标，
            // 保证状态栏/导航栏文字始终落在 TopAppBar 同色系背景上清晰可见。
            SideEffect {
                WindowCompat.getInsetsController(window, view).apply {
                    isAppearanceLightStatusBars = !darkTheme
                    isAppearanceLightNavigationBars = !darkTheme
                }
            }

            val dbBlocked = DatabaseVersionGuard.isHighVersionBlocked()
            GoldVaultTheme {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    if (dbBlocked) {
                        DatabaseVersionBlockedScreen()
                        return@Surface
                    }
                    val container = StockDiaryApplication.instance.container
                    var showRecoveryDialog by remember { mutableStateOf(false) }
                    var recoveryMessage by remember { mutableStateOf<String?>(null) }

                    LaunchedEffect(Unit) {
                        val recoveryManager = container.crashRecoveryManager
                        val crashState = recoveryManager.getCrashState()

                        if (crashState.hasCrash && System.currentTimeMillis() - crashState.lastCrashTime < CRASH_RECOVERY_WINDOW_MS) {
                            recoveryMessage = crashState.lastCrashInfo
                            showRecoveryDialog = true
                            recoveryManager.clearCrashState()
                        }
                    }

                    // 局部 val 捕获以便智能转型：recoveryMessage 是 by-remember 委托属性，
                    // 直接判空无法 smart-cast
                    val recoveryMsg = recoveryMessage
                    if (showRecoveryDialog && recoveryMsg != null) {
                        CrashRecoveryDialog(message = recoveryMsg, onDismiss = { showRecoveryDialog = false })
                    }

                    CompositionLocalProvider(LocalAppContainer provides container) {
                        NotificationPermissionGate(activity = this) {
                            GoldVaultNavHost()
                        }
                    }
                }
            }
        }
        // 首帧埋点：setContent 后挂下一帧回调，进程内只记一次（配置变更重建不重复打）。
        Choreographer.getInstance().postFrameCallback { StartupTrace.logFirstFrame() }
    }

    override fun onResume() {
        super.onResume()
        GlobalExceptionHandler.logSafe("Lifecycle", "MainActivity onResume")
    }

    override fun onPause() {
        super.onPause()
        GlobalExceptionHandler.logSafe("Lifecycle", "MainActivity onPause")
    }

    override fun onStop() {
        super.onStop()
        GlobalExceptionHandler.logSafe("Lifecycle", "MainActivity onStop")
        // 退后台取消在途**手动**同步：用户切走后不该留一个挂死的刷新占着信号量与互斥锁，
        // 否则切回来面对的是「恢复后立刻超时截断、只零星更新几个标的」的僵尸轮。
        // 用 onStop 不用 onPause：分屏 / 权限弹窗只触发 onPause，不能误伤正在进行的刷新。
        // 但配置变更（旋屏 / 改字号 / 语言）也会走 onStop —— manifest 只声明了 uiMode，
        // 这类重建不是「用户切走」，取消会把在途刷新整轮掐掉且无提示（转圈莫名停了、数字没变）。
        if (isChangingConfigurations) {
            GlobalExceptionHandler.logSafe("Lifecycle", "MainActivity onStop: 配置变更重建，保留在途刷新")
            return
        }
        // 后台 Worker（传 startTime）从不登记，不受影响。取消后用户下次下拉刷新即可重新同步。
        AssetSyncManager.cancelActiveManualSync("MainActivity onStop，应用进入后台")
    }
}

/**
 * 上次异常退出的恢复弹窗：展示堆栈、支持复制。
 *
 * 从 MainActivity.setContent 内联块抽出——原来整段 AlertDialog 连同一堆全限定名
 * （androidx.compose.material3.Text 等）堆在 Activity 里，既难读又多噪音。
 */
@Composable
private fun CrashRecoveryDialog(
    message: String,
    onDismiss: () -> Unit
) {
    val clipboard = LocalClipboardManager.current
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("应用上次异常退出") },
        text = {
            Text(
                message,
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace,
                modifier = Modifier
                    .heightIn(max = 360.dp)
                    .verticalScroll(rememberScrollState())
            )
        },
        confirmButton = {
            TextButton(
                onClick = {
                    clipboard.setText(AnnotatedString(message))
                    onDismiss()
                }
            ) {
                Text("复制错误信息")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("关闭")
            }
        }
    )
}
