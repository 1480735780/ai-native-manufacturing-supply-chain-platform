"""影子期每日取证入口：刷新只读取证账号令牌 → 注入网关校验键 → capture → verify。

为什么需要它：F-038 的 `shadow_observe.py capture` 依赖一个**未过期且 Redis 已登记**
的人类令牌；令牌 TTL 约 24h，手工每天重取不可靠。本脚本把「取令牌 + 写 Redis +
采集 + 自检」串成一个可被计划任务调用的入口，失败即非零退出，便于任务历史里追溯。

安全约束（2026-11-30 评审意见落地）：
* **dev-only**：base URL 的主机必须是本机回环地址（127.0.0.1 / localhost / ::1），
  否则直接拒绝运行——本工具不得指向生产网关；
* **专用只读账号**：默认账号 `s1_shadow_ro`（dev 库里绑定 `s1_sup` 角色的专用账号，
  该角色在 `t_s_role_function` 无任何资源授权，只能读 S1 只读端点）；口令只从环境变量
  `WMS_SHADOW_RO_PASSWORD` 读取，**不写入仓库**；
* **不再覆写 `admin:token`**：Redis 校验键写 `<username>:token`，默认是
  `s1_shadow_ro:token`，不会顶掉管理员浏览器的登录会话；确实要用 admin 账号时必须显式
  加 `--allow-admin-account`，并打印醒目警告；
* Redis 口令从 `WMS_SHADOW_REDIS_PASSWORD` 读取，缺省不写死；
* 令牌文件写到 `--token-file`（默认 `.runtime_tmp/`，已被根 `.gitignore` 忽略）。

用法（计划任务每天 22:00 调用）：
    python harness/tools/shadow_daily.py
    python harness/tools/shadow_daily.py --out-dir harness/data/shadow-observations
"""

from __future__ import annotations

import argparse
import json
import os
import sys
import urllib.error
import urllib.parse
import urllib.request
from datetime import datetime, timezone
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

import shadow_observe  # noqa: E402  （同目录工具，stdlib-only）

REPO_ROOT = Path(__file__).resolve().parents[2]

#: 允许作为 dev 目标的回环主机名（本工具只跑本机 dev 网关）。
LOOPBACK_HOSTS = frozenset({"127.0.0.1", "localhost", "::1"})

#: 默认使用的 dev 专用只读账号。
DEFAULT_ACCOUNT = "s1_shadow_ro"

#: 快照连续性校验用的默认 DSN（本机 dev PG；库名 ragent，schema wms_agent）。
DEFAULT_DSN = "postgresql://postgres:123456@127.0.0.1:5432/ragent"


def resolve_dsn(value: str | None) -> str:
    """命令行 > 环境变量 > 本机默认库。空串按未提供处理。"""
    for candidate in (value, os.environ.get("WMS_AGENT_DB_URL")):
        if candidate and candidate.strip():
            return candidate.strip()
    return DEFAULT_DSN


def _mask(dsn: str) -> str:
    """日志里不打印口令：只保留 host:port/db。"""
    tail = dsn.rsplit("@", 1)[-1]
    return f"***@{tail}" if "@" in dsn else tail


def _log(message: str) -> None:
    stamp = datetime.now(tz=timezone.utc).astimezone().strftime("%Y-%m-%d %H:%M:%S%z")
    print(f"{stamp} {message}", flush=True)


def assert_dev_only(base_url: str) -> str:
    """确认目标只在本机回环地址；否则拒绝运行（dev-only 硬护栏）。"""
    host = (urllib.parse.urlsplit(base_url).hostname or "").lower()
    if host not in LOOPBACK_HOSTS:
        raise RuntimeError(
            f"影子取证是 dev-only 工具：base-url 主机 {host!r} 不是本机回环地址"
            f"（允许：{sorted(LOOPBACK_HOSTS)}）"
        )
    return host


def refresh_token(base_url: str, username: str, password: str) -> str:
    """用密码模式换一个人类令牌（`/auth/oauth/token`）。"""
    form = urllib.parse.urlencode(
        {
            "grant_type": "password",
            "username": username,
            "password": password,
            "client_id": "admin",
            "client_secret": "123456",
            "scope": "all",
        }
    ).encode("utf-8")
    request = urllib.request.Request(
        f"{base_url}/auth/oauth/token",
        data=form,
        headers={"Content-Type": "application/x-www-form-urlencoded"},
        method="POST",
    )
    with urllib.request.urlopen(request, timeout=20) as response:
        payload = json.loads(response.read().decode("utf-8"))
    token = payload.get("token")
    if not token:
        raise RuntimeError(f"登录响应没有 token 字段：{sorted(payload)}")
    return token


def register_in_redis(token: str, username: str, host: str, password: str, db: int = 0) -> str:
    """写 `<username>:token`（网关 `TokenExtendsValidateImpl.isLogout` 的校验键）。

    值是 `json.dumps(token)`，复刻 Spring RedisTemplate 的字符串序列化，否则网关
    比对时多一对引号会判「用户凭证已注销」。

    返回实际写入的键名——调用方据此确认**没有动到 `admin:token`**。
    """
    import redis  # 系统 python 自带；venv 里没有时也应回退到系统 python

    client = redis.Redis(host=host, port=6379, password=password, db=db, socket_timeout=5)
    key = f"{username}:token"
    client.set(key, json.dumps(token))
    actual = client.get(key)
    if actual is None:
        raise RuntimeError(f"Redis 回读失败：{key} 不存在")
    _log(f"Redis 校验键已写入：{key}")
    return key


def main(argv: list[str] | None = None) -> int:
    if hasattr(sys.stdout, "reconfigure"):
        # 计划任务把输出重定向到文件；UTF-8 才不会在 GBK 控制台/日志里变乱码
        sys.stdout.reconfigure(encoding="utf-8")
    parser = argparse.ArgumentParser(description="影子期每日取证（只读账号取令牌 + capture + verify）")
    parser.add_argument("--base-url", default="http://127.0.0.1:10001")
    parser.add_argument("--warehouse", default="W01")
    parser.add_argument("--out-dir", default="harness/data/shadow-observations")
    parser.add_argument("--token-file", default=".runtime_tmp/shadow-ro-token.txt")
    parser.add_argument("--username", default=DEFAULT_ACCOUNT)
    parser.add_argument(
        "--allow-admin-account",
        action="store_true",
        help="显式允许用 admin 账号取证（会覆写 admin:token，顶掉管理员浏览器会话）",
    )
    parser.add_argument("--redis-host", default=os.environ.get("WMS_SHADOW_REDIS_HOST", "192.168.89.128"))
    parser.add_argument(
        "--dsn",
        default=None,
        help="PG 连接串（用于校验当日快照连续性）；缺省取 WMS_AGENT_DB_URL，再缺省用本机 dev 库",
    )
    args = parser.parse_args(argv)

    os.chdir(REPO_ROOT)
    token_path = Path(args.token_file)
    token_path.parent.mkdir(parents=True, exist_ok=True)

    try:
        host = assert_dev_only(args.base_url)
    except RuntimeError as exc:
        _log(f"[FAIL] {exc}")
        return 2
    _log(f"dev-only 护栏通过：目标 {host}（{args.base_url}）")

    if args.username == "admin" and not args.allow_admin_account:
        _log("[FAIL] 拒绝使用 admin 账号：会覆写 admin:token 并顶掉管理员浏览器会话；"
             "请改用专用只读账号或显式加 --allow-admin-account")
        return 2
    if args.username == "admin":
        _log("[WARN] 已显式放行 admin 账号：本次会覆写 admin:token")

    password = os.environ.get("WMS_SHADOW_RO_PASSWORD", "").strip()
    redis_password = os.environ.get("WMS_SHADOW_REDIS_PASSWORD", "").strip()
    if not password:
        _log("[FAIL] 缺少环境变量 WMS_SHADOW_RO_PASSWORD，无法刷新令牌")
        return 2
    if not redis_password:
        _log("[FAIL] 缺少环境变量 WMS_SHADOW_REDIS_PASSWORD，无法登记网关校验键")
        return 2

    try:
        token = refresh_token(args.base_url, args.username, password)
        _log(f"只读取证账号令牌已刷新：{args.username}（长度 {len(token)}）")
        token_path.write_text(token + "\n", encoding="utf-8")
        key = register_in_redis(token, args.username, args.redis_host, redis_password)
        if key == "admin:token":
            _log("[WARN] 本次写的是 admin:token，管理员浏览器会话已被顶掉")
    except (urllib.error.URLError, RuntimeError, OSError) as exc:
        _log(f"[FAIL] 令牌刷新或 Redis 登记失败：{type(exc).__name__}: {exc}")
        return 2

    out_dir = Path(args.out_dir)
    dsn = resolve_dsn(args.dsn)
    _log(f"快照连续性校验目标：{_mask(dsn)}")
    code = shadow_observe.main(
        [
            "capture",
            "--base-url",
            args.base_url,
            "--token-file",
            str(token_path),
            "--warehouse",
            args.warehouse,
            "--out-dir",
            str(out_dir),
            "--dsn",
            dsn,
        ]
    )
    if code != 0:
        _log(f"[FAIL] capture 退出码 {code}")
        return code

    ok, problems = shadow_observe.verify(out_dir)
    for problem in problems:
        _log(f"[VERIFY] {problem}")
    if not ok:
        _log("[FAIL] verify 未通过")
        return 3

    _log(f"[OK] 当日影子观测已采集并通过自检（账号 {args.username}）")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
