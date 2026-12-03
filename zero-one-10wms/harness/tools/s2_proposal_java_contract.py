"""S2 提案层与 Java 账本的字段对照（只读）。

为什么需要这个工具：
    V025 的 ``agent_s2_proposals`` 与 Java 侧 ``agent_exec_grant_used``、
    ``wm_s2_acceptance_record`` 共享同一组「提案指纹」字段。PG 侧是新表，
    MySQL 侧是既有表；两边的列宽与类型必须能装下同一个值，否则
    「PG 签章 → Java 发 ExecGrant → MySQL 记账」这条链在跨语言处断掉，
    而断点只会表现为「某个哈希被截断」这种极难排查的症状。

这个工具只做只读核对：
    1. 逐字段比对「PG 侧取值形态」与「MySQL 侧列宽/类型」是否兼容；
    2. 缺表/缺列时报出来源，不猜；
    3. 不写任何数据，不改任何表。

退出码：0 全部兼容；1 连不上库；2 存在不兼容项；3 缺依赖（未装 pymysql）。

用法：
    python harness/tools/s2_proposal_java_contract.py
    python harness/tools/s2_proposal_java_contract.py --host 192.168.89.128 --schema zo_wms
"""

from __future__ import annotations

import argparse
import re
import sys
from dataclasses import dataclass
from typing import Dict, Iterable, List, Protocol, Sequence, Tuple

EXIT_OK = 0
EXIT_CONNECTION = 1
EXIT_AUDIT_FAIL = 2
EXIT_DEPENDENCY = 3

MYSQL_DEFAULTS = {
    "host": "192.168.89.128",
    "port": 3306,
    "user": "root",
    "password": "123456",
    "schema": "zo_wms",
}

# PG 侧字段 → (期望的最大字符长度或 None 表示非字符型, 说明)。
# 长度取自 app/s2/proposals.py 的约束：
#   proposal_id = "p2-" + 48 hex = 51 字符（列宽 64 足够）
#   precondition_hash / config_hash / target_scope_hash = sha256 hex = 64
#   approval_seq 由 PG BIGINT 生成
PG_SHAPES: Dict[str, Tuple[int | None, str]] = {
    "proposal_id": (64, "p2-+48hex，最长 51 字符"),
    "precondition_hash": (64, "Q1 组合哈希 sha256 hex"),
    "config_hash": (64, "策略配置指纹 sha256 hex"),
    "approval_seq": (None, "Q2 签章序号，无符号整数"),
    "revision": (None, "提案修订号，整数且 >= 1"),
}

# MySQL 侧必须存在的 (表, 列)。列清单来自 dev 库实测，见 evidence/F-131.md §5。
MYSQL_FIELDS: Tuple[Tuple[str, str, str], ...] = (
    ("agent_exec_grant_used", "proposal_id", "proposal_id"),
    ("agent_exec_grant_used", "precondition_hash", "precondition_hash"),
    ("agent_exec_grant_used", "revision", "revision"),
    ("wm_s2_acceptance_record", "proposal_id", "proposal_id"),
    ("wm_s2_acceptance_record", "applied_approval_seq", "approval_seq"),
    ("wm_s2_acceptance_record", "config_hash", "config_hash"),
)

INTEGER_TYPES = ("bigint", "integer", "smallint", "int")


class Runner(Protocol):
    def columns(self, table: str) -> Dict[str, str]:
        """返回 {列名: COLUMN_TYPE 小写}。"""


@dataclass
class Finding:
    table: str
    column: str
    pg_field: str
    column_type: str
    ok: bool
    reason: str


@dataclass
class Report:
    findings: List[Finding]
    missing_tables: List[str]

    @property
    def passed(self) -> bool:
        return not self.missing_tables and all(item.ok for item in self.findings)

    @property
    def failures(self) -> List[Finding]:
        return [item for item in self.findings if not item.ok]


def char_width(column_type: str) -> int | None:
    match = re.match(r"^(?:var)?char\((\d+)\)$", column_type.strip())
    return int(match.group(1)) if match else None


def is_integer(column_type: str) -> bool:
    return column_type.strip().lower() in INTEGER_TYPES


def audit(table_columns: Dict[str, Dict[str, str]]) -> Report:
    findings: List[Finding] = []
    missing_tables: List[str] = []

    for table, column, pg_field in MYSQL_FIELDS:
        if table not in table_columns:
            if table not in missing_tables:
                missing_tables.append(table)
            continue
        columns = table_columns[table]
        if column not in columns:
            findings.append(
                Finding(table, column, pg_field, "<missing>", False, "MySQL 侧缺列")
            )
            continue
        column_type = columns[column]
        need_width, note = PG_SHAPES[pg_field]
        if need_width is None:
            ok = is_integer(column_type)
            reason = f"需要整数列（{note}），实为 {column_type}" if not ok else note
        else:
            width = char_width(column_type)
            if width is None:
                ok = False
                reason = f"需要字符列且宽度 >= {need_width}（{note}），实为 {column_type}"
            else:
                ok = width >= need_width
                reason = (
                    f"宽度 {width} >= {need_width}（{note}）"
                    if ok
                    else f"宽度 {width} < {need_width}，会被截断（{note}）"
                )
        findings.append(Finding(table, column, pg_field, column_type, ok, reason))

    return Report(findings=findings, missing_tables=missing_tables)


def render(report: Report) -> str:
    lines: List[str] = []
    lines.append("PG 字段            → MySQL 定位                              类型            结论")
    for item in report.findings:
        mark = "[OK]  " if item.ok else "[FAIL]"
        lines.append(
            f"{mark} {item.pg_field:18s} → {item.table}.{item.column:28s} "
            f"{item.column_type:15s} {item.reason}"
        )
    if report.missing_tables:
        lines.append("")
        lines.append("缺少的 MySQL 表：" + ", ".join(report.missing_tables))
    lines.append("")
    if report.passed:
        lines.append("[PASS] PG 提案层与 Java 账本字段全部兼容")
    else:
        lines.append(f"[FAIL] {len(report.failures)} 处不兼容，见上表")
    return "\n".join(lines)


class MySqlRunner:
    def __init__(self, host: str, port: int, user: str, password: str, schema: str) -> None:
        self._kwargs = {
            "host": host,
            "port": port,
            "user": user,
            "password": password,
            "database": schema,
            "connect_timeout": 5,
        }

    def columns(self, table: str) -> Dict[str, str]:
        import pymysql

        sql = (
            "SELECT COLUMN_NAME, COLUMN_TYPE FROM information_schema.COLUMNS"
            " WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = %s"
        )
        conn = pymysql.connect(**self._kwargs)
        try:
            with conn.cursor() as cur:
                cur.execute(sql, (table,))
                return {name.lower(): ctype.lower() for name, ctype in cur.fetchall()}
        finally:
            conn.close()


def collect(runner: Runner, tables: Sequence[str]) -> Dict[str, Dict[str, str]]:
    out: Dict[str, Dict[str, str]] = {}
    for table in tables:
        columns = runner.columns(table)
        if columns:
            out[table] = columns
    return out


def main(argv: Sequence[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="S2 提案层与 Java 账本字段只读对照")
    parser.add_argument("--host", default=MYSQL_DEFAULTS["host"])
    parser.add_argument("--port", type=int, default=MYSQL_DEFAULTS["port"])
    parser.add_argument("--user", default=MYSQL_DEFAULTS["user"])
    parser.add_argument("--password", default=MYSQL_DEFAULTS["password"])
    parser.add_argument("--schema", default=MYSQL_DEFAULTS["schema"])
    args = parser.parse_args(argv)

    try:
        import pymysql  # noqa: F401
    except ImportError:
        print("[SKIP] 未安装 pymysql，无法执行只读核对", file=sys.stderr)
        return EXIT_DEPENDENCY

    tables = sorted({table for table, _column, _pg in MYSQL_FIELDS})
    runner = MySqlRunner(args.host, args.port, args.user, args.password, args.schema)
    try:
        table_columns = collect(runner, tables)
    except Exception as exc:  # noqa: BLE001 - 连接失败要给出可读原因
        print(f"[FAIL] 连接 MySQL 失败：{exc}", file=sys.stderr)
        return EXIT_CONNECTION

    report = audit(table_columns)
    print(render(report))
    return EXIT_OK if report.passed else EXIT_AUDIT_FAIL


if __name__ == "__main__":
    sys.exit(main())
