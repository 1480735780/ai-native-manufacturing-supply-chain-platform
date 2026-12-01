"""影子观察窗口覆盖检查（M2 退出证据）。

M2 从「影子」切「硬预留」之前要 `s1.m3.shadow-days >= 7` 且连续、可用、非降级。
每天 22:00 的定时任务往 `harness/data/shadow-observations/` 落一个日期文件，
索引 `index.json` 记录 sha256 / usable / degraded / shadowStatus。

问题在于：**没人算这几个数字**。索引里只有一串文件，谁也没回答过
「到现在攒够 7 天了吗、中间断过没有、有没有一天是降级跑的、抽样够不够」。

这个工具就回答这四个问题，并且：
- 校验每个文件 sha256 是否与索引一致（数据被改过、被截断都会算出来）；
- 窗口以**索引里最新的一天**为终点往回数 7 天（不是「今天」，
  否则每天 22:00 之前跑必然缺一天，门禁会永远红）；
- 额外报告「最新一天距今几天」，用来发现定时任务已经停了。

退出码：0 通过；1 窗口不完整或断档；2 有文件不可用/校验失败；3 有日期抽样不足。
"""

from __future__ import annotations

import argparse
import datetime as dt
import hashlib
import json
import sys
from dataclasses import dataclass, field
from pathlib import Path

WINDOW_DAYS = 7
STATUS_INSUFFICIENT = "INSUFFICIENT"

EXIT_OK = 0
EXIT_INCOMPLETE = 1
EXIT_UNUSABLE = 2
EXIT_INSUFFICIENT = 3


def parse_date(text: str) -> dt.date | None:
    """索引里的日期是 `YYYY-MM-DD`；解析不了返回 None（不抛，交给调用方记成坏行）。"""

    try:
        return dt.date.fromisoformat(str(text).strip())
    except (TypeError, ValueError):
        return None


def sha256_of(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as handle:
        for chunk in iter(lambda: handle.read(65536), b""):
            digest.update(chunk)
    return digest.hexdigest()


@dataclass
class DayFact:
    date: dt.date
    file: str
    usable: bool
    degraded: bool
    shadow_status: str
    sha_ok: bool
    exists: bool

    @property
    def is_sufficient(self) -> bool:
        return self.shadow_status.strip().upper() != STATUS_INSUFFICIENT

    @property
    def is_problem(self) -> bool:
        return (not self.exists) or (not self.usable) or (not self.sha_ok)


@dataclass
class WindowReport:
    window_start: dt.date | None
    window_end: dt.date | None
    required_days: int
    days: list[DayFact] = field(default_factory=list)
    missing_dates: list[dt.date] = field(default_factory=list)
    bad_rows: list[str] = field(default_factory=list)
    latest_age_days: int | None = None

    @property
    def observed_dates(self) -> list[dt.date]:
        return [day.date for day in self.days]

    @property
    def unusable_days(self) -> list[DayFact]:
        return [day for day in self.days if day.is_problem]

    @property
    def insufficient_days(self) -> list[DayFact]:
        return [day for day in self.days if day.is_sufficient is False]

    @property
    def degraded_days(self) -> list[DayFact]:
        return [day for day in self.days if day.degraded]

    @property
    def complete(self) -> bool:
        return self.window_end is not None and not self.missing_dates

    @property
    def exit_code(self) -> int:
        if self.window_end is None or self.missing_dates:
            # 窗口没凑满时，"某天抽样不足"是次要结论：先说清楚缺了哪几天。
            return EXIT_INCOMPLETE
        if self.unusable_days:
            return EXIT_UNUSABLE
        if self.insufficient_days:
            return EXIT_INSUFFICIENT
        return EXIT_OK

    def verdict(self) -> str:
        code = self.exit_code
        if code == EXIT_OK:
            return f"OK —— 连续 {self.required_days} 天、全部可用、抽样均达标"
        if code == EXIT_UNUSABLE:
            names = ", ".join(day.date.isoformat() for day in self.unusable_days)
            return f"UNUSABLE —— 这些日期的文件缺失/不可用/校验失败：{names}"
        if code == EXIT_INSUFFICIENT:
            names = ", ".join(day.date.isoformat() for day in self.insufficient_days)
            return f"INSUFFICIENT —— 抽样不足（约束未满足）的日期：{names}"
        return (
            f"INCOMPLETE —— 窗口 {self.window_start}~{self.window_end} 缺 "
            f"{len(self.missing_dates)} 天：{', '.join(d.isoformat() for d in self.missing_dates)}"
        )

    def as_dict(self) -> dict:
        return {
            "windowStart": self.window_start.isoformat() if self.window_start else None,
            "windowEnd": self.window_end.isoformat() if self.window_end else None,
            "requiredDays": self.required_days,
            "observedDates": [d.isoformat() for d in self.observed_dates],
            "missingDates": [d.isoformat() for d in self.missing_dates],
            "badRows": self.bad_rows,
            "latestAgeDays": self.latest_age_days,
            "days": [
                {
                    "date": day.date.isoformat(),
                    "file": day.file,
                    "exists": day.exists,
                    "shaOk": day.sha_ok,
                    "usable": day.usable,
                    "degraded": day.degraded,
                    "shadowStatus": day.shadow_status,
                }
                for day in self.days
            ],
            "exitCode": self.exit_code,
            "verdict": self.verdict(),
        }


def evaluate(
    index: dict,
    base_dir: Path,
    *,
    required_days: int = WINDOW_DAYS,
    today: dt.date | None = None,
) -> WindowReport:
    """纯判定：索引 + 目录 → 窗口报告（读写都走传入的参数，便于单测）。"""

    report = WindowReport(window_start=None, window_end=None, required_days=required_days)
    rows = index.get("files") if isinstance(index, dict) else None
    if not isinstance(rows, list):
        report.bad_rows.append("索引缺少 files 数组")
        return report

    facts: list[DayFact] = []
    for position, row in enumerate(rows):
        if not isinstance(row, dict):
            report.bad_rows.append(f"第 {position} 行不是对象")
            continue
        day = parse_date(row.get("date"))
        if day is None:
            report.bad_rows.append(f"第 {position} 行日期不合法：{row.get('date')!r}")
            continue
        name = str(row.get("file") or f"{day.isoformat()}.json")
        path = base_dir / name
        exists = path.is_file()
        sha_ok = False
        if exists:
            expected = str(row.get("sha256") or "").strip().lower()
            sha_ok = bool(expected) and sha256_of(path) == expected
        facts.append(
            DayFact(
                date=day,
                file=name,
                usable=bool(row.get("usable", False)),
                degraded=bool(row.get("degraded", False)),
                shadow_status=str(row.get("shadowStatus") or ""),
                sha_ok=sha_ok,
                exists=exists,
            )
        )

    if not facts:
        return report

    # 同一天出现两次：后一条覆盖前一条，并记一行坏数据（重复会让"连续 7 天"变成假象）。
    by_date: dict[dt.date, DayFact] = {}
    for fact in facts:
        if fact.date in by_date:
            report.bad_rows.append(f"日期重复：{fact.date.isoformat()}")
        by_date[fact.date] = fact

    window_end = max(by_date)
    window_start = window_end - dt.timedelta(days=required_days - 1)
    report.window_start = window_start
    report.window_end = window_end
    report.days = [by_date[day] for day in sorted(by_date) if day >= window_start]
    report.missing_dates = [
        window_start + dt.timedelta(days=offset)
        for offset in range(required_days)
        if window_start + dt.timedelta(days=offset) not in by_date
    ]
    if today is not None:
        report.latest_age_days = (today - window_end).days
    return report


def load_index(path: Path) -> dict:
    with path.open("r", encoding="utf-8") as handle:
        return json.load(handle)


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="检查 S1 影子观察窗口是否满足连续 7 天要求")
    parser.add_argument(
        "--index",
        default="harness/data/shadow-observations/index.json",
        help="shadow-observations/index.json 路径",
    )
    parser.add_argument("--window-days", type=int, default=WINDOW_DAYS)
    parser.add_argument("--today", help="覆盖「今天」（YYYY-MM-DD），用于复算历史窗口")
    parser.add_argument("--json", action="store_true", help="输出机器可读 JSON")
    args = parser.parse_args(argv)

    index_path = Path(args.index)
    if not index_path.is_file():
        print(f"[FAIL] 找不到索引：{index_path}", file=sys.stderr)
        return EXIT_INCOMPLETE

    today = parse_date(args.today) if args.today else dt.date.today()
    report = evaluate(
        load_index(index_path),
        index_path.parent,
        required_days=args.window_days,
        today=today,
    )

    if args.json:
        print(json.dumps(report.as_dict(), ensure_ascii=False, indent=2))
    else:
        print(f"窗口: {report.window_start} ~ {report.window_end}（要求连续 {report.required_days} 天）")
        print(f"已观察: {', '.join(d.isoformat() for d in report.observed_dates) or '无'}")
        if report.latest_age_days is not None:
            print(f"最新一天距今: {report.latest_age_days} 天")
        for row in report.bad_rows:
            print(f"[坏行] {row}")
        print(f"结论: {report.verdict()}")
    return report.exit_code


if __name__ == "__main__":  # pragma: no cover
    raise SystemExit(main())
