#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""M2 写入点事实的机器复核器（只读）。

把证据页 `harness/evidence/M2-write-point-check-2026-11-30.md` 里的每一条
`file:line` 断言固化成 `harness/evidence/M2-write-point-claims.tsv`，
本工具逐条回源码核对，避免"手写结论"再次漂移。

用法（仓库根 = zero-one-10wms/）：
    python harness/tools/verify_m2_claims.py            # 默认读同目录证据的 claims
    python harness/tools/verify_m2_claims.py --claims harness/evidence/M2-write-point-claims.tsv
    python harness/tools/verify_m2_claims.py --verbose  # 打印命中行原文

退出码：0 = 全部命中；1 = 有 FAIL（不静默通过）。

claims TSV 列（制表符分隔，首行为表头）：
    id   file(仓库相对路径，/ 分隔)   line(1 基)   window(±行，0=只查该行)   expect(该窗口内必须出现的子串)   note
文件编码按 utf-8-sig / utf-8 / gb18030 依次尝试（C++ 栈混存 GB18030）。
"""
from __future__ import annotations

import argparse
import io
import os
import sys

sys.stdout.reconfigure(encoding="utf-8")

ENCODINGS = ("utf-8-sig", "utf-8", "gb18030")


def read_lines(path: str) -> list[str]:
    for enc in ENCODINGS:
        try:
            with io.open(path, "r", encoding=enc) as f:
                return f.read().splitlines()
        except UnicodeDecodeError:
            continue
    with io.open(path, "r", encoding="utf-8", errors="replace") as f:
        return f.read().splitlines()


def load_claims(path: str) -> list[dict]:
    rows: list[dict] = []
    with io.open(path, "r", encoding="utf-8-sig") as f:
        header = f.readline().rstrip("\n").split("\t")
        for raw in f:
            raw = raw.rstrip("\n")
            if not raw.strip() or raw.lstrip().startswith("#"):
                continue
            parts = raw.split("\t")
            parts += [""] * (len(header) - len(parts))
            row = dict(zip(header, parts))
            rows.append(
                {
                    "id": row.get("id", "").strip(),
                    "file": row.get("file", "").strip(),
                    "line": int(row.get("line", "0") or 0),
                    "window": int(row.get("window", "0") or 0),
                    "expect": row.get("expect", ""),
                    "note": row.get("note", "").strip(),
                }
            )
    return rows


def main() -> int:
    ap = argparse.ArgumentParser()
    here = os.path.dirname(os.path.abspath(__file__))
    ap.add_argument("--root", default=os.path.dirname(os.path.dirname(here)),
                    help="仓库根目录（含 wms-java/ 的那层），默认自动推断")
    ap.add_argument("--claims", default=os.path.join(
        os.path.dirname(here), "evidence", "M2-write-point-claims.tsv"))
    ap.add_argument("--verbose", action="store_true")
    args = ap.parse_args()

    root = os.path.abspath(args.root)
    claims = load_claims(args.claims)
    print(f"仓库根: {root}")
    print(f"claim 数: {len(claims)}  ({os.path.relpath(args.claims, root)})\n")

    passed, failed = 0, []
    cache: dict[str, list[str] | None] = {}

    for c in claims:
        rel = c["file"].replace("/", os.sep)
        full = os.path.join(root, rel)
        if full not in cache:
            cache[full] = read_lines(full) if os.path.exists(full) else None
        lines = cache[full]

        verdict, detail = "FAIL", ""
        if lines is None:
            detail = "文件不存在"
        elif c["line"] < 1 or c["line"] > len(lines):
            detail = f"行号越界（文件共 {len(lines)} 行）"
        else:
            lo = max(1, c["line"] - c["window"])
            hi = min(len(lines), c["line"] + c["window"])
            hit = None
            for i in range(lo, hi + 1):
                if c["expect"] and c["expect"] in lines[i - 1]:
                    hit = i
                    break
            if hit is not None:
                verdict = "PASS"
                detail = f"命中 @{hit}" if hit != c["line"] else "命中 @claim 行"
                if args.verbose:
                    detail += "  >> " + lines[hit - 1].strip()[:160]
            else:
                detail = f"窗口 {lo}-{hi} 内未找到 {c['expect']!r}"

        if verdict == "PASS":
            passed += 1
        else:
            failed.append((c, detail))
        print(f"[{verdict}] {c['id']:<6} {c['file'].split('/')[-1]}:{c['line']}"
              f"±{c['window']}  {detail}")

    print(f"\n合计: {passed} PASS / {len(failed)} FAIL / {len(claims)} TOTAL")
    if failed:
        print("\n未通过明细（源码与材料不一致，必须二选一修正）：")
        for c, detail in failed:
            print(f"  - [{c['id']}] {c['file']}:{c['line']} 期望 {c['expect']!r}"
                  f"\n      问题: {detail}\n      备注: {c['note']}")
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
