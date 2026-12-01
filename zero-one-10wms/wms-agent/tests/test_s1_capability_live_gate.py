"""V019 的能力开关守卫：`live` 必须已经 `ready`。

设计文档 §5 把「M3 逐动作 live 放行」压在一条数据库约束上，而不是压在流程纪律上：
流程纪律会被绕过，约束不会。这个测试断言那条约束**真的在库里生效**，
而不是只写在迁移文件里。

没有测试库时跳过（与 `test_s1_card_store.py` 同约定），库名不含 `test` 时失败。
"""

from __future__ import annotations

import os

import psycopg
import pytest

WH = "s1-cap-wh-01"


def _dsn() -> str:
    dsn = os.environ.get("WMS_AGENT_TEST_DB_URL", "").strip()
    if not dsn:
        pytest.skip("需要 WMS_AGENT_TEST_DB_URL 指向测试库")
    if "test" not in dsn.rsplit("/", 1)[-1]:
        pytest.fail("WMS_AGENT_TEST_DB_URL 必须指向测试库（库名需含 test）")
    return dsn


@pytest.fixture(autouse=True)
def _cleanup():
    with psycopg.connect(_dsn()) as conn, conn.cursor() as cur:
        cur.execute(
            "DELETE FROM wms_agent.agent_s1_capability_switches WHERE warehouse = %s", (WH,)
        )
        conn.commit()
    yield
    with psycopg.connect(_dsn()) as conn, conn.cursor() as cur:
        cur.execute(
            "DELETE FROM wms_agent.agent_s1_capability_switches WHERE warehouse = %s", (WH,)
        )
        conn.commit()


def _switch(conn, *, mode: str, stage: str, key: str = "ttl_release") -> None:
    with conn.cursor() as cur:
        cur.execute(
            """
            INSERT INTO wms_agent.agent_s1_capability_switches
                (warehouse, capability_key, maturity_stage, execution_mode)
            VALUES (%s, %s, %s, %s)
            """,
            (WH, key, stage, mode),
        )


def test_live_requires_ready() -> None:
    """ready + live 允许；cold_start/shadow + live 必须被数据库拒绝。"""
    dsn = _dsn()
    with psycopg.connect(dsn) as conn:
        _switch(conn, mode="live", stage="ready")
        conn.commit()

    for stage in ("cold_start", "shadow"):
        with psycopg.connect(dsn) as conn:
            with pytest.raises(psycopg.errors.CheckViolation) as caught:
                _switch(conn, mode="live", stage=stage, key=f"ttl-{stage}")
            assert "chk_s1_live_requires_ready" in str(caught.value), caught.value
            conn.rollback()


def test_promoting_to_live_requires_ready_too() -> None:
    """先 disabled 后改成 live 也要被拦：约束管的是终态，不是插入路径。"""
    dsn = _dsn()
    with psycopg.connect(dsn) as conn:
        _switch(conn, mode="disabled", stage="shadow")
        conn.commit()

    with psycopg.connect(dsn) as conn:
        with pytest.raises(psycopg.errors.CheckViolation) as caught:
            with conn.cursor() as cur:
                cur.execute(
                    "UPDATE wms_agent.agent_s1_capability_switches "
                    "SET execution_mode = 'live' WHERE warehouse = %s AND capability_key = 'ttl_release'",
                    (WH,),
                )
            conn.commit()
        assert "chk_s1_live_requires_ready" in str(caught.value), caught.value
        conn.rollback()


def test_dry_run_and_disabled_need_no_readiness() -> None:
    """非 live 模式不受约束：演练不该被放行条件卡住。"""
    dsn = _dsn()
    with psycopg.connect(dsn) as conn:
        _switch(conn, mode="dry_run", stage="cold_start")
        _switch(conn, mode="disabled", stage="shadow", key="outsource_call")
        conn.commit()

    with psycopg.connect(dsn) as conn, conn.cursor() as cur:
        cur.execute(
            "SELECT execution_mode FROM wms_agent.agent_s1_capability_switches WHERE warehouse = %s ORDER BY capability_key",
            (WH,),
        )
        modes = [row[0] for row in cur.fetchall()]
    assert modes == ["disabled", "dry_run"], modes
