"""Saga 调度器：把一次执行的每一步调用，连同「开始 / 成功 / 失败 / 补偿」一起落库。

为什么要有这一层
----------------
``PostgresExecutionStepStore`` 只会写事实，不会决定「下一步该不该调」。真正的调度
（按序推进、失败即停、逆序补偿）如果散在业务代码里，每加一个动作就要重写一遍
顺序与补偿逻辑；而顺序与补偿恰恰是最容易写反的两件事。

本模块只做三件事：

1. **按步骤号顺序推进**，每步先 ``begin`` 落库、再调下游、再落结果——链路断了能
   从库里看出断在哪一步；
2. **失败即停**：第一步失败后不再往下调，已成的步进入逆序补偿；
3. **补偿失败不上抛**：补偿是「尽力而为 + 交给对账器」，抛出去只会让调用方以为
   整个执行没开始。没补偿成功的步留给 ``S1CompensationReconciler`` 判。

边界
----
- **不置** ``COMPENSATED``：那是 MySQL 幂等账本收敛后才能得出的结论，由对账器写；
- **不置** ``VERIFYING``：那是卡状态机规则 18 的动作，由宿主决定；
- **不重试**：本模块不实现退避，重试由幂等端点（同键回放）与编排层负责。
"""

from __future__ import annotations

import logging
from dataclasses import dataclass, field
from typing import Any, Awaitable, Callable, Mapping, Sequence

from app.s1.execution_steps import (
    STEP_FAILED,
    STEP_SUCCEEDED,
    StepConflict,
    StepRow,
    forward_key,
)

logger = logging.getLogger(__name__)

EXECUTION_RUNNING = "RUNNING"
EXECUTION_PARTIAL_FAILED = "PARTIAL_FAILED"
EXECUTION_COMPENSATING = "COMPENSATING"

MAX_ERROR_CODE_LENGTH = 64
MAX_ERROR_MESSAGE_LENGTH = 512


def _text(value: Any, limit: int) -> str:
    if value is None:
        return ""
    return str(value).strip()[:limit]


def _error_code(exc: BaseException) -> str:
    code = getattr(exc, "code", None)
    if isinstance(code, str) and code.strip():
        return _text(code, MAX_ERROR_CODE_LENGTH)
    return _text(type(exc).__name__, MAX_ERROR_CODE_LENGTH) or "STEP_FAILED"


@dataclass(frozen=True)
class SagaStep:
    """一步：正向调用 +（可选）可逆补偿。

    ``invoke`` 与 ``compensate`` 都不接参数：执行号与步骤号已经写在步骤行的键里，
    再传一遍只会让「这一步到底属于哪次执行」出现两份事实。
    """

    step_seq: int
    action_code: str
    invoke: Callable[[], Awaitable[Mapping[str, Any] | None]]
    compensate: Callable[[], Awaitable[None]] | None = None

    def __post_init__(self) -> None:
        if int(self.step_seq) <= 0:
            raise ValueError(f"step_seq 必须是正整数：{self.step_seq!r}")
        if not str(self.action_code or "").strip():
            raise ValueError("action_code 不能为空")
        if not callable(self.invoke):
            raise TypeError("invoke 必须可调用")
        if self.compensate is not None and not callable(self.compensate):
            raise TypeError("compensate 必须可调用或为 None")


@dataclass
class SagaResult:
    """一次 ``run`` 的结果。字段都是「已经发生的」，没有「应该发生」。"""

    execution_id: str
    succeeded: list[int] = field(default_factory=list)
    failed: int | None = None
    error_code: str = ""
    error_message: str = ""
    compensated: list[int] = field(default_factory=list)
    compensation_errors: dict[int, str] = field(default_factory=dict)
    execution_state: str = EXECUTION_RUNNING
    completed: bool = False


class SagaRunner:
    """把步骤事实与下游调用串起来的最小调度器。"""

    def __init__(self, store: Any) -> None:
        if store is None:
            raise ValueError("store 不能为空")
        self._store = store

    async def run(
        self,
        execution_id: str,
        steps: Sequence[SagaStep],
        *,
        compensate_on_failure: bool = True,
    ) -> SagaResult:
        execution = str(execution_id or "").strip()
        if not execution:
            raise ValueError("execution_id 不能为空")
        ordered = sorted(steps, key=lambda step: step.step_seq)
        if not ordered:
            raise ValueError("至少需要一步")
        seqs = [step.step_seq for step in ordered]
        if len(set(seqs)) != len(seqs):
            raise ValueError(f"步骤号重复：{seqs}")

        result = SagaResult(execution_id=execution)
        try:
            existing = {row.step_seq: row for row in await self._store.steps(execution)}
        except Exception as exc:  # 读不到既有进展时不能硬跑，否则会重复调用下游
            raise RuntimeError(f"读取执行 {execution} 的步骤失败：{exc}") from exc

        for step in ordered:
            row = existing.get(step.step_seq)
            if row is not None and row.status == STEP_SUCCEEDED:
                result.succeeded.append(step.step_seq)
                continue
            if row is not None and row.status == STEP_FAILED:
                # 已经在库里失败过，不能因为重跑就把它翻成成功。
                result.failed = step.step_seq
                result.error_code = row.error_code or "STEP_FAILED"
                result.error_message = row.error_message or ""
                break

            try:
                await self._store.begin(execution, step.step_seq, step.action_code)
            except StepConflict as exc:
                result.failed = step.step_seq
                result.error_code = exc.status or "STEP_CONFLICT"
                result.error_message = str(exc)
                break

            try:
                snapshot = await step.invoke()
            except Exception as exc:
                code = _error_code(exc)
                message = _text(exc, MAX_ERROR_MESSAGE_LENGTH)
                await self._store.fail(execution, step.step_seq, code, message)
                result.failed = step.step_seq
                result.error_code = code
                result.error_message = message
                logger.warning(
                    "Saga 步骤失败：execution=%s step=%s code=%s", execution, step.step_seq, code
                )
                break

            await self._store.succeed(execution, step.step_seq, snapshot)
            result.succeeded.append(step.step_seq)

        if result.failed is None:
            result.completed = True
            result.execution_state = EXECUTION_RUNNING
            return result

        await self._store.mark_partial_failed(execution)
        result.execution_state = EXECUTION_PARTIAL_FAILED

        by_seq = {step.step_seq: step for step in ordered}
        compensable = [seq for seq in result.succeeded if by_seq[seq].compensate is not None]
        if not compensate_on_failure or not compensable:
            # 没有可逆动作就没有「补偿中」这回事：留在 PARTIAL_FAILED 让人处置，
            # 而不是把执行推进到一个永远不会收敛的 COMPENSATING。
            return result

        await self._store.mark_compensating(execution)
        result.execution_state = EXECUTION_COMPENSATING

        for seq in reversed(result.succeeded):
            step = by_seq[seq]
            if step.compensate is None:
                continue
            try:
                await step.compensate()
                result.compensated.append(seq)
            except Exception as exc:  # 补偿失败不上抛：交给对账器判收敛
                result.compensation_errors[seq] = _text(exc, MAX_ERROR_MESSAGE_LENGTH)
                logger.warning(
                    "Saga 补偿失败（交对账器）：execution=%s step=%s err=%s",
                    execution,
                    seq,
                    exc,
                )
        return result

    async def forward_key_of(self, execution_id: str, step_seq: int) -> str:
        """给调用方用的键；与落库的 ``idempotency_key`` 同源。"""
        return forward_key(execution_id, step_seq)


__all__ = [
    "EXECUTION_COMPENSATING",
    "EXECUTION_PARTIAL_FAILED",
    "EXECUTION_RUNNING",
    "SagaResult",
    "SagaRunner",
    "SagaStep",
    "StepRow",
]
