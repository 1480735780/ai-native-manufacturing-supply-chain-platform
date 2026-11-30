#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""生产只读采样：授权预检（preflight）与批次导出（extract）。

口令**不接受命令行使明文**：配置里只写环境变量名（默认 `WMS_PROD_RO_DB_PASSWORD`），
运行前由操作系统环境或密钥管理注入。工具只做 `SELECT` / `SHOW`，且会先验证当前账号
没有写权限（`information_schema.user_privileges`、`@@read_only`），否则直接拒绝导出。

用法：
    # 1) 预检：验证只读、统计候选 14 天窗口的峰值日/显式扫描占比，给出 GO/NO-GO
    python harness/tools/prod_sampling.py preflight --config harness/data/prod-ro.example.json

    # 2) 导出（预检通过后）
    python harness/tools/prod_sampling.py extract --config ... --batch-id TBD1-prod-<yyyymmdd>
"""

from __future__ import annotations

import argparse
import csv
import hashlib
import json
import os
import subprocess
import sys
from dataclasses import dataclass
from datetime import date, datetime, timedelta
from pathlib import Path

COLUMNS = [
    "warehouse", "entity_type", "entity_id", "stage", "attempt_seq", "complexity_bucket",
    "is_peak_day", "start_source", "occurred_at", "shift_code", "team_code",
    "predicted_duration_sec", "actual_duration_sec", "model_version", "policy_hash",
]
SQL_EXTRACT = (
    "SELECT entity_type, entity_id, stage, attempt_seq, complexity_bucket, is_peak_day, "
    "start_source, occurred_at, shift_code, team_code FROM wm_ops_state_event "
    "WHERE occurred_at >= %s AND occurred_at < %s ORDER BY occurred_at, attempt_seq"
)
SQL_DAILY = (
    "SELECT DATE(occurred_at) AS d, COUNT(0) AS rows_cnt, "
    "SUM(is_peak_day = 1) AS peak_rows, "
    "SUM(UPPER(TRIM(COALESCE(start_source,''))) = 'EXPLICIT_SCAN') AS explicit_rows, "
    "COUNT(DISTINCT COALESCE(complexity_bucket,'')) AS buckets "
    "FROM wm_ops_state_event WHERE occurred_at >= %s AND occurred_at < %s GROUP BY DATE(occurred_at)"
)
TBD1 = {"min_span_days": 14, "min_peak_days": 2, "min_explicit_ratio": 0.70, "min_bucket": 100}
FORBIDDEN = ("PROBE", "TEST-", "F030-SEED", "F002-FIX", "DEV_")


class SamplingError(RuntimeError):
    """预检或导出失败。"""


@dataclass(frozen=True)
class Config:
    host: str
    port: int
    database: str
    user: str
    password: str
    warehouse: str
    window_start: str
    window_end: str


def load_config(path: Path) -> Config:
    raw = json.loads(path.read_text(encoding="utf-8"))
    env_name = raw.get("passwordEnv", "WMS_PROD_RO_DB_PASSWORD")
    password = os.environ.get(env_name, "")
    if not password:
        raise SamplingError(f"环境变量 {env_name} 为空：口令必须由环境或密钥管理注入，配置文件里不放明文")
    for key in ("host", "database", "user", "windowStart", "windowEnd"):
        if not raw.get(key):
            raise SamplingError(f"配置缺字段：{key}")
    return Config(
        host=raw["host"],
        port=int(raw.get("port", 3306)),
        database=raw["database"],
        user=raw["user"],
        password=password,
        warehouse=raw.get("warehouse", "W01"),
        window_start=raw["windowStart"],
        window_end=raw["windowEnd"],
    )


def connect(cfg: Config):
    import pymysql

    return pymysql.connect(host=cfg.host, port=cfg.port, user=cfg.user, password=cfg.password,
                           database=cfg.database, charset="utf8mb4", connect_timeout=10,
                           cursorclass=pymysql.cursors.DictCursor)


def assert_read_only(conn) -> list[str]:
    """只读断言：账号不得有写类全局权限，副本应处于 read_only。"""
    notes: list[str] = []
    with conn.cursor() as cur:
        cur.execute("SELECT @@read_only AS ro, @@super_read_only AS sro, @@hostname AS host")
        flags = cur.fetchone()
        notes.append(f"host={flags['host']} read_only={flags['ro']} super_read_only={flags['sro']}")
        if int(flags["ro"]) == 1 or int(flags["sro"]) == 1:
            notes.append("副本只读已开启")
        cur.execute(
            "SELECT PRIVILEGE_TYPE FROM information_schema.user_privileges "
            "WHERE GRANTEE = CONCAT('''', SUBSTRING_INDEX(CURRENT_USER(), '@', 1), '''@''', "
            "SUBSTRING_INDEX(CURRENT_USER(), '@', -1), '''')"
        )
        privileges = {row["PRIVILEGE_TYPE"].upper() for row in cur.fetchall()}
    writes = {"INSERT", "UPDATE", "DELETE", "CREATE", "DROP", "ALTER", "TRUNCATE", "CREATE USER", "FILE"}
    risky = writes & privileges
    notes.append(f"全局权限={sorted(privileges) or ['(未见全局权限)']}")
    if risky:
        raise SamplingError(f"账号具备写权限 {sorted(risky)}，拒绝用于只读采样")
    return notes


def window_report(conn, start: str, end: str) -> dict:
    with conn.cursor() as cur:
        cur.execute(SQL_DAILY, (start, end))
        days = cur.fetchall()
    if not days:
        return {"rows": 0, "spanDays": 0, "peakDays": 0, "explicitRatio": 0.0, "buckets": {}}
    rows = sum(int(d["rows_cnt"]) for d in days)
    peak_days = sum(1 for d in days if int(d["peak_rows"] or 0) > 0)
    explicit = sum(int(d["explicit_rows"] or 0) for d in days)
    return {
        "rows": rows,
        "spanDays": len(days),
        "peakDays": peak_days,
        "explicitRatio": round(explicit / rows, 4) if rows else 0.0,
        "firstDay": str(days[0]["d"]),
        "lastDay": str(days[-1]["d"]),
    }


def candidate_windows(end: date, count: int = 4, length: int = 14) -> list[tuple[str, str]]:
    windows = []
    for index in range(count):
        finish = end - timedelta(days=index * length)
        begin = finish - timedelta(days=length)
        windows.append((begin.isoformat(), finish.isoformat()))
    return windows


def preflight(cfg: Config, candidates: int) -> int:
    conn = connect(cfg)
    try:
        notes = assert_read_only(conn)
        for note in notes:
            print(f"[READONLY] {note}")
        configured = window_report(conn, cfg.window_start, cfg.window_end)
        print("\n[configured window]", json.dumps(configured, ensure_ascii=False))
        verdicts = []
        for begin, finish in candidate_windows(date.fromisoformat(cfg.window_end), candidates):
            report = window_report(conn, begin, finish)
            ok = (report["spanDays"] >= TBD1["min_span_days"]
                  and report["peakDays"] >= TBD1["min_peak_days"]
                  and report["explicitRatio"] >= TBD1["min_explicit_ratio"])
            verdicts.append({"window": f"{begin} ~ {finish}", "go": ok, **report})
            print(f"[candidate] {begin} ~ {finish} go={ok} {json.dumps(report, ensure_ascii=False)}")
    finally:
        conn.close()
    go = any(v["go"] for v in verdicts)
    print(f"\n[VERDICT] {'GO' if go else 'NO-GO'}（需 spanDays>=14、peakDays>=2、explicitRatio>=0.70；分桶≥100 需导出后再算）")
    if not go:
        print("[HINT] 先请业务确认窗口内峰值日；若近 8 周均无 2 个峰值日，TBD-1 只能记 blocked，不得放宽门槛。")
    return 0 if go else 3


def extract(cfg: Config, batch_dir: Path) -> int:
    conn = connect(cfg)
    try:
        notes = assert_read_only(conn)
        for note in notes:
            print(f"[READONLY] {note}")
        with conn.cursor() as cur:
            cur.execute(SQL_EXTRACT, (cfg.window_start, cfg.window_end))
            rows = cur.fetchall()
    finally:
        conn.close()

    batch_dir.mkdir(parents=True, exist_ok=True)
    csv_path = batch_dir / "raw.csv"
    with csv_path.open("w", encoding="utf-8", newline="") as handle:
        writer = csv.DictWriter(handle, fieldnames=COLUMNS)
        writer.writeheader()
        for row in rows:
            entity = str(row["entity_id"])
            if entity.upper().startswith(FORBIDDEN):
                raise SamplingError(f"源库出现探针行 entity_id={entity}：生产库不应有此类数据，先查清再导出")
            writer.writerow({
                "warehouse": cfg.warehouse,
                "entity_type": row["entity_type"],
                "entity_id": hashlib.sha256(entity.encode("utf-8")).hexdigest()[:16],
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
        "batchId": batch_dir.name,
        "sourceDb": f"{cfg.database}@{cfg.host}:{cfg.port}（生产只读）",
        "windowStart": cfg.window_start,
        "windowEnd": cfg.window_end,
        "extractedAt": datetime.now().astimezone().isoformat(timespec="seconds"),
        "extractedBy": f"harness/tools/prod_sampling.py ({cfg.user})",
        "approvalRef": "待填：生产只读采样审批单号",
        "sqlSha256": hashlib.sha256(SQL_EXTRACT.encode("utf-8")).hexdigest(),
        "columns": COLUMNS,
        "rowCount": len(rows),
        "csvSha256": digest,
        "desensitizeScriptSha256": hashlib.sha256(Path(__file__).read_bytes()).hexdigest(),
        "redactions": [
            "entity_id 取 sha256 前 16 位",
            "未采客户名/联系人/价格",
            "预测时长留空，由离线模型回算后补齐",
        ],
    }
    (batch_dir / "manifest.json").write_text(json.dumps(manifest, ensure_ascii=False, indent=2), encoding="utf-8")
    print(f"[EXTRACTED] {batch_dir} rows={len(rows)} csvSha256={digest}")
    return 0


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="生产只读采样（预检/导出）")
    sub = parser.add_subparsers(dest="command", required=True)
    for name in ("preflight", "extract"):
        item = sub.add_parser(name)
        item.add_argument("--config", required=True)
        if name == "preflight":
            item.add_argument("--candidates", type=int, default=4, help="向前回溯的候选 14 天窗口数")
        else:
            item.add_argument("--batch-id", required=True)
            item.add_argument("--out-root", default="harness/data")
    args = parser.parse_args(argv)
    try:
        cfg = load_config(Path(args.config))
        if args.command == "preflight":
            return preflight(cfg, args.candidates)
        return extract(cfg, Path(args.out_root) / args.batch_id)
    except SamplingError as exc:
        print(f"[REFUSED] {exc}")
        return 2


if __name__ == "__main__":
    sys.exit(main())
