"""`harness/tools/s1_gates.py` 的单元测试。

这个脚本是三条门禁的总入口，最值钱的性质有两条：

1. **必过项失败必须失败**——否则它比没有门禁更坏（让人以为自己被保护着）；
2. **只报告项失败不能阻断**——渠道映射缺表、影子窗口缺天都是"当前注定如此"，
   卡在提交门禁里只会逼人绕过门禁。

所以用例围绕这两条写，另外覆盖「脚本自己崩了不算通过」这条边界。
真实子进程只在一处使用（`--only config --json`），因为它是纯静态检查、很快。
"""

from __future__ import annotations

import importlib.util
import io
import json
import sys
import unittest
from contextlib import redirect_stdout
from pathlib import Path
from unittest import mock

TOOL_PATH = Path(__file__).resolve().parents[1] / "s1_gates.py"
SPEC = importlib.util.spec_from_file_location("s1_gates", TOOL_PATH)
assert SPEC and SPEC.loader
tool = importlib.util.module_from_spec(SPEC)
sys.modules["s1_gates"] = tool
SPEC.loader.exec_module(tool)

REPO_ROOT = Path(__file__).resolve().parents[3]


def gate_of(gate_id: str) -> "tool.Gate":
    for gate in tool.GATES:
        if gate.gate_id == gate_id:
            return gate
    raise AssertionError(f"没有这条门禁：{gate_id}")


def fake_runner(code: int, stdout: str = "", stderr: str = ""):
    def run(command):
        return code, stdout, stderr

    return run


class ParseOutputTest(unittest.TestCase):
    def test_pretty_printed_json_is_parsed(self) -> None:
        """门禁脚本的 --json 是 indent=2 的多行输出，首版按行解析必然失败。"""
        text = '{\n  "exit_code": 0,\n  "missing": []\n}\n'
        self.assertEqual(tool.parse_output(text), {"exit_code": 0, "missing": []})

    def test_single_line_json_is_parsed(self) -> None:
        self.assertEqual(tool.parse_output('{"verdict": "PASS"}'), {"verdict": "PASS"})

    def test_noise_before_json_is_tolerated(self) -> None:
        text = '编码警告: something\n{"verdict": "OK", "exit_code": 0}\n'
        self.assertEqual(tool.parse_output(text)["verdict"], "OK")

    def test_non_json_returns_none(self) -> None:
        self.assertIsNone(tool.parse_output("彻底不是 JSON"))

    def test_empty_returns_none(self) -> None:
        self.assertIsNone(tool.parse_output(""))
        self.assertIsNone(tool.parse_output("   \n"))


class RunGateTest(unittest.TestCase):
    def test_success_is_pass(self) -> None:
        result = tool.run_gate(
            gate_of("config"),
            python_exe=("python",),
            runner=fake_runner(0, '{"exit_code": 0, "missing": [], "extra": [], "others": []}'),
        )
        self.assertEqual(result.status, tool.STATUS_PASS)
        self.assertIn("缺绑定 0 项", result.detail)

    def test_required_failure_is_fail(self) -> None:
        result = tool.run_gate(
            gate_of("config"),
            python_exe=("python",),
            runner=fake_runner(1, '{"exit_code": 1, "missing": [{"key": "s1.x"}], "extra": [], "others": []}'),
        )
        self.assertEqual(result.status, tool.STATUS_FAIL)
        self.assertTrue(result.blocks)

    def test_advisory_failure_is_warn_not_fail(self) -> None:
        result = tool.run_gate(
            gate_of("shadow"),
            python_exe=("python",),
            runner=fake_runner(
                1,
                '{"exitCode": 1, "verdict": "INCOMPLETE", "observedDates": ["2026-12-01"], '
                '"missingDates": ["2026-11-30"], "requiredDays": 7, "latestAgeDays": 1}',
            ),
        )
        self.assertEqual(result.status, tool.STATUS_WARN)
        self.assertFalse(result.blocks)
        self.assertIn("已观察 1/7 天", result.detail)

    def test_unknown_exit_code_is_crash(self) -> None:
        result = tool.run_gate(
            gate_of("config"),
            python_exe=("python",),
            runner=fake_runner(9, "", "Traceback: boom"),
        )
        self.assertEqual(result.status, tool.STATUS_CRASH)
        self.assertIn("boom", result.detail)

    def test_missing_json_is_crash(self) -> None:
        result = tool.run_gate(
            gate_of("config"),
            python_exe=("python",),
            runner=fake_runner(0, "只是日志，没有 JSON"),
        )
        self.assertEqual(result.status, tool.STATUS_CRASH)

    def test_oserror_is_crash(self) -> None:
        def boom(_command):
            raise OSError("解释器不存在")

        result = tool.run_gate(gate_of("config"), python_exe=("nope",), runner=boom)
        self.assertEqual(result.status, tool.STATUS_CRASH)
        self.assertIn("解释器不存在", result.detail)

    def test_missing_script_is_crash(self) -> None:
        gate = tool.Gate(
            gate_id="ghost",
            script="nothing_here.py",
            title="不存在的门禁",
            required=True,
            needs_db=False,
            known_exits=frozenset({0}),
            summary_key="exit_code",
        )
        result = tool.run_gate(gate, python_exe=("python",), runner=fake_runner(0, "{}"))
        self.assertEqual(result.status, tool.STATUS_CRASH)
        self.assertIn("脚本不存在", result.detail)


class ExitCodeTest(unittest.TestCase):
    def result(self, gate_id: str, status: str, code: int):
        return tool.GateResult(gate_of(gate_id), status, code, "")

    def test_all_pass(self) -> None:
        results = [self.result("config", tool.STATUS_PASS, 0), self.result("shadow", tool.STATUS_PASS, 0)]
        self.assertEqual(tool.exit_code(results, strict=False), 0)
        self.assertEqual(tool.verdict(results, strict=False), "PASS")

    def test_required_failure_blocks_even_without_strict(self) -> None:
        results = [self.result("config", tool.STATUS_FAIL, 1)]
        self.assertEqual(tool.exit_code(results, strict=False), 1)
        self.assertEqual(tool.verdict(results, strict=False), "FAIL")

    def test_advisory_warning_does_not_block_by_default(self) -> None:
        results = [self.result("config", tool.STATUS_PASS, 0), self.result("shadow", tool.STATUS_WARN, 1)]
        self.assertEqual(tool.exit_code(results, strict=False), 0)
        self.assertEqual(tool.verdict(results, strict=False), "PASS_WITH_WARNINGS")

    def test_strict_promotes_warning_to_failure(self) -> None:
        results = [self.result("config", tool.STATUS_PASS, 0), self.result("shadow", tool.STATUS_WARN, 1)]
        self.assertEqual(tool.exit_code(results, strict=True), 1)

    def test_crash_always_blocks(self) -> None:
        """跑不起来 ≠ 跑起来不达标，两者都不能算通过，哪怕它是只报告项。"""
        results = [self.result("shadow", tool.STATUS_CRASH, -1)]
        self.assertEqual(tool.exit_code(results, strict=False), 1)


class ChildEnvTest(unittest.TestCase):
    def test_forces_utf8_for_child_processes(self) -> None:
        """子进程若按 GBK 打中文，父进程解出来就是 \ufffd 甚至 UnicodeEncodeError。"""
        env = tool.child_env({"PATH": "/bin", "PYTHONIOENCODING": "gbk"})
        self.assertEqual(env["PYTHONIOENCODING"], "utf-8")
        self.assertEqual(env["PATH"], "/bin")

    def test_does_not_mutate_the_base_mapping(self) -> None:
        base = {"PATH": "/bin"}
        tool.child_env(base)
        self.assertEqual(base, {"PATH": "/bin"})


class SelectGatesTest(unittest.TestCase):
    def test_default_is_all(self) -> None:
        self.assertEqual([gate.gate_id for gate in tool.select_gates(None)], ["config", "channel", "shadow"])

    def test_subset(self) -> None:
        self.assertEqual([gate.gate_id for gate in tool.select_gates("config, shadow")], ["config", "shadow"])

    def test_unknown_raises(self) -> None:
        with self.assertRaises(SystemExit):
            tool.select_gates("config,nope")


class SummarizeTest(unittest.TestCase):
    def test_channel_counts_by_level(self) -> None:
        payload = {
            "verdict": "BLOCKED",
            "checks": [
                {"id": "a", "level": "PASS"},
                {"id": "b", "level": "BLOCKED"},
                {"id": "c", "level": "BLOCKED"},
            ],
        }
        detail = tool.SUMMARIZERS["channel"](payload)
        self.assertIn("BLOCKED 2", detail)
        self.assertIn("PASS 1", detail)

    def test_channel_blocked_without_checks_reports_reason(self) -> None:
        """前置失败时没有 checks，只有 reason；打印原因比打印空括号有用。"""
        payload = {"verdict": "BLOCKED", "checks": [], "reason": "pymysql 未安装"}
        detail = tool.SUMMARIZERS["channel"](payload)
        self.assertEqual(detail, "BLOCKED（pymysql 未安装）")

    def test_channel_blocked_carries_first_blocking_detail(self) -> None:
        """只报「BLOCKED 1」等于让人再跑一遍工具；把第一条非 PASS 的 detail 带出来。"""
        payload = {
            "verdict": "BLOCKED",
            "checks": [
                {"id": "table.s1_channel_mapping", "level": "BLOCKED",
                 "detail": "zo_wms.s1_channel_mapping 不存在，先执行迁移"},
                {"id": "mapping.loaded", "level": "BLOCKED", "detail": "无数据"},
            ],
        }
        detail = tool.SUMMARIZERS["channel"](payload)
        self.assertIn("table.s1_channel_mapping", detail)
        self.assertIn("不存在", detail)
        self.assertNotIn("BLOCKED 2", detail)

    def test_channel_pass_still_reports_counts(self) -> None:
        """PASS 时不该被 detail 顶掉，计数本身就是信息。"""
        payload = {
            "verdict": "PASS",
            "checks": [
                {"id": "a", "level": "PASS", "detail": "ok"},
                {"id": "b", "level": "PASS", "detail": "ok"},
            ],
        }
        detail = tool.SUMMARIZERS["channel"](payload)
        self.assertEqual(detail, "PASS（PASS 2）")

    def test_shadow_counts_days(self) -> None:
        payload = {
            "verdict": "INCOMPLETE",
            "observedDates": ["2026-11-30", "2026-12-01"],
            "missingDates": ["2026-11-25"],
            "requiredDays": 7,
            "latestAgeDays": 1,
        }
        detail = tool.SUMMARIZERS["shadow"](payload)
        self.assertIn("已观察 2/7 天", detail)
        self.assertIn("缺 1 天", detail)


class CliTest(unittest.TestCase):
    def test_only_config_passes_on_the_real_repository(self) -> None:
        buffer = io.StringIO()
        with redirect_stdout(buffer):
            code = tool.main(["--only", "config", "--json"])
        self.assertEqual(code, 0)
        payload = json.loads(buffer.getvalue().strip())
        self.assertEqual(payload["verdict"], "PASS")
        self.assertEqual(payload["gates"][0]["gate"], "config")

    def test_only_shadow_is_advisory(self) -> None:
        """影子窗口当前注定 INCOMPLETE，但默认只报告，不能因此判失败。"""
        buffer = io.StringIO()
        with redirect_stdout(buffer):
            code = tool.main(["--only", "shadow", "--json"])
        self.assertEqual(code, 0)
        payload = json.loads(buffer.getvalue().strip())
        self.assertEqual(payload["gates"][0]["status"], "WARN")

    def test_unknown_gate_exits_two(self) -> None:
        with redirect_stdout(io.StringIO()):
            code = tool.main(["--only", "nope"])
        self.assertEqual(code, 2)


if __name__ == "__main__":
    unittest.main()
