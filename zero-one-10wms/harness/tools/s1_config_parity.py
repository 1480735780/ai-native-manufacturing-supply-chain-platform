#!/usr/bin/env python
"""S1 配置一致性门禁：nacos-config/system.yaml 的 `s1:` 块 vs 代码里真实的绑定点。

为什么需要它
------------
`nacos-config/system.yaml` 是运维唯一能看见的开关面板，但代码里真正生效的是
`@ConfigurationProperties(prefix = "s1.*")` 的字段与 `@Value("${s1.*}")`。
两份清单此前从没有任何机制互相对齐：代码加了一个开关、样例配置里没有，运维就
永远不知道它存在；样例里留着一个已经删掉的键，运维改了没反应。这种漂移不会有
任何报错，只会在某次"我明明改过配置"的排障现场暴露。

本工具做四件事（只读，不改任何文件）：

1. 从 Java 源码里抽出所有 `s1.` 前缀的绑定点（`@ConfigurationProperties` 类的字段按
   kebab-case 展开；`@Value("${s1.x.y:default}")` 直接取键）。
2. 解析 `system.yaml` 的 `s1:` 子树，得到它声明了哪些点号路径。
3. 双向比对：代码要求但配置缺失 = `MISSING`（运维看不见这个开关）；配置有但代码
   没有 = `EXTRA`（改了不起作用）。
4. 顺带检查 `system.yaml` 是否仍然 ASCII-only —— Nacos 客户端在 Windows 上按平台
   默认字符集（GBK）解码，非 ASCII 字节会让整个配置源静默变空。

退出码：0 全部通过；1 有 MISSING；2 只有 EXTRA（多半是改名残留）；3 非 ASCII。
"""

from __future__ import annotations

import argparse
import json
import re
import sys
from dataclasses import dataclass, field
from pathlib import Path

PREFIX = "s1"
# 两种写法都要认：@ConfigurationProperties(prefix = "s1.x") 与 @ConfigurationProperties("s1.x")。
BEAN_PREFIX_RE = re.compile(r'@ConfigurationProperties\(\s*(?:prefix\s*=\s*)?"([^"]+)"')
# 任意 ${s1.x.y:default} 占位符都算绑定点：@Value 只是最常见的一种，
# @Scheduled(cron = "${s1.reconcile.cron:0 5 * * * ?}") 同样会读配置。
VALUE_RE = re.compile(r"\$\{(s1\.[A-Za-z0-9_.\-]+)(?::[^}]*)?\}")
FIELD_RE = re.compile(r"^\s*private\s+(?:final\s+)?[\w<>\[\], .]+\s+(\w+)\s*(?:=|;)")
CLASS_DECL_RE = re.compile(r"^\s*(?:public\s+)?(?:final\s+)?class\s+(\w+)")

STATUS_OK = "OK"
STATUS_MISSING = "MISSING"
STATUS_EXTRA = "EXTRA"


@dataclass
class Binding:
    """一个需要在配置里出现的点号路径。"""

    key: str
    source: str

    def __str__(self) -> str:  # pragma: no cover - 仅用于人读输出
        return f"{self.key} <- {self.source}"


@dataclass
class Check:
    status: str
    key: str
    detail: str

    def as_dict(self) -> dict[str, str]:
        return {"status": self.status, "key": self.key, "detail": self.detail}


def camel_to_kebab(name: str) -> str:
    """`failOpen` -> `fail-open`；`maxUnitPrice` -> `max-unit-price`。"""
    out: list[str] = []
    for index, char in enumerate(name):
        if char.isupper():
            if index > 0:
                out.append("-")
            out.append(char.lower())
        else:
            out.append(char)
    return "".join(out)


def extract_bindings(java_root: Path) -> list[Binding]:
    """扫描 Java 源码，返回所有 `s1.*` 绑定点。"""
    bindings: dict[str, Binding] = {}
    for path in sorted(java_root.rglob("*.java")):
        if "target" in path.parts:
            continue
        try:
            text = path.read_text(encoding="utf-8")
        except UnicodeDecodeError:  # pragma: no cover - 源码应为 UTF-8
            text = path.read_text(encoding="utf-8", errors="ignore")
        if PREFIX not in text:
            continue
        relative = str(path).replace("\\", "/")
        for key in VALUE_RE.findall(text):
            if key == PREFIX or key.startswith(PREFIX + "."):
                bindings.setdefault(key, Binding(key, relative))
        for match in BEAN_PREFIX_RE.finditer(text):
            prefix = match.group(1)
            if prefix != PREFIX and not prefix.startswith(PREFIX + "."):
                continue
            # 从匹配位置往后找这个类的字段，直到下一个类声明或文件末尾。
            # 注意：注解紧挨着 `public class X {`，第一行就是类声明，必须先跳过它。
            tail = text[match.end():]
            seen_class = False
            for line in tail.splitlines():
                if CLASS_DECL_RE.match(line):
                    if seen_class:
                        break
                    seen_class = True
                    continue
                if not seen_class:
                    continue
                field_match = FIELD_RE.match(line)
                if field_match:
                    key = prefix + "." + camel_to_kebab(field_match.group(1))
                    bindings.setdefault(key, Binding(key, relative))
    return list(bindings.values())


def parse_yaml_paths(text: str, root: str = PREFIX) -> set[str]:
    """极小解析器：只处理 `key:` / `key: value` 的缩进树，够用且无第三方依赖。"""
    paths: set[str] = set()
    stack: list[tuple[int, str]] = []
    in_block = False
    for raw in text.splitlines():
        if not raw.strip() or raw.lstrip().startswith("#"):
            continue
        indent = len(raw) - len(raw.lstrip(" "))
        content = raw.strip()
        if ":" not in content:
            continue
        key = content.split(":", 1)[0].strip().strip('"').strip("'")
        if not key:
            continue
        while stack and stack[-1][0] >= indent:
            stack.pop()
        if not stack:
            if key != root:
                in_block = False
                continue
            in_block = True
            stack.append((indent, key))
            continue
        if not in_block:
            continue
        path = ".".join([item[1] for item in stack] + [key])
        value = content.split(":", 1)[1].strip()
        stack.append((indent, key))
        if value:
            paths.add(path)
    return paths


def non_ascii_count(text: str) -> int:
    return sum(1 for char in text if ord(char) > 127)


def evaluate(java_root: Path, yaml_path: Path) -> tuple[list[Check], list[Check], list[Check]]:
    """返回 (missing, extra, others)。others 目前只有非 ASCII 一项。"""
    yaml_text = yaml_path.read_text(encoding="utf-8")
    bindings = extract_bindings(java_root)
    declared = parse_yaml_paths(yaml_text)

    missing = [
        Check(STATUS_MISSING, binding.key, f"代码绑定但配置缺失，来源 {binding.source}")
        for binding in sorted(bindings, key=lambda item: item.key)
        if binding.key not in declared
    ]
    known = {binding.key for binding in bindings}
    extra = [
        Check(STATUS_EXTRA, key, "配置存在但没有任何代码绑定，改了不起作用")
        for key in sorted(declared)
        if key not in known
    ]

    others: list[Check] = []
    bad = non_ascii_count(yaml_text)
    if bad:
        others.append(
            Check(
                "NON_ASCII",
                str(yaml_path),
                f"存在 {bad} 个非 ASCII 字符；Nacos 在 Windows 上按 GBK 解码会让整个配置源静默变空",
            )
        )
    return missing, extra, others


def exit_code(missing: list[Check], extra: list[Check], others: list[Check]) -> int:
    if others:
        return 3
    if missing:
        return 1
    if extra:
        return 2
    return 0


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="S1 配置一致性门禁（只读）")
    parser.add_argument("--java-root", default="wms-java", help="Java 源码根目录")
    parser.add_argument("--yaml", default="nacos-config/system.yaml", help="Nacos 样例配置")
    parser.add_argument("--json", action="store_true", help="以 JSON 输出")
    args = parser.parse_args(argv)

    java_root = Path(args.java_root)
    yaml_path = Path(args.yaml)
    for path in (java_root, yaml_path):
        if not path.exists():
            print(f"[ERROR] 路径不存在：{path}", file=sys.stderr)
            return 4

    missing, extra, others = evaluate(java_root, yaml_path)
    code = exit_code(missing, extra, others)

    if args.json:
        print(
            json.dumps(
                {
                    "exit_code": code,
                    "missing": [item.as_dict() for item in missing],
                    "extra": [item.as_dict() for item in extra],
                    "others": [item.as_dict() for item in others],
                },
                ensure_ascii=False,
                indent=2,
            )
        )
        return code

    for item in others:
        print(f"[{item.status}] {item.key}：{item.detail}")
    for item in missing:
        print(f"[{item.status}] {item.key}：{item.detail}")
    for item in extra:
        print(f"[{item.status}] {item.key}：{item.detail}")

    verdict = "OK" if code == 0 else f"FAIL（exit={code}）"
    print(
        f"结论: {verdict} —— 绑定点 {len(missing) + len(extra)} 项待处理，"
        f"MISSING={len(missing)} EXTRA={len(extra)}"
    )
    return code


if __name__ == "__main__":  # pragma: no cover
    raise SystemExit(main())
