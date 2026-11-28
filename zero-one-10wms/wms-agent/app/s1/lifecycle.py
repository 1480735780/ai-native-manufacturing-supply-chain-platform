"""S1 SLA 超时看门狗与最小后台调度。"""

from __future__ import annotations

import asyncio
import logging
from datetime import datetime

from app.s1.repository import PostgresS1CardStore
from app.s1.state_machine import Actor, TransitionConflict, TransitionContext

logger = logging.getLogger(__name__)


class S1TimeoutWatcher:
    def __init__(self, store: PostgresS1CardStore) -> None:
        self._store = store

    async def run_once(self, now: datetime) -> int:
        candidates = await self._store.list_timeout_candidates(now)
        changed = 0
        for card in candidates:
            state = card["state"]
            if state == "PENDING_ACTION":
                rule_no = 5
                deadline = card["escalate_at"]
                actor = Actor("system", None, "timeout_watcher")
            elif state == "ESCALATED":
                rule_no = 7
                deadline = card["fallback_at"]
                actor = Actor("system", None, "timeout_watcher")
            else:
                rule_no = 14
                deadline = card["claim_deadline_at"]
                actor = Actor("system", None, "timeout_watcher")
            token = f"timeout:{card['card_id']}:{rule_no}:{deadline.isoformat()}"
            try:
                await self._store.transition(
                    card["card_id"],
                    expected_state=state,
                    expected_version=int(card["version"]),
                    rule_no=rule_no,
                    actor=actor,
                    context=TransitionContext(now=now),
                    idempotency_token=token,
                )
                changed += 1
            except TransitionConflict:
                continue
        return changed


class S1LifecycleScheduler:
    def __init__(self, watcher: S1TimeoutWatcher, *, interval_seconds: float = 30.0) -> None:
        self._watcher = watcher
        self._interval_seconds = interval_seconds
        self._task: asyncio.Task | None = None

    async def start(self) -> None:
        if self._task is None:
            self._task = asyncio.create_task(self._run(), name="s1-timeout-watcher")

    async def stop(self) -> None:
        if self._task is not None:
            self._task.cancel()
            try:
                await self._task
            except asyncio.CancelledError:
                pass
            self._task = None

    async def _run(self) -> None:
        while True:
            try:
                changed = await self._watcher.run_once(datetime.now().astimezone())
                if changed:
                    logger.info("S1 timeout transitions: %s", changed)
            except Exception as exc:  # noqa: BLE001
                logger.warning("S1 timeout watcher failed: %s", type(exc).__name__)
            await asyncio.sleep(self._interval_seconds)
