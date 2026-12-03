"""S2 证据 Manifest 的 PG 存储（schema `wms_agent`，表 `agent_s2_snapshot_manifests`）。

- **建表只走版本化迁移** `V024__s2_snapshot_manifests`；本模块不复制 DDL，表缺失时失败关闭
  并提示先跑迁移，不静默建表、不降级内存（对齐 `ScanStoreUnavailableError` 的口径）。
- **写入幂等**：同 `(warehouse, scenario, tick_at)` 且内容一致 → `replayed=True`；
  内容不一致 → `ManifestConflict`（证据不许静默覆盖）。
- **校验只读**：`verify()` 重算每行哈希，检出篡改与缺拍，不写库。
- SQL 一律参数化（psycopg 占位符），JSONB 走 `::jsonb` 显式转换。
"""

from __future__ import annotations

import asyncio
import json
from dataclasses import dataclass
from datetime import datetime
from typing import Any, Mapping, Sequence

from app.s2.manifests import (
    ManifestError,
    manifest_id_for,
    verify_manifest,
)
from app.storage.postgres import normalize_dsn

SCHEMA = "wms_agent"
TABLE = "agent_s2_snapshot_manifests"
COLUMNS = (
    "manifest_id",
    "warehouse",
    "scenario",
    "tick_at",
    "policy_version",
    "policy_hash",
    "source_refs",
    "source_count",
    "index_hash",
    "captured_by",
    "created_at",
)


class S2ManifestStoreUnavailableError(RuntimeError):
    """PG 不可用或表未迁移：拒绝写入 / 校验，不静默降级。"""


class ManifestConflict(ValueError):
    """同一 (warehouse, scenario, tick_at) 已存在内容不同的 Manifest。"""


@dataclass(frozen=True)
class SaveResult:
    manifest: dict[str, Any]
    replayed: bool


@dataclass(frozen=True)
class VerifyReport:
    checked: int
    tampered: tuple[dict[str, Any], ...]
    missing: tuple[dict[str, Any], ...]

    @property
    def ok(self) -> bool:
        return not self.tampered and not self.missing


_INSERT = f"""
INSERT INTO {SCHEMA}.{TABLE} (
    manifest_id, warehouse, scenario, tick_at, policy_version, policy_hash,
    source_refs, source_count, index_hash, captured_by
) VALUES (
    %(manifest_id)s, %(warehouse)s, %(scenario)s, %(tick_at)s, %(policy_version)s, %(policy_hash)s,
    %(source_refs)s::jsonb, %(source_count)s, %(index_hash)s, %(captured_by)s
)
ON CONFLICT (warehouse, scenario, tick_at) DO NOTHING
RETURNING manifest_id
"""

_SELECT = f"SELECT {', '.join(COLUMNS)} FROM {SCHEMA}.{TABLE}"


class PostgresS2ManifestStore:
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

    def _guard(self, fn, *args):
        try:
            return fn(*args)
        except (ManifestConflict, S2ManifestStoreUnavailableError):
            raise
        except Exception as exc:  # noqa: BLE001 - 统一失败关闭
            hint = ""
            if type(exc).__name__ == "UndefinedTable":
                hint = "；表不存在时先执行迁移 V024（app.scan.migrations.runner.apply_migrations）"
            raise S2ManifestStoreUnavailableError(f"{type(exc).__name__}: {exc}{hint}") from exc

    # ---------- 同步实现（线程内执行） ----------

    def _table_present_sync(self) -> bool:
        with self._connect() as conn, conn.cursor() as cur:
            cur.execute("SELECT to_regclass(%s) IS NOT NULL AS present", (f"{SCHEMA}.{TABLE}",))
            return bool(cur.fetchone()["present"])

    def _find_sync(self, conn, *, warehouse: str, scenario: str, tick_at: Any) -> dict[str, Any] | None:
        with conn.cursor() as cur:
            cur.execute(
                _SELECT + " WHERE warehouse = %(warehouse)s AND scenario = %(scenario)s"
                " AND tick_at = %(tick_at)s",
                {"warehouse": warehouse, "scenario": scenario, "tick_at": tick_at},
            )
            row = cur.fetchone()
        return dict(row) if row else None

    def _save_sync(self, manifest: dict[str, Any]) -> SaveResult:
        params = {
            "manifest_id": manifest["manifest_id"],
            "warehouse": manifest["warehouse"],
            "scenario": manifest["scenario"],
            "tick_at": manifest["tick_at"],
            "policy_version": manifest["policy_version"],
            "policy_hash": manifest["policy_hash"],
            "source_refs": json.dumps(
                manifest["source_refs"], ensure_ascii=False, sort_keys=True, separators=(",", ":")
            ),
            "source_count": manifest["source_count"],
            "index_hash": manifest["index_hash"],
            "captured_by": manifest.get("captured_by"),
        }
        with self._connect() as conn:
            with conn.cursor() as cur:
                cur.execute(_INSERT, params)
                inserted = cur.fetchone()
            conn.commit()
            if inserted:
                return SaveResult(manifest=dict(manifest), replayed=False)
            existing = self._find_sync(
                conn,
                warehouse=manifest["warehouse"],
                scenario=manifest["scenario"],
                tick_at=manifest["tick_at"],
            )
        if existing is None:
            raise S2ManifestStoreUnavailableError("写入未返回行，且回读不到既有 Manifest")
        for field in ("index_hash", "policy_hash", "policy_version", "source_count"):
            if existing[field] != manifest[field]:
                raise ManifestConflict(
                    f"同拍已存在内容不同的 Manifest（{field} 不同）："
                    f"{manifest['warehouse']}/{manifest['scenario']}/{manifest['tick_at']}"
                )
        return SaveResult(manifest=existing, replayed=True)

    def _get_sync(self, manifest_id: str) -> dict[str, Any] | None:
        with self._connect() as conn, conn.cursor() as cur:
            cur.execute(_SELECT + " WHERE manifest_id = %(manifest_id)s", {"manifest_id": manifest_id})
            row = cur.fetchone()
        return dict(row) if row else None

    def _list_recent_sync(self, *, warehouse: str, scenario: str, limit: int) -> list[dict[str, Any]]:
        with self._connect() as conn, conn.cursor() as cur:
            cur.execute(
                _SELECT + " WHERE warehouse = %(warehouse)s AND scenario = %(scenario)s"
                " ORDER BY tick_at DESC LIMIT %(limit)s",
                {"warehouse": warehouse, "scenario": scenario, "limit": limit},
            )
            return [dict(row) for row in cur.fetchall()]

    def _verify_sync(
        self,
        *,
        warehouse: str,
        scenario: str,
        since: datetime | None,
        until: datetime | None,
        expected: Sequence[Mapping[str, Any]],
    ) -> VerifyReport:
        clauses = ["warehouse = %(warehouse)s", "scenario = %(scenario)s"]
        params: dict[str, Any] = {"warehouse": warehouse, "scenario": scenario}
        if since is not None:
            clauses.append("tick_at >= %(since)s")
            params["since"] = since
        if until is not None:
            clauses.append("tick_at <= %(until)s")
            params["until"] = until
        sql = _SELECT + " WHERE " + " AND ".join(clauses) + " ORDER BY tick_at DESC"
        with self._connect() as conn, conn.cursor() as cur:
            cur.execute(sql, params)
            rows = [dict(row) for row in cur.fetchall()]

        tampered: list[dict[str, Any]] = []
        for row in rows:
            result = verify_manifest(row)
            if not result.ok:
                tampered.append(
                    {
                        "manifest_id": row.get("manifest_id"),
                        "tick_at": row.get("tick_at"),
                        "problems": list(result.problems),
                    }
                )

        present = {row.get("manifest_id") for row in rows}
        missing: list[dict[str, Any]] = []
        for item in expected:
            if not isinstance(item, Mapping):
                missing.append({"expected": item, "problems": ["期望项不是对象"]})
                continue
            try:
                manifest_id = manifest_id_for(item["warehouse"], item["scenario"], item["tick_at"])
            except (ManifestError, KeyError, TypeError) as exc:
                missing.append({"expected": dict(item), "problems": [f"期望项非法：{exc}"]})
                continue
            if manifest_id not in present:
                missing.append(
                    {"expected": dict(item), "manifest_id": manifest_id, "problems": ["该拍没有 Manifest"]}
                )
        return VerifyReport(checked=len(rows), tampered=tuple(tampered), missing=tuple(missing))

    # ---------- 异步封装 ----------

    async def table_present(self) -> bool:
        return await asyncio.to_thread(self._guard, self._table_present_sync)

    async def save(self, manifest: Mapping[str, Any]) -> SaveResult:
        return await asyncio.to_thread(self._guard, self._save_sync, dict(manifest))

    async def get(self, manifest_id: str) -> dict[str, Any] | None:
        return await asyncio.to_thread(self._guard, self._get_sync, manifest_id)

    async def find(self, *, warehouse: str, scenario: str, tick_at: Any) -> dict[str, Any] | None:
        def _call() -> dict[str, Any] | None:
            with self._connect() as conn:
                return self._find_sync(conn, warehouse=warehouse, scenario=scenario, tick_at=tick_at)

        return await asyncio.to_thread(self._guard, _call)

    async def list_recent(self, *, warehouse: str, scenario: str, limit: int = 50) -> list[dict[str, Any]]:
        return await asyncio.to_thread(
            self._guard,
            lambda: self._list_recent_sync(warehouse=warehouse, scenario=scenario, limit=limit),
        )

    async def verify(
        self,
        *,
        warehouse: str,
        scenario: str,
        since: datetime | None = None,
        until: datetime | None = None,
        expected: Sequence[Mapping[str, Any]] = (),
    ) -> VerifyReport:
        return await asyncio.to_thread(
            self._guard,
            lambda: self._verify_sync(
                warehouse=warehouse,
                scenario=scenario,
                since=since,
                until=until,
                expected=list(expected),
            ),
        )
