#!/usr/bin/env bash
#
# 安装多 AI 协作检查的 git hook（pre-commit / commit-msg）。
#
# 为什么需要安装脚本：`.git/hooks/` 不进版本库，光有 `tools/check_collab.py` 没人调用
# 等于没有防线（AGENTS.md 的规则今天就是这样被绕过的）。所以把「装 hook」变成一条命令：
#
#   bash tools/install_git_hooks.sh
#
# 设计要点：
#   1. **幂等**：反复执行结果一致，不叠加、不会把安装日志写进 hook。
#   2. **先备份**：已存在同名 hook（且不是本脚本生成的）先复制成 `<name>.bak`，
#      人的自定义 hook 不会被无声覆盖；已是本脚本生成的则直接重写，不反复刷 .bak。
#   3. **探测 python**：Windows Git Bash 下可能是 `python` / `python3` / `py`，且 `python`
#      有时是 Microsoft Store 的假壳（`command -v` 能找到，一跑就报错）。所以先
#      `command -v` 再 `-c "import sys"` 实跑一次才认；两个 hook 里都带这段探测，
#      不依赖安装时的 PATH（hook 由 Git 直接 exec，环境可能不同）。
#   4. **找不到 python 时放行而不是拦死**：宁可少一道检查，也不要把仓库变成提交不了；
#      此时打印醒目提示，由人补环境。
#
set -uo pipefail

cd "$(dirname "$0")/.." || exit 1

HOOK_DIR=".git/hooks"
MARKER="check_collab.py"

if [[ ! -d .git ]]; then
    echo "错误：当前目录不是 git 仓库根（找不到 .git）：$(pwd)"
    exit 1
fi

mkdir -p "$HOOK_DIR"

# 安装时也探测一次，把实际会用的解释器告诉用户（hook 内仍会自行探测，两者判据一致）。
INSTALL_PY=""
for candidate in python python3 py; do
    if command -v "$candidate" >/dev/null 2>&1 && "$candidate" -c "import sys" >/dev/null 2>&1; then
        INSTALL_PY="$candidate"
        break
    fi
done

if [[ -n "$INSTALL_PY" ]]; then
    echo "python: $INSTALL_PY（$("$INSTALL_PY" -V 2>&1)）"
else
    echo "WARN: 未找到可用的 python（试过 python / python3 / py）"
    echo "      hook 仍会安装，但运行时会打印提示并放行；请先修好 python 环境再提交。"
fi

# write_hook <hook 名> <传给 check_collab.py 的参数（原样写入，含引号）>
write_hook() {
    local name="$1"
    local args="$2"
    local target="$HOOK_DIR/$name"
    local backup="$HOOK_DIR/$name.bak"

    if [[ -f "$target" ]] && ! grep -q "$MARKER" "$target" 2>/dev/null; then
        cp -f "$target" "$backup"
        echo "  已备份原有 hook：$backup"
    fi

    # 全部用单引号 echo：$PY_CMD / $1 / $candidate 必须原样留在 hook 里，
    # 不能让安装脚本此刻就展开（展开后 hook 就变成写死了解释器路径）。
    {
        echo '#!/bin/sh'
        echo '# 由 tools/install_git_hooks.sh 生成 —— 多 AI 协作机械化检查（C1~C4）。'
        echo '# 规则说明见 tools/check_collab.py 文件头；改脚本后重跑安装，不要手改本文件。'
        echo 'REPO_ROOT=$(git rev-parse --show-toplevel 2>/dev/null)'
        echo 'if [ -n "$REPO_ROOT" ]; then cd "$REPO_ROOT" || exit 0; fi'
        echo 'PY_CMD=""'
        echo 'for candidate in python python3 py; do'
        echo '    if command -v "$candidate" >/dev/null 2>&1 && "$candidate" -c "import sys" >/dev/null 2>&1; then'
        echo '        PY_CMD="$candidate"'
        echo '        break'
        echo '    fi'
        echo 'done'
        echo 'if [ -z "$PY_CMD" ]; then'
        echo '    echo "check_collab: 找不到可用的 python（试过 python / python3 / py），跳过本次协作检查" >&2'
        echo '    exit 0'
        echo 'fi'
        printf 'exec "$PY_CMD" tools/check_collab.py %s\n' "$args"
    } > "$target"

    chmod +x "$target" 2>/dev/null || true
    echo "  已安装：$target"
}

echo "==> 安装 git hook 到 $HOOK_DIR"

# pre-commit：检查暂存区（C1 认领冲突 + C2 链路归属）
write_hook "pre-commit" "--staged"

# commit-msg：检查提交正文三段（C3）。git 把提交信息文件路径作为 $1 传进来，必须原样转发。
write_hook "commit-msg" '--msg-file "$1"'

echo ""
echo "完成。验证方式："
echo "  python tools/check_collab.py --all          # 全量检查（当前应 PASS）"
echo "  python tools/check_collab_selftest.py       # 覆盖 C1~C4 的自测"
echo "  git commit ...                              # 真实提交时 hook 会自动把关"
echo ""
echo "说明：hook 只拦「本次提交」；全量门禁由 tools/check_gate.sh 里的 --all 那一步负责。"
