"""单拍运行记账（agent_s1_tick_runs）的单元行为。

这一层的价值只在「每一拍都留下证据」，尤其是**没有落快照的那些拍**：
租约被别的进程占着、超预算被切断、取数失败——这些此前只进控制台日志，
既算不出 P50/P95，也回答不了「这一拍为什么没出卡」。
"""

from __future__ import annotations

import asyncio
from datetime import datetime, timezone
from typing import Any

import pytest

from app.config import Settings
from app.s1.card_service import S1CardService
from app.s1.tick_runner import RUN_FAILED, RUN_SKIPPED, S1TickRunner

NOW = datetime(2026, 12, 2, 16, 0, tzinfo=timezone.utc)


class _FakeSource:
    """默认取数成功；``delay`` 用于把这一拍拖过预算。"""

    warehouse = "W01"

    def __init__(self, *, delay: float = 0.0) -> None:
        self.delay = delay

    async def fetch(self):
        if self.delay:
            await asyncio.sleep(self.delay)
        raise AssertionError("本用例不应走到取数")


class _FakeStore:
    def __init__(self, *, acquire: bool = True, fail_record: bool = False) -> None:
        self.acquire = acquire
        self.fail_record = fail_record
        self.rows: list[dict[str, Any]] = []

    async def load_capability_switches(self, warehouse: str) -> dict[str, str]:
        return {}

    async def load_runtime_guard(self, warehouse: str) -> None:
        return None

    async def save_runtime_guard(self, *args: Any, **kwargs: Any) -> None:
        return None

    async def list_alert_minutes(self, warehouse: str, **kwargs: Any) -> dict[Any, Any]:
        return {}

    async def count_open_cards(self, warehouse: str, **kwargs: Any) -> int:
        return 0

    async def acquire_tick_lease(self, warehouse: str, owner: str, now: Any, *, lease_seconds: int):
        return (self.acquire, 41)

    async def release_tick_lease(self, *args: Any, **kwargs: Any) -> None:
        return None

    async def renew_tick_lease(self, *args: Any, **kwargs: Any) -> bool:
        return True

    async def save_snapshot(self, row: Any) -> Any:
        return row

    async def save_tick_run(self, row: dict[str, Any]) -> bool:
        if self.fail_record:
            raise RuntimeError("记账表不可写")
        self.rows.append(row)
        return True


def _settings(**overrides: Any) -> Settings:
    settings = Settings(_env_file=None)
    for key, value in overrides.items():
        object.__setattr__(settings, key, value)
    return settings


def _runner(store: _FakeStore, source: Any, settings: Settings) -> S1TickRunner:
    return S1TickRunner(
        store,  # type: ignore[arg-type]
        S1CardService(store),  # type: ignore[arg-type]
        source,  # type: ignore[arg-type]
        settings,
        owner="owner-a",
        clock=lambda: NOW,
    )


async def test_lease_held_still_records_a_row() -> None:
    store = _FakeStore(acquire=False)
    outcome = await _runner(store, _FakeSource(), _settings()).run_once()

    assert outcome.status == RUN_SKIPPED
    assert len(store.rows) == 1
    row = store.rows[0]
    assert row["status"] == RUN_SKIPPED
    assert row["reason"] == "lease_held_by_other_worker"
    assert row["owner"] == "owner-a"
    assert row["warehouse"] == "W01"
    assert row["duration_ms"] >= 0
    # 没走到取数与评估，分段耗时空着——空着比补 0 更诚实。
    assert row["fetch_ms"] is None
    assert row["eval_ms"] is None
    assert row["persist_ms"] is None
    assert row["snapshot_saved"] is False


async def test_budget_exceeded_records_failed_with_reason() -> None:
    store = _FakeStore()
    settings = _settings(s1_tick_budget_seconds=0.05)
    outcome = await _runner(store, _FakeSource(delay=0.3), settings).run_once()

    assert outcome.status == RUN_FAILED
    assert outcome.reason == "budget_exceeded"
    assert len(store.rows) == 1
    row = store.rows[0]
    assert row["status"] == RUN_FAILED
    assert row["reason"] == "budget_exceeded"
    assert row["duration_ms"] >= 50


async def test_recording_failure_does_not_change_the_outcome() -> None:
    store = _FakeStore(acquire=False, fail_record=True)
    outcome = await _runner(store, _FakeSource(), _settings()).run_once()

    assert outcome.status == RUN_SKIPPED
    assert store.rows == []


async def test_store_without_recording_method_is_tolerated() -> None:
    class _NoRecordStore(_FakeStore):
        save_tick_run = None  # type: ignore[assignment]

    store = _NoRecordStore(acquire=False)
    outcome = await _runner(store, _FakeSource(), _settings()).run_once()
    assert outcome.status == RUN_SKIPPED


async def test_tick_at_is_carried_into_the_row() -> None:
    store = _FakeStore(acquire=False)
    moment = datetime(2026, 12, 2, 16, 20, tzinfo=timezone.utc)
    await _runner(store, _FakeSource(), _settings()).run_once(tick_at=moment)

    assert store.rows[0]["tick_at"] == moment


def test_now_placeholder_is_a_real_datetime() -> None:
    # 防止上面的常量在重构时被写成字符串，拉低其余断言的可读性。
    assert isinstance(NOW, datetime)
