"""渠道映射规则求值测试（五级优先级 + Fail-Safe + 小样本兜底）。

承接 `harness/plans/s1-channel-mapping-acceptance.md`。
"""

from __future__ import annotations

import json
from dataclasses import dataclass
from datetime import datetime, timedelta
from pathlib import Path

import pytest

from app.s1 import audit, channel_rules
from app.s1.channel_rules import (
    CHANNEL_JD,
    CHANNEL_OTHER,
    CHANNEL_TMALL,
    MATCH_ORDER_CHANNEL,
    MATCH_OWNER_CLASS_ORDER,
    MATCH_OWNER_ONLY,
    MATCH_OWNER_THIRD,
    SOURCE_CONFIG_MAP,
    SOURCE_RULE,
    SOURCE_UNKNOWN,
    ChannelOrder,
    ChannelRule,
)

NOW = datetime(2026, 11, 30, 8, 0, 0)


def _rule(rule_id: str, match_type: str, channel: str, **kwargs) -> ChannelRule:
    defaults = {"priority": channel_rules.MATCH_PRIORITY[match_type]}
    defaults.update(kwargs)
    return ChannelRule(rule_id=rule_id, match_type=match_type, channel=channel, **defaults)


def test_priority_1_order_channel_wins_over_everything() -> None:
    rules = (
        _rule("R4-OWNER", MATCH_OWNER_ONLY, CHANNEL_OTHER, cus_code="1250"),
        _rule("R2-THIRD", MATCH_OWNER_THIRD, CHANNEL_TMALL, cus_code="1250", ocus_code="T9"),
        _rule("R1-ORDER", MATCH_ORDER_CHANNEL, CHANNEL_JD),
    )
    decision = channel_rules.evaluate_channel(
        ChannelOrder(
            order_id="O-1",
            cus_code="1250",
            channel_code="JD",
            ocus_code="T9",
        ),
        rules,
        now=NOW,
    )
    assert decision.channel == CHANNEL_JD
    assert decision.source == SOURCE_RULE
    assert decision.rule_id == "R1-ORDER"


def test_priority_2_exact_owner_and_third_party_match() -> None:
    rules = (
        _rule("R4-OWNER", MATCH_OWNER_ONLY, CHANNEL_OTHER, cus_code="1250"),
        _rule("R2-THIRD", MATCH_OWNER_THIRD, CHANNEL_TMALL, cus_code="1250", ocus_code="T9"),
    )
    decision = channel_rules.evaluate_channel(
        ChannelOrder(order_id="O-2", cus_code="1250", ocus_code="T9"), rules, now=NOW
    )
    assert decision.channel == CHANNEL_TMALL
    assert decision.rule_id == "R2-THIRD"


def test_priority_3_owner_class_and_order_type_match() -> None:
    rules = (
        _rule("R4-OWNER", MATCH_OWNER_ONLY, CHANNEL_OTHER, cus_code="1250"),
        _rule(
            "R3-CLASS",
            MATCH_OWNER_CLASS_ORDER,
            CHANNEL_JD,
            cus_code="1250",
            pi_class="B2C",
            order_type_code="SHOP",
        ),
    )
    decision = channel_rules.evaluate_channel(
        ChannelOrder(
            order_id="O-3",
            cus_code="1250",
            pi_class="B2C",
            order_type_code="SHOP",
        ),
        rules,
        now=NOW,
    )
    assert decision.channel == CHANNEL_JD
    assert decision.rule_id == "R3-CLASS"


def test_priority_4_owner_only_is_the_last_resort() -> None:
    rules = (_rule("R4-OWNER", MATCH_OWNER_ONLY, CHANNEL_TMALL, cus_code="1250"),)
    decision = channel_rules.evaluate_channel(
        ChannelOrder(order_id="O-4", cus_code="1250"), rules, now=NOW
    )
    assert decision.channel == CHANNEL_TMALL
    assert decision.rule_id == "R4-OWNER"


def test_unmatched_order_is_fail_safe_unknown() -> None:
    rules = (_rule("R4-OWNER", MATCH_OWNER_ONLY, CHANNEL_JD, cus_code="1250"),)
    decision = channel_rules.evaluate_channel(
        ChannelOrder(order_id="O-5", cus_code="9999"), rules, now=NOW
    )
    assert decision.channel == CHANNEL_OTHER
    assert decision.source == SOURCE_UNKNOWN
    assert decision.rule_id is None
    assert "Fail-Safe" in decision.reason


def test_expired_rule_never_matches() -> None:
    rules = (
        _rule(
            "R1-ORDER",
            MATCH_ORDER_CHANNEL,
            CHANNEL_JD,
            effective_to=NOW - timedelta(days=1),
        ),
    )
    decision = channel_rules.evaluate_channel(
        ChannelOrder(order_id="O-6", channel_code="JD"), rules, now=NOW
    )
    assert decision.source == SOURCE_UNKNOWN
    assert decision.channel == CHANNEL_OTHER


def test_rule_not_yet_effective_never_matches() -> None:
    rules = (
        _rule(
            "R1-ORDER",
            MATCH_ORDER_CHANNEL,
            CHANNEL_JD,
            effective_from=NOW + timedelta(days=1),
        ),
    )
    decision = channel_rules.evaluate_channel(
        ChannelOrder(order_id="O-7", channel_code="JD"), rules, now=NOW
    )
    assert decision.source == SOURCE_UNKNOWN


def test_same_priority_uses_rule_id_order_for_reproducibility() -> None:
    rules = (
        _rule("R2-B", MATCH_OWNER_THIRD, CHANNEL_JD, cus_code="1250", ocus_code="T9"),
        _rule("R2-A", MATCH_OWNER_THIRD, CHANNEL_TMALL, cus_code="1250", ocus_code="T9"),
    )
    first = channel_rules.evaluate_channel(
        ChannelOrder(order_id="O-8", cus_code="1250", ocus_code="T9"), rules, now=NOW
    )
    second = channel_rules.evaluate_channel(
        ChannelOrder(order_id="O-8", cus_code="1250", ocus_code="T9"), reversed(rules), now=NOW
    )
    assert first.rule_id == second.rule_id == "R2-A"


def test_rules_from_mapping_produces_owner_only_rules_with_high_gate() -> None:
    rules = channel_rules.rules_from_mapping({"1250": "jd", "710500": "TMALL"})
    assert [rule.match_type for rule in rules] == [MATCH_OWNER_ONLY, MATCH_OWNER_ONLY]
    assert [rule.is_high_gate for rule in rules] == [True, True]
    assert rules[0].source_ref == SOURCE_CONFIG_MAP
    decision = channel_rules.evaluate_channel(
        ChannelOrder(order_id="O-9", cus_code="1250"), rules, now=NOW
    )
    assert decision.channel == CHANNEL_JD


def test_rules_from_mapping_rejects_unknown_channel() -> None:
    with pytest.raises(channel_rules.ChannelRuleError, match="未知渠道"):
        channel_rules.rules_from_mapping({"1250": "PINDUODUO"})


def test_load_rules_reads_csv_and_json(tmp_path: Path) -> None:
    csv_path = tmp_path / "rules.csv"
    csv_path.write_text(
        "rule_id,priority,match_type,channel,is_high_gate,cus_code,ocus_code,pi_class,"
        "order_type_code,effective_from,effective_to,source_ref\n"
        "R2-A,2,OWNER_THIRD,TMALL,true,1250,T9,,,2026-01-01,,biz-2026-11\n",
        encoding="utf-8",
    )
    rules = channel_rules.load_rules(csv_path)
    assert len(rules) == 1
    assert rules[0].rule_id == "R2-A"
    assert rules[0].is_high_gate is True
    assert rules[0].effective_from == datetime(2026, 1, 1)

    json_path = tmp_path / "rules.json"
    json_path.write_text(
        json.dumps(
            [
                {
                    "rule_id": "R1-ORDER",
                    "match_type": "ORDER_CHANNEL",
                    "channel": "JD",
                    "is_high_gate": "yes",
                    "source_ref": "biz",
                }
            ]
        ),
        encoding="utf-8",
    )
    json_rules = channel_rules.load_rules(json_path)
    assert json_rules[0].priority == 1
    assert json_rules[0].is_high_gate is True


def test_load_rules_rejects_broken_payload(tmp_path: Path) -> None:
    bad_json = tmp_path / "bad.json"
    bad_json.write_text('{"not": "a list"}', encoding="utf-8")
    with pytest.raises(channel_rules.ChannelRuleError, match="必须是数组"):
        channel_rules.load_rules(bad_json)

    bad_csv = tmp_path / "bad.csv"
    bad_csv.write_text(
        "rule_id,priority,match_type,channel\n"
        "R1,1,NOT_A_TYPE,JD\n",
        encoding="utf-8",
    )
    with pytest.raises(channel_rules.ChannelRuleError, match="未知 match_type"):
        channel_rules.load_rules(bad_csv)


def test_unknown_ratio_counts_unmapped_decisions() -> None:
    rules = (_rule("R4-OWNER", MATCH_OWNER_ONLY, CHANNEL_JD, cus_code="1250"),)
    decisions = [
        channel_rules.evaluate_channel(
            ChannelOrder(order_id=f"O-{index}", cus_code="1250" if index < 3 else "9999"),
            rules,
            now=NOW,
        )
        for index in range(4)
    ]
    assert channel_rules.unknown_ratio(decisions) == 0.25
    assert channel_rules.unknown_ratio([]) == 0.0


@dataclass
class _Order:
    order_id: str
    cus_code: str | None
    ocus_code: str | None
    pi_class: str | None
    order_type_code: str | None
    predicted_level: str
    card_type: str | None
    observed_at: datetime


def test_build_order_candidates_keeps_rule_trace_and_unknown_is_safe() -> None:
    rules = (
        _rule("R2-THIRD", MATCH_OWNER_THIRD, CHANNEL_TMALL, cus_code="1250", ocus_code="T9"),
    )
    orders = (
        _Order("O-A", "1250", "T9", None, None, "low", "LOW_TRUST_CHECK", NOW),
        _Order("O-B", "9999", None, None, None, "high", None, NOW),
    )
    candidates = audit.build_order_candidates(orders, rules=rules, now=NOW)
    assert [item.entity_key for item in candidates] == ["O-A", "O-B"]
    assert candidates[0].channel == CHANNEL_TMALL
    assert candidates[0].rule_id == "R2-THIRD"
    assert candidates[0].is_high_gate is True
    assert candidates[1].channel == CHANNEL_OTHER
    assert candidates[1].channel_source == SOURCE_UNKNOWN
    assert candidates[1].rule_id is None
