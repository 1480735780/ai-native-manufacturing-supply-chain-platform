#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""从测试环境只读导出 `wm_ops_state_event` 批次（raw.csv + manifest.json + raw.csv.sha256）。

只导出 TBD-1 需要的列，不采客户名/价格；`predicted_duration_sec` / `actual_duration_sec`
留空，必须由离线模型回算后补齐（见 `harness/tools/replay_backtest.py` 的拒绝规则）。

用法：
    python harness/tools/extract_ops_batch.py --batch-id F036-testenv-ops-20261128 \
        --window-start 2026-11-28 --window-end 2026-11-29
"""

from __future__ import annotations

import argparse
import csv
import hashlib
import json
import sys
from pathlib import Path

import pymysql

COLUMNS = [
    "warehouse", "entity_type", "entity_id", "stage", "attempt_seq", "complexity_bucket",
    "is_peak_day", "start_source", "occurred_at", "shift_code", "team_code",
    "predicted_duration_sec", "actual_duration_sec", "model_version", "policy_hash",
]
SQL = (
    "SELECT entity_type, entity_id, stage, attempt_seq, complexity_bucket, is_peak_day, "
    "start_source, occurred_at, shift_code, team_code FROM wm_ops_state_event "
    "WHERE occurred_at >= %s AND occurred_at < %s ORDER BY occurred_at, attempt_seq"
)


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="导出 ops-state-event 回放批次（只读）")
    parser.add_argument("--batch-id", required=True)
    parser.add_argument("--window-start", required=True, help="YYYY-MM-DD（含）")
    parser.add_argument("--window-end", required=True, help="YYYY-MM-DD（不含）")
    parser.add_argument("--host", default="192.168.89.128")
    parser.add_argument("--port", type=int, default=3306)
    parser.add_argument("--user", default="root")
    parser.add_argument("--password", default="123456")
    parser.add_argument("--database", default="zo_wms")
    parser.add_argument("--warehouse", default="W01")
    parser.add_argument("--out-root", default="harness/data")
    args = parser.parse_args(argv)

    conn = pymysql.connect(host=args.host, port=args.port, user=args.user, password=args.password,
                           database=args.database, charset="utf8mb4",
                           cursorclass=pymysql.cursors.DictCursor)
    with conn.cursor() as cur:
        cur.execute(SQL, (args.window_start, args.window_end))
        rows = cur.fetchall()

    batch_dir = Path(args.out_root) / args.batch_id
    batch_dir.mkdir(parents=True, exist_ok=True)
    csv_path = batch_dir / "raw.csv"
    with csv_path.open("w", encoding="utf-8", newline="") as handle:
        writer = csv.DictWriter(handle, fieldnames=COLUMNS)
        writer.writeheader()
        for row in rows:
            writer.writerow({
                "warehouse": args.warehouse,
                "entity_type": row["entity_type"],
                "entity_id": row["entity_id"],
                "stage": row["stage"],
                "attempt_seq": row["attempt_seq"],
                "complexity_bucket": row["complexity_bucket"],
                "is_peak_day": row["is_peak_day"],
                "start_source": row["start_source"],
                "occurred_at": row["occurred_at"].isoformat(),
                "shift_code": row.get("shift_code") or "",
                "team_code": row.get("team_code") or "",
                "predicted_duration_sec": "",
                "actual_duration_sec": "",
                "model_version": "",
                "policy_hash": "",
            })

    digest = hashlib.sha256(csv_path.read_bytes()).hexdigest()
    (batch_dir / "raw.csv.sha256").write_text(digest + "\n", encoding="utf-8")
    manifest = {
        "batchId": args.batch_id,
        "sourceDb": f"{args.database}@{args.host}:{args.port}",
        "windowStart": args.window_start,
        "windowEnd": args.window_end,
        "extractedAt": __import__("datetime").datetime.now().astimezone().isoformat(timespec="seconds"),
        "extractedBy": f"harness/tools/extract_ops_batch.py ({args.user})",
        "approvalRef": "TBD-1 测试环境回放（用户 m09721 授权口径）",
        "sqlSha256": hashlib.sha256(SQL.encode("utf-8")).hexdigest(),
        "columns": COLUMNS,
        "rowCount": len(rows),
        "csvSha256": digest,
        "desensitizeScriptSha256": hashlib.sha256(Path(__file__).read_bytes()).hexdigest(),
        "redactions": ["未采客户名/联系人/价格", "entity_id 原样保留，PROBE-/TEST- 行由回放闸门整批拒绝"],
    }
    (batch_dir / "manifest.json").write_text(json.dumps(manifest, ensure_ascii=False, indent=2), encoding="utf-8")
    print(f"batch={batch_dir} rows={len(rows)} csvSha256={digest}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
