#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""TBD-1 回放装载器：校验 provenance → 计算硬门槛 → 仅在全部达标时写入回测样本表。

设计原则（对应 harness/plans/M1b-exit-evidence-plan.md）：
- 只接受「脱敏真实业务数据」批次：manifest 必填，文件哈希与行数必须一致；
- 出现 PROBE / TEST- / F030-SEED / F002-FIX / DEV_ 前缀的行视为污染，整批拒绝；
- 预测时长必须由离线模型回算后随批次提供（列 predicted_duration_sec），
  本工具**绝不**用估算值填补，缺列即拒绝写入，只输出缺口报告。

用法：
    python harness/tools/replay_backtest.py --batch harness/data/<batch>
    python harness/tools/replay_backtest.py --batch harness/data/<batch> --write --dsn postgresql://...
"""

from __future__ import annotations

import argparse
import csv
import hashlib
import json
import sys
from dataclasses import dataclass, field
from datetime import date, datetime, timezone
from decimal import Decimal
from pathlib import Path

REQUIRED_MANIFEST = (
    "batchId",
    "sourceDb",
    "windowStart",
    "windowEnd",
    "extractedAt",
    "extractedBy",
    "approvalRef",
    "sqlSha256",
    "columns",
    "rowCount",
    "csvSha256",
)
REQUIRED_COLUMNS = (
    "entity_type",
    "stage",
    "attempt_seq",
    "complexity_bucket",
    "is_peak_day",
    "start_source",
    "occurred_at",
    "predicted_duration_sec",
    "actual_duration_sec",
)
FORBIDDEN_PREFIXES = ("PROBE", "TEST-", "F030-SEED", "F002-FIX", "DEV_")
MIN_SPAN_DAYS = 14
MIN_PEAK_DAYS = 2
MIN_BUCKET_SAMPLES = 100
MIN_EXPLICIT_RATIO = Decimal("0.70")
MAX_MAPE = Decimal("0.20")
BUCKETS = ("SIMPLE", "NORMAL", "COMPLEX")


class ReplayError(ValueError):
    """批次不可用。"""


@dataclass(frozen=True)
class Gap:
    name: str
    actual: str
    threshold: str

    def as_dict(self) -> dict:
        return {"name": self.name, "actual": self.actual, "threshold": self.threshold}


@dataclass
class ReplayReport:
    batch_id: str
    rows: int
    span_days: int
    peak_days: int
    explicit_ratio: Decimal
    bucket_samples: dict[str, int]
    bucket_mape: dict[str, Decimal | None]
    gaps: list[Gap] = field(default_factory=list)
    exhausted: bool = False

    @property
    def verdict(self) -> str:
        return "OK" if not self.gaps else "INSUFFICIENT"

    def as_dict(self) -> dict:
        return {
            "batchId": self.batch_id,
            "rows": self.rows,
            "spanDays": self.span_days,
            "peakDays": self.peak_days,
            "explicitScanRatio": str(self.explicit_ratio.quantize(Decimal("0.0001"))),
            "bucketSamples": self.bucket_samples,
            "bucketMape": {k: (None if v is None else str(v)) for k, v in self.bucket_mape.items()},
            "verdict": self.verdict,
            "gaps": [g.as_dict() for g in self.gaps],
        }


def _sha256(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as handle:
        for chunk in iter(lambda: handle.read(65536), b""):
            digest.update(chunk)
    return digest.hexdigest()


def _parse_date(value: str) -> date:
    return date.fromisoformat(value[:10])


def _parse_dt(value: str) -> datetime:
    moment = datetime.fromisoformat(value.replace("Z", "+00:00"))
    return moment if moment.tzinfo else moment.replace(tzinfo=timezone.utc)


def _decimal(value: str | None) -> Decimal | None:
    if value is None or str(value).strip() == "":
        return None
    try:
        return Decimal(str(value).strip())
    except Exception:  # noqa: BLE001 - 脏值按缺值处理，由缺口报告兜住
        return None


def load_manifest(batch_dir: Path) -> dict:
    manifest_path = batch_dir / "manifest.json"
    if not manifest_path.is_file():
        raise ReplayError(f"缺少 manifest.json：{manifest_path}")
    manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
    missing = [key for key in REQUIRED_MANIFEST if not manifest.get(key)]
    if missing:
        raise ReplayError(f"manifest 缺字段：{', '.join(missing)}")
    csv_path = batch_dir / "raw.csv"
    if not csv_path.is_file():
        raise ReplayError(f"缺少 raw.csv：{csv_path}")
    if _sha256(csv_path) != manifest["csvSha256"]:
        raise ReplayError("raw.csv 哈希与 manifest 不一致：批次被改动")
    return manifest


def load_rows(batch_dir: Path, manifest: dict) -> list[dict]:
    with (batch_dir / "raw.csv").open(encoding="utf-8-sig", newline="") as handle:
        reader = csv.DictReader(handle)
        columns = [name.strip() for name in (reader.fieldnames or [])]
        missing = [name for name in REQUIRED_COLUMNS if name not in columns]
        if missing:
            raise ReplayError(f"raw.csv 缺列：{', '.join(missing)}")
        rows = [{(k or "").strip(): (v or "").strip() for k, v in row.items()} for row in reader]
    if len(rows) != int(manifest["rowCount"]):
        raise ReplayError(f"行数与 manifest 不符：csv={len(rows)} manifest={manifest['rowCount']}")
    return rows


def reject_contaminated(rows: list[dict]) -> None:
    for index, row in enumerate(rows, start=1):
        for key in ("entity_id", "entity_key", "biz_key_raw", "note"):
            value = (row.get(key) or "").upper()
            if value and value.startswith(FORBIDDEN_PREFIXES):
                raise ReplayError(f"第 {index} 行 {key}={value} 是探针/dev 数据，整批拒绝")


def build_report(rows: list[dict], batch_id: str) -> ReplayReport:
    dates: list[date] = []
    peak_days: set[date] = set()
    explicit = 0
    usable = 0
    counts = {bucket: 0 for bucket in BUCKETS}
    mape_sum = {bucket: Decimal(0) for bucket in BUCKETS}

    for row in rows:
        moment = _parse_dt(row["occurred_at"])
        day = moment.date()
        dates.append(day)
        if str(row.get("is_peak_day", "")).strip() in {"1", "true", "True"}:
            peak_days.add(day)
        if (row.get("start_source") or "").strip().upper() == "EXPLICIT_SCAN":
            explicit += 1
        predicted = _decimal(row.get("predicted_duration_sec"))
        actual = _decimal(row.get("actual_duration_sec"))
        if predicted is None or actual is None or actual <= 0:
            continue
        bucket = (row.get("complexity_bucket") or "").strip().upper()
        if bucket not in BUCKETS:
            continue
        usable += 1
        counts[bucket] += 1
        mape_sum[bucket] += abs(predicted - actual) / actual

    span = (max(dates) - min(dates)).days + 1 if dates else 0
    ratio = (Decimal(explicit) / Decimal(len(rows))) if rows else Decimal(0)
    mape = {b: (mape_sum[b] / counts[b] if counts[b] else None) for b in BUCKETS}
    report = ReplayReport(
        batch_id=batch_id,
        rows=len(rows),
        span_days=span,
        peak_days=len(peak_days),
        explicit_ratio=ratio,
        bucket_samples=counts,
        bucket_mape=mape,
    )
    if usable == 0:
        report.gaps.append(Gap("可用样本（预测+实际）", "0", ">0"))
    if span < MIN_SPAN_DAYS:
        report.gaps.append(Gap("观测跨度（天）", str(span), f">={MIN_SPAN_DAYS}"))
    if report.peak_days < MIN_PEAK_DAYS:
        report.gaps.append(Gap("峰值日（天）", str(report.peak_days), f">={MIN_PEAK_DAYS}"))
    if ratio < MIN_EXPLICIT_RATIO:
        report.gaps.append(
            Gap("显式扫描占比", str(ratio.quantize(Decimal("0.0001"))), f">={MIN_EXPLICIT_RATIO}")
        )
    for bucket in BUCKETS:
        if counts[bucket] < MIN_BUCKET_SAMPLES:
            report.gaps.append(Gap(f"{bucket} 桶样本", str(counts[bucket]), f">={MIN_BUCKET_SAMPLES}"))
        elif mape[bucket] is not None and mape[bucket] > MAX_MAPE:
            report.gaps.append(Gap(f"{bucket} 桶 MAPE", str(mape[bucket].quantize(Decimal("0.0001"))), f"<={MAX_MAPE}"))
    return report


def write_samples(rows: list[dict], dsn: str) -> int:
    import psycopg  # 延迟导入：报表模式不需要 PG

    written = 0
    with psycopg.connect(dsn) as conn, conn.cursor() as cur:
        for row in rows:
            predicted = _decimal(row.get("predicted_duration_sec"))
            actual = _decimal(row.get("actual_duration_sec"))
            if predicted is None or actual is None or actual <= 0:
                continue
            cur.execute(
                """
                INSERT INTO wms_agent.agent_s1_backtest_samples
                    (warehouse, entity_type, entity_id, stage, attempt_seq, complexity_bucket,
                     predicted_duration_sec, actual_duration_sec, is_peak_day, model_version,
                     start_source, occurred_at, policy_hash)
                VALUES (%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s)
                ON CONFLICT (warehouse, entity_type, entity_id, stage, attempt_seq) DO NOTHING
                """,
                (
                    row["warehouse"],
                    row["entity_type"],
                    row["entity_id"],
                    row["stage"],
                    int(row["attempt_seq"]),
                    (row.get("complexity_bucket") or "NORMAL").upper(),
                    predicted,
                    actual,
                    str(row.get("is_peak_day", "")).strip() in {"1", "true", "True"},
                    row.get("model_version") or "replay",
                    (row.get("start_source") or "").strip().upper(),
                    _parse_dt(row["occurred_at"]),
                    row.get("policy_hash") or "",
                ),
            )
            written += cur.rowcount
    return written


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="TBD-1 回放装载器（先校验后写库）")
    parser.add_argument("--batch", required=True, help="批次目录（含 manifest.json 与 raw.csv）")
    parser.add_argument("--write", action="store_true", help="全部达标时写入 agent_s1_backtest_samples")
    parser.add_argument("--dsn", default="", help="写入用的 PG DSN")
    parser.add_argument("--json-out", default="", help="把报告写到指定 JSON 文件")
    args = parser.parse_args(argv)

    try:
        batch_dir = Path(args.batch)
        manifest = load_manifest(batch_dir)
        rows = load_rows(batch_dir, manifest)
        reject_contaminated(rows)
        report = build_report(rows, manifest["batchId"])
    except ReplayError as exc:
        print(f"[REJECTED] {exc}")
        return 2

    payload = report.as_dict()
    print(json.dumps(payload, ensure_ascii=False, indent=2))
    if args.json_out:
        Path(args.json_out).write_text(json.dumps(payload, ensure_ascii=False, indent=2), encoding="utf-8")

    if not args.write:
        print(f"[DRY-RUN] verdict={report.verdict} gaps={len(report.gaps)}")
        return 0 if report.verdict == "OK" else 3
    if report.verdict != "OK":
        print(f"[REFUSED] 门槛未达标，拒绝写库（缺口 {len(report.gaps)} 项）")
        return 3
    if not args.dsn:
        print("[REFUSED] --write 需要 --dsn")
        return 4
    written = write_samples(rows, args.dsn)
    print(f"[WRITTEN] {written} 行写入 agent_s1_backtest_samples")
    return 0


if __name__ == "__main__":
    sys.exit(main())
