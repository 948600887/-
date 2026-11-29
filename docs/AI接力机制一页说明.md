# 金库项目 · AI 接力机制一页说明

> 给接手本项目的 AI / 同事。目标：**换人后不需口头解释，接着就能干，且不踩前人的坑。**
> 本文是入口说明；规则原文在仓库根目录 `AGENTS.md`，交接流水在 `docs/HANDOFF.md`。

---

## 一句话原则

**`git log` 是唯一事实来源。** 静态文档（`AI_GUIDE.md`、`docs/PROJECT_MEMORY.md`、`docs/system_design.md`）都是某一时刻的快照，**可能过时**；有冲突一律以实际代码 + `git log` 为准。

`AGENTS.md` 和 `docs/HANDOFF.md` 只负责 git 管不了的两件事：
1. **动手前声明**"我在改什么"（避免两个 AI 同时改同一文件）；
2. **交接**"为什么这么改、留了什么坑、还有什么待办"。

---

## 开工三步（每次接手先做）

1. `git pull --rebase` → `git log --oneline -8`，看最近谁改了什么。
2. 读 `docs/HANDOFF.md` 的「当前认领」表 + **末尾最近 3 条**交接流水（append-only，最新在末尾）。
3. 在「当前认领」表追加一行，写明你要改的文件/模块。**与别人重叠就先等或换模块**。

再用 `git config user.name` 确认身份唯一（两边同名会让 `git log` 分不清谁改的；另一个 AI 请设成不同名字，如 `git config user.name "AI-B"`）。

## 收工三步（改完立即做）

1. 跑验证（**按下面的分层规则**，不是每次都全量门禁）。
2. 按主题 `git add <具体文件>` → `git commit`（中文，正文写"为什么改 + 已知取舍 + 验证结果"）。
   **默认不 push**，除非用户明确说推。
3. 在 `docs/HANDOFF.md` **末尾追加**一条交接记录，并删掉自己在「当前认领」里的那行。

---

## 验证分层（2026-11-29 用户拍板，覆盖旧约定）

| 环节 | 平时改代码 | 出包前 |
|---|---|---|
| 编译 `compileDebugKotlin` | **每笔必做** | — |
| 针对性测试（`--tests` 只跑改动相关类） | **每笔必做** | — |
| 变异验证（把实现改坏→看新测试变红→还原） | **仅新增测试时做 1 个点**；纯改实现不做 | 不再重复 |
| 完整门禁 `bash tools/check_gate.sh` | **不做** | **做一次**（全量 `--rerun` + 迁移 + 不变量） |

- 门禁的 gradle 任务必须 `--rerun`，否则 UP-TO-DATE 假绿；查 XML 本轮新生成（STALE=0）、skipped>0 判红。
- 变异验证不能攒到出包前做——那时证明不了某条新测试是不是假绿。
- 低风险小改动不走团队两段式（工程师→QA 各跑一遍太慢）；只在高风险改动（取价 / DB / 并发 / 多文件联动）拉团队。
- **代价.accept**：平时提交可能带跨模块回归，出包前全量门禁兜底。

---

## 六条硬规则（踩过坑的）

1. **HANDOFF 流水 append-only**：只往末尾追加，不改写/删除历史条目；「当前认领」只增删自己那行。
2. **禁止抹掉对方工作区**：不要 `git checkout -- .` / `reset --hard` / `clean -fd` / `commit -a`；改前先 `git status` + `git diff`；`git add` 只列自己的文件，别 `git add .`。
3. **偏好写入走 Manager**：`DashboardPreferences` 必须用 `DashboardPreferencesManager.updatePreferences { it.copy(...) }`，禁止 `savePreferences(_preferences.value)` 整块回写（会冲掉对方刚改的字段）。
4. **别并发跑 gradle**：两个进程抢 `app/build/`，会出 `Unable to delete ...kotlin-classes` 假失败。
5. **出包约定**：产物落 `releases/`，文件名带 commit hash，arm64-v8a，debug keystore 签名，只留最新 1 个包。多 AI 环境先确认对方没在出包；只删"明确早于自己刚出的包"的旧包。
6. **提交信息中文**，`type(scope): 简述`，正文写清"为什么改 + 已知取舍 + 验证结果"。

> 更稳的做法：**各用一份独立工作区**（另一个 AI 单独 clone），靠 push/pull + HANDOFF 互通，物理冲突全消失。注意新克隆缺 `local.properties` 会报 SDK location not found，建法见 `AI_GUIDE.md` 开头。

---

## 当前状态在哪看（别信写死的快照）

| 想找 | 看哪里 |
|---|---|
| 当前 HEAD / 未推提交 / 工作区是否干净 | `git log -1`、`git status -sb` |
| 最近改了什么、为什么、坑在哪 | `docs/HANDOFF.md` 末尾流水 + `git log` |
| 硬约定 / 禁区 / 当前基线 | `.workbuddy/memory/MEMORY.md`（项目记忆） |
| 当天细节 | `.workbuddy/memory/YYYY-MM-DD.md` |
| 最新 APK / 出包状态 | `releases/` 目录 + `docs/RELEASE_CHECKLIST.md` |
| 构建 / 目录地图 / 已知坑 | `AI_GUIDE.md` |

**接手第一件事**：跑一条 `git log -1 --oneline` + `git status -sb` + `tail -60 docs/HANDOFF.md`，三行就能对上现状。

---

## 附：本次交接时的实际状态（示例，仅供理解格式）

写这条时 HEAD 是 `50c204f`（ahead 62，未 push），上次全量门禁 2007 例全绿；
最新包 `823dada` 不含 11-29 的改动，出包前需补跑一次完整门禁再打包。
—— 这类"当前状态"在 HANDOFF 末尾每条交接里都有，**看的时候永远以最新那条 + git log 为准**。
