# 修复清单（2026-11-28）

> 来源：11-28 两路只读审查（编辑/保存链路、启动一次性修复盲区）+ 本轮可转债修复链逐条复核。
> **状态：A1~A4 已全部修复并逐笔提交**（见下表），当前 HEAD `29aa378`（ahead 52，未推），门禁 **1991 例全绿**。
> 已发布包仍是 `f70810e`，**不含** `93da24d`/`674321c`/A1~A4，需要重新出包才会生效。
> 每条都给出触发条件、用户可见影响、代码证据、修法与验收口径。

| 编号 | 提交 | 内容 | 门禁 |
|---|---|---|---|
| A1 | `4a0142f` | 启动修复顺序 OTC→CB→CB，CB 守卫升 v2 | 1986 例 |
| A3 | `c216640` | 场外归一同步纠正 type | 1986 例 |
| A2 | `f08b24d` | 编辑回填统一按代码纠偏类型 | 1990 例 |
| A4 | `29aa378` | 空库不置守卫 + 恢复备份后清守卫重跑 | 1991 例 |

四条均做了变异验证：A1 顺序改回旧顺序→顺序断言红；A3 类型不纠→类型断言红；A2 关闭纠偏→5 例红；A4 加回空分支置位+删清守卫调用→2 例红，全部已还原。

---

## A. 待修（按优先级）

### A1 [P0] 启动修复顺序颠倒：老库纯数字 `127110` 永久卡死
- **触发**：库里存在「纯数字 `127110` + `type=FUND`」的存量资产（11-27 诊断中的广核转债即此类）。
- **实际顺序**：`StockDiaryApplication.kt:94` 可转债 symbol 修复 → `:98` 可转债 type 修复 → `:101` 场外 symbol 归一。
- **失效链**：
  1. `computeConvertibleBondSymbolRepairs` 只认 `fund_` 前缀（`OtcSymbolRepair.kt:139`），纯数字跳过；
  2. `computeConvertibleBondTypeRepairs` 只认带市场前缀的 `isConvertibleBond`（`:175`），纯数字再次跳过；
  3. 两项修复在 `plan.updates.isEmpty()` 时都把守卫置 true（`AssetRepository.kt:510-513`）；
  4. 随后 `repairOtcSymbolForms` 把纯数字写成 `fund_127110`（`AssetRepository.kt:462`）；
  5. 下一轮启动 CB 守卫已生效，永远修不回来。
- **用户可见影响**：资产长期停在 `fund_127110` + FUND，走天天基金查无此码；编辑页虽能纠偏类型，但保存时 `normalizeSymbol` 又把 `fund_127110` 归一回基金形态。
- **证据**：`OtcSymbolRepairTest.kt:90-96` 的注释假设顺序是 OTC→CB，与实现相反。
- **建议修法**：把场外归一放到两项 CB 修复**之前**；CB 两项换独立守卫键让老用户重跑（其自身已有 `fund_`/前缀守卫，不会误伤真基金）；守卫置位与 A4 联动（空 plan 不置位）。
- **验收**：老库样本 `[127110, FUND]` 一轮启动后落 `sz127110` + STOCK；`110022`/`100038`/`121003` 仍走 FundAPI；补顺序断言测试；把启动顺序改回原样必须有测试变红。

### A2 [P1] 其他类型/代码错配的编辑死锁（与 `93da24d` 同类）
- **触发**：存量资产 `type=FUND` 配股票/美股代码（`sh600519`、`US_STOCK` 类），或 `type=CRYPTO` 配股票/基金代码。
- **证据**：`AssetInputValidation.kt:72-93` 的 `typeSymbolMismatch` 明确拦截这四类；`EditAssetDialog` 回填只调用 `correctedTypeForEdit`（`:107-115`），仅处理可转债，其他组合无自动纠偏路径。
- **用户可见影响**：点保存被拦，界面只提示「请确认类型或代码」但不告诉该点哪个 chip；用户须自己猜到切类型。切类型虽已有守卫（`EditAssetDialog.kt:199`，见 B1），但不会提示代价。
- **建议修法**：二选一——①回填时按同样的代码分类自动纠偏（与添加页 `buildAssetFromInput` 口径一致），并保留 `fund_` 真基金与美股 ticker 例外；②在错误文案里直接给出应切换的类型，且切换时保留币种。优先①，与本次转债修法保持一致。
- **验收**：逐组合列断言（FUND+STOCK、FUND+US_STOCK、CRYPTO+STOCK/FUND、CRYPTO+US_STOCK 放过）；真基金与 `BTC`/`ETH` 不回归；变异验证纠偏恒等时对应用例变红。

### A3 [P1] 场外归一只改 symbol 不改 type
- **触发**：存量 `sz007467` + `type=STOCK` 之类（代码是场外号段、类型是股票）。
- **证据**：`AssetRepository.kt:462` 只写 `asset.copy(symbol = newSymbol)`；`OtcSymbolRepair.kt:38-66` 的 plan 只产出 `Map<Long, String>`；`OtcSymbolRepairTest.kt:67-72` 未断言 type。
- **用户可见影响**：改成 `fund_007467` 后类型仍是 STOCK，`AssetSyncManager.kt:1099` 按 type 分派 → 拿基金代码去问股票源，取价永久失败。与 A1 是「只改一半」的镜像问题。
- **建议修法**：给 `OtcSymbolRepairPlan` 增加每项目标类型（纯数字场外号段 → FUND），`repairOtcSymbolForms` 同步写 type；碰撞跳过逻辑与分红/流水改名不变。注意不能误伤「LOF 场内外两态」这一已知取舍，先确认号段与名称证据。
- **验收**：`sz007467 + STOCK` 一轮后落 `fund_007467 + FUND`；LOF 两态、裸 `400030` 不变；补 type 断言；变异（不写 type）必须变红。

### A4 [P2] 空库/无脏数据也置修复守卫，恢复备份后全部跳过
- **触发**：首次安装在空库上启动 → 6 个一次性 repair 的 `plan.updates.isEmpty()` 分支照写 `true`（如 `AssetRepository.kt:449-452`）；之后在设置页恢复含脏数据的旧备份。
- **证据**：`BackupManager.restore()`（`BackupManager.kt:75`）不触发任何 repair；守卫键是持久的 SharedPreferences。
- **用户可见影响**：恢复旧备份后所有历史脏形态静默不修，用户看到资产取不到价却无提示。
- **建议修法**：①空 plan 时不置守卫，让下次启动继续检查；②`restore()` 成功后清修饰卫键或主动触发一轮 repair（需评估事务边界）；至少取①，改动小且不改变已有数据用户的行为。
- **验收**：空库启动两次守卫仍 false；恢复含脏数据备份后下一轮启动完成修复；已有库不重复修复。

---

## B. 已核实为误报（上一轮口头列作未修，这里纠正）

- **B1「编辑页切类型无条件重置币种」——实际已修**。`EditAssetDialog.kt:196-205` 与 `:220-234` 均有 `if (selectedType != type)` 守卫，注释明确说明「误触已选中的 chip 会把 USD/HKD 静默冲回 CNY」，`git blame` 显示 2026-10-28 `d67839ee` 引入。添加页的 `currencyTouched`（`AddAssetDialog.kt:98`）解决的是另一个场景（自动识别美股时改币种），两者不冲突。**不需要再修**。

---

## C. 本轮已修（已提交，尚未出包）

| 提交 | 内容 | 门禁 |
|---|---|---|
| `93da24d` | 存量 `sz127110` + FUND 编辑死锁：回填纠偏 + 独立守卫的启动类型修复 | 1982 例 |
| `674321c` | 纠偏不误伤沪市真基金 `sh110022`：编辑回填与启动修复统一「名称含转债」证据口径；号段常量收归 `StockCodeManager` | 1982 例 |

两项均已做变异验证；当前已安装/发布包仍是 `f70810e`，需重新出包才会生效。

---

## D. 明确不改（已拍板/有取舍，别顺手改）

1. 交割单导入新建资产一律 `STOCK`（`BrokerageImportService.kt:928-937`，梦瑶拍板）。
2. 加密货币编辑吞负号（历史提交明确不动）。
3. LOF 场内外两态、裸 `400030` 老三板口径（注释+测试钉死）。
4. 纯数字沪市转债（`110059`）不认，仍需手输 `sh110059`——与真基金 `110022` 同段硬重叠。
5. `R04 stock_basic`、库内 `findDuplicate` 无 account/fee（需 v19，已否决）。

---

## E. 历史遗留未修（非本轮，供排期参考）

- 备份恢复 P3 4 条：L1 持久 Uri 授权只 take 不 release；L2 摘要是启发式非内容指纹；L4 恢复失败时事务外 `DELETE FROM fund_nav_cache` 不可回滚；L5 `clearFetchState()` 的 `commit()` 在 Room 事务线程内且 WAL 未显式启用。
- 账户记忆窄边角：手动点 STOCK chip 后填基金号段（如 `017641`）会「按 STOCK 读、按 FUND 存」（`50ef732` 遗留）。
- 11-23 全量审查剩余约 100 条 P3，明细见 `.workbuddy/memory/2026-11-23.md`。
- 514 治本方案（东财全市场批量表每页 100 条、后台 1s 间隔拉取 + 本地过滤）未接入；当前靠请求总量控制未复发。

---

## F. 执行结果

已按 `A1` → `A3` → `A2` → `A4` 全部修完，每条独立提交、门禁全绿、变异验证有效。
下一步只需基于 HEAD `29aa378` 出一个新包（按既定流程：arm64-v8a → dex 压回 DEFLATED → 签名前 zipalign → debug keystore 签名 → 校验），旧包 `f70810e` 不含这些修复。
