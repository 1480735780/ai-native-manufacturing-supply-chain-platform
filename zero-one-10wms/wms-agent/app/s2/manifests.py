"""S2 证据 Manifest 的纯函数：规范化、哈希、确定性 id 与只读校验（无 I/O）。

设计口径（`S2_入库预约与智能上架Agent_代码实施设计文档_v2.2.md` §2.0「证据 Manifest」）：

- **只登记引用**：`source_refs` 每项是 `{kind, ref, sha256[, rows]}`，不存业务明细——
  库存真相唯一归 S1 M2 / MySQL `zo_wms`，Python 侧不直连 MySQL（ADR-005）。
- **顺序无关的 index_hash**：对 `source_refs` 排序后做规范化 JSON 的 sha256，
  重排不改哈希，改任一字节即检出。
- **确定性 manifest_id**：由 `(warehouse, scenario, tick_at)` 派生，同一拍重放得到同一 id；
  内容一致即幂等，内容不一致由存储层判冲突（证据不许静默覆盖）。
- **失败关闭**：未知键、非法哈希、naive 时间、重复来源一律 `ManifestError`，不做猜测补全。
- **校验只读**：`verify_manifest` 重算哈希并逐项比对，检出篡改 / 缺字段 / 计数不符，不写库。
"""

from __future__ import annotations

import hashlib
import json
import re
import uuid
from dataclasses import dataclass
from datetime import datetime, timezone
from typing import Any, Mapping, Sequence

SCENARIOS: tuple[str, ...] = ("A1", "B")
_SHA256_HEX = re.compile(r"^[0-9a-f]{64}$")
_REF_KEYS = frozenset({"kind", "ref", "sha256", "rows"})
_REQUIRED_ROW_KEYS = (
    "manifest_id",
    "warehouse",
    "scenario",
    "tick_at",
    "policy_version",
    "policy_hash",
    "source_refs",
    "source_count",
    "index_hash",
)
_NAMESPACE = uuid.uuid5(uuid.NAMESPACE_URL, "wms-agent/s2/snapshot-manifest")


class ManifestError(ValueError):
    """Manifest 入参非法（缺字段、类型错、哈希格式错、未知键、重复来源）。"""


@dataclass(frozen=True)
class ManifestVerifyResult:
    """单行复核结果：`ok` 为真即未发现任何问题。"""

    manifest_id: str | None
    ok: bool
    problems: tuple[str, ...]


def canonical_json(value: Any) -> str:
    """规范化 JSON：键排序、无空格、非 ASCII 原样（与 S1 `canonical_json` 同口径）。"""
    return json.dumps(value, ensure_ascii=False, sort_keys=True, separators=(",", ":"))


def sha256_hex(value: Any) -> str:
    """对规范化 JSON 求 sha256（64 位小写十六进制）。"""
    return hashlib.sha256(canonical_json(value).encode("utf-8")).hexdigest()


def _utc(value: Any) -> datetime:
    if isinstance(value, str):
        try:
            value = datetime.fromisoformat(value.replace("Z", "+00:00"))
        except ValueError as exc:
            raise ManifestError(f"tick_at 不是合法 ISO 8601：{value!r}") from exc
    if not isinstance(value, datetime):
        raise ManifestError("tick_at 必须是 datetime 或 ISO 8601 字符串")
    if value.tzinfo is None:
        raise ManifestError("tick_at 必须带时区（naive 时间无法跨时区复核）")
    return value.astimezone(timezone.utc)


def _text(value: Any, field: str) -> str:
    if not isinstance(value, str) or not value.strip():
        raise ManifestError(f"{field} 必须是非空字符串")
    return value


def _sha256_text(value: Any, field: str) -> str:
    text = _text(value, field)
    if not _SHA256_HEX.match(text):
        raise ManifestError(f"{field} 必须是 64 位小写十六进制 sha256：{text!r}")
    return text


def normalize_source_refs(refs: Any) -> list[dict[str, Any]]:
    """校验并规范化 `source_refs`；未知键直接拒绝（不静默丢弃证据）。"""
    if not isinstance(refs, (list, tuple)):
        raise ManifestError("source_refs 必须是数组")
    normalized: list[dict[str, Any]] = []
    for index, item in enumerate(refs):
        if not isinstance(item, Mapping):
            raise ManifestError(f"source_refs[{index}] 必须是对象")
        unknown = set(item) - _REF_KEYS
        if unknown:
            raise ManifestError(f"source_refs[{index}] 含未知键：{sorted(unknown)}")
        entry: dict[str, Any] = {
            "kind": _text(item.get("kind"), f"source_refs[{index}].kind"),
            "ref": _text(item.get("ref"), f"source_refs[{index}].ref"),
            "sha256": _sha256_text(item.get("sha256"), f"source_refs[{index}].sha256"),
        }
        rows = item.get("rows")
        if rows is not None:
            if isinstance(rows, bool) or not isinstance(rows, int) or rows < 0:
                raise ManifestError(f"source_refs[{index}].rows 必须是非负整数")
            entry["rows"] = rows
        normalized.append(entry)
    return normalized


def index_hash_for(refs: Sequence[Mapping[str, Any]]) -> str:
    """`source_refs` 的顺序无关哈希：先按 (kind, ref, sha256) 排序再求 sha256。"""
    ordered = sorted(
        normalize_source_refs(list(refs)),
        key=lambda item: (item["kind"], item["ref"], item["sha256"]),
    )
    return sha256_hex(ordered)


def manifest_id_for(warehouse: str, scenario: str, tick_at: Any) -> str:
    """由 (warehouse, scenario, tick_at) 派生确定性 manifest_id（uuid5 hex）。"""
    key = "|".join(
        (
            _text(warehouse, "warehouse"),
            _text(scenario, "scenario"),
            _utc(tick_at).isoformat(),
        )
    )
    return uuid.uuid5(_NAMESPACE, key).hex


def build_manifest(
    *,
    warehouse: str,
    scenario: str,
    tick_at: Any,
    policy_version: str,
    policy_hash: str,
    source_refs: Sequence[Mapping[str, Any]],
    captured_by: str | None = None,
) -> dict[str, Any]:
    """构造一行 Manifest（可直接喂给存储层）。同一 (kind, ref) 只允许出现一次。"""
    wh = _text(warehouse, "warehouse")
    sc = _text(scenario, "scenario")
    if sc not in SCENARIOS:
        raise ManifestError(f"scenario 必须是 {SCENARIOS} 之一：{sc!r}")
    at = _utc(tick_at)
    refs = normalize_source_refs(list(source_refs))
    seen: set[tuple[str, str]] = set()
    for item in refs:
        key = (item["kind"], item["ref"])
        if key in seen:
            raise ManifestError(f"source_refs 出现重复来源：{key[0]}/{key[1]}")
        seen.add(key)
    return {
        "manifest_id": manifest_id_for(wh, sc, at),
        "warehouse": wh,
        "scenario": sc,
        "tick_at": at,
        "policy_version": _text(policy_version, "policy_version"),
        "policy_hash": _sha256_text(policy_hash, "policy_hash"),
        "source_refs": refs,
        "source_count": len(refs),
        "index_hash": index_hash_for(refs),
        "captured_by": None if captured_by is None else _text(captured_by, "captured_by"),
    }


def verify_manifest(row: Mapping[str, Any]) -> ManifestVerifyResult:
    """只读复核一行：重算 index_hash 与 manifest_id，逐项比对并列出全部问题。"""
    if not isinstance(row, Mapping):
        return ManifestVerifyResult(None, False, ("行不是对象",))
    manifest_id = row.get("manifest_id")
    manifest_id = manifest_id if isinstance(manifest_id, str) else None
    missing = [f"缺字段 {key}" for key in _REQUIRED_ROW_KEYS if key not in row]
    if missing:
        return ManifestVerifyResult(manifest_id, False, tuple(missing))

    problems: list[str] = []
    try:
        expected_id = manifest_id_for(row["warehouse"], row["scenario"], row["tick_at"])
    except ManifestError as exc:
        problems.append(f"键非法：{exc}")
        expected_id = None
    if expected_id is not None and manifest_id != expected_id:
        problems.append(f"manifest_id 与键不一致：{manifest_id!r} != {expected_id!r}")

    refs: list[dict[str, Any]] | None
    try:
        refs = normalize_source_refs(row["source_refs"])
    except ManifestError as exc:
        problems.append(f"source_refs 非法：{exc}")
        refs = None

    count = row["source_count"]
    if isinstance(count, bool) or not isinstance(count, int):
        problems.append("source_count 不是整数")
    elif refs is not None and count != len(refs):
        problems.append(f"source_count 与 source_refs 长度不符：{count} != {len(refs)}")

    if refs is not None:
        recomputed = index_hash_for(refs)
        if row["index_hash"] != recomputed:
            problems.append(
                f"index_hash 与 source_refs 不符：{row['index_hash']!r} != {recomputed!r}"
            )

    policy_hash = row["policy_hash"]
    if not isinstance(policy_hash, str) or not _SHA256_HEX.match(policy_hash):
        problems.append("policy_hash 不是 64 位小写十六进制")

    return ManifestVerifyResult(manifest_id, not problems, tuple(problems))
