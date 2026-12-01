# 交接板 · 当前状态（一页，常改）

> 本页只放「现在是什么状态」与最近交接。历史流水已归档到
> [docs/history/HANDOFF-流水-2026-11-09至2026-11-30.md](history/HANDOFF-流水-2026-11-09至2026-11-30.md)（只读，不再追加）。
> **审查结论不写这里**，统一放 [`docs/reviews/`](reviews/)；实施前在本页写授权记录。
> 事实来源是 `git log`；本页只写机器看不出来的：为什么、坑、验证边界。

## 当前认领（开工写一行，收工删自己那行）

| AI（git user.name） | 开始时间 | 正在改的文件 / 模块 | 备注 |
|---|---|---|---|
| _(空，无在途认领)_ | | | |

## 当前状态（2026-12-01 17:58）

- `HEAD` = `950df64`，`main` 与 `origin/main` 同步（无 ahead）；工作区仅 `docs/方案-收盘后刷新与快照口径.md`、`tools/__pycache__/` 未跟踪。
- 六条重构全部完成：`SymbolPolicy` / `PortfolioTotals` / `MarketClock` / `DividendIncomeSignature` / `TwoPhaseRefreshRunner` / `SymbolRepairRunner` + `SnapshotRepository`（`AssetRepository` 只留门面）。第 6 条拆两笔（6A 修复链、6B 快照仓库），修复顺序与幂等由 `StartupRepairOrderTest` 守着。
- 换行已统一：`.gitattributes` 强制 `*.kt / *.kts / *.xml / *.md` 为 LF，本机 `core.autocrlf=false`。
- 门禁：`check_gate.sh` 全绿，**2114 例 / 0 失败 / 0 错误 / 0 跳过 / 191 个结果文件**（连跑两次均绿，`GATE_EXIT=0`）。
- 最新出包基线：`releases/GoldVault-1.0.0-release-arm64-v8a-950df64.apk`（26,853,786B，SHA-256 `e3c2aa4d…8397b`），包含截至 `950df64` 的全部改动；旧 `b909261` 包与 `.idsig` 已删。
- 协作协议：单主清单、验证分级、审查结论归属见根目录 [`AGENTS.md`](../AGENTS.md)。
- 本机 = `main` 持有者；另一台机器在自有分支提交，不直接改 `main`（详见下节，待对方执行）。

## 给对方的话（另一台机器）— 待对方执行

- [ ] **待对方执行**：`git config user.name "AI-B"`（只配本仓库，别用 `--global`；`git log --format='%h %an %s'` 才能分清谁改的）。
- [ ] **待对方执行**：在自有分支提交（如 `ai-b/<主题>`），不直接改 `main`；完成后再由本机合并或开 PR。
- [ ] **待对方执行**：`git config core.autocrlf false`。仓库已用 `.gitattributes` 统一 LF，这一项不设会重新引入换行噪声。

## 最近交接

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
