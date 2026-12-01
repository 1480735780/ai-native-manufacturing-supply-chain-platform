"""跨库补偿对账的常驻调度（60 秒一拍，默认关闭）。

与 `S1TickScheduler` 的区别：对账不做业务判断、不改卡片状态，只把一个**已经两端
不一致**的窗口收敛掉，所以不需要贴墙钟边界（漏一拍只是晚 60 秒收敛，不会漏业务）。
万一某轮抛异常，只记日志下一轮继续——对账停了不会让数据更坏，但会让漂移停留更久。
"""

from __future__ import annotations

import asyncio
import contextlib
import logging
from collections.abc import Callable
from datetime import datetime

from app.s1.compensation import DEFAULT_INTERVAL_SECONDS, ReconcileReport, S1CompensationReconciler

logger = logging.getLogger(__name__)


class S1CompensationScheduler:
    """把 `S1CompensationReconciler.run_once()` 拉成常驻循环。"""

    def __init__(
        self,
        reconciler: S1CompensationReconciler,
        *,
        interval_seconds: float = DEFAULT_INTERVAL_SECONDS,
        clock: Callable[[], datetime] | None = None,
    ) -> None:
        self._reconciler = reconciler
        self._interval_seconds = max(1.0, float(interval_seconds))
        self._clock = clock or (lambda: datetime.now().astimezone())
        self._task: asyncio.Task[None] | None = None
        self._rounds = 0

    @property
    def interval_seconds(self) -> float:
        return self._interval_seconds

    @property
    def rounds(self) -> int:
        return self._rounds

    async def start(self) -> None:
        if self._task is None:
            self._task = asyncio.create_task(
                self._run(), name="s1-compensation-scheduler"
            )
            logger.info(
                "S1 补偿对账调度已启动：间隔=%.0fs", self._interval_seconds
            )

    async def stop(self) -> None:
        if self._task is not None:
            self._task.cancel()
            with contextlib.suppress(asyncio.CancelledError):
                await self._task
            self._task = None

    async def run_once(self) -> ReconcileReport:
        """跑一轮并写日志；供调度循环与运维端点共用。"""
        self._rounds += 1
        report = await self._reconciler.run_once()
        logger.info(
            "S1 补偿对账：扫描=%d 收敛=%d 等待=%d 升级=%d 查询失败=%d",
            report.scanned,
            report.converged,
            report.waiting,
            report.escalated,
            report.lookup_failures,
        )
        return report

    async def _run(self) -> None:
        while True:
            try:
                await self.run_once()
            except Exception as exc:  # noqa: BLE001 - 对账失败不能拖垮服务
                logger.warning("S1 补偿对账失败: %s", type(exc).__name__)
            await asyncio.sleep(self._interval_seconds)
