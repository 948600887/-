# 交接板 · 当前状态（一页，常改）

> 本页只放「现在是什么状态」与最近交接。历史流水已归档到
> [docs/history/HANDOFF-流水-2026-11-09至2026-11-30.md](history/HANDOFF-流水-2026-11-09至2026-11-30.md)（只读，不再追加）。
> **审查结论不写这里**，统一放 [`docs/reviews/`](reviews/)；实施前在本页写授权记录。
> 事实来源是 `git log`；本页只写机器看不出来的：为什么、坑、验证边界。

## 当前认领（开工写一行，收工删自己那行）

| AI（git user.name） | 开始时间 | 正在改的文件 / 模块 | 备注 |
|---|---|---|---|
| _(空，无在途认领)_ | | | |

## 当前状态（2026-12-04 13:53）

- `HEAD` = `42d048f`（**未推送，ahead 11**；远端 main 停在 `99d58fd`）；工作区仅 `docs/文档-换厂商与缓存层.md`、`tools/__pycache__/` 未跟踪（非本任务）。
- 12-03 白天共 12 笔：小伍 3 笔（`35bf16c`/`029073e`/`99d58fd`，提交时未跑全量门禁，随后会话崩溃）+ 接续 9 笔（`041e5e7`/`ed1b302`/`727ad67`/`ed668f4` 修门禁与死锁、`c2cbba2` 注释订正、`90ffb57` 健康档并发用例、`1fa624e`/`453ab64` 日志降噪、`27951b0`/`434a33d` 交接文档）。详见下方交接。
- 门禁：`check_gate.sh` 全绿 **2161 例 / 0 失败 / 0 错误 / 0 跳过 / 195 XML**（`GATE_EXIT=0`，16:22:13 属本轮）。
- **出包基线已更新到 `42d048f`**（2026-12-04 13:52）：`releases/` 只留 `GoldVault-1.0.0-release-arm64-v8a-42d048f.apk`，12-03 那 12 笔改动已全部进包。
- 四项设计债已按序提交：`f5edbb1`（重试/熔断收敛）、`4b95d0a`（价格 TTL 统一）、`36ace56`（删 SourceRegistry 空壳）、`d3dc9c6`（巨型类行为等价外提）。
- `ca37c47`：非交易日快照闸门 + 行情 as-of 日期（HANDOFF 已知边界 ③），详见下方最近交接。
- 另有会话提交 `87e80ac`（21:30 收盘补偿窗口），本轮未触碰 `PriceSyncWorker` / `PriceSyncScheduler` / 快照链路。
- 门禁：`check_gate.sh` 全绿 **2144 例 / 0 失败 / 0 错误 / 0 跳过 / 195 个结果文件**（`GATE_EXIT=0`）。
- 最新出包基线：`releases/GoldVault-1.0.0-release-arm64-v8a-8a7bd94.apk`（26,853,786B，SHA-256 `b0a2925f…e97e65`），包含截至 `8a7bd94` 的全部改动；旧 `950df64` 包已删。
- 协作协议：单主清单、验证分级、审查结论归属见根目录 [`AGENTS.md`](../AGENTS.md)。
- 本机 = `main` 持有者；另一台机器在自有分支提交，不直接改 `main`（详见下节，待对方执行）。

## 待查疑点（2026-12-03 真机诊断，未定论，别当已解决）

来源：梦瑶手机 12-03 10:13 导出的诊断（`D:/主人的任务/gv_diag_part0~2.txt`，93581 行日志，覆盖 11-05 20:48 ~ 12-03 10:12）。崩溃 0 份、514=0、同步 259/258 成功/跳 1，整体健康，但下面三条对不上。

- [ ] **① 分红预取「发起 58 只，源应答仅 9」**（`12-03 10:12:08` 那轮：参与=110 发起=58 源应答=9 未取到=49 TTL豁免=52）。已排除限流：同轮「真实 514/429=0、限流退避短路=0、预算顺延=0」。49 只未取到的可能来源：解析可疑被判失败、双源均失败被 skip 吞、或被 `35bf16c` 新增的 cache-bust 重试路径改变。**查法**：在日志里 grep 这 49 只的 `DividendRepository`/`FundDividendApi` 行，看是「源未应答」还是「解析可疑」；注意 `35bf16c` 之前的日志口径不同，别跨版本对比。
- [ ] **② 价格缓存「共 13 条 / 有效 0 条」**。该快照取于 10:12 前后、进程刚启动（同份报告「最近一轮同步：本进程尚无同步记录」），大概率是冷启动 TTL 全过期，属正常。**需要二次观察**：在跑过一轮同步后立刻再导一次诊断，若仍为全 0 才是 TTL 判据问题。
- [ ] **③ 交割单链路 0 行**（`交割单/ImportBrokerage=0 行`）。诊断原文标注「本份日志未见记录，可能未导入或日志已轮转」，93581 行覆盖 8 天，轮转已裁掉早期内容，**不足以判定链路坏了**。**查法**：让她手动走一次交割单导入，立刻导出诊断看是否出现 `ImportBrokerage` 行；或看导入结果页是否报错。

三条都只记录、未修。等梦瑶指定优先级；不要在没有新证据时凭 ①②③ 改代码。

## 给对方的话（另一台机器）— 待对方执行

- [ ] **待对方执行**：`git config user.name "AI-B"`（只配本仓库，别用 `--global`；`git log --format='%h %an %s'` 才能分清谁改的）。
- [ ] **待对方执行**：在自有分支提交（如 `ai-b/<主题>`），不直接改 `main`；完成后再由本机合并或开 PR。
- [ ] **待对方执行**：`git config core.autocrlf false`。仓库已用 `.gitattributes` 统一 LF，这一项不设会重新引入换行噪声。

## 最近交接

### 2026-12-04 13:53 · 齐活林（本机）— 出包：`42d048f`（12-03 十二笔修复 + 日志降噪）

- **包内容**：相对上一包 `8a7bd94` 多 12 笔（小伍 3 笔 + 接续 9 笔）：分红多表口径/可疑解析重抓、币安代币化美股批量过滤 + 第 7 项启动修复、收盘补偿交易日判断 + 日历过期提示、分红持锁递归死锁修复、日志降噪（VERBOSE 级别 + scopeKey 截断）。详见上一节 12-03 交接。
- **门禁**：出包前重跑 `check_gate.sh` 全绿 **2161 例 / 0 失败 / 0 错误 / 0 跳过 / 195 XML**，195 个 XML 均为 12-04 13:38 本轮生成，`GATE_EXIT=0`。后台任务状态第五次误报 failed，以退出码 + XML 为准。
- **出包校验**：`assembleRelease -PabiFilter=arm64-v8a` BUILD SUCCESSFUL（12m53s）→ dex 压回 DEFLATED → `zipalign -p -f 4`（签名前）→ debug keystore v3 签名 → `apksigner verify`（v3 true、v1/v2 false）、`zipalign -c -P 4 4` EXIT 0、native-code 仅 `arm64-v8a`、`resources.arsc` STORED。
- **坑（新）**：`apksigner.bat` 在中文用户名下会把 `--ks` 路径编码成 `C:/Users/аж/...`；绕法是 `java -jar <build-tools>/lib/apksigner.jar` + 把 keystore/APK 先复制到 ASCII 路径（如 `C:/Users/Public/`）。另一个坑：本机 debug.keystore 是 **PKCS12**，别名是 `androiddebugkey`（不是 `android`），密码仍是 `android`。
- **同体积坑第三次**：新包与上一包体积恰好都是 26,853,786B。用 SHA 不同（`2f4e9b2f…` vs `b0a2925f…`）+ dex 字节变化（classes.dex 31,665,960→31,665,916；classes2.dex 11,980,600→11,991,460）+ 新字符串 `VERBOSE`/`fetchFundDividendWithGates`/`scopeAssets` 只在新包命中（旧包全无），确认真新包。
- **清理**：`releases/` 只留本包，旧 `8a7bd94` 包与 `*.idsig` 已删。
- **真机验证边界（未做，按偏好不提醒）**：12-03 三项真机疑点（分红 58/9、价格缓存 0 条、交割单 0 行）本包未改代码，仍需观察；日志降噪只对 release 生效，需真机确认诊断体积下降。

### 2026-12-03 16:25 · 齐活林（本机）— 日志降噪（方案 C）

- **为什么**：梦瑶反馈 app.log 太大（真机诊断 2 份共 **93581 行 / 约 11MB**）。量化后发现根因不是轮转参数（现为 8MB×4、轮转裁到 80000 行），而是**落盘没有级别过滤**：`AppLogger.isDebug` 只控制 logcat（`if (isDebug) Log.d`），`queueLog()` 无条件写文件，所以 release 包全量落 DEBUG。分布：`DEBUG/AssetSyncManager` 48174 行（52.1%）、`FundAPI` 10.9%、`FundDividendApi` 8.6%、`OkHttp` 6.7%，**真正的 WARN 只占 2.4%**。
- **改法**：新增 `AppLogger.v()`（VERBOSE，落盘受 `isVerboseFile` 控制，默认 false，`init(debug)` 时 `= BuildConfig.DEBUG`），只把三类高频成功流水降级：①逐资产「开始同步」；②逐标的收尾行**仅 isSuccess 分支**；③OkHttp **仅 2xx**。失败/跳过/4xx/5xx 级别一处未降——「跳过(缓存过期)」「跳过(基金净值未更新)」与 514 的排查全指望它们。`d/i/w/e` 落盘语义一个字节未变。
- **scopeKey 日志截断**：`DividendIncomeLoader` 三处日志的 `scopeKey=$长串`（259 个 symbol 拼接，2.8–3.7KB）改打 `scopeAssets=${assets.size}`；`:220` 那行的 `records=`（分红记录条数，实测 831）保留，两个数含义不同。**`scopeKey()` 函数体一行未改**——它是缓存分片键（`loadCached`/`save`），改了会全量 miss、冷启动每次重算。
- **效果**：每轮由约 580 行降到约 1 行；整份 93581 行预计降到约 39200（-58%），体积降幅更大（长行是 KB 级）。刻意保留 FundAPI/FundDividendApi 的约 18k 行（19.5%）——分红排障依赖。
- **坑**：
  - **`LogViewerDialog` 的 `LOG_LEVEL_PRIORITY` 必须登记 `"VERBOSE" to 0`**。`isLogLineVisible` 对未登记级别走 `?: return true`（一律可见），不登记的话诊断界面切到 WARN+ 仍满屏成功行，降噪在界面上等于没做。
  - **降噪只对 release 包生效**（`isVerboseFile = BuildConfig.DEBUG`）。debug 包仍全量落盘，开发期不丢信息；验证时必须确认装的是 release APK。
  - `v()` 里沿用 `if (isDebug) Log.v(...)`，与 `d/i/w/e` 同一套写法；差异仅在 release 的 logcat 看不到 VERBOSE，文件侧一致。
- **解析依赖已用 grep 证明不受影响**：`LogDiagnostics.kt:606` 的 `成功 (\d+)` 只作用于 `MARK_PRICE_SUMMARY`（`"=== 同步轮次 "`）那一条摘要行，逐资产行不含该 mark，永不进正则；`tools/*.py` 完全不解析 app.log；`buildRoundIndex` 的 `lines` 会变小但不经 UI 展示（`RoundIndexRow` 只渲染失败/跳过）。
- **验证**：`check_gate.sh` 全绿 **2161 例 / 0 失败 / 0 错误 / 0 跳过 / 195 XML**（`GATE_EXIT=0`）。新增 `AppLoggerTest` 5 例（v 开关开/关各一、d 不受开关影响、init 按 debug 置位、reset 复位）。未单独派 QA——改动性质为日志级别，已用「门禁全绿 + 5 例新单测 + v() 调用点全文仅 3 处 grep + 失败行级别逐处确认」四层覆盖。
- **遗留（未做）**：`FundAPI` 的 `GET https://fundmobapi...` 约 4055 行（4.4%）仍是 `d()` 落盘，属纯请求流水；若还要再降一档可同样改 `v()`，但需先确认分红排障是否依赖这一行。

### 2026-12-03 13:35 · 齐活林（本机，接续崩溃会话）— 补全小伍 3 笔的验证 + 修掉它引入的分红死锁

- **为什么接手**：小伍在 11:32 提交 `99d58fd` 后会话崩溃，位置是「三笔都已提交并推送、还没验证完」。它的三笔**提交正文全为空**（只有标题），取舍无从查证，只能从 diff 反推；本条目把它们补记下来。
- **小伍 3 笔的内容与取舍（从 diff 反推）**：
  - `35bf16c` 快照/分红四处：①`shouldWarnIntradaySnapshot` 历史页手动保存前提示「当前是盘中价」；②`shouldMarkCloseRefreshComplete` 增加 `staleFundNavCount == 0`，只要还有基金复用上一交易日净值就不记「今晚已完成」（否则快照永久停在 T-1）；③分红页改「读取所有产出记录的表 + 分母累加 + 按 (除息日,每份分红,发放日) 去重」，**推翻了 11-11 R4 的「只读第一张表」旧口径**（旧口径会让多表拆分页首抓残缺被 24h 固化）；④`SuspiciousFundDividendParseException` + cache-bust 重抓一次。第 ③ 项是设计口径变更，原 R4 注释写着「确认前刻意不改」，本轮直接改了但**没写证据来源**，若日后翻案需先查 12-03 的真机诊断（工作区根目录 `gv_diag_part0~2.txt`，共约 11MB，尚未清理）。
  - `029073e`：币安批量过滤代币化美股（补 `0ca6ded` 遗留的「批量表方案未接入」）；新增第 7 个启动修复 `computeSzPrefixedFundRepairs`——只处理 `type==FUND + sz + 6 位数字`，排除转债、ETF/LOF/场内号段（15/16/50/51/58），规范形态已被占用时跳过不合并。
  - `99d58fd`：`shouldAttemptCloseRefresh` / `shouldPreScheduleCloseCompensation` 增加 `isTradingDay` 前置判断（周末 21:30 不再白刷 110 只基金、不预排唤醒）；`TradingCalendar.coversYear` + 启动 WARN 提示日历过期（内置表只到 2026）；冷启动跳过日志区分「非交易日 / 未到 15:00」。
- **门禁发现的 5 例失败**（补跑 `check_gate.sh` 才暴露，小伍没跑）：`AssetSyncManagerTest:618` 与 `StalePriceCacheFallbackTest:243`（基金陈旧改记新 key `SKIP_REASON_FUND_NAV_STALE`，断言仍查「缓存过期」）、`FundDividendApiServiceTest:147`（mock 复用同一个 `Response`，第二次读不到 body）、`FundDividendApiServiceTest:312`（拆分表旧口径作废）、`StartupRepairOrderTest:127`（6→7）。
- **修掉的真 bug（最重要）**：`35bf16c` 的 cache-bust 重试写成 `try` 块内 `return@withContext getFundDividendHistory(...)`。Kotlin 的 `return expr` 先求值 expr 再跑 `finally`，所以递归时并发 permit 仍被持有：降级档 `fhspDegradedMutex` 不可重入 → **必然死锁**；健康档 `Semaphore(2)` 需两只同时命中才互等；调用方 `DividendSourceFetcher` 三处都无 `withTimeout`，卡住就是整轮分红预取停摆。修法：抽出 `fetchFundDividendWithGates`（acquire/release 函数内 `try/finally` 就地配对，返回时 permit 必已释放），公开入口在它返回后重试；重试仍完整重走三道退避 + 匀速闸门 + 两档并发，递归深度天然为 1。**未加 withTimeout、未动 `Semaphore(2)`、未加任何请求头**。
- **6 笔提交**：`041e5e7`（陈旧归因改用新 key，补两条覆盖）、`ed1b302`（修复数量契约 6→7 + 顺序断言）、`727ad67`（修 mock 缺陷 + 多表口径）、`ed668f4`（死锁修复 + 降级档回归）、`c2cbba2`（注释订正）、`90ffb57`（健康档三只并发回归）。
- **坑（下次别踩）**：
  - **持锁递归判断法**：写「失败后重试」前先看 retry 是否在 `try` 内 `return`。`return expr` 的求值早于 `finally`，任何「持锁调自己」都会踩这个坑，单测不并发就测不出来。
  - **mock 复用 `Response` 会退化成真联网**：`every { call.execute() } returns resp` 只建一个 body，第二次 `.use{}` 读到空 → 判 `NOT_A_DIVIDEND_PAGE` → 落 Jsoup 兜底 → **真的打 fundf10 外网**。该用例此前一直如此，换环境/断网会偶发红绿。现改为每次 `answers { freshResponse() }`，并用死代理（`http.proxyHost=127.0.0.1:1`）反证 33 例 0 失败。
  - **注释不得比实现强**：`AssetSyncManager` 原写「该异常只在 StockDataManager 构造」，而该文件 `:1008` 自己就在构造；且场内基金（`useStockQuote==true`）走 STOCK 路径恒 `isFundNavStale=false`。已在 `c2cbba2` 按 grep 事实重写，勿改回。
  - **不能把 `isFundNavStale` 收窄成只认 `isReusedOldFundNav`**：后者定义含 `!data.isStale`（`FundPriceWritePolicy.kt:23-27`），收窄等于把 `isStale=true`（刷新失败回退旧值）整类排除出 `staleFundNavCount`，而 `snapshotSkipReason` 的 `skipped` 不进分母，唯一拦得住「今晚已完成」的就是它 → 快照重新停在 T-1。
  - 门禁后台任务**又一次**报 `Status: failed`，实际 `GATE_EXIT=0` + `GATE PASSED`。以退出码和 XML 为准，已第四次。
- **验证**：`check_gate.sh` 全绿 **2156 例 / 0 失败 / 0 错误 / 0 跳过 / 195 XML**（`GATE_EXIT=0`，最新 XML 13:30:12 属本轮）。QA 独立做了两次变异（还原死锁 / 破坏 finally 配对），两条死锁用例均以 `TimeoutCancellationException` 失败并停在 `fhspDegradedMutex.lock()`，证明非假绿。
- **遗留风险（未修，留档）**：①`Jsoup.connect` 在 main 只有 1 处调用（`FundDividendApiService.kt:549`），static 不可注入、零覆盖——今后若有用例 stub 5xx 或反爬页就会静默真联网，建议抽成可注入 fetcher；②`FundDividendApiServiceTest` 的 `@After` 未复位 `lastOtcRequestAt`，各例白等最多 1s（慢不是错，但顺序一变易变偶发超时）；③真机未验（WorkManager 被 OPPO 压制、20:00 后净值落库时序、514 真实命中率）。
- **出包状态**：9 笔改动**尚未出包**，`releases/` 仍是 `8a7bd94` 的包。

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
