#!/usr/bin/env python3
"""校验 tools/check_gate.sh 落盘的机器可读结果，作为出包放行的唯一门禁判据。

背景：后台复合命令曾被任务通知层误标 `failed with exit code 0`（36 次），
而门禁脚本自身退出码严格 0/1。不要再依赖后台任务的 passed/failed 标签，
一律读 `build_gate_result.json` + 本脚本：

    bash tools/check_gate.sh > /d/主人的任务/build_gate.log 2>&1; \
        rc=$?; echo "GATE_EXIT=$rc"; tail -30 /d/主人的任务/build_gate.log; exit $rc
    python tools/gate_status.py

只有本脚本退出 0 才允许进入 release 构建。校验项：
  - passed=true 且 gate_exit=0；
  - 非 --skip-unit-test 通道，且 tests>0 / xml_files>0；
  - failures / errors / skipped / stale_xml 全为 0（防假绿与 @Ignore）；
  - head 与当前 git HEAD 一致（防拿旧轮结果放行新代码）；
  - ts 在 --max-age 秒以内（防拿陈年结果放行）。
"""

import argparse
import json
import os
import subprocess
import sys
import time


def main() -> int:
    ap = argparse.ArgumentParser(description="校验门禁落盘结果是否可作为出包依据")
    ap.add_argument("--file", default="build_gate_result.json", help="结果文件路径")
    ap.add_argument("--max-age", type=int, default=3600, help="结果最大有效秒数（默认 3600）")
    ap.add_argument("--expect-head", default=None, help="期望的 git HEAD 短 hash；默认取当前 HEAD")
    ap.add_argument("--no-head-check", action="store_true", help="跳过 HEAD 一致性校验")
    args = ap.parse_args()

    problems = []
    if not os.path.isfile(args.file):
        print(f"GATE STATUS FAIL: 结果文件不存在: {args.file}", file=sys.stderr)
        print("请先按透传方式运行 bash tools/check_gate.sh", file=sys.stderr)
        return 1
    try:
        with open(args.file, encoding="utf-8") as f:
            d = json.load(f)
    except (OSError, ValueError) as e:
        print(f"GATE STATUS FAIL: 结果文件无法解析: {e}", file=sys.stderr)
        return 1

    if d.get("passed") is not True or d.get("gate_exit") != 0:
        problems.append(f"门禁未通过 (passed={d.get('passed')}, gate_exit={d.get('gate_exit')})")
    if d.get("skip_unit_test", 1) != 0:
        problems.append("这是 --skip-unit-test 快速通道的结果，不能用于出包")
    for key in ("tests", "xml_files"):
        if not isinstance(d.get(key), int) or d.get(key) <= 0:
            problems.append(f"{key}={d.get(key)}（应 > 0，防 0 例假绿）")
    for key in ("failures", "errors", "skipped", "stale_xml"):
        if d.get(key) != 0:
            problems.append(f"{key}={d.get(key)}（应 = 0）")

    now = int(time.time())
    ts = d.get("ts")
    if not isinstance(ts, int) or now - ts > args.max_age or ts > now + 60:
        problems.append(f"结果已过期或时间戳异常 (ts={ts}, now={now}, max_age={args.max_age}s)")

    if not args.no_head_check:
        expected = args.expect_head
        if expected is None:
            try:
                expected = subprocess.check_output(
                    ["git", "rev-parse", "--short", "HEAD"], text=True
                ).strip()
            except (OSError, subprocess.CalledProcessError) as e:
                problems.append(f"无法获取当前 HEAD: {e}")
        if expected and d.get("head") != expected:
            problems.append(f"HEAD 不一致: 结果={d.get('head')}, 当前={expected}")

    if problems:
        print("GATE STATUS FAIL: " + "; ".join(problems), file=sys.stderr)
        return 1

    print(
        f"GATE STATUS PASS: head={d['head']} tests={d['tests']} "
        f"failures=0 errors=0 skipped=0 stale_xml=0 xml_files={d['xml_files']} "
        f"ts={d.get('ts_iso', ts)} ({now - ts}s ago)"
    )
    return 0


if __name__ == "__main__":
    sys.exit(main())
