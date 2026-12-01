"""S1 TBD-3 抽检协议：分层抽样、双人复核判定与达标计算（纯函数，无 I/O）。

设计口径（设计文档 v2.3-rc1 §4.2 TBD-3）：
- 分层随机抽 200 单，其中「京东 + 猫超」占比 ≥ 40%；
- 双人复核，总准确率 ≥ 98%，高门槛识别率 ≥ 99%；
- 叠加连续 7 天影子观察，期间不得出现严重漏保护。

本模块只做「抽样 → 复核 → 达标」的确定性算术；数据落库、鉴权与取数在
`repository.py` / `router.py` 里完成，便于纯函数单测与复核复算。
"""

from __future__ import annotations

import math
import random
from collections.abc import Iterable, Mapping, Sequence
from dataclasses import dataclass, replace
from datetime import date, datetime
from decimal import Decimal
from typing import Any

from app.s1.channel_rules import (
    ChannelOrder,
    ChannelRule,
    evaluate_channel,
)

LEVELS = ("high", "medium", "low", "unknown")
CHANNEL_JD = "JD"
CHANNEL_TMALL = "TMALL"
CHANNEL_OTHER = "OTHER"
CHANNELS = (CHANNEL_JD, CHANNEL_TMALL, CHANNEL_OTHER)
# 京东 + 猫超属于「高门槛渠道」，TBD-3 要求它们在 200 单里占比不低于 40%。
STRICT_CHANNEL_GROUP = frozenset({CHANNEL_JD, CHANNEL_TMALL})

SAMPLE_TARGET = 200
CHANNEL_FLOOR = Decimal("0.40")
ACCURACY_FLOOR = Decimal("0.98")
HIGH_GATE_FLOOR = Decimal("0.99")
SHADOW_DAYS = 7

SEVERITY_NORMAL = "NORMAL"
SEVERITY_HIGH_GATE = "HIGH_GATE"
SEVERITIES = (SEVERITY_NORMAL, SEVERITY_HIGH_GATE)

VERDICT_PENDING = "PENDING"
VERDICT_MATCH = "MATCH"
VERDICT_MISMATCH = "MISMATCH"
VERDICT_CONFLICT = "CONFLICT"
VERDICTS = (VERDICT_PENDING, VERDICT_MATCH, VERDICT_MISMATCH, VERDICT_CONFLICT)

STATUS_OK = "OK"
STATUS_FAIL = "FAIL"
STATUS_INSUFFICIENT = "INSUFFICIENT"

# 低可信档与低可信复核卡属于「高门槛」：识别率不达标就不能进入下一阶段。
HIGH_GATE_CARD_TYPES = frozenset({"LOW_TRUST_CHECK"})


class AuditError(ValueError):
    """抽检参数或复核顺序非法。"""


@dataclass(frozen=True)
class AuditCandidate:
    """一个待抽检对象（当前实现为效期批次）。"""

    entity_key: str
    channel: str
    channel_source: str
    predicted_level: str
    card_type: str | None
    observed_at: datetime
    severity: str = SEVERITY_NORMAL
    rule_id: str | None = None

    def __post_init__(self) -> None:
        if not self.entity_key:
            raise AuditError("抽检对象缺少 entity_key")
        if self.channel not in CHANNELS:
            raise AuditError(f"未知渠道：{self.channel}")
        if self.predicted_level not in LEVELS:
            raise AuditError(f"未知可信度档位：{self.predicted_level}")
        if self.severity not in SEVERITIES:
            raise AuditError(f"未知抽检等级：{self.severity}")

    @property
    def is_high_gate(self) -> bool:
        return (
            self.severity == SEVERITY_HIGH_GATE
            or self.card_type in HIGH_GATE_CARD_TYPES
            or self.predicted_level == "low"
        )

    @property
    def stratum(self) -> str:
        return stratum_of(self.channel, self.predicted_level, self.card_type)


@dataclass(frozen=True)
class SampledItem:
    candidate: AuditCandidate
    stratum: str


@dataclass(frozen=True)
class SampleStats:
    target: int
    selected: int
    pool: int
    channel_floor: Decimal
    selected_by_channel: Mapping[str, int]
    selected_by_stratum: Mapping[str, int]
    shortfall: int
    floor_met: bool
    seed: int
    fallback_used: bool = False
    fallback_reason: str = ""

    def as_dict(self) -> dict[str, Any]:
        return {
            "target": self.target,
            "selected": self.selected,
            "pool": self.pool,
            "channelFloor": str(self.channel_floor),
            "selectedByChannel": dict(self.selected_by_channel),
            "selectedByStratum": dict(sorted(self.selected_by_stratum.items())),
            "shortfall": self.shortfall,
            "floorMet": self.floor_met,
            "fallbackUsed": self.fallback_used,
            "fallbackReason": self.fallback_reason,
            "seed": self.seed,
        }


def stratum_of(channel: str, predicted_level: str, card_type: str | None) -> str:
    """分层键：渠道 × 系统档位 × 结论类型。"""
    return f"{channel}:{predicted_level}:{card_type or 'NONE'}"


def _floor_channel_count(target: int, channel_floor: Decimal) -> int:
    return math.ceil(target * float(channel_floor))


def stratified_sample(
    candidates: Iterable[AuditCandidate],
    *,
    target: int = SAMPLE_TARGET,
    seed: int,
    channel_floor: Decimal = CHANNEL_FLOOR,
) -> tuple[tuple[SampledItem, ...], SampleStats]:
    """按分层比例抽样；同 seed 同候选集必得同一结果（可复算、可审计）。

    - 每层先保底 1 个（层数不超过 target 时），余量按最大余数分配；
    - 候选总量不足 target 时直接拒绝：TBD-3 是 200 单协议，凑不满就不该开批次；
    - 京东 + 猫超不足 40% 下限时按「小样本兜底」执行：高门槛单全量复核，
      其余名额由中/低门槛与未映射单补足，同时 ``floor_met`` 记 False，
      让「配比未达」的事实不被掩盖（口径见 harness/plans/s1-channel-mapping-acceptance.md）。
    """
    if target <= 0:
        raise AuditError("抽样目标必须为正整数")
    if not (Decimal("0") < channel_floor <= Decimal("1")):
        raise AuditError("渠道占比下限必须落在 (0, 1]")

    pool = sorted(candidates, key=lambda item: (item.channel, item.entity_key))
    if not pool:
        raise AuditError("候选集为空，无法抽样")
    if len(pool) < target:
        raise AuditError(
            f"候选不足：池中 {len(pool)} 个，需 {target} 个；"
            "请扩大取数窗口或补充真实批次后再抽（不虚构样本）"
        )

    groups: dict[str, list[AuditCandidate]] = {}
    for item in pool:
        groups.setdefault(item.stratum, []).append(item)
    if len(groups) > target:
        # 每层保底 1 个会突破目标总量；宁可报错让人调整目标或合并分层，也不超选。
        raise AuditError(
            f"分层数 {len(groups)} 超过目标 {target} 单：请提高目标或合并分层后再抽"
        )

    rng = random.Random(seed)
    shuffled: dict[str, list[AuditCandidate]] = {}
    for name in sorted(groups):
        bucket = list(groups[name])
        rng.shuffle(bucket)
        shuffled[name] = bucket

    total = len(pool)
    effective_target = target
    quotas: dict[str, int] = {}
    remainders: list[tuple[float, str]] = []
    for name, bucket in shuffled.items():
        exact = effective_target * len(bucket) / total
        quota = max(1, int(math.floor(exact)))
        quota = min(quota, len(bucket))
        quotas[name] = quota
        remainders.append((exact - math.floor(exact), name))

    assigned = sum(quotas.values())
    # 保底可能已经超过目标：按「超出比例最小的层」回收，仍保证每层 ≥ 1。
    while assigned > effective_target:
        shrinkable = [name for name, quota in quotas.items() if quota > 1]
        if not shrinkable:
            break
        shrinkable.sort(key=lambda name: (len(shuffled[name]) - quotas[name], name))
        quotas[shrinkable[0]] -= 1
        assigned -= 1
    # 余量按最大余数补足，受层容量约束。
    for _fraction, name in sorted(remainders, reverse=True):
        if assigned >= effective_target:
            break
        if quotas[name] < len(shuffled[name]):
            quotas[name] += 1
            assigned += 1
    if assigned < effective_target:
        for name in sorted(shuffled):
            while assigned < effective_target and quotas[name] < len(shuffled[name]):
                quotas[name] += 1
                assigned += 1

    selected: list[SampledItem] = []
    for name in sorted(shuffled):
        for candidate in shuffled[name][: quotas[name]]:
            selected.append(SampledItem(candidate=candidate, stratum=name))

    floor_needed = _floor_channel_count(effective_target, channel_floor)
    strict_selected = sum(1 for item in selected if item.candidate.channel in STRICT_CHANNEL_GROUP)
    strict_pool = sum(1 for item in pool if item.channel in STRICT_CHANNEL_GROUP)
    fallback_used = False
    fallback_reason = ""
    if strict_pool < floor_needed:
        # 小样本兜底（TBD-3 口径，2026-11-30 用户裁定）：高门槛真实单不足下限时，
        # 改为「高门槛 100% 全量复核 + 其余名额由中/低门槛及未映射补足」，
        # 而不是直接拒绝；但 floor_met 记 False —— 40% 配比未达的事实不得被掩盖。
        selected, fallback_reason = _fallback_strict_all(
            shuffled, strict_pool, effective_target
        )
        fallback_used = True
        strict_selected = sum(
            1 for item in selected if item.candidate.channel in STRICT_CHANNEL_GROUP
        )
    elif strict_selected < floor_needed:
        # 比例分配可能让高门槛渠道偏少：用同渠道「未入选」替换其它渠道的末位。
        selected = _top_up_strict_channel(selected, shuffled, floor_needed - strict_selected)
        strict_selected = sum(
            1 for item in selected if item.candidate.channel in STRICT_CHANNEL_GROUP
        )

    by_channel: dict[str, int] = {}
    by_stratum: dict[str, int] = {}
    for item in selected:
        by_channel[item.candidate.channel] = by_channel.get(item.candidate.channel, 0) + 1
        by_stratum[item.stratum] = by_stratum.get(item.stratum, 0) + 1
    stats = SampleStats(
        target=target,
        selected=len(selected),
        pool=total,
        channel_floor=channel_floor,
        selected_by_channel=by_channel,
        selected_by_stratum=by_stratum,
        shortfall=max(0, target - len(selected)),
        floor_met=strict_selected >= floor_needed,
        seed=seed,
        fallback_used=fallback_used,
        fallback_reason=fallback_reason,
    )
    return tuple(selected), stats


def _fallback_strict_all(
    shuffled: Mapping[str, Sequence[AuditCandidate]],
    strict_pool: int,
    target: int,
) -> tuple[list[SampledItem], str]:
    """小样本兜底：高门槛候选全量入选，其余名额按分层比例由非高门槛补足。

    高门槛池不足 40% 下限时不再直接拒绝（拒绝会让 TBD-3 永远无法开工），
    改为把高门槛单全部纳入复核，剩余名额由中/低门槛与未映射单补足。
    """
    strict_items: list[SampledItem] = []
    others: dict[str, list[AuditCandidate]] = {}
    for name in sorted(shuffled):
        bucket = shuffled[name]
        strict = [item for item in bucket if item.channel in STRICT_CHANNEL_GROUP]
        rest = [item for item in bucket if item.channel not in STRICT_CHANNEL_GROUP]
        if strict:
            strict_items.extend(SampledItem(candidate=item, stratum=name) for item in strict)
        if rest:
            others[name] = rest
    remaining = max(0, target - len(strict_items))
    total_others = sum(len(bucket) for bucket in others.values())
    picked: list[SampledItem] = []
    if remaining and total_others:
        quotas: dict[str, int] = {}
        remainders: list[tuple[float, str]] = []
        for name, bucket in others.items():
            exact = remaining * len(bucket) / total_others
            quotas[name] = int(math.floor(exact))
            remainders.append((exact - math.floor(exact), name))
        assigned = sum(quotas.values())
        for _fraction, name in sorted(remainders, reverse=True):
            if assigned >= remaining:
                break
            if quotas[name] < len(others[name]):
                quotas[name] += 1
                assigned += 1
        for name in sorted(others):
            while assigned < remaining and quotas[name] < len(others[name]):
                quotas[name] += 1
                assigned += 1
        for name in sorted(others):
            for candidate in others[name][: quotas[name]]:
                picked.append(SampledItem(candidate=candidate, stratum=name))
    reason = (
        f"高门槛渠道样本不足：京东+猫超仅 {strict_pool} 个，"
        f"抽 {target} 单需 ≥ {_floor_channel_count(target, CHANNEL_FLOOR)} 个；"
        "已按小样本兜底执行：高门槛全量复核，其余名额由中/低门槛及未映射补足，"
        "40% 配比未达（floorMet=false）"
    )
    return strict_items + picked, reason


def _top_up_strict_channel(
    selected: Sequence[SampledItem],
    shuffled: Mapping[str, Sequence[AuditCandidate]],
    needed: int,
) -> list[SampledItem]:
    """从高门槛渠道的未入选候选里补足下限，替换其它渠道已选中的末位。"""
    result = list(selected)
    picked = {item.candidate.entity_key for item in result}
    pool_by_key = {
        candidate.entity_key: candidate
        for bucket in shuffled.values()
        for candidate in bucket
    }
    spare = [
        candidate
        for key, candidate in sorted(pool_by_key.items())
        if candidate.channel in STRICT_CHANNEL_GROUP and key not in picked
    ]
    for candidate in spare:
        if needed <= 0:
            break
        victims = [
            index
            for index, item in enumerate(result)
            if item.candidate.channel not in STRICT_CHANNEL_GROUP
        ]
        if not victims:
            break
        victim = max(victims, key=lambda index: (result[index].stratum, index))
        picked.discard(result[victim].candidate.entity_key)
        result[victim] = SampledItem(candidate=candidate, stratum=candidate.stratum)
        picked.add(candidate.entity_key)
        needed -= 1
    return result


def verdict_for(predicted_level: str, reviewer_a_level: str, reviewer_b_level: str) -> str:
    """双人复核结论：一致才算 MATCH/MISMATCH，不一致进 CONFLICT 等仲裁。"""
    if reviewer_a_level not in LEVELS or reviewer_b_level not in LEVELS:
        raise AuditError("复核档位非法")
    if reviewer_a_level != reviewer_b_level:
        return VERDICT_CONFLICT
    return VERDICT_MATCH if reviewer_a_level == predicted_level else VERDICT_MISMATCH


def apply_review(
    sample: Mapping[str, Any], reviewer: str, level: str
) -> dict[str, Any]:
    """登记一次复核：先 A 后 B，禁止同一人复核两次；两人都到齐即出判定。"""
    if not reviewer or not reviewer.strip():
        raise AuditError("复核人不能为空")
    if level not in LEVELS:
        raise AuditError(f"复核档位非法：{level}")

    reviewer = reviewer.strip()
    current_a = sample.get("reviewer_a")
    current_b = sample.get("reviewer_b")
    if reviewer in {current_a, current_b}:
        raise AuditError(f"双人复核必须由不同的人完成：{reviewer} 已复核过")
    if current_a and not sample.get("reviewer_a_level"):
        raise AuditError("复核记录不完整：缺 reviewer_a_level")
    if current_b and not sample.get("reviewer_b_level"):
        raise AuditError("复核记录不完整：缺 reviewer_b_level")

    updates: dict[str, Any] = {}
    if current_a and current_b:
        raise AuditError("两位复核人已完成，如需改判请走仲裁")
    if not current_a:
        updates.update(reviewer_a=reviewer, reviewer_a_level=level)
        level_a = level
        level_b = sample.get("reviewer_b_level")
    else:
        updates.update(reviewer_b=reviewer, reviewer_b_level=level)
        level_a = sample.get("reviewer_a_level")
        level_b = level

    if level_a and level_b:
        verdict = verdict_for(str(sample.get("predicted_level")), str(level_a), str(level_b))
        updates["verdict"] = verdict
        updates["consensus_level"] = level_a if verdict != VERDICT_CONFLICT else None
    return updates


def apply_adjudication(sample: Mapping[str, Any], reviewer: str, level: str) -> dict[str, Any]:
    """仲裁：仅当两位复核人结论不一致时可用，第三个人定档。"""
    if sample.get("verdict") != VERDICT_CONFLICT:
        raise AuditError("仅双人结论不一致的样本需要仲裁")
    if not reviewer or not reviewer.strip():
        raise AuditError("仲裁人不能为空")
    if level not in LEVELS:
        raise AuditError(f"仲裁档位非法：{level}")
    reviewer = reviewer.strip()
    if reviewer in {sample.get("reviewer_a"), sample.get("reviewer_b")}:
        raise AuditError("仲裁人必须与两位复核人不同")
    predicted = str(sample.get("predicted_level"))
    return {
        "reviewer_c": reviewer,
        "reviewer_c_level": level,
        "consensus_level": level,
        "verdict": VERDICT_MATCH if level == predicted else VERDICT_MISMATCH,
    }


@dataclass(frozen=True)
class AuditSummary:
    total: int
    reviewed: int
    pending: int
    conflicts: int
    matches: int
    mismatches: int
    accuracy: Decimal | None
    high_gate_total: int
    high_gate_matches: int
    high_gate_accuracy: Decimal | None
    severe_miss: int
    accuracy_ok: bool
    high_gate_ok: bool
    conflict_free: bool
    status: str
    reasons: tuple[str, ...]

    def as_dict(self) -> dict[str, Any]:
        def ratio(value: Decimal | None) -> float | None:
            return None if value is None else float(round(value, 4))

        return {
            "total": self.total,
            "reviewed": self.reviewed,
            "pending": self.pending,
            "conflicts": self.conflicts,
            "matches": self.matches,
            "mismatches": self.mismatches,
            "accuracy": ratio(self.accuracy),
            "highGateTotal": self.high_gate_total,
            "highGateMatches": self.high_gate_matches,
            "highGateAccuracy": ratio(self.high_gate_accuracy),
            "severeMiss": self.severe_miss,
            "accuracyOk": self.accuracy_ok,
            "highGateOk": self.high_gate_ok,
            "conflictFree": self.conflict_free,
            "status": self.status,
            "reasons": list(self.reasons),
        }


def summarize(samples: Sequence[Mapping[str, Any]], *, target: int = SAMPLE_TARGET) -> AuditSummary:
    """汇总达标情况：样本量、准确率、高门槛识别率、冲突与严重漏保护。"""
    total = len(samples)
    pending = conflicts = matches = mismatches = 0
    high_gate_total = high_gate_matches = severe_miss = 0
    for sample in samples:
        verdict = sample.get("verdict") or VERDICT_PENDING
        is_high_gate = bool(sample.get("is_high_gate"))
        if is_high_gate:
            high_gate_total += 1
        if verdict == VERDICT_PENDING:
            pending += 1
            continue
        if verdict == VERDICT_CONFLICT:
            conflicts += 1
            continue
        if verdict == VERDICT_MATCH:
            matches += 1
            if is_high_gate:
                high_gate_matches += 1
        else:
            mismatches += 1
        consensus = sample.get("consensus_level")
        if sample.get("predicted_level") == "high" and consensus in ("low", "medium"):
            severe_miss += 1

    reviewed = matches + mismatches
    accuracy = (
        Decimal(matches) / Decimal(reviewed) if reviewed else None
    )
    high_gate_accuracy = (
        Decimal(high_gate_matches) / Decimal(high_gate_total) if high_gate_total else None
    )
    reasons: list[str] = []
    if reviewed < target:
        status = STATUS_INSUFFICIENT
        reasons.append(f"已复核 {reviewed} 单，未达 {target} 单")
    else:
        status = STATUS_OK
    if accuracy is not None and accuracy < ACCURACY_FLOOR:
        status = STATUS_FAIL
        reasons.append(f"总准确率 {accuracy:.4f} 低于 {ACCURACY_FLOOR}")
    if high_gate_accuracy is not None and high_gate_accuracy < HIGH_GATE_FLOOR:
        status = STATUS_FAIL
        reasons.append(f"高门槛识别率 {high_gate_accuracy:.4f} 低于 {HIGH_GATE_FLOOR}")
    if conflicts:
        status = STATUS_FAIL
        reasons.append(f"存在 {conflicts} 单双人结论不一致，须仲裁后再判定")
    if severe_miss:
        status = STATUS_FAIL
        reasons.append(f"存在 {severe_miss} 单严重漏保护")

    return AuditSummary(
        total=total,
        reviewed=reviewed,
        pending=pending,
        conflicts=conflicts,
        matches=matches,
        mismatches=mismatches,
        accuracy=accuracy,
        high_gate_total=high_gate_total,
        high_gate_matches=high_gate_matches,
        high_gate_accuracy=high_gate_accuracy,
        severe_miss=severe_miss,
        accuracy_ok=accuracy is not None and accuracy >= ACCURACY_FLOOR,
        high_gate_ok=high_gate_accuracy is not None and high_gate_accuracy >= HIGH_GATE_FLOOR,
        conflict_free=conflicts == 0,
        status=status,
        reasons=tuple(reasons),
    )


@dataclass(frozen=True)
class ShadowDay:
    day: date
    reviewed: int
    severe_miss: int


@dataclass(frozen=True)
class ShadowVerdict:
    days: int
    observed_days: int
    reviewed: int
    severe_miss: int
    status: str
    reasons: tuple[str, ...]

    def as_dict(self) -> dict[str, Any]:
        return {
            "days": self.days,
            "observedDays": self.observed_days,
            "reviewed": self.reviewed,
            "severeMiss": self.severe_miss,
            "status": self.status,
            "reasons": list(self.reasons),
        }


def shadow_window(daily: Sequence[ShadowDay], *, days: int = SHADOW_DAYS) -> ShadowVerdict:
    """连续 N 天影子观察：天数不足判 INSUFFICIENT，出现严重漏保护判 FAIL。"""
    if days <= 0:
        raise AuditError("影子观察天数必须为正")
    ordered = sorted(daily, key=lambda item: item.day)
    if len(ordered) > days:
        ordered = ordered[-days:]
    reviewed = sum(item.reviewed for item in ordered)
    severe = sum(item.severe_miss for item in ordered)
    reasons: list[str] = []
    if len(ordered) < days:
        reasons.append(f"仅有 {len(ordered)} 天影子记录，需连续 {days} 天")
        status = STATUS_INSUFFICIENT
    else:
        status = STATUS_OK
    gaps = [
        (previous.day, current.day)
        for previous, current in zip(ordered, ordered[1:])
        if (current.day - previous.day).days != 1
    ]
    if gaps:
        status = STATUS_INSUFFICIENT
        reasons.append(f"影子记录不连续：{gaps[0][0]} → {gaps[0][1]}")
    if severe:
        status = STATUS_FAIL
        reasons.append(f"影子期间出现 {severe} 单严重漏保护")
    if status == STATUS_OK and reviewed == 0:
        status = STATUS_INSUFFICIENT
        reasons.append("影子期间没有完成任何复核")
    return ShadowVerdict(
        days=days,
        observed_days=len(ordered),
        reviewed=reviewed,
        severe_miss=severe,
        status=status,
        reasons=tuple(reasons),
    )


def channel_of(cus_code: str | None, mapping: Mapping[str, str]) -> tuple[str, str]:
    """渠道来源：配置映射命中记 CONFIG_MAP，未命中记 UNKNOWN_SOURCE 并用 OTHER。"""
    if cus_code:
        mapped = mapping.get(str(cus_code))
        if mapped:
            channel = str(mapped).upper()
            if channel in CHANNELS:
                return channel, "CONFIG_MAP"
    return CHANNEL_OTHER, "UNKNOWN_SOURCE"


def build_candidates(
    lots: Sequence[Any],
    *,
    channel_map: Mapping[str, str] | None = None,
    findings: Sequence[Any] = (),
    now: datetime | None = None,
    rules: Sequence[ChannelRule] = (),
) -> tuple[AuditCandidate, ...]:
    """把效期批次 + 影子结论装配成抽检候选（无 I/O，便于单测）。

    `lots` 需具备 lot_id / cus_code / goods_id / produced_on / expires_at 属性，
    `findings` 需具备 card_type / lot / owner_role 属性（axis4 影子结论）。

    `observed_at` 取本次观察时刻 `now`（7 天影子窗口按它分桶）；纯函数单测
    不传 `now` 时才退回批次到期时刻，只用于验证装配逻辑。
    """
    by_lot: dict[str, list[str]] = {}
    for finding in findings:
        lot = getattr(finding, "lot", None)
        lot_id = getattr(lot, "lot_id", None)
        if lot_id:
            by_lot.setdefault(lot_id, []).append(str(getattr(finding, "card_type", "")))

    candidates: list[AuditCandidate] = []
    for lot in lots:
        lot_id = str(getattr(lot, "lot_id", ""))
        cus_code = getattr(lot, "cus_code", None)
        if rules:
            decision = evaluate_channel(
                ChannelOrder(order_id=lot_id, cus_code=cus_code), rules, now=now
            )
            channel, source = decision.channel, decision.source
            rule_id = decision.rule_id
        else:
            channel, source = channel_of(cus_code, channel_map or {})
            rule_id = None
        trust = getattr(lot, "trust_level", None) or "unknown"
        cards = by_lot.get(lot_id, [])
        card_type = cards[0] if cards else None
        severity = (
            SEVERITY_HIGH_GATE
            if card_type in HIGH_GATE_CARD_TYPES or trust == "low"
            else SEVERITY_NORMAL
        )
        observed_at = now or getattr(lot, "expires_at")
        if not isinstance(observed_at, datetime):
            raise AuditError(f"批次 {lot_id} 缺少 expires_at")
        candidates.append(
            AuditCandidate(
                entity_key=lot_id,
                channel=channel,
                channel_source=source,
                predicted_level=str(trust),
                card_type=card_type,
                observed_at=observed_at,
                severity=severity,
                rule_id=rule_id,
            )
        )
    return tuple(candidates)


def build_order_candidates(
    orders: Sequence[Any],
    *,
    rules: Sequence[ChannelRule],
    now: datetime | None = None,
) -> tuple[AuditCandidate, ...]:
    """把订单级抽检帧装配成候选（TBD-3 的 200 单真实口径）。

    `orders` 每项需具备 order_id / cus_code / channel_code / ocus_code /
    pi_class / order_type_code / predicted_level / card_type / observed_at。
    渠道由 `channel_rules.evaluate_channel` 五级求值决定，未命中一律
    Fail-Safe 记 OTHER + UNKNOWN_SOURCE（并留痕 rule_id=None）。
    """
    candidates: list[AuditCandidate] = []
    for order in orders:
        order_id = str(getattr(order, "order_id", "") or "")
        if not order_id:
            raise AuditError("订单缺少 order_id")
        decision = evaluate_channel(
            ChannelOrder(
                order_id=order_id,
                cus_code=getattr(order, "cus_code", None),
                channel_code=getattr(order, "channel_code", None),
                ocus_code=getattr(order, "ocus_code", None),
                pi_class=getattr(order, "pi_class", None),
                order_type_code=getattr(order, "order_type_code", None),
            ),
            rules,
            now=now,
        )
        predicted_level = str(getattr(order, "predicted_level", "") or "unknown")
        if predicted_level not in LEVELS:
            raise AuditError(f"订单 {order_id} 的 predicted_level 非法：{predicted_level}")
        card_type = getattr(order, "card_type", None)
        severity = (
            SEVERITY_HIGH_GATE
            if card_type in HIGH_GATE_CARD_TYPES or predicted_level == "low"
            else SEVERITY_NORMAL
        )
        observed_at = getattr(order, "observed_at", None) or now
        if not isinstance(observed_at, datetime):
            raise AuditError(f"订单 {order_id} 缺少 observed_at")
        candidates.append(
            AuditCandidate(
                entity_key=order_id,
                channel=decision.channel,
                channel_source=decision.source,
                predicted_level=predicted_level,
                card_type=card_type,
                observed_at=observed_at,
                severity=severity,
                rule_id=decision.rule_id,
            )
        )
    return tuple(candidates)


def group_daily(samples: Sequence[Mapping[str, Any]]) -> tuple[ShadowDay, ...]:
    """按观测日汇总影子结果（用于 7 天窗口判定）。"""
    buckets: dict[date, list[int]] = {}
    for sample in samples:
        observed = sample.get("observed_at")
        if isinstance(observed, datetime):
            day = observed.date()
        elif isinstance(observed, date):
            day = observed
        else:
            continue
        entry = buckets.setdefault(day, [0, 0])
        verdict = sample.get("verdict")
        if verdict in (VERDICT_MATCH, VERDICT_MISMATCH):
            entry[0] += 1
        consensus = sample.get("consensus_level")
        if sample.get("predicted_level") == "high" and consensus in ("low", "medium"):
            entry[1] += 1
    return tuple(
        ShadowDay(day=day, reviewed=counts[0], severe_miss=counts[1])
        for day, counts in sorted(buckets.items())
    )
