#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""S2 待上架「净余量」三方口径对账。

背景：首页「待上架/待收货/待拣货/拣货中」四个数读的是净余量，同一批数据在不同
代码位置被三种谓词统计，数字天然可能不一致：

    口径 A  首页待上架数字
            SELECT SUM(qm_ok_quat) FROM wm_in_qm_i WHERE bin_sta = 'N'
            零头：wms-java/wms-j1-dashboard/.../service/impl/WmInQmIServiceImpl.java:41

    口径 B  入库「未上架」列表（用户点进去看到的那一屏）
            WHERE bin_sta <> 'Y' OR bin_sta IS NULL
            零头：wms-java/wms-j6-stockln/.../service/impl/ToShelvesServiceImpl.java:92

    口径 C  S1 账本对账用的待上架量（账本「未上架」侧）
            WHERE bin_sta IN ('N','I') AND bin_id IS NOT NULL AND bin_id <> ' '
            零头：wms-java/wms-j6-stockln/.../s1/reconcile/S1ReconcileMapper.java:75

本脚本用一条 SQL 在 dev 库上把三个数同时算出来，只读、不写库：

    python harness/tools/s2_pending_balance.py

退出码：0 = 三者一致；1 = 连不上库；2 = 三者不一致（口径漂移，属设计内告警）；
        3 = 缺依赖（pymysql）。

用法边界：本脚本回答的是「现在三个数差多少」，不回答「应该是哪一个」。取哪个口径
是业务签署事项，签署前只登记差异，不擅自改读口实现。
"""

from __future__ import annotations

import argparse
import sys
from dataclasses import dataclass
from typing import Any, Protocol

EXIT_OK = 0
EXIT_CONNECTION = 1
EXIT_DIVERGED = 2
EXIT_DEPENDENCY = 3

MYSQL_DEFAULTS = {
    "host": "192.168.89.128",
    "port": 3306,
    "user": "root",
    "password": "123456",
    "database": "zo_wms",
}

SQL_THREE_WAY = """
SELECT
  COALESCE(SUM(CASE WHEN bin_sta = 'N' THEN qm_ok_quat END), 0)                      AS a_home,
  COALESCE(SUM(CASE WHEN bin_sta <> 'Y' OR bin_sta IS NULL THEN qm_ok_quat END), 0)  AS b_list,
  COALESCE(SUM(CASE WHEN bin_sta IN ('N', 'I')
                     AND bin_id IS NOT NULL
                     AND TRIM(bin_id) <> '' THEN base_goodscount END), 0)             AS c_ledger,
  COUNT(*)                                                                           AS total_rows,
  COALESCE(SUM(CASE WHEN bin_sta IS NULL THEN 1 ELSE 0 END), 0)                      AS null_sta_rows,
  COALESCE(SUM(CASE WHEN bin_sta = 'I' THEN 1 ELSE 0 END), 0)                        AS in_progress_rows
FROM wm_in_qm_i
""".strip()

DEFINITIONS = (
    ("A 首页待上架", "wm_in_qm_i.bin_sta = 'N'", "SUM(qm_ok_quat)",
     "WmInQmIServiceImpl.java:41"),
    ("B 未上架列表", "bin_sta <> 'Y' OR bin_sta IS NULL", "SUM(qm_ok_quat)",
     "ToShelvesServiceImpl.java:92"),
    ("C 账本待上架", "bin_sta IN ('N','I') AND bin_id 非空", "SUM(base_goodscount)",
     "S1ReconcileMapper.java:75"),
)


class Runner(Protocol):
    def query(self, sql: str, args: Any = None) -> list[tuple]: ...


@dataclass(frozen=True)
class BalanceReport:
    a_home: float
    b_list: float
    c_ledger: float
    total_rows: int
    null_sta_rows: int
    in_progress_rows: int

    @property
    def diverged(self) -> bool:
        return not _same(self.a_home, self.b_list) or not _same(self.a_home, self.c_ledger)


def _same(left: float, right: float, tolerance: float = 0.001) -> bool:
    return abs(float(left) - float(right)) <= tolerance


def _to_float(value: Any) -> float:
    return 0.0 if value is None else float(value)


def _to_int(value: Any) -> int:
    return 0 if value is None else int(value)


def build_report(row: tuple | None) -> BalanceReport:
    if not row:
        return BalanceReport(0.0, 0.0, 0.0, 0, 0, 0)
    return BalanceReport(
        a_home=_to_float(row[0]),
        b_list=_to_float(row[1]),
        c_ledger=_to_float(row[2]),
        total_rows=_to_int(row[3]),
        null_sta_rows=_to_int(row[4]),
        in_progress_rows=_to_int(row[5]),
    )


def render(report: BalanceReport) -> str:
    lines = ["S2 待上架净余量三方口径对账", ""]
    values = (report.a_home, report.b_list, report.c_ledger)
    for (name, predicate, aggregate, origin), value in zip(DEFINITIONS, values):
        lines.append(f"  {name:<14} {value:>12.2f}   {aggregate}  WHERE {predicate}")
        lines.append(f"  {'':<14} {'':>12}   来源 {origin}")
    lines.append("")
    lines.append(f"  wm_in_qm_i 总行数 {report.total_rows}，bin_sta 为空 {report.null_sta_rows}，"
                 f"bin_sta='I' {report.in_progress_rows}")
    lines.append("")
    if report.diverged:
        lines.append("  [DIVERGED] 三个数不一致：口径漂移，需业务签署后统一（本工具只登记，不改代码）")
        lines.append(f"             A-B={report.a_home - report.b_list:+.2f}  "
                     f"A-C={report.a_home - report.c_ledger:+.2f}  "
                     f"B-C={report.b_list - report.c_ledger:+.2f}")
    else:
        lines.append("  [OK] 三个数一致")
    return "\n".join(lines)


class MySqlRunner:
    """只读访问器：拒绝任何非 SELECT 语句。"""

    def __init__(self, **kwargs: Any) -> None:
        params = dict(MYSQL_DEFAULTS)
        params.update({k: v for k, v in kwargs.items() if v is not None})
        self._params = params
        self._conn = None

    def _connect(self):
        if self._conn is not None:
            return self._conn
        try:
            import pymysql  # noqa: WPS433
        except ImportError as exc:  # pragma: no cover - 依赖缺失
            raise RuntimeError("缺少 pymysql：请先 uv add pymysql 或 pip install pymysql") from exc
        self._conn = pymysql.connect(
            host=self._params["host"],
            port=int(self._params["port"]),
            user=self._params["user"],
            password=self._params["password"],
            database=self._params["database"],
            charset="utf8mb4",
            connect_timeout=5,
            read_timeout=30,
        )
        return self._conn

    def query(self, sql: str, args: Any = None) -> list[tuple]:
        head = sql.lstrip().split(None, 1)[0].upper() if sql.strip() else ""
        if head not in ("SELECT", "WITH"):
            raise ValueError(f"只读访问器拒绝非 SELECT 语句: {sql.strip()[:40]}")
        conn = self._connect()
        with conn.cursor() as cursor:
            cursor.execute(sql, args or ())
            return list(cursor.fetchall())

    def close(self) -> None:
        if self._conn is not None:
            self._conn.close()
            self._conn = None


def run(runner: Runner) -> BalanceReport:
    rows = runner.query(SQL_THREE_WAY)
    return build_report(rows[0] if rows else None)


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="S2 待上架净余量三方口径对账（只读）")
    parser.add_argument("--host")
    parser.add_argument("--port", type=int)
    parser.add_argument("--user")
    parser.add_argument("--password")
    parser.add_argument("--database")
    args = parser.parse_args(argv)

    runner = MySqlRunner(
        host=args.host,
        port=args.port,
        user=args.user,
        password=args.password,
        database=args.database,
    )
    try:
        report = run(runner)
    except RuntimeError as exc:
        print(f"[DEPENDENCY] {exc}")
        return EXIT_DEPENDENCY
    except Exception as exc:  # noqa: BLE001 - 连接失败要给出退出码而不是栈
        print(f"[CONNECTION] 无法连接 MySQL：{exc}")
        return EXIT_CONNECTION
    finally:
        runner.close()

    print(render(report))
    return EXIT_DIVERGED if report.diverged else EXIT_OK


if __name__ == "__main__":
    sys.exit(main())
