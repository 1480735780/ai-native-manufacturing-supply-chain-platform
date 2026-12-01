"""M3 前置第 3 件：跨库补偿异步对账（`S1CompensationReconciler`）。

契约见设计文档 §6.3 附录 C 契约 3 与 §4.4 协议测试 3：

- 补偿调用使用**独立**幂等键 ``comp:{exec_id}:{step_seq}``，补偿事务在 MySQL 侧把
  正向的 ``s1_idempotency_record`` 置 ``COMPENSATED``；
- PG 侧先置 ``COMPENSATING``，随后才调补偿口——所以「MySQL 已提交、PG 没更新成功」
  是一个必然存在的窗口，两边会永久停在不一致上；
- 本模块每 60 秒读一次 PG 里 ``COMPENSATING`` 的执行，逐个步骤去 MySQL 幂等表问
  ``comp:{exec_id}:{step_seq}`` 的最终状态，**全部收敛才**把 PG 收敛为 ``COMPENSATED``；
- 任何步骤终态失败、状态认不出、或根本没有步骤事实，都**不收敛**：停在
  ``COMPENSATING``，落步骤级证据交人工（恢复台）——宁可让人看，也不许猜着抹平；
- ``/resume`` 强守卫：只有 ``PARTIAL_FAILED`` 允许旧 Saga 续跑，其余状态一律物理禁止。

本模块是纯领域件：不 import psycopg / httpx，PG 与 HTTP 都通过 Protocol 端口注入，
这样判定逻辑可以完全脱库脱网测试（``tests/test_s1_compensation.py``）。
"""

from __future__ import annotations

from dataclasses import dataclass, field
from datetime import datetime
from typing import Any, Mapping, Protocol, Sequence

from app.s1.state_machine import utc_now

# PG 侧可能出现的执行状态（V016 的 chk_s1_execution_status）。
EXECUTION_STATUS_COMPENSATING = "COMPENSATING"
EXECUTION_STATUS_COMPENSATED = "COMPENSATED"
EXECUTION_STATUS_PARTIAL_FAILED = "PARTIAL_FAILED"

# MySQL 幂等记录里表示「这笔补偿已经落地」的两个终态。
CONVERGED_STATES = frozenset({"SUCCEEDED", "COMPENSATED"})
# 还在路上：NOT_FOUND = 已回滚或仍在途（附录 C 契约 3 明示），必须原键重试。
IN_FLIGHT_STATES = frozenset({"NOT_FOUND", "COMMITTED_PENDING_RESP"})
# 补偿确定性失败：再问一万次也是失败，只能人工处理。
STUCK_STATES = frozenset({"FAILED_TERMINAL"})

VERDICT_CONVERGED = "CONVERGED"
VERDICT_IN_FLIGHT = "IN_FLIGHT"
VERDICT_STUCK = "STUCK"
VERDICT_UNAVAILABLE = "UNAVAILABLE"

ACTION_CONVERGE = "CONVERGE"
ACTION_WAIT = "WAIT"
ACTION_ESCALATE = "ESCALATE"

KEY_TEMPLATE = "comp:{execution_id}:{step_seq}"
COMPENSATION_KEY_PREFIX = "comp:"
DEFAULT_BATCH_LIMIT = 50
DEFAULT_INTERVAL_SECONDS = 60


class CompensationKeyError(ValueError):
    """补偿键非法：空执行号或非正步骤号会被 MySQL 当成另一笔记录。"""


def compensation_key(execution_id: str, step_seq: int) -> str:
    """拼补偿幂等键；与 Java 侧 ``COMPENSATION_KEY_PREFIX`` 逐字一致。"""
    token = (execution_id or "").strip()
    if not token:
        raise CompensationKeyError("execution_id 不能为空")
    if isinstance(step_seq, bool) or not isinstance(step_seq, int) or step_seq <= 0:
        raise CompensationKeyError("step_seq 必须是正整数")
    return KEY_TEMPLATE.format(execution_id=token, step_seq=step_seq)


def step_lookup_key(execution_id: str, step: "StepFact") -> str:
    """这一步该用哪个键去问补偿是否落地。

    ``agent_s1_execution_steps.idempotency_key`` 存的是**正向键**
    ``{exec_id}:{step_seq}``。它和补偿键 ``comp:{exec_id}:{step_seq}`` 只差一个前缀，
    但拿正向键去查会读到 ``SUCCEEDED``——而 ``SUCCEEDED`` 在
    :data:`CONVERGED_STATES` 里，于是对账器会把「一步都没补偿」的执行判成
    ``COMPENSATED``。这是最坏的一种假收敛：状态对了，事没做。

    所以只有存储值本身就是 ``comp:`` 键时才采信，其余一律按步骤号重新推导。
    """

    token = (step.idempotency_key or "").strip()
    if token.startswith(COMPENSATION_KEY_PREFIX):
        return token
    return compensation_key(execution_id, step.step_seq)


@dataclass(frozen=True)
class IdempotencyView:
    """一次幂等查询的结果（Java ``S1IdempotencyView`` 的 data 段）。"""

    key: str
    state: str
    final: bool = False
    retryable: bool = False
    advice: str = ''
    service_name: str | None = None
    response_json: str | None = None

    @classmethod
    def from_payload(cls, key: str, payload: Mapping[str, Any]) -> IdempotencyView:
        """从 ``JsonVO.data`` 解析；缺失的布尔量按「不肯定」处理（false）。"""
        data = payload.get("data") if isinstance(payload, Mapping) else None
        if not isinstance(data, Mapping):
            data = {}
        state = str(data.get("state") or "").strip().upper()
        return cls(
            key=key,
            state=state,
            final=_flag(data.get("final")),
            retryable=_flag(data.get("retryable")),
            advice=str(data.get("advice") or ""),
            service_name=_optional_text(data.get("serviceName")),
            response_json=_optional_text(data.get("responseJson")),
        )

    @property
    def verdict(self) -> str:
        """把 6 种幂等状态压成对账需要的 4 种结论。"""
        if self.state in CONVERGED_STATES:
            return VERDICT_CONVERGED
        if self.state in IN_FLIGHT_STATES:
            return VERDICT_IN_FLIGHT
        if self.state in STUCK_STATES:
            return VERDICT_STUCK
        # 认不出的状态（含空串）既不判成功也不判重试：交人工。
        return VERDICT_STUCK

    @property
    def reason(self) -> str:
        if self.state:
            return self.state
        return "UNKNOWN_STATE"


@dataclass(frozen=True)
class StepFact:
    """PG 里的一步执行事实。"""

    step_seq: int
    action_code: str
    status: str
    idempotency_key: str | None = None


@dataclass(frozen=True)
class ExecutionFact:
    """PG 里的一条执行事实。"""

    execution_id: str
    card_id: str
    status: str
    updated_at: datetime | None
    steps: tuple[StepFact, ...] = ()


@dataclass(frozen=True)
class ReconcilePlan:
    """单条执行的对账结论。"""

    execution_id: str
    action: str
    reason: str
    converged_steps: tuple[int, ...] = ()
    pending_steps: tuple[int, ...] = ()
    stuck_steps: tuple[int, ...] = ()

    @property
    def converge(self) -> bool:
        return self.action == ACTION_CONVERGE

    def as_dict(self) -> dict[str, Any]:
        return {
            "executionId": self.execution_id,
            "action": self.action,
            "reason": self.reason,
            "convergedSteps": list(self.converged_steps),
            "pendingSteps": list(self.pending_steps),
            "stuckSteps": list(self.stuck_steps),
        }


def plan_for(
    execution: ExecutionFact, views: Mapping[int, IdempotencyView]
) -> ReconcilePlan:
    """把「一条执行 + 每步的查询结果」判成收敛 / 等待 / 升级。

    收敛的唯一条件是**每步都已在 MySQL 侧落地**。少一步不收敛，多一步（PG 有而
    查询没覆盖）也不收敛——后者通常意味着有步骤还没被调过补偿，收敛它就是掩盖。
    """
    if execution.status != EXECUTION_STATUS_COMPENSATING:
        return ReconcilePlan(
            execution_id=execution.execution_id,
            action=ACTION_WAIT,
            reason=f"NOT_COMPENSATING:{execution.status}",
        )
    if not execution.steps:
        # 没有步骤事实就没有判断依据：不许把「没写过步骤」当成「补偿都成功了」。
        return ReconcilePlan(
            execution_id=execution.execution_id,
            action=ACTION_ESCALATE,
            reason="NO_STEP_FACTS",
        )

    converged: list[int] = []
    pending: list[int] = []
    stuck: list[int] = []
    for step in execution.steps:
        view = views.get(step.step_seq)
        if view is None:
            pending.append(step.step_seq)
            continue
        verdict = view.verdict
        if verdict == VERDICT_CONVERGED:
            converged.append(step.step_seq)
        elif verdict == VERDICT_STUCK:
            stuck.append(step.step_seq)
        else:
            pending.append(step.step_seq)

    ordered = tuple(sorted(step.step_seq for step in execution.steps))
    if stuck:
        return ReconcilePlan(
            execution_id=execution.execution_id,
            action=ACTION_ESCALATE,
            reason=f"STEP_COMPENSATION_FAILED:{','.join(str(n) for n in sorted(stuck))}",
            converged_steps=tuple(sorted(converged)),
            pending_steps=tuple(sorted(pending)),
            stuck_steps=tuple(sorted(stuck)),
        )
    if len(converged) < len(ordered):
        return ReconcilePlan(
            execution_id=execution.execution_id,
            action=ACTION_WAIT,
            reason=f"STEPS_PENDING:{len(converged)}/{len(ordered)}",
            converged_steps=tuple(sorted(converged)),
            pending_steps=tuple(sorted(pending)),
            stuck_steps=(),
        )
    return ReconcilePlan(
        execution_id=execution.execution_id,
        action=ACTION_CONVERGE,
        reason="ALL_STEPS_CONVERGED",
        converged_steps=tuple(sorted(converged)),
        pending_steps=(),
        stuck_steps=(),
    )


def resume_block_reason(status: str | None) -> str | None:
    """``/resume`` 强守卫：返回 None 表示允许续跑，否则返回禁止理由。

    设计文档 §6.3：``/resume`` 必须物理禁止非 ``PARTIAL_FAILED`` 的执行续跑。
    ``COMPENSATED`` 尤其危险——补偿已经落地，再续跑一次正向 Saga 就是重复执行。
    """
    normalized = (status or "").strip().upper()
    if normalized == EXECUTION_STATUS_PARTIAL_FAILED:
        return None
    if not normalized:
        return "EXECUTION_NOT_FOUND"
    return f"EXECUTION_NOT_RESUMABLE:{normalized}"


class ExecutionReader(Protocol):
    """读 PG 里待对账的执行。"""

    async def list_compensating(self, limit: int) -> Sequence[ExecutionFact]:
        ...


class IdempotencyReader(Protocol):
    """问 MySQL 侧（经 Java 端点）一笔幂等记录的状态。"""

    async def lookup(self, key: str) -> IdempotencyView:
        ...


class ExecutionWriter(Protocol):
    """把对账结论写回 PG。"""

    async def mark_converged(
        self, execution_id: str, steps: Sequence[int]
    ) -> bool:
        ...

    async def mark_stuck(
        self, execution_id: str, step_seq: int, reason: str
    ) -> None:
        ...


@dataclass
class ReconcileReport:
    """一轮对账的结果（可直接序列化给运维端点）。"""

    scanned: int = 0
    converged: int = 0
    waiting: int = 0
    escalated: int = 0
    lookup_failures: int = 0
    plans: list[ReconcilePlan] = field(default_factory=list)
    failures: list[str] = field(default_factory=list)

    def as_dict(self) -> dict[str, Any]:
        return {
            "scanned": self.scanned,
            "converged": self.converged,
            "waiting": self.waiting,
            "escalated": self.escalated,
            "lookupFailures": self.lookup_failures,
            "plans": [plan.as_dict() for plan in self.plans],
            "failures": list(self.failures),
        }


class S1CompensationReconciler:
    """每轮把「MySQL 已补偿、PG 未更新」的执行收敛为 ``COMPENSATED``。"""

    def __init__(
        self,
        reader: ExecutionReader,
        lookups: IdempotencyReader,
        writer: ExecutionWriter,
        *,
        limit: int = DEFAULT_BATCH_LIMIT,
    ) -> None:
        self._reader = reader
        self._lookups = lookups
        self._writer = writer
        self._limit = max(1, int(limit))

    async def run_once(self) -> ReconcileReport:
        """跑一轮。**不抛异常地跳过单条执行**，但不吞掉整批失败。"""
        executions = await self._reader.list_compensating(self._limit)
        report = ReconcileReport(scanned=len(executions))
        for execution in executions:
            try:
                await self._reconcile_one(execution, report)
            except Exception as exc:  # noqa: BLE001 - 单条失败不能拖垮整批
                report.failures.append(f"{execution.execution_id}:{type(exc).__name__}")
                report.escalated += 1
        return report

    async def _reconcile_one(
        self, execution: ExecutionFact, report: ReconcileReport
    ) -> None:
        views: dict[int, IdempotencyView] = {}
        for step in execution.steps:
            key = step_lookup_key(execution.execution_id, step)
            try:
                views[step.step_seq] = await self._lookups.lookup(key)
            except Exception as exc:  # noqa: BLE001 - 查询失败按「还在路上」处理
                report.lookup_failures += 1
                report.failures.append(
                    f"{execution.execution_id}#{step.step_seq}:{type(exc).__name__}"
                )
        plan = plan_for(execution, views)
        report.plans.append(plan)
        if plan.converge:
            if await self._writer.mark_converged(execution.execution_id, plan.converged_steps):
                report.converged += 1
            else:
                # CAS 落空：别的进程已经收敛，或者状态被改走了，都不算本轮成功。
                report.waiting += 1
            return
        if plan.action == ACTION_ESCALATE:
            report.escalated += 1
            for step_seq in plan.stuck_steps or tuple(
                step.step_seq for step in execution.steps
            ):
                await self._writer.mark_stuck(
                    execution.execution_id, step_seq, plan.reason
                )
            return
        report.waiting += 1


def _flag(value: Any) -> bool:
    return value is True


def _optional_text(value: Any) -> str | None:
    if value is None:
        return None
    text = str(value).strip()
    return text or None
