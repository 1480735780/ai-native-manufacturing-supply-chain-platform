import importlib.util
import os
import sys
import unittest
from pathlib import Path

TOOL = Path(__file__).resolve().parents[1] / "shadow_daily.py"
SPEC = importlib.util.spec_from_file_location("shadow_daily", TOOL)
shadow_daily = importlib.util.module_from_spec(SPEC)
sys.modules[SPEC.name] = shadow_daily
SPEC.loader.exec_module(shadow_daily)


class DevOnlyGuardTest(unittest.TestCase):
    """影子取证是 dev-only 工具：非回环地址一律拒绝。"""

    def test_loopback_targets_are_allowed(self):
        for url in ("http://127.0.0.1:10001", "http://localhost:10001", "http://[::1]:10001"):
            shadow_daily.assert_dev_only(url)

    def test_non_loopback_target_is_rejected(self):
        for url in ("http://192.168.89.128:10001", "https://gw.example.com"):
            with self.assertRaises(RuntimeError):
                shadow_daily.assert_dev_only(url)

    def test_main_refuses_non_loopback_base_url(self):
        cwd = os.getcwd()
        try:
            code = shadow_daily.main(["--base-url", "http://192.168.89.128:10001"])
        finally:
            os.chdir(cwd)
        self.assertEqual(code, 2)


class AccountGuardTest(unittest.TestCase):
    """默认用专用只读账号；admin 必须显式放行。"""

    def test_default_account_is_readonly_account(self):
        self.assertEqual(shadow_daily.DEFAULT_ACCOUNT, "s1_shadow_ro")

    def test_main_refuses_admin_account_without_explicit_flag(self):
        cwd = os.getcwd()
        try:
            code = shadow_daily.main(["--username", "admin"])
        finally:
            os.chdir(cwd)
        self.assertEqual(code, 2)

    def test_main_requires_readonly_password_env(self):
        cwd = os.getcwd()
        saved = os.environ.pop("WMS_SHADOW_RO_PASSWORD", None)
        try:
            code = shadow_daily.main([])
        finally:
            os.chdir(cwd)
            if saved is not None:
                os.environ["WMS_SHADOW_RO_PASSWORD"] = saved
        self.assertEqual(code, 2)

    def test_redis_key_is_scoped_to_account(self):
        """Redis 校验键必须带账号名，避免覆写 admin:token。"""
        self.assertTrue(shadow_daily.register_in_redis.__doc__.strip())
        source = Path(TOOL).read_text(encoding="utf-8")
        self.assertIn('key = f"{username}:token"', source)
        self.assertIn('DEFAULT_ACCOUNT = "s1_shadow_ro"', source)


class DsnTest(unittest.TestCase):
    """快照连续性校验必须拿到 PG 连接串，否则当日观测一律不可用。"""

    def setUp(self):
        self.saved = os.environ.pop("WMS_AGENT_DB_URL", None)

    def tearDown(self):
        if self.saved is not None:
            os.environ["WMS_AGENT_DB_URL"] = self.saved

    def test_explicit_wins(self):
        os.environ["WMS_AGENT_DB_URL"] = "postgresql://env@127.0.0.1:5432/envdb"
        self.assertEqual(shadow_daily.resolve_dsn("postgresql://cli@h:1/db"), "postgresql://cli@h:1/db")

    def test_env_used_when_cli_missing(self):
        os.environ["WMS_AGENT_DB_URL"] = "postgresql://env@127.0.0.1:5432/envdb"
        self.assertEqual(shadow_daily.resolve_dsn(None), "postgresql://env@127.0.0.1:5432/envdb")

    def test_default_when_nothing_given(self):
        self.assertEqual(shadow_daily.resolve_dsn("  "), shadow_daily.DEFAULT_DSN)
        self.assertIn("ragent", shadow_daily.DEFAULT_DSN)

    def test_password_is_masked_in_logs(self):
        masked = shadow_daily._mask("postgresql://postgres:secret@127.0.0.1:5432/ragent")
        self.assertNotIn("secret", masked)
        self.assertIn("127.0.0.1:5432/ragent", masked)


if __name__ == "__main__":
    unittest.main()
