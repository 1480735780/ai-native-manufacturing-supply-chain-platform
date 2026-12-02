"""单位换算一致性诊断（只读，不写库、不冻结任何东西）。

背景
----
`S1ReconcileService` 的对账 2 用 `goods_qua × chl_shl == base_goodscount` 判定「C++ 旁路只改
了 `goods_qua` 漏改 `base_goodscount`」。这条公式在 `chl_shl` 与 `goods_qua` 的实际口径不一致时
会产出**成批的误报**，而 `applyDriftControl` 目前把「有修复单」等同于「要冻结」——误报会直接
把仓库冻住，账本停止写入。

2026-12-02 在 dev 库（`zo_wms@192.168.89.128`）实测：`wv_stock` 里 `RL001` 的 4 行
`goods_qua == base_goodscount`（150/60/40/90），而 `md_goods.chl_shl='50'`，于是 4 行全部
被判定为不一致。这 4 行到底是「数据本身不一致」还是「chl_shl 不是这几行的换算系数」，
本工具不下结论——它只把证据摊开，供会签判断。

用法
----
    python harness/tools/reconcile_unit_probe.py                  # 默认 dev 库
    python harness/tools/reconcile_unit_probe.py --json           # 机器可读
    python harness/tools/reconcile_unit_probe.py --limit 20

退出码：0 = 抓到数据（无论有没有疑似误报）；1 = 连不上库或查询失败。
"""

from __future__ import annotations

import argparse
import json
import sys
from dataclasses import dataclass, field
from typing import Any, Iterable, Sequence

DEFAULT_HOST = "192.168.89.128"
DEFAULT_PORT = 3306
DEFAULT_USER = "root"
DEFAULT_PASSWORD = "123456"
DEFAULT_SCHEMA = "zo_wms"

# 只读、且与 S1ReconcileMapper.selectUnitMismatchRows 的判定口径同源：
# 差异仅在「多带出 goods_qua / base_goodscount / chl_shl 三个原始字符串」便于人工判断。
SQL_PROBE = """
SELECT v.goods_id            AS goodsId,
       v.ku_wei_bian_ma      AS locationCode,
       v.bin_id              AS palletId,
       v.goods_qua           AS goodsQua,
       v.base_goodscount     AS baseGoodscount,
       g.chl_shl             AS chlShl,
       v.base_unit           AS baseUnit
FROM wv_stock v
LEFT JOIN md_goods g ON g.shp_bian_ma = v.goods_id
WHERE v.goods_qua IS NOT NULL AND v.base_goodscount IS NOT NULL
  AND v.goods_qua * IFNULL(g.chl_shl, 1) <> v.base_goodscount
ORDER BY v.goods_id
LIMIT %s
"""

# 「疑似口径误报」：数量与基本单位数量相等，但换算率不为 1。
# 这种行按公式必然判为不一致，可是从数据形状看它们更像「本来就已经是基本单位」。
SQL_SUSPECT = """
SELECT COUNT(*)
FROM wv_stock v
LEFT JOIN md_goods g ON g.shp_bian_ma = v.goods_id
WHERE v.goods_qua IS NOT NULL AND v.base_goodscount IS NOT NULL
  AND v.goods_qua * IFNULL(g.chl_shl, 1) <> v.base_goodscount
  AND TRIM(v.goods_qua) = TRIM(v.base_goodscount)
  AND IFNULL(g.chl_shl, 1) <> '1'
"""


@dataclass
class Row:
    goods_id: str
    location_code: str
    pallet_id: str
    goods_qua: str
    base_goodscount: str
    chl_shl: str
    base_unit: str

    def as_dict(self) -> dict[str, Any]:
        return {
            "goodsId": self.goods_id,
            "locationCode": self.location_code,
            "palletId": self.pallet_id,
            "goodsQua": self.goods_qua,
            "baseGoodscount": self.base_goodscount,
            "chlShl": self.chl_shl,
            "baseUnit": self.base_unit,
        }


@dataclass
class ProbeReport:
    mismatch_rows: list[Row] = field(default_factory=list)
    mismatch_total: int = 0
    suspect_total: int = 0
    reason: str = ""

    @property
    def suspect_ratio(self) -> float:
        if self.mismatch_total <= 0:
            return 0.0
        return round(self.suspect_total / self.mismatch_total, 4)

    def as_dict(self) -> dict[str, Any]:
        return {
            "mismatchTotal": self.mismatch_total,
            "suspectTotal": self.suspect_total,
            "suspectRatio": self.suspect_ratio,
            "reason": self.reason,
            "rows": [row.as_dict() for row in self.mismatch_rows],
        }


def _row_from(raw: Sequence[Any]) -> Row:
    padded = list(raw) + [None] * (7 - len(raw))
    return Row(
        goods_id=str(padded[0] if padded[0] is not None else ""),
        location_code=str(padded[1] if padded[1] is not None else ""),
        pallet_id=str(padded[2] if padded[2] is not None else ""),
        goods_qua=str(padded[3] if padded[3] is not None else ""),
        base_goodscount=str(padded[4] if padded[4] is not None else ""),
        chl_shl=str(padded[5] if padded[5] is not None else ""),
        base_unit=str(padded[6] if padded[6] is not None else ""),
    )


def evaluate(runner, *, limit: int = 20) -> ProbeReport:
    """runner(sql, params) -> list[tuple]；纯判定，便于在单测里用假 runner 顶替。"""
    report = ProbeReport()
    rows = runner(SQL_PROBE, (limit,))
    report.mismatch_rows = [_row_from(raw) for raw in rows]
    counted = runner(
        "SELECT COUNT(*) FROM wv_stock v LEFT JOIN md_goods g ON g.shp_bian_ma = v.goods_id "
        "WHERE v.goods_qua IS NOT NULL AND v.base_goodscount IS NOT NULL "
        "AND v.goods_qua * IFNULL(g.chl_shl, 1) <> v.base_goodscount",
        (),
    )
    report.mismatch_total = int(counted[0][0]) if counted else 0
    suspect = runner(SQL_SUSPECT, ())
    report.suspect_total = int(suspect[0][0]) if suspect else 0
    if report.mismatch_total == 0:
        report.reason = "当前没有不一致行"
    elif report.suspect_total == 0:
        report.reason = "不一致行都不属于「数量与基本单位数量相等但换算率不为 1」的形状"
    else:
        report.reason = (
            "存在疑似口径误报：这些行 goods_qua 与 base_goodscount 相等，"
            "按公式却因 chl_shl≠1 被判为不一致；当前对账会为它们生成修复单并触发冻结"
        )
    return report


def render(report: ProbeReport) -> str:
    lines = [
        f"不一致行总数: {report.mismatch_total}",
        f"疑似口径误报: {report.suspect_total}（占比 {report.suspect_ratio:.2%}）",
        f"结论: {report.reason}",
    ]
    if report.mismatch_rows:
        lines.append("样例（最多 20 行）:")
        for row in report.mismatch_rows:
            lines.append(
                f"  - {row.goods_id} @ {row.location_code}/{row.pallet_id}: "
                f"数量 {row.goods_qua} × 换算 {row.chl_shl} vs 基本单位 {row.base_goodscount} {row.base_unit}"
            )
    return "\n".join(lines)


class PymysqlRunner:
    def __init__(self, connection) -> None:
        self._conn = connection

    def __call__(self, sql: str, params: Iterable[Any]) -> list[tuple]:
        with self._conn.cursor() as cursor:
            cursor.execute(sql, tuple(params))
            return list(cursor.fetchall())


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="单位换算一致性诊断（只读）")
    parser.add_argument("--host", default=DEFAULT_HOST)
    parser.add_argument("--port", type=int, default=DEFAULT_PORT)
    parser.add_argument("--user", default=DEFAULT_USER)
    parser.add_argument("--password", default=DEFAULT_PASSWORD)
    parser.add_argument("--schema", default=DEFAULT_SCHEMA)
    parser.add_argument("--limit", type=int, default=20)
    parser.add_argument("--json", action="store_true")
    args = parser.parse_args(argv)

    try:
        import pymysql
    except ImportError:
        print("需要 pymysql：请用 D:\\DownloadPackage\\environment\\python.exe 运行", file=sys.stderr)
        return 1

    try:
        conn = pymysql.connect(
            host=args.host,
            port=args.port,
            user=args.user,
            password=args.password,
            database=args.schema,
            charset="utf8mb4",
            connect_timeout=8,
        )
    except Exception as exc:  # noqa: BLE001 - 连不上就直说
        print(f"连接失败: {type(exc).__name__}: {exc}", file=sys.stderr)
        return 1

    try:
        report = evaluate(PymysqlRunner(conn), limit=max(1, args.limit))
    except Exception as exc:  # noqa: BLE001
        print(f"查询失败: {type(exc).__name__}: {exc}", file=sys.stderr)
        return 1
    finally:
        conn.close()

    if args.json:
        print(json.dumps(report.as_dict(), ensure_ascii=False, indent=2))
    else:
        print(render(report))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
