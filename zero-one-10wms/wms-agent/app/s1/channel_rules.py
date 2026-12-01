"""S1 客户→渠道映射规则求值（纯函数，无 I/O）。

承接 `harness/plans/s1-channel-mapping-acceptance.md` 的五级优先级规则表。
规则内容属业务资产（由业务交付规则集 CSV），本模块只负责**求值与留痕**：

- P1 ``ORDER_CHANNEL``     订单自带渠道码（`wm_om_notice_h.channel_code`）直取；
- P2 ``OWNER_THIRD``       ``(cus_code, ocus_code)`` 精确匹配 —— B2B 主力；
- P3 ``OWNER_CLASS_ORDER`` ``(cus_code, pi_class, order_type_code)`` —— B2C 店铺单；
- P4 ``OWNER_ONLY``        仅按 ``cus_code`` —— 单渠道专仓兜底；
- 未命中 → ``UNKNOWN``（Fail-Safe）：渠道记 ``OTHER``、来源记 ``UNKNOWN_SOURCE``，
  影子期统计 ``unknown_ratio``，硬预留期禁止未映射单跨池消耗高门槛预留库存。

同一优先级内按 ``rule_id`` 升序取第一条命中，保证可复算；命中必须落在规则的
生效区间内（``effective_from`` / ``effective_to``），过期规则不参与求值。
"""

from __future__ import annotations

import csv
import io
import json
from collections.abc import Iterable, Mapping, Sequence
from dataclasses import dataclass
from datetime import datetime
from pathlib import Path
from typing import Any

CHANNEL_JD = "JD"
CHANNEL_TMALL = "TMALL"
CHANNEL_OTHER = "OTHER"
CHANNELS = (CHANNEL_JD, CHANNEL_TMALL, CHANNEL_OTHER)

MATCH_ORDER_CHANNEL = "ORDER_CHANNEL"
MATCH_OWNER_THIRD = "OWNER_THIRD"
MATCH_OWNER_CLASS_ORDER = "OWNER_CLASS_ORDER"
MATCH_OWNER_ONLY = "OWNER_ONLY"
MATCH_TYPES = (
    MATCH_ORDER_CHANNEL,
    MATCH_OWNER_THIRD,
    MATCH_OWNER_CLASS_ORDER,
    MATCH_OWNER_ONLY,
)
# 优先级数值越小越先求值，与方案文档的「优先级 1→4」一致。
MATCH_PRIORITY = {
    MATCH_ORDER_CHANNEL: 1,
    MATCH_OWNER_THIRD: 2,
    MATCH_OWNER_CLASS_ORDER: 3,
    MATCH_OWNER_ONLY: 4,
}

SOURCE_RULE = "RULE"
SOURCE_CONFIG_MAP = "CONFIG_MAP"
SOURCE_UNKNOWN = "UNKNOWN_SOURCE"

RULE_COLUMNS = (
    "rule_id",
    "priority",
    "match_type",
    "channel",
    "is_high_gate",
    "cus_code",
    "ocus_code",
    "pi_class",
    "order_type_code",
    "effective_from",
    "effective_to",
    "source_ref",
)


class ChannelRuleError(ValueError):
    """渠道规则或规则文件非法。"""


@dataclass(frozen=True)
class ChannelRule:
    """一条渠道映射规则（内容由业务交付，结构由本模块冻结）。"""

    rule_id: str
    match_type: str
    channel: str
    priority: int
    is_high_gate: bool = False
    cus_code: str | None = None
    ocus_code: str | None = None
    pi_class: str | None = None
    order_type_code: str | None = None
    effective_from: datetime | None = None
    effective_to: datetime | None = None
    source_ref: str = ""

    def __post_init__(self) -> None:
        if not self.rule_id:
            raise ChannelRuleError("渠道规则缺少 rule_id")
        if self.match_type not in MATCH_TYPES:
            raise ChannelRuleError(f"未知 match_type：{self.match_type}")
        if self.channel not in CHANNELS:
            raise ChannelRuleError(f"未知渠道：{self.channel}")
        if self.priority <= 0:
            raise ChannelRuleError(f"规则 {self.rule_id} 的 priority 必须为正整数")
        if (
            self.effective_from is not None
            and self.effective_to is not None
            and self.effective_from >= self.effective_to
        ):
            raise ChannelRuleError(f"规则 {self.rule_id} 的生效区间非法")

    def matches(self, order: "ChannelOrder", *, now: datetime | None = None) -> bool:
        """判断规则是否命中订单；生效区间不满足时永不命中。"""
        if now is not None:
            if self.effective_from is not None and now < self.effective_from:
                return False
            if self.effective_to is not None and now >= self.effective_to:
                return False
        if self.match_type == MATCH_ORDER_CHANNEL:
            return bool(order.channel_code) and bool(self.channel)
        if self.match_type == MATCH_OWNER_THIRD:
            return bool(order.ocus_code) and self.cus_code == order.cus_code and (
                self.ocus_code == order.ocus_code
            )
        if self.match_type == MATCH_OWNER_CLASS_ORDER:
            return (
                bool(order.pi_class)
                and bool(order.order_type_code)
                and self.cus_code == order.cus_code
                and self.pi_class == order.pi_class
                and self.order_type_code == order.order_type_code
            )
        if self.match_type == MATCH_OWNER_ONLY:
            return bool(self.cus_code) and self.cus_code == order.cus_code
        return False

    def as_dict(self) -> dict[str, Any]:
        return {
            "ruleId": self.rule_id,
            "priority": self.priority,
            "matchType": self.match_type,
            "channel": self.channel,
            "isHighGate": self.is_high_gate,
            "cusCode": self.cus_code,
            "ocusCode": self.ocus_code,
            "piClass": self.pi_class,
            "orderTypeCode": self.order_type_code,
            "effectiveFrom": self.effective_from.isoformat() if self.effective_from else None,
            "effectiveTo": self.effective_to.isoformat() if self.effective_to else None,
            "sourceRef": self.source_ref,
        }


@dataclass(frozen=True)
class ChannelOrder:
    """参与渠道求值的订单视图（只取映射需要的字段）。"""

    order_id: str
    cus_code: str | None = None
    channel_code: str | None = None
    ocus_code: str | None = None
    pi_class: str | None = None
    order_type_code: str | None = None

    def __post_init__(self) -> None:
        if not self.order_id:
            raise ChannelRuleError("订单缺少 order_id")


@dataclass(frozen=True)
class ChannelDecision:
    """一次渠道求值结果（留痕用）。"""

    channel: str
    source: str
    rule_id: str | None
    reason: str

    def as_dict(self) -> dict[str, Any]:
        return {
            "channel": self.channel,
            "source": self.source,
            "ruleId": self.rule_id,
            "reason": self.reason,
        }


def _clean(value: str | None) -> str | None:
    if value is None:
        return None
    text = str(value).strip()
    return text or None


def _parse_bool(value: Any, *, field: str, rule_id: str) -> bool:
    if isinstance(value, bool):
        return value
    if value is None:
        return False
    text = _clean(str(value))
    if text is None:
        return False
    if text.lower() in {"1", "true", "y", "yes", "是"}:
        return True
    if text.lower() in {"0", "false", "n", "no", "否"}:
        return False
    raise ChannelRuleError(f"规则 {rule_id} 的 {field} 不是布尔值：{value!r}")


def _parse_time(value: Any, *, field: str, rule_id: str) -> datetime | None:
    text = _clean(str(value)) if value is not None else None
    if text is None:
        return None
    try:
        return datetime.fromisoformat(text)
    except ValueError as exc:
        raise ChannelRuleError(
            f"规则 {rule_id} 的 {field} 不是 ISO 时间：{text!r}"
        ) from exc


def rule_from_mapping(row: Mapping[str, Any]) -> ChannelRule:
    """把一行 CSV/JSON 记录解析成规则（列名同 ``RULE_COLUMNS``）。"""

    rule_id = _clean(str(row.get("rule_id") or ""))
    if not rule_id:
        raise ChannelRuleError("渠道规则缺少 rule_id")
    match_type = (_clean(str(row.get("match_type") or "")) or "").upper()
    channel = (_clean(str(row.get("channel") or "")) or "").upper()
    priority_raw = _clean(str(row.get("priority") or ""))
    priority = int(priority_raw) if priority_raw else MATCH_PRIORITY.get(match_type, 0)
    return ChannelRule(
        rule_id=rule_id,
        match_type=match_type,
        channel=channel,
        priority=priority,
        is_high_gate=_parse_bool(row.get("is_high_gate"), field="is_high_gate", rule_id=rule_id),
        cus_code=_clean(str(row.get("cus_code") or "")),
        ocus_code=_clean(str(row.get("ocus_code") or "")),
        pi_class=_clean(str(row.get("pi_class") or "")),
        order_type_code=_clean(str(row.get("order_type_code") or "")),
        effective_from=_parse_time(row.get("effective_from"), field="effective_from", rule_id=rule_id),
        effective_to=_parse_time(row.get("effective_to"), field="effective_to", rule_id=rule_id),
        source_ref=_clean(str(row.get("source_ref") or "")) or "",
    )


def rules_from_mapping(mapping: Mapping[str, str]) -> tuple[ChannelRule, ...]:
    """把「货主 → 渠道」的一对一映射转成 P4 规则（兼容旧配置）。"""

    rules: list[ChannelRule] = []
    for cus_code, channel in sorted(mapping.items()):
        channel_code = (_clean(str(channel)) or "").upper()
        if channel_code not in CHANNELS:
            raise ChannelRuleError(f"未知渠道：{channel_code!r}")
        rules.append(
            ChannelRule(
                rule_id=f"MAP-{cus_code}",
                match_type=MATCH_OWNER_ONLY,
                channel=channel_code,
                priority=MATCH_PRIORITY[MATCH_OWNER_ONLY],
                is_high_gate=channel_code in {CHANNEL_JD, CHANNEL_TMALL},
                cus_code=str(cus_code),
                source_ref="CONFIG_MAP",
            )
        )
    return tuple(rules)


def load_rules(path: str | Path) -> tuple[ChannelRule, ...]:
    """读取规则文件（CSV 或 JSON 数组）。"""

    text = Path(path).read_text(encoding="utf-8")
    stripped = text.lstrip()
    if stripped.startswith("{"):
        # 看起来是 JSON 却不是数组：直接拒绝，避免被当成 CSV 静默解析成 0 条规则。
        raise ChannelRuleError("渠道规则 JSON 必须是数组")
    if stripped.startswith("["):
        try:
            payload = json.loads(text)
        except json.JSONDecodeError as exc:
            raise ChannelRuleError(f"渠道规则 JSON 解析失败：{exc}") from exc
        if not isinstance(payload, list):
            raise ChannelRuleError("渠道规则 JSON 必须是数组")
        return tuple(rule_from_mapping(item) for item in payload)
    reader = csv.DictReader(io.StringIO(text))
    rules: list[ChannelRule] = []
    for row in reader:
        if not any(_clean(str(value or "")) for value in row.values()):
            continue
        rules.append(rule_from_mapping(row))
    return tuple(rules)


def evaluate_channel(
    order: ChannelOrder,
    rules: Iterable[ChannelRule],
    *,
    now: datetime | None = None,
) -> ChannelDecision:
    """按五级优先级求值；未命中一律 Fail-Safe 记 ``UNKNOWN_SOURCE``。"""

    ordered = sorted(rules, key=lambda rule: (rule.priority, rule.rule_id))
    for rule in ordered:
        if rule.matches(order, now=now):
            return ChannelDecision(
                channel=rule.channel,
                source=SOURCE_RULE,
                rule_id=rule.rule_id,
                reason=f"命中规则 {rule.rule_id}（{rule.match_type}）",
            )
    return ChannelDecision(
        channel=CHANNEL_OTHER,
        source=SOURCE_UNKNOWN,
        rule_id=None,
        reason="无规则命中，按 Fail-Safe 记 UNKNOWN",
    )


def unknown_ratio(decisions: Iterable[ChannelDecision]) -> float:
    """未映射占比（0~1，保留 4 位）。"""

    items = list(decisions)
    if not items:
        return 0.0
    unknown = sum(1 for item in items if item.source == SOURCE_UNKNOWN)
    return round(unknown / len(items), 4)
