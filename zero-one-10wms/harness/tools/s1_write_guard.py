"""S1 写端点的硬鉴权护栏（F-085）。

背景：`@S1HardAuthorize` 是注解，不是拦截器本身。它生效需要两件事同时成立——
① 方法（或类）上有这个注解；② 该模块的 Spring 上下文里装配了 ``S1HardAuthorizeAspect``。
F-058 就是踩了第二条：j2 的 ``@ComponentScan`` 漏了 ``com.zeroone.star.project.s1.authorize``，
注解在代码里、切面没进容器，编译和启动都不报错。

本工具把第一条做成可执行检查：扫描 ``wms-java`` 下所有 S1 写端点（POST/PUT/DELETE/PATCH），
要求方法上方的注解块里出现 ``@S1HardAuthorize``。第二条只做「事实清单」输出——
j6/j7 走的是 wms-common 的 ``ComponentInit``（它扫 ``com.zeroone.star.project.s1``），
静态判断装配关系容易误报，所以只报告不判定。

用法：
    python harness/tools/s1_write_guard.py                 # 默认扫仓库 wms-java
    python harness/tools/s1_write_guard.py --list           # 打印全部写端点清单
    python harness/tools/s1_write_guard.py --json

退出码：0 全部带注解 / 1 有端点缺注解 / 2 一个端点都没扫到（路径错了要当失败）/ 3 根目录不存在。
"""

from __future__ import annotations

import argparse
import json
import re
import sys
from dataclasses import dataclass
from pathlib import Path
from typing import Iterable, Sequence

EXIT_OK = 0
EXIT_VIOLATION = 1
EXIT_NO_ENDPOINTS = 2
EXIT_NO_ROOT = 3

DEFAULT_ROOT = Path(__file__).resolve().parents[2] / "wms-java"
GUARD_ANNOTATION = "@S1HardAuthorize"
MAPPING_RE = re.compile(r"^(\s*)@(Post|Put|Delete|Patch)Mapping\b(.*)$")


@dataclass(frozen=True)
class Endpoint:
    path: str
    line: int
    http: str
    mapping: str
    guarded: bool

    def label(self) -> str:
        return "%s:%d %s %s" % (self.path, self.line, self.http, self.mapping)


def annotation_block(lines: Sequence[str], index: int) -> str:
    """收集 mapping 行上方与下方紧邻的注解行（跳过 javadoc、空行）。"""

    collected = [lines[index].strip()]
    cursor = index - 1
    in_javadoc = False
    while cursor >= 0:
        stripped = lines[cursor].strip()
        if stripped.startswith("*/"):
            in_javadoc = True
        elif stripped.startswith("/*") or stripped.endswith("/*"):
            in_javadoc = False
            cursor -= 1
            continue
        elif in_javadoc or stripped.startswith("*") or stripped == "":
            cursor -= 1
            continue
        elif stripped.startswith("@"):
            collected.append(stripped)
            cursor -= 1
            continue
        else:
            break
        cursor -= 1

    cursor = index + 1
    while cursor < len(lines):
        stripped = lines[cursor].strip()
        if stripped.startswith("@"):
            collected.append(stripped)
        elif stripped and not (stripped.startswith("/") or stripped.startswith("*")):
            break
        cursor += 1
    return " ".join(collected)


def scan_source(path: Path, text: str, *, relative_to: Path | None = None) -> list[Endpoint]:
    lines = text.splitlines()
    name = str(path.relative_to(relative_to)) if relative_to else str(path)
    endpoints: list[Endpoint] = []
    for index, line in enumerate(lines):
        match = MAPPING_RE.match(line)
        if not match:
            continue
        block = annotation_block(lines, index)
        endpoints.append(
            Endpoint(
                path=name,
                line=index + 1,
                http=match.group(2).upper(),
                mapping=match.group(3).strip()[:80],
                guarded=GUARD_ANNOTATION in block,
            )
        )
    return endpoints


def iter_s1_sources(root: Path) -> Iterable[Path]:
    for path in sorted(root.rglob("*.java")):
        if "/s1/" in path.as_posix() or "s1" in path.name.lower():
            yield path
            continue
        try:
            text = path.read_text(encoding="utf-8", errors="replace")
        except OSError:
            continue
        # 有些 S1 写端点住在业务 controller 里（如 LoadCheckController 的复核/批量复核），
        # 目录不在 s1 包下、文件名也不含 s1，但确实挂 @S1HardAuthorize，必须一起纳入。
        if GUARD_ANNOTATION in text:
            yield path


def scan_tree(root: Path) -> list[Endpoint]:
    endpoints: list[Endpoint] = []
    for path in iter_s1_sources(root):
        try:
            text = path.read_text(encoding="utf-8", errors="replace")
        except OSError:
            continue
        if "(Post|" in text:  # 防御：误把工具自身当源码
            continue
        endpoints.extend(scan_source(path, text, relative_to=root))
    return endpoints


def violations(endpoints: Sequence[Endpoint]) -> list[Endpoint]:
    return [endpoint for endpoint in endpoints if not endpoint.guarded]


def render(endpoints: Sequence[Endpoint], guarded_files: Sequence[str] = ()) -> str:
    bad = violations(endpoints)
    lines = [
        "S1 写端点：%d 个，带 @S1HardAuthorize 的 %d 个"
        % (len(endpoints), len(endpoints) - len(bad)),
    ]
    for endpoint in bad:
        lines.append("  [缺注解] " + endpoint.label())
    if guarded_files:
        lines.append("  说明：以下模块靠 wms-common 的 ComponentInit 装配切面（静态不判定）")
        for name in guarded_files:
            lines.append("    - " + name)
    lines.append("结论: " + ("OK" if not bad else "有 %d 个端点缺注解" % len(bad)))
    return "\n".join(lines)


def exit_code(endpoints: Sequence[Endpoint]) -> int:
    if not endpoints:
        return EXIT_NO_ENDPOINTS
    return EXIT_OK if not violations(endpoints) else EXIT_VIOLATION


def module_applications(root: Path) -> list[str]:
    """列出含有 S1 源码、且没有显式 @ComponentScan 到 s1 包的启动类（只作事实输出）。"""

    modules = {path.relative_to(root).parts[0] for path in iter_s1_sources(root)}
    notes: list[str] = []
    for path in sorted(root.rglob("*Application.java")):
        relative = path.relative_to(root).as_posix()
        if relative.split("/")[0] not in modules:
            continue
        text = path.read_text(encoding="utf-8", errors="replace")
        if "@ComponentScan" not in text:
            notes.append(relative + "（无 @ComponentScan，依赖 wms-common ComponentInit）")
        elif "project.s1" not in text:
            notes.append(relative + "（有 @ComponentScan 但未含 project.s1）")
    return notes


def main(argv: Sequence[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="S1 写端点硬鉴权护栏（只读）")
    parser.add_argument("--root", default=str(DEFAULT_ROOT))
    parser.add_argument("--list", action="store_true")
    parser.add_argument("--json", action="store_true")
    args = parser.parse_args(argv)

    root = Path(args.root)
    if not root.is_dir():
        print("找不到 Java 源码根目录：" + str(root))
        return EXIT_NO_ROOT

    endpoints = scan_tree(root)
    notes = module_applications(root)

    if args.json:
        print(
            json.dumps(
                {
                    "total": len(endpoints),
                    "violations": [
                        {"file": item.path, "line": item.line, "http": item.http}
                        for item in violations(endpoints)
                    ],
                    "endpoints": [
                        {
                            "file": item.path,
                            "line": item.line,
                            "http": item.http,
                            "guarded": item.guarded,
                        }
                        for item in endpoints
                    ],
                    "scanNotes": list(notes),
                },
                ensure_ascii=False,
                indent=2,
            )
        )
    else:
        if args.list:
            for endpoint in endpoints:
                print(("  OK   " if endpoint.guarded else "  MISS ") + endpoint.label())
            print()
        print(render(endpoints, notes))
    return exit_code(endpoints)


if __name__ == "__main__":
    sys.exit(main())
