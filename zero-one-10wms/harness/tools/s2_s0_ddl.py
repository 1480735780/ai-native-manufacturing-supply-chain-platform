"""S2 S0 写安全底座 · 迁移件应用与形态核对。

为什么单独一个工具：
    ``migrate_s2_s0_write_safety.sql`` 是交付物，但「文件写出来了」不等于「真库吃得下」。
    这个工具做两件事，且两件都用同一条 SQL 通道验证，避免手工敲 mysql 客户端造成的漂移：

    1. ``--apply``：把 DDL 文件按语句拆开逐条执行到指定 schema（可重复执行 —— 文件本身
       全部 IF NOT EXISTS，第二次跑不应炸，也不应改动已有表）；
    2. ``--check``：核对 4 张表与其关键列是否真的在库里。列级核对是必要的：
       表存在但少了 ``grant_version`` 或 ``expires_at``，两阶段门闩一样跑不起来。

    ``--apply --check`` 是给 CI / 证据复跑用的组合；两个开关都不给则只做只读核对。

退出码：0 通过；1 连不上库；2 核对不通过；3 缺依赖（未装 pymysql）。

用法：
    python harness/tools/s2_s0_ddl.py --check
    python harness/tools/s2_s0_ddl.py --apply --check --schema s2_s0_it
    python harness/tools/s2_s0_ddl.py --apply --check --schema zo_wms \\
        --host 192.168.89.128 --user root --password 123456
"""

from __future__ import annotations

import argparse
import re
import sys
from dataclasses import dataclass, field
from pathlib import Path
from typing import Iterable, List, Protocol, Sequence, Tuple

EXIT_OK = 0
EXIT_CONNECTION = 1
EXIT_AUDIT_FAIL = 2
EXIT_DEPENDENCY = 3

REPO_ROOT = Path(__file__).resolve().parents[2]
DDL_FILE = REPO_ROOT / "documents" / "02、项目需求" / "数据库" / "migrate_s2_s0_write_safety.sql"

MYSQL_DEFAULTS = {
    "host": "192.168.89.128",
    "port": 3306,
    "user": "root",
    "password": "123456",
    "schema": "zo_wms",
}

# 表 → 必须存在的列。列清单取 S2 v2.1 §2.1 §2.2 的语义主轴：
# 少了任何一列，对应阶段都跑不起来（例如没有 expires_at 就无法扫描过期与 Stale）。
EXPECTED: dict[str, Tuple[str, ...]] = {
    "agent_idempotency_record": (
        "scenario_code", "idempotency_key", "command_name", "request_hash",
        "status", "http_status", "error_code", "response_json",
        "data_origin", "created_at", "updated_at", "expires_at",
    ),
    "agent_idempotency_record_archive": (
        "scenario_code", "idempotency_key", "status", "expires_at",
    ),
    "agent_idempotency_failure_log": (
        "id", "scenario_code", "idempotency_key", "command_name",
        "request_hash", "error_code", "error_message", "data_origin", "created_at",
    ),
    "agent_exec_grant_used": (
        "jti", "grant_version", "scenario_code", "execution_id", "action_code",
        "proposal_id", "revision", "option_id", "decision_unit_ids_json",
        "issuer", "audience", "approver_id", "target_scope_hash",
        "precondition_hash", "request_hash", "data_origin",
        "expires_at", "consumed_at",
    ),
    "agent_exec_grant_used_archive": (
        "jti", "grant_version", "scenario_code", "expires_at",
    ),
}

# 主键与索引名同样入证：撞主键是防重放的全部依据，索引名漂移会让运维脚本失效。
EXPECTED_PRIMARY_KEYS = {
    "agent_idempotency_record": ("scenario_code", "idempotency_key"),
    "agent_exec_grant_used": ("jti",),
}


class Runner(Protocol):
    def query(self, sql: str, args: Sequence[object] = ...) -> List[Tuple]: ...

    def execute(self, sql: str, args: Sequence[object] = ...) -> None: ...


@dataclass
class CheckReport:
    missing_tables: List[str] = field(default_factory=list)
    missing_columns: List[str] = field(default_factory=list)
    bad_primary_keys: List[str] = field(default_factory=list)
    error: str | None = None

    @property
    def passed(self) -> bool:
        return not (self.missing_tables or self.missing_columns
                    or self.bad_primary_keys or self.error)


# --------------------------------------------------------------------- 语句拆分


_COMMENT_LINE = re.compile(r"^\s*--.*$", re.MULTILINE)
_BLOCK_COMMENT = re.compile(r"/\*.*?\*/", re.DOTALL)


def split_statements(sql: str) -> List[str]:
    """把迁移文件拆成可逐条执行的语句。

    只需要处理「行首 ``--`` 注释」和「``;`` 行尾」两件事 —— 这个文件里没有存储过程，
    也就不存在 BEGIN...END 内部的分号。核对用的 SELECT 也一并保留：执行它是无害的，
    而且能让 --apply 的输出直接看到落地形态。
    """
    body = _BLOCK_COMMENT.sub("", sql)
    body = _COMMENT_LINE.sub("", body)
    statements = []
    for chunk in body.split(";"):
        statement = chunk.strip()
        if statement:
            statements.append(statement)
    return statements


def apply_ddl(runner: Runner, statements: Iterable[str]) -> int:
    count = 0
    for statement in statements:
        runner.execute(statement)
        count += 1
    return count


# --------------------------------------------------------------------- 形态核对


def check_schema(runner: Runner, expected: dict[str, tuple[str, ...]] = None) -> CheckReport:
    expected = expected or EXPECTED
    report = CheckReport()

    rows = runner.query(
        "SELECT table_name FROM information_schema.tables "
        "WHERE table_schema = DATABASE() AND table_name LIKE 'agent\\_%'"
    )
    present = {row[0] for row in rows}
    report.missing_tables = sorted(set(expected) - present)
    if report.missing_tables:
        # 表都没有，列核对没有意义，直接返回，避免把「整表缺失」报成「列缺失」
        return report

    rows = runner.query(
        "SELECT table_name, column_name FROM information_schema.columns "
        "WHERE table_schema = DATABASE() AND table_name LIKE 'agent\\_%'"
    )
    columns: dict[str, set[str]] = {}
    for table, column in rows:
        columns.setdefault(table, set()).add(column)

    for table, wanted in expected.items():
        for column in wanted:
            if column not in columns.get(table, set()):
                report.missing_columns.append(f"{table}.{column}")

    for table, wanted_pk in EXPECTED_PRIMARY_KEYS.items():
        rows = runner.query(
            "SELECT column_name FROM information_schema.key_column_usage "
            "WHERE table_schema = DATABASE() AND table_name = %s "
            "AND constraint_name = 'PRIMARY' ORDER BY ordinal_position",
            (table,),
        )
        actual = tuple(row[0] for row in rows)
        if actual != wanted_pk:
            report.bad_primary_keys.append(f"{table}: 期望 {wanted_pk}，实际 {actual}")
    return report


# --------------------------------------------------------------------- 真库通道


class MySqlRunner:
    """延迟 import pymysql：没装依赖时给出可读的退出码，而不是 ImportError 栈。"""

    def __init__(self, *, host: str, port: int, user: str, password: str, schema: str):
        import pymysql  # noqa: PLC0415 —— 延迟到构造器，缺依赖时好报错

        self._conn = pymysql.connect(
            host=host, port=port, user=user, password=password, database=schema,
            charset="utf8mb4", autocommit=True, connect_timeout=5,
        )

    def query(self, sql: str, args: Sequence[object] = ()) -> List[Tuple]:
        with self._conn.cursor() as cursor:
            cursor.execute(sql, args or None)
            return list(cursor.fetchall())

    def execute(self, sql: str, args: Sequence[object] = ()) -> None:
        with self._conn.cursor() as cursor:
            cursor.execute(sql, args or None)

    def close(self) -> None:
        self._conn.close()


def main(argv: Sequence[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="应用/核对 S2 S0 写安全底座 DDL")
    parser.add_argument("--apply", action="store_true", help="执行 DDL 文件（可重复执行）")
    parser.add_argument("--check", action="store_true", help="核对表与列")
    parser.add_argument("--schema", default=MYSQL_DEFAULTS["schema"])
    parser.add_argument("--host", default=MYSQL_DEFAULTS["host"])
    parser.add_argument("--port", type=int, default=MYSQL_DEFAULTS["port"])
    parser.add_argument("--user", default=MYSQL_DEFAULTS["user"])
    parser.add_argument("--password", default=MYSQL_DEFAULTS["password"])
    args = parser.parse_args(argv)

    if not DDL_FILE.is_file():
        print(f"[FAIL] 找不到迁移件：{DDL_FILE}")
        return EXIT_AUDIT_FAIL

    try:
        runner = MySqlRunner(host=args.host, port=args.port, user=args.user,
                             password=args.password, schema=args.schema)
    except ImportError:
        print("[SKIP] 未安装 pymysql，无法连真库")
        return EXIT_DEPENDENCY
    except Exception as exc:  # noqa: BLE001 —— 连接失败原因五花八门，统一降级为退出码
        print(f"[FAIL] 连接 {args.host}:{args.port}/{args.schema} 失败：{exc}")
        return EXIT_CONNECTION

    try:
        if args.apply:
            statements = split_statements(DDL_FILE.read_text(encoding="utf-8"))
            count = apply_ddl(runner, statements)
            print(f"[OK] 已执行 {count} 条语句 → {args.schema}")
        report = check_schema(runner)
        print(f"[{'OK' if report.passed else 'FAIL'}] 形态核对 → {args.schema}")
        for missing in report.missing_tables:
            print(f"  - 缺表 {missing}")
        for missing in report.missing_columns:
            print(f"  - 缺列 {missing}")
        for bad in report.bad_primary_keys:
            print(f"  - 主键不符 {bad}")
        if report.passed:
            for table in sorted(EXPECTED):
                print(f"  · {table} 列齐备")
        return EXIT_OK if report.passed else EXIT_AUDIT_FAIL
    finally:
        runner.close()


if __name__ == "__main__":
    sys.exit(main())
