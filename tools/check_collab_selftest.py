#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
【协作检查器的自测 · 证明 tools/check_collab.py 真会拦、也不会乱拦】

`tools/check_invariants_selftest.py` 用的是「复制一份干净副本 + 逐项改坏」的路子。本脚本
同理，但 C1/C2 的输入是 **git 状态**而不是源码，所以在 tempfile 里 `git init` 出一个个
临时仓库，用真实的 `git add` / `git commit` 构造场景，再用 subprocess 调校验器真实入口。

为什么必须用真 git 而不是塞假数据：
`--staged` 依赖 `git diff --cached -z`（中文路径靠 NUL 分隔才不被 quotePath 转义），
`--all` 依赖 `git diff HEAD` + `ls-files --others`，`C4` 依赖 `git log --format=%B`。
用假数据测这三条等于测了个不存在的实现 —— 上一轮歧义符号的教训就是「假件代替了逻辑、
删掉生产代码照样全绿」（见 docs/HANDOFF.md 2026-12-04 18:55 第 1 条坑）。

覆盖 18 条断言（对应 C1~C4 与身份映射）：
  1. C1 命中（别人认领 data/sync/* + 我改该目录下文件）→ FAIL
  2. C1 不命中（别人认领 A 目录 + 我改 B）→ PASS
  3. C1 过期认领（5 小时前）→ 不拦，WARN 提示清理
  4. C2 命中对方链路（AmbiguousSymbol*.kt）且无授权 → FAIL
  5. C2 命中对方链路且有「用户已授权」→ PASS
  5b. C2 授权只写 AmbiguousSymbol，改无关的 AddAssetDialog → FAIL（授权粒度反证）
  5c. C2 授权写明 AmbiguousSymbolProbe，改它 → PASS（逐文件匹配）
  5d. C2 无文件范围授权 → 放行但 WARN 含「无文件范围」（旧格式兼容）
  5e. C2 授权 token 只是函数名 → FAIL（不能退化为整体放行）
  5f. C2 「未经用户授权」→ 不算授权，FAIL
  5g. C2 授权行只有旧文档日期、无「用户已授权（日期）」→ 取行内最后一个日期判过期 FAIL
  5h. C2 授权行多个日期 → 取最后一个（最新）判时效，不取文档名里的首个日期
  6. C3 只有标题 → FAIL
  7. C3 三段齐全 → PASS
  8. C4 文档里写「禁止 git reset --hard」→ 不误报（无 WARN）
  9. C4 提交正文里有真实执行记录 → WARN（且不 FAIL）
 10. 身份为 AI-B 时改 AI-B 链文件 → 不被拦（那是它自己的链路）
 11. 身份为 AI-B 时改本机链文件 → 被拦（证明链路归属真的随身份互换，而不是写死一边）

任何一条不成立就 sys.exit(1)，由 tools/check_gate.sh 挡在提交前。
用法： python tools/check_collab_selftest.py
"""
from __future__ import annotations

import os
import subprocess
import sys
import tempfile
from datetime import datetime, timedelta

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.dirname(HERE)
CHECKER = os.path.join(HERE, "check_collab.py")

# 场景里用的真实路径形态（与仓库一致，才能验证 fnmatch 的目录 / basename 两种匹配）
SYNC_FILE = "app/src/main/java/com/example/stockdiary/data/sync/AssetSyncManager.kt"
SNAPSHOT_POLICY = "app/src/main/java/com/example/stockdiary/data/sync/SyncSnapshotPolicy.kt"
OTHER_FILE = "app/src/main/java/com/example/stockdiary/ui/HomeScreen.kt"
AMBIGUOUS_FILE = (
    "app/src/main/java/com/example/stockdiary/data/repository/AmbiguousSymbolProbe.kt"
)
SYMBOL_POLICY = (
    "app/src/main/java/com/example/stockdiary/data/repository/SymbolPolicy.kt"
)
# 同属 AI-B 链路但与 AmbiguousSymbol 授权毫无关系的文件（用于授权粒度负向反证）
ADD_ASSET_DIALOG = (
    "app/src/main/java/com/example/stockdiary/ui/dialogs/AddAssetDialog.kt"
)
HANDOFF_REL = "docs/HANDOFF.md"

HANDOFF_TEMPLATE = """# 交接板 · 当前状态（一页，常改）

## 当前认领（开工写一行，收工删自己那行）

| AI（git user.name） | 开始时间 | 正在改的文件 / 模块 | 备注 |
|---|---|---|---|
{rows}

## 当前状态（占位）

- 自测用临时仓库。

## 最近交接

### {today} 00:00 · 自测 — 占位条目

- 为什么：{why}
{extra}
"""


def fmt_time(moment: datetime) -> str:
    """把 datetime 格式化成 HANDOFF 认领表要求的 `MM-DD HH:MM`。"""
    return moment.strftime("%m-%d %H:%M")


def write_file(root: str, rel: str, text: str) -> None:
    """在临时仓库里写文件（自动建父目录，统一 LF，UTF-8 无 BOM）。"""
    path = os.path.join(root, rel)
    os.makedirs(os.path.dirname(path), exist_ok=True)
    with open(path, "w", encoding="utf-8", newline="\n") as handle:
        handle.write(text)


def git(root: str, args: list[str]) -> subprocess.CompletedProcess:
    """在临时仓库里跑 git，返回 CompletedProcess（UTF-8 容错解码）。"""
    return subprocess.run(
        ["git"] + args,
        cwd=root,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        encoding="utf-8",
        errors="replace",
    )


def init_repo(root: str, user_name: str = "小伍") -> None:
    """建一个临时 git 仓库并完成首个提交（`--all` 需要 HEAD 存在）。

    注意 user.name 是**本仓库局部配置**：C1 的「别人是谁」与 C2 的「我是哪条链路」都从
    `git config user.name` 读，所以自测必须能精确控制它（这也是身份互换用例的前提）。
    """
    os.makedirs(root, exist_ok=True)
    git(root, ["init", "-q"])
    git(root, ["config", "user.name", user_name])
    git(root, ["config", "user.email", "selftest@local"])
    git(root, ["config", "core.autocrlf", "false"])
    write_file(root, "README.md", "# 自测临时仓库\n")
    git(root, ["add", "README.md"])
    git(root, ["commit", "-q", "-m", "chore: 初始化自测仓库"])


def stage(root: str, rel: str) -> None:
    """写一个文件并 git add（改暂存区，供 --staged 读取）。"""
    write_file(root, rel, "// 自测占位内容\n")
    result = git(root, ["add", "--", rel])
    if result.returncode != 0:
        raise RuntimeError(f"git add 失败：{rel}：{(result.stderr or '').strip()}")


def stage_handoff(root: str, rows: str = "| _(空，无在途认领)_ | | | |", why: str = "自测",
                  extra: str = "") -> None:
    """写入 docs/HANDOFF.md（默认认领表为空）。extra 用于插授权记录 / 危险命令示例。"""
    write_file(
        root,
        HANDOFF_REL,
        HANDOFF_TEMPLATE.format(
            rows=rows,
            today=datetime.now().strftime("%Y-%m-%d"),
            why=why,
            extra=extra,
        ),
    )


def run_checker(root: str, *args: str) -> tuple[int, str]:
    """调用校验器真实入口（含 --root 与 sys.exit 语义），返回 (退出码, 合并输出)。"""
    try:
        sys.stdout.reconfigure(encoding="utf-8")
    except (AttributeError, ValueError):
        pass
    proc = subprocess.run(
        [sys.executable, CHECKER, "--root", root, *args],
        stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT,
        encoding="utf-8",
        errors="replace",
    )
    return proc.returncode, proc.stdout or ""


def write_msg(root: str, name: str, text: str) -> str:
    """把提交信息写到临时文件，返回绝对路径（模拟 hook 传入的 $1）。"""
    path = os.path.join(root, name)
    with open(path, "w", encoding="utf-8", newline="\n") as handle:
        handle.write(text)
    return path


def main() -> None:
    """跑完全部用例并一次列出所有不成立项。"""
    failures: list[str] = []
    checks = 0

    def expect(label: str, condition: bool, detail: str = "") -> None:
        nonlocal checks
        checks += 1
        if condition:
            print(f"  PASS: {label}")
        else:
            print(f"  FAIL: {label}" + (f" -> {detail}" if detail else ""))
            failures.append(label)

    print("== check_collab.py 自测（C1 认领冲突 / C2 链路归属 / C3 提交正文 / C4 危险命令）==")

    now = datetime.now()

    with tempfile.TemporaryDirectory() as tmp:
        # ---------------- 1. C1 命中：别人认领 data/sync/* 且我改该目录下文件 ----------------
        case = os.path.join(tmp, "c1_hit")
        init_repo(case, "小伍")
        stage_handoff(
            case,
            rows=f"| AI-B | {fmt_time(now - timedelta(hours=1))} | data/sync/* | 在改同步层 |",
        )
        stage(case, SYNC_FILE)
        code, output = run_checker(case, "--staged")
        expect(
            "C1 命中：别人 1 小时前认领 data/sync/*，我改 data/sync/AssetSyncManager.kt → FAIL 并点名「谁在改」",
            code == 1 and "FAIL: C1 认领冲突" in output and "AI-B" in output
            and "data/sync/*" in output,
            f"rc={code}, 输出={output[-700:]!r}",
        )

        # ---------------- 2. C1 不命中：别人认领 A 目录，我改 B ----------------
        case = os.path.join(tmp, "c1_miss")
        init_repo(case, "小伍")
        stage_handoff(
            case,
            rows=f"| AI-B | {fmt_time(now - timedelta(hours=1))} | data/sync/* | 在改同步层 |",
        )
        stage(case, OTHER_FILE)
        code, output = run_checker(case, "--staged")
        expect(
            "C1 不命中：别人的认领在 data/sync/*，我改 ui/HomeScreen.kt → PASS（退出码 0）",
            code == 0 and "PASS: C1 认领冲突" in output and "FAIL: C1" not in output,
            f"rc={code}, 输出={output[-700:]!r}",
        )

        # ---------------- 3. C1 过期认领（5 小时前）→ 不拦，WARN 提示清理 ----------------
        case = os.path.join(tmp, "c1_expired")
        init_repo(case, "小伍")
        stage_handoff(
            case,
            rows=f"| AI-B | {fmt_time(now - timedelta(hours=5))} | data/sync/* | 忘了收工 |",
        )
        stage(case, SYNC_FILE)
        code, output = run_checker(case, "--staged")
        expect(
            "C1 过期认领（5 小时前）→ 不拦（退出码 0），但 WARN 提示删掉过期行",
            code == 0 and "WARN: C1 认领冲突" in output and "FAIL: C1" not in output
            and "过期认领" in output,
            f"rc={code}, 输出={output[-700:]!r}",
        )

        # ---------------- 4. C2 命中对方链路且无授权 → FAIL ----------------
        case = os.path.join(tmp, "c2_noauth")
        init_repo(case, "小伍")
        stage_handoff(case)
        stage(case, AMBIGUOUS_FILE)
        code, output = run_checker(case, "--staged")
        expect(
            "C2 命中对方链路（AmbiguousSymbolProbe.kt 属 AI-B）且 HANDOFF 无授权 → FAIL 并给出授权模板",
            code == 1 and "FAIL: C2 链路归属" in output and "用户已授权" in output,
            f"rc={code}, 输出={output[-700:]!r}",
        )

        # ---------------- 5. C2 命中对方链路但有「用户已授权」→ PASS ----------------
        case = os.path.join(tmp, "c2_auth")
        init_repo(case, "小伍")
        stage_handoff(
            case,
            extra=(
                f"\n- 授权：依据 docs/reviews/2026-12-04-歧义符号.md 第 3 条，用户已授权"
                f"（{datetime.now():%Y-%m-%d}）：本机实施 `AmbiguousSymbolProbe.kt` 的改动\n"
            ),
        )
        stage(case, AMBIGUOUS_FILE)
        code, output = run_checker(case, "--staged")
        expect(
            "C2 命中对方链路 + HANDOFF 有近期「用户已授权」且写明文件范围 → PASS（退出码 0）",
            code == 0 and "PASS: C2 链路归属" in output and "FAIL: C2" not in output,
            f"rc={code}, 输出={output[-700:]!r}",
        )

        # ---------------- 5b. C2 授权粒度：授权只写 AmbiguousSymbol，改 AddAssetDialog → FAIL ----------------
        # 回归 QA 第 2 条假绿：从前一条「用户已授权」放行所有 foreign 文件，
        # 这里授权明确写了 `AmbiguousSymbolProbe.kt`，改无关文件必须 FAIL。
        def auth_scoped() -> str:
            return (
                f"\n- 用户已授权（{datetime.now():%Y-%m-%d}）：本机实施 `AmbiguousSymbolProbe.kt` 的改动\n"
            )

        case = os.path.join(tmp, "c2_scope_mismatch")
        init_repo(case, "小伍")
        stage_handoff(case, extra=auth_scoped())
        stage(case, ADD_ASSET_DIALOG)
        code, output = run_checker(case, "--staged")
        expect(
            "C2 授权文件与改动文件不匹配（授权 AmbiguousSymbol，改 AddAssetDialog）→ FAIL",
            code == 1 and "FAIL: C2 链路归属" in output and "只覆盖" in output,
            f"rc={code}, 输出={output[-700:]!r}",
        )

        # ---------------- 5c. C2 授权粒度：授权写明的文件，改它就 PASS ----------------
        case = os.path.join(tmp, "c2_scope_match")
        init_repo(case, "小伍")
        stage_handoff(case, extra=auth_scoped())
        stage(case, AMBIGUOUS_FILE)
        code, output = run_checker(case, "--staged")
        expect(
            "C2 授权匹配改动文件（授权 AmbiguousSymbolProbe，改它）→ PASS",
            code == 0 and "PASS: C2 链路归属" in output and "FAIL: C2" not in output,
            f"rc={code}, 输出={output[-700:]!r}",
        )

        # ---------------- 5d. C2 无文件范围授权：FAIL（旧格式不再整体放行） ----------------
        case = os.path.join(tmp, "c2_scope_unscoped")
        init_repo(case, "小伍")
        stage_handoff(case, extra=auth_scoped().replace("`AmbiguousSymbolProbe.kt` 的改动", "一批数据安全修复"))
        stage(case, ADD_ASSET_DIALOG)
        code, output = run_checker(case, "--staged")
        expect(
            "C2 无文件范围授权（token 为空）→ FAIL，提示无法证明覆盖本文件",
            code == 1 and "FAIL: C2 链路归属" in output and "没有写明文件/模块范围" in output,
            f"rc={code}, 输出={output[-700:]!r}",
        )

        # ---------------- 5e. C2 只写函数名/非范围 token：同样 FAIL ----------------
        case = os.path.join(tmp, "c2_scope_function")
        init_repo(case, "小伍")
        stage_handoff(
            case,
            extra=f"\n- 用户已授权（{datetime.now():%Y-%m-%d}）：`checkSymbolRename` 已确认\n",
        )
        stage(case, ADD_ASSET_DIALOG)
        code, output = run_checker(case, "--staged")
        expect(
            "C2 授权 token 只是函数名（无文件范围）→ FAIL，不能退化为整体放行",
            code == 1 and "FAIL: C2 链路归属" in output and "没有写明文件/模块范围" in output,
            f"rc={code}, 输出={output[-700:]!r}",
        )

        # ---------------- 5f. C2 「未经用户授权」不是授权 ----------------
        case = os.path.join(tmp, "c2_negated_auth")
        init_repo(case, "小伍")
        stage_handoff(
            case,
            extra=(
                f"\n- 依据 docs/reviews/2026-12-04-歧义符号.md 第 3 条，未经用户授权，"
                f"不得修改 `AmbiguousSymbolProbe.kt`\n"
            ),
        )
        stage(case, AMBIGUOUS_FILE)
        code, output = run_checker(case, "--staged")
        expect(
            "C2 否定句「未经用户授权」→ 不算授权，FAIL",
            code == 1 and "FAIL: C2 链路归属" in output,
            f"rc={code}, 输出={output[-700:]!r}",
        )

        # ---------------- 5g. 授权行只有旧文档日期、没有括号日期 → 取行内最后一个日期 ----------------
        # 「依据 docs/reviews/<日期>-标题.md 第 N 条，用户已授权」是合法写法，但文档日期不是授权日期。
        # 本行没有「（YYYY-MM-DD）」，退回行内最后一个日期（2019-01-01）→ 必须判过期 FAIL。
        case = os.path.join(tmp, "c2_doc_date_only")
        init_repo(case, "小伍")
        stage_handoff(
            case,
            extra=(
                "\n- 依据 docs/reviews/2019-01-01-旧评审.md 第 3 条，用户已授权："
                "本机实施 `AmbiguousSymbolProbe.kt` 的改动\n"
            ),
        )
        stage(case, AMBIGUOUS_FILE)
        code, output = run_checker(case, "--staged")
        expect(
            "C2 授权行只有旧文档日期（无括号日期）→ 取行内最后一个日期判时效，过期 FAIL",
            code == 1 and "FAIL: C2 链路归属" in output,
            f"rc={code}, 输出={output[-700:]!r}",
        )

        # ---------------- 5h. 授权行多个日期 → 取最后一个（最新），不取首个 ----------------
        case = os.path.join(tmp, "c2_multi_date")
        init_repo(case, "小伍")
        stage_handoff(
            case,
            extra=(
                f"\n- 用户已授权：2020-01-01 的旧结论已复核，{datetime.now():%Y-%m-%d} "
                "起实施 `AmbiguousSymbolProbe.kt` 的改动\n"
            ),
        )
        stage(case, AMBIGUOUS_FILE)
        code, output = run_checker(case, "--staged")
        expect(
            "C2 授权行含旧文档日期 + 最新日期 → 取最后一个（今天）判时效 → PASS",
            code == 0 and "PASS: C2 链路归属" in output and "FAIL: C2" not in output,
            f"rc={code}, 输出={output[-700:]!r}",
        )

        # ---------------- 6. C3 只有标题 → FAIL ----------------
        case = os.path.join(tmp, "c3_title_only")
        init_repo(case, "小伍")
        stage_handoff(case)
        stage(case, OTHER_FILE)
        msg = write_msg(case, "msg_title_only.txt", "feat(ui): 只写了个标题\n")
        code, output = run_checker(case, "--msg-file", msg)
        expect(
            "C3 只有标题、无正文 → FAIL 并提示三段模板",
            code == 1 and "FAIL: C3 提交正文三段" in output and "为什么" in output,
            f"rc={code}, 输出={output[-700:]!r}",
        )

        # ---------------- 7. C3 三段齐全 → PASS ----------------
        case = os.path.join(tmp, "c3_full")
        init_repo(case, "小伍")
        stage_handoff(case)
        stage(case, OTHER_FILE)
        msg = write_msg(
            case,
            "msg_full.txt",
            "feat(ui): 首页增加空态提示\n"
            "\n"
            "为什么：用户反馈空仓时首页白屏，看不出是没数据还是没加载。\n"
            "取舍：不做什么全局加载动画，已知下拉刷新仍会短暂白屏。\n"
            "验证：compileDebugKotlin 通过；HomeScreenTest 12 例全绿。\n",
        )
        code, output = run_checker(case, "--msg-file", msg)
        expect(
            "C3 三段齐全（为什么 / 取舍 / 验证）→ PASS",
            code == 0 and "PASS: C3 提交正文三段" in output,
            f"rc={code}, 输出={output[-700:]!r}",
        )

        # ---------------- 8. C4 文档里写「禁止 reset --hard」→ 不误报 ----------------
        case = os.path.join(tmp, "c4_no_false_positive")
        init_repo(case, "小伍")
        stage_handoff(
            case,
            why="**禁止抹掉对方工作区**：不要 `git checkout -- .` / `git reset --hard` / "
                "`git clean -fd` / `git commit -a`。",
        )
        git(case, ["add", HANDOFF_REL])
        git(case, ["commit", "-q", "-m", "docs(交接): 写入协作硬规则"])
        code, output = run_checker(case, "--all")
        expect(
            "C4 文档里写「禁止 git reset --hard」等规则 → 不误报（无 WARN、退出码 0）",
            code == 0 and "WARN: C4" not in output and "PASS: C4" in output,
            f"rc={code}, 输出={output[-700:]!r}",
        )

        # ---------------- 9. C4 提交正文里有真实执行记录 → WARN ----------------
        case = os.path.join(tmp, "c4_real_hit")
        init_repo(case, "小伍")
        stage_handoff(case)
        git(case, ["add", HANDOFF_REL])
        git(
            case,
            [
                "commit", "-q", "-m", "chore: 清理工作区",
                "-m", "为什么：本地冲突太多，当时手动执行了 git reset --hard origin/main 清掉。\n"
                      "取舍：对方的未提交改动一并丢失，无法恢复。\n"
                      "验证：git status 干净。",
            ],
        )
        code, output = run_checker(case, "--all")
        expect(
            "C4 提交正文里有真实 `git reset --hard` 执行记录 → WARN（退出码仍 0，不拦提交）",
            code == 0 and "WARN: C4 危险命令痕迹" in output and "reset --hard" in output,
            f"rc={code}, 输出={output[-700:]!r}",
        )

        # ---------------- 10/11. 身份互换：AI-B 的「自己链路」是 AI-B 链，本机链变「对方」 ----------------
        # 判据来自 `git config user.name`（OWNER_LOCAL / OWNER_AI_B 常量），所以两边的拦截
        # **必须对称**：只证明「AI-B 改 AI-B 链不被拦」不够，还要证明「AI-B 改本机链会被拦」，
        # 否则链路表写死成「永远拦 X」也能过。
        case = os.path.join(tmp, "identity_swap_own")
        init_repo(case, "AI-B")
        stage_handoff(case)
        stage(case, SYMBOL_POLICY)
        code, output = run_checker(case, "--staged")
        expect(
            "身份 AI-B 时改 SymbolPolicy.kt（AI-B 链）→ 属自己链路，不被拦",
            code == 0 and "PASS: C2 链路归属" in output and "FAIL: C2" not in output,
            f"rc={code}, 输出={output[-700:]!r}",
        )

        case = os.path.join(tmp, "identity_swap_foreign")
        init_repo(case, "AI-B")
        stage_handoff(case)
        stage(case, SNAPSHOT_POLICY)
        code, output = run_checker(case, "--staged")
        expect(
            "身份 AI-B 时改 SyncSnapshotPolicy.kt（本机链）→ 变成「对方链路」，FAIL（表确实互换了）",
            code == 1 and "FAIL: C2 链路归属" in output and "本机" in output,
            f"rc={code}, 输出={output[-700:]!r}",
        )

    print("=" * 60)
    if failures:
        print(f"SELFTEST FAILED: {len(failures)} 条断言不成立")
        for item in failures:
            print("  -", item)
        sys.exit(1)
    print(
        f"SELFTEST PASSED: {checks} 条断言全部成立（C1 命中/不命中/过期、C2 有授权/无授权/授权粒度、"
        "C2 授权日期取法（括号日期优先 / 退回行内最后一个日期）、"
        "C3 只有标题/三段齐全、C4 不误报/真记录、身份互换两个方向）"
    )


if __name__ == "__main__":
    main()
