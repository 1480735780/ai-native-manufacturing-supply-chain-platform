#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""渠道映射初版导入门禁（只读，M2 数据源整改第 4 条）。

把台账 `harness/plans/M2-data-source-remediation-tracking.md` §3 的四条验收 SQL
固化成可执行门禁：数据一旦装载，`exit code` 就是结论，不再靠人肉跑 SQL 解读。

判据（会签 Q5 两档，勿混用）：
- 初版导入准入（本工具判）：`UNMAPPED` ≤ 10%；人工抽样一致率 ≥ 95% 由抽检协议判，**本工具不判**；
- TBD-3 切硬预留（本工具不判）：200 单总准确率 ≥ 98%、高门槛识别率 ≥ 99%。

退出码：
    0 = PASS（全部检查通过）
    1 = FAIL（数据已装载，但存在不达标项，必须修数据后才能放行）
    2 = BLOCKED（缺表 / 未装载 / 缺上游列 R4 / 连不上 / 分母为 0，无法给出结论）

"无法给出结论"和"结论是不达标"必须分开：前者是等外部，后者是自己要改。

用法（仓库根 = zero-one-10wms/）：
    python harness/tools/channel_mapping_gate.py
    python harness/tools/channel_mapping_gate.py --warehouse W01 --json
    python harness/tools/channel_mapping_gate.py --require-high-gate   # 缺高门槛规则也判 FAIL

依赖：pymysql。
"""
from __future__ import annotations

import argparse
import json
import os
import sys
from dataclasses import dataclass, asdict
from typing import Protocol, Sequence

sys.stdout.reconfigure(encoding="utf-8")

PASS = "PASS"
WARN = "WARN"
FAIL = "FAIL"
BLOCKED = "BLOCKED"

# 缺驱动时报的不是「库有问题」，而是「这个解释器没装包」——两件事处置完全不同：
# 前者找 DBA，后者换解释器（init.sh 用 S1_GATES_PYTHON 指定）。
PYMYSQL_MISSING_HINT = (
    "当前解释器缺 pymysql：渠道映射无法判定（既不是 PASS 也不是 FAIL）。"
    "pip install pymysql，或用 S1_GATES_PYTHON=<带 pymysql 的解释器> 复跑"
    "（gate 解释器见 init.sh --s1-gates 首行）"
)

# 台账 §3 的四条验收 SQL，逐字保留语义（只把 :wh 换成参数占位符）。
SQL_TABLE_EXISTS = (
    "SELECT COUNT(*) FROM information_schema.TABLES "
    "WHERE TABLE_SCHEMA = %s AND TABLE_NAME = %s"
)
SQL_COLUMNS = (
    "SELECT COLUMN_NAME FROM information_schema.COLUMNS "
    "WHERE TABLE_SCHEMA = %s AND TABLE_NAME = %s"
)
SQL_MAPPING_COUNT = "SELECT COUNT(*) FROM s1_channel_mapping"
SQL_DUPLICATE_VERSIONS = """
SELECT priority, warehouse_code, match_key, COUNT(*)
FROM s1_channel_mapping
WHERE effective_to IS NULL OR effective_to > NOW(3)
GROUP BY priority, warehouse_code, match_key
HAVING COUNT(*) > 1
"""
SQL_HIGH_GATE = """
SELECT COUNT(*) FROM s1_channel_mapping
WHERE is_high_gate = 1 AND (effective_to IS NULL OR effective_to > NOW(3))
"""
SQL_P2_COVERAGE = """
SELECT COUNT(*) AS total,
       SUM(CASE WHEN m.channel_code IS NULL THEN 1 ELSE 0 END) AS unmapped
FROM (SELECT DISTINCT cus_code
      FROM wm_om_notice_h
      WHERE cus_code IS NOT NULL AND TRIM(cus_code) <> ''
        AND create_date >= DATE_SUB(NOW(), INTERVAL 30 DAY)) t
LEFT JOIN s1_channel_mapping m
       ON m.priority = 'P2'
      AND m.match_key = TRIM(t.cus_code)
      AND m.warehouse_code IN ('', %s)
      AND (m.effective_to IS NULL OR m.effective_to > NOW(3))
"""
SQL_P4_COVERAGE = """
SELECT COUNT(*) AS total,
       SUM(CASE WHEN m.channel_code IS NULL THEN 1 ELSE 0 END) AS unmapped
FROM (SELECT DISTINCT TRIM(warehouse_code) AS wh_code FROM s1_stock_lot_balance) t
LEFT JOIN s1_channel_mapping m
       ON m.priority = 'P4'
      AND m.match_key = t.wh_code
      AND m.warehouse_code IN ('', %s)
      AND (m.effective_to IS NULL OR m.effective_to > NOW(3))
"""

REQUIRED_COLUMNS = (
    "priority",
    "warehouse_code",
    "match_key",
    "channel_code",
    "is_high_gate",
    "effective_from",
    "effective_to",
)

DEFAULT_UNMAPPED_MAX_PCT = 10.0


class Runner(Protocol):
    """最小只读执行面：单测用假实现顶替，不连库。"""

    def query(self, sql: str, args: Sequence[object] = ()) -> list[tuple]: ...


@dataclass
class Check:
    id: str
    level: str
    detail: str

    def line(self) -> str:
        return f"[{self.level:<7}] {self.id:<22} {self.detail}"


def pct(part: float, total: float) -> float:
    if total <= 0:
        return 0.0
    return round(part * 100.0 / total, 2)


def to_int(value: object) -> int:
    if value is None:
        return 0
    try:
        return int(value)
    except (TypeError, ValueError):
        return 0


def _scalar(runner: Runner, sql: str, args: Sequence[object] = ()) -> int:
    rows = runner.query(sql, args)
    if not rows:
        return 0
    return to_int(rows[0][0])


def _coverage(runner: Runner, sql: str, warehouse: str) -> tuple[int, int]:
    rows = runner.query(sql, (warehouse,))
    if not rows:
        return 0, 0
    total = to_int(rows[0][0])
    unmapped = to_int(rows[0][1])
    return total, unmapped


def evaluate(
    runner: Runner,
    schema: str = "zo_wms",
    warehouse: str = "",
    unmapped_max_pct: float = DEFAULT_UNMAPPED_MAX_PCT,
    require_high_gate: bool = False,
) -> list[Check]:
    """纯判定逻辑：只依赖 runner，不依赖 MySQL 连接本身（便于单测）。"""
    checks: list[Check] = []

    # 1. 表存在
    if _scalar(runner, SQL_TABLE_EXISTS, (schema, "s1_channel_mapping")) <= 0:
        checks.append(Check("table.s1_channel_mapping", BLOCKED,
                            f"{schema}.s1_channel_mapping 不存在，先执行 "
                            "documents/02、项目需求/数据库/migrate_s1_channel_mapping.sql"))
        return checks
    checks.append(Check("table.s1_channel_mapping", PASS, f"{schema}.s1_channel_mapping 存在"))

    # 2. 必需列
    present = {str(row[0]) for row in runner.query(SQL_COLUMNS, (schema, "s1_channel_mapping")) if row}
    missing = [c for c in REQUIRED_COLUMNS if c not in present]
    if missing:
        checks.append(Check("columns.required", BLOCKED, "缺列：" + ", ".join(missing)))
        return checks
    checks.append(Check("columns.required", PASS, f"{len(REQUIRED_COLUMNS)} 列齐全"))

    # 3. 是否已装载（空表时后面所有比例都没有分母，直接停）
    loaded = _scalar(runner, SQL_MAPPING_COUNT)
    if loaded <= 0:
        checks.append(Check("mapping.loaded", BLOCKED,
                            "表为 0 行：规则集还没装载，四条覆盖率判据全部无分母；"
                            "先回收 harness/plans/M2-outbound-01-channel-mapping-rulesheet.md 并导入"))
        return checks
    checks.append(Check("mapping.loaded", PASS, f"{loaded} 条生效或历史规则"))

    # 4. R4：上游 channel_code 是否为 P1 轨提供了列
    upstream = {str(row[0]) for row in runner.query(SQL_COLUMNS, (schema, "wm_om_notice_h")) if row}
    if "channel_code" in upstream:
        checks.append(Check("upstream.r4.channel_code", PASS, "wm_om_notice_h.channel_code 已存在，P1 轨可用"))
    else:
        checks.append(Check("upstream.r4.channel_code", BLOCKED,
                            "wm_om_notice_h.channel_code 仍不存在（R4 未闭环）：P1 轨永不命中，"
                            "渠道只能落到 P2~P5；此状态下不得切硬预留"))

    # 5. 换版重复规则（唯一键挡了同 priority+warehouse+match_key 的同版本，换版会并存两行）
    dupes = runner.query(SQL_DUPLICATE_VERSIONS)
    if dupes:
        detail = "; ".join(
            f"{row[0]}/{row[1] or '<global>'}/{row[2]} ×{to_int(row[3])}" for row in dupes[:5]
        )
        more = "" if len(dupes) <= 5 else f"（共 {len(dupes)} 组，只列前 5 组）"
        checks.append(Check("rules.duplicate_versions", FAIL, "同一键有多个生效版本：" + detail + more))
    else:
        checks.append(Check("rules.duplicate_versions", PASS, "无重复生效版本"))

    # 6. 高门槛清单
    high_gate = _scalar(runner, SQL_HIGH_GATE)
    if high_gate <= 0:
        checks.append(Check("rules.high_gate", FAIL if require_high_gate else WARN,
                            "高门槛规则为 0：I-5「高门槛预留不得来自 UNKNOWN」无人可验"
                            "（初版导入可放行，切硬预留前必须补齐）"))
    else:
        checks.append(Check("rules.high_gate", PASS, f"{high_gate} 条高门槛规则"))

    # 7. P2 客户轨覆盖率
    total, unmapped = _coverage(runner, SQL_P2_COVERAGE, warehouse)
    if total <= 0:
        checks.append(Check("coverage.p2_owner", BLOCKED,
                            "分母为 0：上游近 30 天没有带 cus_code 的入库通知单，P2 覆盖率不可计算"))
    else:
        value = pct(unmapped, total)
        level = PASS if value <= unmapped_max_pct else FAIL
        checks.append(Check("coverage.p2_owner", level,
                            f"UNMAPPED {unmapped}/{total} = {value}%（上限 {unmapped_max_pct}%）"))

    # 8. P4 仓库轨覆盖率
    total4, unmapped4 = _coverage(runner, SQL_P4_COVERAGE, warehouse)
    if total4 <= 0:
        checks.append(Check("coverage.p4_warehouse", BLOCKED,
                            "分母为 0：s1_stock_lot_balance 还没有仓库行（账本未上线时该轨不可验）"))
    else:
        value4 = pct(unmapped4, total4)
        level4 = PASS if value4 <= unmapped_max_pct else FAIL
        checks.append(Check("coverage.p4_warehouse", level4,
                            f"UNMAPPED {unmapped4}/{total4} = {value4}%（上限 {unmapped_max_pct}%）"))

    return checks


def exit_code(checks: Sequence[Check]) -> int:
    if any(c.level == FAIL for c in checks):
        return 1
    if any(c.level == BLOCKED for c in checks):
        return 2
    return 0


def verdict(checks: Sequence[Check]) -> str:
    code = exit_code(checks)
    return {0: "PASS", 1: "FAIL", 2: "BLOCKED"}[code]


class PymysqlRunner:
    def __init__(self, conn) -> None:  # noqa: ANN001 - pymysql connection
        self._conn = conn

    def query(self, sql: str, args: Sequence[object] = ()) -> list[tuple]:
        with self._conn.cursor() as cur:
            cur.execute(sql, tuple(args))
            return list(cur.fetchall())


def build_parser() -> argparse.ArgumentParser:
    ap = argparse.ArgumentParser(description="渠道映射初版导入门禁（只读）")
    ap.add_argument("--host", default=os.environ.get("WMS_GATE_DB_HOST", "192.168.89.128"))
    ap.add_argument("--port", type=int, default=int(os.environ.get("WMS_GATE_DB_PORT", "3306")))
    ap.add_argument("--user", default=os.environ.get("WMS_GATE_DB_USER", "root"))
    ap.add_argument("--password", default=os.environ.get("WMS_GATE_DB_PASSWORD", "123456"))
    ap.add_argument("--schema", default=os.environ.get("WMS_GATE_DB_NAME", "zo_wms"))
    ap.add_argument("--warehouse", default="", help="目标仓库；全局规则用空串")
    ap.add_argument("--unmapped-max-pct", type=float, default=DEFAULT_UNMAPPED_MAX_PCT)
    ap.add_argument("--require-high-gate", action="store_true",
                    help="缺高门槛规则时判 FAIL（切硬预留前的严格模式）")
    ap.add_argument("--json", action="store_true", help="输出 JSON，便于 CI 解析")
    return ap


def emit_blocked(args, reason: str) -> int:
    """前置条件不满足时的统一出口。

    以前这两条路径只往 stderr 打一行中文就返回 2 —— ``--json`` 模式下 stdout 是空的，
    汇总器（``harness/tools/s1_gates.py``）只能判成「退出码正常但没有可解析的 JSON」= 崩溃。
    但 BLOCKED 本身就是一种结论（缺表/连不上库），它必须能被机器读到。
    """
    print(f"[BLOCKED] {reason}", file=sys.stderr)
    if args.json:
        print(json.dumps(
            {"verdict": "BLOCKED", "exit_code": 2, "checks": [], "reason": reason},
            ensure_ascii=False, indent=2))
    return 2


def main(argv: Sequence[str] | None = None) -> int:
    args = build_parser().parse_args(argv)

    try:
        import pymysql
    except ImportError:
        return emit_blocked(args, PYMYSQL_MISSING_HINT)

    try:
        conn = pymysql.connect(
            host=args.host,
            port=args.port,
            user=args.user,
            password=args.password,
            database=args.schema,
            charset="utf8mb4",
            cursorclass=pymysql.cursors.Cursor,
            connect_timeout=8,
        )
    except Exception as exc:  # noqa: BLE001 - 连不上就是 BLOCKED，不静默
        return emit_blocked(args, f"连不上 MySQL {args.host}:{args.port}/{args.schema}：{exc}")

    try:
        checks = evaluate(
            PymysqlRunner(conn),
            schema=args.schema,
            warehouse=args.warehouse,
            unmapped_max_pct=args.unmapped_max_pct,
            require_high_gate=args.require_high_gate,
        )
    finally:
        conn.close()

    if args.json:
        print(json.dumps(
            {"verdict": verdict(checks), "exit_code": exit_code(checks),
             "checks": [asdict(c) for c in checks]},
            ensure_ascii=False, indent=2))
        return exit_code(checks)

    print(f"渠道映射初版导入门禁（{args.schema}，仓库 {args.warehouse or '<全局>'}）\n")
    for c in checks:
        print(c.line())
    print(f"\n结论: {verdict(checks)}（exit={exit_code(checks)}）")
    if exit_code(checks) == 2:
        print("BLOCKED = 无法给出结论（缺表/未装载/缺上游列/无分母），不是达标。")
    return exit_code(checks)


if __name__ == "__main__":
    raise SystemExit(main())
