"""影子期每日取证入口：刷新管理员令牌 → 注入网关校验键 → capture → verify。

为什么需要它：F-038 的 `shadow_observe.py capture` 依赖一个**未过期且 Redis 已登记**
的人类令牌；令牌 TTL 约 24h，手工每天重取不可靠。本脚本把「取令牌 + 写 Redis +
采集 + 自检」串成一个可被计划任务调用的入口，失败即非零退出，便于任务历史里追溯。

安全约束：
* 管理员口令只从环境变量 `WMS_SHADOW_ADMIN_PASSWORD` 读取，**不写入仓库**；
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


def _log(message: str) -> None:
    stamp = datetime.now(tz=timezone.utc).astimezone().strftime("%Y-%m-%d %H:%M:%S%z")
    print(f"{stamp} {message}", flush=True)


def refresh_admin_token(base_url: str, username: str, password: str) -> str:
    """用密码模式换一个人类管理员令牌（`/auth/oauth/token`）。"""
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


def register_in_redis(token: str, username: str, host: str, password: str, db: int = 0) -> None:
    """写 `username:token`（网关 `TokenExtendsValidateImpl.isLogout` 的校验键）。

    值是 `json.dumps(token)`，复刻 Spring RedisTemplate 的字符串序列化，否则网关
    比对时多一对引号会判「用户凭证已注销」。
    """
    import redis  # 系统 python 自带；venv 里没有时也应回退到系统 python

    client = redis.Redis(host=host, port=6379, password=password, db=db, socket_timeout=5)
    client.set(f"{username}:token", json.dumps(token))
    actual = client.get(f"{username}:token")
    if actual is None:
        raise RuntimeError("Redis 回读失败：admin:token 不存在")
    _log(f"Redis 校验键已写入：{username}:token")


def main(argv: list[str] | None = None) -> int:
    if hasattr(sys.stdout, "reconfigure"):
        # 计划任务把输出重定向到文件；UTF-8 才不会在 GBK 控制台/日志里变乱码
        sys.stdout.reconfigure(encoding="utf-8")
    parser = argparse.ArgumentParser(description="影子期每日取证（令牌刷新 + capture + verify）")
    parser.add_argument("--base-url", default="http://127.0.0.1:10001")
    parser.add_argument("--warehouse", default="W01")
    parser.add_argument("--out-dir", default="harness/data/shadow-observations")
    parser.add_argument("--token-file", default=".runtime_tmp/f027-admin-token.txt")
    parser.add_argument("--username", default="admin")
    parser.add_argument("--redis-host", default=os.environ.get("WMS_SHADOW_REDIS_HOST", "192.168.89.128"))
    args = parser.parse_args(argv)

    os.chdir(REPO_ROOT)
    token_path = Path(args.token_file)
    token_path.parent.mkdir(parents=True, exist_ok=True)

    password = os.environ.get("WMS_SHADOW_ADMIN_PASSWORD", "").strip()
    redis_password = os.environ.get("WMS_SHADOW_REDIS_PASSWORD", "").strip()
    if not password:
        _log("[FAIL] 缺少环境变量 WMS_SHADOW_ADMIN_PASSWORD，无法刷新令牌")
        return 2
    if not redis_password:
        _log("[FAIL] 缺少环境变量 WMS_SHADOW_REDIS_PASSWORD，无法登记网关校验键")
        return 2

    try:
        token = refresh_admin_token(args.base_url, args.username, password)
        _log(f"管理员令牌已刷新（长度 {len(token)}）")
        token_path.write_text(token + "\n", encoding="utf-8")
        register_in_redis(token, args.username, args.redis_host, redis_password)
    except (urllib.error.URLError, RuntimeError, OSError) as exc:
        _log(f"[FAIL] 令牌刷新或 Redis 登记失败：{type(exc).__name__}: {exc}")
        return 2

    out_dir = Path(args.out_dir)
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

    _log("[OK] 当日影子观测已采集并通过自检")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
