"""A5 货值口径门禁：`md_goods.unit_cost_ref` 是否已具备可用于账本的条件（只读）。

用法：::

    python harness/tools/s1_a5_value_column_gate.py            # 默认连 192.168.89.128 的 zo_wms
    python harness/tools/s1_a5_value_column_gate.py --json
    python harness/tools/s1_a5_value_column_gate.py --min-fill 1.0

退出码：``0`` 达标 / ``2`` BLOCKED（列不存在或无数据，给不出结论）/ ``3`` 依赖缺失 / ``1`` 连接失败。

为什么单独做一个门禁：`channel_mapping_gate.py` 已覆盖 R4（`channel_code`），但
「货值」这一半没有工具。它不能只看列在不在——`unit_cost_ref` 即便建了列，只要存在空值，
账本就会把「无知价」当成 0 参与计算，这正是 M2 冻结口径里要避免的。
"""

from __future__ import annotations

import argparse
import json
import sys
from typing import Any, Iterable, Protocol, Sequence

sys.stdout.reconfigure(encoding="utf-8")

EXIT_OK = 0
EXIT_CONNECTION = 1
EXIT_BLOCKED = 2
EXIT_DEPENDENCY = 3
EXIT_FAIL = 4

TABLE = "md_goods"
COLUMN = "unit_cost_ref"
NUMERIC_PREFIXES = ("decimal", "numeric", "bigint", "int", "double", "float")

PASS = "PASS"
FAIL = "FAIL"
BLOCKED = "BLOCKED"


class Check(Protocol):
    @property
    def code(self) -> str: ...

    @property
    def state(self) -> str: ...

    @property
    def detail(self) -> str: ...


class Finding:
    def __init__(self, code: str, state: str, detail: str) -> None:
        self.code = code
        self.state = state
        self.detail = detail

    def __repr__(self) -> str:  # pragma: no cover - 调试用
        return f"Finding({self.code!r}, {self.state!r})"


def evaluate(
    *,
    column_type: str | None,
    total_rows: int,
    null_rows: int,
    min_fill: float = 1.0,
) -> list[Finding]:
    """把三份观测压成结论。纯函数，便于离线用例驱动。"""
    findings: list[Finding] = []

    if column_type is None:
        findings.append(
            Finding(
                "a5.column.present",
                BLOCKED,
                f"{TABLE}.{COLUMN} 仍不存在（A5 未闭环）：货值类计算只能吃 0/空，不得参与冻结与门槛判定",
            )
        )
        return findings

    findings.append(
        Finding("a5.column.present", PASS, f"{TABLE}.{COLUMN} 已存在，类型 {column_type}")
    )

    if not column_type.lower().startswith(NUMERIC_PREFIXES):
        findings.append(
            Finding(
                "a5.column.numeric",
                FAIL,
                f"{COLUMN} 类型是 {column_type}，货值必须可参与数值比较（建议 DECIMAL(18,6)）",
            )
        )
    else:
        findings.append(Finding("a5.column.numeric", PASS, f"{COLUMN} 为数值类型"))

    if total_rows <= 0:
        findings.append(
            Finding(
                "a5.data.denominator",
                BLOCKED,
                f"{TABLE} 当前 {total_rows} 行，非空率没有分母——不能据此宣称「已具备」",
            )
        )
        return findings

    filled = total_rows - null_rows
    ratio = filled / total_rows
    if ratio >= min_fill:
        findings.append(
            Finding("a5.data.fill", PASS, f"非空 {filled}/{total_rows}（{ratio:.2%}）")
        )
    else:
        findings.append(
            Finding(
                "a5.data.fill",
                FAIL,
                f"非空 {filled}/{total_rows}（{ratio:.2%}）低于门限 {min_fill:.0%}："
                "空值会被账本当 0 参与计算",
            )
        )
    return findings


def verdict(findings: Sequence[Finding]) -> str:
    if any(item.state == BLOCKED for item in findings):
        return BLOCKED
    if any(item.state == FAIL for item in findings):
        return FAIL
    return PASS


def exit_code(findings: Sequence[Finding]) -> int:
    state = verdict(findings)
    if state == PASS:
        return EXIT_OK
    if state == FAIL:
        return EXIT_FAIL
    return EXIT_BLOCKED


def render(findings: Sequence[Finding], *, as_json: bool) -> str:
    state = verdict(findings)
    if as_json:
        return json.dumps(
            {
                "verdict": state,
                "checks": [
                    {"code": item.code, "state": item.state, "detail": item.detail}
                    for item in findings
                ],
            },
            ensure_ascii=False,
        )
    lines = [f"A5 货值口径门禁（{TABLE}.{COLUMN}）"]
    for item in findings:
        lines.append(f"  [{item.state:<7}] {item.code}: {item.detail}")
    lines.append(f"结论: {state}")
    if state == BLOCKED:
        lines.append("BLOCKED = 给不出结论（列未落或无数据），不是达标。")
    elif state == FAIL:
        lines.append("FAIL = 列已落但数据不满足货值口径，账本仍不得引用它做判定。")
    return "\n".join(lines)


class Runner(Protocol):
    def column_type(self, table: str, column: str) -> str | None: ...

    def count_rows(self, table: str, column: str) -> tuple[int, int]: ...


class MySqlRunner:
    def __init__(self, host: str, port: int, user: str, password: str, database: str) -> None:
        self._conf = dict(
            host=host, port=port, user=user, password=password, database=database, charset="utf8mb4"
        )

    def _connect(self):
        import pymysql  # 延迟导入：没有驱动时应在 main 里报 EXIT_DEPENDENCY

        return pymysql.connect(**self._conf)

    def column_type(self, table: str, column: str) -> str | None:
        conn = self._connect()
        try:
            with conn.cursor() as cur:
                cur.execute(
                    "SELECT COLUMN_TYPE FROM information_schema.COLUMNS "
                    "WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME=%s AND COLUMN_NAME=%s",
                    (table, column),
                )
                row = cur.fetchone()
                return None if row is None else str(row[0])
        finally:
            conn.close()

    def count_rows(self, table: str, column: str) -> tuple[int, int]:
        conn = self._connect()
        try:
            with conn.cursor() as cur:
                cur.execute(f"SELECT COUNT(*) FROM `{table}`")
                total = int(cur.fetchone()[0] or 0)
                if total == 0:
                    return 0, 0
                cur.execute(
                    f"SELECT SUM(CASE WHEN `{column}` IS NULL THEN 1 ELSE 0 END) FROM `{table}`"
                )
                nulls = int(cur.fetchone()[0] or 0)
                return total, nulls
        finally:
            conn.close()


def run(runner: Runner, *, min_fill: float) -> int:
    try:
        column_type = runner.column_type(TABLE, COLUMN)
        if column_type is None:
            findings = evaluate(column_type=None, total_rows=0, null_rows=0, min_fill=min_fill)
        else:
            total, nulls = runner.count_rows(TABLE, COLUMN)
            findings = evaluate(
                column_type=column_type, total_rows=total, null_rows=nulls, min_fill=min_fill
            )
    except Exception as exc:  # noqa: BLE001 - 连接类错误统一归到 1
        print(f"连接/查询失败: {exc}", file=sys.stderr)
        return EXIT_CONNECTION
    print(render(findings, as_json=False))
    return exit_code(findings)


def main(argv: Iterable[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="A5 货值口径门禁（只读）")
    parser.add_argument("--host", default="192.168.89.128")
    parser.add_argument("--port", type=int, default=3306)
    parser.add_argument("--user", default="root")
    parser.add_argument("--password", default="123456")
    parser.add_argument("--database", default="zo_wms")
    parser.add_argument("--min-fill", type=float, default=1.0)
    parser.add_argument("--json", action="store_true")
    args = parser.parse_args(list(argv) if argv is not None else None)

    try:
        import pymysql  # noqa: F401
    except ModuleNotFoundError as exc:  # pragma: no cover - 环境缺少驱动
        print(f"缺少依赖: {exc}", file=sys.stderr)
        return EXIT_DEPENDENCY

    runner = MySqlRunner(args.host, args.port, args.user, args.password, args.database)
    return run(runner, min_fill=args.min_fill)


if __name__ == "__main__":
    raise SystemExit(main())
