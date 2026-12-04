"""S2 影子态提案生成：真实 LLM 调用 → 真实 Token 记账 → V025 提案落库。

边界（与 PRD §7、F-131/F-133 签署口径一致）：

* 只生成**待审批提案**，不触发执行、不改 `decision_status`、不碰 MySQL/C++；
* Token 数**只认 LLM 响应里的 `usage.total_tokens`**，缺字段直接失败关闭——
  绝不按字符数/估算值记账（用户明确要求：不得用假 Token 数）；
* 预算在**调用前**判准入（场景桶 + 全局月桶取劣），**调用后**按真实用量落账；
* 用例解析失败也要先记账：钱已经花出去了，账不能不算。

为什么不放在 `router.py`：这一层没有 HTTP 语义，路由只该负责鉴权与序列化；
生成逻辑要能被离线用例用假 Provider/假仓储完整驱动。
"""

from __future__ import annotations

import json
import re
from dataclasses import dataclass
from datetime import datetime
from typing import Any, Mapping, Protocol, Sequence

from app.contracts import Message, ModelReply, ToolSchema
from app.s2 import proposals as proposals_mod
from app.s2.budget import (
    BudgetError,
    BudgetSnapshot,
    combined_admission,
    global_admission,
    period_key,
)

#: 强制模型只回 JSON 的系统提示。动作码与角色清单直接来自 `proposals.py`，
#: 避免提示词与状态机各自维护一份清单后悄悄漂移。
SYSTEM_PROMPT = """你是仓储 S2 上架场景的提案助手，只输出一个 JSON 对象，不要解释、不要 Markdown。

可用动作码：{action_codes}
可批准角色（owner_role）：{owner_roles}
可会签/否决角色：{approval_roles}

输出结构：
{{
  "action_code": "上面某个动作码",
  "owner_role": "上面某个可批准角色",
  "required_signoffs": ["需要会签的角色"],
  "veto_roles": ["有否决权的角色"],
  "base_preconditions": {{"任意键": "当前库位/批次的可比较前置状态"}},
  "fallback_plan": {{"说明": "提案被拒后的兜底动作"}},
  "options": [
    {{"option_id": "OPT-A", "summary": "一句话说明",
      "target_preconditions": {{"任意键": "执行后必须成立的状态"}}}}
  ],
  "rationale": "为什么这样建议（中文，可引用规则编号）"
}}

硬性要求：
1. options 至少 1 个、最多 3 个，option_id 形如 OPT-A / OPT-B / OPT-C；
2. 每个 option 必须给 target_preconditions，否则执行前无法做 CAS 重验；
3. 只能建议，不能声称已经执行；不得输出任何金额或最终判定。
"""

_OPTION_ID_RE = re.compile(r"^OPT-[A-Z]$")


class ProposalAgentError(RuntimeError):
    """影子提案生成的失败关闭异常。"""


class UsageMissing(ProposalAgentError):
    """LLM 响应里没有可用的 usage，无法记账。"""


class AdmissionDenied(ProposalAgentError):
    """预算档位不允许继续调用 LLM。"""

    def __init__(self, scenario: str, state: str) -> None:
        super().__init__(f"场景 {scenario} 预算档位为 {state}，已降级为规则兜底，不再调用模型")
        self.scenario = scenario
        self.state = state


class CandidateInvalid(ProposalAgentError):
    """模型输出不符合提案结构。"""


class ProviderLike(Protocol):
    async def complete(self, messages: list[Message], tools: list[ToolSchema]) -> ModelReply:
        ...


class ProposalStoreLike(Protocol):
    async def create(self, proposal: Mapping[str, Any], revision: Mapping[str, Any]) -> Any:
        ...


class BudgetStoreLike(Protocol):
    async def ensure(
        self,
        scope_kind: str,
        warehouse: str,
        scenario: str | None,
        at: Any,
        *,
        token_limit: int | None = None,
    ) -> Any:
        ...

    async def consume(
        self, guard_id: str, tokens: int, *, expected_version: int | None = None
    ) -> BudgetSnapshot:
        ...


@dataclass(frozen=True)
class GeneratedProposal:
    """一次成功生成的影子提案。"""

    proposal: dict[str, Any]
    revision: dict[str, Any]
    tokens: int
    usage: dict[str, Any]
    budget: BudgetSnapshot
    global_state: str | None
    replayed: bool


def build_messages(context: Mapping[str, Any]) -> list[Message]:
    """把决策上下文压成一轮对话：系统提示 + 一条 JSON 上下文。"""
    system = SYSTEM_PROMPT.format(
        action_codes=", ".join(sorted(proposals_mod.ACTION_CODES)),
        owner_roles=", ".join(sorted(proposals_mod.ROLES_ALLOWED_TO_APPROVE)),
        approval_roles=", ".join(sorted(proposals_mod.APPROVAL_ROLES)),
    )
    user = json.dumps(context, ensure_ascii=False, sort_keys=True, separators=(",", ":"))
    return [
        Message(role="system", content=system),
        Message(role="user", content=user),
    ]


def usage_tokens(reply: ModelReply) -> tuple[int, dict[str, Any]]:
    """从 OpenAI 兼容响应里取真实用量；缺字段/非法值一律失败关闭。"""
    raw = getattr(reply, "raw", None) or {}
    usage = raw.get("usage") if isinstance(raw, Mapping) else None
    if not isinstance(usage, Mapping):
        raise UsageMissing("LLM 响应缺少 usage 字段，无法记账（拒绝使用估算值）")
    total = usage.get("total_tokens")
    if total is None:
        prompt = usage.get("prompt_tokens")
        completion = usage.get("completion_tokens")
        if prompt is None or completion is None:
            raise UsageMissing("LLM 响应缺少 usage.total_tokens，无法记账（拒绝使用估算值）")
        total = int(prompt) + int(completion)
    if not isinstance(total, int) or total < 0:
        raise UsageMissing(f"usage.total_tokens 非法：{total!r}")
    return total, dict(usage)


def _strip_fence(text: str) -> str:
    stripped = text.strip()
    if not stripped.startswith("```"):
        return stripped
    stripped = stripped.split("\n", 1)[1] if "\n" in stripped else ""
    if stripped.rstrip().endswith("```"):
        stripped = stripped.rstrip()[:-3]
    return stripped.strip()


def parse_candidate(reply: ModelReply) -> dict[str, Any]:
    """把模型回复解析成候选（只做结构校验，业务校验交给 `build_proposal`）。"""
    content = getattr(reply, "content", None)
    if not content or not str(content).strip():
        raise CandidateInvalid("模型未返回内容")
    try:
        candidate = json.loads(_strip_fence(str(content)))
    except json.JSONDecodeError as exc:
        raise CandidateInvalid(f"模型输出不是合法 JSON：{exc}") from exc
    if not isinstance(candidate, Mapping):
        raise CandidateInvalid("模型输出必须是 JSON 对象")

    action_code = candidate.get("action_code")
    if action_code not in proposals_mod.ACTION_CODES:
        raise CandidateInvalid(f"未知动作码：{action_code!r}")

    owner_role = candidate.get("owner_role")
    if owner_role not in proposals_mod.ROLES_ALLOWED_TO_APPROVE:
        raise CandidateInvalid(f"owner_role 不能批准：{owner_role!r}")

    for key in ("required_signoffs", "veto_roles"):
        value = candidate.get(key, [])
        if not isinstance(value, list) or any(not isinstance(v, str) for v in value):
            raise CandidateInvalid(f"{key} 必须是字符串数组")
        unknown = set(value) - proposals_mod.APPROVAL_ROLES
        if unknown:
            raise CandidateInvalid(f"{key} 含未登记角色：{sorted(unknown)}")

    base = candidate.get("base_preconditions")
    if not isinstance(base, Mapping) or not base:
        raise CandidateInvalid("base_preconditions 必须是非空对象（否则执行前无法 CAS 重验）")

    options = candidate.get("options")
    if not isinstance(options, list) or not 1 <= len(options) <= 3:
        raise CandidateInvalid("options 必须是 1~3 个元素的数组")
    normalized: list[dict[str, Any]] = []
    for index, option in enumerate(options):
        if not isinstance(option, Mapping):
            raise CandidateInvalid(f"options[{index}] 必须是对象")
        option_id = option.get("option_id")
        if not isinstance(option_id, str) or not _OPTION_ID_RE.match(option_id):
            raise CandidateInvalid(f"options[{index}].option_id 形态不合法：{option_id!r}")
        target = option.get("target_preconditions")
        if not isinstance(target, Mapping) or not target:
            raise CandidateInvalid(f"options[{index}] 缺少 target_preconditions")
        summary = option.get("summary")
        if not isinstance(summary, str) or not summary.strip():
            raise CandidateInvalid(f"options[{index}] 缺少 summary")
        normalized.append(
            {
                "option_id": option_id,
                "summary": summary.strip()[:200],
                "target_preconditions": dict(target),
                # 目标前置条件哈希由服务端算，不采信模型自报值
                "target_precondition_hash": proposals_mod.canonical_hash(dict(target)),
            }
        )
    if len({o["option_id"] for o in normalized}) != len(normalized):
        raise CandidateInvalid("options 的 option_id 重复")

    fallback = candidate.get("fallback_plan")
    if not isinstance(fallback, Mapping):
        raise CandidateInvalid("fallback_plan 必须是对象")

    rationale = candidate.get("rationale")
    if not isinstance(rationale, str) or not rationale.strip():
        raise CandidateInvalid("缺少 rationale")

    return {
        "action_code": action_code,
        "owner_role": owner_role,
        "required_signoffs": list(dict.fromkeys(candidate.get("required_signoffs", []))),
        "veto_roles": list(dict.fromkeys(candidate.get("veto_roles", []))),
        "base_preconditions": dict(base),
        "fallback_plan": dict(fallback),
        "options": normalized,
        "rationale": rationale.strip(),
    }


async def generate_shadow_proposal(
    *,
    provider: ProviderLike,
    proposal_store: ProposalStoreLike,
    budget_store: BudgetStoreLike,
    warehouse: str,
    scenario: str,
    context: Mapping[str, Any],
    at: datetime,
    snapshot_token: str,
    config_hash: str,
    decision_unit_ids: Sequence[str],
    owner_actor_id: str | None = None,
    manifest_id: str | None = None,
    token_limit: int | None = None,
    global_token_limit: int | None = None,
) -> GeneratedProposal:
    """生成一条影子提案。

    顺序是刻意的：**准入 → 调模型 → 取真实用量 → 记账 → 解析 → 落库**。
    解析放在记账之后，因为模型调用已经发生、token 已经消耗，
    不能因为输出格式不对就把这笔消耗藏起来。
    全局月桶的上限仍待签署，因此 `global_token_limit` 为空时只记账不判准入，
    并把 `global_state` 记为 None，让调用方知道「本次没校验全局兜底」。
    """
    day_bucket = await budget_store.ensure("SCENARIO_DAY", warehouse, scenario, at, token_limit=token_limit)
    day_snapshot = day_bucket.snapshot if hasattr(day_bucket, "snapshot") else day_bucket

    global_snapshot: BudgetSnapshot | None = None
    if global_token_limit is not None:
        month_bucket = await budget_store.ensure(
            "GLOBAL_MONTH", warehouse, None, at, token_limit=global_token_limit
        )
        global_snapshot = month_bucket.snapshot if hasattr(month_bucket, "snapshot") else month_bucket

    admission = combined_admission(
        day_snapshot.state, global_snapshot.state if global_snapshot else None, scenario
    )
    if admission == "DEGRADE":
        cause = day_snapshot.state
        if global_snapshot is not None and global_admission(global_snapshot.state)[scenario] == "DEGRADE":
            cause = global_snapshot.state
        raise AdmissionDenied(scenario, cause)

    reply = await provider.complete(build_messages(context), [])
    tokens, usage = usage_tokens(reply)
    snapshot = await budget_store.consume(
        day_snapshot.guard_id, tokens, expected_version=day_snapshot.version
    )
    if global_snapshot is not None:
        await budget_store.consume(global_snapshot.guard_id, tokens, expected_version=global_snapshot.version)

    candidate = parse_candidate(reply)

    dedup_subject = {
        "warehouse": warehouse,
        "scenario": scenario,
        "decision_unit_ids": list(decision_unit_ids),
    }
    try:
        proposal = proposals_mod.build_proposal(
            warehouse=warehouse,
            scenario=scenario,
            action_code=candidate["action_code"],
            owner_role=candidate["owner_role"],
            decision_unit_ids=decision_unit_ids,
            subject=dedup_subject,
            at=at,
            snapshot_token=snapshot_token,
            config_hash=config_hash,
            manifest_id=manifest_id,
            required_signoffs=candidate["required_signoffs"],
            veto_roles=candidate["veto_roles"],
            owner_actor_id=owner_actor_id,
        )
    except proposals_mod.ProposalError as exc:
        raise CandidateInvalid(f"模型提案无法通过业务校验：{exc}") from exc

    revision = {
        "options": candidate["options"],
        "option_count": len(candidate["options"]),
        "fallback_plan": candidate["fallback_plan"],
        "base_preconditions": candidate["base_preconditions"],
        "base_precondition_hash": proposals_mod.canonical_hash(candidate["base_preconditions"]),
        "evidence_items": [],
        "rule_hits": [],
        "rationale": candidate["rationale"],
        "candidate_set_hash": proposals_mod.canonical_hash(candidate["options"]),
        "config_hash": config_hash,
        "created_by": owner_actor_id or "s2-agent",
    }

    created = await proposal_store.create(proposal, revision)
    return GeneratedProposal(
        proposal=dict(proposal),
        revision=revision,
        tokens=tokens,
        usage=usage,
        budget=snapshot,
        global_state=global_snapshot.state if global_snapshot else None,
        replayed=bool(getattr(created, "replayed", False)),
    )
