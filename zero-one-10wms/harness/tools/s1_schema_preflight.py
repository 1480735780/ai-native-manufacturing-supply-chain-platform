#!/usr/bin/env python
"""S1 账本/对账/M3 表的落地体检（只读，不改库、不执迁移）。

背景（见 harness/plans/M2-data-source-remediation-tracking.md 的 R7）：
本仓只交迁移脚本，没有自动执行入口。2026-12-02 实测发现 dev 库
`zo_wms` 里 `s1_stock_lot_balance` 根本不存在 —— 而对账作业、账本写点、
冻结状态查询全都依赖它。没有体检手段时，这件事只有在「写出 1146」的
那一刻才会被发现，而且常被误判成代码缺陷。

本工具把「迁移到底落了没有」变成一条命令：
  - 一次性取回 schema 的全部 (表, 列)；
  - 与期望清单比对，逐项给出 MISSING / PARTIAL / ok；
  - 退出码：0 = 全部就绪，2 = 有缺项（阻塞），1 = 连接失败。

它不判断业务是否真的在用这些表（数据量为 0 与表不存在是两件事），
也不检查索引、字符集与列类型。
"""

from __future__ import annotations

import argparse
import json
import os
import sys
from dataclasses import dataclass
from typing import Dict, Iterable, List, Protocol, Sequence, Tuple

EXIT_OK = 0
EXIT_CONNECTION = 1
EXIT_MISSING = 2
EXIT_DEPENDENCY = 3

#: 期望存在的表与其中被代码直接引用的列。
#: 列清单只放「缺了会立刻报 Unknown column」的那些，不做全量 DDL 比对。
EXPECTED: List[Tuple[str, Tuple[str, ...]]] = [
    (
        "s1_stock_lot_balance",
        (
            "warehouse_code",
            "cus_code",
            "location_code",
            "pallet_id",
            "goods_id",
            "goods_batch",
            "pro_data",
            "storage_bucket",
            "physical_qty",
            "reserved_high_qty",
            "reserved_mid_qty",
            "locked_temp_qty",
            "allocated_outbound_qty",
            "reconcile_status",
            "version",
            "updated_at",
        ),
    ),
    ("s1_stock_reservation_ledger", ("ledger_id", "biz_idem_key", "storage_bucket")),
    ("s1_idempotency_record", ("idempotency_key", "status", "response_json")),
    ("s1_notice_outbox", ("outbox_id", "status", "fencing_token", "next_retry_at")),
    ("s1_exec_grant_used", ("jti",)),
    ("s1_channel_mapping", ("priority", "match_key", "channel_code")),
    ("md_om_sta_whitelist", ("warehouse_code", "om_sta", "effect")),
    ("wm_ops_state_event", ("event_id",)),
]

SQL_COLUMNS = (
    "SELECT TABLE_NAME, COLUMN_NAME FROM information_schema.COLUMNS "
    "WHERE TABLE_SCHEMA = %s"
)


class Runner(Protocol):
    def __call__(self, sql: str, params: Sequence[str]) -> List[Tuple[str, str]]:
        ...


@dataclass(frozen=True)
class Check:
    table: str
    status: str  # ok / missing_table / missing_columns
    missing_columns: Tuple[str, ...] = ()

    @property
    def passed(self) -> bool:
        return self.status == "ok"

    def as_dict(self) -> dict:
        return {
            "table": self.table,
            "status": self.status,
            "missingColumns": list(self.missing_columns),
        }


def load_columns(runner: Runner, schema: str) -> Dict[str, set]:
    """一次查询取回 schema 内全部 (表 -> 列集合)。"""
    table: Dict[str, set] = {}
    for name, column in runner(SQL_COLUMNS, (schema,)):
        table.setdefault(name, set()).add(column)
    return table


def evaluate(tables: Dict[str, set], expected: Iterable[Tuple[str, Tuple[str, ...]]] = EXPECTED) -> List[Check]:
    """纯判定：把 (表 -> 列) 与期望清单比对。"""
    checks: List[Check] = []
    for table, columns in expected:
        actual = tables.get(table)
        if not actual:
            checks.append(Check(table=table, status="missing_table"))
            continue
        missing = tuple(c for c in columns if c not in actual)
        if missing:
            checks.append(Check(table=table, status="missing_columns", missing_columns=missing))
        else:
            checks.append(Check(table=table, status="ok"))
    return checks


def exit_code(checks: Sequence[Check]) -> int:
    return EXIT_OK if all(c.passed for c in checks) else EXIT_MISSING


def render(checks: Sequence[Check]) -> str:
    lines = []
    ok_count = sum(1 for c in checks if c.passed)
    lines.append(f"表检查: {ok_count}/{len(checks)} 就绪")
    for check in checks:
        if check.status == "ok":
            continue
        if check.status == "missing_table":
            lines.append(f"  [MISSING] {check.table}: 表不存在（对应迁移件未执行）")
        else:
            lines.append(
                f"  [PARTIAL] {check.table}: 缺列 {', '.join(check.missing_columns)}"
            )
    if exit_code(checks) == EXIT_OK:
        lines.append("结论: OK —— S1 账本/对账/M3 表已全部落地")
    else:
        lines.append(
            "结论: BLOCKED —— 有表未落地，对账作业与账本写点在真实库上会报 1146/1054；"
            "责任方 DBA/部署方（本仓只交迁移脚本）"
        )
    return "\n".join(lines)


class PymysqlRunner:
    """真库只读执行器。"""

    def __init__(self, host: str, port: int, user: str, password: str, database: str | None) -> None:
        self.host = host
        self.port = port
        self.user = user
        self.password = password
        self.database = database

    def __call__(self, sql: str, params: Sequence[str]) -> List[Tuple[str, str]]:
        import pymysql

        conn = pymysql.connect(
            host=self.host,
            port=self.port,
            user=self.user,
            password=self.password,
            database=self.database,
            charset="utf8mb4",
            connect_timeout=8,
        )
        try:
            with conn.cursor() as cur:
                cur.execute(sql, tuple(params))
                return [(row[0], row[1]) for row in cur.fetchall()]
        finally:
            conn.close()


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(description="S1 账本/对账/M3 表落地体检（只读）")
    parser.add_argument("--host", default=os.environ.get("WMS_GATE_DB_HOST", "192.168.89.128"))
    parser.add_argument("--port", type=int, default=int(os.environ.get("WMS_GATE_DB_PORT", "3306")))
    parser.add_argument("--user", default=os.environ.get("WMS_GATE_DB_USER", "root"))
    parser.add_argument("--password", default=os.environ.get("WMS_GATE_DB_PASSWORD", "123456"))
    parser.add_argument("--schema", default=os.environ.get("WMS_GATE_DB_SCHEMA", "zo_wms"))
    parser.add_argument("--json", action="store_true", help="以 JSON 输出")
    return parser


def main(argv: Sequence[str] | None = None) -> int:
    args = build_parser().parse_args(argv)
    try:
        import pymysql  # noqa: F401 - 仅探测依赖是否可用
    except ImportError:
        print("缺少依赖：pymysql（pip install pymysql）", file=sys.stderr)
        return EXIT_DEPENDENCY
    runner = PymysqlRunner(args.host, args.port, args.user, args.password, None)
    try:
        tables = load_columns(runner, args.schema)
    except Exception as exc:  # noqa: BLE001 - CLI 需要把所有连接/查询异常收敛成退出码
        print(f"连接或查询失败: {type(exc).__name__}: {exc}", file=sys.stderr)
        return EXIT_CONNECTION

    checks = evaluate(tables)
    if args.json:
        print(
            json.dumps(
                {
                    "schema": args.schema,
                    "checks": [c.as_dict() for c in checks],
                    "ready": exit_code(checks) == EXIT_OK,
                },
                ensure_ascii=False,
                indent=2,
            )
        )
    else:
        print(render(checks))
    return exit_code(checks)


if __name__ == "__main__":
    sys.stdout.reconfigure(encoding="utf-8")
    raise SystemExit(main())
