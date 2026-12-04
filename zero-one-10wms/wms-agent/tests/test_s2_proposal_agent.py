"""`app/s2/proposal_agent.py` 的离线用例：不连 LLM、不连 PG。"""

from __future__ import annotations

import json
from datetime import datetime, timezone

import pytest

from app.contracts import ModelReply
from app.s2 import proposal_agent as agent
from app.s2.budget import BudgetSnapshot
from app.s2.proposals import canonical_hash

AT = datetime(2026, 12, 4, 9, 0, tzinfo=timezone.utc)


def snapshot(**overrides) -> BudgetSnapshot:
    base = dict(
        guard_id="bg-000000000000000000000000",
        scope_kind="SCENARIO_DAY",
        warehouse="W01",
        scenario="B",
        period_key="2026-12-04",
        token_limit=20000,
        tokens_used=0,
        state="NORMAL",
        version=1,
    )
    base.update(overrides)
    return BudgetSnapshot(**base)


def candidate(**overrides) -> dict:
    body = {
        "action_code": "SUBOPTIMAL_ZONE_PUTAWAY",
        "owner_role": "s1_ops",
        "required_signoffs": ["ckjl"],
        "veto_roles": ["s2_qa"],
        "base_preconditions": {"bin_id": "B-01-02", "version": 3},
        "fallback_plan": {"说明": "回主库位等待"},
        "options": [
            {
                "option_id": "OPT-A",
                "summary": "次优库位先上",
                "target_preconditions": {"bin_id": "B-01-03"},
            }
        ],
        "rationale": "B-06 灰区，主渠道不达标但次优渠道可售",
    }
    body.update(overrides)
    return body


def reply(
    payload: dict | None = None,
    *,
    usage: dict | None = None,
    content: str | None = None,
) -> ModelReply:
    text = content if content is not None else json.dumps(payload, ensure_ascii=False)
    raw: dict = {"usage": usage} if usage is not None else {}
    return ModelReply(content=text, raw=raw)


class FakeProvider:
    def __init__(self, model_reply: ModelReply) -> None:
        self.model_reply = model_reply
        self.calls = 0
        self.last_messages = []

    async def complete(self, messages, tools):
        self.calls += 1
        self.last_messages = list(messages)
        return self.model_reply


class FakeBudgetStore:
    def __init__(self, *, day=None, month=None) -> None:
        self.day = day or snapshot()
        self.month = month
        self.ensured: list[tuple] = []
        self.consumed: list[tuple[str, int]] = []

    async def ensure(self, scope_kind, warehouse, scenario, at, *, token_limit=None):
        self.ensured.append((scope_kind, warehouse, scenario, token_limit))
        chosen = self.day if scope_kind == "SCENARIO_DAY" else self.month
        return type("Ensure", (), {"snapshot": chosen, "created": True})()

    async def consume(self, guard_id, tokens, *, expected_version=None):
        self.consumed.append((guard_id, tokens))
        return snapshot(tokens_used=self.day.tokens_used + tokens)


class FakeProposalStore:
    def __init__(self) -> None:
        self.created: list[tuple[dict, dict]] = []

    async def create(self, proposal, revision):
        self.created.append((dict(proposal), dict(revision)))
        return type("Result", (), {"replayed": False, "proposal": dict(proposal)})()


async def generate(**overrides):
    provider = overrides.pop(
        "provider",
        FakeProvider(reply(candidate(), usage={"prompt_tokens": 120, "completion_tokens": 80})),
    )
    budget = overrides.pop("budget", FakeBudgetStore())
    store = overrides.pop("store", FakeProposalStore())
    kwargs = dict(
        provider=provider,
        proposal_store=store,
        budget_store=budget,
        warehouse="W01",
        scenario="B",
        context={"decision_unit_ids": ["U1"], "candidate_bins": ["B-01-03"]},
        at=AT,
        snapshot_token="snap-1",
        config_hash="a" * 64,
        decision_unit_ids=["U1"],
        owner_actor_id="u-1",
    )
    kwargs.update(overrides)
    result = await agent.generate_shadow_proposal(**kwargs)
    return result, provider, budget, store


async def test_happy_path_records_real_usage_and_persists_proposal() -> None:
    generated, provider, budget, store = await generate()

    assert provider.calls == 1
    assert generated.tokens == 200
    assert budget.consumed == [(generated.budget.guard_id, 200)]
    proposal, revision = store.created[0]
    assert proposal["scenario"] == "B"
    assert proposal["action_code"] == "SUBOPTIMAL_ZONE_PUTAWAY"
    assert proposal["state"] == "PENDING_APPROVAL"
    assert revision["option_count"] == 1
    assert revision["options"][0]["target_precondition_hash"] == canonical_hash({"bin_id": "B-01-03"})
    assert revision["base_precondition_hash"] == canonical_hash({"bin_id": "B-01-02", "version": 3})


async def test_missing_usage_fails_closed_without_charging() -> None:
    provider = FakeProvider(ModelReply(content=json.dumps(candidate()), raw={}))
    budget = FakeBudgetStore()
    with pytest.raises(agent.UsageMissing):
        await generate(provider=provider, budget=budget)
    assert budget.consumed == [], "缺 usage 时绝不能记账"


async def test_degraded_dispatches_rule_only_and_skips_llm() -> None:
    provider = FakeProvider(reply(candidate(), usage={"total_tokens": 10}))
    budget = FakeBudgetStore(day=snapshot(state="DEGRADED_RULE_ONLY", tokens_used=20000))
    with pytest.raises(agent.AdmissionDenied) as info:
        await generate(provider=provider, budget=budget)
    assert info.value.state == "DEGRADED_RULE_ONLY"
    assert provider.calls == 0
    assert budget.consumed == []


async def test_global_month_95_blocks_c_but_not_b() -> None:
    month = snapshot(scope_kind="GLOBAL_MONTH", warehouse="*", scenario="", state="DEGRADE_C")
    provider = FakeProvider(reply(candidate(), usage={"total_tokens": 10}))
    budget = FakeBudgetStore(day=snapshot(scenario="C", token_limit=18000), month=month)

    with pytest.raises(agent.AdmissionDenied) as info:
        await generate(provider=provider, budget=budget, scenario="C", global_token_limit=100000)
    assert info.value.scenario == "C"

    allowed = FakeBudgetStore(day=snapshot(scenario="B"), month=month)
    generated, *_ = await generate(
        provider=FakeProvider(reply(candidate(), usage={"total_tokens": 10})),
        budget=allowed,
        global_token_limit=100000,
    )
    assert generated.global_state == "DEGRADE_C"


async def test_global_month_exhausted_blocks_both() -> None:
    month = snapshot(scope_kind="GLOBAL_MONTH", warehouse="*", scenario="", state="DEGRADED_RULE_ONLY")
    provider = FakeProvider(reply(candidate(), usage={"total_tokens": 10}))
    budget = FakeBudgetStore(month=month)
    with pytest.raises(agent.AdmissionDenied):
        await generate(provider=provider, budget=budget, global_token_limit=100000)
    assert provider.calls == 0


async def test_unknown_action_code_is_rejected_before_persisting() -> None:
    bad = candidate(action_code="RELOCATE")
    provider = FakeProvider(reply(bad, usage={"total_tokens": 10}))
    store = FakeProposalStore()
    with pytest.raises(agent.CandidateInvalid):
        await generate(provider=provider, store=store)
    assert store.created == []


async def test_fenced_json_is_accepted() -> None:
    fenced = "```json\n" + json.dumps(candidate(), ensure_ascii=False) + "\n```"
    provider = FakeProvider(ModelReply(content=fenced, raw={"usage": {"total_tokens": 7}}))
    generated, *_ = await generate(provider=provider)
    assert generated.tokens == 7


async def test_option_without_target_preconditions_is_rejected() -> None:
    bad = candidate(options=[{"option_id": "OPT-A", "summary": "缺目标前置"}])
    with pytest.raises(agent.CandidateInvalid):
        await generate(provider=FakeProvider(reply(bad, usage={"total_tokens": 5})))


async def test_usage_falls_back_to_prompt_plus_completion() -> None:
    provider = FakeProvider(reply(candidate(), usage={"prompt_tokens": 30, "completion_tokens": 12}))
    generated, *_ = await generate(provider=provider)
    assert generated.tokens == 42


async def test_invalid_role_in_candidate_is_rejected() -> None:
    bad = candidate(owner_role="s2_qa")
    with pytest.raises(agent.CandidateInvalid):
        await generate(provider=FakeProvider(reply(bad, usage={"total_tokens": 5})))


async def test_prompt_lists_action_codes_and_roles() -> None:
    provider = FakeProvider(reply(candidate(), usage={"total_tokens": 1}))
    await generate(provider=provider)
    system = provider.last_messages[0]
    assert system.role == "system"
    assert "SUBOPTIMAL_ZONE_PUTAWAY" in system.content
    assert "s1_ops" in system.content
    assert "RELOCATE_THEN_PUTAWAY" in system.content
