"""S1 写端点的硬鉴权护栏（F-085）。

背景：`@S1HardAuthorize` 是注解，不是拦截器本身。它生效需要两件事同时成立——
① 方法（或类）上有这个注解；② 该模块的 Spring 上下文里装配了 ``S1HardAuthorizeAspect``。
F-058 就是踩了第二条：j2 的 ``@ComponentScan`` 漏了 ``com.zeroone.star.project.s1.authorize``，
注解在代码里、切面没进容器，编译和启动都不报错。

本工具把两件事都做成可执行检查：
① 扫描 ``wms-java`` 下所有 S1 写端点（POST/PUT/DELETE/PATCH），要求注解块里出现
   ``@S1HardAuthorize``；
② 对含有 S1 源码的模块，要求它自己的 ``config/ComponentInit.java`` 或启动类的
   ``@ComponentScan`` 覆盖 ``com.zeroone.star.project.s1``（切面所在包），否则注解等于空转。

第 ② 条只认「静态可见的扫描声明」：本仓 13 个模块各有一份 ``config/ComponentInit.java``，
j6/j7 在里面扫 ``com.zeroone.star.project.s1``，j2 的 ComponentInit 只扫 components，
靠 ``MsgmwApplication`` 的 ``@ComponentScan`` 补上（F-058）。因此两条依据任一命中即算覆盖。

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


SCAN_PACKAGE = "com.zeroone.star.project.s1"
CONFIG_RE = re.compile(r"@ComponentScan\s*\((?:[^()]|\([^()]*\))*\)", re.S)
PACKAGE_RE = re.compile(r'"([\w.*]+)"')


def scanned_packages(text: str) -> list[str]:
    """取出所有 @ComponentScan(...) 里的包名（含多行写法）。"""

    packages: list[str] = []
    for block in CONFIG_RE.findall(text):
        packages.extend(PACKAGE_RE.findall(block))
    return packages


def covers_s1(packages: Sequence[str]) -> bool:
    """判断扫描范围是否覆盖切面所在的包（`project.s1` 及其子包）。"""

    for package in packages:
        if package == SCAN_PACKAGE or package.startswith(SCAN_PACKAGE + "."):
            return True
    return False


def module_of(path: Path, root: Path) -> str:
    return path.relative_to(root).parts[0]


def assembly_report(root: Path) -> tuple[list[str], list[str]]:
    """逐模块判断「切面会不会进容器」。

    返回 (covered, gaps)：covered 是「模块 → 依据」的可读行，gaps 是没找到扫描依据的模块。
    依据只有两种，都是静态可见的：模块自己的 `config/ComponentInit.java`，或启动类的 @ComponentScan。
    """

    modules = sorted({module_of(path, root) for path in iter_s1_sources(root)})
    covered: list[str] = []
    gaps: list[str] = []
    for module in modules:
        module_root = root / module
        applications = sorted(module_root.rglob("*Application.java"))
        if not applications:
            # 纯库模块（如 wms-common）：没有启动类，扫描范围由使用它的服务决定，不在这里判。
            continue
        sources = sorted(module_root.rglob("ComponentInit.java")) + applications
        hits: list[str] = []
        for path in sources:
            text = path.read_text(encoding="utf-8", errors="replace")
            if covers_s1(scanned_packages(text)):
                hits.append(path.relative_to(root).as_posix())
        if hits:
            covered.append(module + " ← " + ", ".join(hits))
        else:
            gaps.append(module + "（ComponentInit/Application 都没扫 " + SCAN_PACKAGE + "）")
    return covered, gaps


def render(
    endpoints: Sequence[Endpoint],
    covered: Sequence[str] = (),
    gaps: Sequence[str] = (),
) -> str:
    bad = violations(endpoints)
    lines = [
        "S1 写端点：%d 个，带 @S1HardAuthorize 的 %d 个"
        % (len(endpoints), len(endpoints) - len(bad)),
    ]
    for endpoint in bad:
        lines.append("  [缺注解] " + endpoint.label())
    if covered:
        lines.append("  切面装配依据（静态可见的 @ComponentScan）：")
        for line in covered:
            lines.append("    - " + line)
    for gap in gaps:
        lines.append("  [切面未装配] " + gap)
    problems = []
    if bad:
        problems.append("%d 个端点缺注解" % len(bad))
    if gaps:
        problems.append("%d 个模块的切面没有扫描依据" % len(gaps))
    lines.append("结论: " + ("OK" if not problems else "；".join(problems)))
    return "\n".join(lines)


def exit_code(endpoints: Sequence[Endpoint], gaps: Sequence[str] = ()) -> int:
    if not endpoints:
        return EXIT_NO_ENDPOINTS
    if violations(endpoints) or gaps:
        return EXIT_VIOLATION
    return EXIT_OK


def evaluate(root: Path) -> tuple[list[Endpoint], list[str], list[str]]:
    """一次性算出端点、装配依据、装配缺口（测试直接调这个）。"""

    endpoints = scan_tree(root)
    covered, gaps = assembly_report(root)
    return endpoints, covered, gaps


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

    endpoints, covered, gaps = evaluate(root)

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
                    "assemblyCovered": list(covered),
                    "assemblyGaps": list(gaps),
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
        print(render(endpoints, covered, gaps))
    return exit_code(endpoints, gaps)


if __name__ == "__main__":
    sys.exit(main())
