"""S1 PostgreSQL 侧建表体检（F-083）。

MySQL 侧有 ``s1_schema_preflight.py``：它按手写清单查 ``zo_wms`` 里的 S1 表。
Python 侧的 S1 表在 PostgreSQL 的 ``wms_agent`` schema 下，清单不该手写——迁移件
``wms-agent/app/scan/migrations/V0*__s1_*.up.sql`` 本身就是事实源。本工具直接解析
迁移件里的 ``CREATE TABLE IF NOT EXISTS`` 与列定义，再与库里的实际结构比对。

为什么值得单独一条命令：这些迁移是**外部部署步骤**，本地开发库（测试用的
``wms_agent_scan_test``）是全新建库跑完迁移的，看起来什么都有；而 agent 服务实际连的
数据库可能根本不存在（2026-12-02 实测本机 ``wms_agent`` 库就不存在）。症状会表现为
服务启动后写快照/卡片时抛 ``UndefinedTable``，与代码无关。

用法：
    python harness/tools/s1_pg_schema_preflight.py --dsn postgresql://postgres:123456@127.0.0.1:5432/wms_agent
    python harness/tools/s1_pg_schema_preflight.py --host 127.0.0.1 --dbname wms_agent --json

退出码：0 全就绪 / 1 连不上库 / 2 有缺项 / 3 缺 psycopg。
"""

from __future__ import annotations

import argparse
import os
import json
import re
import sys
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any, Protocol, Sequence

DEFAULT_HOST = "127.0.0.1"
DEFAULT_PORT = 5432
DEFAULT_DB = "wms_agent"
DEFAULT_SCHEMA = "wms_agent"
DEFAULT_USER = "postgres"
DEFAULT_PASSWORD = "123456"

EXIT_OK = 0
EXIT_CONNECTION = 1
EXIT_MISSING = 2
EXIT_DEPENDENCY = 3

CREATE_TABLE_RE = re.compile(r"CREATE TABLE IF NOT EXISTS\s+([\w.]+)\s*\(", re.IGNORECASE)
COLUMN_RE = re.compile(r"^\s*([a-z_][a-z0-9_]*)\s+[A-Za-z]")
NON_COLUMN_KEYWORDS = ("constraint", "primary key", "unique", "create", "index", "check")

SQL_COLUMNS = (
    "SELECT table_schema, table_name, column_name "
    "FROM information_schema.columns WHERE table_schema = %s"
)


class Runner(Protocol):
    def query(self, sql: str, args: Sequence[Any] = ()) -> list[tuple]: ...


@dataclass(frozen=True)
class TableGap:
    table: str
    missing_columns: tuple[str, ...]
    present: bool

    @property
    def state(self) -> str:
        if not self.present:
            return "MISSING"
        if self.missing_columns:
            return "PARTIAL"
        return "OK"


@dataclass
class PreflightReport:
    schema: str
    tables: list[TableGap] = field(default_factory=list)
    extra_tables: list[str] = field(default_factory=list)
    error: str = ""

    @property
    def missing(self) -> list[TableGap]:
        return [item for item in self.tables if item.state != "OK"]

    @property
    def ready_count(self) -> int:
        return sum(1 for item in self.tables if item.state == "OK")

    def verdict(self) -> str:
        if self.error:
            return "CONNECTION_FAILED"
        if self.missing:
            return "BLOCKED"
        return "READY"


def parse_migrations(migrations_dir: Path) -> dict[str, tuple[str, ...]]:
    """从迁移件解析出 ``{表名: (列名, ...)}``；同表多处出现时取并集。"""

    expected: dict[str, list[str]] = {}
    for path in sorted(migrations_dir.glob("*.up.sql")):
        text = path.read_text(encoding="utf-8")
        matches = list(CREATE_TABLE_RE.finditer(text))
        for index, match in enumerate(matches):
            table = match.group(1).split(".")[-1]
            body_start = match.end()
            body_end = matches[index + 1].start() if index + 1 < len(matches) else len(text)
            columns = expected.setdefault(table, [])
            for line in text[body_start:body_end].splitlines():
                stripped = line.strip()
                if not stripped or stripped.startswith(("--", ")", "(")):
                    continue
                if stripped.lower().startswith(NON_COLUMN_KEYWORDS):
                    continue
                column = COLUMN_RE.match(stripped)
                if column and column.group(1) not in columns:
                    columns.append(column.group(1))
    return {table: tuple(columns) for table, columns in expected.items()}


def load_columns(runner: Runner, schema: str) -> dict[str, set[str]]:
    rows = runner.query(SQL_COLUMNS, (schema,))
    columns: dict[str, set[str]] = {}
    for _schema, table, column in rows:
        columns.setdefault(table, set()).add(column)
    return columns


def evaluate(
    expected: dict[str, tuple[str, ...]],
    actual: dict[str, set[str]],
    schema: str,
) -> PreflightReport:
    report = PreflightReport(schema=schema)
    for table in sorted(expected):
        present = table in actual
        missing_columns = tuple(
            column for column in expected[table] if column not in actual.get(table, set())
        )
        report.tables.append(
            TableGap(table=table, missing_columns=missing_columns, present=present)
        )
    report.extra_tables = sorted(
        table for table in set(actual) - set(expected) if "_s1_" in table
    )
    return report


def render(report: PreflightReport) -> str:
    if report.error:
        return "连不上 PostgreSQL：" + report.error
    lines = [
        "PostgreSQL schema.%s：%d/%d 张 S1 表就绪"
        % (report.schema, report.ready_count, len(report.tables)),
    ]
    for gap in report.tables:
        if gap.state == "OK":
            continue
        if gap.state == "MISSING":
            lines.append("  [MISSING] " + gap.table)
        else:
            lines.append("  [PARTIAL] %s 缺列 %s" % (gap.table, ", ".join(gap.missing_columns)))
    if report.extra_tables:
        lines.append("  [EXTRA] 迁移件里没有的表：%s" % ", ".join(report.extra_tables))
    lines.append("结论: %s" % report.verdict())
    return "\n".join(lines)


def exit_code(report: PreflightReport) -> int:
    if report.error:
        return EXIT_CONNECTION
    return EXIT_MISSING if report.missing else EXIT_OK


def run(runner: Runner, expected: dict[str, tuple[str, ...]], schema: str) -> PreflightReport:
    try:
        actual = load_columns(runner, schema)
    except Exception as exc:  # noqa: BLE001 - 连库失败要变成报告而不是栈
        report = PreflightReport(schema=schema)
        report.error = type(exc).__name__ + ": " + str(exc)[:200]
        return report
    return evaluate(expected, actual, schema)


class PgRunner:
    """真实连接；``psycopg`` 缺失时由 :func:`main` 转成退出码 3。"""

    def __init__(self, dsn: str, *, timeout: int = 8) -> None:
        import psycopg  # noqa: PLC0415 - 依赖缺失要能给出退出码 3

        self._conn = psycopg.connect(dsn, connect_timeout=timeout)

    def query(self, sql: str, args: Sequence[Any] = ()) -> list[tuple]:
        with self._conn.cursor() as cursor:
            cursor.execute(sql, args)
            return cursor.fetchall()

    def close(self) -> None:
        self._conn.close()


ENV_DSN = "WMS_AGENT_DB_URL"
ENV_DBNAME = "WMS_AGENT_DB_NAME"
MAINTENANCE_DB = "postgres"


def _probe_databases(host: str, port: int, user: str, password: str) -> list[str]:
    """连维护库列一次已有库；连不上就返回空（调用方回退默认值）。"""
    try:
        import psycopg
    except ImportError:
        return []
    try:
        with psycopg.connect(
            "postgresql://%s:%s@%s:%s/%s" % (user, password, host, port, MAINTENANCE_DB),
            connect_timeout=6,
        ) as conn:
            with conn.cursor() as cur:
                cur.execute(
                    "SELECT datname FROM pg_database WHERE datistemplate = false ORDER BY datname"
                )
                return [row[0] for row in cur.fetchall()]
    except Exception:  # noqa: BLE001
        return []


def resolve_dbname(explicit: str, host: str, port: int, user: str, password: str) -> tuple[str, str]:
    """返回 (库名, 来源)；来源用于打印，避免"连错了还不知道"。"""
    if explicit:
        return explicit, "命令行"
    env_dsn = os.environ.get(ENV_DSN)
    if env_dsn:
        tail = env_dsn.rsplit("/", 1)[-1].split("?", 1)[0]
        if tail:
            return tail, "环境变量 " + ENV_DSN
    env_db = os.environ.get(ENV_DBNAME)
    if env_db:
        return env_db, "环境变量 " + ENV_DBNAME
    names = _probe_databases(host, port, user, password)
    for preferred in ("wms_agent", "ragent"):
        if preferred in names:
            return preferred, "探测已有库"
    agentish = [n for n in names if "agent" in n or n.startswith("ragent")]
    if len(agentish) == 1:
        return agentish[0], "探测已有库"
    return DEFAULT_DB, "默认值（探测未命中）"


def build_dsn(args: argparse.Namespace) -> str:
    if args.dsn:
        return args.dsn
    return "postgresql://%s:%s@%s:%s/%s" % (
        args.user,
        args.password,
        args.host,
        args.port,
        args.dbname,
    )


def main(argv: Sequence[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="S1 PostgreSQL 建表体检（只读）")
    parser.add_argument("--dsn", default="")
    parser.add_argument("--host", default=DEFAULT_HOST)
    parser.add_argument("--port", type=int, default=DEFAULT_PORT)
    parser.add_argument("--user", default=DEFAULT_USER)
    parser.add_argument("--password", default=DEFAULT_PASSWORD)
    parser.add_argument("--dbname", default="", help="留空则按环境变量或探测结果决定")
    parser.add_argument("--schema", default=DEFAULT_SCHEMA)
    parser.add_argument(
        "--migrations",
        default=str(
            Path(__file__).resolve().parents[2] / "wms-agent" / "app" / "scan" / "migrations"
        ),
    )
    parser.add_argument("--json", action="store_true")
    args = parser.parse_args(argv)
    args.dbname, dsn_source = resolve_dbname(
        args.dbname, args.host, args.port, args.user, args.password
    )
    if not args.json:
        print("[PG] 目标：%s@%s:%s/%s（来源：%s）" % (args.user, args.host, args.port, args.dbname, dsn_source))

    expected = parse_migrations(Path(args.migrations))
    if not expected:
        print("迁移件里没有解析到任何 CREATE TABLE：" + args.migrations)
        return EXIT_MISSING

    try:
        runner = PgRunner(build_dsn(args))
    except ImportError:
        print("缺 psycopg，已跳过（python -m pip install 'psycopg[binary]'）")
        return EXIT_DEPENDENCY
    except Exception as exc:  # noqa: BLE001
        report = PreflightReport(schema=args.schema)
        report.error = type(exc).__name__ + ": " + str(exc)[:200]
        print(render(report))
        return EXIT_CONNECTION

    try:
        report = run(runner, expected, args.schema)
    finally:
        runner.close()

    if args.json:
        print(
            json.dumps(
                {
                    "schema": report.schema,
                    "verdict": report.verdict(),
                    "ready": report.ready_count,
                    "total": len(report.tables),
                    "missing": [
                        {"table": gap.table, "columns": list(gap.missing_columns)}
                        for gap in report.missing
                    ],
                    "extra": report.extra_tables,
                    "error": report.error,
                },
                ensure_ascii=False,
                indent=2,
            )
        )
    else:
        print(render(report))
    return exit_code(report)


if __name__ == "__main__":
    sys.exit(main())
