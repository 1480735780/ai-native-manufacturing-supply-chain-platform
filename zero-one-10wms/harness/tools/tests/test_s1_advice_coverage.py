"""s1_advice_coverage 的用例：用临时目录铺 Java 片段验证判定，再对真实仓库跑一次。"""

from __future__ import annotations

import importlib.util
import sys
import tempfile
import textwrap
import unittest
from pathlib import Path

MODULE_PATH = Path(__file__).resolve().parents[1] / "s1_advice_coverage.py"
_spec = importlib.util.spec_from_file_location("s1_advice_coverage", MODULE_PATH)
coverage = importlib.util.module_from_spec(_spec)
sys.modules["s1_advice_coverage"] = coverage
_spec.loader.exec_module(coverage)

REPO_ROOT = Path(__file__).resolve().parents[3]


def write_java(root: Path, rel: str, body: str) -> Path:
    path = root / rel
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(textwrap.dedent(body), encoding="utf-8")
    return path


class S1AdviceCoverageTest(unittest.TestCase):
    def setUp(self) -> None:
        self._tmp = tempfile.TemporaryDirectory()
        self.root = Path(self._tmp.name)

    def tearDown(self) -> None:
        self._tmp.cleanup()

    def _write_controller(self, name: str, *, module: str = "m1") -> None:
        write_java(
            self.root,
            f"{module}/src/main/java/com/x/{module.lower()}/s1/controller/{name}.java",
            f"""
            package com.x.m1.s1.controller;

            @RestController
            @RequestMapping("/s1/x")
            public class {name} {{
            }}
            """,
        )

    def _write_advice(self, name: str, refs: list[str] | None, *, module: str = "m1") -> None:
        if refs is None:
            annotation = "@RestControllerAdvice"
        elif len(refs) == 1:
            annotation = f"@RestControllerAdvice(assignableTypes = {refs[0]}.class)"
        else:
            joined = ", ".join(f"{r}.class" for r in refs)
            annotation = f"@RestControllerAdvice(assignableTypes = {{{joined}}})"
        write_java(
            self.root,
            f"{module}/src/main/java/com/x/{module.lower()}/s1/{name}.java",
            f"""
            package com.x.m1.s1;

            {annotation}
            public class {name} {{
            }}
            """,
        )

    def test_controller_with_advice_is_covered(self) -> None:
        self._write_controller("S1FooController")
        self._write_advice("S1FooAdvice", ["S1FooController"])

        result = coverage.evaluate(self.root)

        self.assertEqual(["S1FooController"], result.controllers)
        self.assertEqual([], result.missing)
        self.assertTrue(result.ok)

    def test_controller_without_advice_is_missing(self) -> None:
        self._write_controller("S1FooController")

        result = coverage.evaluate(self.root)

        self.assertEqual(["S1FooController"], result.missing)
        self.assertFalse(result.ok)

    def test_single_class_assignable_form_is_covered(self) -> None:
        self._write_controller("S1BarController")
        self._write_advice("S1BarAdvice", ["S1BarController"])

        result = coverage.evaluate(self.root)

        self.assertEqual([], result.missing)
        self.assertEqual("S1BarAdvice", result.covered["S1BarController"])

    def test_advice_annotation_is_not_mistaken_for_controller(self) -> None:
        self._write_advice("S1FooAdvice", ["S1FooController"])

        result = coverage.evaluate(self.root)

        self.assertEqual([], result.controllers)

    def test_test_sources_are_ignored(self) -> None:
        write_java(
            self.root,
            "m1/src/test/java/com/x/m1/s1/FakeController.java",
            """
            @RestController
            @RequestMapping("/s1/fake")
            public class FakeController {
            }
            """,
        )

        result = coverage.evaluate(self.root)

        self.assertEqual([], result.controllers)

    def test_controller_without_request_mapping_is_ignored(self) -> None:
        write_java(
            self.root,
            "m1/src/main/java/com/x/m1/s1/NotAController.java",
            """
            @RestController
            public class NotAController {
            }
            """,
        )

        result = coverage.evaluate(self.root)

        self.assertEqual([], result.controllers)

    def test_global_advice_is_reported_but_does_not_count_as_coverage(self) -> None:
        self._write_controller("S1FooController")
        self._write_advice("GlobalExceptionHandler", None)

        result = coverage.evaluate(self.root)

        self.assertEqual(["S1FooController"], result.missing)
        self.assertEqual(1, len(result.global_advices))
        self.assertIn("GlobalExceptionHandler", result.global_advices[0])

    def test_comments_do_not_create_coverage(self) -> None:
        self._write_controller("S1FooController")
        write_java(
            self.root,
            "m1/src/main/java/com/x/m1/s1/S1FooAdvice.java",
            """
            package com.x.m1.s1;

            // @RestControllerAdvice(assignableTypes = {S1FooController.class})
            public class S1FooAdvice {
            }
            """,
        )

        result = coverage.evaluate(self.root)

        self.assertEqual(["S1FooController"], result.missing)

    def test_exit_code_is_zero_unless_strict(self) -> None:
        self._write_controller("S1FooController")
        result = coverage.evaluate(self.root)

        self.assertEqual(0, coverage.exit_code(result, self.root, strict=False))
        self.assertEqual(1, coverage.exit_code(result, self.root, strict=True))

    def test_exit_code_for_missing_root(self) -> None:
        result = coverage.evaluate(self.root)
        self.assertEqual(2, coverage.exit_code(result, self.root / "nope", strict=True))

    def test_repository_has_no_uncovered_s1_controller(self) -> None:
        """真实仓库：每个 S1 控制器都要有专属 advice（F-089 的出口条件）。"""
        java_root = REPO_ROOT / "wms-java"
        self.assertTrue(java_root.is_dir(), f"找不到 {java_root}")

        result = coverage.evaluate(java_root)

        self.assertGreaterEqual(len(result.controllers), 10, "控制器数量异常，先看扫描规则")
        self.assertEqual([], result.missing, f"未覆盖：{result.missing}")
        self.assertEqual(0, coverage.exit_code(result, java_root, strict=True))


if __name__ == "__main__":
    unittest.main()
