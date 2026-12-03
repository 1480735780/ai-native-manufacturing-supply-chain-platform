"""S2 读口登记一致性静态审计。

设计文档（v2.1 §3.3 / F-044）要求「7 读口净余量与 Redis 失效」，但从未列出这 7 个
读口是哪几个。本工具把口径做实：以代码为准，枚举 j1 首页（以及 j6 入库侧）实际
引用的 `GoodsRedisKeyConstant` 键，与 S2 读口登记表 `S2DashboardReadPort` 逐键对账。

检查三条：
1. 代码里引用、却未登记进 `S2DashboardReadPort` 的键 → 失效集合会漏它（FAIL）。
2. 登记表里写了、常量接口里却不存在的键 → 登记表写错（FAIL）。
3. 登记表里登记、但全仓无人引用的键 → 说明该读口已下线，登记表过时（WARN）。

退出码：0 一致；2 有 FAIL；3 前置文件缺失。
"""

from __future__ import annotations

import argparse
import re
import sys
from dataclasses import dataclass, field
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
JAVA_ROOT = REPO_ROOT / "wms-java"

CONSTANT_FILE = JAVA_ROOT / "wms-common/src/main/java/com/zeroone/star/project/constant/j1/dashboard/GoodsRedisKeyConstant.java"
PORT_FILE = JAVA_ROOT / "wms-common/src/main/java/com/zeroone/star/project/s2/read/S2DashboardReadPort.java"
SCAN_ROOTS = [
    JAVA_ROOT / "wms-j1-dashboard/src/main/java",
    JAVA_ROOT / "wms-j6-stockln/src/main/java",
]
EXCLUDE_FILES = {CONSTANT_FILE, PORT_FILE}

CONSTANT_PATTERN = re.compile(r'String\s+(\w+)\s*=\s*"([^"]+)"')
REFERENCE_PATTERN = re.compile(r"GoodsRedisKeyConstant\.(\w+)")


@dataclass
class Drift:
    undeclared: list[str] = field(default_factory=list)
    unknown_constant: list[str] = field(default_factory=list)
    unreferenced: list[str] = field(default_factory=list)

    @property
    def passed(self) -> bool:
        return not self.undeclared and not self.unknown_constant


def parse_constants(path: Path) -> dict[str, str]:
    """常量名 -> Redis 键字面量。"""
    text = path.read_text(encoding="utf-8")
    return {name: value for name, value in CONSTANT_PATTERN.findall(text)}


def parse_declared(path: Path) -> list[str]:
    """登记表里引用的常量名，按出现顺序去重。"""
    text = path.read_text(encoding="utf-8")
    seen: list[str] = []
    for name in REFERENCE_PATTERN.findall(text):
        if name not in seen:
            seen.append(name)
    return seen


def scan_references(roots: list[Path]) -> dict[str, list[str]]:
    """常量名 -> 引用位置列表（相对仓库根的路径:行号）。"""
    found: dict[str, list[str]] = {}
    for root in roots:
        if not root.is_dir():
            continue
        for path in sorted(root.rglob("*.java")):
            if path.resolve() in {p.resolve() for p in EXCLUDE_FILES}:
                continue
            for line_no, line in enumerate(path.read_text(encoding="utf-8").splitlines(), start=1):
                for name in REFERENCE_PATTERN.findall(line):
                    try:
                        shown = path.resolve().relative_to(REPO_ROOT.resolve()).as_posix()
                    except ValueError:
                        # 用例会在临时目录造仓库，路径不在真实仓库下时退回绝对路径
                        shown = path.resolve().as_posix()
                    location = f"{shown}:{line_no}"
                    found.setdefault(name, []).append(location)
    return found


def audit(constants: dict[str, str], declared: list[str], references: dict[str, list[str]]) -> Drift:
    drift = Drift()
    for name in sorted(references):
        if name not in declared:
            drift.undeclared.append(name)
    for name in declared:
        if name not in constants:
            drift.unknown_constant.append(name)
        elif name not in references:
            drift.unreferenced.append(name)
    return drift


def render(constants: dict[str, str], declared: list[str], references: dict[str, list[str]], drift: Drift) -> str:
    lines: list[str] = []
    lines.append("[1] 常量接口与登记表对账")
    lines.append(f"    常量数={len(constants)}  登记数={len(declared)}  被引用数={len(references)}")
    for name in declared:
        key = constants.get(name, "<常量缺失>")
        hits = len(references.get(name, []))
        lines.append(f"    {name:<28} {key:<40} 引用 {hits} 处")

    lines.append("[2] 代码引用但未登记（会导致失效集合漏键）")
    if drift.undeclared:
        for name in drift.undeclared:
            lines.append(f"    FAIL {name}: " + ", ".join(references[name][:3]))
    else:
        lines.append("    OK 无")

    lines.append("[3] 登记但常量接口不存在")
    if drift.unknown_constant:
        for name in drift.unknown_constant:
            lines.append(f"    FAIL {name}")
    else:
        lines.append("    OK 无")

    lines.append("[4] 登记但全仓无引用（读口可能已下线）")
    if drift.unreferenced:
        for name in drift.unreferenced:
            lines.append(f"    WARN {name}")
    else:
        lines.append("    OK 无")

    lines.append("[5] 结论")
    lines.append("    PASS 登记表与代码一致" if drift.passed else "    FAIL 登记表与代码不一致")
    return "\n".join(lines)


def main(argv: list[str] | None = None) -> int:
    global REPO_ROOT, CONSTANT_FILE, PORT_FILE, JAVA_ROOT, SCAN_ROOTS

    parser = argparse.ArgumentParser(description="S2 读口登记一致性静态审计")
    parser.add_argument("--repo-root", type=Path, default=REPO_ROOT, help="仓库根目录")
    parser.add_argument("--show-all", action="store_true", help="额外打印每个键的引用位置")
    args = parser.parse_args(argv)

    if args.repo_root != REPO_ROOT:
        REPO_ROOT = args.repo_root.resolve()
        JAVA_ROOT = REPO_ROOT / "wms-java"
        CONSTANT_FILE = JAVA_ROOT / "wms-common/src/main/java/com/zeroone/star/project/constant/j1/dashboard/GoodsRedisKeyConstant.java"
        PORT_FILE = JAVA_ROOT / "wms-common/src/main/java/com/zeroone/star/project/s2/read/S2DashboardReadPort.java"
        SCAN_ROOTS = [
            JAVA_ROOT / "wms-j1-dashboard/src/main/java",
            JAVA_ROOT / "wms-j6-stockln/src/main/java",
        ]

    for required in (CONSTANT_FILE, PORT_FILE):
        if not required.is_file():
            print(f"前置文件缺失：{required}", file=sys.stderr)
            return 3

    constants = parse_constants(CONSTANT_FILE)
    declared = parse_declared(PORT_FILE)
    references = scan_references(SCAN_ROOTS)
    drift = audit(constants, declared, references)
    print(render(constants, declared, references, drift))

    if args.show_all:
        print("[6] 引用位置明细")
        for name in sorted(references):
            print(f"    {name}:")
            for location in references[name]:
                print(f"        {location}")

    return 0 if drift.passed else 2


if __name__ == "__main__":
    sys.exit(main())
