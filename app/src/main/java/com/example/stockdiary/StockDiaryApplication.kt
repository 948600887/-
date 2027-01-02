package com.example.stockdiary

import android.app.Activity
import android.app.Application
import android.os.Bundle
import com.example.stockdiary.database.DatabaseVersionGuard
import com.example.stockdiary.database.StockDatabase
import com.example.stockdiary.di.AppContainer
import com.example.stockdiary.network.EastmoneySkillApi
import com.example.stockdiary.network.FundAPI
import com.example.stockdiary.network.FundHoldingAPI
import com.example.stockdiary.network.FundHoldingAttemptLedger
import com.example.stockdiary.network.FundHoldingDiskStore
import com.example.stockdiary.network.QdiiFundHoldingsApi
import com.example.stockdiary.network.Sp500ProxyApi
import com.example.stockdiary.network.Sp500ProxyDiskStore
import com.example.stockdiary.network.UnifiedPriceService
import com.example.stockdiary.utils.AppExitInfoLogger
import com.example.stockdiary.utils.AppLogger
import com.example.stockdiary.diagnostics.CrashRecoveryManager
import com.example.stockdiary.data.price.ExchangeRateManager
import com.example.stockdiary.diagnostics.GlobalExceptionHandler
import com.example.stockdiary.diagnostics.LogDiagnostics
import com.example.stockdiary.diagnostics.NotificationHelper
import com.example.stockdiary.diagnostics.StartupTrace
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * 应用入口：只做三件事——**同步初始化 → 起编排器 → 注册生命周期回调**。
 *
 * ## 启动编排去哪了
 *
 * 原来这里有 17 个私有方法 + 两段 `scope.launch`（约 594 行）直接写着启动顺序。
 * 顺序藏在 `onCreate` 的语句次序里，只能靠**读源码文本**验证（两个测试类里一半断言是
 * `indexOf` 比大小），而且它只证明「写了这个顺序」，不证明「真的按这个顺序执行」。
 *
 * 现在拆成两层：
 * - `data/sync/StartupSteps.kt` —— 顺序（`startupRepairPlan()` 的 id 列表），零 Android 依赖，
 *   JVM 可直测；`StartupPlanTest` 用一手写 recorder 断言「实际调用序列 == 声明序列」。
 * - [StartupOrchestrator] —— 实现体，17 个方法体逐字搬过去。
 *
 * **本文件不再持有业务实现**：新增启动动作请加 `StartupSteps` 的一个方法与一条
 * `StartupStep`，别再往 `onCreate` 里堆语句。
 */
class StockDiaryApplication : Application() {

    lateinit var container: AppContainer
        private set

    // 应用级协程作用域：SupervisorJob 保证子协程失败不影响其他任务。
    // 与 StartupOrchestrator 复用同一个实例；onTerminate 仅模拟环境会调用（真机不触发），
    // 退后台取消在途手动/补刷走 MainActivity.onStop → AssetSyncManager.cancelActiveManualSync。
    // 显式挂协程兜底处理器：Dispatchers.IO/Default 上的未捕获异常（含 Error）也会同步落盘，
    // 不再只依赖线程默认处理器这一条路径。
    private val applicationScope = CoroutineScope(
        SupervisorJob() + Dispatchers.IO + GlobalExceptionHandler.coroutineExceptionHandler("applicationScope")
    )

    override fun onCreate() {
        super.onCreate()
        instance = this
        // 日志尽早初始化：下面 GlobalExceptionHandler.initialize 内部、以及应用启动日志都要用它。
        // 原先 AppLogger.init 放在 MainActivity，导致 Application 阶段的日志早于初始化而被丢弃。
        AppLogger.init(this, debug = BuildConfig.DEBUG)
        // 崩溃处理必须挂在 Application 级且最早初始化（不能随其他初始化一起下沉后台）：
        // 只在 MainActivity 初始化时，启动早期崩溃无人记录。
        // GlobalExceptionHandler.initialize 有 isInitialized 幂等保护，MainActivity 重复调用无副作用。
        // 崩溃详情（含完整堆栈）由 handler 内部直接 recordCrash，这里不需要再传 onCrash。
        GlobalExceptionHandler.initialize(this)
        // 伴生 init 只设置 appContext；实例 init 才会真正打开 SharedPreferences 并加载崩溃状态，
        // 漏掉它 recordCrash 会因 prefs=null 静默空转（崩溃恢复功能等于不存在）。
        CrashRecoveryManager.init(this)
        CrashRecoveryManager.getInstance().init(this)
        // 数据库版本预检（只做一次）：高版本库不打开、不迁移、不覆盖；置位阻断标记让
        // MainActivity 显示阻断页，同时下面跳过启动修复/调度，避免把内存库写入当保存成功。
        val diskDbAllowed = DatabaseVersionGuard.prepareBeforeOpen(
            this,
            StockDatabase.SUPPORTED_VERSION
        )
        // 进程启动基准（距真实进程 fork）：与下面会话头/首帧/15 步耗时一起拆启动时间线。
        StartupTrace.logProcessBaseline()
        // 会话标记：每次启动写一条带环境信息的日志——诊断报告里能看出第几次启动、
        // 装的什么版本、什么机型系统（从前报告头部只有生成时间和行数，看不出环境）
        AppLogger.i("会话开始 · ${LogDiagnostics.environmentInfo(this)}", "AppInit")
        // 以下两项都是可延后的诊断/幂等清理，下沉到后台 IO，避免占用主线程启动窗口：
        // - 上一次进程若是被系统/native 杀掉（没有 Java 堆栈、没有崩溃报告），
        //   从 ApplicationExitInfo 打一行退出原因/时间戳摘要；
        // - 「每日查看提醒」已下线：旧版本注册的 AlarmManager 闹钟不会随应用升级消失，
        //   启动时取消残留闹钟、删除旧通知渠道与旧偏好键（幂等，清完后后续启动为空转）。
        applicationScope.launch {
            AppExitInfoLogger.logPreviousExitSummary(this@StockDiaryApplication)
        }
        applicationScope.launch {
            NotificationHelper.cleanupRemovedDailyReminder(this@StockDiaryApplication)
        }
        container = AppContainer(this)
        // 妙想 Skill 的用户覆盖 Key 必须在第一次取价前加载：候选链/体检都直接读
        // EastmoneySkillApi.isApiKeyConfigured()。为空时 effectiveApiKey() 回落 BuildConfig，
        // 未配置用户的既有行为不变。
        // 2027-01-02：EncryptedSharedPreferences.create() 会触发 Keystore 初始化，改到后台 IO
        // 懒加载（SkillCredentialsManager 的 prefs 也改为 lazy）；所有首次取价/候选链入口
        // 通过 awaitUserApiKeyLoaded() 等待就绪，保证「第一次取价前 key 已应用」的时序不变。
        EastmoneySkillApi.startUserApiKeyLoad(applicationScope) {
            container.skillCredentialsManager.loadApiKey()
        }
        // 行情门面初始化：STOCK/场内基金分支委托 data/price/StockDataManager
        // （多源容错策略），必须在第一次取价之前注入，否则该分支返回失败
        UnifiedPriceService.init(this)
        // 场外基金净值持久化缓存：把净值（含公布日）落进 Room，进程被系统回收后
        // 下次刷新直接读库复用，不再重下那份 0.5~2MB 的历史净值文件。
        // 未注入时 FundAPI 自动降级为纯内存缓存，不会 NPE。
        FundAPI.init(container.fundNavCacheStore)
        // 持仓快照落盘（一只一个 JSON）：进程被杀后下次打开直接读回，有效期按披露期判。
        // 未注入时 FundHoldingAPI 自动降级为纯内存，不会 NPE；不碰 Room、不改库版本。
        FundHoldingAPI.init(FundHoldingDiskStore(filesDir), FundHoldingAttemptLedger(filesDir))
        // QDII 基金中基金季报底层基金缓存（证监会 XBRL）：同样只落文件、不碰 Room。
        QdiiFundHoldingsApi.init(filesDir)
        // 标普500 代理权重（IVV 持仓 csv）落盘：冷启动 / 断网时仍能展示，7 天后强制回源。
        // 同样不碰 Room、不改库版本；未注入时自动降级为纯内存。
        Sp500ProxyApi.init(Sp500ProxyDiskStore(filesDir))

        // 读回上次持久化的 live 汇率（毫秒级 SharedPreferences 读，与
        // CrashRecoveryManager.init 同一模式）：此后 getRate 拿到的就是
        // 上次联网结果，离线 / 进程重启不退回静态默认值
        ExchangeRateManager.init(this)

        AppLogger.i("应用启动，DI容器已初始化", "StockDiaryApplication")

        // 编排器复用 applicationScope 实例（理由见字段 KDoc）；传 this（Application）而不是
        // 任何 Activity —— PriceSyncCoordinator / 各 Scheduler 拿到的必须是不泄漏的 context。
        if (!diskDbAllowed) {
            AppLogger.w(
                "数据库版本高于当前支持的 ${StockDatabase.SUPPORTED_VERSION}：跳过启动修复、调度与后台任务，界面走阻断页",
                "AppInit"
            )
            return
        }

        val orchestrator = StartupOrchestrator(container, this, applicationScope)

        // 注册位置从 onCreate 开头挪到这里（**行为不变**，但值得写明）：
        // 回调体只转调 orchestrator，而 orchestrator 依赖 container，必须在初始化之后才能建。
        // 顺带消掉一个隐患：原来注册在 `AppLogger.init` 之前，若这期间真有 Activity 启动，
        // 补刷会在 container 还没建好时被触发。
        registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {

            /**
             * **冷启动补刷的唯一触发点。**
             *
             * 不能换成 `Application.onCreate`：后者在 WorkManager 拉起后台进程时同样会执行，
             * 会和 Worker 自己的同步并发跑两轮全量（514 风险）。也不能换成 onResume：那样
             * 每次回到前台都过一遍判断。每进程只跑一次的守卫在
             * [StartupOrchestrator.onFirstForeground] 里。
             */
            override fun onActivityStarted(activity: Activity) {
                orchestrator.onFirstForeground()
            }

            override fun onActivityStopped(activity: Activity) = Unit
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
            override fun onActivityResumed(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        })

        // 汇率刷新（独立协程）→ 修复序列 15 步 → join → 歧义探测。
        // 顺序本身在 data/sync/StartupSteps.kt；这里只负责把协程起起来，同步返回，
        // 保持 onCreate 不阻塞首屏的既有性质。
        orchestrator.launchBackgroundWork()
    }

    override fun onTerminate() {
        applicationScope.cancel()
        super.onTerminate()
    }

    companion object {
        lateinit var instance: StockDiaryApplication
            private set
    }
}
