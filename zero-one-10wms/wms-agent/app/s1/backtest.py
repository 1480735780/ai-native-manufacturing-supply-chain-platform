"""TBD-1 轴一退出证据评估（只读，纯函数）。

设计文档 §4.2 TBD-1：轴一速度依赖预测要退出「冷启动乐观估计」，必须凑齐
- `explicit_scan_ratio >= 0.70`（真实测量样本里显式扫描的占比）；
- 观测跨度 >= 14 天，其中 `is_peak_day` 的天数 >= 2；
- `SIMPLE/NORMAL/COMPLEX` 每个复杂度桶实际样本 n >= 100，且 `MAPE < 0.20`。

这里只做「拿现有样本算退出证据」，不写库、不改预测模型——凑不齐就如实说缺什么，
避免用乐观估计冒充已校准。
"""

from __future__ import annotations

from dataclasses import dataclass
from datetime import datetime
from decimal import Decimal
from statistics import mean
from typing import Any, Iterable, Mapping, Sequence

EXPLICIT_SCAN = "EXPLICIT_SCAN"
BUCKETS = ("SIMPLE", "NORMAL", "COMPLEX")
MIN_BUCKET_SAMPLES = 100
MIN_SPAN_DAYS = 14
MIN_PEAK_DAYS = 2
MIN_EXPLICIT_RATIO = Decimal("0.70")
MAX_MAPE = Decimal("0.20")

STATUS_OK = "OK"
STATUS_INSUFFICIENT = "INSUFFICIENT"
STATUS_FAIL = "FAIL"


class BacktestError(ValueError):
    """回测样本或参数不合法。"""


@dataclass(frozen=True)
class Check:
    name: str
    status: str
    actual: Any
    threshold: Any
    detail: str

    def as_dict(self) -> dict[str, Any]:
        return {
            "name": self.name,
            "status": self.status,
            "actual": self.actual,
            "threshold": self.threshold,
            "detail": self.detail,
        }


@dataclass(frozen=True)
class BucketStats:
    bucket: str
    samples: int
    mape: Decimal | None

    def as_dict(self) -> dict[str, Any]:
        return {
            "bucket": self.bucket,
            "samples": self.samples,
            "mape": None if self.mape is None else float(self.mape),
        }


@dataclass(frozen=True)
class ExitEvidence:
    warehouse: str
    status: str
    samples: int
    span_days: int
    peak_days: int
    explicit_scan_ratio: Decimal | None
    buckets: tuple[BucketStats, ...]
    checks: tuple[Check, ...]
    reasons: tuple[str, ...]

    def as_dict(self) -> dict[str, Any]:
        return {
            "warehouse": self.warehouse,
            "status": self.status,
            "samples": self.samples,
            "spanDays": self.span_days,
            "peakDays": self.peak_days,
            "explicitScanRatio": None if self.explicit_scan_ratio is None else float(self.explicit_scan_ratio),
            "buckets": [bucket.as_dict() for bucket in self.buckets],
            "checks": [check.as_dict() for check in self.checks],
            "reasons": list(self.reasons),
        }


def _decimal(value: Any) -> Decimal | None:
    if value is None:
        return None
    if isinstance(value, Decimal):
        return value
    try:
        return Decimal(str(value))
    except (ArithmeticError, ValueError) as exc:
        raise BacktestError(f"数值无法解析：{value!r}") from exc


def _occurred_at(row: Mapping[str, Any]) -> datetime:
    value = row.get("occurred_at")
    if isinstance(value, datetime):
        return value
    raise BacktestError("回测样本缺少 occurred_at")


def _usable(row: Mapping[str, Any]) -> tuple[Decimal, Decimal] | None:
    predicted = _decimal(row.get("predicted_duration_sec"))
    actual = _decimal(row.get("actual_duration_sec"))
    if predicted is None or actual is None or actual <= 0:
        return None
    return predicted, actual


def bucket_stats(rows: Iterable[Mapping[str, Any]]) -> tuple[BucketStats, ...]:
    """按复杂度桶算样本数与 MAPE（只统计 predicted/actual 都齐、actual > 0 的行）。"""
    grouped: dict[str, list[Decimal]] = {bucket: [] for bucket in BUCKETS}
    for row in rows:
        bucket = str(row.get("complexity_bucket") or "").upper()
        if bucket not in grouped:
            continue
        pair = _usable(row)
        if pair is None:
            continue
        predicted, actual = pair
        grouped[bucket].append(abs(predicted - actual) / actual)
    stats = []
    for bucket in BUCKETS:
        errors = grouped[bucket]
        stats.append(
            BucketStats(
                bucket=bucket,
                samples=len(errors),
                mape=Decimal(repr(round(float(mean(errors)), 6))) if errors else None,
            )
        )
    return tuple(stats)


def evaluate_exit_evidence(
    rows: Sequence[Mapping[str, Any]],
    *,
    warehouse: str,
    min_bucket_samples: int = MIN_BUCKET_SAMPLES,
    min_span_days: int = MIN_SPAN_DAYS,
    min_peak_days: int = MIN_PEAK_DAYS,
    min_explicit_ratio: Decimal = MIN_EXPLICIT_RATIO,
    max_mape: Decimal = MAX_MAPE,
) -> ExitEvidence:
    """按 §4.2 TBD-1 口径给出退出证据与缺什么。"""
    if not warehouse:
        raise BacktestError("warehouse 不能为空")
    if min_bucket_samples <= 0 or min_span_days <= 0 or min_peak_days <= 0:
        raise BacktestError("阈值必须为正整数")
    if not (Decimal("0") <= min_explicit_ratio <= Decimal("1")):
        raise BacktestError("explicit_scan_ratio 阈值必须在 0~1 之间")
    if max_mape <= 0:
        raise BacktestError("MAPE 阈值必须为正")

    dates = sorted({_occurred_at(row).date() for row in rows})
    span_days = 0 if not dates else (dates[-1] - dates[0]).days + 1
    peak_days = len({_occurred_at(row).date() for row in rows if row.get("is_peak_day")})

    measured = [_usable(row) is not None for row in rows]
    measured_rows = [row for row, ok in zip(rows, measured) if ok]
    explicit = sum(1 for row in measured_rows if str(row.get("start_source") or "").upper() == EXPLICIT_SCAN)
    ratio = Decimal(explicit) / Decimal(len(measured_rows)) if measured_rows else None

    buckets = bucket_stats(rows)
    checks: list[Check] = []
    reasons: list[str] = []

    checks.append(
        Check(
            name="explicit_scan_ratio",
            status=STATUS_OK if ratio is not None and ratio >= min_explicit_ratio else (STATUS_INSUFFICIENT if ratio is None else STATUS_FAIL),
            actual=None if ratio is None else float(ratio),
            threshold=float(min_explicit_ratio),
            detail="真实测量样本里显式扫描占比",
        )
    )
    checks.append(
        Check(
            name="observation_span",
            status=STATUS_OK if span_days >= min_span_days else STATUS_INSUFFICIENT,
            actual=span_days,
            threshold=min_span_days,
            detail="首末样本跨度（自然日）",
        )
    )
    checks.append(
        Check(
            name="peak_days",
            status=STATUS_OK if peak_days >= min_peak_days else STATUS_INSUFFICIENT,
            actual=peak_days,
            threshold=min_peak_days,
            detail="覆盖大促/峰值日的天数",
        )
    )
    for stat in buckets:
        if stat.samples < min_bucket_samples:
            checks.append(
                Check(
                    name=f"bucket_samples:{stat.bucket}",
                    status=STATUS_INSUFFICIENT,
                    actual=stat.samples,
                    threshold=min_bucket_samples,
                    detail="该复杂度桶可用样本不足",
                )
            )
            reasons.append(f"{stat.bucket} 桶样本 {stat.samples} < {min_bucket_samples}")
        elif stat.mape is None:
            checks.append(
                Check(
                    name=f"bucket_mape:{stat.bucket}",
                    status=STATUS_INSUFFICIENT,
                    actual=None,
                    threshold=float(max_mape),
                    detail="无法计算 MAPE",
                )
            )
        else:
            ok = stat.mape < max_mape
            checks.append(
                Check(
                    name=f"bucket_mape:{stat.bucket}",
                    status=STATUS_OK if ok else STATUS_FAIL,
                    actual=float(stat.mape),
                    threshold=float(max_mape),
                    detail="MAPE = mean(|预测-实际|/实际)",
                )
            )
            if not ok:
                reasons.append(f"{stat.bucket} 桶 MAPE {stat.mape} ≥ {max_mape}")

    if ratio is None:
        reasons.append("没有带预测与实际时长的样本，无法计算显式扫描占比")
    elif ratio < min_explicit_ratio:
        reasons.append(f"显式扫描占比 {ratio} < {min_explicit_ratio}")
    if span_days < min_span_days:
        reasons.append(f"观测跨度 {span_days} 天 < {min_span_days} 天")
    if peak_days < min_peak_days:
        reasons.append(f"峰值日 {peak_days} 天 < {min_peak_days} 天")

    if any(check.status == STATUS_FAIL for check in checks):
        status = STATUS_FAIL
    elif any(check.status == STATUS_INSUFFICIENT for check in checks):
        status = STATUS_INSUFFICIENT
    else:
        status = STATUS_OK

    return ExitEvidence(
        warehouse=warehouse,
        status=status,
        samples=len(rows),
        span_days=span_days,
        peak_days=peak_days,
        explicit_scan_ratio=ratio,
        buckets=buckets,
        checks=tuple(checks),
        reasons=tuple(reasons),
    )
