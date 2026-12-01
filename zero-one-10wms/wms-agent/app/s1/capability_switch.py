"""能力开关的写入路径：改 `execution_mode` 必须留审计，且 live 必须有 ready 兜底。

`agent_s1_capability_switches` 上有约束 `chk_s1_live_requires_ready`，
`agent_s1_capability_switch_audits` 上有 `before_state`/`after_state`/`operator_*`/`exit_evidence_hash`。
两张表都在，但**没有任何代码写它们**——放行与否实际上只由配置文件决定，
审计表因此是一张永远为空的表。

本模块补的是「改开关」这一件事本身：一个事务里更新开关、写入前后态与操作人。
它不决定「该不该放行」，那是逐动作安全评审的结论；它只保证**放行这件事被记录**。
"""

from __future__ import annotations

import asyncio
import dataclasses
import json
from typing import Any

import psycopg

SCHEMA = "wms_agent"
MODES = ("disabled", "dry_run", "live")
STAGES = ("cold_start", "shadow", "ready")
OPERATOR_TYPES = ("human", "agent", "scheduler", "dba")

ERROR_UNKNOWN_MODE = "未知 execution_mode"
ERROR_UNKNOWN_STAGE = "未知 maturity_stage"
ERROR_UNKNOWN_OPERATOR = "未知 operator_type"
ERROR_SWITCH_MISSING = "能力开关不存在"
ERROR_NO_CHANGE = "状态未变化，不写审计"


@dataclasses.dataclass(frozen=True)
class SwitchChange:
    """一次开关变更的结果。`audit_id` 为 None 表示没有落审计（未变更）。"""

    warehouse: str
    capability_key: str
    before_mode: str
    after_mode: str
    before_stage: str
    after_stage: str
    audit_id: int | None
    changed: bool


class SwitchChangeError(RuntimeError):
    """开关变更被拒绝。"""

    def __init__(self, code: str, message: str) -> None:
        super().__init__(f"{code}：{message}")
        self.code = code
        self.message = message


def _state(mode: str, stage: str) -> dict[str, str]:
    return {"execution_mode": mode, "maturity_stage": stage}


class PostgresCapabilitySwitchStore:
    """开关表的读写。全部在调用方的事务边界内完成。"""

    def __init__(self, dsn: str, *, connect_timeout: int = 3) -> None:
        self._dsn = dsn
        self._connect_timeout = connect_timeout

    async def set_mode(
        self,
        *,
        warehouse: str,
        capability_key: str,
        execution_mode: str,
        maturity_stage: str | None = None,
        operator_type: str = "human",
        operator_user_id: str | None = None,
        operator_role: str | None = None,
        exit_evidence_hash: str | None = None,
        reason: str | None = None,
    ) -> SwitchChange:
        return await asyncio.to_thread(
            self._set_mode_sync,
            warehouse,
            capability_key,
            execution_mode,
            maturity_stage,
            operator_type,
            operator_user_id,
            operator_role,
            exit_evidence_hash,
            reason,
        )

    def _set_mode_sync(
        self,
        warehouse: str,
        capability_key: str,
        execution_mode: str,
        maturity_stage: str | None,
        operator_type: str,
        operator_user_id: str | None,
        operator_role: str | None,
        exit_evidence_hash: str | None,
        reason: str | None,
    ) -> SwitchChange:
        if execution_mode not in MODES:
            raise SwitchChangeError(ERROR_UNKNOWN_MODE, execution_mode)
        if maturity_stage is not None and maturity_stage not in STAGES:
            raise SwitchChangeError(ERROR_UNKNOWN_STAGE, maturity_stage)
        if operator_type not in OPERATOR_TYPES:
            raise SwitchChangeError(ERROR_UNKNOWN_OPERATOR, operator_type)

        with psycopg.connect(self._dsn, connect_timeout=self._connect_timeout) as conn:
            with conn.cursor() as cur:
                cur.execute(
                    f"SELECT maturity_stage, execution_mode FROM {SCHEMA}.agent_s1_capability_switches"
                    " WHERE warehouse = %s AND capability_key = %s FOR UPDATE",
                    (warehouse, capability_key),
                )
                row = cur.fetchone()
                if row is None:
                    raise SwitchChangeError(ERROR_SWITCH_MISSING, f"{warehouse}/{capability_key}")
                before_stage, before_mode = str(row[0]), str(row[1])
                after_stage = maturity_stage or before_stage
                if before_mode == execution_mode and before_stage == after_stage:
                    return SwitchChange(
                        warehouse=warehouse, capability_key=capability_key,
                        before_mode=before_mode, after_mode=before_mode,
                        before_stage=before_stage, after_stage=after_stage,
                        audit_id=None, changed=False,
                    )

                cur.execute(
                    f"UPDATE {SCHEMA}.agent_s1_capability_switches"
                    " SET execution_mode = %s, maturity_stage = %s,"
                    " version = version + 1, updated_at = now()"
                    " WHERE warehouse = %s AND capability_key = %s",
                    (execution_mode, after_stage, warehouse, capability_key),
                )
                cur.execute(
                    f"INSERT INTO {SCHEMA}.agent_s1_capability_switch_audits"
                    " (warehouse, capability_key, before_state, after_state, operator_type,"
                    "  operator_user_id, operator_role, exit_evidence_hash, reason)"
                    " VALUES (%s, %s, %s, %s, %s, %s, %s, %s, %s) RETURNING audit_id",
                    (
                        warehouse, capability_key,
                        json.dumps(_state(before_mode, before_stage)),
                        json.dumps(_state(execution_mode, after_stage)),
                        operator_type, operator_user_id, operator_role,
                        exit_evidence_hash, reason,
                    ),
                )
                audit_id = int(cur.fetchone()[0])
            conn.commit()

        return SwitchChange(
            warehouse=warehouse, capability_key=capability_key,
            before_mode=before_mode, after_mode=execution_mode,
            before_stage=before_stage, after_stage=after_stage,
            audit_id=audit_id, changed=True,
        )

    async def audits(self, *, warehouse: str, capability_key: str) -> list[dict[str, Any]]:
        return await asyncio.to_thread(self._audits_sync, warehouse, capability_key)

    def _audits_sync(self, warehouse: str, capability_key: str) -> list[dict[str, Any]]:
        with psycopg.connect(self._dsn, connect_timeout=self._connect_timeout) as conn:
            with conn.cursor() as cur:
                cur.execute(
                    f"SELECT audit_id, before_state, after_state, operator_type, operator_user_id,"
                    f"       operator_role, exit_evidence_hash, reason"
                    f" FROM {SCHEMA}.agent_s1_capability_switch_audits"
                    f" WHERE warehouse = %s AND capability_key = %s ORDER BY audit_id",
                    (warehouse, capability_key),
                )
                rows = cur.fetchall()
        return [
            {
                "audit_id": int(r[0]),
                "before_state": r[1],
                "after_state": r[2],
                "operator_type": r[3],
                "operator_user_id": r[4],
                "operator_role": r[5],
                "exit_evidence_hash": r[6],
                "reason": r[7],
            }
            for r in rows
        ]
