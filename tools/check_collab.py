#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
【多 AI 协作机械化检查 · 零依赖 · 毫秒级】

`AGENTS.md` 把协作规则写成了文字，`docs/HANDOFF.md` 把交接写成表格，但两者都**靠自觉**。
2026-12-04 一天内真实发生过三件事，全部是「规则写了、没人检查」：

  ① 两个 AI 在同一工作区并发改文件，一侧的测试文件被整文件回退到 HEAD，还冒出过
     一份谁都没写的版本 —— `AGENTS.md` 明明写着「禁止抹掉对方工作区」。
  ② `AGENTS.md`「单主清单」写明「符号归一 / 修复链」归 AI-B，本机却改了
     `data/repository/AmbiguousSymbol*.kt`（正属该链路），**没留任何授权记录**。
  ③ 三笔提交只有标题、没有正文，取舍全丢，事后只能从 diff 反推。

本脚本把这三件事钉成四条机器可判的规则（编号固定，便于在交接里互相引用）：

  C1 认领冲突：`docs/HANDOFF.md`「## 当前认领」表里，**别人的**未过期（4 小时内）认领
     与本次提交的暂存文件路径有交集 → FAIL。宁可误报也不漏报；误报时删过期认领行即可消。
  C2 链路归属：暂存文件命中**对方链路**（表见下方 CHAIN_*，抄自 AGENTS.md「单主清单」）时，
     必须有 7 天内的「用户已授权」记录，否则 FAIL。规则允许跨链路，但要求留下依据。
  C3 提交正文三段：正文（去掉标题与 `#` 注释）必须能匹配「为什么 / 取舍 / 验证」三段语义。
     不达标 FAIL —— 这是 ③ 的直接对策。纯文档提交（暂存全是 .md）降为 WARN。
  C4 危险命令痕迹：扫描 HANDOFF 与最近 5 条提交正文，出现 `checkout -- .` / `reset --hard` /
     `git clean -fd` / `commit -a` 作为**执行记录**时 WARN。同一行含「禁止 / 不要 / 别」
     的说明性文字不算 —— 否则文档里那句「禁止 reset --hard」会天天误报。

## 为什么 C2 的判据是「文件」而不是「代码段」
AGENTS.md 的链路表里写的是 `AssetRepository` 修复段这种**函数级**范围，静态判断「这次改的
是不是修复段」需要解析 Kotlin，成本远高于收益，且一旦解析失败就会静默放行（假绿）。
所以这里按**整文件**判定：只要暂存了 `AssetRepository.kt` 就要求授权记录。误报的代价是
多写一行授权依据，漏报的代价是两条链路口径打架、单测全绿但线上取价错 —— 两者不对称，
一律从严。

## 为什么解析失败只 WARN 不 FAIL
HANDOFF 是人和 AI 手写的 markdown 表格，格式漂移是常态。C1 的表格读不出来时判 FAIL 会让
「改个文档就被挡住」，判 WARN 才可持续。但**读不到授权记录**这类「本该有、却没有」的情形
仍然 FAIL —— 静默放行才是真正的危险。

用法：
  python tools/check_collab.py --staged              # pre-commit：检查暂存区（C1 + C2）
  python tools/check_collab.py --msg-file <path>     # commit-msg：检查提交信息（C3）
  python tools/check_collab.py --all                 # 门禁：全量（C1 + C2 + C4）
  python tools/check_collab.py --all --root <dir>    # 自测用：在临时仓库上跑

退出码：任一 FAIL → 1；仅 WARN → 0。
"""
from __future__ import annotations

import argparse
import fnmatch
import os
import re
import subprocess
import sys
from datetime import datetime, timedelta
from pathlib import Path

# ROOT 默认为本脚本所在 tools/ 的上一级（仓库根）；--root 可覆盖，供 selftest 在临时仓库上跑。
ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))

HANDOFF_REL = "docs/HANDOFF.md"
CLAIM_SECTION_TITLE = "## 当前认领"
CLAIM_TTL_HOURS = 4        # 认领有效期：开始时间在 4 小时内视为「还在改」
AUTH_TTL_DAYS = 7          # 跨链路授权记录的有效期
COMMITS_FOR_C4 = 5         # C4 扫描最近几条提交正文

# ---- 身份映射（改 AGENTS.md「身份标识」一节时同步此处）----
# 本机 = 小伍 <workbuddy@local>；另一个 AI 约定为 AI-B。凡是认不出来的名字，一律按 AI-B
# 处理（宁可把「不知道是谁」当成对方，也不当成自己：把自己误判成对方只会多一次授权记录，
# 把对方误判成自己会直接放行跨链路改动）。
IDENTITY_LOCAL = "小伍"
OWNER_LOCAL = "本机"
OWNER_AI_B = "AI-B"

# ---- 链路表：抄自 AGENTS.md「单主清单（同一条链路只由一人改）」 ----
# ⚠️ 改 AGENTS.md 时同步此表。这里只列**文件名级**模式（见文件头「为什么 C2 的判据是文件」）。
# `*` 由 fnmatch 解释，同时匹配「整路径」与「basename」，因此 `PriceSync*` 既命中
# `PriceSyncCoordinator.kt` 也命中 `PriceSyncRoundPolicy.kt`。
CHAIN_AI_B = (
    "SymbolPolicy*.kt",          # 符号归一策略
    "AssetRepository*.kt",       # 含「修复段」（无法切分函数，按整文件从严）
    "*SymbolRepair.kt",          # 各条修复链（Otc / SzPrefixedFund / Delisted …）
    "AddAssetDialog*.kt",
    "EditAssetDialog*.kt",
    "AssetInputValidation*.kt",
    "AmbiguousSymbol*.kt",       # 2026-12-04 新增的双源探测（正属该链路）
)
CHAIN_LOCAL = (
    "CloseRefreshPolicy*.kt",    # 收盘刷新
    "SyncSnapshotPolicy*.kt",    # 快照口径
    "PriceSync*.kt",             # 同步 / 调度
    "Snapshot*.kt",              # 快照读写
    "MarketClock*.kt",
)

# ---- C3 三段关键词（宽松匹配；故意不收「改了什么」这类描述句，因为标题已经写了）----
C3_SEGMENTS = (
    ("为什么", re.compile(r"为什么|原因|动机")),
    ("取舍", re.compile(r"取舍|不做什么|已知|局限")),
    ("验证", re.compile(r"验证|测试|门禁|compile|BUILD", re.I)),
)
C3_TEMPLATE = (
    "正文模板（三段各一行即可）：\n"
    "  为什么：<现象 / 证据 / 动机>\n"
    "  取舍：<没做什么、已知局限>\n"
    "  验证：<跑了什么命令、结果如何>"
)

# ---- C4 危险命令（作为执行记录出现时 WARN）----
DANGER_PATTERNS = (
    ("checkout -- .", re.compile(r"checkout\s+--\s+\.(?:\s|$)")),
    ("reset --hard", re.compile(r"reset\s+--hard")),
    ("git clean -fd", re.compile(r"clean\s+-[a-z]*f[a-z]*d|clean\s+-[a-z]*d[a-z]*f")),
    ("commit -a", re.compile(r"commit\s+-{1,2}(?:a|am)\b")),
)
# 同一行出现这些词，说明是在「讲规矩」而不是「记流水」，不算痕迹。
DANGER_EXEMPT_WORDS = ("禁止", "不要", "别", "严禁", "never", "Don't", "don't")


class RuleResult:
    """一条规则的输出集合：可有多行（多个冲突各一行），WARN 不影响通过状态。"""

    def __init__(self, name: str) -> None:
        self.name = name
        self.passed = True
        self.lines: list[str] = []

    def ok(self, evidence: str) -> None:
        """记录一条 PASS。"""
        self.lines.append(f"PASS: {self.name} — {evidence}")

    def warn(self, evidence: str) -> None:
        """记录一条 WARN：需要人看一眼，但不拦截提交。"""
        self.lines.append(f"WARN: {self.name} — {evidence}")

    def bad(self, evidence: str) -> None:
        """记录一条 FAIL，并把整条规则判为不通过。"""
        self.passed = False
        self.lines.append(f"FAIL: {self.name} — {evidence}")


# ---------------------------------------------------------------- git 小工具

def git(args: list[str], root: str, check: bool = False) -> subprocess.CompletedProcess:
    """在 root 下跑一条 git 命令，返回 CompletedProcess（text 模式、UTF-8 容错解码）。

    中文路径下 Windows 控制台默认 cp936，必须显式 encoding 才不会乱码；路径列表一律用
    `-z`（NUL 分隔）取，避免 git 默认的 `core.quotePath` 把中文路径转义成 `\\346\\226\\271`。
    """
    proc = subprocess.run(
        ["git"] + args,
        cwd=root,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        encoding="utf-8",
        errors="replace",
    )
    if check and proc.returncode != 0:
        raise RuntimeError(
            "git " + " ".join(args) + f" 失败：{(proc.stderr or '').strip()[:300]}"
        )
    return proc


def split_nul(out: str) -> list[str]:
    """把 `-z` 输出的 NUL 分隔串切成路径列表（去掉空项）。"""
    return [item for item in out.split("\0") if item.strip()]


def git_identity(root: str) -> str:
    """当前仓库的 git user.name（识别「我是谁」的唯一依据）。取不到时返回空串。"""
    proc = git(["config", "user.name"], root)
    return (proc.stdout or "").strip()


def current_owner(root: str) -> str:
    """把 git user.name 映射成链路归属：`小伍` = 本机，其余一律 = AI-B。"""
    return OWNER_LOCAL if git_identity(root) == IDENTITY_LOCAL else OWNER_AI_B


def staged_files(root: str) -> list[str]:
    """暂存区里**新增或修改**的文件（不含删除：删除不需要链路授权）。

    `--diff-filter=ACMR` 排除 D（删除）与 U（未合并），避免「只删了自己的文件」也被拦。
    """
    proc = git(["diff", "--cached", "--name-only", "--diff-filter=ACMR", "-z"], root)
    if proc.returncode != 0:
        return []
    return split_nul(proc.stdout or "")


def changed_files(root: str) -> list[str]:
    """`--all` 用的变更集：相对 HEAD 的改动（暂存 + 未暂存）+ 未跟踪文件。

    门禁是在提交**之前**跑的，所以不能只看暂存区 —— 只 add 了一半的改动同样危险。
    HEAD 不存在（空仓库）时 `git diff HEAD` 会失败，退化为只看暂存区。
    """
    files = split_nul(git(["diff", "HEAD", "--name-only", "--diff-filter=ACMR", "-z"], root).stdout or "")
    if not files:
        files = staged_files(root)
    untracked = split_nul(
        git(["ls-files", "--others", "--exclude-standard", "-z"], root).stdout or ""
    )
    seen: list[str] = []
    for item in files + untracked:
        if item not in seen:
            seen.append(item)
    return seen


def recent_commit_bodies(root: str, count: int) -> list[tuple[str, str]]:
    """取最近 count 条提交的 (hash, 正文)，供 C4 扫描。"""
    sep = "--COLLAB-COMMIT-END--"
    proc = git(["log", f"-{count}", "--format=%h%n%B" + sep], root)
    if proc.returncode != 0 or not (proc.stdout or "").strip():
        return []
    bodies: list[tuple[str, str]] = []
    for chunk in proc.stdout.split(sep):
        chunk = chunk.strip("\n")
        if not chunk.strip():
            continue
        lines = chunk.splitlines()
        bodies.append((lines[0].strip(), "\n".join(lines[1:])))
    return bodies


# ---------------------------------------------------------------- HANDOFF 解析

def read_handoff(root: str) -> str | None:
    """读 docs/HANDOFF.md；不存在返回 None（C1/C2/C4 各自决定降级方式）。"""
    path = Path(root) / HANDOFF_REL
    if not path.is_file():
        return None
    return path.read_text(encoding="utf-8", errors="replace")


def extract_section(text: str, title: str) -> str | None:
    """截取 `## <title>` 到下一个二级标题（`##` 而非 `###`）之间的内容。

    用行首 `## ` 判断章节边界，不能用 `startswith('##')` —— 那会把 `### 2026-12-04`
    这级三级标题也当成边界，导致「当前认领」表后面紧跟的下一条交接被截掉。
    """
    lines = text.splitlines()
    start: int | None = None
    for index, line in enumerate(lines):
        if start is None:
            if line.strip().startswith(title):
                start = index + 1
            continue
        stripped = line.strip()
        if stripped.startswith("## ") or stripped == "##":
            return "\n".join(lines[start:index])
    if start is None:
        return None
    return "\n".join(lines[start:])


def parse_claim_rows(text: str) -> tuple[list[dict], list[str]]:
    """解析「当前认领」表 → (数据行列表, 格式告警列表)。

    只做宽容解析：表格缺列 / 缺分隔行都记 WARN，绝不抛异常（HANDOFF 是手写 markdown）。
    """
    section = extract_section(text, CLAIM_SECTION_TITLE)
    if section is None:
        return [], ["docs/HANDOFF.md 里找不到「当前认领」小节，C1 无法判断（建议补上该小节）"]

    table_lines = [line for line in section.splitlines() if line.strip().startswith("|")]
    if not table_lines:
        return [], ["「当前认领」小节里没有表格行，C1 无法判断（表头应为 | AI（git user.name） | 开始时间 | 正在改的文件 / 模块 | 备注 |）"]

    warnings: list[str] = []
    rows: list[dict] = []
    header_checked = False
    for number, line in enumerate(table_lines, start=1):
        cells = [cell.strip() for cell in line.strip().strip("|").split("|")]
        # 分隔行 |---|---| 与表头一起跳过
        if all(re.fullmatch(r":?-{2,}:?", cell) for cell in cells if cell):
            continue
        if not header_checked:
            header_checked = True
            if "AI" not in line:
                warnings.append(f"「当前认领」第 {number} 个表格行不像表头（缺 AI 列），仍按 4 列解析")
            continue
        if len(cells) < 4:
            warnings.append(
                f"「当前认领」表格第 {number} 个数据行只有 {len(cells)} 列（应为 4 列）：{line.strip()[:60]}"
            )
            cells += [""] * (4 - len(cells))
        rows.append(
            {
                "ai": cells[0],
                "start_raw": cells[1],
                "files_raw": cells[2],
                "note": cells[3],
                "line": line.strip(),
            }
        )
    return rows, warnings


CLAIM_TIME_RE = re.compile(r"(\d{1,2})-(\d{1,2})\s+(\d{1,2}):(\d{2})")


def parse_claim_time(raw: str, now: datetime) -> datetime | None:
    """解析 `MM-DD HH:MM`（按当年补年份，跨年时回退一年）；解析不出来返回 None。

    跨年处理：1 月 1 日看到 `12-31 23:00` 应理解为**去年**，否则会算出一个未来 11 个月的
    时间、让一条陈年认领永久「未过期」，从此天天拦人。
    """
    match = CLAIM_TIME_RE.search(raw or "")
    if match is None:
        return None
    month, day, hour, minute = (int(group) for group in match.groups())
    try:
        parsed = datetime(now.year, month, day, hour, minute)
    except ValueError:  # 2 月 29 日等非法日期
        return None
    if parsed - now > timedelta(days=1):
        try:
            parsed = parsed.replace(year=now.year - 1)
        except ValueError:
            return None
    return parsed


def split_claim_tokens(raw: str) -> list[str]:
    """把「正在改的文件 / 模块」列拆成若干 token（逗号 / 顿号 / 分号 / 换行分隔）。"""
    tokens = re.split(r"[,，、;；\n]", raw or "")
    cleaned: list[str] = []
    for token in tokens:
        token = token.strip().strip("`").strip()
        token = token.strip("()（）").strip()
        if token and token not in cleaned:
            cleaned.append(token)
    return cleaned


def token_matches_path(token: str, path: str) -> bool:
    """认领 token 与文件路径的**宽松**匹配（目录前缀 / 全路径段 / basename / 通配）。

    判据是「宁可误报」：漏报会让两个人同时改同一条链路却互不知情，代价远高于一次误报。
    支持四种写法：
      - 目录前缀：`app/src/main/java/.../data/repository` 命中其下任意文件；
      - 路径段序列：`data/sync` 命中 `.../com/.../data/sync/AssetSyncManager.kt`；
      - basename / 去扩展名：`SymbolPolicy` 命中 `SymbolPolicy.kt`；
      - 通配：`data/sync/*`、`*SymbolRepair.kt`（fnmatch，`*` 可跨越 `/`）。
    """
    token = (token or "").strip().strip("/")
    if not token:
        return False
    normalized = path.replace(os.sep, "/").replace("\\", "/")
    base = normalized.rsplit("/", 1)[-1]
    stem = base.rsplit(".", 1)[0] if "." in base else base

    if any(char in token for char in "*?"):
        segments = normalized.split("/")
        if fnmatch.fnmatchcase(normalized, token):
            return True
        if fnmatch.fnmatchcase(normalized, "*/" + token):
            return True
        for index in range(len(segments)):
            if fnmatch.fnmatchcase("/".join(segments[index:]), token):
                return True
        return False

    if normalized == token or normalized.startswith(token + "/"):
        return True
    if ("/" + token + "/") in ("/" + normalized):
        return True
    if normalized.endswith("/" + token):
        return True
    return base == token or stem == token


# ---------------------------------------------------------------- C1 认领冲突

def check_c1(root: str, files: list[str], now: datetime) -> RuleResult:
    """C1：别人的未过期认领与本次变更文件有交集 → FAIL。

    过期认领（超过 4 小时）不拦、只 WARN 提示删掉那一行：认领表是手写的，忘了收工是常态，
    因为一条忘记删的旧行把所有人都拦住，机制会被绕过。所以「过期」= 提醒，「在途」= 拦截。
    """
    result = RuleResult("C1 认领冲突")
    text = read_handoff(root)
    if text is None:
        result.warn("docs/HANDOFF.md 不存在，无法检查认领冲突（C1 降级为提醒）")
        return result

    rows, warnings = parse_claim_rows(text)
    for warning in warnings:
        result.warn(warning)

    me = git_identity(root)
    inspected = 0
    active_claims = 0
    expired: list[str] = []
    conflicts: list[tuple[str, dict, str, str]] = []

    for row in rows:
        ai = row["ai"].strip().strip("`").strip()
        # 占位行（_(空，无在途认领)_ / — / 空）直接跳过
        if not ai or ai.startswith("_") or ai in ("—", "-", "/"):
            continue
        if ai.casefold() == (me or "").casefold():
            inspected += 1
            # L2：自己的过期认领也给 WARN（不 FAIL）——规矩是「收工删自己那行」，
            # 以前自己那行直接 continue，忘了删也没人提醒，表会越积越脏。
            own_start = parse_claim_time(row["start_raw"], now)
            if own_start is not None and now - own_start > timedelta(hours=CLAIM_TTL_HOURS):
                hours = (now - own_start).total_seconds() / 3600
                result.warn(
                    f"你自己的认领行已过期但没删：{ai}（开始于 {own_start:%m-%d %H:%M}，"
                    f"已 {hours:.1f} 小时）——收工后请删掉「当前认领」里这一行"
                )
            continue  # 自己那行不算冲突
        inspected += 1
        start = parse_claim_time(row["start_raw"], now)
        if start is None:
            result.warn(
                f"认领行认不出开始时间（应为 MM-DD HH:MM）：「{row['line'][:70]}」——"
                "这一行按「无时效」处理，不参与冲突判断；建议改成 `MM-DD HH:MM` 格式"
            )
            continue
        if now - start > timedelta(hours=CLAIM_TTL_HOURS):
            hours = (now - start).total_seconds() / 3600
            expired.append(f"{ai}（开始于 {start:%m-%d %H:%M}，已 {hours:.1f} 小时）：{row['files_raw'] or '(未写文件)'}")
            continue
        active_claims += 1
        for path in files:
            for token in split_claim_tokens(row["files_raw"]):
                if token_matches_path(token, path):
                    conflicts.append((ai, row, token, path))
                    break

    if conflicts:
        for ai, row, token, path in conflicts:
            result.bad(
                f"「{ai}」正在改 `{row['files_raw']}`（开始 {row['start_raw']}，{row['note'] or '无备注'}），"
                f"你这次要提交 `{path}`（命中其声明的 `{token}`）。"
                "建议：①等对方收工（4 小时内）再改；②换一个模块；"
                f"③确需同时改，先在 {HANDOFF_REL}「当前认领」里写清谁改哪一段并请对方确认"
            )
        return result

    for item in expired:
        result.warn(
            f"有过期认领未清理：{item} —— 请当事人删掉自己在「当前认领」里的那一行"
            "（认领只表示「正在改」，超过 4 小时视为已收工）"
        )

    if not inspected:
        result.ok("「当前认领」无在途认领行（表里只有占位行），无需比对")
    else:
        result.ok(
            f"无冲突：检查了 {inspected} 条认领行（其中 {active_claims} 条在途、{len(expired)} 条过期），"
            f"本次 {len(files)} 个变更文件与「别人的」在途认领无路径交集"
        )
    return result


# ---------------------------------------------------------------- C2 链路归属

def chain_hit(path: str) -> tuple[str | None, str | None]:
    """判断一个文件属于哪条链路 → (归属, 命中的模式)；不属于任何链路返回 (None, None)。"""
    normalized = path.replace(os.sep, "/").replace("\\", "/")
    base = normalized.rsplit("/", 1)[-1]
    for owner, patterns in ((OWNER_AI_B, CHAIN_AI_B), (OWNER_LOCAL, CHAIN_LOCAL)):
        for pattern in patterns:
            if (
                fnmatch.fnmatchcase(base, pattern)
                or fnmatch.fnmatchcase(normalized, pattern)
                or fnmatch.fnmatchcase(normalized, "*/" + pattern)
            ):
                return owner, pattern
    return None, None


# 授权关键词：HANDOFF 历史记录两种写法都用过（「用户已授权」/「用户授权」），
# 只认前者会漏掉 12-04 23:15 与 12-05 19:25 两条真实授权，必须一并识别。
AUTH_KEYWORDS = ("用户已授权", "用户授权")

# 否定/未完成前缀：这些词紧挨在关键词前时不是授权，例如
# 「未经用户授权」「待用户授权」「需要用户授权」。
# 只做子串匹配会把「未经用户授权」误判成授权，等于把禁止项当放行项。
_AUTH_NEGATION_PREFIXES = (
    "未", "未经", "待", "需", "需要", "申请", "请求", "等待", "无", "无需", "不是", "并非",
)


def _is_authorization_line(line: str) -> bool:
    """该行是否在陈述「已获得授权」，排除否定/未完成写法。"""
    for keyword in AUTH_KEYWORDS:
        start = 0
        while True:
            index = line.find(keyword, start)
            if index < 0:
                break
            prefix = line[max(0, index - 4):index]
            if not any(prefix.endswith(negative) for negative in _AUTH_NEGATION_PREFIXES):
                return True
            start = index + len(keyword)
    return False
DATE_RE = re.compile(r"(\d{4}-\d{2}-\d{2})|(\d{1,2}-\d{1,2})")
# 授权语义自己的日期：`用户已授权（2026-12-12）` / `用户授权(2026-12-12)`。
# 必须与行内其它日期（常出现在 `docs/reviews/<日期>-标题.md` 的文档名里）区分开，
# 否则「依据 2026-12-04 的评审，用户已授权（今天）」会被按 8 天前判过期。
AUTH_PAREN_DATE_RE = re.compile(
    r"(?:用户已授权|用户授权)[^()（）\n]{0,12}?[（(]\s*(\d{4}-\d{2}-\d{2})\s*[）)]"
)
# 授权行里反引号包住的文件 / 模块 token。例：`AmbiguousSymbol*.kt`、
# `data/repository/AmbiguousSymbol{Probe,Rename}.kt`、中文模块名 `符号归一 / 修复链`。
AUTH_TOKEN_RE = re.compile(r"`([^`]+)`")


def parse_authorizations(text: str, now: datetime) -> list[dict]:
    """解析 HANDOFF 里所有授权记录 → 每条 {fresh, undated, evidence, tokens}。

    一条授权记录 = 一个含授权关键词、且不是「未经/待/需要…授权」的行。
    tokens 是该行里反引号包住的文件/模块范围；没有范围 token 的授权按「无文件范围」
    处理，check_c2 会**拒绝**（无法证明覆盖本文件），不再整体放行。
    时效判定取该行之前最近的一个日期（交接条目标题形如 `### 2026-12-04 18:55 …`）；
    行内自带日期时以行内为准，取法分两级：
    1. `用户已授权（2026-12-04）` 括号内的日期（授权语义自己的日期，优先）；
    2. 没有第 1 级时取行内**最后一个**日期（行内第一个日期常常只是
       `docs/reviews/<日期>-标题.md` 的文档日期，不代表授权发生在哪天）。
    找不到日期 → undated。
    """
    lines = text.splitlines()
    auths: list[dict] = []
    last_date: datetime | None = None
    for line in lines:
        if _is_authorization_line(line):
            effective_date = last_date
            paren = AUTH_PAREN_DATE_RE.search(line)
            parsed = _parse_loose_date(paren.group(1), now) if paren is not None else None
            if parsed is not None:
                effective_date = parsed
            else:
                inline_dates = list(DATE_RE.finditer(line))
                if inline_dates:
                    parsed = _parse_loose_date(inline_dates[-1].group(0), now)
                    if parsed is not None:
                        effective_date = parsed
            tokens = [token.strip() for token in AUTH_TOKEN_RE.findall(line) if token.strip()]
            auths.append(
                {
                    "fresh": effective_date is not None
                    and now - effective_date <= timedelta(days=AUTH_TTL_DAYS),
                    "undated": effective_date is None,
                    "evidence": line.strip()[:100],
                    "tokens": tokens,
                }
            )
            continue
        # 交接条目标题形如 `### 2026-12-04 18:55 …`：记住最近日期，供后面的授权行判时效。
        date_match = DATE_RE.search(line)
        if date_match is not None:
            parsed = _parse_loose_date(date_match.group(0), now)
            if parsed is not None:
                last_date = parsed
    return auths


# 中文模块名 → 链路归属（复用 AGENTS.md「单主清单」语义，与 CHAIN_AI_B/CHAIN_LOCAL 对齐）。
# 授权行写「符号归一 / 修复链」即覆盖 AI-B 链路全部文件；写「快照 / 同步 / 收盘」覆盖本机链路。
MODULE_OWNERS = (
    ("符号归一", OWNER_AI_B),
    ("修复链", OWNER_AI_B),
    ("数据安全", OWNER_AI_B),
    ("AI-B", OWNER_AI_B),
    ("快照", OWNER_LOCAL),
    ("同步", OWNER_LOCAL),
    ("收盘", OWNER_LOCAL),
    ("本机", OWNER_LOCAL),
)


def classify_auth_token(token: str, path: str) -> bool | None:
    """单个 token 对 path 的判定 → True=覆盖 / False=是范围但不覆盖 / None=不是范围 token。

    三类 token：
    - 文件 / glob（以 .kt 结尾，或含 `/` 且无中文）→ 有效范围，用 token_matches_path + basename 匹配；
      花括号展开 `AmbiguousSymbol{Probe,Rename}.kt` 逐个模式试。
    - 中文模块名（含中文）→ 有效范围，按 MODULE_OWNERS 映射到链路，要求 path 同链路。
    - 纯 ASCII 碎片（函数名 `repairLdDirtySymbols`、commit hash、分支名）→ **不是范围 token**，
      返回 None。不能把它们当成"模块名放行一切"——那是本次要修的假绿根因。
    """
    normalized = path.replace(os.sep, "/").replace("\\", "/")
    base = normalized.rsplit("/", 1)[-1]

    brace = re.search(r"\{([^{}]+)\}", token)
    variants = ([token[: brace.start()] + alt + token[brace.end():]
                 for alt in brace.group(1).split(",")] if brace else [token])

    has_scope = False
    for variant in variants:
        v = variant.strip()
        if not v:
            continue
        if v.endswith(".kt") or ("/" in v and not re.search(r"[\u4e00-\u9fff]", v)):
            has_scope = True
            if (token_matches_path(v, normalized)
                    or fnmatch.fnmatchcase(base, v)
                    or fnmatch.fnmatchcase(base, v.rsplit("/", 1)[-1])):
                return True
            continue
        if re.search(r"[\u4e00-\u9fff]", v):
            owner = next((o for kw, o in MODULE_OWNERS if kw in v), None)
            if owner is not None:
                has_scope = True
                if chain_hit(path)[0] == owner:
                    return True
            # 中文但不在映射表（如文档标题里的词）→ 说明性文字，不算范围
            continue
        # 纯 ASCII 标识符：函数名 / hash / 分支 → 不是范围 token
        continue
    return False if has_scope else None


def authorization_for_file(auths: list[dict], path: str, now: datetime) -> tuple[str, str]:
    """判断某文件是否被一条**有效**授权覆盖 → (状态, 说明)。

    状态：'covered'（有范围的 token 命中）/ 'unscoped'（授权无文件范围，无法证明覆盖）/
    'none'（有范围但都不覆盖本文件，或没有有效授权）。

    注意：'unscoped' 不再等于放行。旧格式授权（无 token，或 token 只是函数名/hash）
    不能证明覆盖当前文件，check_c2 会按 FAIL 处理。
    """
    unscoped_evidence = ""
    for auth in auths:
        if not (auth["fresh"] or auth["undated"]):
            continue
        tokens = auth["tokens"]
        if not tokens:
            unscoped_evidence = unscoped_evidence or auth["evidence"]
            continue
        results = [classify_auth_token(token, path) for token in tokens]
        if True in results:
            return "covered", auth["evidence"]
        # 只有"全是范围 token 且都不覆盖"才算这条授权明确不覆盖；
        # 若存在非范围 token 但没有有效范围 token，说明这条授权没写文件范围（旧格式）。
        if any(r is None for r in results) and not any(r is False for r in results):
            unscoped_evidence = unscoped_evidence or auth["evidence"]
    if unscoped_evidence:
        return "unscoped", unscoped_evidence
    return "none", ""


def _parse_loose_date(raw: str, now: datetime) -> datetime | None:
    """解析 `YYYY-MM-DD` 或 `MM-DD`（补当年，跨年回退一年）；失败返回 None。"""
    match = re.fullmatch(r"(\d{4})-(\d{2})-(\d{2})", raw)
    try:
        if match:
            return datetime(int(match.group(1)), int(match.group(2)), int(match.group(3)))
        match = re.fullmatch(r"(\d{1,2})-(\d{1,2})", raw)
        if match:
            parsed = datetime(now.year, int(match.group(1)), int(match.group(2)))
            if parsed - now > timedelta(days=1):
                parsed = parsed.replace(year=now.year - 1)
            return parsed
    except ValueError:
        return None
    return None


def check_c2(root: str, files: list[str]) -> RuleResult:
    """C2：暂存文件命中对方链路 → 必须有 7 天内的「用户已授权」记录，否则 FAIL。"""
    result = RuleResult("C2 链路归属")
    owner = current_owner(root)
    identity = git_identity(root) or "(未配置 git user.name)"

    hits: list[tuple[str, str, str]] = []  # (文件, 归属, 命中模式)
    for path in files:
        hit_owner, pattern = chain_hit(path)
        if hit_owner is None:
            continue
        hits.append((path, hit_owner, pattern))

    foreign = [item for item in hits if item[1] != owner]
    own = [item for item in hits if item[1] == owner]

    if not foreign:
        detail = "、".join(f"{path}（{pattern}）" for path, _, pattern in own) or "无"
        result.ok(
            f"身份 {identity} = {owner} 链路；本次 {len(files)} 个变更文件中命中链路 {len(hits)} 个，"
            f"全部属自己链路，无需授权记录（{detail}）"
        )
        return result

    text = read_handoff(root)
    if text is None:
        for path, hit_owner, pattern in foreign:
            result.bad(
                f"`{path}` 属 {hit_owner} 链路（命中 `{pattern}`），但 {HANDOFF_REL} 不存在，"
                "没有授权记录可用。请在 HANDOFF 写：依据 docs/reviews/<文件> 第 N 条，用户已授权"
            )
        return result

    now = datetime.now()
    auths = parse_authorizations(text, now)

    # 逐文件判定：授权必须写明覆盖到本文件（反引号文件 / 模块 token）才算有效。
    # 无文件范围的旧格式授权（含只写函数名/hash 的）一律 FAIL：它只是「某处授权过」，
    # 不能证明覆盖当前文件；从前整体放行会把「未经用户授权」也当成授权。
    for path, hit_owner, pattern in foreign:
        status, evidence = authorization_for_file(auths, path, now)
        if status == "covered":
            result.ok(
                f"`{path}` 属 {hit_owner} 链路（命中 `{pattern}`），已找到覆盖该文件的授权：{evidence}"
            )
        elif status == "unscoped":
            result.bad(
                f"`{path}` 属 {hit_owner} 链路（命中 `{pattern}`），但授权 `{evidence[:80]}` "
                "没有写明文件/模块范围，无法证明覆盖本文件。请在授权行用反引号写明覆盖范围"
                "（如 `AmbiguousSymbol*.kt`、「符号归一 / 修复链」）"
            )
        else:
            # 找出所有 fresh 授权的 token，说明「这条授权只覆盖 X，不覆盖本文件」
            scopes = [t for a in auths if (a["fresh"] or a["undated"]) for t in a["tokens"]]
            scope_detail = (
                "现有授权只覆盖：" + "、".join(f"`{t}`" for t in scopes) if scopes
                else f"{HANDOFF_REL} 里没有覆盖该文件的有效授权"
            )
            result.bad(
                f"`{path}` 属 {hit_owner} 链路（命中 `{pattern}`），本次身份是 {owner}，{scope_detail}。"
                f"请在 {HANDOFF_REL} 的授权行用反引号写明本文件/其所属模块（例："
                "`依据 docs/reviews/<文件> 第 N 条，用户已授权：`<文件名或模块名>`）；"
                f"若判断错了，把该文件从暂存区撤出（git restore --staged {path}）后重试"
            )
    return result


# ---------------------------------------------------------------- C3 提交正文三段

def read_message_file(root: str, msg_path: str) -> str | None:
    """读提交信息文件；相对路径按仓库根解析（hook 传的是 `.git/COMMIT_EDITMSG`）。"""
    path = Path(msg_path)
    if not path.is_absolute():
        path = Path(root) / path
    if not path.is_file():
        return None
    return path.read_text(encoding="utf-8", errors="replace")


def check_c3(root: str, msg_path: str, files: list[str]) -> RuleResult:
    """C3：正文必须能匹配「为什么 / 取舍 / 验证」三段；纯文档提交降为 WARN。"""
    result = RuleResult("C3 提交正文三段")
    text = read_message_file(root, msg_path)
    if text is None:
        result.bad(f"读不到提交信息文件：{msg_path}（commit-msg hook 应传入 \"$1\"）")
        return result

    body_lines: list[str] = []
    title = ""
    for line in text.splitlines():
        stripped = line.strip()
        if stripped.startswith("#"):
            continue  # git 模板注释行
        if not title:
            if not stripped:
                continue
            title = stripped
            continue
        body_lines.append(line.rstrip())
    body = "\n".join(body_lines).strip()

    missing = [label for label, pattern in C3_SEGMENTS if not pattern.search(body)]

    if not missing:
        matched = "、".join(label for label, pattern in C3_SEGMENTS if pattern.search(body))
        result.ok(f"标题「{title[:60]}」正文覆盖三段：{matched}（{len(body)} 字符）")
        return result

    doc_only = bool(files) and all(path.lower().endswith(".md") for path in files)
    message = (
        f"提交正文缺「{'、'.join(missing)}」段"
        f"（只有标题 `{title[:60]}`，正文 {len(body)} 字符）。{C3_TEMPLATE}"
    )
    if doc_only:
        result.warn(message + "｜当前暂存全是 .md（纯文档提交），按约定降为提醒")
    else:
        result.bad(message)
    return result


# ---------------------------------------------------------------- C4 危险命令痕迹

def scan_danger_lines(source: str, text: str) -> list[str]:
    """在 text 里找危险命令痕迹，返回可读的命中描述；含「禁止/不要/别」的行跳过。"""
    hits: list[str] = []
    for number, line in enumerate(text.splitlines(), start=1):
        if any(word in line for word in DANGER_EXEMPT_WORDS):
            continue
        for label, pattern in DANGER_PATTERNS:
            if pattern.search(line):
                hits.append(f"{source}:{number} — 出现 `{label}`：{line.strip()[:90]}")
                break
    return hits


def check_c4(root: str) -> RuleResult:
    """C4：HANDOFF 与最近 5 条提交正文里出现危险命令的**执行记录** → WARN。"""
    result = RuleResult("C4 危险命令痕迹")
    hits: list[str] = []

    text = read_handoff(root)
    if text is None:
        result.warn(f"{HANDOFF_REL} 不存在，跳过该来源")
    else:
        hits.extend(scan_danger_lines(HANDOFF_REL, text))

    bodies = recent_commit_bodies(root, COMMITS_FOR_C4)
    if not bodies:
        result.warn("读不到提交历史（空仓库或 git 不可用），只扫描了 HANDOFF")
    for commit_hash, body in bodies:
        hits.extend(scan_danger_lines(f"提交 {commit_hash} 正文", body))

    if hits:
        for hit in hits:
            result.warn(
                hit + " —— 这类命令会抹掉对方工作区。确认当时是否有对方未提交改动；"
                "若只是引用规则，请在句子里带上「禁止 / 不要」以便与本检查区分"
            )
        return result

    result.ok(
        f"未发现危险命令的执行痕迹（扫描 {HANDOFF_REL} + 最近 {len(bodies)} 条提交正文；"
        "含「禁止/不要/别」的说明性文字已排除）"
    )
    return result


# ---------------------------------------------------------------- 入口

def main(argv: list[str] | None = None) -> int:
    """入口：按模式跑对应规则，任一 FAIL 退出码 1。"""
    try:
        sys.stdout.reconfigure(encoding="utf-8")
    except (AttributeError, ValueError):
        pass

    parser = argparse.ArgumentParser(
        description="多 AI 协作机械化检查（C1 认领冲突 / C2 链路归属 / C3 提交正文 / C4 危险命令）",
    )
    group = parser.add_mutually_exclusive_group(required=True)
    group.add_argument("--staged", action="store_true", help="pre-commit 用：检查暂存区（C1+C2）")
    group.add_argument("--msg-file", metavar="PATH", help="commit-msg 用：检查提交信息（C3）")
    group.add_argument("--all", action="store_true", help="门禁用：全量检查（C1+C2+C4）")
    parser.add_argument(
        "--root", default=ROOT,
        help="仓库根目录（默认：本脚本上一级的上一级）；自测传临时仓库目录",
    )
    args = parser.parse_args(argv)

    root = args.root
    now = datetime.now()
    results: list[RuleResult] = []

    if args.msg_file:
        files = staged_files(root)
        results.append(check_c3(root, args.msg_file, files))
    elif args.staged:
        files = staged_files(root)
        results.append(check_c1(root, files, now))
        results.append(check_c2(root, files))
    else:  # --all
        files = changed_files(root)
        results.append(check_c1(root, files, now))
        results.append(check_c2(root, files))
        # --all 没有提交信息文件可读：明确说明跳过，而不是让 C3 静默消失。
        skipped = RuleResult("C3 提交正文三段")
        skipped.ok("未提供 --msg-file，本模式不检查提交信息（由 commit-msg hook 单独把关）")
        results.append(skipped)
        results.append(check_c4(root))

    for result in results:
        for line in result.lines:
            print(line)

    failed = [result.name for result in results if not result.passed]
    if failed:
        print("COLLAB FAILED：" + "、".join(failed))
        return 1
    print("COLLAB PASSED")
    return 0


if __name__ == "__main__":
    sys.exit(main())
