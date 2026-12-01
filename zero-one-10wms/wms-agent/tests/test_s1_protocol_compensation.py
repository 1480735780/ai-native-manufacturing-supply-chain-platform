"""协议测试 3（Python 侧端到端）：跨库补偿异步对账。

场景取自实施方案 §4.4 第 3 条：补偿事务在 MySQL 侧提交成功、PG 侧没更新成功，
由对账器在随后几轮里把执行收敛为 ``COMPENSATED``。

这里用**真实 PG**（执行与步骤表）、**真实网关客户端**（``GatewayClient`` +
``httpx.MockTransport`` 承载 Java 的响应契约）与**真实对账器**；唯一被替身顶掉的是
Java 端点本身——它的状态语义由 F-049 的端点测试覆盖，本文件负责的是「当那个端点
说已落地时，对账器会不会收敛、会不会错误地提前收敛」。
"""

from __future__ import annotations

import asyncio
import os

import httpx
import pytest

from app.config import Settings
from app.s1 import idempotency_source
from app.s1.compensation import (
    EXECUTION_STATUS_COMPENSATING,
    EXECUTION_STATUS_COMPENSATED,
    EXECUTION_STATUS_PARTIAL_FAILED,
    S1CompensationReconciler,
    compensation_key,
    resume_block_reason,
)
from app.s1.compensation_store import PostgresCompensationStore
from app.s1.execution_steps import PostgresExecutionStepStore
from app.s1.idempotency_source import GatewayIdempotencyReader
from app.storage.postgres import normalize_dsn
from app.tools.gateway_client import GatewayClient

PREFIX = "s1-proto3-"
SUCCESS_CODE = 10000
NOT_FOUND_CODE = 40400


def _dsn() -> str:
    dsn = os.environ.get("WMS_AGENT_TEST_DB_URL") or ""
    if not dsn:
        pytest.skip("未设置 WMS_AGENT_TEST_DB_URL，跳过协议测试 3")
    if "test" not in dsn.rsplit("/", 1)[-1].split("?")[0].lower():
        pytest.fail("WMS_AGENT_TEST_DB_URL 库名必须包含 test")
    return normalize_dsn(dsn)


def _cleanup(dsn: str) -> None:
    import psycopg

    with psycopg.connect(dsn) as conn:
        conn.execute(
            "DELETE FROM wms_agent.agent_s1_execution_steps WHERE execution_id IN "
            "(SELECT execution_id FROM wms_agent.agent_s1_executions WHERE card_id LIKE %s)"
            " OR execution_id LIKE %s",
            (PREFIX + "%", PREFIX + "%"),
        )
        conn.execute(
            "DELETE FROM wms_agent.agent_s1_executions WHERE card_id LIKE %s OR execution_id LIKE %s",
            (PREFIX + "%", PREFIX + "%"),
        )
        conn.execute("DELETE FROM wms_agent.agent_s1_cards WHERE card_id LIKE %s", (PREFIX + "%",))


def _seed(dsn: str, execution: str, *, status: str = EXECUTION_STATUS_COMPENSATING) -> None:
    import psycopg

    card_id = f"{PREFIX}{execution.rsplit('-', 1)[-1]}-card"
    with psycopg.connect(dsn) as conn:
        conn.execute(
            """
            INSERT INTO wms_agent.agent_s1_cards
                (card_id, snapshot_id, warehouse, axis, card_type, fingerprint, state)
            VALUES (%s, %s, %s, %s, %s, %s, %s)
            ON CONFLICT (card_id) DO NOTHING
            """,
            (card_id, f"{PREFIX}SNAP", "WH-01", "A1", "OPS", f"{PREFIX}FP", "PENDING_ACTION"),
        )
        conn.execute(
            """
            INSERT INTO wms_agent.agent_s1_executions
                (execution_id, card_id, action_code, trigger_channel, execution_mode,
                 target_scope_hash, status, hard_rule_report)
            VALUES (%s, %s, %s, %s, %s, %s, %s, %s)
            """,
            (execution, card_id, "OUTSOURCE_CALL", "MANUAL", "dry_run", "h", status, "{}"),
        )


def _exec_status(dsn: str, execution: str) -> str:
    import psycopg

    with psycopg.connect(dsn) as conn:
        return conn.execute(
            "SELECT status FROM wms_agent.agent_s1_executions WHERE execution_id = %s",
            (execution,),
        ).fetchone()[0]


class Ledger:
    """MySQL 幂等账本的替身：只按 Java 的响应契约答话。"""

    def __init__(self) -> None:
        self.rows: dict[str, dict[str, object]] = {}
        self.down = False
        self.queries: list[str] = []

    def handler(self, request: httpx.Request) -> httpx.Response:
        if self.down:
            raise httpx.ConnectError("ledger unreachable", request=request)
        key = str(request.url.params.get("idempotencyKey") or "")
        self.queries.append(key)
        data = self.rows.get(key)
        if data is None:
            return httpx.Response(
                200, json={"code": NOT_FOUND_CODE, "message": "幂等记录不存在", "data": None}
            )
        return httpx.Response(200, json={"code": SUCCESS_CODE, "message": "ok", "data": data})

    def record(self, key: str, state: str, *, final: bool = True) -> None:
        self.rows[key] = {"state": state, "final": final, "retryable": False}


@pytest.fixture
async def env(monkeypatch: pytest.MonkeyPatch):
    dsn = _dsn()
    await asyncio.to_thread(_cleanup, dsn)

    settings = Settings(_env_file=None)
    settings.gateway_url = "http://gateway.local"

    async def _token(_settings: Settings, _warehouse: str) -> str:
        return "token-abc"

    monkeypatch.setattr(idempotency_source, "acquire_service_token", _token)

    ledger = Ledger()
    client = GatewayClient(
        "http://gateway.local", timeout_seconds=1.0, transport=httpx.MockTransport(ledger.handler)
    )
    store = PostgresCompensationStore(dsn)
    try:
        yield {
            "dsn": dsn,
            "ledger": ledger,
            "store": store,
            "lookups": GatewayIdempotencyReader(client, settings, warehouse="WH-01"),
            "steps": PostgresExecutionStepStore(dsn),
        }
    finally:
        await asyncio.to_thread(_cleanup, dsn)


async def _execution_with_steps(env, execution: str, seqs=(1, 2)) -> None:
    _seed(env["dsn"], execution)
    for seq in seqs:
        await env["steps"].begin(execution, seq, "OUTSOURCE_CALL")
        await env["steps"].succeed(execution, seq, {"seq": seq})


async def _reconcile(env):
    return await S1CompensationReconciler(
        env["store"], env["lookups"], env["store"]
    ).run_once()


# ------------------------------------------------------------------ 主场景


async def test_converges_only_after_every_step_is_compensated(env) -> None:
    execution = f"{PREFIX}E-1"
    await _execution_with_steps(env, execution)

    # 第一轮：MySQL 里还没有任何补偿记录（补偿事务还没跑，或刚跑完还没提交）。
    first = await _reconcile(env)
    assert first.converged == 0
    assert first.waiting == 1
    assert _exec_status(env["dsn"], execution) == EXECUTION_STATUS_COMPENSATING

    # 「补偿事务提交成功」：MySQL 侧两条 comp: 记录变成 COMPENSATED。
    for seq in (1, 2):
        env["ledger"].record(compensation_key(execution, seq), "COMPENSATED")

    second = await _reconcile(env)
    assert second.converged == 1
    assert _exec_status(env["dsn"], execution) == EXECUTION_STATUS_COMPENSATED

    # 收敛后 /resume 必须物理禁止（Java 端点据此返 409）。
    assert resume_block_reason(EXECUTION_STATUS_COMPENSATED) is not None
    assert resume_block_reason(EXECUTION_STATUS_PARTIAL_FAILED) is None


async def test_it_asks_the_compensation_key_not_the_forward_key(env) -> None:
    execution = f"{PREFIX}E-2"
    await _execution_with_steps(env, execution, seqs=(1,))
    # 正向记录已成功——它绝不能冒充补偿记录。
    env["ledger"].record(f"{execution}:1", "SUCCEEDED")

    report = await _reconcile(env)

    assert env["ledger"].queries == [compensation_key(execution, 1)]
    assert report.converged == 0
    assert _exec_status(env["dsn"], execution) == EXECUTION_STATUS_COMPENSATING


async def test_partial_compensation_does_not_converge(env) -> None:
    execution = f"{PREFIX}E-3"
    await _execution_with_steps(env, execution)
    env["ledger"].record(compensation_key(execution, 2), "COMPENSATED")

    report = await _reconcile(env)

    assert report.converged == 0
    assert report.waiting == 1
    assert _exec_status(env["dsn"], execution) == EXECUTION_STATUS_COMPENSATING


async def test_gateway_failure_is_not_convergence(env) -> None:
    execution = f"{PREFIX}E-4"
    await _execution_with_steps(env, execution)
    env["ledger"].down = True

    report = await _reconcile(env)

    assert report.converged == 0
    assert report.lookup_failures >= 1
    # 问不到 ≠ 已落地：宁可下一轮再问，也不能凭超时判成功。
    assert _exec_status(env["dsn"], execution) == EXECUTION_STATUS_COMPENSATING


async def test_second_run_after_convergence_is_a_noop(env) -> None:
    execution = f"{PREFIX}E-5"
    await _execution_with_steps(env, execution, seqs=(1,))
    env["ledger"].record(compensation_key(execution, 1), "COMPENSATED")

    assert (await _reconcile(env)).converged == 1
    again = await _reconcile(env)

    # 已经不在 COMPENSATING 的执行不再被扫到：重复对账不该反复改库。
    assert again.scanned == 0
    assert again.converged == 0
