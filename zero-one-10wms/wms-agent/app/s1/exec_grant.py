"""S1 一次性执行授权：Canonical JSON 范围哈希与 HMAC-SHA256 签发。"""

from __future__ import annotations

import base64
import hashlib
import hmac
import json
import time
import uuid
from dataclasses import dataclass
from typing import Iterable

ISSUER = "wms-agent-s1"
AUDIENCE = "wms-s1-exec"
TOKEN_TTL_SECONDS = 60
ASCII_WHITESPACE = "".join(chr(value) for value in range(0x21))


def _strip_ascii(value: str) -> str:
    return value.strip(ASCII_WHITESPACE)


def _utf16_sort_key(value: str) -> bytes:
    return value.encode("utf-16-be")


class ExecGrantError(ValueError):
    """执行授权输入或配置非法。"""


def _normalize_codes(values: Iterable[str] | None, field: str) -> list[str]:
    if values is None:
        return []
    normalized: set[str] = set()
    for value in values:
        if not isinstance(value, str) or not _strip_ascii(value):
            raise ExecGrantError(f"{field} 必须是非空字符串")
        normalized.add(_strip_ascii(value))
    return sorted(normalized, key=_utf16_sort_key)


def canonical_scope_json(
    warehouse: str, cus_codes: Iterable[str] | None, entity_ids: Iterable[str] | None
) -> str:
    if not isinstance(warehouse, str) or not _strip_ascii(warehouse):
        raise ExecGrantError("warehouse 必须是非空字符串")
    scope = {
        "warehouse": _strip_ascii(warehouse),
        "cusCodes": _normalize_codes(cus_codes, "cusCodes"),
        "entityIds": _normalize_codes(entity_ids, "entityIds"),
    }
    return json.dumps(scope, ensure_ascii=False, sort_keys=True, separators=(",", ":"))


def scope_hash(
    warehouse: str, cus_codes: Iterable[str] | None, entity_ids: Iterable[str] | None
) -> str:
    return hashlib.sha256(canonical_scope_json(warehouse, cus_codes, entity_ids).encode("utf-8")).hexdigest()


def _base64url(value: bytes) -> str:
    return base64.urlsafe_b64encode(value).rstrip(b"=").decode("ascii")


@dataclass(frozen=True)
class IssuedExecGrant:
    token: str
    claims: dict[str, object]


class S1ExecGrantSigner:
    def __init__(
        self,
        *,
        current_secret: str | bytes,
        current_kid: str,
        ttl_seconds: int = TOKEN_TTL_SECONDS,
    ) -> None:
        secret = current_secret.encode("utf-8") if isinstance(current_secret, str) else current_secret
        if not secret or len(secret) < 32:
            raise ExecGrantError("S1 ExecGrant current secret 至少 32 字节")
        if not isinstance(current_kid, str) or not _strip_ascii(current_kid):
            raise ExecGrantError("S1 ExecGrant current kid 不能为空")
        if ttl_seconds != TOKEN_TTL_SECONDS:
            raise ExecGrantError("S1 ExecGrant TTL 固定为 60 秒")
        self._secret = secret
        self._kid = _strip_ascii(current_kid)
        self._ttl_seconds = ttl_seconds

    def issue(
        self,
        *,
        execution_id: str,
        action_code: str,
        warehouse: str,
        cus_codes: Iterable[str] | None,
        entity_ids: Iterable[str] | None,
        now: int | None = None,
        jti: str | None = None,
    ) -> IssuedExecGrant:
        if not isinstance(execution_id, str) or not _strip_ascii(execution_id) or len(_strip_ascii(execution_id)) > 40:
            raise ExecGrantError("execution_id 必须为 1~40 字符")
        if not isinstance(action_code, str) or not _strip_ascii(action_code) or len(_strip_ascii(action_code)) > 48:
            raise ExecGrantError("action_code 必须为 1~48 字符")
        token_id = jti or uuid.uuid4().hex
        if not isinstance(token_id, str) or not _strip_ascii(token_id) or len(_strip_ascii(token_id)) > 64:
            raise ExecGrantError("jti 必须为 1~64 字符")
        issued_at = int(time.time()) if now is None else int(now)
        normalized_cus = _normalize_codes(cus_codes, "cusCodes")
        normalized_entities = _normalize_codes(entity_ids, "entityIds")
        target_hash = scope_hash(warehouse, normalized_cus, normalized_entities)
        header = {"alg": "HS256", "kid": self._kid, "typ": "JWT"}
        claims: dict[str, object] = {
            "iss": ISSUER,
            "aud": AUDIENCE,
            "execution_id": _strip_ascii(execution_id),
            "action_code": _strip_ascii(action_code),
            "warehouse": _strip_ascii(warehouse),
            "cus_codes": normalized_cus,
            "entity_ids": normalized_entities,
            "target_scope_hash": target_hash,
            "jti": _strip_ascii(token_id),
            "iat": issued_at,
            "exp": issued_at + self._ttl_seconds,
        }
        header_part = _base64url(
            json.dumps(header, sort_keys=True, separators=(",", ":")).encode("utf-8")
        )
        claims_part = _base64url(
            json.dumps(claims, sort_keys=True, separators=(",", ":")).encode("utf-8")
        )
        signing_input = f"{header_part}.{claims_part}"
        signature = hmac.new(self._secret, signing_input.encode("ascii"), hashlib.sha256).digest()
        return IssuedExecGrant(
            token=f"{signing_input}.{_base64url(signature)}",
            claims=claims,
        )
