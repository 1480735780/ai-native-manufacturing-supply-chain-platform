"""S1 部署清单：哪些迁移件还没跑（F-084）。

R7 / R8 说的是同一件事的两半：本仓只交迁移脚本，**没有执行入口**。于是「缺表」这件事
只能靠人记。本工具把它变成一条命令：读迁移件 → 看库里有没有它建的表 → 列出待执行清单。

判定规则简单到可以解释：一个迁移件算「已落地」当且仅当它声明的**全部**表都存在。
（备份表也算，因为迁移件自己建它们；缺一张就说明这个文件没跑过或跑了一半。）

用法：
    python harness/tools/s1_deploy_checklist.py                 # 两边都查
    python harness/tools/s1_deploy_checklist.py --skip-pg       # 只查 MySQL
    python harness/tools/s1_deploy_checklist.py --json

退出码：0 全部已落地 / 1 至少一边连不上库 / 2 有待执行迁移件 / 3 缺驱动。
"""

from __future__ import annotations

import argparse
import os
import json
import re
import sys
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any, Iterable, Protocol, Sequence

EXIT_OK = 0
EXIT_CONNECTION = 1
EXIT_PENDING = 2
EXIT_DEPENDENCY = 3

MYSQL_DEFAULT_HOST = "192.168.89.128"
MYSQL_DEFAULT_PORT = 3306
MYSQL_DEFAULT_DB = "zo_wms"
MYSQL_DEFAULT_USER = "root"
MYSQL_DEFAULT_PASSWORD = "123456"

PG_DEFAULT_HOST = "127.0.0.1"
PG_DEFAULT_PORT = 5432
PG_DEFAULT_DB = "wms_agent"
PG_DEFAULT_USER = "postgres"
PG_DEFAULT_PASSWORD = "123456"
PG_DEFAULT_SCHEMA = "wms_agent"

CREATE_TABLE_RE = re.compile(
    r"CREATE\s+TABLE\s+(?:IF\s+NOT\s+EXISTS\s+)?[`\"]?([\w.]+)[`\"]?",
    re.IGNORECASE,
)
RENAME_TO_RE = re.compile(r"RENAME\s+TO\s+[`\"]?([\w.]+)[`\"]?", re.IGNORECASE)
ALTER_ADD_RE = re.compile(
    r"ALTER\s+TABLE\s+[`\"]?([\w.]+)[`\"]?\s+ADD\s+COLUMN\s+(?:IF\s+NOT\s+EXISTS\s+)?[`\"]?(\w+)",
    re.IGNORECASE,
)
BLOCK_COMMENT_RE = re.compile(r"/\*.*?\*/", re.DOTALL)

REPO_ROOT = Path(__file__).resolve().parents[2]
MYSQL_MIGRATIONS = REPO_ROOT / "documents" / "02、项目需求" / "数据库"
PG_MIGRATIONS = REPO_ROOT / "wms-agent" / "app" / "scan" / "migrations"


class Runner(Protocol):
    def query(self, sql: str, args: Sequence[Any] = ()) -> list[tuple]: ...


@dataclass(frozen=True)
class Migration:
    filename: str
    tables: tuple[str, ...]
    kind: str
    columns: tuple[tuple[str, str], ...] = ()


@dataclass
class Item:
    migration: Migration
    applied: bool
    missing: tuple[str, ...]

    @property
    def state(self) -> str:
        return "APPLIED" if self.applied else "PENDING"


@dataclass
class SideReport:
    kind: str
    database: str
    items: list[Item] = field(default_factory=list)
    error: str = ""

    @property
    def pending(self) -> list[Item]:
        return [item for item in self.items if not item.applied]

    @property
    def verdict(self) -> str:
        if self.error:
            return "UNREACHABLE"
        return "PENDING" if self.pending else "APPLIED"


def _collect_columns(text: str) -> tuple[tuple[str, str], ...]:
    pairs: list[tuple[str, str]] = []
    for match in ALTER_ADD_RE.finditer(text):
        pair = (match.group(1).split(".")[-1].strip("`\""), match.group(2).strip("`\""))
        if pair not in pairs:
            pairs.append(pair)
    return tuple(pairs)


def _strip_sql_comments(text: str) -> str:
    """去掉 -- 行注释与 /* */ 块注释。

    迁移件里会以注释形式给出"上线前先建 *_backup 表"的建议语句；不剥注释就会把
    这些注释里的表当成迁移目标，报成"缺 s1_channel_mapping_backup"。
    """
    without_block = BLOCK_COMMENT_RE.sub("", text)
    return "\n".join(
        line.split("--", 1)[0] for line in without_block.splitlines()
    )


def discover_mysql_migrations(directory: Path) -> list[Migration]:
    migrations: list[Migration] = []
    for path in sorted(directory.glob("migrate_s1_*.sql")):
        text = _strip_sql_comments(path.read_text(encoding="utf-8", errors="replace"))
        tables: list[str] = []
        for match in CREATE_TABLE_RE.finditer(text):
            table = match.group(1).split(".")[-1].strip("`\"")
            if table and table not in tables:
                tables.append(table)
        for match in RENAME_TO_RE.finditer(text):
            table = match.group(1).split(".")[-1].strip("`\"")
            if table and table not in tables:
                tables.append(table)
        migrations.append(Migration(path.name, tuple(tables), "mysql", _collect_columns(text)))
    return migrations


def discover_pg_migrations(directory: Path) -> list[Migration]:
    migrations: list[Migration] = []
    for path in sorted(directory.glob("*.up.sql")):
        text = _strip_sql_comments(path.read_text(encoding="utf-8", errors="replace"))
        tables: list[str] = []
        for match in CREATE_TABLE_RE.finditer(text):
            table = match.group(1).split(".")[-1].strip("`\"")
            if table.startswith("agent_s1") and table not in tables:
                tables.append(table)
        columns = tuple(
            pair for pair in _collect_columns(text) if pair[0].startswith("agent_s1")
        )
        if not tables and not columns:
            continue
        if not tables:
            # 纯 ALTER 的迁移件（V020~V022）：表在更早的迁移里建，检查的是列。
            tables = sorted({table for table, _column in columns})
        migrations.append(Migration(path.name, tuple(tables), "pg", columns))
    return migrations


def evaluate(
    kind: str,
    database: str,
    migrations: Iterable[Migration],
    existing_tables: set[str],
    existing_columns: set[tuple[str, str]] | None = None,
) -> SideReport:
    columns = existing_columns or set()
    report = SideReport(kind=kind, database=database)
    for migration in migrations:
        missing: list[str] = [table for table in migration.tables if table not in existing_tables]
        for table, column in migration.columns:
            if column not in {name for tname, name in columns if tname == table}:
                missing.append(table + "." + column)
        report.items.append(Item(migration=migration, applied=not missing, missing=tuple(missing)))
    return report


def render_side(report: SideReport) -> list[str]:
    if report.error:
        return ["%s：连不上库（%s）" % (report.kind, report.error)]
    done = sum(1 for item in report.items if item.applied)
    lines = [
        "%s（%s）：%d/%d 个迁移件已落地"
        % (report.kind, report.database, done, len(report.items))
    ]
    for item in report.pending:
        lines.append(
            "  [待执行] %s → 缺 %s"
            % (item.migration.filename, ", ".join(item.missing))
        )
    return lines


def render(reports: Sequence[SideReport]) -> str:
    lines: list[str] = []
    for report in reports:
        lines.extend(render_side(report))
    pending = sum(len(report.pending) for report in reports if not report.error)
    unreachable = [report.kind for report in reports if report.error]
    if unreachable:
        lines.append("结论: 有库连不上（%s），清单不完整" % ", ".join(unreachable))
    elif pending:
        lines.append("结论: 还有 %d 个迁移件待执行" % pending)
    else:
        lines.append("结论: 全部迁移件已落地")
    return "\n".join(lines)


def exit_code(reports: Sequence[SideReport]) -> int:
    if any(report.error for report in reports):
        return EXIT_CONNECTION
    if any(report.pending for report in reports):
        return EXIT_PENDING
    return EXIT_OK


def run_mysql(runner: Runner, database: str, migrations: Sequence[Migration]) -> SideReport:
    sql = (
        "SELECT TABLE_NAME, COLUMN_NAME FROM information_schema.COLUMNS "
        "WHERE TABLE_SCHEMA = %s"
    )
    try:
        rows = runner.query(sql, (database,))
    except Exception as exc:  # noqa: BLE001 - 连库失败要进报告
        report = SideReport(kind="mysql", database=database)
        report.error = type(exc).__name__ + ": " + str(exc)[:120]
        return report
    existing = {row[0] for row in rows}
    columns = {(row[0], row[1]) for row in rows}
    return evaluate("mysql", database, migrations, existing, columns)


def run_pg(runner: Runner, database: str, migrations: Sequence[Migration]) -> SideReport:
    sql = "SELECT table_name, column_name FROM information_schema.columns WHERE table_schema = %s"
    try:
        rows = runner.query(sql, (PG_DEFAULT_SCHEMA,))
    except Exception as exc:  # noqa: BLE001
        report = SideReport(kind="pg", database=database)
        report.error = type(exc).__name__ + ": " + str(exc)[:120]
        return report
    existing = {row[0] for row in rows}
    columns = {(row[0], row[1]) for row in rows}
    return evaluate("pg", database, migrations, existing, columns)


class MySqlRunner:
    def __init__(self, host: str, port: int, user: str, password: str, database: str) -> None:
        import pymysql  # noqa: PLC0415

        self._conn = pymysql.connect(
            host=host, port=port, user=user, password=password, database=database,
            charset="utf8mb4", connect_timeout=8,
        )

    def query(self, sql: str, args: Sequence[Any] = ()) -> list[tuple]:
        with self._conn.cursor() as cursor:
            cursor.execute(sql, args)
            return list(cursor.fetchall())

    def close(self) -> None:
        self._conn.close()


class PgRunner:
    def __init__(self, dsn: str) -> None:
        import psycopg  # noqa: PLC0415

        self._conn = psycopg.connect(dsn, connect_timeout=8)

    def query(self, sql: str, args: Sequence[Any] = ()) -> list[tuple]:
        with self._conn.cursor() as cursor:
            cursor.execute(sql, args)
            return list(cursor.fetchall())

    def close(self) -> None:
        self._conn.close()


ENV_DSN = "WMS_AGENT_DB_URL"
ENV_DBNAME = "WMS_AGENT_DB_NAME"
MAINTENANCE_DB = "postgres"
DEFAULT_DB = PG_DEFAULT_DB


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


def main(argv: Sequence[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="S1 迁移件落地清单（只读）")
    parser.add_argument("--mysql-dir", default=str(MYSQL_MIGRATIONS))
    parser.add_argument("--pg-dir", default=str(PG_MIGRATIONS))
    parser.add_argument("--skip-mysql", action="store_true")
    parser.add_argument("--skip-pg", action="store_true")
    parser.add_argument("--mysql-host", default=MYSQL_DEFAULT_HOST)
    parser.add_argument("--mysql-port", type=int, default=MYSQL_DEFAULT_PORT)
    parser.add_argument("--mysql-user", default=MYSQL_DEFAULT_USER)
    parser.add_argument("--mysql-password", default=MYSQL_DEFAULT_PASSWORD)
    parser.add_argument("--mysql-db", default=MYSQL_DEFAULT_DB)
    parser.add_argument("--pg-dsn", default="")
    parser.add_argument("--pg-host", default=PG_DEFAULT_HOST)
    parser.add_argument("--pg-port", type=int, default=PG_DEFAULT_PORT)
    parser.add_argument("--pg-user", default=PG_DEFAULT_USER)
    parser.add_argument("--pg-password", default=PG_DEFAULT_PASSWORD)
    parser.add_argument("--pg-db", default="", help="留空则按环境变量或探测结果决定")
    parser.add_argument("--json", action="store_true")
    args = parser.parse_args(argv)
    args.pg_db, pg_source = resolve_dbname(
        args.pg_db, args.pg_host, args.pg_port, args.pg_user, args.pg_password
    )
    if not args.json:
        print("[PG] 目标：%s@%s:%s/%s（来源：%s）" % (args.pg_user, args.pg_host, args.pg_port, args.pg_db, pg_source))

    reports: list[SideReport] = []

    if not args.skip_mysql:
        migrations = discover_mysql_migrations(Path(args.mysql_dir))
        try:
            runner = MySqlRunner(
                args.mysql_host, args.mysql_port, args.mysql_user,
                args.mysql_password, args.mysql_db,
            )
        except ImportError:
            print("缺 pymysql，已跳过 MySQL 侧（pip install pymysql）")
            return EXIT_DEPENDENCY
        except Exception as exc:  # noqa: BLE001
            report = SideReport(kind="mysql", database=args.mysql_db)
            report.error = type(exc).__name__ + ": " + str(exc)[:120]
            reports.append(report)
        else:
            try:
                reports.append(run_mysql(runner, args.mysql_db, migrations))
            finally:
                runner.close()

    if not args.skip_pg:
        migrations = discover_pg_migrations(Path(args.pg_dir))
        dsn = args.pg_dsn or "postgresql://%s:%s@%s:%s/%s" % (
            args.pg_user, args.pg_password, args.pg_host, args.pg_port, args.pg_db,
        )
        try:
            runner = PgRunner(dsn)
        except ImportError:
            print("缺 psycopg，已跳过 PG 侧（pip install 'psycopg[binary]'）")
            return EXIT_DEPENDENCY
        except Exception as exc:  # noqa: BLE001
            report = SideReport(kind="pg", database=args.pg_db)
            report.error = type(exc).__name__ + ": " + str(exc)[:120]
            reports.append(report)
        else:
            try:
                reports.append(run_pg(runner, args.pg_db, migrations))
            finally:
                runner.close()

    if args.json:
        print(
            json.dumps(
                {
                    "sides": [
                        {
                            "kind": report.kind,
                            "database": report.database,
                            "verdict": report.verdict,
                            "error": report.error,
                            "items": [
                                {
                                    "file": item.migration.filename,
                                    "state": item.state,
                                    "missing": list(item.missing),
                                }
                                for item in report.items
                            ],
                        }
                        for report in reports
                    ],
                    "pending": sum(len(report.pending) for report in reports),
                },
                ensure_ascii=False,
                indent=2,
            )
        )
    else:
        print(render(reports))
    return exit_code(reports)


if __name__ == "__main__":
    sys.exit(main())
