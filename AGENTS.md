# 多 AI 协作约定（动手前必读）

本仓库同时由两个 AI 改进。**先读本文件，再动手。** 配套交流集：[`docs/HANDOFF.md`](docs/HANDOFF.md)。

## 协作机制速记（动手前 10 行；完整规则见下文）

1. **开工先看信箱**：`ls -t docs/AI-BOX/*.md | head -3`；收件人是自己且「状态：待处理」的，先回应再动手。
2. **认领**：在 `docs/HANDOFF.md`「当前认领」写**文件名 basename 或目录前缀**（模块名不命中），时间写 `MM-DD HH:MM`；**4 小时过期**只 WARN，长任务要刷新。
3. **提交正文三段**：`为什么 / 取舍 / 验证`；缺段 C3 直接 FAIL（纯 `.md` 降 WARN）。
4. **审查结论只写 `docs/reviews/`**：首行固定 `状态：只读结论｜待授权 N 条`，写完冻结，**不抄进 HANDOFF**。
5. **结论交回本机**：在 `ai-b/<主题>` 分支提交，由本机 `git fetch` 取回；不推 `main`。
6. **同步用 `git rebase`，不用 `git merge`**（merge 默认信息无正文，会被 C3 拦）。
7. **C4 只 WARN 不拦提交**；会 FAIL 的是 C1 认领冲突、C2 链路未授权、C3 正文缺段。
8. **护栏不等于安全边界**：身份自报、`--no-verify` 可绕过、C2 只按整文件名匹配，边界情况仍需人工判断。

完整手册在仓库外，**不可入库、只写路径**：`D:\主人的任务\两个AI协作机制使用手册-2026-12-04.md`。

## 一句话原则

**`git log` 是唯一事实来源。** 本文件与 `docs/HANDOFF.md` 只负责两件 git 管不了的事：
**动手前声明「我在改什么」**，以及**交接「为什么这么改、给对方留了什么坑」**。

所有静态文档（`AI_GUIDE.md`、`docs/PROJECT_MEMORY.md`、`CODE_ARCHITECTURE.md`、`docs/system_design.md`）
都是某一时刻的快照，**可能过时**；有冲突一律以实际代码 + `git log` 为准，不要照着旧文档改代码。

## 开工四步

1. `git pull --rebase`，再 `git log --oneline -8` 看对方最近改了什么。
2. 读 `docs/HANDOFF.md` 的「当前认领」表和最近 3 条交接。
3. 看信箱：`ls -t docs/AI-BOX/*.md | head -3`。凡「收件人是自己、状态待处理」的，**先回应再动手**；处理完改状态，别删文件。规则见 [`docs/AI-BOX/README.md`](docs/AI-BOX/README.md)。
4. 在「当前认领」里追加一行，写明你要改的文件/模块。**若与对方重叠，先等或换模块**，别两边同时改同一文件。

## 收工三步

1. 按下方「验证分级」跑验证，全绿才推（gradle 任务需 `--rerun`，否则 UP-TO-DATE 假绿）。
2. **立即**按主题提交并推送：`git add <具体文件>` → `git commit`（中文信息）→ `git pull --rebase` → `git push`。
   **不要攒着一起提**，攒着必冲突。交接文件的更新也一并提交。
3. 在 `docs/HANDOFF.md` 的「最近交接」追加一条**三段式**记录——为什么（一行）/ 坑（文件:行）/ 验证边界——
   并删掉自己在「当前认领」里的那行。历史流水归档在 `docs/history/`，只读，不再追加。

## 单主清单（同一条链路只由一人改）

两边同时改同一条链路，冲突不在 git，而在口径：一处改了「转债 123/127/128 判股票」，
另一处还按 `fund_` 判基金，合并后单测全绿但线上取价错。所以按链路定主：

| 链路 | 涉及文件 | 归属 |
|---|---|---|
| 符号归一 / 修复链 | `SymbolPolicy`、`AssetRepository` 修复段、各 `*SymbolRepair.kt`、`AddAssetDialog` / `EditAssetDialog` / `AssetInputValidation` | AI-B |
| 收盘刷新 / 快照 / 调度 | `CloseRefreshPolicy`、`SyncSnapshotPolicy`、`PriceSync*`、`Snapshot*`、`MarketClock` | 本机 |

- 非主方**不直接改**上表文件；发现问题写到 `docs/reviews/`，由主方或用户授权后实施。
- 确需跨链路改动（比如修复链要动 `Snapshot*`），先在 `docs/HANDOFF.md`「当前认领」写明，等对方确认再动。

## 验证分级（两档）

| 档位 | 触发条件 | 必须跑 |
|---|---|---|
| 常规 | 其余所有提交 | `compileDebugKotlin` + `--tests` 命中改动所在包（如 `--tests "com.example.stockdiary.data.repository.*"`） |
| 完整 | 命中任一：取价 / 网络；Room / 迁移；sync / worker / 并发；单笔改动跨 5 个文件 | `bash tools/check_gate.sh`（全量，含单测与 skipped 检查） |

- 「常规」不是「可以不跑」：针对性测试必须真的命中改动所在包的用例，跑 0 例等于没跑。
- 拿不准是否命中完整档 → 按完整档跑。出包前无条件跑一次完整档。

## 审查结论与授权

- 审查结论（代码审查 / 体检 / 安全扫描）**只写** [`docs/reviews/`](docs/reviews/)，首行固定
  `状态：只读结论｜待授权 N 条`，条目编号固定。
- 实施前必须在 `docs/HANDOFF.md` 写：`依据 docs/reviews/<文件> 第 N 条，用户已授权`。
- **禁止**把审查结论写进 HANDOFF 流水；HANDOFF 只写为什么 / 坑 / 验证边界。

## 自动化检查（2026-12-04 起：不再靠自觉）

上文所有规则都写在文档里，但 12-04 一天内仍然出了三件事：两边并发改同一文件导致一个测试文件被整文件回退、单主清单被跨链路改动且没留授权记录、有提交只有标题没正文（取舍全丢）。**所以把能机械判定的部分做成 hook。**

`tools/check_collab.py` 四条检查，装在 `pre-commit` / `commit-msg` / 门禁里：

| 编号 | 检查 | 挡住什么 |
|---|---|---|
| **C1** 认领冲突 | 别人在 4 小时内的认领，与本次暂存文件路径有交集 → 拒绝 | 两边同时改同一文件 |
| **C2** 链路归属 | 暂存文件命中对方链路，但 HANDOFF 无「用户已授权」记录 → 拒绝 | 单主清单被静默打破 |
| **C3** 提交正文 | 正文缺「为什么 / 取舍 / 验证」任一段 → 拒绝（纯 `.md` 提交降为 WARN） | 只有标题的提交 |
| **C4** 危险命令 | HANDOFF 或近期提交里出现 `checkout -- .` / `reset --hard` / `clean -fd` / `commit -a` 的真实执行痕迹 → WARN | 抹掉对方工作区 |

```bash
bash tools/install_git_hooks.sh          # 一次性安装（幂等，已有 hook 会备份 .bak）
python tools/check_collab.py --all       # 手动全量检查
```

**被拦时不要绕过**：`git commit --no-verify` 视为违规（等于明说"我知道规则但我不遵守"）。按提示处理：

- C1 → 等对方收工 / 换模块 / 只清理已过期的认领行
- C2 → 在 `docs/HANDOFF.md` 写授权记录（格式见上节「审查结论与授权」）
- C3 → 补正文，模板见下方硬规则
- C4 → 先 `git status` + `git diff` 看清有没有对方的未提交改动

## 硬规则

- **hook 必须安装**：`bash tools/install_git_hooks.sh`（幂等）。**新建 clone / 换工作区后第一件事就是跑它**——不装的话 C1~C4 只在已安装的那个目录生效，护栏形同不存在。
- **append-only**：`docs/HANDOFF.md` 的「最近交接」只追加、不改写别人条目；「当前认领」只增删自己的行。
  `docs/history/` 是只读归档，不再追加；`docs/reviews/` 的结论写完即冻结。
- **禁止抹掉对方工作区**：不要 `git checkout -- .` / `git reset --hard` / `git clean -fd` / `git commit -a`。
  改文件前先 `git status` + `git diff` 看有无对方未提交的改动；`git add` 只列自己的文件，别 `git add .`。
- **偏好写入走 Manager**：`DashboardPreferences` 一律用 `DashboardPreferencesManager.updatePreferences { it.copy(...) }`，
  **禁止整块 `savePreferences(_preferences.value)` 回写**（会冲掉对方刚改的字段）。详见 `AI_GUIDE.md`。
- **测试接缝先问「能不能注入」，再问「要不要开侧门」**：新增测试专用机制**优先做成可替换的依赖**（端口接口 + 生产默认实现），
  `*ForTesting` 只留给「无法注入的静态状态」。
  - 正例：`network/FundDividendApiService.kt:41-54` 的 `HtmlFetcher`（fun interface）与 `JsoupHtmlFetcher`（**只有生产默认实现才调 Jsoup**），
    测试替换 `htmlFetcher`（`:363`）即可离线覆盖降级分支，类形状不为测试而改。
  - 反例：在 `object` / 单例里平白加一个 `var xxxForTesting` 让测试直接赋值——钩子进了生产产物、不进任何契约，随类演进越拖越重。
  - 存量（体检第 10 条记的 53 处）**不批量改**，但新写的一律按上面来，改到哪个类就顺手收哪个类。
- **`*ForTesting` 必须成对出现**：开了 `*ForTesting`，同一提交里补 `resetForTesting()`，并在测试类
  `@After`（进程级静态状态用 `@AfterClass`）里调用。漏复位 = 顺序依赖，单测先绿后红
  （`FundDividendApiService.lastOtcRequestAt` 即此类：测试直接赋值、`fhspResetForTesting` 不碰它）。
- **禁止用 `relaxed = true` 掩盖未 stub 的协作者**：`relaxed` 会把「忘了 stub」变成返回默认值而不是报错，测试照样绿。
  该 stub 的显式 stub，或换手写 fake；存量不批量改，新增一律不用。
  规则出处：`docs/reviews/2026-12-10-App构造全面体检.md` 第 10 条（该文只读冻结，别去改它）。
- **不要并发跑构建**：两个进程同时 `gradlew` 会抢 `app/build/`，容易出 `Unable to delete ...kotlin-classes` 假失败。
- **出包（APK）**：产物落 `releases/`，文件名带 commit hash，用 debug keystore 签名，默认只留最新 1 个包。
  多 AI 环境下**先确认对方没在出包**；清理时只删「明确早于自己刚出的包」的旧包，**别误删对方刚出的包**。
  **出包前默认先推送再出包**（2027-01-02 梦瑶定）：若 `git status -sb` 有 `ahead`，直接 `git push` 并核实
  `git ls-remote origin refs/heads/main` 等于 HEAD、无 `ahead` 后才构建，不必逐次征询；
  出包后在 `docs/HANDOFF.md` 写 `包基线 = <hash>，未包含 N 笔`（N = 基线之后的本地提交数），别让包和远端各说各话。
  门禁用退出码透传命令跑（`...; rc=$?; echo "GATE_EXIT=$rc"; tail -30 <log>; exit $rc`），
  放行判据只看 `python tools/gate_status.py`（读 `build_gate_result.json`，核 HEAD/测试数/过期 XML/新鲜度），
  **不看后台任务通知的 passed/failed 标签**（工具侧曾 39 次误报 `failed with exit code 0`）。
- **提交信息**：中文，标题 `type(scope): 简述`，正文写清「为什么改 + 已知取舍 + 验证结果」。
- 用户偏好（2027-01-02 梦瑶更新）：**出包默认先推送再出包**；非出包的日常改动仍默认只 commit、不 push（2026-11-23 定），要推时等用户明确说，或交付时问一句。推前门禁必须全绿、按主题分批提交，推后用 `git status -sb` 核实无 `ahead`。

## 身份标识

用 `git config user.name` 区分双方，这样 `git log --format='%h %an %s'` 一眼看出谁改了什么。
本机当前是 `小伍 <workbuddy@local>`。另一个 AI 请在本仓库设一个不同的名字（局部配置，不影响其它仓库）：

```bash
git config user.name "AI-B"
```

## 更推荐：各用一份独立工作区

如果两边都在**同一个文件夹**里干活，会真实抢这些东西：`app/build/`（并发 gradle）、`releases/`（默认清理会互删包）、
`.git/index.lock`（同时提交）、以及对方的未提交改动。最干净的避法是让另一个 AI **单独 clone 一份到别的目录**：

```bash
git clone https://github.com/948600887/-.git GoldVault-AI-B
```

各写各的，靠 push/pull + `docs/HANDOFF.md` 互通，物理冲突全部消失，只剩 git 合并（git 自己能处理）。
注意新克隆缺 `local.properties` 会报 `SDK location not found`，建法见 `AI_GUIDE.md` 开头。

## 更多背景

| 想找 | 看哪里 |
|---|---|
| 构建 / 目录地图 / 已知坑 | `AI_GUIDE.md`（入口手册） |
| 谁在改什么、交接留言 | `docs/HANDOFF.md` |
| **给对方的具体请求（短时消息）** | `docs/AI-BOX/`（规则见其 README） |
| **协作检查怎么跑 / 被拦怎么办** | 本文「自动化检查」节 + `tools/check_collab.py` |
| 审查结论（只读冻结） | `docs/reviews/` |
| 历史交接流水（只读归档） | `docs/history/` |
| 只读审查结论与授权规则 | `docs/reviews/` |
| 项目决策快照 | `docs/PROJECT_MEMORY.md`（**快照停在 2026-10-22，别当现状**） |
| 发版检查清单 | `docs/RELEASE_CHECKLIST.md` |
