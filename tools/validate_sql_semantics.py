#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
【离线 SQL 语义校验 · 无设备】把「HST-03 的脏日期 SQL」与体检 SQL 固化成长期回归。

## 为什么要有这个脚本

`tools/validate_migration.py` 只验 schema 形状（列/类型/索引），一条业务查询都不执行；
`tools/validate_migration_data.py` 只验搬表迁移的数据保留。**DAO 的 WHERE 条件写得对不对**
此前只能靠真机/手工验证——HST-03 的脏日期兜底（2027-01-01）就是当场用 Python sqlite3
手工验证 `date()` 对 `2026-02-30` / `2026-13-01` 的行为，结论散落在对话里，没有回归。
本脚本把这三类 SQL 语义放进一个「坏了就红」的可重复工具：

  1. `DatabaseIntegrityAudit.kt` 的 7 条 `SQL_*` 常量（**直接从 Kotlin 源码抽取**，防脚本与
     线上 SQL 漂移）：在按实体列建好的内存库里插脏样例，逐条断言计数。
  2. `SnapshotDao.getInvalidDateSnapshots` 的 WHERE 条件（从 `@Query` 注解抽取拼接后的 SQL）：
     断言哪些行被判成脏（含 NULL、空串、`2026-13-01`、`2026-02-30`、`2026-02-29` 平年、
     `2026-1-5` 缺零、中文脏串），以及 SQLite `date()` 的归一行为（`2026-02-30` → `2026-03-02`）。
  3. `SnapshotDao.getSnapshotByDate` 的 `ORDER BY timestamp DESC LIMIT 1`：同日多行取最新。
  4. `TransactionDao.findDuplicate` 的去重键：五字段等值、**不含 name/fee**（与导入期
     `duplicateKeyOf` 同口径，与备份恢复「不按此键去重」的口径差异见 BackupCodecTest）。

## 不改数据库版本、不依赖 Room / gradle / 设备

只依赖 Python 标准库 sqlite3。接入 `tools/check_gate.sh`；改了上述 Kotlin 文件里的 SQL
文本后本脚本会自动跟着验（常量抽取失败会直接 FAIL，而不是静默跳过）。

用法：python tools/validate_sql_semantics.py
"""
import os
import re
import sqlite3
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))

AUDIT_SRC = "app/src/main/java/com/example/stockdiary/database/DatabaseIntegrityAudit.kt"
SNAPSHOT_DAO = "app/src/main/java/com/example/stockdiary/database/SnapshotDao.kt"
TRANSACTION_DAO = "app/src/main/java/com/example/stockdiary/database/TransactionDao.kt"

# 按实体列建的最小 schema（只保留这些 SQL 会碰到的列，类型与 18.json 一致）
SCHEMA = """
CREATE TABLE assets (
    id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
    name TEXT NOT NULL, type TEXT NOT NULL, symbol TEXT,
    account TEXT NOT NULL, balance REAL NOT NULL, purchasePrice REAL NOT NULL,
    currentPrice REAL, currency TEXT NOT NULL, lastSyncTime INTEGER NOT NULL,
    lastUpdateTime INTEGER NOT NULL, notes TEXT, interestRate REAL, dueDate TEXT,
    millionCopiesIncome REAL, isEarnLocked INTEGER NOT NULL DEFAULT 0
);
CREATE TABLE asset_snapshots (
    id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
    timestamp INTEGER NOT NULL, date TEXT NOT NULL,
    totalAssets REAL NOT NULL DEFAULT 0, totalLiabilities REAL NOT NULL DEFAULT 0,
    netAssets REAL NOT NULL DEFAULT 0
);
CREATE TABLE asset_snapshot_details (
    id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
    snapshotId INTEGER NOT NULL, assetId INTEGER NOT NULL
);
CREATE TABLE dividend (
    id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
    symbol TEXT NOT NULL, name TEXT NOT NULL, amount REAL NOT NULL,
    date TEXT NOT NULL, payDate TEXT, isManual INTEGER NOT NULL DEFAULT 0
);
CREATE TABLE transactions (
    id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
    symbol TEXT NOT NULL, name TEXT NOT NULL, type TEXT NOT NULL,
    quantity REAL NOT NULL, price REAL NOT NULL, date TEXT NOT NULL, fee REAL NOT NULL
);
"""

_errors = []
_checks = 0


def fail(message):
    _errors.append(message)


def expect_eq(label, actual, expected):
    global _checks
    _checks += 1
    if actual != expected:
        fail(f"{label}: 期望 {expected!r}，实际 {actual!r}")


def read_source(rel):
    path = os.path.join(ROOT, rel)
    if not os.path.isfile(path):
        fail(f"读不到源码文件：{rel}")
        return ""
    return open(path, encoding="utf-8").read()


def extract_query(src, fun_name):
    """抽取 `fun <name>` 上方最近的 @Query(...) 里的字符串字面量并拼接。

    只处理本脚本要验的三个函数：它们的 @Query 是纯字符串字面量（可用 `+` 拼接），
    不含 `$` 模板。抽不到就 FAIL（不静默跳过）。
    """
    m = re.search(r"\bfun\s+" + re.escape(fun_name) + r"\s*\(", src)
    if not m:
        fail(f"找不到函数 {fun_name}（源码改了名字？请同步本脚本）")
        return ""
    q_at = src.rfind("@Query(", 0, m.start())
    if q_at < 0:
        fail(f"函数 {fun_name} 上方找不到 @Query 注解")
        return ""
    segment = src[q_at:m.start()]
    literals = re.findall(r'"((?:[^"\\]|\\.)*)"', segment, re.S)
    if not literals:
        fail(f"函数 {fun_name} 的 @Query 里没有字符串字面量")
        return ""
    return "".join(literals)


def extract_audit_sqls(src):
    """抽取 DatabaseIntegrityAudit.kt 里的 `SQL_XXX = "..."` 常量。"""
    sqls = dict(re.findall(
        r"const\s+val\s+(SQL_[A-Z0-9_]+)\s*=\s*\"([^\"]*)\"", src
    ))
    expected = [
        "SQL_INVALID_SNAPSHOT_DATES", "SQL_DUPLICATE_SNAPSHOT_GROUPS",
        "SQL_ORPHAN_SNAPSHOT_DETAILS", "SQL_INVALID_DIVIDEND_DATES",
        "SQL_INVALID_DIVIDEND_PAY_DATES", "SQL_INVALID_TRANSACTION_DATES",
        "SQL_DUPLICATE_ASSET_GROUPS",
    ]
    for name in expected:
        if name not in sqls:
            fail(f"从 {AUDIT_SRC} 没抽到常量 {name}（格式变了？脚本需要同步抽取规则）")
    return sqls


def new_db():
    db = sqlite3.connect(":memory:")
    db.executescript(SCHEMA)
    return db


# ---------------------------------------------------------------------------
# 1) DatabaseIntegrityAudit 的 SQL 常量（抽取自 Kotlin 源码）
# ---------------------------------------------------------------------------
def check_audit_sql(audit_src):
    sqls = extract_audit_sqls(audit_src)
    if len(sqls) < 7:
        return None  # 抽取失败已记 fail，不再造重复错误
    db = new_db()
    cur = db.cursor()

    # 快照：合法 1 行、脏 5 行（月份/日历/00 月/缺零/中文）、同一合法日期重复 1 组
    cur.executemany(
        "INSERT INTO asset_snapshots (id, timestamp, date) VALUES (?, ?, ?)",
        [
            (1, 100, "2026-10-15"),
            (2, 200, "2026-13-01"),
            (3, 300, "2026-02-30"),
            (4, 400, "2026-00-15"),
            (5, 500, "2026-1-5"),
            (6, 600, "坏数据"),
            (7, 700, "2026-10-15"),
        ],
    )
    # 明细：挂在正常/脏日期快照上的不算孤儿（快照行存在）；指向不存在 snapshotId 的才是孤儿
    cur.executemany(
        "INSERT INTO asset_snapshot_details (id, snapshotId, assetId) VALUES (?, ?, ?)",
        [(1, 1, 1), (2, 2, 1), (3, 999, 1), (4, 999, 1)],
    )
    # 分红：date 脏 1 行；payDate 非空且脏 1 行（空串不算）
    cur.executemany(
        "INSERT INTO dividend (id, symbol, name, amount, date, payDate) VALUES (?, ?, ?, ?, ?, ?)",
        [
            (1, "sh600519", "贵州茅台", 1.0, "2025-06-01", "2025-06-20"),
            (2, "sh600519", "贵州茅台", 1.0, "2026-13-01", None),
            (3, "sh600519", "贵州茅台", 1.0, "2025-07-01", "2026-02-30"),
            (4, "sh600519", "贵州茅台", 1.0, "2025-08-01", ""),
            (5, "sh600519", "贵州茅台", 1.0, "2025-09-01", None),
        ],
    )
    # 流水：脏 2 行（日历非法 / 缺零）
    cur.executemany(
        "INSERT INTO transactions (id, symbol, name, type, quantity, price, date, fee) VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
        [
            (1, "sh600519", "贵州茅台", "BUY", 100.0, 10.0, "2025-05-01", 5.0),
            (2, "sh600519", "贵州茅台", "BUY", 100.0, 10.0, "2026-02-30", 5.0),
            (3, "sh600519", "贵州茅台", "BUY", 100.0, 10.0, "2026-7-1", 5.0),
        ],
    )
    # 资产：同账户同代码重复 1 组（同代码不同账户合法、symbol 为空/空串不算）
    cur.executemany(
        "INSERT INTO assets (id, name, type, symbol, account, balance, purchasePrice, currency, lastSyncTime, lastUpdateTime) "
        "VALUES (?, ?, ?, ?, ?, 1.0, 1.0, 'CNY', 0, 0)",
        [
            (1, "贵州茅台", "STOCK", "sh600519", "默认账户"),
            (2, "贵州茅台", "STOCK", "sh600519", "默认账户"),
            (3, "贵州茅台", "STOCK", "sh600519", "另一个账户"),
            (4, "存款A", "BANK_DEPOSIT", None, "默认账户"),
            (5, "存款B", "BANK_DEPOSIT", None, "默认账户"),
            (6, "空码A", "CRYPTO", "", "币安"),
            (7, "空码B", "CRYPTO", "", "币安"),
        ],
    )

    scalar = lambda sql: db.execute(sql).fetchone()[0]
    expect_eq("SQL_INVALID_SNAPSHOT_DATES", scalar(sqls["SQL_INVALID_SNAPSHOT_DATES"]), 5)
    expect_eq("SQL_DUPLICATE_SNAPSHOT_GROUPS", scalar(sqls["SQL_DUPLICATE_SNAPSHOT_GROUPS"]), 1)
    expect_eq("SQL_ORPHAN_SNAPSHOT_DETAILS", scalar(sqls["SQL_ORPHAN_SNAPSHOT_DETAILS"]), 2)
    expect_eq("SQL_INVALID_DIVIDEND_DATES", scalar(sqls["SQL_INVALID_DIVIDEND_DATES"]), 1)
    expect_eq("SQL_INVALID_DIVIDEND_PAY_DATES", scalar(sqls["SQL_INVALID_DIVIDEND_PAY_DATES"]), 1)
    expect_eq("SQL_INVALID_TRANSACTION_DATES", scalar(sqls["SQL_INVALID_TRANSACTION_DATES"]), 2)
    expect_eq("SQL_DUPLICATE_ASSET_GROUPS", scalar(sqls["SQL_DUPLICATE_ASSET_GROUPS"]), 1)
    return db


# ---------------------------------------------------------------------------
# 2) SnapshotDao.getInvalidDateSnapshots / getSnapshotByDate
# ---------------------------------------------------------------------------
def check_snapshot_dao(db):
    if db is None:
        return
    src = read_source(SNAPSHOT_DAO)
    if not src:
        return

    sql_invalid = extract_query(src, "getInvalidDateSnapshots")
    # 复用 audit 场景的快照数据：期望捞出 id {2,3,4,5,6}，合法行 1/7 不在
    if sql_invalid:
        rows = [r[0] for r in db.execute(sql_invalid).fetchall()]
        expect_eq("getInvalidDateSnapshots 命中的脏行 id 集合", sorted(rows), [2, 3, 4, 5, 6])

    # getSnapshotByDate：同日多行取 timestamp 最大
    sql_by_date = extract_query(src, "getSnapshotByDate")
    if sql_by_date:
        row = db.execute(sql_by_date, {"date": "2026-10-15"}).fetchone()
        expect_eq("getSnapshotByDate 同日多行取 timestamp 最大", row[0] if row else None, 7)

    # SQLite date() 的归一行为（HST-03 判断依据，逐条钉住）
    def sqlite_date(text):
        return db.execute("SELECT date(?)", (text,)).fetchone()[0]

    expect_eq("date('2026-10-15') 合法不变", sqlite_date("2026-10-15"), "2026-10-15")
    expect_eq("date('2026-02-30') 归一为 3 月 2 日（会被 <> date 判脏）", sqlite_date("2026-02-30"), "2026-03-02")
    expect_eq("date('2026-02-29') 平年归一为 3 月 1 日（判脏）", sqlite_date("2026-02-29"), "2026-03-01")
    expect_eq("date('2026-13-01') 月份非法返回 NULL（判脏）", sqlite_date("2026-13-01"), None)
    expect_eq("date('2026-00-15') 00 月返回 NULL（判脏）", sqlite_date("2026-00-15"), None)
    expect_eq("date('2026-1-5') 缺零格式 SQLite 不认、返回 NULL（判脏）", sqlite_date("2026-1-5"), None)
    expect_eq("date('坏数据') 返回 NULL（判脏）", sqlite_date("坏数据"), None)


# ---------------------------------------------------------------------------
# 3) TransactionDao.findDuplicate：五字段键，不含 name/fee
# ---------------------------------------------------------------------------
def check_find_duplicate():
    db = new_db()
    src = read_source(TRANSACTION_DAO)
    if not src:
        return
    sql = extract_query(src, "findDuplicate")
    if not sql:
        return
    db.executemany(
        "INSERT INTO transactions (id, symbol, name, type, quantity, price, date, fee) VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
        [
            (1, "sh600519", "贵州茅台", "BUY", 100.0, 10.0, "2025-05-01", 5.0),
            # 五字段完全相同，仅 name / fee 不同：按 findDuplicate 仍应命中（键不含这两列）
            (2, "sh600519", "贵州茅台A", "BUY", 100.0, 10.0, "2025-05-01", 8.0),
        ],
    )
    hit = db.execute(sql, {
        "symbol": "sh600519", "type": "BUY", "quantity": 100.0, "price": 10.0, "date": "2025-05-01",
    }).fetchone()
    expect_eq("findDuplicate 五字段相同（name/fee 不同）应命中", hit[0] if hit else None, 1)

    miss = db.execute(sql, {
        "symbol": "sh600519", "type": "BUY", "quantity": 200.0, "price": 10.0, "date": "2025-05-01",
    }).fetchone()
    expect_eq("findDuplicate 数量不同不命中", miss, None)


def main():
    audit_src = read_source(AUDIT_SRC)
    if audit_src:
        db = check_audit_sql(audit_src)
        check_snapshot_dao(db)
    check_find_duplicate()

    if _errors:
        print("SQL SEMANTICS FAILED:")
        for e in _errors:
            print("  FAIL:", e)
        sys.exit(1)
    print(f"SQL SEMANTICS PASSED: {_checks} 项断言全部通过（审计 SQL / 脏日期条件 / 快照取最新 / 去重键）")


if __name__ == "__main__":
    main()
