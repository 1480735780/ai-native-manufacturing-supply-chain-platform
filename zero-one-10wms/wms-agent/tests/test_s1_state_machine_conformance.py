"""状态机校准：`app/s1/state_machine.py` 的 23 条迁移必须与设计文档 §6.4 的表一致。

这条测试存在的理由：23 条边是散落在 6 个模块里的隐式契约（抽屉、对账、Saga、恢复台都按
它判断），而文档里的表是唯一一次被人完整写下来的地方。两边一旦不同步，症状是"某条路径
永远进不去"或"某个状态再也没有出口"，而单元测试各自都绿。

结论口径：
- `(from, to)` 直接与文档表格逐行比对（文档改了就要改代码，或反过来先改文档）；
- 触发方（actors）逐行硬编码，因为文档里有一半写的是"主责/上级/替补岗"这类角色描述、
  而不是代码里的枚举值，硬编码比解析更能暴露漂移。
"""

from __future__ import annotations

import re
from pathlib import Path

import pytest

from app.s1.state_machine import RULES, RULES_BY_NUMBER

DOC_PATH = (
    Path(__file__).resolve().parents[1]
    / "docs"
    / "implement"
    / "S1_每日巡检与异常自愈Agent_代码实施设计文档_v2.3-rc1.md"
)

# 文档 §6.4 那 23 行的触发方。文档原文摘录见每行注释。
EXPECTED_ACTORS: dict[int, tuple[str, ...]] = {
    1: ("slow_tick",),                       # SlowTick
    2: ("slow_tick", "tick_engine"),         # SlowTick/Tick
    3: ("slow_tick",),                       # SlowTick
    4: ("tick_engine",),                     # TickEngine
    5: ("timeout_watcher",),                 # TimeoutWatcher
    6: ("s1_sup", "ckjl", "gly"),            # "上级/替补岗（/takeover）"
    7: ("timeout_watcher",),                 # TimeoutWatcher
    8: ("ckjl", "gly"),                      # ckjl/gly（/takeover）
    9: ("ckjl", "gly"),                      # ckjl/gly（/close）
    10: ("primary",),                        # 主责角色（/reject）
    11: ("tick_engine",),                    # TickEngine
    12: ("tick_engine",),                    # TickEngine
    13: ("s1_ldr",),                         # s1_ldr（/claim）
    14: ("timeout_watcher",),                # TimeoutWatcher
    15: ("s1_ldr",),                         # s1_ldr（/report-cause）
    16: ("primary", "auto_action_executor"),  # 主责（/approve、/redecide）或 AutoActionExecutor
    17: ("saga_runner",),                    # SagaRunner
    18: ("saga_runner", "s1_sup", "ckjl"),   # SagaRunner / /resume
    19: ("s1_sup", "ckjl", "reconciler"),    # s1_sup/ckjl（/compensate）/ Reconciler
    20: ("verifier",),                       # Verifier
    21: ("verifier",),                       # Verifier
    22: ("s1_sup", "ckjl"),                  # s1_sup/ckjl（/takeover、/close）
    23: ("primary",),                        # 主责（/executions/{id}/undo）
}

CARD_STATES = {
    "OBSERVING",
    "PENDING_ACTION",
    "ESCALATED",
    "FALLBACK_TRIGGERED",
    "REJECTED_COOLDOWN",
    "CLAIMED",
    "EXECUTING",
    "PARTIAL_FAILED",
    "VERIFYING",
    "CLOSED_EXITED",
    "CLOSED_CLEARED",
    "CLOSED_HEALED",
    "CLOSED_MANUAL",
    "ESCALATED_RELAPSE",
}

ROW_RE = re.compile(r"^\|\s*(\d+)\s*\|(.+)\|\s*$")


def _clean(cell: str) -> str:
    return cell.replace("`", "").strip()


def _split_states(cell: str) -> tuple[str | None, ...]:
    text = _clean(cell)
    if text in {"[*]", "*", ""}:
        return (None,)
    parts = [part.strip() for part in re.split(r"[/、]", text) if part.strip()]
    return tuple(part if part != "*" else None for part in parts)


def _doc_rows() -> dict[int, tuple[tuple[str | None, ...], tuple[str, ...]]]:
    """从设计文档里抽出 §6.4 的迁移表：{编号: (来源, 目标)}。"""

    if not DOC_PATH.is_file():
        pytest.fail(f"设计文档不在预期位置：{DOC_PATH}")

    rows: dict[int, tuple[tuple[str | None, ...], tuple[str, ...]]] = {}
    for line in DOC_PATH.read_text(encoding="utf-8").splitlines():
        match = ROW_RE.match(line)
        if not match:
            continue
        number = int(match.group(1))
        if number < 1 or number > 23:
            continue
        cells = match.group(2).split("|")
        if len(cells) < 2:
            continue
        rows[number] = (_split_states(cells[0]), _split_states(cells[1]))
    return rows


def test_document_still_has_all_23_rows() -> None:
    rows = _doc_rows()
    assert sorted(rows) == list(range(1, 24)), f"设计文档 §6.4 表不完整：{sorted(rows)}"


def test_code_has_all_23_rules_without_gaps() -> None:
    assert len(RULES) == 23
    assert sorted(RULES_BY_NUMBER) == list(range(1, 24))


@pytest.mark.parametrize("number", list(range(1, 24)))
def test_sources_and_targets_match_document(number: int) -> None:
    doc_sources, doc_targets = _doc_rows()[number]
    rule = RULES_BY_NUMBER[number]

    assert rule.sources == doc_sources, (
        f"第 {number} 条迁移的来源与文档不一致：代码 {rule.sources} / 文档 {doc_sources}"
    )
    assert rule.targets == doc_targets, (
        f"第 {number} 条迁移的目标与文档不一致：代码 {rule.targets} / 文档 {doc_targets}"
    )


@pytest.mark.parametrize("number", list(range(1, 24)))
def test_actors_match_expected_role_set(number: int) -> None:
    rule = RULES_BY_NUMBER[number]
    assert tuple(sorted(rule.actors)) == tuple(sorted(EXPECTED_ACTORS[number])), (
        f"第 {number} 条迁移的触发方变了：代码 {rule.actors} / 预期 {EXPECTED_ACTORS[number]}"
    )


def test_every_state_in_the_table_is_a_known_card_state() -> None:
    seen: set[str] = set()
    for rule in RULES:
        seen.update(state for state in rule.sources if state is not None)
        seen.update(rule.targets)
    assert seen <= CARD_STATES, f"出现了文档没定义的卡片状态：{sorted(seen - CARD_STATES)}"


def test_terminal_states_have_no_outgoing_edge() -> None:
    """`CLOSED_*` 是终态：除了 23 条表里那条"已结案被撤销"的回退，不应再有出口。"""

    closed = {state for state in CARD_STATES if state.startswith("CLOSED_")}
    outgoing = {
        rule.number
        for rule in RULES
        for state in rule.sources
        if state in closed
    }
    assert outgoing == {23}, f"终态出现了计划外的出口：规则 {sorted(outgoing)}"


# --------------------------------------------------------------------------------------
# 同一节 §6.4 的第 2 张表：9 类卡片的 SLA（一阶段 escalate_at / 二阶段 fallback_at）。
# 两侧各存一份事实（文档给人看、代码给调度器用），偏差的后果是"卡片提前/延后升级"，
# 而这种偏差不会让任何单测变红。
# --------------------------------------------------------------------------------------

DURATION_RE = re.compile(r"([+-])(\d+)\s*(min|h|d)")
BACKTICK_RE = re.compile(r"`([^`]+)`")
SLA_HEADER = "| 卡片类型 | 主责 |"


def _minutes(cell: str) -> int | None:
    match = DURATION_RE.search(cell)
    if not match:
        return None
    sign = -1 if match.group(1) == "-" else 1
    amount = int(match.group(2))
    unit = match.group(3)
    factor = {"min": 1, "h": 60, "d": 1440}[unit]
    return sign * amount * factor


def _doc_sla_rows() -> dict[str, tuple[int | None, int | None]]:
    if not DOC_PATH.is_file():
        pytest.fail(f"设计文档不在预期位置：{DOC_PATH}")

    lines = DOC_PATH.read_text(encoding="utf-8").splitlines()
    try:
        start = next(i for i, line in enumerate(lines) if line.startswith(SLA_HEADER))
    except StopIteration:  # pragma: no cover - 文档结构调整时给出明确失败
        pytest.fail("设计文档 §6.4 找不到 SLA 表头")

    rows: dict[str, tuple[int | None, int | None]] = {}
    for line in lines[start + 2 :]:
        if not line.startswith("|"):
            break
        cells = [cell.strip() for cell in line.strip().strip("|").split("|")]
        if len(cells) < 4:
            continue
        names = BACKTICK_RE.findall(cells[0])
        if not names:
            continue
        card_type = names[0]
        rows[card_type] = (_minutes(cells[2]), _minutes(cells[3]))
    return rows


def test_document_sla_table_has_nine_card_types() -> None:
    rows = _doc_sla_rows()
    assert len(rows) == 9, f"设计文档 §6.4 的 SLA 表应有 9 类卡片，实际 {sorted(rows)}"


@pytest.mark.parametrize(
    "card_type",
    ["STALL_LEADER", "STALL_SUP", "ECON_CUTOFF", "ORDER_SPLIT", "CS_NOTIFY", "ECON_GRAY",
     "LOW_TRUST_CHECK", "CLEARANCE_PROPOSAL"],
)
def test_sla_minutes_match_document(card_type: str) -> None:
    from app.s1.card_service import SLA_MINUTES

    expected = _doc_sla_rows()[card_type]
    assert all(value is not None for value in expected), f"{card_type} 的 SLA 在文档里解析不出来"
    assert SLA_MINUTES[card_type] == expected, (
        f"{card_type} 的 SLA 与文档不一致：代码 {SLA_MINUTES[card_type]} / 文档 {expected}"
    )


def test_ttl_notice_is_absolute_not_relative() -> None:
    """`TTL_NOTICE` 用绝对到期时刻（到期前 24h / 到期时刻），不该进相对分钟表。"""

    from app.s1.card_service import KNOWN_CARD_TYPES, SLA_MINUTES
    from app.s1.axis4 import shadow_sla_minutes

    doc = _doc_sla_rows()["TTL_NOTICE"]
    assert doc[0] == -1440, f"文档里 TTL 一阶段应是到期前 24h（-1440 分钟），实际 {doc[0]}"
    assert doc[1] is None, "文档里 TTL 二阶段是「到期时刻」而非相对分钟"

    assert "TTL_NOTICE" in KNOWN_CARD_TYPES
    assert "TTL_NOTICE" not in SLA_MINUTES, "TTL 进了相对分钟表，调度器会按建卡时间算错"
    assert shadow_sla_minutes("TTL_NOTICE") == (0, 0)


def test_axis4_shadow_sla_matches_document() -> None:
    from app.s1.axis4 import shadow_sla_minutes

    rows = _doc_sla_rows()
    for card_type in ("LOW_TRUST_CHECK", "CLEARANCE_PROPOSAL"):
        assert shadow_sla_minutes(card_type) == rows[card_type], (
            f"{card_type} 的影子 SLA 与文档不一致："
            f"代码 {shadow_sla_minutes(card_type)} / 文档 {rows[card_type]}"
        )
