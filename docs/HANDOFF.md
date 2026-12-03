# 交接板 · 当前状态（一页，常改）

> 本页只放「现在是什么状态」与最近交接。历史流水已归档到
> [docs/history/HANDOFF-流水-2026-11-09至2026-11-30.md](history/HANDOFF-流水-2026-11-09至2026-11-30.md)（只读，不再追加）。
> **审查结论不写这里**，统一放 [`docs/reviews/`](reviews/)；实施前在本页写授权记录。
> 事实来源是 `git log`；本页只写机器看不出来的：为什么、坑、验证边界。

## 当前认领（开工写一行，收工删自己那行）

| AI（git user.name） | 开始时间 | 正在改的文件 / 模块 | 备注 |
|---|---|---|---|
| _(空，无在途认领)_ | | | |

## 当前状态（2026-12-03 09:30）

- `HEAD` = `8a7bd94`；工作区仅 `docs/方案-收盘后刷新与快照口径.md`、`tools/__pycache__/` 未跟踪（非本任务）。
- 四项设计债已按序提交：`f5edbb1`（重试/熔断收敛）、`4b95d0a`（价格 TTL 统一）、`36ace56`（删 SourceRegistry 空壳）、`d3dc9c6`（巨型类行为等价外提）。
- `ca37c47`：非交易日快照闸门 + 行情 as-of 日期（HANDOFF 已知边界 ③），详见下方最近交接。
- 另有会话提交 `87e80ac`（21:30 收盘补偿窗口），本轮未触碰 `PriceSyncWorker` / `PriceSyncScheduler` / 快照链路。
- 门禁：`check_gate.sh` 全绿 **2144 例 / 0 失败 / 0 错误 / 0 跳过 / 195 个结果文件**（`GATE_EXIT=0`）。
- 最新出包基线：`releases/GoldVault-1.0.0-release-arm64-v8a-8a7bd94.apk`（26,853,786B，SHA-256 `b0a2925f…e97e65`），包含截至 `8a7bd94` 的全部改动；旧 `950df64` 包已删。
- 协作协议：单主清单、验证分级、审查结论归属见根目录 [`AGENTS.md`](../AGENTS.md)。
- 本机 = `main` 持有者；另一台机器在自有分支提交，不直接改 `main`（详见下节，待对方执行）。

## 给对方的话（另一台机器）— 待对方执行

- [ ] **待对方执行**：`git config user.name "AI-B"`（只配本仓库，别用 `--global`；`git log --format='%h %an %s'` 才能分清谁改的）。
- [ ] **待对方执行**：在自有分支提交（如 `ai-b/<主题>`），不直接改 `main`；完成后再由本机合并或开 PR。
- [ ] **待对方执行**：`git config core.autocrlf false`。仓库已用 `.gitattributes` 统一 LF，这一项不设会重新引入换行噪声。

## 最近交接

### 2026-12-03 09:30 · 齐活林（本机）— 出包：`8a7bd94`（四项设计债 + 两处 fix）

- **包内容**：相对上一包 `950df64` 多 9 笔（3 笔 docs + 2 笔 fix + 4 笔重构）：`87e80ac`（21:30 补偿窗口 + 旧净值不再刷 lastSyncTime）、`f5edbb1`（失败分类/三态熔断/重试收敛）、`4b95d0a`（价格 TTL 统一 + 清缓存注册制）、`36ace56`（删 SourceRegistry 空壳）、`d3dc9c6`（巨型类行为等价外提）、`ca37c47`（非交易日快照闸门 + 行情 as-of 日期）。生产代码 48 文件、+2295/-1377 行；这 6 笔提交时都只做了 compile + 针对性单测，**未跑全量门禁**。
- **门禁**：出包前补跑 `check_gate.sh` 全绿 **2144 例 / 0 失败 / 0 错误 / 0 跳过 / 195 XML**，显式 `GATE_EXIT=0`。后台任务状态照旧误报 failed（连续第三次遇到），以退出码和 XML 为准。
- **出包校验**：`assembleRelease -PabiFilter=arm64-v8a` BUILD SUCCESSFUL（8m05s）→ dex 压回 DEFLATED → `zipalign -p -f 4`（签名前）→ debug keystore 签名 → `apksigner verify`。v3 有效、`zipalign -c -P 4 4` 通过、native-code 仅 `arm64-v8a`、`classes*.dex` DEFLATED、`resources.arsc` STORED、证书 Android Debug。
- **同体积坑第二次出现**：新包与上一包体积**又是**恰好 26,853,786B。用 SHA 不同（`b0a2925f…` vs `e3c2aa4d…`）+ dex 多 14,332 字节 + 新类名 `TradingCalendar`/`QuoteAsOfStore`/`PriceFreshnessPolicy`/`ThreeStateCircuitBreaker` 与「非交易日」字符串只在新包，确认真新包。已把这条写进长期记忆，以后按此流程核。
- **清理**：`releases/` 只留本包，旧 `950df64` 包与 `*.idsig` 已删。
- **真机验证边界（未做，按偏好不提醒）**：`ca37c47` 的周末/节假日后台轮与 15:10 是否不再落点；腾讯报价日归一、美股 as-of 回落；四项重构的网络/缓存行为等价性。

### 2026-12-03 · 小伍（本机）— 非交易日快照闸门 + 行情 as-of 日期

- **为什么**：已知边界 ③「周末/节假日仍可能生成与周五等值的自动点」。后台 Worker 在非交易日照跑，缓存复用的上一个交易日的价会被当成今天刷新过，15:10 兜底再落一个等值点，历史曲线出现一串平点。
- **改法**：新增 `TradingCalendar`（周末 + 上交所 2024–2026 休市表），把「今天是交易日」加进共享闸门 `isSnapshotGateOpen`，后台 / 15:10 / 冷启动 / 手动刷新与导入四条链路一次收口；新增 `QuoteAsOfStore` 记录股票报价日与基金 `navDate`，`hasPriceAfterMarketClose` 优先按 as-of 判断「今天有收盘价」，缺失时回落 `lastSyncTime`；15:10 Worker 改走 `shouldCreateColdStartSnapshot`，与冷启动完全同一口径。历史页显式保存与手动修正标记保护未动。
- **坑**：
  - 腾讯 A 股报价日是紧凑 `yyyyMMddHHmmss`，必须经 `StockDataManager.normalizeQuoteDate` 归一成 `yyyy-MM-dd`，否则 as-of 永不等于今天，腾讯源用户会永久失去 15:10/冷启动兜底点。
  - 美股报价日按美东交易日，不能和北京时间的「今天」做等值比较；`hasPriceAfterMarketClose` 对美股回落 `lastSyncTime`。
  - 内置休市表只覆盖 2024–2026，跨年后需补下一年公告；表外年份按普通工作日处理，不猜未来日期。
  - 取舍：QDII 等净值滞后一天的组合，在净值未更新到当天时不会自动落点（宁可留缺口，不拿旧净值造点）。
- **验证边界**：`:app:compileDebugKotlin` 通过；针对性单测 115 例全绿（TradingCalendar 6 / SyncSnapshotPolicy 18 / CloseRefreshPolicy 29 / SyncSnapshotWriteGuard 6 / AutoSnapshotPolicy 22 / AssetSyncManager 20 / StockDataManager 11 / QuoteDateNormalizer 3），0 失败 0 跳过。**未跑全量 `check_gate.sh`**；真机需验证周末/节假日后台轮与 15:10 是否不再落点。

### 2026-12-02 · 小伍（本机）— 四项设计债：重试/熔断、价格 TTL、SourceRegistry、巨型类

- **为什么**：失败分类/熔断/重试散在多层、价格 TTL 有多个口径与死常量、SourceRegistry 是无引用空壳、三个巨型类职责过载。本轮按 P0→P3 逐项收敛，四项各一笔提交、行为等价。
- **四笔提交**：
  - `f5edbb1`：`FailureClassifier` 成为唯一失败分类入口；新增泛型三态 `ThreeStateCircuitBreaker`，`SourceCircuitBreaker` / `BinanceHostGate` / `FundAPI` 退化为薄策略适配器（源级/主机级/进程级粒度保留为配置）；请求级重试抽为 `RetryPolicy` + `RetryExecutor`，分红持久退避不并入；补表驱动 `ThreeStateCircuitBreakerContractTest`。
  - `4b95d0a`：`PriceFreshnessPolicy` 成为唯一 TTL/收盘锚点口径，四层缓存保留各自角色但 TTL 从策略取；删除 `CacheManager.DEFAULT_TTL` 与 `APIConfig.PRICE_CACHE_MS`；清缓存改 `PriceCacheClearRegistry` 注册制，由 `DefaultPriceCacheMaintenance` 统一遍历。
  - `36ace56`：删除无引用的 `SourceRegistry` / `SourceDomain` / `PriceSourceAdapter` / `NoopPriceSourceAdapter`，修正 `BaseAPI.kt` 与加源探测文档里「新增源请注册到 SourceRegistry」的误导说明。
  - `d3dc9c6`：`AssetRepository` → `AssetWriteSanitizer` / `TransactionRecorder`，`DividendRepository` → `DividendPrefetchScheduler`，`AssetSyncManager` → `DelistedPriceFallback` / `SyncMemoryDiagnostics`；只抽接缝，编排、并发粒度、预算、退避、NonCancellable flush 与失败计数语义不变。
- **坑**：分红预取抽取时若在 scheduler 构造期捕获仓库方法，`spyk(DividendRepository)` 的桩会失效（自调用绑到原实例）→ 预取入口改为**按调用注入**，既有 `DividendRepositoryPrefetchBudgetTest` / `DividendOtcRateLimitTest` 才能继续观测。P3 全程避开 AI-B 主清单的符号修复段与另一会话的 `PriceSync*` / 快照链路。
- **验证边界**：每项 `:app:compileDebugKotlin` 通过 + 针对性单测（repository / dividend / AssetSyncManager* / SyncBudget / 熔断契约）全绿，**未跑全量 `check_gate.sh`**；真机 UI 与网络行为未复验（本轮无用户可见行为变更）。

### 2026-12-01 17:58 · 齐活林（本机）— 出包：`950df64`（盘中调度修正）

- **包内容**：`950df64` 相对上一包多两笔 —— `0d189bb`（文档）与 `950df64`（盘中默认不刷新时不再按 15 分钟空转，设置文案改为如实描述）。`950df64` 提交时只跑了针对性单测，本轮出包前补跑全量门禁。
- **门禁**：`check_gate.sh` 全绿 **2114 例 / 0 失败 / 0 错误 / 0 跳过 / 191 XML**，连跑两次结果一致（第二次显式记录 `GATE_EXIT=0`）。
- **出包校验**：`assembleRelease -PabiFilter=arm64-v8a` BUILD SUCCESSFUL（7m01s）→ dex 压回 DEFLATED → `zipalign -p -f 4`（签名前）→ debug keystore 签名 → `apksigner verify`。v3 签名有效（v1/v2 未启用）、`zipalign -c -P 4 4` 通过、native-code 仅 `arm64-v8a`、`classes*.dex` DEFLATED、`resources.arsc` STORED。
- **坑（下次别踩）**：新包体积与上一包**恰好都是 26,853,786B**，容易被误判成"没重新打"。已用两条证据确认是新包：① SHA-256 不同（`e3c2aa4d…` vs 旧 `fc061e2f…`）；② 新包 dex 命中「盘中不自动刷新」「盘中每 15 分钟」，旧包只有后者。以后遇体积相同先比 SHA 再比 dex 字符串，别直接重打。
- **清理**：`releases/` 只留本包，旧 `b909261` 包与 `*.idsig` 已删。

### 2026-12-01 15:35 · 齐活林（本机）— 出包前复核：手动修正保护补齐 + 2110 门禁 + 出包

- **复核发现（已修）**：手动修正保护此前只在冷启动链路生效；21:30 补偿、首页/持仓手动刷新、导入后刷新、15:10 兜底都直接 `createSnapshot`，覆盖成功后无条件清标记，用户改过的金额不可恢复。现在 `saveTodaySnapshotIfEligible`、`refreshTodaySnapshotAfterImport`、`SnapshotWorker` 统一先查 `SnapshotManualAdjustmentStore`，命中则跳过并记日志。历史页显式「保存快照」仍允许用户主动重存。
- **同时修**：后台「无可同步资产」不再无条件写今晚完成。组合里有非债务行情资产但被偏好过滤（如只持加密货币且关自动同步）时只记 attempt，避免今日快照永久不落点；空仓/纯负债/纯存款仍记完成。
- **测试**：新增 `SyncSnapshotWriteGuardTest` 5 例，`PriceSyncRoundPolicyTest` +1；`refreshTodaySnapshotAfterImport` 新增可注入 `now` 默认参数后，旧静态 mock 自检改为四参数 `any()`（`b909261`）。
- **验证**：`check_gate.sh` 全绿 2110 例 / 0 失败 / 0 错误 / 0 跳过。release 已出并校验：仅 arm64-v8a、dex DEFLATED、resources.arsc STORED、zipalign OK、v3 签名有效。
- **剩余已知边界（未修，下一轮再评）**：① 20:00–21:30 普通轮失败后，4 小时间隔可能让当晚没有 21:30 补偿；② 纯基金组合在 20:00 前可能把昨日净值刷成 15:00 后的 `lastSyncTime`，15:10 兜底会记成当日净值；③ 周末/节假日仍可能生成与周五等值的自动点；④ 全链路单测不覆盖真机 WorkManager 被 OPPO 压制的情况。

### 2026-12-01 · 齐活林（本机）— 六条重构收尾 + 换行归一 + 协议落地

- **为什么**：把散落在对话框、修复链、快照写入里的口径收口成可测试的单一入口，并让两台机器的提交流程不再互相踩换行与审查结论。
- **坑**：
  - `app/src/test/java/com/example/stockdiary/ui/viewmodels/CalendarViewModelTest.kt:435`：原用例在每月 1 号用 `assumeTrue` 跳过整条，闸门把 skipped 判红 → 每月 1 号无法出包；现改为只跳过「昨天是快照」单句。
  - `app/src/main/java/com/example/stockdiary/data/repository/SnapshotRepository.kt`：`deleteSnapshotsByDate` 必须同步清「手动调整」标记，漏了会让次日快照被旧标记挡住。
  - `app/src/main/java/com/example/stockdiary/data/repository/AssetRepository.kt`：第 6 条修复链的调用顺序不能动——`runAssetRepair(` ×6 + `runSnapshotDedup(` ×1，`StartupRepairOrderTest` 会直接红。
  - `.gitattributes` 必须在工作区干净后单独提交；混进业务提交会把整仓换行噪声算进 diff。
- **验证边界**：`check_gate.sh` 全绿（2104 例 / 0 skipped）；真机 UI 未验——本轮只动文档、测试与既有重构，未新增界面行为。
