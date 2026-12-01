"""`harness/tools/s1_config_parity.py` 的单元测试。

用 importlib 直接载入脚本（仓库里的工具不是包，避免为测试加 `__init__.py`）。
最后一例跑真实仓库文件：它同时是"当前状态没漂移"的回归断言。
"""

from __future__ import annotations

import importlib.util
import sys
import tempfile
import unittest
from pathlib import Path

TOOL_PATH = Path(__file__).resolve().parents[1] / "s1_config_parity.py"
SPEC = importlib.util.spec_from_file_location("s1_config_parity", TOOL_PATH)
assert SPEC and SPEC.loader
tool = importlib.util.module_from_spec(SPEC)
# Python 3.14 的 dataclasses 在解析注解时会回查 sys.modules[cls.__module__]；
# 手工载入的模块必须先登记，否则 `@dataclass` 直接抛 AttributeError。
sys.modules["s1_config_parity"] = tool
SPEC.loader.exec_module(tool)

REPO_ROOT = Path(__file__).resolve().parents[3]


def write(path: Path, text: str) -> Path:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(text, encoding="utf-8")
    return path


class CamelToKebabTest(unittest.TestCase):
    def test_lowercase_field_is_unchanged(self) -> None:
        self.assertEqual("enabled", tool.camel_to_kebab("enabled"))

    def test_camel_case_gets_dashes(self) -> None:
        self.assertEqual("fail-open", tool.camel_to_kebab("failOpen"))
        self.assertEqual("max-unit-price", tool.camel_to_kebab("maxUnitPrice"))
        self.assertEqual("interval-ms", tool.camel_to_kebab("intervalMs"))


class ExtractBindingsTest(unittest.TestCase):
    def setUp(self) -> None:
        self.tmp = tempfile.TemporaryDirectory()
        self.root = Path(self.tmp.name)

    def tearDown(self) -> None:
        self.tmp.cleanup()

    def test_configuration_properties_fields_are_expanded(self) -> None:
        write(
            self.root / "a" / "Demo.java",
            '''
package a;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "s1.ledger")
public class DemoProps {
    private boolean enabled = false;
    private int maxOptimisticRetries = 3;
}
''',
        )
        keys = sorted(binding.key for binding in tool.extract_bindings(self.root))

        self.assertEqual(["s1.ledger.enabled", "s1.ledger.max-optimistic-retries"], keys)

    def test_placeholders_from_value_and_scheduled_are_collected(self) -> None:
        write(
            self.root / "b" / "Worker.java",
            '''
package b;

@Component
public class Worker {
    @Value("${s1.service-token.token-use:agent_service}")
    private String tokenUse;

    @Scheduled(cron = "${s1.reconcile.cron:0 5 * * * ?}")
    public void tick() { }
}
''',
        )
        keys = sorted(binding.key for binding in tool.extract_bindings(self.root))

        self.assertEqual(["s1.reconcile.cron", "s1.service-token.token-use"], keys)

    def test_other_prefixes_are_ignored(self) -> None:
        write(
            self.root / "c" / "Other.java",
            '''
package c;

@ConfigurationProperties(prefix = "agent.service")
public class OtherProps {
    private String url;
}
''',
        )
        write(
            self.root / "c" / "Third.java",
            '''
package c;

@ConfigurationProperties(prefix = "s1x.thing")
public class ThirdProps {
    private String url;
}
''',
        )

        self.assertEqual([], tool.extract_bindings(self.root))

    def test_target_directory_is_skipped(self) -> None:
        write(
            self.root / "target" / "Generated.java",
            '''
package g;

@ConfigurationProperties(prefix = "s1.ghost")
public class Generated {
    private String thing;
}
''',
        )

        self.assertEqual([], tool.extract_bindings(self.root))


class ParseYamlPathsTest(unittest.TestCase):
    YAML = """
sp:
  agent: 11200
s1:
  event:
    enabled: true
    warehouse: W01
  notice:
    worker:
      batch-size: 20
  m3:
    write-enabled: false
"""

    def test_nested_scalars_become_dotted_paths(self) -> None:
        paths = tool.parse_yaml_paths(self.YAML)

        self.assertEqual(
            {
                "s1.event.enabled",
                "s1.event.warehouse",
                "s1.notice.worker.batch-size",
                "s1.m3.write-enabled",
            },
            paths,
        )

    def test_other_root_keys_are_ignored(self) -> None:
        self.assertNotIn("sp.agent", tool.parse_yaml_paths(self.YAML))

    def test_comments_and_blank_lines_are_skipped(self) -> None:
        yaml_text = """
s1:
  # this is a comment
  ledger:
    enabled: false

  # trailing comment
"""
        self.assertEqual({"s1.ledger.enabled"}, tool.parse_yaml_paths(yaml_text))


class EvaluateTest(unittest.TestCase):
    def setUp(self) -> None:
        self.tmp = tempfile.TemporaryDirectory()
        self.root = Path(self.tmp.name) / "java"
        self.yaml_path = Path(self.tmp.name) / "system.yaml"
        write(
            self.root / "a" / "Props.java",
            '''
package a;

@ConfigurationProperties(prefix = "s1.ledger")
public class Props {
    private boolean enabled = false;
    private String warehouse = "W01";
}
''',
        )

    def tearDown(self) -> None:
        self.tmp.cleanup()

    def evaluate(self, yaml_text: str):
        write(self.yaml_path, yaml_text)
        return tool.evaluate(self.root, self.yaml_path)

    def test_missing_keys_are_reported(self) -> None:
        missing, extra, others = self.evaluate("s1:\n  ledger:\n    enabled: false\n")

        self.assertEqual(["s1.ledger.warehouse"], [item.key for item in missing])
        self.assertEqual([], extra)
        self.assertEqual([], others)

    def test_extra_keys_are_reported(self) -> None:
        missing, extra, others = self.evaluate(
            "s1:\n  ledger:\n    enabled: false\n    warehouse: W01\n    ghost: 1\n"
        )

        self.assertEqual([], missing)
        self.assertEqual(["s1.ledger.ghost"], [item.key for item in extra])

    def test_clean_parity_passes(self) -> None:
        missing, extra, others = self.evaluate(
            "s1:\n  ledger:\n    enabled: false\n    warehouse: W01\n"
        )

        self.assertEqual([], missing)
        self.assertEqual([], extra)
        self.assertEqual(0, tool.exit_code(missing, extra, others))

    def test_non_ascii_is_flagged(self) -> None:
        missing, extra, others = self.evaluate(
            "s1:\n  ledger:\n    enabled: false\n    warehouse: W01\n# 中文注释\n"
        )

        self.assertEqual(["NON_ASCII"], [item.status for item in others])
        self.assertEqual(3, tool.exit_code(missing, extra, others))

    def test_exit_code_precedence(self) -> None:
        missing = [tool.Check(tool.STATUS_MISSING, "s1.x", "d")]
        extra = [tool.Check(tool.STATUS_EXTRA, "s1.y", "d")]
        others = [tool.Check("NON_ASCII", "f", "d")]

        self.assertEqual(0, tool.exit_code([], [], []))
        self.assertEqual(2, tool.exit_code([], extra, []))
        self.assertEqual(1, tool.exit_code(missing, extra, []))
        self.assertEqual(3, tool.exit_code(missing, extra, others))


class RepositoryStateTest(unittest.TestCase):
    """真实仓库的当前状态：配置块与代码绑定必须完全对齐，且文件保持 ASCII。"""

    def test_repository_config_matches_code(self) -> None:
        java_root = REPO_ROOT / "wms-java"
        yaml_path = REPO_ROOT / "nacos-config" / "system.yaml"
        self.assertTrue(java_root.is_dir(), java_root)
        self.assertTrue(yaml_path.is_file(), yaml_path)

        missing, extra, others = tool.evaluate(java_root, yaml_path)

        self.assertEqual([], [item.key for item in missing], "代码里的 s1 开关没有登记到样例配置")
        self.assertEqual([], [item.key for item in extra], "样例配置里有代码不再读取的 s1 键")
        self.assertEqual([], [item.status for item in others], "system.yaml 必须是 ASCII-only")


if __name__ == "__main__":  # pragma: no cover
    unittest.main()
