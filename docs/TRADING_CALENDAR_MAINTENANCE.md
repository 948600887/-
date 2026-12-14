# 交易日历（休市表）年度维护手册

- 适用：`common/TradingCalendar.kt` 的内置休市表
- 维护频率：**每年 12 月补下一年**
- 现在最后一次补齐：2027 年（`CLOSED_RANGES` 到 `2027-10-01 ~ 2027-10-07`）
- 谁需要读：每年 11 月看到启动 WARN「内置节假日表仅剩 N 天」的人；以及忘了为什么必须每年补的人

> 这份文档是**操作手册**，不是设计说明。设计取舍见
> `docs/reviews/2026-12-14-表外年份交易日校正-设计.md`（已决定不做 as-of 校正，补表是唯一主手段）。

---

## 1. 为什么必须每年补（漏补的代价）

`TradingCalendar.isTradingDay` 的判据是「**周末** + **内置休市表**」。表里没有的年份，
**只按周末判断**（`TradingCalendar.kt:137` —— `!isWeekend(date) && date !in CLOSED_DATES`）。
也就是说漏补一年，那一年的**法定节假日会被当成交易日**。具体会坏在四处：

1. **调度空转（体检第 6a 条那份修复随之失效）**：`SyncStrategy.isInTradingHours`（`data/contract/SyncStrategy.kt:64`）
   会认节假日为交易时段 → 开了「盘中同步」的用户按 15 分钟档空转一整天，
   `MarketStatus.isOpen` 还会把休市日显示成「开市」。
2. **长假重复下载（第 6c 条那份修复随之失效）**：`TradingCalendar.previousTradingDay` 退回只按周末回退，
   长假里算出的「上一交易日」偏新 → `FundAPI.shouldReusePersistentNav` 的 T2/T3 不命中 →
   每轮回源、重下那份 0.5~2MB 的基金历史净值文件。
3. **价格缓存口径分叉（第 6b 条那份修复随之失效）**：`PriceFreshnessPolicy.isTradingDay`（`PriceFreshnessPolicy.kt:98`）
   的兜底分支回落到只认周末 → 节假日被判成交易日 → TTL 走 5 分钟档（多请求）、
   收盘锚点每轮把缓存作废。
4. **快照闸门**：`CloseRefreshPolicy` 的 21:30 补偿（`shouldAttemptCloseRefresh`）会认为当天是交易日，
   节假日晚上白 force 刷一轮全部持仓。

**结论：漏补不会让金额算错，但会让「节假日」这一整类日子退回到 2026-12-14 之前的行为。**
这四处都是 2026-12-14 那批修复换来的，别让它们一年后悄悄失效。

---

## 2. 从哪抄（权威原文，只抄区间）

- **上交所「休市安排」页**：<https://www.sse.com.cn/disclosure/dealinstruc/closed/>
  每年 12 月发布次年《关于 XX 年全年休市安排的公告》。**以该公告原文为唯一依据**
  （页面若改版，站内搜「休市安排」或「全年休市安排」）。
  2027 年那份的国务院办公厅文号是「国办发明电〔2026〕10 号，2026-11-05 发布」——
  写进注释里，方便日后对账。
- **不要按「往年均 N 天」推长度。** 这是本仓库真踩过的坑：2026-12-10 曾按「端午/中秋惯例 3 天」填 2027，
  被 QA 抓 gov.cn 原文纠正——**2027 端午只放 1 天（06-09 周三）、中秋只放 1 天（09-15 周三）**，
  按惯例会多闭 `2027-06-10`、`2027-06-11`、`2027-09-16`、`2027-09-17` **四个真实交易日**
  （见 `TradingCalendar.kt:27-38` 的文件头说明与 `TradingCalendarTest.kt:82` 那条断言）。
- 调休上班日（周末被调成工作日）**不用写**：A 股周末从不开市，`isWeekend` 会先挡掉
  （`TradingCalendar.kt:24-25`、`TradingCalendarTest.kt:27`）。

---

## 3. 改哪里

文件：`app/src/main/java/com/example/stockdiary/common/TradingCalendar.kt`
位置：`CLOSED_RANGES` 列表（`TradingCalendar.kt:51-83`，最后一行现在是 `2027-10-01 ~ 2027-10-07`）

1. **给上一行补逗号**（现在 `2027-10-01` 那行是全表最后一行、没有尾逗号），然后按年份加一个新块：

```kotlin
        // 2028（上交所公告原文：《关于 2028 年全年休市安排的公告》，<发布日期>；逐条对公告抄，不套惯例）
        "2028-01-01" to "2028-01-03", // 元旦
        "2028-02-xx" to "2028-02-xx", // 春节
        "2028-04-xx" to "2028-04-xx", // 清明节
        "2028-05-01" to "2028-05-xx", // 劳动节
        "2028-06-xx" to "2028-06-xx", // 端午节
        "2028-09-xx" to "2028-09-xx", // 中秋节
        "2028-10-01" to "2028-10-07"  // 国庆节
```

2. 格式三条硬要求：
   - 每项是 `"yyyy-MM-dd" to "yyyy-MM-dd"`，**区间含首尾**（`datesBetween` 是闭区间，
     `TradingCalendar.kt:176-182`）；只休一天就写成同一天两次（先例：`2027-06-09 to 2027-06-09`）。
   - 注释里写节假日名；能查到公告文号/发布日期就一并写上（TradingCalendar 文件头就是这么要求的）。
   - **区间起点必须落在目标年份内**：`COVERED_YEARS` 是「取区间**起点**年份」算出来的
     （`TradingCalendar.kt:89-90`）。如果哪天元旦假期写成 `"2027-12-31" to "2028-01-02"`，
     那个区间的年份会被算成 2027，`coversYear(2028)` 仍是 false ——
     表加了等于没加，还会一直弹 WARN。**跨年跨天时宁可按年拆成两段**（`2027-12-31` 归 2027 块，
     `2028-01-01~01-02` 归 2028 块）。
3. 不用动的地方：`CLOSED_DATES` / `COVERED_YEARS` / `latestCoveredYear` / `coverageEndDate`
   都是从 `CLOSED_RANGES` 自动派生的（`:85-98`），**只改这一个列表**。

---

## 4. 怎么验（`TradingCalendarTest` 必须加的三类断言）

文件：`app/src/test/java/com/example/stockdiary/data/contract/TradingCalendarTest.kt`
跑：`env -u CODEBUDDY_MCP_CONFIG ./gradlew :app:testDebugUnitTest --tests "com.example.stockdiary.data.contract.TradingCalendarTest"`
（⚠️ 必须 `env -u CODEBUDDY_MCP_CONFIG`，否则 `xargs` 报 `environment is too large` 并**静默退出 0**，看着像跑过。）

新增一年的表，**每段区间都要覆盖这三类断言**（缺一不可）：

| 类 | 断言 | 为什么不能少 |
|---|---|---|
| ① 区间**两端** | 每个 `start` 与 `end` 的 `isTradingDay` 都为 `false` | 抄错首尾日期（少一天/多一天）不会崩，只会悄悄多闭或漏闭一天 |
| ② **相邻工作日** | 区间前一个工作日与区间后一个工作日都必须是 `true` | **2027 端午/中秋那次事故的唯一防线**：按「惯例 3 天」多闭的那 4 天，只有对「相邻工作日」断言才会红。先例见 `TradingCalendarTest.kt:82`（`2027端午与中秋各只放1天_相邻工作日必须是交易日`） |
| ③ 覆盖年份 | `coversYear(新年份)` 为 `true`，且 `latestCoveredYear` 等于新年份 | 防「区间起点年份落在上一年」那种加了等于没加（第 3 节第 3 条） |

写法参考现有用例：`TradingCalendarTest.kt:44`（国庆跨年）、`:70`（2027 元旦是周五但休市）、`:82`（端午/中秋各 1 天）、`:54`（表外年份只按周末）、`:95`（表尾 45 天提示）。

---

## 5. 提醒机制（不用改阈值）

- 判据：`TradingCalendar.needsRenewalNotice(today)`（`TradingCalendar.kt:115-116`）——
  「当年未被覆盖」**或**「距表尾不足 `RENEWAL_LEAD_DAYS = 45` 天」。
- 落日志：`StartupOrchestrator.warnIfTradingCalendarOutdated()`（`StartupOrchestrator.kt:620-643`）
  每次冷启动检查，打一条 WARN 带「还剩几天 / 该补哪一年 / 去哪改」。日志 tag 是 `TradingCalendar`。
- **时间线对得上，所以 45 天不用调**：表尾 `2027-12-31` → **2027-11-17** 起每次冷启动都 WARN
  （`TradingCalendarTest.kt:95` 钉死了 `11-01` 不提示、`11-17` 提示）→ 上交所 **12 月**发次年公告
  → 12 月内补表、出包 → 元旦前装上。**11 月提醒、12 月公告、12 月补、1 月用**，三步都在窗口里。
  真要改的是「发布节奏」（例如某年公告拖到 12 月下旬），而不是把这个 45 天阈值改大——
  阈值改大只会让 WARN 提前出现在「公告还没发布」的时候，反而变成噪音。
- 排查时怎么查：诊断日志里 grep `交易日历内置节假日表`。

---

## 6. 一张 5 分钟检查表（每年 12 月照做）

- [ ] 打开上交所休市安排公告（原文），确认年份与发布日期
- [ ] 逐条抄成 `CLOSED_RANGES` 的新块（含首尾、单日写两次、起点年份落在该年内、注释带节假日名+文号）
- [ ] 给上一年最后一行补尾逗号
- [ ] `TradingCalendarTest` 补 ① 两端 ② 相邻工作日 ③ coversYear/latestCoveredYear 三类断言
- [ ] 跑 `TradingCalendarTest`（记得 `env -u CODEBUDDY_MCP_CONFIG`），全绿
- [ ] 跑一次全量门禁 `env -u CODEBUDDY_MCP_CONFIG bash tools/check_gate.sh`
- [ ] 顺手确认 `needsRenewalNotice` 已经不再对 `today` 报警（表补完 WARN 自然消失）

> 注：拿不到公告原文时**不要猜**。宁可让那一年继续走「只认周末」并留着 WARN，
> 也不要在真实交易日上多闭一天——「多闭一天」的代价是那天全天不刷新、快照落不了点，
> 而「没补」只是多刷几次。两者的危害不对称。
