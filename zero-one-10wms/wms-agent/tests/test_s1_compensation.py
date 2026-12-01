"""跨库补偿对账的契约测试（F-051）。

这里锁死的是三条不能靠「跑起来看看」保证的东西：
① 收敛判据只有「全部步骤都收敛」才算数——少一步就不许把 PG 写成 COMPENSATED；
② 认不出的状态既不算收敛也不算可重试，一律升级给人（猜成成功＝伪造对账）；
③ `/resume` 只在 PARTIAL_FAILED 放行，COMPENSATED 续跑就是重复执行正向 Saga。
"""

from __future__ import annotations

import asyncio
from datetime import datetime, timedelta, timezone

import pytest

from app.s1.compensation import (
    ACTION_CONVERGE,
    ACTION_ESCALATE,
    ACTION_WAIT,
    VERDICT_CONVERGED,
    VERDICT_IN_FLIGHT,
    VERDICT_STUCK,
    CompensationKeyError,
    ExecutionFact,
    IdempotencyView,
    ReconcileReport,
    S1CompensationReconciler,
    StepFact,
    compensation_key,
    plan_for,
    resume_block_reason,
)
from app.s1.compensation_runner import S1CompensationScheduler

NOW = datetime(2026, 12, 1, 19, 0, tzinfo=timezone.utc)


def _execution(status: str = "COMPENSATING", steps: tuple[StepFact, ...] = ()) -> ExecutionFact:
    return ExecutionFact(
        execution_id="EXEC-1",
        card_id="CARD-1",
        status=status,
        updated_at=NOW,
        steps=steps,
    )


def _step(seq: int, key: str | None = None) -> StepFact:
    return StepFact(
        step_seq=seq,
        action_code="TRANSFER",
        status="COMPENSATING",
        idempotency_key=key,
    )


def _view(state: str) -> IdempotencyView:
    return IdempotencyView(key="K", state=state)


# ---------------------------------------------------------------------------
# 键工厂与视图解析
# ---------------------------------------------------------------------------


def test_compensation_key_uses_exec_and_seq() -> None:
    assert compensation_key("EXEC-9", 3) == "comp:EXEC-9:3"


@pytest.mark.parametrize(
    ("execution_id", "step_seq"),
    [("", 1), ("   ", 1), ("EXEC-1", 0), ("EXEC-1", -2), ("EXEC-1", True), ("EXEC-1", "2")],
)
def test_compensation_key_refuses_invalid_parts(execution_id: str, step_seq: object) -> None:
    with pytest.raises(CompensationKeyError):
        compensation_key(execution_id, step_seq)  # type: ignore[arg-type]


@pytest.mark.parametrize(
    ("state", "verdict"),
    [
        ("SUCCEEDED", VERDICT_CONVERGED),
        ("COMPENSATED", VERDICT_CONVERGED),
        ("NOT_FOUND", VERDICT_IN_FLIGHT),
        ("COMMITTED_PENDING_RESP", VERDICT_IN_FLIGHT),
        ("FAILED_TERMINAL", VERDICT_STUCK),
    ],
)
def test_view_verdicts(state: str, verdict: str) -> None:
    assert _view(state).verdict == verdict


def test_unknown_state_is_stuck_not_success() -> None:
    view = _view("SOMETHING_NEW")
    assert view.verdict == VERDICT_STUCK
    assert view.reason == "SOMETHING_NEW"


def test_empty_state_is_stuck() -> None:
    # Java 正常返回时一定带 data；空 state 说明契约被破坏，宁可升级也不猜。
    assert _view("").verdict == VERDICT_STUCK


def test_view_from_payload_reads_data_block() -> None:
    payload = {
        "code": 10000,
        "data": {
            "idempotencyKey": "comp:EXEC-1:1",
            "state": "compensated",
            "final": True,
            "responseJson": "{\"ok\":true}",
        },
    }
    view = IdempotencyView.from_payload("comp:EXEC-1:1", payload)
    assert view.state == "COMPENSATED"
    assert view.final is True
    assert view.verdict == VERDICT_CONVERGED


def test_view_from_payload_without_data_uses_key_and_stays_stuck() -> None:
    view = IdempotencyView.from_payload("comp:EXEC-1:2", {"code": 10000, "data": None})
    assert view.key == "comp:EXEC-1:2"
    assert view.verdict == VERDICT_STUCK


# ---------------------------------------------------------------------------
# 收敛计划
# ---------------------------------------------------------------------------


def test_plan_waits_when_execution_not_compensating() -> None:
    plan = plan_for(_execution(status="PARTIAL_FAILED", steps=(_step(1),)), {1: _view("SUCCEEDED")})
    assert plan.action == ACTION_WAIT
    assert plan.reason == "NOT_COMPENSATING:PARTIAL_FAILED"


def test_plan_escalates_when_no_step_facts() -> None:
    plan = plan_for(_execution(steps=()), {})
    assert plan.action == ACTION_ESCALATE
    assert plan.reason == "NO_STEP_FACTS"


def test_plan_converges_only_when_every_step_is_converged() -> None:
    steps = (_step(1), _step(2))
    plan = plan_for(_execution(steps=steps), {1: _view("COMPENSATED"), 2: _view("SUCCEEDED")})
    assert plan.action == ACTION_CONVERGE
    assert plan.converged_steps == (1, 2)
    assert plan.reason == "ALL_STEPS_CONVERGED"


def test_plan_waits_while_any_step_is_in_flight() -> None:
    steps = (_step(1), _step(2))
    plan = plan_for(_execution(steps=steps), {1: _view("COMPENSATED"), 2: _view("NOT_FOUND")})
    assert plan.action == ACTION_WAIT
    assert plan.pending_steps == (2,)
    assert plan.reason == "STEPS_PENDING:1/2"


def test_plan_escalates_on_terminal_failure() -> None:
    steps = (_step(1), _step(2))
    plan = plan_for(_execution(steps=steps), {1: _view("COMPENSATED"), 2: _view("FAILED_TERMINAL")})
    assert plan.action == ACTION_ESCALATE
    assert plan.stuck_steps == (2,)
    assert plan.reason == "STEP_COMPENSATION_FAILED:2"


def test_plan_escalates_on_unknown_state() -> None:
    plan = plan_for(_execution(steps=(_step(1),)), {1: _view("WHAT_IS_THIS")})
    assert plan.action == ACTION_ESCALATE
    assert plan.stuck_steps == (1,)


def test_plan_as_dict_is_camel_case() -> None:
    plan = plan_for(_execution(steps=(_step(1),)), {1: _view("COMPENSATED")})
    payload = plan.as_dict()
    assert payload["executionId"] == "EXEC-1"
    assert payload["convergedSteps"] == [1]
    assert payload["pendingSteps"] == []
    assert payload["stuckSteps"] == []


# ---------------------------------------------------------------------------
# /resume 守卫
# ---------------------------------------------------------------------------


def test_resume_allowed_only_from_partial_failed() -> None:
    assert resume_block_reason("PARTIAL_FAILED") is None


@pytest.mark.parametrize(
    "status",
    ["RUNNING", "SUCCEEDED", "COMPENSATING", "COMPENSATED", "UNDONE", "FAILED_FINAL"],
)
def test_resume_blocked_from_every_other_state(status: str) -> None:
    reason = resume_block_reason(status)
    assert reason is not None
    assert status in reason


def test_resume_blocked_when_execution_missing() -> None:
    assert resume_block_reason(None) == "EXECUTION_NOT_FOUND"
    assert resume_block_reason("") == "EXECUTION_NOT_FOUND"


# ---------------------------------------------------------------------------
# 对账器（假端口）
# ---------------------------------------------------------------------------


class _FakeReader:
    def __init__(self, executions: list[ExecutionFact]) -> None:
        self.executions = executions
        self.limits: list[int] = []
        self.error: Exception | None = None

    async def list_compensating(self, limit: int) -> list[ExecutionFact]:
        self.limits.append(limit)
        if self.error is not None:
            raise self.error
        return list(self.executions)


class _FakeLookup:
    def __init__(self, views: dict[str, IdempotencyView | Exception]) -> None:
        self.views = views
        self.keys: list[str] = []

    async def lookup(self, key: str) -> IdempotencyView:
        self.keys.append(key)
        value = self.views.get(key)
        if isinstance(value, Exception):
            raise value
        if value is None:
            return IdempotencyView(key=key, state="NOT_FOUND")
        return value


class _FakeWriter:
    def __init__(self, *, converge: bool = True) -> None:
        self.converged: list[tuple[str, tuple[int, ...]]] = []
        self.stuck: list[tuple[str, int, str]] = []
        self._converge = converge

    async def mark_converged(self, execution_id: str, step_seqs: tuple[int, ...]) -> bool:
        self.converged.append((execution_id, step_seqs))
        return self._converge

    async def mark_stuck(self, execution_id: str, step_seq: int, reason: str) -> None:
        self.stuck.append((execution_id, step_seq, reason))


async def test_reconciler_converges_and_writes_all_steps() -> None:
    reader = _FakeReader([_execution(steps=(_step(1), _step(2)))])
    lookup = _FakeLookup({"comp:EXEC-1:1": _view("COMPENSATED"), "comp:EXEC-1:2": _view("SUCCEEDED")})
    writer = _FakeWriter()
    report = await S1CompensationReconciler(reader, lookup, writer, limit=7).run_once()

    assert report.scanned == 1
    assert report.converged == 1
    assert report.waiting == 0
    assert report.escalated == 0
    assert writer.converged == [("EXEC-1", (1, 2))]
    assert writer.stuck == []
    assert reader.limits == [7]


async def test_reconciler_prefers_step_idempotency_key() -> None:
    reader = _FakeReader([_execution(steps=(_step(1, key="comp:EXEC-1:1"),))])
    lookup = _FakeLookup({"comp:EXEC-1:1": _view("COMPENSATED")})
    writer = _FakeWriter()
    await S1CompensationReconciler(reader, lookup, writer).run_once()
    assert lookup.keys == ["comp:EXEC-1:1"]


async def test_reconciler_ignores_forward_key_stored_on_step() -> None:
    # 步骤行存的是正向键（{exec}:{seq}），对账要问的是补偿键。混用会把正向的
    # SUCCEEDED 读成「补偿已落地」——状态对了，事没做。
    reader = _FakeReader([_execution(steps=(_step(1, key="EXEC-1:1"),))])
    lookup = _FakeLookup(
        {"EXEC-1:1": _view("SUCCEEDED"), "comp:EXEC-1:1": _view("COMMITTED_PENDING_RESP")}
    )
    writer = _FakeWriter()
    report = await S1CompensationReconciler(reader, lookup, writer).run_once()

    assert lookup.keys == ["comp:EXEC-1:1"]
    assert report.converged == 0
    assert writer.converged == []


async def test_forward_success_cannot_fake_convergence() -> None:
    # 只有正向记录落地、补偿根本没发起：哪怕它读到 SUCCEEDED 也不许收敛。
    reader = _FakeReader([_execution(steps=(_step(1, key="EXEC-1:1"),))])
    lookup = _FakeLookup({"EXEC-1:1": _view("SUCCEEDED")})
    writer = _FakeWriter()
    report = await S1CompensationReconciler(reader, lookup, writer).run_once()

    assert report.converged == 0
    assert report.waiting == 1
    assert writer.converged == []


async def test_reconciler_cas_loss_counts_as_waiting() -> None:
    reader = _FakeReader([_execution(steps=(_step(1),))])
    lookup = _FakeLookup({"comp:EXEC-1:1": _view("COMPENSATED")})
    writer = _FakeWriter(converge=False)
    report = await S1CompensationReconciler(reader, lookup, writer).run_once()

    assert report.converged == 0
    assert report.waiting == 1
    assert writer.converged == [("EXEC-1", (1,))]


async def test_reconciler_counts_lookup_failures_and_keeps_waiting() -> None:
    reader = _FakeReader([_execution(steps=(_step(1), _step(2)))])
    lookup = _FakeLookup(
        {
            "comp:EXEC-1:1": _view("COMPENSATED"),
            "comp:EXEC-1:2": RuntimeError("gateway down"),
        }
    )
    writer = _FakeWriter()
    report = await S1CompensationReconciler(reader, lookup, writer).run_once()

    assert report.lookup_failures == 1
    assert report.waiting == 1
    assert report.converged == 0
    assert writer.converged == []


async def test_reconciler_marks_stuck_steps() -> None:
    reader = _FakeReader([_execution(steps=(_step(1), _step(2)))])
    lookup = _FakeLookup({"comp:EXEC-1:1": _view("COMPENSATED"), "comp:EXEC-1:2": _view("FAILED_TERMINAL")})
    writer = _FakeWriter()
    report = await S1CompensationReconciler(reader, lookup, writer).run_once()

    assert report.escalated == 1
    assert report.converged == 0
    assert writer.stuck == [("EXEC-1", 2, "STEP_COMPENSATION_FAILED:2")]


async def test_reconciler_escalates_without_step_facts() -> None:
    reader = _FakeReader([_execution(steps=())])
    writer = _FakeWriter()
    report = await S1CompensationReconciler(reader, _FakeLookup({}), writer).run_once()

    assert report.escalated == 1
    assert report.plans[0].reason == "NO_STEP_FACTS"
    assert writer.converged == []
    assert writer.stuck == []


async def test_reconciler_survives_one_bad_execution() -> None:
    reader = _FakeReader([_execution(steps=(_step(1),))])
    lookup = _FakeLookup({"comp:EXEC-1:1": _view("COMPENSATED")})
    writer = _FakeWriter()
    writer.mark_converged = _raising_mark_converged  # type: ignore[assignment]

    report = await S1CompensationReconciler(reader, lookup, writer).run_once()

    assert report.scanned == 1
    assert report.converged == 0
    assert report.failures and "EXEC-1" in report.failures[0]


async def _raising_mark_converged(execution_id: str, step_seqs: tuple[int, ...]) -> bool:
    raise RuntimeError("pg down")


def test_reconcile_report_as_dict() -> None:
    report = ReconcileReport()
    payload = report.as_dict()
    assert payload["scanned"] == 0
    assert payload["lookupFailures"] == 0
    assert payload["plans"] == []


# ---------------------------------------------------------------------------
# 调度器
# ---------------------------------------------------------------------------


class _CountingReconciler:
    def __init__(self) -> None:
        self.rounds = 0
        self.error: Exception | None = None

    async def run_once(self) -> ReconcileReport:
        self.rounds += 1
        if self.error is not None:
            raise self.error
        report = ReconcileReport()
        report.scanned = 1
        return report


async def test_scheduler_run_once_counts_rounds() -> None:
    reconciler = _CountingReconciler()
    scheduler = S1CompensationScheduler(reconciler, interval_seconds=1)  # type: ignore[arg-type]

    report = await scheduler.run_once()

    assert report.scanned == 1
    assert scheduler.rounds == 1
    assert reconciler.rounds == 1


async def test_scheduler_survives_failing_round() -> None:
    reconciler = _CountingReconciler()
    reconciler.error = RuntimeError("boom")
    scheduler = S1CompensationScheduler(reconciler, interval_seconds=0.01)  # type: ignore[arg-type]
    await scheduler.start()
    try:
        await asyncio.sleep(0.05)
    finally:
        await scheduler.stop()

    # 循环吞掉异常继续跑：至少跑过一轮，且没有把异常抛到事件循环里。
    assert scheduler.rounds >= 1


async def test_scheduler_start_is_idempotent_and_stop_cancels() -> None:
    scheduler = S1CompensationScheduler(_CountingReconciler(), interval_seconds=60)  # type: ignore[arg-type]
    await scheduler.start()
    task = scheduler._task  # noqa: SLF001 - 断言任务确实起来且只起一个
    await scheduler.start()
    assert scheduler._task is task
    await scheduler.stop()
    assert scheduler._task is None
