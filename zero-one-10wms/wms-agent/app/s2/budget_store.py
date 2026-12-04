"""S2 预算熔断桶的 PG 存储（schema `wms_agent`，槽位 V027）。

与 `PostgresS2ProposalStore` / `PostgresS2ManifestStore` 同口径：
* **建表只走版本化迁移** `V027__s2_budget_guard`；表缺失时失败关闭（`UndefinedTable` → 503），不静默建表；
* **档位推进在 SQL 里原子完成**：`tokens_used + ?` 与「按新用量重算档位、与旧档位取劣」同一条 UPDATE，
  避免「先读后写」在并发下把 100% 的桶写回 95%；
* **不做自动恢复**：档位只升不降；换桶（新的一天/新的月份）由调用方用新的 `period_key` 建行。
"""

from __future__ import annotations

import asyncio
from dataclasses import dataclass
from typing import Any, Sequence

from app.s2.budget import (
    DEFAULT_SCENARIO_TOKEN_LIMIT,
    BudgetError,
    BudgetKeyError,
    BudgetSnapshot,
    GuardState,
    build_snapshot,
    guard_id_for,
    period_key as make_period_key,
    scope_identity,
)
from app.storage.postgres import normalize_dsn

SCHEMA = "wms_agent"
GUARD = "agent_s2_budget_guard"

_COLUMNS = (
    "guard_id",
    "scope_kind",
    "warehouse",
    "scenario",
    "period_key",
    "token_limit",
    "tokens_used",
    "state",
    "version",
)
_SELECT = "SELECT " + ", ".join(_COLUMNS) + " FROM " + SCHEMA + "." + GUARD

#: 档位序号（与 `app.s2.budget._STATE_RANK` 对齐；SQL 里用来做「取劣」）
_RANK_SQL = "CASE state WHEN 'NORMAL' THEN 0 WHEN 'WARN' THEN 1 WHEN 'DEGRADE_C' THEN 2 ELSE 3 END"

#: 新用量对应的档位序号
_NEW_RANK_SQL = """
CASE
    WHEN (tokens_used + %(tokens)s)::numeric / token_limit >= 1.000 THEN 3
    WHEN (tokens_used + %(tokens)s)::numeric / token_limit >= 0.950 THEN 2
    WHEN (tokens_used + %(tokens)s)::numeric / token_limit >= 0.800 THEN 1
    ELSE 0
END
"""

#: 单调取劣后写回档位名
_MERGED_STATE_SQL = f"""
CASE GREATEST({_RANK_SQL}, {_NEW_RANK_SQL})
    WHEN 3 THEN 'DEGRADED_RULE_ONLY'
    WHEN 2 THEN 'DEGRADE_C'
    WHEN 1 THEN 'WARN'
    ELSE 'NORMAL'
END
"""


class S2BudgetStoreUnavailableError(RuntimeError):
    """PG 不可达或表缺失（HTTP 层映射 503）。"""


class BudgetNotFound(LookupError):
    """桶不存在（HTTP 层映射 404）。"""


class BudgetConflict(BudgetError):
    """版本不匹配等并发冲突（HTTP 层映射 409）。"""


@dataclass(frozen=True)
class EnsureResult:
    snapshot: BudgetSnapshot
    created: bool


class PostgresS2BudgetStore:
    def __init__(self, dsn: str, *, connect_timeout: int = 3, statement_timeout_ms: int = 3000) -> None:
        self._dsn = normalize_dsn(dsn)
        self._connect_timeout = connect_timeout
        self._statement_timeout_ms = statement_timeout_ms

    def _connect(self):
        import psycopg
        from psycopg.rows import dict_row

        return psycopg.connect(
            self._dsn,
            connect_timeout=self._connect_timeout,
            options=f"-c statement_timeout={self._statement_timeout_ms}",
            row_factory=dict_row,
        )

    def _guard(self, fn, *args, **kwargs):
        try:
            return fn(*args, **kwargs)
        except (BudgetError, BudgetNotFound, S2BudgetStoreUnavailableError):
            raise
        except Exception as exc:  # noqa: BLE001 - 统一失败关闭
            hint = ""
            if type(exc).__name__ == "UndefinedTable":
                hint = "；表不存在时先执行迁移 V027（app.scan.migrations.runner.apply_migrations）"
            raise S2BudgetStoreUnavailableError(f"{type(exc).__name__}: {exc}{hint}") from exc

    # ---------- 同步实现 ----------

    def _table_present_sync(self) -> bool:
        with self._connect() as conn, conn.cursor() as cur:
            cur.execute("SELECT to_regclass(%s) IS NOT NULL AS present", (f"{SCHEMA}.{GUARD}",))
            return bool(cur.fetchone()["present"])

    def _get_sync(self, guard_id: str) -> dict[str, Any] | None:
        with self._connect() as conn, conn.cursor() as cur:
            cur.execute(_SELECT + " WHERE guard_id = %(guard_id)s", {"guard_id": guard_id})
            row = cur.fetchone()
        return dict(row) if row else None

    def _ensure_sync(
        self,
        scope_kind: str,
        warehouse: str,
        scenario: str | None,
        period: str,
        token_limit: int | None,
    ) -> EnsureResult:
        warehouse, scenario = scope_identity(scope_kind, warehouse, scenario)
        if token_limit is None:
            if scope_kind != "SCENARIO_DAY":
                raise BudgetKeyError("全局月桶必须显式给出 token_limit（PRD §11 月度上限待签署）")
            token_limit = DEFAULT_SCENARIO_TOKEN_LIMIT[scenario]
        if token_limit <= 0:
            raise BudgetKeyError(f"token_limit 必须为正数，收到 {token_limit}")

        guard_id = guard_id_for(scope_kind, warehouse, scenario, period)
        with self._connect() as conn, conn.cursor() as cur:
            cur.execute(
                "INSERT INTO " + SCHEMA + "." + GUARD
                + " (guard_id, scope_kind, warehouse, scenario, period_key, token_limit)"
                + " VALUES (%(guard_id)s, %(scope_kind)s, %(warehouse)s, %(scenario)s, %(period)s, %(limit)s)"
                + " ON CONFLICT (scope_kind, warehouse, scenario, period_key) DO NOTHING"
                + " RETURNING guard_id",
                {
                    "guard_id": guard_id,
                    "scope_kind": scope_kind,
                    "warehouse": warehouse,
                    "scenario": scenario,
                    "period": period,
                    "limit": token_limit,
                },
            )
            created = cur.fetchone() is not None
            cur.execute(_SELECT + " WHERE guard_id = %(guard_id)s", {"guard_id": guard_id})
            row = cur.fetchone()
        if row is None:  # 极窄竞态：冲突行随后被删
            raise S2BudgetStoreUnavailableError("预算桶插入后回读失败，请重试")
        return EnsureResult(snapshot=build_snapshot(dict(row)), created=created)

    def _consume_sync(self, guard_id: str, tokens: int, expected_version: int | None) -> dict[str, Any]:
        if tokens < 0:
            raise BudgetKeyError(f"单次消费不能为负，收到 {tokens}")
        with self._connect() as conn, conn.cursor() as cur:
            cur.execute(
                "UPDATE " + SCHEMA + "." + GUARD
                + " SET tokens_used = tokens_used + %(tokens)s,"
                + "     state = " + _MERGED_STATE_SQL + ","
                + "     version = version + 1,"
                + "     updated_at = now()"
                + " WHERE guard_id = %(guard_id)s"
                + (" AND version = %(expected)s" if expected_version is not None else "")
                + " RETURNING " + ", ".join(_COLUMNS),
                {
                    "guard_id": guard_id,
                    "tokens": tokens,
                    **({"expected": expected_version} if expected_version is not None else {}),
                },
            )
            row = cur.fetchone()
        if row is None:
            existing = self._get_sync(guard_id)
            if existing is None:
                raise BudgetNotFound(f"预算桶不存在：{guard_id}")
            raise BudgetConflict(
                f"预算桶版本冲突：期望 {expected_version}，实际 {existing['version']}"
            )
        return dict(row)

    def _list_sync(
        self,
        *,
        warehouse: str | None,
        scope_kind: str | None,
        period: str | None,
        limit: int,
    ) -> list[dict[str, Any]]:
        clauses: list[str] = []
        params: dict[str, Any] = {"limit": limit}
        if warehouse is not None:
            clauses.append("warehouse = %(warehouse)s")
            params["warehouse"] = warehouse
        if scope_kind is not None:
            clauses.append("scope_kind = %(scope_kind)s")
            params["scope_kind"] = scope_kind
        if period is not None:
            clauses.append("period_key = %(period)s")
            params["period"] = period
        sql = _SELECT + (" WHERE " + " AND ".join(clauses) if clauses else "")
        sql += " ORDER BY scope_kind, period_key DESC, scenario LIMIT %(limit)s"
        with self._connect() as conn, conn.cursor() as cur:
            cur.execute(sql, params)
            rows = cur.fetchall()
        return [dict(row) for row in rows]

    # ---------- 异步封装（路由用） ----------

    def table_present(self) -> bool:
        return self._guard(self._table_present_sync)

    async def ensure(
        self,
        scope_kind: str,
        warehouse: str,
        scenario: str | None,
        at,
        *,
        token_limit: int | None = None,
    ) -> EnsureResult:
        period = make_period_key(scope_kind, at)
        result = await asyncio.to_thread(
            self._guard,
            self._ensure_sync,
            scope_kind,
            warehouse,
            scenario,
            period,
            token_limit,
        )
        return result

    async def consume(
        self, guard_id: str, tokens: int, *, expected_version: int | None = None
    ) -> BudgetSnapshot:
        row = await asyncio.to_thread(
            self._guard, self._consume_sync, guard_id, tokens, expected_version
        )
        return build_snapshot(row)

    async def load(self, guard_id: str) -> BudgetSnapshot:
        row = await asyncio.to_thread(self._guard, self._get_sync, guard_id)
        if row is None:
            raise BudgetNotFound(f"预算桶不存在：{guard_id}")
        return build_snapshot(row)

    async def list(
        self,
        *,
        warehouse: str | None = None,
        scope_kind: str | None = None,
        period: str | None = None,
        limit: int = 50,
    ) -> list[BudgetSnapshot]:
        if scope_kind is not None and scope_kind not in ("SCENARIO_DAY", "GLOBAL_MONTH"):
            raise BudgetKeyError(f"未知 scope_kind {scope_kind!r}")
        if limit < 1 or limit > 200:
            raise BudgetKeyError(f"limit 超出范围 1..200：{limit}")
        rows = await asyncio.to_thread(
            self._guard,
            self._list_sync,
            warehouse=warehouse,
            scope_kind=scope_kind,
            period=period,
            limit=limit,
        )
        return [build_snapshot(row) for row in rows]
