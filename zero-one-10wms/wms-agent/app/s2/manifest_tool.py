"""`python -m app.s2.manifest_tool`：S2 证据 Manifest 的运维入口（capture / verify）。

用途：在 S2 tick 落地前，用同一套纯函数 + PG 存储把「这一拍用了哪些输入」钉成可复核证据，
并对已落库 Manifest 做只读复核（检出篡改与缺拍）。不写业务库、不直连 MySQL。

DSN 取 `--dsn`，缺省读 `WMS_AGENT_DB_URL`；两者都没有即失败关闭（退出码 2）。

退出码：0 成功 / 1 复核发现篡改或缺拍 / 2 参数、配置或存储错误。
"""

from __future__ import annotations

import argparse
import asyncio
import json
import os
import sys
from datetime import datetime
from typing import Any

from app.s2.manifest_store import (
    ManifestConflict,
    PostgresS2ManifestStore,
    S2ManifestStoreUnavailableError,
)
from app.s2.manifests import ManifestError, build_manifest, sha256_hex


def _jsonable(value: Any) -> Any:
    if isinstance(value, datetime):
        return value.isoformat()
    if isinstance(value, dict):
        return {key: _jsonable(item) for key, item in value.items()}
    if isinstance(value, (list, tuple)):
        return [_jsonable(item) for item in value]
    return value


def _emit(payload: dict[str, Any]) -> None:
    sys.stdout.reconfigure(encoding="utf-8")
    print(json.dumps(payload, ensure_ascii=False, indent=2, sort_keys=True))


def _load_json(path: str, what: str) -> Any:
    try:
        with open(path, "r", encoding="utf-8") as handle:
            return json.load(handle)
    except (OSError, json.JSONDecodeError) as exc:
        raise SystemExit(f"{what} 读取失败：{type(exc).__name__}: {exc}")


def _parse_ts(value: str | None, field: str) -> datetime | None:
    if value is None:
        return None
    try:
        parsed = datetime.fromisoformat(value.replace("Z", "+00:00"))
    except ValueError as exc:
        raise SystemExit(f"{field} 不是合法 ISO 8601：{value!r}") from exc
    if parsed.tzinfo is None:
        raise SystemExit(f"{field} 必须带时区：{value!r}")
    return parsed


def _dsn(args: argparse.Namespace) -> str:
    dsn = getattr(args, "dsn", None) or os.environ.get("WMS_AGENT_DB_URL", "")
    if not dsn:
        raise SystemExit("缺少 DSN：给 --dsn 或设置 WMS_AGENT_DB_URL")
    return dsn


def _cmd_capture(args: argparse.Namespace) -> int:
    if bool(args.policy_hash) == bool(args.policy_file):
        raise SystemExit("--policy-hash 与 --policy-file 必须二选一")
    policy_hash = args.policy_hash
    if args.policy_file:
        policy_hash = sha256_hex(_load_json(args.policy_file, "policy 文件"))
    refs = _load_json(args.refs_file, "refs 文件")
    try:
        manifest = build_manifest(
            warehouse=args.warehouse,
            scenario=args.scenario,
            tick_at=args.tick_at,
            policy_version=args.policy_version,
            policy_hash=policy_hash,
            source_refs=refs,
            captured_by=args.captured_by,
        )
    except ManifestError as exc:
        raise SystemExit(f"Manifest 非法：{exc}")
    if args.dry_run:
        _emit({"dryRun": True, "manifest": _jsonable(manifest)})
        return 0
    store = PostgresS2ManifestStore(_dsn(args))
    try:
        result = asyncio.run(store.save(manifest))
    except (ManifestConflict, S2ManifestStoreUnavailableError) as exc:
        raise SystemExit(f"写入失败：{type(exc).__name__}: {exc}")
    _emit(
        {
            "manifestId": result.manifest["manifest_id"],
            "indexHash": result.manifest["index_hash"],
            "sourceCount": result.manifest["source_count"],
            "replayed": result.replayed,
        }
    )
    return 0


def _cmd_verify(args: argparse.Namespace) -> int:
    expected: list[Any] = []
    if args.expect_file:
        loaded = _load_json(args.expect_file, "expect 文件")
        if not isinstance(loaded, list):
            raise SystemExit("expect 文件必须是数组")
        expected = loaded
    store = PostgresS2ManifestStore(_dsn(args))
    try:
        report = asyncio.run(
            store.verify(
                warehouse=args.warehouse,
                scenario=args.scenario,
                since=_parse_ts(args.since, "--since"),
                until=_parse_ts(args.until, "--until"),
                expected=expected,
            )
        )
    except S2ManifestStoreUnavailableError as exc:
        raise SystemExit(f"复核失败：{exc}")
    _emit(
        {
            "ok": report.ok,
            "checked": report.checked,
            "tampered": _jsonable(list(report.tampered)),
            "missing": _jsonable(list(report.missing)),
        }
    )
    return 0 if report.ok else 1


def _parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(prog="python -m app.s2.manifest_tool")
    parser.add_argument("--dsn", default=None, help="PG DSN；缺省读 WMS_AGENT_DB_URL")
    sub = parser.add_subparsers(dest="command", required=True)

    capture = sub.add_parser("capture", help="构造并落库一条证据 Manifest")
    capture.add_argument("--warehouse", required=True)
    capture.add_argument("--scenario", required=True)
    capture.add_argument("--tick-at", required=True, help="带时区的 ISO 8601")
    capture.add_argument("--policy-version", required=True)
    capture.add_argument("--policy-hash", default=None, help="64 位小写十六进制")
    capture.add_argument("--policy-file", default=None, help="策略 JSON 文件；按规范化 JSON 求 sha256")
    capture.add_argument("--refs-file", required=True, help="source_refs JSON 数组")
    capture.add_argument("--captured-by", default=None)
    capture.add_argument("--dry-run", action="store_true", help="只构造不写库")
    capture.set_defaults(func=_cmd_capture)

    verify = sub.add_parser("verify", help="只读复核已落库 Manifest")
    verify.add_argument("--warehouse", required=True)
    verify.add_argument("--scenario", required=True)
    verify.add_argument("--since", default=None)
    verify.add_argument("--until", default=None)
    verify.add_argument("--expect-file", default=None, help="期望存在的拍（JSON 数组）")
    verify.set_defaults(func=_cmd_verify)
    return parser


def main(argv: list[str] | None = None) -> int:
    args = _parser().parse_args(argv)
    return args.func(args)


if __name__ == "__main__":
    raise SystemExit(main())
