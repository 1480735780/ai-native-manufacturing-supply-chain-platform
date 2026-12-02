import hashlib
import importlib.util
import json
import sys
import tempfile
import unittest
import urllib.error
from datetime import datetime, timezone
from pathlib import Path

TOOL = Path(__file__).resolve().parents[1] / "shadow_observe.py"
SPEC = importlib.util.spec_from_file_location("shadow_observe", TOOL)
shadow_observe = importlib.util.module_from_spec(SPEC)
sys.modules[SPEC.name] = shadow_observe
SPEC.loader.exec_module(shadow_observe)


NOW = datetime(2026, 11, 30, 11, 0, tzinfo=timezone.utc)


def _probe(count=228, last="2026-11-30T11:00:00+00:00"):
    def probe(dsn, warehouse, start, end):
        return {"count": count, "last": last}

    return probe


def _capture(**kwargs):
    kwargs.setdefault("now", NOW)
    kwargs.setdefault("continuation_probe", _probe())
    return shadow_observe.capture(**kwargs)



GUARD_OK = {
    "code": 10000,
    "data": {"warehouse": "W01", "degraded": False, "reason": None, "backlog": 3, "thresholds": {"queueBacklog": 100}},
}
FEED_OK = {
    "code": 10000,
    "data": {
        "serverNow": "2026-11-30T19:00:00+08:00",
        "pollAfterSeconds": 20,
        "cards": [
            {"cardId": "a", "state": "PENDING_ACTION"},
            {"cardId": "b", "state": "PENDING_ACTION"},
            {"cardId": "c", "state": "FALLBACK_TRIGGERED"},
        ],
    },
}
METRICS_OK = {
    "code": 10000,
    "data": {
        "rows": [
            {"metricDate": "2026-11-29", "observations": {"channelMapping": {"status": "INSUFFICIENT"}}},
            {"metricDate": "2026-11-30", "observations": {"channelMapping": {"status": "OK", "unknownRatio": 0.05}}},
        ]
    },
}
SHADOW_OK = {"code": 10000, "data": {"warehouse": "W01", "days": 7, "observedDays": 3, "reviewed": 12, "status": "INSUFFICIENT"}}
EXIT_OK = {"code": 10000, "data": {"warehouse": "W01", "status": "INSUFFICIENT", "samples": 0}}


def _fetcher(payloads, *, failing=()):
    def fetch(url, token):
        for key, payload in payloads.items():
            if key in url:
                if key in failing:
                    raise urllib.error.HTTPError(url, 403, "forbidden", {}, None)
                return payload
        raise AssertionError(f"未预期的 URL：{url}")

    return fetch


class CaptureTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.out = Path(self.tmp.name)
        self.payloads = {"guard": GUARD_OK, "feed": FEED_OK, "metrics": METRICS_OK, "shadow": SHADOW_OK, "exit-evidence": EXIT_OK}

    def tearDown(self):
        self.tmp.cleanup()

    def test_capture_writes_file_and_index_entry(self):
        target, payload = _capture(
            base_url="http://gw", token="t", warehouse="W01", out_dir=self.out, fetcher=_fetcher(self.payloads)
        )
        self.assertTrue(target.exists())
        self.assertEqual(payload["usable"], True, payload["reasons"])
        index = json.loads((self.out / "index.json").read_text(encoding="utf-8"))
        entry = index["files"][0]
        self.assertEqual(entry["file"], target.name)
        self.assertEqual(entry["sha256"], hashlib.sha256(target.read_bytes()).hexdigest())
        self.assertEqual(entry["shadowStatus"], "INSUFFICIENT")

    def test_capture_summarises_feed_by_state(self):
        _, payload = _capture(
            base_url="http://gw", token="t", warehouse="W01", out_dir=self.out, fetcher=_fetcher(self.payloads)
        )
        self.assertEqual(payload["feed"]["cards"], 3)
        self.assertEqual(payload["feed"]["cardsByState"], {"FALLBACK_TRIGGERED": 1, "PENDING_ACTION": 2})
        self.assertEqual(payload["feed"]["serverNow"], "2026-11-30T19:00:00+08:00")

    def test_capture_uses_latest_metric_row(self):
        _, payload = _capture(
            base_url="http://gw", token="t", warehouse="W01", out_dir=self.out, fetcher=_fetcher(self.payloads)
        )
        self.assertEqual(payload["metrics"]["rows"], 2)
        self.assertEqual(payload["metrics"]["latestDate"], "2026-11-30")
        self.assertEqual(payload["metrics"]["channelMapping"]["status"], "OK")

    def test_degraded_guard_marks_observation_unusable(self):
        guard = {"code": 10000, "data": {"warehouse": "W01", "degraded": True, "reason": "队列 120 > 100"}}
        payloads = dict(self.payloads, guard=guard)
        _, payload = _capture(
            base_url="http://gw", token="t", warehouse="W01", out_dir=self.out, fetcher=_fetcher(payloads)
        )
        self.assertFalse(payload["usable"])
        self.assertTrue(any("degraded" in reason for reason in payload["reasons"]), payload["reasons"])

    def test_shadow_insufficient_is_recorded_as_reason_but_usable(self):
        _, payload = _capture(
            base_url="http://gw", token="t", warehouse="W01", out_dir=self.out, fetcher=_fetcher(self.payloads)
        )
        self.assertTrue(payload["usable"])
        self.assertTrue(any("TBD-3" in reason for reason in payload["reasons"]), payload["reasons"])

    def test_missing_exit_evidence_does_not_break_capture(self):
        _, payload = _capture(
            base_url="http://gw",
            token="t",
            warehouse="W01",
            out_dir=self.out,
            fetcher=_fetcher(self.payloads, failing=("exit-evidence",)),
        )
        self.assertIsNone(payload["exitEvidence"])
        self.assertTrue(payload["usable"])

    def test_capturing_same_day_keeps_single_index_entry(self):
        fetcher = _fetcher(self.payloads)
        _capture(base_url="http://gw", token="t", warehouse="W01", out_dir=self.out, fetcher=fetcher)
        target, _ = _capture(
            base_url="http://gw", token="t", warehouse="W01", out_dir=self.out, fetcher=fetcher
        )
        index = json.loads((self.out / "index.json").read_text(encoding="utf-8"))
        self.assertEqual(len(index["files"]), 1)
        self.assertEqual(index["files"][0]["sha256"], hashlib.sha256(target.read_bytes()).hexdigest())


class VerifyTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.out = Path(self.tmp.name)
        self.payloads = {"guard": GUARD_OK, "feed": FEED_OK, "metrics": METRICS_OK, "shadow": SHADOW_OK, "exit-evidence": EXIT_OK}
        self.target, _ = _capture(
            base_url="http://gw", token="t", warehouse="W01", out_dir=self.out, fetcher=_fetcher(self.payloads)
        )

    def tearDown(self):
        self.tmp.cleanup()

    def test_verify_passes_on_fresh_capture(self):
        ok, problems = shadow_observe.verify(self.out)
        self.assertTrue(ok, problems)

    def test_verify_detects_tampered_file(self):
        document = json.loads(self.target.read_text(encoding="utf-8"))
        document["guard"]["degraded"] = True
        self.target.write_text(json.dumps(document, ensure_ascii=False, indent=2), encoding="utf-8")
        ok, problems = shadow_observe.verify(self.out)
        self.assertFalse(ok)
        self.assertTrue(any("sha256" in problem for problem in problems), problems)

    def test_verify_detects_missing_snapshot(self):
        document = json.loads(self.target.read_text(encoding="utf-8"))
        document["shadow"] = {}
        self.target.write_text(json.dumps(document, ensure_ascii=False, indent=2), encoding="utf-8")
        index = json.loads((self.out / "index.json").read_text(encoding="utf-8"))
        index["files"][0]["sha256"] = hashlib.sha256(self.target.read_bytes()).hexdigest()
        (self.out / "index.json").write_text(json.dumps(index, ensure_ascii=False, indent=2), encoding="utf-8")
        ok, problems = shadow_observe.verify(self.out)
        self.assertFalse(ok)
        self.assertTrue(any("shadow" in problem for problem in problems), problems)

    def test_verify_detects_missing_index(self):
        empty = Path(self.tmp.name) / "nothing"
        empty.mkdir()
        ok, problems = shadow_observe.verify(empty)
        self.assertFalse(ok)
        self.assertIn("index.json", problems[0])


class MainTest(unittest.TestCase):
    def test_empty_token_file_exits_2(self):
        with tempfile.TemporaryDirectory() as tmp:
            token_file = Path(tmp) / "token.txt"
            token_file.write_text("   \n", encoding="utf-8")
            code = shadow_observe.main(
                ["capture", "--base-url", "http://gw", "--token-file", str(token_file), "--out-dir", str(Path(tmp) / "out")]
            )
        self.assertEqual(code, 2)

    def test_verify_command_reports_ok(self):
        with tempfile.TemporaryDirectory() as tmp:
            out = Path(tmp)
            payloads = {"guard": GUARD_OK, "feed": FEED_OK, "metrics": METRICS_OK, "shadow": SHADOW_OK, "exit-evidence": EXIT_OK}
            _capture(base_url="http://gw", token="t", warehouse="W01", out_dir=out, fetcher=_fetcher(payloads))
            code = shadow_observe.main(["verify", "--out-dir", str(out)])
        self.assertEqual(code, 0)



class ContinuityTest(unittest.TestCase):
    """快照连续性：没有当天快照的日子不能算「影子在跑」。"""

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.out = Path(self.tmp.name)
        self.payloads = {
            "guard": GUARD_OK,
            "feed": FEED_OK,
            "metrics": METRICS_OK,
            "shadow": SHADOW_OK,
            "exit-evidence": EXIT_OK,
        }

    def tearDown(self):
        self.tmp.cleanup()

    def test_full_day_of_slots_is_usable(self):
        _, payload = _capture(
            base_url="http://gw", token="t", warehouse="W01", out_dir=self.out, fetcher=_fetcher(self.payloads)
        )
        self.assertTrue(payload["continuity"]["checked"])
        self.assertIsNone(payload["continuity"]["reason"])
        self.assertTrue(payload["usable"], payload["reasons"])

    def test_missing_slots_make_the_day_unusable(self):
        _, payload = _capture(
            base_url="http://gw",
            token="t",
            warehouse="W01",
            out_dir=self.out,
            fetcher=_fetcher(self.payloads),
            continuation_probe=_probe(count=100),
        )
        self.assertFalse(payload["usable"])
        self.assertTrue(any("缺拍" in reason for reason in payload["reasons"]), payload["reasons"])

    def test_stale_last_tick_makes_the_day_unusable(self):
        _, payload = _capture(
            base_url="http://gw",
            token="t",
            warehouse="W01",
            out_dir=self.out,
            fetcher=_fetcher(self.payloads),
            continuation_probe=_probe(count=228, last="2026-11-30T09:40:00+00:00"),
        )
        self.assertFalse(payload["usable"])
        self.assertTrue(any("tick 已停" in reason for reason in payload["reasons"]), payload["reasons"])

    def test_no_snapshot_at_all_is_unusable(self):
        _, payload = _capture(
            base_url="http://gw",
            token="t",
            warehouse="W01",
            out_dir=self.out,
            fetcher=_fetcher(self.payloads),
            continuation_probe=_probe(count=0, last=None),
        )
        self.assertFalse(payload["usable"])
        self.assertTrue(any("没有任何快照" in reason for reason in payload["reasons"]), payload["reasons"])

    def test_unavailable_probe_is_not_silently_green(self):
        def broken(dsn, warehouse, start, end):
            raise shadow_observe._ProbeUnavailable("未配置 PostgreSQL 连接串")

        _, payload = _capture(
            base_url="http://gw",
            token="t",
            warehouse="W01",
            out_dir=self.out,
            fetcher=_fetcher(self.payloads),
            continuation_probe=broken,
        )
        self.assertFalse(payload["continuity"]["checked"])
        self.assertFalse(payload["usable"])
        self.assertTrue(any("未配置" in reason for reason in payload["reasons"]), payload["reasons"])

    def test_index_entry_carries_continuity_counts(self):
        target, payload = _capture(
            base_url="http://gw", token="t", warehouse="W01", out_dir=self.out, fetcher=_fetcher(self.payloads)
        )
        index = json.loads((self.out / "index.json").read_text(encoding="utf-8"))
        entry = index["files"][0]
        self.assertEqual(entry["file"], target.name)
        self.assertTrue(entry["continuity"]["checked"])
        self.assertEqual(entry["continuity"]["count"], 228)
        self.assertEqual(entry["continuity"]["gapMinutes"], 0)


if __name__ == "__main__":
    unittest.main()
