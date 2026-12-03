"""S2 入库预约与智能上架 Agent 的 Python 编排包。

当前只落地「证据 Manifest」一片（PG 槽位 V024）：
- `manifests`：纯函数——规范化、index_hash、确定性 manifest_id、只读校验；
- `manifest_store`：PG 存储（schema `wms_agent`），幂等重放与冲突判定；
- `manifest_tool`：`python -m app.s2.manifest_tool` 的 capture / verify 运维入口。

边界：本包只写审计面 `wms_agent`，不持有业务库存真相，也不直连 MySQL（ADR-005）。
S2 tick（真正的写入方）尚未存在，本包**不宣称已接线**。
"""

from app.s2.manifests import (
    SCENARIOS,
    ManifestError,
    ManifestVerifyResult,
    build_manifest,
    canonical_json,
    index_hash_for,
    manifest_id_for,
    normalize_source_refs,
    sha256_hex,
    verify_manifest,
)

__all__ = [
    "SCENARIOS",
    "ManifestError",
    "ManifestVerifyResult",
    "build_manifest",
    "canonical_json",
    "index_hash_for",
    "manifest_id_for",
    "normalize_source_refs",
    "sha256_hex",
    "verify_manifest",
]
