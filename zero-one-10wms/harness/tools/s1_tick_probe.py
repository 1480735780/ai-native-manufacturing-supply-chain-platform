"""S1 tick 取数链路探针（只读）。

tick 每 5 分钟一拍，卡在"取数 → 评估 → 落卡"三段中的任何一段都不会有新快照落库，
而租约仍会照常刷新，光看 `agent_s1_tick_leases` 分辨不出是进程没跑还是取数失败。
本工具把链路拆成可分别计量、可分别失败的几段：

1. 换服务令牌（`POST {service_token_url}`，头 `X-Agent-Api-Key/Key-Id/Warehouse`）
2. 调网关 `/outbound/s1/ops-snapshot`（Bearer 令牌）
3. 按 `app/s1/ops_source.py` 的口径校验 `JsonVO.data` 的必备字段
4. 查 PG 里最近一条快照的时间，判断"链路通但没落表"还是"链路就不通"

退出码：0 链路通且快照新鲜；1 令牌失败；2 取数失败；3 载荷不合口径；
4 链路通但快照已停滞（超过 --stale-minutes）；5 依赖缺失。
"""
from __future__ import annotations

import argparse
import json
import os
import sys
import time
import urllib.error
import urllib.request
from datetime import datetime
from typing import Any

EXIT_OK = 0
EXIT_TOKEN = 1
EXIT_FETCH = 2
EXIT_PAYLOAD = 3
EXIT_STALE = 4
EXIT_DEPENDENCY = 5

DEFAULT_TOKEN_URL = "http://127.0.0.1:10001/login/service-token"
DEFAULT_GATEWAY_URL = "http://127.0.0.1:10001"
DEFAULT_DSN = "postgresql://postgres:123456@127.0.0.1:5432/ragent"
OPS_SNAPSHOT_PATH = "/outbound/s1/ops-snapshot"

REQUIRED_QUEUES = {
    "pendingDownPick": ("totalQty", "count"),
    "inTransit": ("totalQty", "count"),
    "pendingLoadRecheck": ("count",),
}


def _post_json(url: str, headers: dict[str, str], body: dict[str, Any], timeout: float) -> tuple[int, dict[str, Any]]:
    data = json.dumps(body).encode("utf-8")
    request = urllib.request.Request(url, data=data, method="POST")
    for key, value in headers.items():
        request.add_header(key, value)
    request.add_header("Content-Type", "application/json")
    with urllib.request.urlopen(request, timeout=timeout) as response:  # noqa: S310
        raw = response.read().decode("utf-8", "replace")
        return response.status, json.loads(raw or "{}")


def _get_json(url: str, headers: dict[str, str], timeout: float) -> tuple[int, dict[str, Any]]:
    request = urllib.request.Request(url, method="GET")
    for key, value in headers.items():
        request.add_header(key, value)
    try:
        with urllib.request.urlopen(request, timeout=timeout) as response:  # noqa: S310
            raw = response.read().decode("utf-8", "replace")
            return response.status, json.loads(raw or "{}")
    except urllib.error.HTTPError as exc:
        raw = exc.read().decode("utf-8", "replace")
        try:
            return exc.code, json.loads(raw or "{}")
        except json.JSONDecodeError:
            return exc.code, {"raw": raw[:200]}


def fetch_token(args: argparse.Namespace) -> tuple[str, int, str]:
    headers = {
        "X-Agent-Api-Key": args.api_key,
        "X-Agent-Key-Id": args.key_id,
        "X-Agent-Warehouse": args.warehouse,
    }
    started = time.perf_counter()
    try:
        status, body = _post_json(args.service_token_url, headers, {}, args.timeout)
    except (urllib.error.URLError, TimeoutError, OSError) as exc:
        return "", int((time.perf_counter() - started) * 1000), "transport:%s" % type(exc).__name__
    elapsed = int((time.perf_counter() - started) * 1000)
    if status >= 400:
        return "", elapsed, "http_%d" % status
    code = body.get("code")
    if code != 10000:
        return "", elapsed, "rejected:code=%s msg=%s" % (code, str(body.get("message"))[:60])
    token = (body.get("data") or {}).get("token")
    if not isinstance(token, str) or not token:
        return "", elapsed, "token_missing"
    return token, elapsed, "ok"


def check_payload(body: dict[str, Any]) -> list[str]:
    problems: list[str] = []
    if body.get("code") != 10000:
        problems.append("code=%s" % body.get("code"))
    data = body.get("data")
    if not isinstance(data, dict):
        return problems + ["missing_data"]
    if not data.get("warehouseCode"):
        problems.append("missing_warehouse")
    for queue, fields in REQUIRED_QUEUES.items():
        value = data.get(queue)
        if not isinstance(value, dict):
            problems.append("missing_queue:%s" % queue)
            continue
        for field in fields:
            number = value.get(field)
            if isinstance(number, bool) or not isinstance(number, (int, float)) or number < 0:
                problems.append("invalid:%s.%s" % (queue, field))
    for field in ("observedAt", "recentEventCount", "todayEventCount"):
        if field not in data:
            problems.append("missing:%s" % field)
    return problems


def latest_snapshot(dsn: str) -> tuple[datetime | None, int]:
    try:
        import psycopg
    except ImportError:
        return None, -1
    with psycopg.connect(dsn, connect_timeout=6) as conn:
        with conn.cursor() as cur:
            cur.execute("select max(created_at) from wms_agent.agent_s1_snapshots")
            latest = cur.fetchone()[0]
            cur.execute(
                "select count(*) from wms_agent.agent_s1_snapshots "
                "where created_at >= now() - interval '2 hours'"
            )
            recent = int(cur.fetchone()[0])
            return latest, recent


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="S1 tick 取数链路探针（只读）")
    parser.add_argument("--warehouse", default=os.environ.get("S1_TICK_WAREHOUSE", "W01"))
    parser.add_argument("--service-token-url", default=os.environ.get("WMS_AGENT_SERVICE_TOKEN_URL", DEFAULT_TOKEN_URL))
    parser.add_argument("--gateway", default=os.environ.get("WMS_GATEWAY_URL", DEFAULT_GATEWAY_URL))
    parser.add_argument("--api-key", default=os.environ.get("WMS_AGENT_SERVICE_API_KEY", ""))
    parser.add_argument("--key-id", default=os.environ.get("WMS_AGENT_SERVICE_KEY_ID", ""))
    parser.add_argument("--dsn", default=os.environ.get("WMS_AGENT_DB_URL", DEFAULT_DSN))
    parser.add_argument("--timeout", type=float, default=8.0)
    parser.add_argument("--stale-minutes", type=float, default=30.0)
    parser.add_argument("--json", action="store_true")
    args = parser.parse_args(argv)

    report: dict[str, Any] = {"warehouse": args.warehouse, "steps": []}

    if not args.api_key or not args.key_id:
        report["verdict"] = "missing_credentials"
        report["hint"] = "设置 WMS_AGENT_SERVICE_API_KEY / WMS_AGENT_SERVICE_KEY_ID 后再跑"
        print(json.dumps(report, ensure_ascii=False, indent=2) if args.json else
              "[SKIP] 缺服务令牌凭据：%s" % report["hint"])
        return EXIT_TOKEN

    token, token_ms, token_state = fetch_token(args)
    report["steps"].append({"step": "token", "status": token_state, "ms": token_ms})
    if token_state != "ok":
        report["verdict"] = "token_failed"
        print(json.dumps(report, ensure_ascii=False, indent=2) if args.json else
              "[FAIL] 换令牌失败：%s（%d ms）" % (token_state, token_ms))
        return EXIT_TOKEN

    url = "%s%s?warehouseCode=%s" % (args.gateway.rstrip("/"), OPS_SNAPSHOT_PATH, args.warehouse)
    started = time.perf_counter()
    try:
        status, body = _get_json(url, {"Authorization": "Bearer " + token}, args.timeout)
    except (urllib.error.URLError, TimeoutError, OSError) as exc:
        fetch_ms = int((time.perf_counter() - started) * 1000)
        report["steps"].append({"step": "fetch", "status": "transport:%s" % type(exc).__name__, "ms": fetch_ms})
        report["verdict"] = "fetch_failed"
        print(json.dumps(report, ensure_ascii=False, indent=2) if args.json else
              "[FAIL] 调 ops-snapshot 失败：%s（%d ms）" % (type(exc).__name__, fetch_ms))
        return EXIT_FETCH
    fetch_ms = int((time.perf_counter() - started) * 1000)
    report["steps"].append({"step": "fetch", "status": "http_%d" % status, "ms": fetch_ms})
    if status >= 400:
        report["verdict"] = "fetch_failed"
        report["body"] = str(body)[:200]
        print(json.dumps(report, ensure_ascii=False, indent=2) if args.json else
              "[FAIL] ops-snapshot 返回 HTTP %d：%s（%d ms）" % (status, str(body)[:160], fetch_ms))
        return EXIT_FETCH

    problems = check_payload(body)
    report["steps"].append({"step": "payload", "status": "ok" if not problems else "invalid", "problems": problems})
    data = body.get("data") or {}
    report["payload"] = {
        "warehouseCode": data.get("warehouseCode"),
        "pendingDownPick": data.get("pendingDownPick"),
        "inTransit": data.get("inTransit"),
        "pendingLoadRecheck": data.get("pendingLoadRecheck"),
        "observedAt": data.get("observedAt"),
        "recentEventCount": data.get("recentEventCount"),
        "todayEventCount": data.get("todayEventCount"),
    }
    if problems:
        report["verdict"] = "payload_invalid"
        print(json.dumps(report, ensure_ascii=False, indent=2) if args.json else
              "[FAIL] 载荷不合 tick 口径：%s（取数 %d ms）" % (", ".join(problems), fetch_ms))
        return EXIT_PAYLOAD

    latest, recent = latest_snapshot(args.dsn)
    report["steps"].append({"step": "snapshot", "latest": str(latest), "last_2h": recent})
    if latest is None:
        report["verdict"] = "no_snapshot"
        print(json.dumps(report, ensure_ascii=False, indent=2) if args.json else
              "[WARN] 链路通（取数 %d ms），但 PG 里没有任何快照行" % fetch_ms)
        return EXIT_STALE

    age_minutes = (datetime.now(latest.tzinfo) - latest).total_seconds() / 60.0
    report["snapshot_age_minutes"] = round(age_minutes, 1)
    if age_minutes > args.stale_minutes:
        report["verdict"] = "chain_ok_but_stale"
        print(json.dumps(report, ensure_ascii=False, indent=2) if args.json else
              "[WARN] 链路通（令牌 %d ms / 取数 %d ms），但最近快照是 %.1f 分钟前（近 2 小时 %d 条）"
              % (token_ms, fetch_ms, age_minutes, recent))
        return EXIT_STALE

    report["verdict"] = "ok"
    print(json.dumps(report, ensure_ascii=False, indent=2) if args.json else
          "[PASS] 链路通：令牌 %d ms / 取数 %d ms；最近快照 %.1f 分钟前（近 2 小时 %d 条）"
          % (token_ms, fetch_ms, age_minutes, recent))
    return EXIT_OK


if __name__ == "__main__":
    sys.exit(main())
