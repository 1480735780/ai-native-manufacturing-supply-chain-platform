#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""影子期每日观测登记（M1b：TBD-3 连续 7 天影子的取证工具）。

工具只做 **只读 API 调用**，把某一天的影子状态落成一份可核验的 JSON，并在
`index.json` 里登记当天文件的 sha256。它不做判定、不改任何开关——判定留给
`app/s1/audit.py` 的 `shadow_window()` 与评审会。

为什么需要它：
- TBD-3 要求「连续 7 天影子零严重漏保护」，而 `agent_s1_audit_samples` 只有抽检
  样本，看影子**是否真的在跑**（tick 是否 ok、总闸是否降级、轴四开关档位）必须
  抓当日快照；只靠日志会随日志轮转丢失。
- 每天一份文件 + 逐日 sha256，评审会可以逐日抽查，而不是相信一条汇总结论。

用法：
    python harness/tools/shadow_observe.py capture --base-url http://127.0.0.1:10001 \
        --token-file .runtime_tmp/f027-admin-token.txt --warehouse W01 \
        --out-dir harness/data/shadow-observations
    python harness/tools/shadow_observe.py verify --out-dir harness/data/shadow-observations

退出码：0 成功；2 鉴权/端点不可用；3 观测不完整（缺必需字段）。
"""

from __future__ import annotations

import argparse
import hashlib
import json
import sys
import urllib.error
import urllib.request
from dataclasses import dataclass
from datetime import datetime, timezone
from pathlib import Path
from typing import Any, Callable

#: 抓取失败时必须显式记录的端点，缺任何一个都算「观测不完整」。
REQUIRED_SNAPSHOTS = ("guard", "feed", "metrics", "shadow")

#: 影子「在跑」的最低条件：总闸没降级、tick 最近一拍是 ok。
#: 注意：这不等于 TBD-3 通过，只是「今天这条证据可用」。
def _guard_healthy(guard: dict[str, Any]) -> bool:
    return guard.get("degraded") is not True


@dataclass(frozen=True)
class Observation:
    """一天的影子观测（只存事实，不下结论）。"""

    observed_at: str
    warehouse: str
    guard: dict[str, Any]
    feed: dict[str, Any]
    metrics: dict[str, Any]
    shadow: dict[str, Any]
    exit_evidence: dict[str, Any] | None

    def as_dict(self) -> dict[str, Any]:
        return {
            "observedAt": self.observed_at,
            "warehouse": self.warehouse,
            "guard": self.guard,
            "feed": self.feed,
            "metrics": self.metrics,
            "shadow": self.shadow,
            "exitEvidence": self.exit_evidence,
            "usable": _usable(self),
            "reasons": _reasons(self),
        }


def _usable(observation: Observation) -> bool:
    """「能否作为 TBD-3 当日证据」：四份快照齐全，且总闸当日没有降级。

    降级期间 tick 只采不推（不建卡、不发告警），当日的影子数据不能代表正常态，
    所以整份观测记为不可用，理由由 `_reasons()` 写明，等降级解除后重跑该日窗口。
    """
    snapshots_ok = all(
        isinstance(snapshot, dict) and snapshot
        for snapshot in (observation.guard, observation.feed, observation.metrics, observation.shadow)
    )
    return snapshots_ok and observation.guard.get("degraded") is not True


def _reasons(observation: Observation) -> list[str]:
    reasons: list[str] = []
    for name, snapshot in (
        ("guard", observation.guard),
        ("feed", observation.feed),
        ("metrics", observation.metrics),
        ("shadow", observation.shadow),
    ):
        if not isinstance(snapshot, dict) or not snapshot:
            reasons.append(f"{name} 快照为空")
    if observation.guard.get("degraded") is True:
        reasons.append("降级总闸处于 degraded：影子当日只采不推，TBD-3 需重跑该日窗口")
    if observation.shadow.get("status") == "INSUFFICIENT":
        reasons.append("影子窗口样本不足（不足以作为 TBD-3 证据）")
    return reasons


def _fetch(url: str, token: str, *, timeout: float = 30.0) -> dict[str, Any]:
    request = urllib.request.Request(url, method="GET")
    request.add_header("Authorization", "Bearer " + token)
    with urllib.request.urlopen(request, timeout=timeout) as response:
        return json.loads(response.read().decode("utf-8"))


def capture(
    *,
    base_url: str,
    token: str,
    warehouse: str,
    out_dir: Path,
    fetcher: Callable[[str, str], dict[str, Any]] | None = None,
) -> tuple[Path, dict[str, Any]]:
    """抓一次当日观测并写文件；返回 (文件路径, 观测 dict)。"""
    fetch = fetcher or (lambda url, tok: _fetch(url, tok))
    base = base_url.rstrip("/")
    params = f"warehouse={warehouse}"

    guard = fetch(f"{base}/agent/s1/runtime/guard?{params}&minutes=15", token)
    feed = fetch(f"{base}/agent/s1/drawer/feed?{params}", token)
    metrics = fetch(f"{base}/agent/s1/metrics/daily?{params}&days=2", token)
    shadow = fetch(f"{base}/agent/s1/audit/shadow-window?{params}&days=7", token)
    try:
        exit_evidence = fetch(f"{base}/agent/s1/backtest/exit-evidence?{params}", token)
    except urllib.error.HTTPError:
        # TBD-1 端点权限或数据缺失不该让整份影子观测失败，但要在文件里留痕。
        exit_evidence = None

    observation = Observation(
        observed_at=datetime.now(timezone.utc).astimezone().isoformat(),
        warehouse=warehouse,
        guard=_data(guard),
        feed=_summary_of_feed(feed),
        metrics=_summary_of_metrics(metrics),
        shadow=_data(shadow),
        exit_evidence=_data(exit_evidence) if exit_evidence else None,
    )
    payload = observation.as_dict()
    day = observation.observed_at[:10]
    out_dir.mkdir(parents=True, exist_ok=True)
    target = out_dir / f"{day}.json"
    target.write_text(json.dumps(payload, ensure_ascii=False, indent=2), encoding="utf-8")
    _register(out_dir, target, payload)
    return target, payload


def _data(payload: dict[str, Any] | None) -> dict[str, Any]:
    if not isinstance(payload, dict):
        return {}
    data = payload.get("data")
    return data if isinstance(data, dict) else {}


def _summary_of_feed(payload: dict[str, Any]) -> dict[str, Any]:
    data = _data(payload)
    cards = data.get("cards") or []
    by_state: dict[str, int] = {}
    for card in cards:
        state = str(card.get("state") or "UNKNOWN")
        by_state[state] = by_state.get(state, 0) + 1
    return {
        "serverNow": data.get("serverNow"),
        "cards": len(cards),
        "cardsByState": dict(sorted(by_state.items())),
        "pollAfterSeconds": data.get("pollAfterSeconds"),
    }


def _summary_of_metrics(payload: dict[str, Any]) -> dict[str, Any]:
    data = _data(payload)
    rows = data.get("rows") or []
    latest = rows[-1] if rows else {}
    channel = (latest.get("observations") or {}).get("channelMapping") or {}
    return {
        "rows": len(rows),
        "latestDate": latest.get("metricDate"),
        "channelMapping": channel,
    }


def _register(out_dir: Path, target: Path, payload: dict[str, Any]) -> None:
    index_path = out_dir / "index.json"
    index = {"files": []}
    if index_path.exists():
        index = json.loads(index_path.read_text(encoding="utf-8"))
    digest = hashlib.sha256(target.read_bytes()).hexdigest()
    entry = {
        "date": target.stem,
        "file": target.name,
        "sha256": digest,
        "usable": payload["usable"],
        "degraded": payload["guard"].get("degraded"),
        "shadowStatus": payload["shadow"].get("status"),
    }
    files = [item for item in index.get("files", []) if item.get("file") != entry["file"]]
    files.append(entry)
    files.sort(key=lambda item: item["date"])
    index["files"] = files
    index["updatedAt"] = datetime.now(timezone.utc).astimezone().isoformat()
    index_path.write_text(json.dumps(index, ensure_ascii=False, indent=2), encoding="utf-8")


def verify(out_dir: Path) -> tuple[bool, list[str]]:
    """校验 index 与文件一致、且每天都有必需的四份快照。"""
    index_path = out_dir / "index.json"
    if not index_path.exists():
        return False, [f"缺少 {index_path}"]
    index = json.loads(index_path.read_text(encoding="utf-8"))
    problems: list[str] = []
    for entry in index.get("files", []):
        path = out_dir / entry["file"]
        if not path.exists():
            problems.append(f"{entry['file']} 不在磁盘上")
            continue
        actual = hashlib.sha256(path.read_bytes()).hexdigest()
        if actual != entry.get("sha256"):
            problems.append(f"{entry['file']} 的 sha256 与 index 不一致")
        payload = json.loads(path.read_text(encoding="utf-8"))
        for name in REQUIRED_SNAPSHOTS:
            if not payload.get(name):
                problems.append(f"{entry['file']} 缺少 {name} 快照")
    return (not problems), problems


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="影子期每日观测登记（只读）")
    sub = parser.add_subparsers(dest="command", required=True)

    capture_parser = sub.add_parser("capture", help="抓一次当日观测并写文件")
    capture_parser.add_argument("--base-url", default="http://127.0.0.1:10001")
    capture_parser.add_argument("--token-file", required=True)
    capture_parser.add_argument("--warehouse", default="W01")
    capture_parser.add_argument("--out-dir", default="harness/data/shadow-observations")

    verify_parser = sub.add_parser("verify", help="校验已有观测文件与 index")
    verify_parser.add_argument("--out-dir", default="harness/data/shadow-observations")

    args = parser.parse_args(argv)
    if args.command == "capture":
        token = Path(args.token_file).read_text(encoding="utf-8").strip()
        if not token:
            print("[FAIL] token-file 为空", file=sys.stderr)
            return 2
        try:
            target, payload = capture(
                base_url=args.base_url,
                token=token,
                warehouse=args.warehouse,
                out_dir=Path(args.out_dir),
            )
        except (urllib.error.HTTPError, urllib.error.URLError, TimeoutError) as exc:
            print(f"[FAIL] 抓取失败：{exc}", file=sys.stderr)
            return 2
        print(f"[OK] 已写 {target}")
        print(json.dumps({"usable": payload["usable"], "reasons": payload["reasons"]}, ensure_ascii=False))
        return 0 if payload["usable"] else 3
    ok, problems = verify(Path(args.out_dir))
    if ok:
        print("[OK] 观测文件与 index 一致")
        return 0
    for problem in problems:
        print(f"[FAIL] {problem}", file=sys.stderr)
    return 3


if __name__ == "__main__":
    raise SystemExit(main())
