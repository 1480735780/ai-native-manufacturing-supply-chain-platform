#!/usr/bin/env python3
"""S1 控制器的异常 advice 覆盖体检（只读）。

## 为什么需要

F-087 就是这样发现的洞：j6 的 `S1M3ExceptionAdvice` 用 `assignableTypes` 只挂了 4 个 M3 控制器，
`S1IdempotencyController` 不在其中，于是它的 400/503 语义一路退化成模块 `GlobalExceptionHandler`
的「服务出错」。这类缺口编译能过、启动能过、单测能过，只有人肉翻注解才发现。

## 判据

1. 扫 `wms-java/` 下路径含 `s1` 段、**不在 `src/test` 下**的 Java 文件；取带 `@RestController`
   （但不是 `@RestControllerAdvice`）且有 `@RequestMapping` 的类为「S1 控制器」。
2. 扫全部 Java 文件里的 `@RestControllerAdvice`：
   - 带 `assignableTypes = {...}` 的，把括号里出现的 `XxxController.class` 计入已覆盖；
   - 不带 `assignableTypes` 的（`basePackages` 或裸注解）**不算覆盖**：模块级
     `@ExceptionHandler(Exception.class)` 只能把异常兜成「服务出错」，正是本工具要抓的东西。
     这类 advice 单独列成 `globalAdvices` 供人看。
3. `MISSING = S1 控制器 − 已覆盖`。

只做静态文本判定，不启动 Spring 容器。

退出码：0 通过（或非 `--strict` 且只有告警）；1 `--strict` 下存在缺失；2 仓库结构找不到。
"""

from __future__ import annotations

import argparse
import json
import re
import sys
from dataclasses import dataclass, field
from pathlib import Path

CONTROLLER_RE = re.compile(r"@RestController(?!\w*Advice)")
ADVICE_ANNOTATION = "@RestControllerAdvice"
CLASS_RE = re.compile(r"\bclass\s+([A-Z]\w*)")
ASSIGNABLE_RE = re.compile(r"assignableTypes\s*=\s*\{([^}]*)\}", re.S)
ASSIGNABLE_SINGLE_RE = re.compile(r"assignableTypes\s*=\s*([A-Z]\w*)\.class")
CLASS_REF_RE = re.compile(r"([A-Z]\w*)\.class")


@dataclass
class AuditResult:
    controllers: list[str] = field(default_factory=list)
    covered: dict[str, str] = field(default_factory=dict)
    global_advices: list[str] = field(default_factory=list)
    missing: list[str] = field(default_factory=list)

    @property
    def ok(self) -> bool:
        return not self.missing


def _strip_comments(text: str) -> str:
    text = re.sub(r"/\*.*?\*/", "", text, flags=re.S)
    return re.sub(r"//[^\n]*", "", text)


def _is_s1_path(path: Path) -> bool:
    return "s1" in path.parts and "test" not in path.parts and "target" not in path.parts


def extract_s1_controllers(java_root: Path) -> dict[str, Path]:
    """返回 {类名: 文件路径}，只取路径含 s1 段且是真正控制器注解的类。"""
    found: dict[str, Path] = {}
    for path in java_root.rglob("*.java"):
        if not _is_s1_path(path):
            continue
        text = _strip_comments(path.read_text(encoding="utf-8", errors="replace"))
        if not CONTROLLER_RE.search(text):
            continue
        if "@RequestMapping" not in text:
            continue
        name = CLASS_RE.search(text)
        if not name:
            continue
        class_name = name.group(1)
        if class_name.endswith("Advice") or class_name.endswith("Test"):
            continue
        found[class_name] = path
    return found


def extract_advices(java_root: Path) -> tuple[dict[str, str], list[str]]:
    """返回 ({被覆盖的控制器: advice 类名}, [不带 assignableTypes 的 advice])。"""
    covered: dict[str, str] = {}
    global_advices: list[str] = []
    for path in java_root.rglob("*.java"):
        if "target" in path.parts or "test" in path.parts:
            continue
        raw = path.read_text(encoding="utf-8", errors="replace")
        if ADVICE_ANNOTATION not in raw:
            continue
        text = _strip_comments(raw)
        if ADVICE_ANNOTATION not in text:
            continue
        name_match = CLASS_RE.search(text)
        advice_name = name_match.group(1) if name_match else path.stem
        if "assignableTypes" not in text:
            global_advices.append(f"{path.parent.name}/{advice_name}")
            continue
        for block in ASSIGNABLE_RE.findall(text):
            for ref in CLASS_REF_RE.findall(block):
                covered.setdefault(ref, advice_name)
        for ref in ASSIGNABLE_SINGLE_RE.findall(text):
            covered.setdefault(ref, advice_name)
    return covered, sorted(set(global_advices))


def evaluate(java_root: Path) -> AuditResult:
    controllers = extract_s1_controllers(java_root)
    covered, global_advices = extract_advices(java_root)
    return AuditResult(
        controllers=sorted(controllers),
        covered={name: covered[name] for name in sorted(covered)},
        global_advices=global_advices,
        missing=sorted(name for name in controllers if name not in covered),
    )


def exit_code(result: AuditResult, java_root: Path, *, strict: bool) -> int:
    if not java_root.is_dir():
        return 2
    if strict and not result.ok:
        return 1
    return 0


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="S1 控制器异常 advice 覆盖体检")
    parser.add_argument("--java-root", default="wms-java")
    parser.add_argument("--json", action="store_true")
    parser.add_argument("--strict", action="store_true", help="存在未覆盖控制器时返回 1")
    args = parser.parse_args(argv)

    java_root = Path(args.java_root).resolve()
    if not java_root.is_dir():
        print(f"[ERROR] 找不到 Java 根目录：{java_root}")
        return 2

    result = evaluate(java_root)
    if args.json:
        print(json.dumps(
            {
                "controllers": result.controllers,
                "covered": result.covered,
                "globalAdvices": result.global_advices,
                "missing": result.missing,
                "ok": result.ok,
            },
            ensure_ascii=False,
            indent=2,
        ))
    else:
        print(f"S1 控制器 {len(result.controllers)} 个；被 assignableTypes 显式覆盖 {len(result.covered)} 个")
        if result.global_advices:
            print(f"[INFO] 模块级兜底 advice {len(result.global_advices)} 个（不算覆盖，只把异常兜成『服务出错』）：")
            for name in result.global_advices:
                print(f"  - {name}")
        for name in result.missing:
            print(f"[MISSING] {name} 没有专属 @RestControllerAdvice")
        print("结论: " + ("OK" if result.ok else f"缺 {len(result.missing)} 个控制器（--strict 下失败）"))

    return exit_code(result, java_root, strict=args.strict)


if __name__ == "__main__":
    sys.stdout.reconfigure(encoding="utf-8")
    raise SystemExit(main())
