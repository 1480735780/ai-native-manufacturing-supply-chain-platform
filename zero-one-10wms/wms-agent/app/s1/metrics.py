"""每日 12 项 KPI 聚合（设计文档 v2.3-rc1 §4.3）。

口径原则：
- 只从 PG 里已经存在的事实计算；依赖 M2 库存账本/资金口径、或当前表里还没有
  标记字段的指标，如实记 ``UNMEASURED`` 并在 ``reason`` 里写明缺什么，不用 0 或
  估计值冒充。
- 设计明确要求「对照组该班次样本 n < 10 标 INSUFFICIENT_CONTROL」，这里照做。
- 12 个键必须全部出现在 ``agent_s1_metric_daily.metrics``（V018 有 CHECK 约束），
  所以每个键都有一条结果，只是状态不同。
"""

from __future__ import annotations

from dataclasses import dataclass, field
from datetime import date
from statistics import fmean
from typing import Any, Mapping, Sequence

KPI_KEYS: tuple[str, ...] = (
    "soft_heartbeat_fp_rate",
    "decision_adoption_rate",
    "cooldown_repeat_rate",
    "p0_mtta_sec",
    "p0_mttr_sec",
    "net_heal_rate",
    "damping_and_oscillation",
    "r3_timeout_fallback_ratio",
    "verify_fail_ratio",
    "reservation_pair",
    "expiry_health",
    "penalty_per_10k_orders",
)

STATUS_OK = "OK"
STATUS_INSUFFICIENT = "INSUFFICIENT"
STATUS_INSUFFICIENT_CONTROL = "INSUFFICIENT_CONTROL"
STATUS_UNMEASURED = "UNMEASURED"

# 观测指标不属于设计文档 §4.3 的 12 项 KPI（V018 的 CHECK 固定了那 12 个键），
# 单独放在 metrics JSON 的 "observations" 命名空间里，避免与设计 KPI 混淆。
OBSERVATION_KEYS: tuple[str, ...] = ("channel_mapping",)

CHANNEL_UNKNOWN_TARGET = "≤ 10%（影子期目标，待业务确认）"

TARGETS: Mapping[str, str] = {
    "soft_heartbeat_fp_rate": "< 8%（月 n ≥ 30）",
    "decision_adoption_rate": "≥ 80%",
    "cooldown_repeat_rate": "= 0%",
    "p0_mtta_sec": "≤ 300s",
    "p0_mttr_sec": "≤ 1500s",
    "net_heal_rate": "≥ 40%",
    "damping_and_oscillation": "全局单拍改判 ≤ 10% / 局部 ≤ 15% / 调岗震荡熔断 < 5% 班次",
    "r3_timeout_fallback_ratio": "< 5%",
    "verify_fail_ratio": "< 15%",
    "reservation_pair": "命中率 80%~92% 且高门槛缺供率 < 3% 且 TTL 呆滞率 < 2%",
    "expiry_health": "T+60 覆盖 ≥ 80% / T+120 ≥ 90% 且清货挽回率 ≥ 70%",
    "penalty_per_10k_orders": "较基线下降 ≥ 30%",
}

MIN_CONTROL_SAMPLES = 10
MIN_SOFT_HEARTBEAT_CARDS = 30


class MetricsError(ValueError):
    """KPI 聚合的参数或口径错误。"""


@dataclass(frozen=True)
class Kpi:
    """单项 KPI 结果：值 + 状态 + 目标 + 不可计算时的原因。"""

    value: float | int | dict[str, Any] | None
    status: str
    target: str
    reason: str | None = None

    def as_dict(self) -> dict[str, Any]:
        payload: dict[str, Any] = {
            "value": self.value,
            "status": self.status,
            "target": self.target,
        }
        if self.reason:
            payload["reason"] = self.reason
        return payload


@dataclass(frozen=True)
class DayCounts:
    """一天里从 PG 取到的原始计数；``None`` 表示本次没采集该维度。"""

    cards_total: int | None = None
    cards_by_priority: Mapping[str, int] = field(default_factory=dict)
    cards_by_state: Mapping[str, int] = field(default_factory=dict)
    r3_cards: int | None = None
    fallback_cards: int | None = None
    verifying_cards: int | None = None
    escalated_relapse_cards: int | None = None
    approve_events: int | None = None
    reject_events: int | None = None
    reject_categories: Mapping[str, int] = field(default_factory=dict)
    p0_mtta_samples: Sequence[float] = ()
    p0_mttr_samples: Sequence[float] = ()
    cooldown_windows: int | None = None
    cooldown_repeats: int | None = None
    control_cohorts: Mapping[str, tuple[int, int, int, int]] = field(default_factory=dict)
    red_light_cards: int | None = None
    false_positive_marks: int | None = None
    damping_global_peak: float | None = None
    damping_local_peak: float | None = None
    oscillation_shifts: int | None = None
    total_shifts: int | None = None
    reservation_hit_rate: float | None = None
    reservation_high_gate_shortage: float | None = None
    reservation_ttl_idle: float | None = None
    expiry_coverage_t60: float | None = None
    expiry_coverage_t120: float | None = None
    expiry_clearance_recovery: float | None = None
    penalty_total: float | None = None
    orders_total: int | None = None
    # 渠道映射观测（F-036/F-037）：抽检样本的渠道来源留痕情况。
    audit_samples: int | None = None
    audit_rule_evaluated_samples: int | None = None
    audit_unmapped_samples: int | None = None
    audit_high_gate_samples: int | None = None
    audit_reviewed_samples: int | None = None
    audit_batches: int | None = None


@dataclass(frozen=True)
class DailyMetrics:
    """某仓某日的 12 项 KPI 集合（外加可选的运营观测指标）。"""

    metric_date: date
    warehouse: str
    timezone: str
    kpis: Mapping[str, Kpi]
    observations: Mapping[str, Any] = field(default_factory=dict)

    def __post_init__(self) -> None:
        if not isinstance(self.metric_date, date):
            raise MetricsError("metric_date 必须是 date")
        if not self.warehouse:
            raise MetricsError("warehouse 不能为空")
        missing = [key for key in KPI_KEYS if key not in self.kpis]
        if missing:
            raise MetricsError(f"缺少 KPI 键：{','.join(missing)}")
        unknown = [key for key in self.kpis if key not in KPI_KEYS]
        if unknown:
            raise MetricsError(f"未知 KPI 键：{','.join(unknown)}")
        unknown_observations = [key for key in self.observations if key not in OBSERVATION_KEYS]
        if unknown_observations:
            raise MetricsError(f"未知观测指标键：{','.join(unknown_observations)}")

    def metrics_payload(self) -> dict[str, Any]:
        """写入 ``agent_s1_metric_daily.metrics`` 的 JSON。

        12 项设计 KPI 是顶层键（V018 的 CHECK 约束要求它们都在）；观测指标放在
        顶层 ``observations`` 命名空间里，多一个键不影响 CHECK。
        """
        payload: dict[str, Any] = {key: self.kpis[key].as_dict() for key in KPI_KEYS}
        if self.observations:
            payload["observations"] = dict(self.observations)
        return payload

    def as_dict(self) -> dict[str, Any]:
        payload = {
            "metricDate": self.metric_date.isoformat(),
            "warehouse": self.warehouse,
            "timezone": self.timezone,
            "metrics": self.metrics_payload(),
        }
        if self.observations:
            payload["observations"] = dict(self.observations)
        return payload


def _ratio(numerator: int | float | None, denominator: int | float | None) -> float | None:
    if numerator is None or denominator in (None, 0):
        return None
    return round(float(numerator) / float(denominator), 6)


def _mean(samples: Sequence[float]) -> float | None:
    values = [float(item) for item in samples if item is not None]
    if not values:
        return None
    return round(fmean(values), 2)


def _kpi(key: str, value: float | int | dict[str, Any] | None, status: str, reason: str | None = None) -> Kpi:
    return Kpi(value=value, status=status, target=TARGETS[key], reason=reason)


def _soft_heartbeat(counts: DayCounts) -> Kpi:
    key = "soft_heartbeat_fp_rate"
    if counts.red_light_cards is None or counts.false_positive_marks is None:
        return _kpi(
            key,
            None,
            STATUS_UNMEASURED,
            "缺「误报核销」标记：card_events 还没有人工核销动作，无法区分真停摆与误报",
        )
    if counts.red_light_cards < MIN_SOFT_HEARTBEAT_CARDS:
        return _kpi(
            key,
            _ratio(counts.false_positive_marks, counts.red_light_cards),
            STATUS_INSUFFICIENT,
            f"红灯停摆卡 {counts.red_light_cards} 张，月样本需 ≥ {MIN_SOFT_HEARTBEAT_CARDS}",
        )
    return _kpi(key, _ratio(counts.false_positive_marks, counts.red_light_cards), STATUS_OK)


def _decision_adoption(counts: DayCounts) -> Kpi:
    key = "decision_adoption_rate"
    if counts.approve_events is None or counts.reject_events is None:
        return _kpi(key, None, STATUS_UNMEASURED, "缺人工批准/驳回事件计数")
    denominator = counts.approve_events + counts.reject_events
    if denominator == 0:
        return _kpi(key, None, STATUS_INSUFFICIENT, "当日没有人工批准或驳回动作")
    return _kpi(key, _ratio(counts.approve_events, denominator), STATUS_OK)


def _cooldown_repeat(counts: DayCounts) -> Kpi:
    key = "cooldown_repeat_rate"
    if counts.cooldown_windows is None or counts.cooldown_repeats is None:
        return _kpi(key, None, STATUS_UNMEASURED, "缺冷却窗口计数")
    if counts.cooldown_windows == 0:
        return _kpi(key, None, STATUS_INSUFFICIENT, "当日没有进入冷却的卡片")
    return _kpi(key, _ratio(counts.cooldown_repeats, counts.cooldown_windows), STATUS_OK)


def _latency(key: str, samples: Sequence[float], *, insufficient: str) -> Kpi:
    value = _mean(samples)
    if value is None:
        return _kpi(key, None, STATUS_INSUFFICIENT, insufficient)
    return _kpi(key, value, STATUS_OK)


def _net_heal(counts: DayCounts) -> Kpi:
    key = "net_heal_rate"
    if not counts.control_cohorts:
        return _kpi(
            key,
            None,
            STATUS_INSUFFICIENT_CONTROL,
            "没有对照组样本（agent_s1_verify_samples 为空）",
        )
    total_samples = sum(
        intervened_n + control_n for intervened_n, _, control_n, _ in counts.control_cohorts.values()
    )
    control_samples = sum(control_n for _, _, control_n, _ in counts.control_cohorts.values())
    if total_samples == 0 or control_samples < MIN_CONTROL_SAMPLES:
        return _kpi(
            key,
            None,
            STATUS_INSUFFICIENT_CONTROL,
            f"对照组样本 {control_samples} < {MIN_CONTROL_SAMPLES}，按设计不计算净自愈率",
        )
    weighted = 0.0
    detail: dict[str, Any] = {}
    for cohort, (intervened_n, intervened_rec, control_n, control_rec) in sorted(counts.control_cohorts.items()):
        if intervened_n == 0 or control_n == 0:
            continue
        weight = (intervened_n + control_n) / total_samples
        p_intervened = intervened_rec / intervened_n
        p_control = control_rec / control_n
        contribution = weight * (p_intervened - p_control)
        weighted += contribution
        detail[cohort] = {
            "weight": round(weight, 6),
            "intervenedRate": round(p_intervened, 6),
            "controlRate": round(p_control, 6),
            "contribution": round(contribution, 6),
        }
    if not detail:
        return _kpi(key, None, STATUS_INSUFFICIENT_CONTROL, "对照组与干预组样本不齐，无法配对")
    return _kpi(key, {"netHealRate": round(weighted, 6), "cohorts": detail}, STATUS_OK)


def _damping(counts: DayCounts) -> Kpi:
    key = "damping_and_oscillation"
    if (
        counts.damping_global_peak is None
        or counts.damping_local_peak is None
        or counts.oscillation_shifts is None
        or counts.total_shifts is None
    ):
        return _kpi(
            key,
            None,
            STATUS_UNMEASURED,
            "阻尼判定结果与调岗震荡班次未落库（当前只在 tick 内存里算），需补事件表后才能按日聚合",
        )
    oscillation_rate = _ratio(counts.oscillation_shifts, counts.total_shifts)
    ok = (
        counts.damping_global_peak <= 0.10
        and counts.damping_local_peak <= 0.15
        and (oscillation_rate is None or oscillation_rate < 0.05)
    )
    return _kpi(
        key,
        {
            "globalPeak": round(counts.damping_global_peak, 6),
            "localPeak": round(counts.damping_local_peak, 6),
            "oscillationShiftRate": oscillation_rate,
            "withinLimit": ok,
        },
        STATUS_OK,
    )


def _r3_fallback(counts: DayCounts) -> Kpi:
    key = "r3_timeout_fallback_ratio"
    if counts.r3_cards is None or counts.fallback_cards is None:
        return _kpi(key, None, STATUS_UNMEASURED, "缺 R3 卡数或兜底触发数")
    if counts.r3_cards == 0:
        return _kpi(key, None, STATUS_INSUFFICIENT, "当日没有 R3 卡")
    return _kpi(key, _ratio(counts.fallback_cards, counts.r3_cards), STATUS_OK)


def _verify_fail(counts: DayCounts) -> Kpi:
    key = "verify_fail_ratio"
    if counts.verifying_cards is None or counts.escalated_relapse_cards is None:
        return _kpi(key, None, STATUS_UNMEASURED, "缺进入 VERIFYING 的卡数或复发数")
    if counts.verifying_cards == 0:
        return _kpi(key, None, STATUS_INSUFFICIENT, "当日没有进入回检的卡片")
    return _kpi(key, _ratio(counts.escalated_relapse_cards, counts.verifying_cards), STATUS_OK)


def _reservation(counts: DayCounts) -> Kpi:
    key = "reservation_pair"
    values = (
        counts.reservation_hit_rate,
        counts.reservation_high_gate_shortage,
        counts.reservation_ttl_idle,
    )
    if any(value is None for value in values):
        return _kpi(
            key,
            None,
            STATUS_UNMEASURED,
            "依赖 M2 库存账本（预留池命中/缺供/TTL 呆滞），M2 冻结中",
        )
    hit_rate, shortage, idle = values
    ok = 0.80 <= hit_rate <= 0.92 and shortage < 0.03 and idle < 0.02
    return _kpi(
        key,
        {
            "hitRate": hit_rate,
            "highGateShortageRate": shortage,
            "ttlIdleRate": idle,
            "withinLimit": ok,
        },
        STATUS_OK,
    )


def _expiry_health(counts: DayCounts) -> Kpi:
    key = "expiry_health"
    values = (
        counts.expiry_coverage_t60,
        counts.expiry_coverage_t120,
        counts.expiry_clearance_recovery,
    )
    if any(value is None for value in values):
        return _kpi(
            key,
            None,
            STATUS_UNMEASURED,
            "依赖效期批次货值与清货挽回结果（M2 口径），当前只有批次档位没有货值",
        )
    t60, t120, recovery = values
    ok = t60 >= 0.80 and t120 >= 0.90 and recovery >= 0.70
    return _kpi(
        key,
        {
            "coverageT60": t60,
            "coverageT120": t120,
            "clearanceRecovery": recovery,
            "withinLimit": ok,
        },
        STATUS_OK,
    )


def _penalty(counts: DayCounts) -> Kpi:
    key = "penalty_per_10k_orders"
    if counts.penalty_total is None or counts.orders_total is None:
        return _kpi(
            key,
            None,
            STATUS_UNMEASURED,
            "罚金总额与单量来自资金/订单域，S1 当前没有接入这两张源表",
        )
    if counts.orders_total == 0:
        return _kpi(key, None, STATUS_INSUFFICIENT, "当日没有订单量")
    per_10k = round(counts.penalty_total / (counts.orders_total / 10000), 2)
    return _kpi(
        key,
        {
            "per10kOrders": per_10k,
            "rejectCategories": dict(sorted(counts.reject_categories.items())),
        },
        STATUS_OK,
    )


def _channel_mapping(counts: DayCounts) -> dict[str, Any] | None:
    """抽检样本的渠道映射观测（影子期监控用，不属于设计要求集的 12 项 KPI）。

    只有当天真的建过抽检批次才有意义；没采到计数（``audit_samples is None``）
    返回 ``None``，由调用方决定不写这个观测键。
    """
    if counts.audit_samples is None:
        return None
    samples = int(counts.audit_samples)
    unmapped = int(counts.audit_unmapped_samples or 0)
    rule_evaluated = counts.audit_rule_evaluated_samples
    observation: dict[str, Any] = {
        "samples": samples,
        "unmapped": unmapped,
        "target": CHANNEL_UNKNOWN_TARGET,
    }
    if rule_evaluated is not None:
        observation["ruleEvaluated"] = int(rule_evaluated)
        observation["configMapEvaluated"] = max(0, samples - int(rule_evaluated))
    if counts.audit_high_gate_samples is not None:
        observation["highGateSamples"] = int(counts.audit_high_gate_samples)
    if counts.audit_reviewed_samples is not None:
        observation["reviewed"] = int(counts.audit_reviewed_samples)
    if counts.audit_batches is not None:
        observation["batches"] = int(counts.audit_batches)
    if samples == 0:
        observation["status"] = STATUS_INSUFFICIENT
        observation["reason"] = "当日没有抽检样本，渠道未映射占比无从计算"
        return observation
    ratio = round(unmapped / samples, 6)
    observation["unknownRatio"] = ratio
    if rule_evaluated is None:
        observation["status"] = STATUS_UNMEASURED
        observation["reason"] = "抽检样本没有渠道来源留痕（attributes.channelSource 缺失）"
        return observation
    observation["status"] = STATUS_OK
    if ratio > 0.10:
        observation["reason"] = f"未映射占比 {ratio:.4f} 高于影子期目标 0.10，需业务补规则或确认兜底"
    return observation


def evaluate_day(
    metric_date: date,
    warehouse: str,
    *,
    counts: DayCounts,
    timezone: str = "Asia/Shanghai",
) -> DailyMetrics:
    """把一天的原始计数折算成 12 项 KPI（纯函数，不做 I/O）。"""
    kpis: dict[str, Kpi] = {
        "soft_heartbeat_fp_rate": _soft_heartbeat(counts),
        "decision_adoption_rate": _decision_adoption(counts),
        "cooldown_repeat_rate": _cooldown_repeat(counts),
        "p0_mtta_sec": _latency("p0_mtta_sec", counts.p0_mtta_samples, insufficient="当日没有 P0 卡的认领/批准动作"),
        "p0_mttr_sec": _latency("p0_mttr_sec", counts.p0_mttr_samples, insufficient="当日没有自愈关闭的 P0 卡"),
        "net_heal_rate": _net_heal(counts),
        "damping_and_oscillation": _damping(counts),
        "r3_timeout_fallback_ratio": _r3_fallback(counts),
        "verify_fail_ratio": _verify_fail(counts),
        "reservation_pair": _reservation(counts),
        "expiry_health": _expiry_health(counts),
        "penalty_per_10k_orders": _penalty(counts),
    }
    observations: dict[str, Any] = {}
    channel_mapping = _channel_mapping(counts)
    if channel_mapping is not None:
        observations["channel_mapping"] = channel_mapping
    return DailyMetrics(
        metric_date=metric_date,
        warehouse=warehouse,
        timezone=timezone,
        kpis=kpis,
        observations=observations,
    )


def summarize_day(metrics: DailyMetrics) -> dict[str, Any]:
    """给端点/日志用的一行摘要：各状态计数 + 达标与否。"""
    status_counts: dict[str, int] = {}
    for kpi in metrics.kpis.values():
        status_counts[kpi.status] = status_counts.get(kpi.status, 0) + 1
    return {
        "metricDate": metrics.metric_date.isoformat(),
        "warehouse": metrics.warehouse,
        "statusCounts": status_counts,
        "measured": status_counts.get(STATUS_OK, 0),
        "unmeasured": status_counts.get(STATUS_UNMEASURED, 0),
        "insufficient": status_counts.get(STATUS_INSUFFICIENT, 0)
        + status_counts.get(STATUS_INSUFFICIENT_CONTROL, 0),
    }
