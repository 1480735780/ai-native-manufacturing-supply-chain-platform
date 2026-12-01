"""`harness/tools/shadow_coverage.py` 的单测。

工具回答的是 M2 退出证据里的一个问题：影子观察**连续 7 天**了吗、中间断过没有、
有没有一天是降级或抽样不足的、定时任务是不是已经停了。
这里逐条把四种结论（0 通过 / 1 不完整 / 2 不可用 / 3 抽样不足）钉住。
"""

from __future__ import annotations

import datetime as dt
import hashlib
import importlib.util
import json
import sys
import tempfile
import unittest
from pathlib import Path

TOOL_PATH = Path(__file__).resolve().parents[1] / "shadow_coverage.py"
SPEC = importlib.util.spec_from_file_location("shadow_coverage", TOOL_PATH)
assert SPEC and SPEC.loader
tool = importlib.util.module_from_spec(SPEC)
sys.modules["shadow_coverage"] = tool
SPEC.loader.exec_module(tool)

REPO_ROOT = Path(__file__).resolve().parents[3]


def _sha(text: str) -> str:
    return hashlib.sha256(text.encode("utf-8")).hexdigest()


class ShadowFixture:
    """在临时目录里铺一套 index.json + 日期文件。"""

    def __init__(self, days: list[str], *, status: str = "SUFFICIENT", usable: bool = True,
                 degraded: bool = False, skip_files: tuple[str, ...] = ()) -> None:
        self._tmp = tempfile.TemporaryDirectory()
        self.dir = Path(self._tmp.name)
        rows = []
        for day in days:
            body = json.dumps({"date": day, "shadowStatus": status})
            if day not in skip_files:
                (self.dir / f"{day}.json").write_text(body, encoding="utf-8")
            rows.append(
                {
                    "date": day,
                    "file": f"{day}.json",
                    "sha256": _sha(body),
                    "usable": usable,
                    "degraded": degraded,
                    "shadowStatus": status,
                }
            )
        self.index = {"files": rows, "updatedAt": f"{days[-1]}T22:00:00+08:00" if days else None}

    def write_index(self, rows: list[dict] | None = None) -> Path:
        path = self.dir / "index.json"
        path.write_text(
            json.dumps({"files": rows if rows is not None else self.index["files"]}, ensure_ascii=False),
            encoding="utf-8",
        )
        return path

    def report(self, **kwargs):
        return tool.evaluate(self.index, self.dir, **kwargs)

    def close(self) -> None:
        self._tmp.cleanup()


SEVEN = [f"2026-11-{day:02d}" for day in range(24, 31)]  # 11-24 ~ 11-30


class ParseDateTest(unittest.TestCase):
    def test_parses_iso_date(self) -> None:
        self.assertEqual(tool.parse_date("2026-11-30"), dt.date(2026, 11, 30))

    def test_rejects_garbage(self) -> None:
        for value in ("", None, "2026-13-01", "30/11/2026", "2026-11"):
            self.assertIsNone(tool.parse_date(value), value)

    def test_accepts_compact_iso_form(self) -> None:
        """Python 3.11+ 的 `fromisoformat` 接受紧凑写法 `20261130`，这里显式钉住。"""

        self.assertEqual(tool.parse_date(20261130), dt.date(2026, 11, 30))


class WindowTest(unittest.TestCase):
    def setUp(self) -> None:
        self.fixture = None

    def tearDown(self) -> None:
        if self.fixture is not None:
            self.fixture.close()

    def test_seven_consecutive_good_days_pass(self) -> None:
        self.fixture = ShadowFixture(SEVEN)
        report = self.fixture.report()
        self.assertEqual(report.exit_code, tool.EXIT_OK)
        self.assertTrue(report.complete)
        self.assertEqual(report.missing_dates, [])
        self.assertIn("OK", report.verdict())

    def test_gap_in_the_middle_is_incomplete(self) -> None:
        days = SEVEN[:3] + SEVEN[4:]  # 缺 11-27
        self.fixture = ShadowFixture(days)
        report = self.fixture.report()
        self.assertEqual(report.exit_code, tool.EXIT_INCOMPLETE)
        self.assertEqual([d.isoformat() for d in report.missing_dates], ["2026-11-27"])
        self.assertIn("2026-11-27", report.verdict())

    def test_six_days_is_incomplete(self) -> None:
        self.fixture = ShadowFixture(SEVEN[1:])
        report = self.fixture.report()
        self.assertEqual(report.exit_code, tool.EXIT_INCOMPLETE)
        self.assertEqual([d.isoformat() for d in report.missing_dates], ["2026-11-24"])

    def test_window_ends_at_latest_observation_not_today(self) -> None:
        """窗口终点取索引里最新的一天：否则每天 22:00 之前跑必然缺一天。"""

        self.fixture = ShadowFixture(SEVEN)
        report = self.fixture.report(today=dt.date(2026, 12, 2))
        self.assertEqual(report.window_end, dt.date(2026, 11, 30))
        self.assertEqual(report.window_start, dt.date(2026, 11, 24))
        self.assertEqual(report.latest_age_days, 2)
        self.assertEqual(report.exit_code, tool.EXIT_OK)

    def test_stale_feed_is_reported_but_window_still_evaluated(self) -> None:
        self.fixture = ShadowFixture(SEVEN)
        report = self.fixture.report(today=dt.date(2026, 12, 31))
        self.assertEqual(report.latest_age_days, 31)
        self.assertIn("latestAgeDays", report.as_dict())

    def test_empty_index_is_incomplete(self) -> None:
        self.fixture = ShadowFixture([])
        report = self.fixture.report()
        self.assertEqual(report.exit_code, tool.EXIT_INCOMPLETE)
        self.assertIsNone(report.window_end)


class IntegrityTest(unittest.TestCase):
    def tearDown(self) -> None:
        if getattr(self, "fixture", None) is not None:
            self.fixture.close()

    def test_hash_mismatch_is_unusable(self) -> None:
        self.fixture = ShadowFixture(SEVEN)
        self.fixture.index["files"][0]["sha256"] = "0" * 64
        report = self.fixture.report()
        self.assertEqual(report.exit_code, tool.EXIT_UNUSABLE)
        self.assertEqual([d.date.isoformat() for d in report.unusable_days], ["2026-11-24"])

    def test_usable_false_is_unusable(self) -> None:
        self.fixture = ShadowFixture(SEVEN, usable=False)
        report = self.fixture.report()
        self.assertEqual(report.exit_code, tool.EXIT_UNUSABLE)
        self.assertEqual(len(report.unusable_days), 7)

    def test_missing_file_is_unusable(self) -> None:
        self.fixture = ShadowFixture(SEVEN, skip_files=("2026-11-28",))
        report = self.fixture.report()
        self.assertEqual(report.exit_code, tool.EXIT_UNUSABLE)
        missing = [d for d in report.unusable_days if not d.exists]
        self.assertEqual([d.date.isoformat() for d in missing], ["2026-11-28"])

    def test_unusable_beats_insufficient(self) -> None:
        self.fixture = ShadowFixture(SEVEN, status="INSUFFICIENT")
        self.fixture.index["files"][2]["usable"] = False
        report = self.fixture.report()
        self.assertEqual(report.exit_code, tool.EXIT_UNUSABLE)

    def test_degraded_is_reported_separately(self) -> None:
        self.fixture = ShadowFixture(SEVEN, degraded=True)
        report = self.fixture.report()
        self.assertEqual(len(report.degraded_days), 7)
        self.assertEqual(report.exit_code, tool.EXIT_OK)  # 降级本身不判失败，但必须看得见


class SufficiencyTest(unittest.TestCase):
    def tearDown(self) -> None:
        if getattr(self, "fixture", None) is not None:
            self.fixture.close()

    def test_insufficient_status_fails_the_window(self) -> None:
        self.fixture = ShadowFixture(SEVEN, status="INSUFFICIENT")
        report = self.fixture.report()
        self.assertEqual(report.exit_code, tool.EXIT_INSUFFICIENT)
        self.assertEqual(len(report.insufficient_days), 7)
        self.assertIn("INSUFFICIENT", report.verdict())

    def test_single_insufficient_day_fails_the_window(self) -> None:
        self.fixture = ShadowFixture(SEVEN)
        self.fixture.index["files"][6]["shadowStatus"] = "INSUFFICIENT"
        report = self.fixture.report()
        self.assertEqual(report.exit_code, tool.EXIT_INSUFFICIENT)
        self.assertEqual([d.date.isoformat() for d in report.insufficient_days], ["2026-11-30"])

    def test_missing_days_report_as_incomplete_not_insufficient(self) -> None:
        self.fixture = ShadowFixture(SEVEN[:2])
        report = self.fixture.report()
        self.assertEqual(report.exit_code, tool.EXIT_INCOMPLETE)

    def test_incomplete_window_wins_over_insufficient_days(self) -> None:
        """只攒到 2 天且这 2 天都抽样不足时，先说"缺 5 天"而不是"抽样不足"。"""

        self.fixture = ShadowFixture(SEVEN[:2], status="INSUFFICIENT")
        report = self.fixture.report()
        self.assertEqual(report.exit_code, tool.EXIT_INCOMPLETE)
        self.assertEqual(len(report.missing_dates), 5)


class IndexShapeTest(unittest.TestCase):
    def tearDown(self) -> None:
        if getattr(self, "fixture", None) is not None:
            self.fixture.close()

    def test_duplicate_date_is_flagged(self) -> None:
        self.fixture = ShadowFixture(SEVEN)
        self.fixture.index["files"].append(dict(self.fixture.index["files"][-1]))
        report = self.fixture.report()
        self.assertTrue(any("日期重复" in row for row in report.bad_rows))

    def test_bad_date_row_is_flagged_and_skipped(self) -> None:
        self.fixture = ShadowFixture(SEVEN)
        self.fixture.index["files"].append({"date": "2026-11-32", "file": "x.json"})
        report = self.fixture.report()
        self.assertTrue(any("日期不合法" in row for row in report.bad_rows))
        self.assertEqual(report.exit_code, tool.EXIT_OK)

    def test_missing_files_array_is_rejected(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            report = tool.evaluate({"rows": []}, Path(tmp))
        self.assertEqual(report.exit_code, tool.EXIT_INCOMPLETE)
        self.assertTrue(report.bad_rows)


class CliTest(unittest.TestCase):
    def test_cli_returns_exit_code_and_json(self) -> None:
        fixture = ShadowFixture(SEVEN)
        try:
            path = fixture.write_index()
            self.assertEqual(tool.main(["--index", str(path)]), tool.EXIT_OK)
            self.assertEqual(tool.main(["--index", str(path), "--json"]), tool.EXIT_OK)
        finally:
            fixture.close()

    def test_cli_missing_index_is_incomplete(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            code = tool.main(["--index", str(Path(tmp) / "nope.json")])
        self.assertEqual(code, tool.EXIT_INCOMPLETE)


class RepositoryDataTest(unittest.TestCase):
    """真实仓库数据：结论如实报出，不要求当前已达标（现在还没攒够 7 天）。"""

    def test_real_index_is_parsed(self) -> None:
        index_path = REPO_ROOT / "harness" / "data" / "shadow-observations" / "index.json"
        if not index_path.is_file():
            self.fail(f"真实索引不存在：{index_path}")

        report = tool.evaluate(tool.load_index(index_path), index_path.parent)
        self.assertGreaterEqual(len(report.days), 1)
        self.assertIsNotNone(report.window_end)
        # 每个被索引的日期文件都必须存在且 sha256 对齐，否则说明数据被动过。
        self.assertEqual(report.unusable_days, [], f"影子观察数据完整性异常：{report.unusable_days}")
