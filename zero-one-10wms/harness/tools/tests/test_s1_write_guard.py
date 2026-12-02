import importlib.util
import sys
import tempfile
from pathlib import Path

import pytest

REPO_ROOT = Path(__file__).resolve().parents[3]
MODULE_PATH = REPO_ROOT / "harness" / "tools" / "s1_write_guard.py"


def _load():
    spec = importlib.util.spec_from_file_location("s1_write_guard", MODULE_PATH)
    module = importlib.util.module_from_spec(spec)
    sys.modules["s1_write_guard"] = module
    spec.loader.exec_module(module)
    return module


guard = _load()


GUARDED_BELOW = """
@RestController
public class S1DemoController {
    @PostMapping("run")
    @ApiOperation("执行")
    @S1HardAuthorize(roles = {"s1_sup"}, desc = "执行对账")
    public JsonVO<String> run() { return null; }
}
"""

GUARDED_ABOVE = """
@RestController
public class S1DemoController {
    @S1HardAuthorize(roles = {"s1_sup"})
    @PostMapping("run")
    public JsonVO<String> run() { return null; }
}
"""

MISSING = """
@RestController
public class S1DemoController {
    @PostMapping("run")
    @ApiOperation("执行")
    public JsonVO<String> run() { return null; }
}
"""

ONLY_GET = """
@RestController
public class S1DemoController {
    @GetMapping("status")
    @ResourcePermission(roles = {"s1_sup"})
    public JsonVO<String> status() { return null; }
}
"""

JAVADOC_BETWEEN = """
@RestController
public class S1DemoController {
    @PostMapping("run")
    /**
     * 说明
     */
    @S1HardAuthorize(roles = {"s1_sup"})
    public JsonVO<String> run() { return null; }
}
"""

TWO_ENDPOINTS = """
@RestController
public class S1DemoController {
    @PostMapping("a")
    @S1HardAuthorize(roles = {"s1_sup"})
    public String a() { return null; }

    @DeleteMapping("b")
    public String b() { return null; }
}
"""


def test_annotation_below_mapping_is_detected():
    endpoints = guard.scan_source(Path("/x/s1/A.java"), GUARDED_BELOW, relative_to=Path("/x"))

    assert len(endpoints) == 1
    assert endpoints[0].guarded is True
    assert endpoints[0].http == "POST"


def test_annotation_above_mapping_is_detected():
    endpoints = guard.scan_source(Path("/x/s1/A.java"), GUARDED_ABOVE, relative_to=Path("/x"))

    assert [item.guarded for item in endpoints] == [True]


def test_missing_annotation_is_a_violation():
    endpoints = guard.scan_source(Path("/x/s1/A.java"), MISSING, relative_to=Path("/x"))

    assert len(endpoints) == 1
    assert endpoints[0].guarded is False
    assert [item.http for item in guard.violations(endpoints)] == ["POST"]
    assert guard.exit_code(endpoints) == guard.EXIT_VIOLATION


def test_read_only_endpoints_are_not_counted():
    endpoints = guard.scan_source(Path("/x/s1/A.java"), ONLY_GET, relative_to=Path("/x"))

    assert endpoints == []
    assert guard.exit_code(endpoints) == guard.EXIT_NO_ENDPOINTS


def test_javadoc_between_mapping_and_annotation_does_not_break_detection():
    endpoints = guard.scan_source(Path("/x/s1/A.java"), JAVADOC_BETWEEN, relative_to=Path("/x"))

    assert endpoints[0].guarded is True


def test_two_endpoints_are_reported_separately():
    endpoints = guard.scan_source(Path("/x/s1/A.java"), TWO_ENDPOINTS, relative_to=Path("/x"))

    assert [(item.http, item.guarded) for item in endpoints] == [("POST", True), ("DELETE", False)]
    assert len(guard.violations(endpoints)) == 1


def test_render_mentions_count_and_missing_endpoint():
    endpoints = guard.scan_source(Path("/x/s1/A.java"), TWO_ENDPOINTS, relative_to=Path("/x"))

    text = guard.render(endpoints)

    assert "S1 写端点：2 个" in text
    assert "[缺注解]" in text
    assert text.rstrip().endswith("结论: 1 个端点缺注解")


def test_render_lists_component_scan_notes():
    endpoints = guard.scan_source(Path("/x/s1/A.java"), GUARDED_BELOW, relative_to=Path("/x"))

    text = guard.render(endpoints, ["wms-j2-msgmw ← wms-j2-msgmw/.../MsgmwApplication.java"])

    assert "切面装配依据" in text
    assert "wms-j2-msgmw" in text


def test_scan_tree_ignores_non_s1_sources():
    with tempfile.TemporaryDirectory() as raw:
        root = Path(raw)
        (root / "controller").mkdir()
        (root / "controller" / "S1DemoController.java").write_text(GUARDED_BELOW, encoding="utf-8")
        (root / "controller" / "OtherController.java").write_text(MISSING, encoding="utf-8")

        endpoints = guard.scan_tree(root)

    assert len(endpoints) == 1
    assert endpoints[0].guarded is True


def test_real_repository_has_no_unguarded_s1_write_endpoint():
    root = REPO_ROOT / "wms-java"
    if not root.is_dir():
        pytest.skip("wms-java 不在预期位置")

    endpoints = guard.scan_tree(root)

    assert len(endpoints) >= 15, "S1 写端点数量异常，检查扫描路径"
    assert guard.violations(endpoints) == []
    assert guard.exit_code(endpoints) == guard.EXIT_OK

ASSEMBLY_OK = """
@Configuration
@ComponentScan({"com.zeroone.star.project.components.user",
        "com.zeroone.star.project.s1"})
public class ComponentInit { }
"""

PLAIN_APP = """
@SpringBootApplication
public class DemoApplication { }
"""

ASSEMBLY_ONLY_COMPONENTS = """
@Configuration
@ComponentScan({"com.zeroone.star.project.components.fastdfs"})
public class ComponentInit { }
"""


def _module_tree(raw, files):
    root = Path(raw)
    for relative, text in files.items():
        path = root / relative
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(text, encoding="utf-8")
    return root


def test_scanned_packages_handles_multiline_component_scan():
    assert guard.scanned_packages(ASSEMBLY_OK) == [
        "com.zeroone.star.project.components.user",
        "com.zeroone.star.project.s1",
    ]


def test_covers_s1_matches_prefix_and_rejects_lookalike():
    assert guard.covers_s1(["com.zeroone.star.project.s1"]) is True
    assert guard.covers_s1(["com.zeroone.star.project.s1.authorize"]) is True
    assert guard.covers_s1(["com.zeroone.star.project.s10"]) is False
    assert guard.covers_s1(["com.zeroone.star.project.components.user"]) is False


def test_assembly_report_marks_covered_module_with_its_evidence():
    with tempfile.TemporaryDirectory() as raw:
        root = _module_tree(
            raw,
            {
                "m1/src/main/java/a/s1/controller/S1DemoController.java": GUARDED_BELOW,
                "m1/src/main/java/a/config/ComponentInit.java": ASSEMBLY_OK,
                "m1/src/main/java/a/DemoApplication.java": PLAIN_APP,
            },
        )
        covered, gaps = guard.assembly_report(root)

    assert gaps == []
    assert covered == [
        "m1 ← m1/src/main/java/a/config/ComponentInit.java",
    ]


def test_assembly_report_flags_module_that_never_scans_s1():
    with tempfile.TemporaryDirectory() as raw:
        root = _module_tree(
            raw,
            {
                "m1/src/main/java/a/s1/controller/S1DemoController.java": GUARDED_BELOW,
                "m1/src/main/java/a/config/ComponentInit.java": ASSEMBLY_ONLY_COMPONENTS,
                "m1/src/main/java/a/DemoApplication.java": PLAIN_APP,
            },
        )
        covered, gaps = guard.assembly_report(root)

    assert covered == []
    assert len(gaps) == 1
    assert gaps[0].startswith("m1（ComponentInit/Application 都没扫")


def test_application_scan_counts_as_evidence_too():
    application = """
@SpringBootApplication
@ComponentScan(basePackages = {"com.zeroone.star.project.s1.authorize", "com.zeroone.star.msgmw"})
public class DemoApplication { }
"""
    with tempfile.TemporaryDirectory() as raw:
        root = _module_tree(
            raw,
            {
                "m1/src/main/java/a/s1/controller/S1DemoController.java": GUARDED_BELOW,
                "m1/src/main/java/a/DemoApplication.java": application,
            },
        )
        covered, gaps = guard.assembly_report(root)

    assert gaps == []
    assert "DemoApplication.java" in covered[0]


def test_render_and_exit_code_count_assembly_gaps_as_failure():
    with tempfile.TemporaryDirectory() as raw:
        root = _module_tree(
            raw,
            {
                "m1/src/main/java/a/s1/controller/S1DemoController.java": GUARDED_BELOW,
                "m1/src/main/java/a/config/ComponentInit.java": ASSEMBLY_ONLY_COMPONENTS,
                "m1/src/main/java/a/DemoApplication.java": PLAIN_APP,
            },
        )
        endpoints, covered, gaps = guard.evaluate(root)

    text = guard.render(endpoints, covered, gaps)

    assert "[切面未装配]" in text
    assert "1 个模块的切面没有扫描依据" in text
    assert guard.exit_code(endpoints, gaps) == guard.EXIT_VIOLATION


def test_real_repository_assembly_has_no_gap():
    root = REPO_ROOT / "wms-java"
    if not root.is_dir():
        pytest.skip("wms-java 不在预期位置")

    endpoints, covered, gaps = guard.evaluate(root)

    assert len(covered) >= 2, "应至少覆盖 j6/j7 两个模块"
    assert gaps == []
    assert guard.exit_code(endpoints, gaps) == guard.EXIT_OK