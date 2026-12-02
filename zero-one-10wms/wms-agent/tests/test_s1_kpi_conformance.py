"""设计文档 §4.3 的 12 项 KPI 必须与 `app/s1/metrics.py` 的键、目标值逐条一致。

为什么要有这个门禁：KPI 的键同时也是 PG 表 `agent_s1_metric_daily.metrics` 的 CHECK 约束内容
（V018）。文档改了键名而代码没改，写入侧会在生产才报错；代码改了目标值而文档没改，
日报表会开始「看起来不达标但没人知道标准是什么」。两者都不该靠人去比。
"""

from __future__ import annotations

import re
from pathlib import Path

import pytest

from app.s1 import metrics

DOC = (
    Path(__file__).resolve().parents[1]
    / "docs"
    / "implement"
    / "S1_每日巡检与异常自愈Agent_代码实施设计文档_v2.3-rc1.md"
)

# 形如：`1. `soft_heartbeat_fp_rate` = ...`
KPI_LINE = re.compile(r"^\d+\.\s+`(?P<key>[a-z0-9_]+)`\s*=")
TARGET_TOKEN = re.compile(r"\d+(?:\.\d+)?\s*(?:%|s\b)")
# 「方向 + 带单位数字」。`(?<!n )` 用来跳过样本下限（「月 n ≥ 30」「对照组 n < 10」），
# 它们不是目标值，且文档与代码里的写法本来就不一致（`>=` vs `≥`）。
TARGET_PAIR = re.compile(r"(?<!n )(<=|>=|≤|≥|<|>|=)\s*(\d+(?:\.\d+)?)\s*(?:%|s\b)")


@pytest.fixture(scope="module")
def doc_lines() -> list[str]:
    if not DOC.exists():
        pytest.fail(f"设计文档不存在，KPI 一致性无法验证：{DOC}")
    return DOC.read_text(encoding="utf-8").splitlines()


@pytest.fixture(scope="module")
def section_43(doc_lines: list[str]) -> list[str]:
    start = next(i for i, line in enumerate(doc_lines) if line.startswith("### 4.3"))
    end = next(
        i for i, line in enumerate(doc_lines[start + 1 :], start=start + 1) if line.startswith("### ")
    )
    return doc_lines[start:end]


def test_doc_section_43_lists_exactly_twelve_kpis(section_43: list[str]) -> None:
    listed = [m.group("key") for m in (KPI_LINE.match(line) for line in section_43) if m]

    assert len(listed) == 12
    assert len(set(listed)) == 12


def test_kpi_keys_match_the_document_in_order(section_43: list[str]) -> None:
    listed = tuple(m.group("key") for m in (KPI_LINE.match(line) for line in section_43) if m)

    assert metrics.KPI_KEYS == listed


def test_targets_cover_exactly_the_declared_keys() -> None:
    assert set(metrics.TARGETS) == set(metrics.KPI_KEYS)


def test_every_numeric_target_in_the_doc_appears_in_the_code_target(section_43: list[str]) -> None:
    """只比「带单位的目标值」（`8%`、`300s`），不比公式里的 20 分钟窗口、R3 的 3、10000 单分母。"""

    mismatched: list[str] = []

    for line in section_43:
        match = KPI_LINE.match(line)
        if not match:
            continue
        key = match.group("key")
        body = line[match.end() :]
        wanted = [token.replace(" ", "") for token in TARGET_TOKEN.findall(body)]
        target = metrics.TARGETS[key]
        missing = [number for number in wanted if number.rstrip("%s") not in target]
        if missing:
            mismatched.append(f"{key}: 文档写 {missing}，代码目标为「{target}」")

    assert mismatched == [], "KPI 目标值漂移：\n" + "\n".join(mismatched)


def test_soft_heartbeat_minimum_cards_matches_the_doc(section_43: list[str]) -> None:
    line = next(line for line in section_43 if "soft_heartbeat_fp_rate" in line)

    assert "月 `n >= 30`" in line
    assert metrics.MIN_SOFT_HEARTBEAT_CARDS == 30


def test_net_heal_control_minimum_matches_the_doc(section_43: list[str]) -> None:
    line = next(line for line in section_43 if "net_heal_rate" in line)

    assert "对照组 `n < 10`" in line
    assert metrics.MIN_CONTROL_SAMPLES == 10
    assert metrics.STATUS_INSUFFICIENT_CONTROL == "INSUFFICIENT_CONTROL"


def test_observation_keys_are_not_mistaken_for_design_kpis() -> None:
    assert set(metrics.OBSERVATION_KEYS).isdisjoint(metrics.KPI_KEYS)
    assert "channel_mapping" not in metrics.TARGETS


def test_target_directions_match_the_document(section_43: list[str]) -> None:
    """目标值的方向（`≥` / `≤` / `<` / `=`）必须与文档一致，防止把「不达标」写成「达标」。

    只比「数字在代码目标里出现过」的配对：文档里还有样本下限（「对照组 `n < 10`」）与
    公式里的窗口（`rec_{20m}`），它们不是目标值，比较时会自然落在数字集合之外。
    """

    mismatched: list[str] = []

    for line in section_43:
        match = KPI_LINE.match(line)
        if not match:
            continue
        key = match.group("key")
        doc_pairs = set(TARGET_PAIR.findall(line[match.end() :]))
        code_pairs = set(TARGET_PAIR.findall(metrics.TARGETS[key]))
        code_numbers = {number for _, number in code_pairs}

        missing_in_code = sorted(
            f"{op}{number}" for op, number in doc_pairs
            if number in code_numbers and (op, number) not in code_pairs
        )
        if missing_in_code:
            mismatched.append(f"{key}: 文档方向 {missing_in_code}，代码目标为「{metrics.TARGETS[key]}」")

        missing_in_doc = sorted(
            f"{op}{number}" for op, number in code_pairs if (op, number) not in doc_pairs
        )
        if missing_in_doc:
            mismatched.append(f"{key}: 代码方向 {missing_in_doc}，文档未写")

    assert mismatched == [], "KPI 目标方向漂移：\n" + "\n".join(mismatched)


def test_missing_document_fails_instead_of_skipping() -> None:
    """文档被改名或挪走时必须失败：这条门禁的全部价值就在于「文档还在、还对得上」。"""

    assert DOC.exists()
