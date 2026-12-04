#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""S2 待办四口的统计口径登记与「件数 vs 行数」漂移观测（只读）。

背景
----
v2.1 把「7 读口净余量」写成了 F-044 的验证口径，却从没列出是哪 7 个。
F-118 登记了「待上架」的三处谓词；本工具补齐剩下三个待办口
（待收货 / 待拣货 / 拣货中），并顺手把「同一张表被两处以不同单位统计」
这件事摆到台面上：

    首页「待拣货」「拣货中」          → SUM(qm_ok_quat)  记「件」
    S1 账本/作业快照「下架段待作业」  → COUNT(*)         记「行」

两者不是同一个指标，放在同一张看板上必然对不齐。工具不判断谁对，
只把三件事钉死并每次复核：

1. 每个口的谓词与它的出处（文件:行号），防止有人改了 SQL 却没改登记表；
2. 首页「待拣货 + 拣货中」的件数是否等于账本「下架段」按 base_goodscount 的件数；
3. 首页「待拣货 + 拣货中」的行数是否等于账本「下架段」的行数。

`bin_sta` 的字母在两张表里含义不同，而且 `wm_om_qm_i` 上「PRD 口径」与「Java 首页实现」互相矛盾：

    wm_in_qm_i : N=待上架（首页「待上架」取它）, I=入库中
    wm_om_qm_i : PRD B-2 / §10.4 → N=有单未拣（待拣货）、I=拣货中
                 Java 首页实现   → I=待拣货（:40）、N=拣货中（:76），与 PRD 相反

本工具**按 PRD 登记**（待拣货='N'、拣货中='I'），并把与它相反的 Java 行号放进 `drift` 字段；
真值以业务签署为准，改签署就同时改这里与 `s2-open-signoffs.md` 的 B6，别只改一处。

用法
----
    python harness/tools/s2_todo_ports.py                # 连 dev 只读观测
    python harness/tools/s2_todo_ports.py --host X --port 3306 --user root \
        --password 123456 --database zo_wms
    python harness/tools/s2_todo_ports.py --no-db         # 只打印登记表

退出码：0 一致 / 1 连不上 / 2 有漂移 / 3 依赖缺失。
"""
from __future__ import annotations

import argparse
import sys
from dataclasses import dataclass
from pathlib import Path
from typing import Any, Dict, List, Protocol, Tuple

EXIT_OK = 0
EXIT_CONNECTION = 1
EXIT_DIVERGED = 2
EXIT_DEPENDENCY = 3

TOLERANCE = 0.001

REPO_ROOT = Path(__file__).resolve().parents[2]

# 四口的谓词与出处。source 里的行号是「读口实现」那一行，改动代码要同步改这里。
PORTS: Tuple[Dict[str, str], ...] = (
    {
        "code": "AWAITING_RECEIPT",
        "label": "待收货",
        "table": "wm_im_notice_i",
        "predicate": "bin_pre = 'N'",
        "column": "goods_count",
        "unit": "件",
        "source": "wms-java/wms-j1-dashboard/src/main/java/com/zeroone/star/j1/dashboard/"
                  "service/impl/WmImNoticeIServiceImpl.java:44",
    },
    {
        "code": "AWAITING_UP",
        "label": "待上架",
        "table": "wm_in_qm_i",
        "predicate": "bin_sta = 'N'",
        "column": "qm_ok_quat",
        "unit": "件",
        "source": "wms-java/wms-j1-dashboard/src/main/java/com/zeroone/star/j1/dashboard/"
                  "service/impl/WmInQmIServiceImpl.java:41",
    },
    {
        "code": "AWAITING_PICKING",
        # PRD v1.1 §10.4：N = 有单未拣（待拣货）；I = 扫码拣货中。
        # 注意：Java 首页实现与 PRD 相反（WmOmQmIServiceImpl.java:40 用 I 当待拣货、:76 用 N 当拣货中），
        # 本工具按 PRD 口径登记，该冲突已记入 s2-open-signoffs.md B6。
        "label": "待拣货",
        "table": "wm_om_qm_i",
        "predicate": "bin_sta = 'N'",
        "column": "qm_ok_quat",
        "unit": "件",
        "source": "wms-java/wms-j1-dashboard/src/main/java/com/zeroone/star/j1/dashboard/"
                  "service/impl/WmOmQmIServiceImpl.java:40",
        # 代码行与本登记相反（:40 用 'I' 当待拣货），真值待业务签署。
        "drift": "wms-java/wms-j1-dashboard/src/main/java/com/zeroone/star/j1/dashboard/"
                 "service/impl/WmOmQmIServiceImpl.java:40",
        "policy": "wms-agent/docs/业务分析/S2_入库预约与智能上架Agent_PRD_v1.1.md:109",
    },
    {
        "code": "PICKING",
        "label": "拣货中",
        "table": "wm_om_qm_i",
        "predicate": "bin_sta = 'I'",
        "column": "qm_ok_quat",
        "unit": "件",
        "source": "wms-java/wms-j1-dashboard/src/main/java/com/zeroone/star/j1/dashboard/"
                  "service/impl/WmOmQmIServiceImpl.java:76",
        "drift": "wms-java/wms-j1-dashboard/src/main/java/com/zeroone/star/j1/dashboard/"
                 "service/impl/WmOmQmIServiceImpl.java:76",
        "policy": "wms-agent/docs/业务分析/S2_入库预约与智能上架Agent_PRD_v1.1.md:109",
    },
)

# 账本/作业快照侧的对照口径：同表、合两端、换列换单位。
LEDGER = {
    "label": "下架段待作业（账本合口径）",
    "table": "wm_om_qm_i",
    "predicate": "bin_sta IN ('N', 'I')",
    "column": "base_goodscount",
    "unit": "件",
    "source": "wms-java/wms-j7-outgoodsmanage/src/main/java/com/zeroone/star/"
              "outgoodsmanage/s1/mapper/S1OpsQueryMapper.java:36",
}

# 行数口径同样存在的那个读口：与上面同一条 SQL 的 COUNT(*)。
ROW_COUNT_SOURCE = "wms-java/wms-j6-stockln/src/main/java/com/zeroone/star/stockln/s1/" \
                   "backfill/S1BackfillMapper.java:77"

# 只读守卫：连上来的会话只允许跑 SELECT / WITH，别的直接拒绝。
SQL_PORT_SNAPSHOT = """
SELECT
    (SELECT IFNULL(SUM(goods_count), 0)   FROM wm_im_notice_i WHERE bin_pre = 'N')  AS awaiting_receipt_qty,
    (SELECT COUNT(*)                      FROM wm_im_notice_i WHERE bin_pre = 'N')  AS awaiting_receipt_rows,
    (SELECT IFNULL(SUM(qm_ok_quat), 0)    FROM wm_in_qm_i    WHERE bin_sta = 'N')   AS awaiting_up_qty,
    (SELECT COUNT(*)                      FROM wm_in_qm_i    WHERE bin_sta = 'N')   AS awaiting_up_rows,
    (SELECT IFNULL(SUM(qm_ok_quat), 0)    FROM wm_om_qm_i    WHERE bin_sta = 'N')   AS awaiting_picking_qty,
    (SELECT COUNT(*)                      FROM wm_om_qm_i    WHERE bin_sta = 'N')   AS awaiting_picking_rows,
    (SELECT IFNULL(SUM(qm_ok_quat), 0)    FROM wm_om_qm_i    WHERE bin_sta = 'I')   AS picking_qty,
    (SELECT COUNT(*)                      FROM wm_om_qm_i    WHERE bin_sta = 'I')   AS picking_rows,
    (SELECT IFNULL(SUM(base_goodscount), 0) FROM wm_om_qm_i  WHERE bin_sta IN ('N', 'I')) AS ledger_alloc_qty,
    (SELECT COUNT(*)                      FROM wm_om_qm_i    WHERE bin_sta IN ('N', 'I')) AS ledger_alloc_rows,
    (SELECT IFNULL(SUM(om.base_goodscount), 0) FROM wm_om_qm_i om
        JOIN (SELECT DISTINCT ku_wei_bian_ma FROM md_bin) mb ON mb.ku_wei_bian_ma = om.bin_id
        WHERE om.bin_sta IN ('N', 'I')) AS ledger_joined_qty,
    (SELECT COUNT(*) FROM wm_om_qm_i om
        JOIN (SELECT DISTINCT ku_wei_bian_ma FROM md_bin) mb ON mb.ku_wei_bian_ma = om.bin_id
        WHERE om.bin_sta IN ('N', 'I')) AS ledger_joined_rows
"""

SNAPSHOT_KEYS = (
    "awaiting_receipt_qty", "awaiting_receipt_rows",
    "awaiting_up_qty", "awaiting_up_rows",
    "awaiting_picking_qty", "awaiting_picking_rows",
    "picking_qty", "picking_rows",
    "ledger_alloc_qty", "ledger_alloc_rows",
    "ledger_joined_qty", "ledger_joined_rows",
)


class Runner(Protocol):
    def query(self, sql: str, args: Tuple[Any, ...] = ()) -> List[Tuple[Any, ...]]:
        ...


@dataclass
class PortReport:
    """一次只读观测的结果。字段全部是「首页口径」或「账本口径」的原始量。"""

    values: Dict[str, float]
    skipped_db: bool = False

    @property
    def dashboard_outbound_qty(self) -> float:
        return float(self.values.get("awaiting_picking_qty", 0)) + float(self.values.get("picking_qty", 0))

    @property
    def dashboard_outbound_rows(self) -> float:
        return float(self.values.get("awaiting_picking_rows", 0)) + float(self.values.get("picking_rows", 0))

    @property
    def ledger_qty(self) -> float:
        return float(self.values.get("ledger_alloc_qty", 0))

    @property
    def ledger_rows(self) -> float:
        return float(self.values.get("ledger_alloc_rows", 0))

    @property
    def ledger_view_rows(self) -> float:
        """账本视图真正看得见的行：视图按 bin_id 联接 md_bin，bin_id 空的行走不进视图。"""
        return float(self.values.get("ledger_joined_rows", 0))

    @property
    def ledger_view_qty(self) -> float:
        return float(self.values.get("ledger_joined_qty", 0))

    @property
    def hidden_from_view(self) -> float:
        return self.ledger_rows - self.ledger_view_rows

    @property
    def qty_gap(self) -> float:
        return self.dashboard_outbound_qty - self.ledger_qty

    @property
    def row_gap(self) -> float:
        return self.dashboard_outbound_rows - self.ledger_rows

    def diverged(self, tolerance: float = TOLERANCE) -> bool:
        """份数差超容差或行数不等，都算漂移。行数是整数，必须严格相等。"""
        if abs(self.qty_gap) > tolerance:
            return True
        return self.row_gap != 0

    def passed(self, tolerance: float = TOLERANCE) -> bool:
        return not self.skipped_db and not self.diverged(tolerance)


def _strip_sql_comments(sql: str) -> str:
    """去掉 `--` 行注释，避免注释里出现的关键字被当成语句首词。"""
    lines = []
    for line in sql.splitlines():
        cut = line.find("--")
        lines.append(line if cut < 0 else line[:cut])
    return "\n".join(lines)


def _is_read_only(sql: str) -> bool:
    body = _strip_sql_comments(sql).lstrip()
    head = body[:8].upper()
    return head.startswith("SELECT") or head.startswith("WITH")


class MySqlRunner:
    """最小只读 MySQL 访问器；pymysql 延迟导入，缺依赖时抛 RuntimeError。"""

    def __init__(self, host: str, port: int, user: str, password: str, database: str) -> None:
        self._host = host
        self._port = port
        self._user = user
        self._password = password
        self._database = database

    def query(self, sql: str, args: Tuple[Any, ...] = ()) -> List[Tuple[Any, ...]]:
        if not _is_read_only(sql):
            raise ValueError("只读访问器拒绝非 SELECT 语句: %s" % sql.strip().splitlines()[0][:60])
        try:
            import pymysql  # noqa: WPS433 - 运行期可选依赖
        except ImportError as exc:  # pragma: no cover - 环境相关
            raise RuntimeError("缺少 pymysql，请先安装后再直连观测") from exc
        conn = pymysql.connect(
            host=self._host,
            port=int(self._port),
            user=self._user,
            password=self._password,
            database=self._database,
            charset="utf8mb4",
            cursorclass=pymysql.cursors.Cursor,
            connect_timeout=5,
            read_timeout=30,
        )
        try:
            with conn.cursor() as cur:
                cur.execute(sql, args)
                return list(cur.fetchall())
        finally:
            conn.close()


def _to_float(value: Any) -> float:
    if value is None:
        return 0.0
    if isinstance(value, (int, float)):
        return float(value)
    text = str(value).strip()
    if not text:
        return 0.0
    return float(text)


def collect(runner: Runner) -> PortReport:
    rows = runner.query(SQL_PORT_SNAPSHOT)
    values: Dict[str, float] = {key: 0.0 for key in SNAPSHOT_KEYS}
    if rows:
        for index, key in enumerate(SNAPSHOT_KEYS):
            if index < len(rows[0]):
                values[key] = _to_float(rows[0][index])
    return PortReport(values=values)


def _fmt(value: float) -> str:
    return "%.2f" % value


def render(report: PortReport) -> str:
    lines: List[str] = []
    lines.append("== S2 待办四口口径登记 ==")
    for port in PORTS:
        lines.append("  [%s] %s  %s.%s WHERE %s  (%s)" % (
            port["code"], port["label"], port["table"], port["column"], port["predicate"], port["source"]))
    lines.append("  [LEDGER] %s  %s.%s WHERE %s  (%s)" % (
        LEDGER["label"], LEDGER["table"], LEDGER["column"], LEDGER["predicate"], LEDGER["source"]))
    lines.append("  行数口径同predicate、不同单位: %s" % ROW_COUNT_SOURCE)
    lines.append("  注意 bin_sta 字母跨表不同义：wm_in_qm_i N=待上架 / wm_om_qm_i 按 PRD N=待拣货、I=拣货中"
                 "（Java 首页实现与 PRD 相反，见 s2-open-signoffs.md B6）")

    if report.skipped_db:
        lines.append("")
        lines.append("[SKIP] 未连库，只输出登记表")
        return "\n".join(lines)

    lines.append("")
    lines.append("== dev 只读观测 ==")
    lines.append("  待收货           件数 %s  行数 %d" % (
        _fmt(report.values["awaiting_receipt_qty"]), int(report.values["awaiting_receipt_rows"])))
    lines.append("  待上架           件数 %s  行数 %d" % (
        _fmt(report.values["awaiting_up_qty"]), int(report.values["awaiting_up_rows"])))
    lines.append("  待拣货           件数 %s  行数 %d" % (
        _fmt(report.values["awaiting_picking_qty"]), int(report.values["awaiting_picking_rows"])))
    lines.append("  拣货中           件数 %s  行数 %d" % (
        _fmt(report.values["picking_qty"]), int(report.values["picking_rows"])))
    lines.append("  下架段(账本)      件数 %s  行数 %d" % (
        _fmt(report.ledger_qty), int(report.ledger_rows)))
    lines.append("  账本视图可见      件数 %s  行数 %d（经 md_bin 联接；被滤掉 %d 行）" % (
        _fmt(report.ledger_view_qty), int(report.ledger_view_rows), int(report.hidden_from_view)))
    lines.append("")
    lines.append("  首页(待拣货+拣货中) vs 账本: 件数差 %s  行数差 %d" % (
        _fmt(report.qty_gap), int(report.row_gap)))
    if report.diverged():
        lines.append("[DIVERGED] 两处对同一批行给出不同结果：件数口径混用 qm_ok_quat 与 base_goodscount，"
                     "或行集合本身不同。需业务确认以哪个为准。")
    else:
        lines.append("[OK] 件数与行数均一致（注意：件数一致只说明两列在当前数据下数值相同，"
                     "不证明单位相同）")
    return "\n".join(lines)


def _parse_args(argv: List[str]) -> argparse.Namespace:
    parser = argparse.ArgumentParser(description="S2 待办四口口径登记与只读观测")
    parser.add_argument("--host", default="192.168.89.128")
    parser.add_argument("--port", type=int, default=3306)
    parser.add_argument("--user", default="root")
    parser.add_argument("--password", default="123456")
    parser.add_argument("--database", default="zo_wms")
    parser.add_argument("--tolerance", type=float, default=TOLERANCE)
    parser.add_argument("--no-db", action="store_true", help="只打印登记表，不连库")
    return parser.parse_args(argv)


def run(runner: Runner, tolerance: float = TOLERANCE) -> Tuple[int, PortReport]:
    report = collect(runner)
    return (EXIT_OK if report.passed(tolerance) else EXIT_DIVERGED), report


def main(argv: List[str] | None = None) -> int:
    global REPO_ROOT  # 显式声明，避免「used prior to global declaration」
    args = _parse_args(sys.argv[1:] if argv is None else argv)
    if args.no_db:
        print(render(PortReport(values={}, skipped_db=True)))
        return EXIT_OK
    runner = MySqlRunner(args.host, args.port, args.user, args.password, args.database)
    try:
        code, report = run(runner, args.tolerance)
    except RuntimeError as exc:
        print("[DEPENDENCY] %s" % exc)
        return EXIT_DEPENDENCY
    except ValueError as exc:
        print("[GUARD] %s" % exc)
        return EXIT_DEPENDENCY
    except Exception as exc:  # noqa: BLE001 - 连不上就是连不上，不区分驱动异常类型
        print("[CONNECTION] 无法连接或查询失败: %s" % exc)
        return EXIT_CONNECTION
    print(render(report))
    return code


if __name__ == "__main__":
    sys.exit(main())
