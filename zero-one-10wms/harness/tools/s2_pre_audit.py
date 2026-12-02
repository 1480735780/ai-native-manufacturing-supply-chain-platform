"""S2-Pre 只读审计（F-111）。

对应《S2_入库预约与智能上架Agent_代码实施设计文档_v2.1》§1.2 的三项开工前核查，
只做静态扫描与 SELECT，不改业务代码、不写库：

  Pre-2a  DownGoodsDAO.cpp UPDATE 语句反引号闭合检查（登记 P0 缺陷）
  Pre-2b  库存实占表写口清单（wm_to_up_goods / wm_to_down_goods）
  Pre-3   wm_plat_io.plat_id 存量键形态与 ba_platform 命中分布

用法：
    python harness/tools/s2_pre_audit.py              # 三项全查
    python harness/tools/s2_pre_audit.py --skip-db    # 只做静态项
    python harness/tools/s2_pre_audit.py --json       # 机器可读输出

退出码：0 全部通过 / 1 数据库连不上 / 2 至少一项审计不通过 / 3 缺驱动。
"""

from __future__ import annotations

import argparse
import json
import re
import sys
from dataclasses import asdict, dataclass
from pathlib import Path
from typing import Any, Protocol, Sequence

EXIT_OK = 0
EXIT_CONNECTION = 1
EXIT_AUDIT_FAIL = 2
EXIT_DEPENDENCY = 3

MYSQL_DEFAULTS = {
    "host": "192.168.89.128",
    "port": 3306,
    "user": "root",
    "password": "123456",
    "database": "zo_wms",
}

REPO_ROOT = Path(__file__).resolve().parents[2]
CPP_TARGET = REPO_ROOT / "wms-cpp" / "wms-c4-icmanagement" / "dao" / "batch-modify-goods" / "DownGoodsDAO.cpp"

# 写口扫描范围：只定向扫业务目录，遵守仓库检索护栏。
WRITE_PORT_SCAN_ROOTS = (
    REPO_ROOT / "wms-java" / "wms-j6-stockln" / "src",
    REPO_ROOT / "wms-java" / "wms-j7-outgoodsmanage" / "src",
    REPO_ROOT / "wms-java" / "wms-domain" / "src",
    REPO_ROOT / "wms-cpp" / "wms-c4-icmanagement",
    REPO_ROOT / "wms-cpp" / "wms-c3-kuneiguanli",
)
WRITE_PORT_SUFFIXES = (".java", ".xml", ".cpp", ".h")
STOCK_TABLES = ("wm_to_up_goods", "wm_to_down_goods")
# INSERT INTO x / UPDATE x / DELETE FROM x（忽略大小写、允许反引号）
WRITE_PORT_RE = re.compile(
    r"\b(?:INSERT\s+(?:IGNORE\s+)?INTO|REPLACE\s+INTO|UPDATE|DELETE\s+FROM)\s+`?(wm_to_up_goods|wm_to_down_goods)`?\b",
    re.IGNORECASE,
)

# 只读 SQL：分布统计与样本，不含任何写操作。
SQL_PLAT_ID_SHAPE = """
SELECT
    COUNT(*)                                                                AS total_rows,
    SUM(CASE WHEN plat_id IS NULL OR TRIM(plat_id) = '' THEN 1 ELSE 0 END)  AS blank_plat_id,
    SUM(CASE WHEN EXISTS (SELECT 1 FROM ba_platform p WHERE p.id = wm_plat_io.plat_id)
             THEN 1 ELSE 0 END)                                              AS hit_ba_platform,
    SUM(CASE WHEN EXISTS (SELECT 1 FROM ba_platform p WHERE p.platform_code = wm_plat_io.plat_id)
             THEN 1 ELSE 0 END)                                              AS hit_ba_platform_code
FROM wm_plat_io
"""

SQL_PLAT_ID_MAPPING = """
SELECT plat_id, COUNT(*) AS row_cnt
FROM wm_plat_io
WHERE plat_id IS NOT NULL AND TRIM(plat_id) <> ''
GROUP BY plat_id
ORDER BY row_cnt DESC, plat_id
LIMIT 50
"""

SQL_BA_PLATFORM_SHAPE = """
SELECT
    COUNT(*)                                                        AS total_rows,
    SUM(CASE WHEN id REGEXP '^[0-9a-f]{32}$' THEN 1 ELSE 0 END)       AS hex32_id,
    SUM(CASE WHEN id IS NULL OR TRIM(id) = '' THEN 1 ELSE 0 END)     AS blank_id,
    SUM(CASE WHEN platform_code IS NULL OR TRIM(platform_code) = '' THEN 1 ELSE 0 END) AS blank_code
FROM ba_platform
"""


class Runner(Protocol):
    """与 s1_deploy_checklist.Runner 同构，便于测试用假库替换。"""

    def query(self, sql: str, args: Sequence[Any] = ()) -> list[tuple]: ...


def _strip_sql_comments(sql: str) -> str:
    sql = re.sub(r"/\*.*?\*/", " ", sql, flags=re.S)
    return re.sub(r"(?m)^\s*--.*$", "", sql)


def _is_read_only(sql: str) -> bool:
    head = _strip_sql_comments(sql).lstrip().upper()
    return head.startswith("SELECT") or head.startswith("WITH")


class ReadOnlyMySql:
    """极简只读 MySQL 访问器，只允许 SELECT / WITH。"""

    def __init__(self, **kw: Any) -> None:
        import pymysql  # 延迟导入：--skip-db 时不要求安装

        self._conn = pymysql.connect(**kw)
        self._conn.autocommit(True)

    def query(self, sql: str, args: Sequence[Any] = ()) -> list[tuple]:
        if not _is_read_only(sql):
            raise ValueError("只读访问器拒绝非 SELECT 语句: " + sql[:60])
        cur = self._conn.cursor()
        try:
            cur.execute(sql, args)
            return list(cur.fetchall())
        finally:
            cur.close()

    def close(self) -> None:
        self._conn.close()


@dataclass(frozen=True)
class BacktickAudit:
    path: str
    line_no: int
    backtick_count: int
    passed: bool
    detail: str


@dataclass
class DockKeyAudit:
    total_rows: int = 0
    blank_plat_id: int = 0
    hit_ba_platform: int = 0        # plat_id 命中 ba_platform.id（设计文档假定的 canonical 键）
    hit_ba_platform_code: int = 0   # plat_id 命中 ba_platform.platform_code
    ba_platform_rows: int = 0
    ba_platform_hex32: int = 0
    ba_platform_blank_code: int = 0
    mapping_samples: list[list[Any]] = None  # type: ignore[assignment]
    error: str = ""

    @property
    def miss_ba_platform(self) -> int:
        """plat_id 既不是 ba_platform.id 也不是 platform_code 的行数。"""
        return self.total_rows - self.hit_ba_platform - self.hit_ba_platform_code


@dataclass(frozen=True)
class WritePort:
    path: str
    line_no: int
    table: str
    verb: str


@dataclass
class AuditReport:
    backtick: BacktickAudit
    write_ports: list[WritePort]
    dock_keys: DockKeyAudit | None
    skipped_db: bool = False

    @property
    def passed(self) -> bool:
        if not self.backtick.passed:
            return False
        if self.dock_keys is not None:
            if self.dock_keys.error:
                return False
            if self.dock_keys.miss_ba_platform > 0 or self.dock_keys.blank_plat_id > 0:
                return False
        return True


def _read_text(path: Path) -> str:
    raw = path.read_bytes()
    for enc in ("utf-8", "gb18030"):
        try:
            return raw.decode(enc)
        except UnicodeDecodeError:
            continue
    return raw.decode("utf-8", errors="replace")


def scan_backtick(path: Path = CPP_TARGET) -> BacktickAudit:
    """扫 UPDATE wm_to_down_goods 语句所在行的反引号闭合；奇数即缺陷。"""
    rel = _rel(path)
    if not path.exists():
        return BacktickAudit(rel, 0, 0, False, "文件不存在")
    for no, line in enumerate(_read_text(path).splitlines(), start=1):
        if "UPDATE" not in line.upper() or "wm_to_down_goods" not in line:
            continue
        count = line.count("`")
        if count % 2 == 1:
            return BacktickAudit(rel, no, count, False, f"第 {no} 行反引号数 {count} 为奇数，缺少闭合反引号")
    return BacktickAudit(rel, 0, 0, True, "UPDATE wm_to_down_goods 各行反引号成对")


def scan_write_ports(roots: Sequence[Path] = WRITE_PORT_SCAN_ROOTS) -> list[WritePort]:
    ports: list[WritePort] = []
    for root in roots:
        if not root.exists():
            continue
        for f in sorted(root.rglob("*")):
            if not f.is_file() or f.suffix not in WRITE_PORT_SUFFIXES:
                continue
            text = _read_text(f)
            for no, line in enumerate(text.splitlines(), start=1):
                m = WRITE_PORT_RE.search(line)
                if m:
                    ports.append(WritePort(_rel(f), no, m.group(1).lower(), m.group(0).split()[0].upper()))
    return ports


def audit_dock_keys(runner: Runner) -> DockKeyAudit:
    result = DockKeyAudit(mapping_samples=[])
    rows = runner.query(SQL_PLAT_ID_SHAPE)
    if rows:
        r = rows[0]
        result.total_rows, result.blank_plat_id, result.hit_ba_platform, result.hit_ba_platform_code = (
            int(x or 0) for x in r[:4])
    rows = runner.query(SQL_BA_PLATFORM_SHAPE)
    if rows:
        r = rows[0]
        result.ba_platform_rows, result.ba_platform_hex32, _blank, result.ba_platform_blank_code = (
            int(x or 0) for x in r[:4])
    result.mapping_samples = [[str(v) for v in row] for row in runner.query(SQL_PLAT_ID_MAPPING)]
    return result


def _rel(path: Path) -> str:
    try:
        return path.resolve().relative_to(REPO_ROOT).as_posix()
    except ValueError:
        return str(path)


def run(skip_db: bool = False, db: dict[str, Any] | None = None) -> AuditReport:
    report = AuditReport(scan_backtick(), scan_write_ports(), None, skip_db)
    if skip_db:
        return report
    try:
        runner = ReadOnlyMySql(**{**MYSQL_DEFAULTS, **(db or {})})
    except ImportError:
        raise
    except Exception as exc:  # 连接失败
        report.dock_keys = DockKeyAudit(mapping_samples=[], error=f"数据库连接失败: {exc}")
        return report
    try:
        report.dock_keys = audit_dock_keys(runner)
    except Exception as exc:
        report.dock_keys = DockKeyAudit(mapping_samples=[], error=f"查询失败: {exc}")
    finally:
        runner.close()
    return report


def _to_dict(obj: Any) -> Any:
    return asdict(obj)


def main(argv: Sequence[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="S2-Pre 只读审计")
    parser.add_argument("--skip-db", action="store_true", help="跳过数据库项")
    parser.add_argument("--json", action="store_true", help="输出 JSON")
    parser.add_argument("--host", default=None)
    parser.add_argument("--port", type=int, default=None)
    parser.add_argument("--user", default=None)
    parser.add_argument("--password", default=None)
    parser.add_argument("--database", default=None)
    args = parser.parse_args(argv)

    try:
        sys.stdout.reconfigure(encoding="utf-8")  # type: ignore[attr-defined]
    except Exception:
        pass

    db = {k: v for k, v in {
        "host": args.host, "port": args.port, "user": args.user,
        "password": args.password, "database": args.database,
    }.items() if v is not None}

    try:
        report = run(skip_db=args.skip_db, db=db)
    except ImportError:
        print("缺依赖 pymysql：请安装后重试，或使用 --skip-db")
        return EXIT_DEPENDENCY

    if args.json:
        print(json.dumps(_to_dict(report), ensure_ascii=False, indent=2, default=str))
    else:
        b = report.backtick
        print(f"[Pre-2a] 反引号闭合: {'PASS' if b.passed else 'FAIL'} {b.path}"
              + (f":{b.line_no}" if b.line_no else "") + f" — {b.detail}")
        print(f"[Pre-2b] 库存实占写口 {len(report.write_ports)} 处:")
        for p in report.write_ports:
            print(f"        {p.verb:<12} {p.table:<18} {p.path}:{p.line_no}")
        d = report.dock_keys
        if d is None:
            print("[Pre-3 ] 已跳过（--skip-db）")
        elif d.error:
            print(f"[Pre-3 ] ERROR {d.error}")
        else:
            print(f"[Pre-3 ] wm_plat_io 共 {d.total_rows} 行；plat_id 空值 {d.blank_plat_id}，"
                  f"命中 ba_platform.id {d.hit_ba_platform}，命中 platform_code {d.hit_ba_platform_code}，"
                  f"两者皆未命中 {d.miss_ba_platform}；ba_platform 共 {d.ba_platform_rows} 行"
                  f"（id 为 hex32 形态 {d.ba_platform_hex32}，platform_code 空值 {d.ba_platform_blank_code}）")
            print(f"        plat_id 分布样本（前 {len(d.mapping_samples)} 组）: {d.mapping_samples}")

    conn_failed = report.dock_keys is not None and report.dock_keys.error.startswith("数据库连接失败")
    if conn_failed:
        return EXIT_CONNECTION
    return EXIT_OK if report.passed else EXIT_AUDIT_FAIL


if __name__ == "__main__":
    sys.exit(main())
