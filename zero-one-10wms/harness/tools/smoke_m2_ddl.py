#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""F-039 / M2 切片 1 DDL 冒烟：在独立 schema 里建三张账本表并断言结构，跑完即销毁。

设计原则（对应 F-039 验收要求）：
  1. **不触碰 `zo_wms`**：迁移文件本身写的是 `USE zo_wms;`，本脚本执行前把这一行
     改写为临时 schema 名，因此仓库里的迁移文件仍是"原样可上线"的形态，
     而冒烟永远发生在一次性 schema 内；结束时 DROP，并断言 zo_wms 表清单未变。
     「不触碰」只由**冒烟前后 `zo_wms` 表清单一致**这一条来证明；冒烟前账本表在不在
     `zo_wms` 里只报现状、不判定——落库前（表不存在）和落库后（表已在）都要能跑。
  2. **断言结构而不是断言"能建表"**：主键列序、唯一键列序、DECIMAL(14,3)/DATETIME(3)
     等类型、CHECK 约束存在性与**实际生效**（插违规行必须报错）、非负与守恒红线。
  3. **失败即非 0 退出**：任何一条断言 FAIL，退出码 1，便于挂进门禁。

用法（本机 dev 库，只读账号不够用，需要 CREATE/DROP schema 权限）：
    python harness/tools/smoke_m2_ddl.py
    python harness/tools/smoke_m2_ddl.py --host 192.168.89.128 --port 3306 \
        --user root --password 123456 --keep

环境变量默认值：WMS_SMOKE_DB_HOST / WMS_SMOKE_DB_PORT / WMS_SMOKE_DB_USER / WMS_SMOKE_DB_PASSWORD

依赖：pymysql（dev 环境已具备）。MySQL 需 >= 8.0.16（CHECK 约束生效）。
"""

from __future__ import annotations

import argparse
import os
import sys
from datetime import datetime

import pymysql

sys.stdout.reconfigure(encoding="utf-8")

REPO_ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
MIGRATION_DIR = os.path.join(
    os.path.dirname(REPO_ROOT), "documents", "02、项目需求", "数据库"
)

MIGRATIONS = [
    "migrate_s1_stock_lot_balance.sql",
    "migrate_s1_stock_reservation_ledger.sql",
    "migrate_s1_channel_mapping.sql",
]

BALANCE = "s1_stock_lot_balance"
LEDGER = "s1_stock_reservation_ledger"
MAPPING = "s1_channel_mapping"

BALANCE_PK = [
    "warehouse_code",
    "storage_bucket",
    "location_code",
    "pallet_id",
    "cus_code",
    "goods_id",
    "goods_batch",
    "pro_data",
]

BALANCE_DECIMALS = [
    "physical_qty",
    "reserved_high_qty",
    "reserved_mid_qty",
    "locked_temp_qty",
    "allocated_outbound_qty",
]

BALANCE_DATETIMES = ["promo_lock_until", "ttl_expires_at", "updated_at"]

FORBIDDEN_COLUMNS = ["um_id", "balance_id", "ledger_idem"]

results: list[tuple[bool, str]] = []


def check(ok: bool, message: str) -> None:
    results.append((bool(ok), message))
    print(("[PASS] " if ok else "[FAIL] ") + message)


def load_statements(path: str, schema: str) -> list[str]:
    """读迁移文件，把 `USE zo_wms;` 改写成临时 schema，剥掉 `--` 注释后按 `;` 切分。"""
    with open(path, "r", encoding="utf-8") as handle:
        raw = handle.read()

    if "USE `zo_wms`;" not in raw:
        raise SystemExit(f"迁移文件缺少 `USE \\`zo_wms\\`;` 头，拒绝冒烟：{path}")
    body = raw.replace("USE `zo_wms`;", f"USE `{schema}`;", 1)

    kept = []
    for line in body.splitlines():
        if line.strip().startswith("--"):
            continue
        kept.append(line)
    cleaned = "\n".join(kept)

    statements = []
    for chunk in cleaned.split(";"):
        stmt = chunk.strip()
        if stmt:
            statements.append(stmt)
    return statements


def fetch_all(cur, sql: str, args: tuple = ()) -> list[tuple]:
    cur.execute(sql, args)
    return list(cur.fetchall())


def column_info(cur, schema: str, table: str) -> dict[str, dict]:
    rows = fetch_all(
        cur,
        """
        SELECT COLUMN_NAME, DATA_TYPE, NUMERIC_PRECISION, NUMERIC_SCALE, DATETIME_PRECISION,
               CHARACTER_MAXIMUM_LENGTH, IS_NULLABLE, COLUMN_DEFAULT, EXTRA, COLUMN_COMMENT
          FROM information_schema.COLUMNS
         WHERE TABLE_SCHEMA = %s AND TABLE_NAME = %s
         ORDER BY ORDINAL_POSITION
        """,
        (schema, table),
    )
    info = {}
    for name, dtype, prec, scale, dtprec, charlen, nullable, default, extra, comment in rows:
        info[name] = {
            "data_type": (dtype or "").lower(),
            "precision": prec,
            # DATETIME/TIME 的秒精度在 DATETIME_PRECISION 列；NUMERIC_PRECISION 对它们是 NULL
            "datetime_precision": dtprec,
            "scale": scale,
            "charlen": charlen,
            "nullable": nullable,
            "default": default,
            "extra": (extra or "").lower(),
            "comment": comment or "",
        }
    return info


def index_map(cur, schema: str, table: str) -> dict[str, list[str]]:
    rows = fetch_all(
        cur,
        """
        SELECT INDEX_NAME, COLUMN_NAME
          FROM information_schema.STATISTICS
         WHERE TABLE_SCHEMA = %s AND TABLE_NAME = %s
         ORDER BY INDEX_NAME, SEQ_IN_INDEX
        """,
        (schema, table),
    )
    idx: dict[str, list[str]] = {}
    for name, col in rows:
        idx.setdefault(name, []).append(col)
    return idx


def check_constraints(cur, schema: str, table: str) -> dict[str, str]:
    rows = fetch_all(
        cur,
        """
        SELECT CONSTRAINT_NAME, CHECK_CLAUSE
          FROM information_schema.CHECK_CONSTRAINTS
         WHERE CONSTRAINT_SCHEMA = %s AND CONSTRAINT_NAME IN (
               SELECT CONSTRAINT_NAME FROM information_schema.TABLE_CONSTRAINTS
                WHERE TABLE_SCHEMA = %s AND TABLE_NAME = %s AND CONSTRAINT_TYPE = 'CHECK')
        """,
        (schema, schema, table),
    )
    return {name: clause for name, clause in rows}


def expect_error(cur, sql: str, args: tuple, expected_code: int, label: str) -> None:
    try:
        cur.execute(sql, args)
    except pymysql.MySQLError as exc:
        code = exc.args[0] if exc.args else None
        check(
            code == expected_code,
            f"{label}：期望错误码 {expected_code}，实际 {code}（{str(exc)[:120]}）",
        )
    else:
        check(False, f"{label}：期望报错，实际插入成功")


def list_tables(cur, schema: str) -> set[str]:
    """列出 schema 里的全部表名。

    注意：这里**不用 LIKE**。pymysql 在带参数时会走 `query % args`，
    SQL 里未被转义的 `%`（LIKE 通配符）会被当成格式占位符而抛
    `not enough arguments for format string`。取全表名后在 Python 侧处理，行为等价且无坑。
    """
    rows = fetch_all(
        cur,
        "SELECT TABLE_NAME FROM information_schema.TABLES WHERE TABLE_SCHEMA = %s",
        (schema,),
    )
    return {str(row[0]) for row in rows}


def table_list_diff(before: set[str], after: set[str]) -> tuple[list[str], list[str]]:
    """返回 ``(新增的表, 消失的表)``；两者皆空即冒烟前后清单一致。"""
    return sorted(after - before), sorted(before - after)


def main() -> int:
    parser = argparse.ArgumentParser(description="F-039 M2 DDL 独立 schema 冒烟")
    parser.add_argument("--host", default=os.environ.get("WMS_SMOKE_DB_HOST", "192.168.89.128"))
    parser.add_argument("--port", type=int, default=int(os.environ.get("WMS_SMOKE_DB_PORT", "3306")))
    parser.add_argument("--user", default=os.environ.get("WMS_SMOKE_DB_USER", "root"))
    parser.add_argument("--password", default=os.environ.get("WMS_SMOKE_DB_PASSWORD", "123456"))
    parser.add_argument("--keep", action="store_true", help="保留临时 schema 便于排查（默认销毁）")
    args = parser.parse_args()

    stamp = datetime.now().strftime("%Y%m%d%H%M%S")
    schema = f"s1_m2_ddl_smoke_{stamp}"

    conn = pymysql.connect(
        host=args.host,
        port=args.port,
        user=args.user,
        password=args.password,
        charset="utf8mb4",
        autocommit=True,
    )
    cur = conn.cursor()
    print(f"[INFO] MySQL={fetch_all(cur, 'select version()')[0][0]} target schema={schema}")

    zo_before = list_tables(cur, "zo_wms")
    # 只报现状、不判定：账本表落库前「不存在」与落库后「已在」都是合法起点。
    landed = sorted(zo_before & {BALANCE, LEDGER, MAPPING})
    print(f"[INFO] 冒烟前 zo_wms 共 {len(zo_before)} 张表；三张账本表已在位的：{landed or '无'}")

    dropped_clean = False
    try:
        cur.execute(f"CREATE DATABASE `{schema}` DEFAULT CHARACTER SET utf8mb4")
        check(True, f"临时 schema 已创建：{schema}")

        # 1) 应用三份迁移（第一遍）
        for name in MIGRATIONS:
            path = os.path.join(MIGRATION_DIR, name)
            if not os.path.exists(path):
                check(False, f"迁移文件缺失：{name}")
                continue
            statements = load_statements(path, schema)
            first_use = statements[0]
            cur.execute(first_use)  # USE `<schema>`
            for stmt in statements[1:]:
                cur.execute(stmt)
            check(True, f"迁移执行成功：{name}（{len(statements) - 1} 条语句）")

        # 2) 幂等：再跑一遍必须不报错（IF NOT EXISTS）
        again_ok = True
        for name in MIGRATIONS:
            path = os.path.join(MIGRATION_DIR, name)
            try:
                for stmt in load_statements(path, schema)[1:]:
                    cur.execute(stmt)
            except pymysql.MySQLError as exc:
                again_ok = False
                check(False, f"重复执行应幂等，{name} 报错：{str(exc)[:160]}")
        check(again_ok, "三份迁移可重复执行（IF NOT EXISTS 幂等）")

        # 3) 表存在性 + 无越界新增表
        tables = {
            row[0]
            for row in fetch_all(
                cur,
                "SELECT TABLE_NAME FROM information_schema.TABLES WHERE TABLE_SCHEMA = %s",
                (schema,),
            )
        }
        check(
            {BALANCE, LEDGER, MAPPING} <= tables,
            f"三张账本表均已创建：{sorted({BALANCE, LEDGER, MAPPING} & tables)}",
        )
        check(
            tables == {BALANCE, LEDGER, MAPPING},
            f"临时 schema 内**只有**这三张表（实际 {len(tables)} 张：{sorted(tables - {BALANCE, LEDGER, MAPPING}) or '无多余表'}）",
        )
        check("reconcile_run" not in tables, "未擅自新增 reconcile_run 表（D3 落点约定）")

        # 4) 余额表结构：8 列组合主键、列序、类型、红色约束
        bal_idx = index_map(cur, schema, BALANCE)
        check(
            bal_idx.get("PRIMARY") == BALANCE_PK,
            f"余额表主键为 8 列且列序正确：{bal_idx.get('PRIMARY')}",
        )
        bal_cols = column_info(cur, schema, BALANCE)
        ok_forbidden = all(col not in bal_cols for col in FORBIDDEN_COLUMNS)
        check(ok_forbidden, f"余额表没有代理键/自造键列（检查 {FORBIDDEN_COLUMNS}）")
        ok_decimal = all(
            bal_cols[c]["data_type"] == "decimal"
            and bal_cols[c]["precision"] == 14
            and bal_cols[c]["scale"] == 3
            for c in BALANCE_DECIMALS
            if c in bal_cols
        )
        check(
            ok_decimal and all(c in bal_cols for c in BALANCE_DECIMALS),
            "五个数量列均为 DECIMAL(14,3)",
        )
        ok_dt = all(
            bal_cols[c]["data_type"] == "datetime" and bal_cols[c]["datetime_precision"] == 3
            for c in BALANCE_DATETIMES
            if c in bal_cols
        )
        check(
            ok_dt and all(c in bal_cols for c in BALANCE_DATETIMES),
            "时间列均为 DATETIME(3)",
        )
        check(
            bal_cols.get("version", {}).get("data_type") == "int",
            "version 乐观锁列为 INT（D1）",
        )
        check(
            bal_cols.get("base_unit", {}).get("nullable") == "NO",
            "base_unit 非空（数量必须带基本单位）",
        )
        checks = check_constraints(cur, schema, BALANCE)
        check(
            {"chk_lot_qty_non_neg", "chk_lot_qty_conserve"} <= set(checks),
            f"余额表 CHECK 约束齐备：{sorted(checks)}",
        )

        # 5) CHECK 真的生效：违规插入必须被数据库拒绝（不是只在注释里"禁止"）
        insert_bal = (
            f"INSERT INTO `{schema}`.`{BALANCE}` "
            "(warehouse_code, location_code, pallet_id, cus_code, goods_id, goods_batch, "
            " pro_data, storage_bucket, base_unit, physical_qty, reserved_high_qty) "
            "VALUES ('WH1','LOC1','P1','C1','G1','B1','2026-01-01','ON_HAND','EA',%s,%s)"
        )
        expect_error(cur, insert_bal, (1, 2), 3819, "守恒红线：预留量 > 实物量必须被拒")
        # 只让"非负"被违反、守恒仍成立（10 >= -1），从而单独验证 chk_lot_qty_non_neg
        expect_error(cur, insert_bal, (10, -1), 3819, "非负红线：负预留量必须被拒")
        cur.execute(insert_bal, (10, 5))
        check(True, "合法行可写入（实物 10 / 高门槛预留 5）")
        try:
            cur.execute(insert_bal, (10, 5))
        except pymysql.MySQLError:
            check(True, "同主键二次写入被拒（8 列主键生效）")
        else:
            check(False, "同主键二次写入成功了，主键形同虚设")

        # 6) 流水表：唯一幂等键 + 只追加（无 UPDATE 触发器）
        led_idx = index_map(cur, schema, LEDGER)
        check(
            led_idx.get("uk_ledger_biz_idem") == ["biz_idem_key"],
            "流水表幂等唯一键 uk_ledger_biz_idem(biz_idem_key)",
        )
        check(
            led_idx.get("PRIMARY") == ["ledger_id"],
            "流水表主键为自增 ledger_id",
        )
        led_cols = column_info(cur, schema, LEDGER)
        check(
            led_cols.get("delta_qty", {}).get("data_type") == "decimal"
            and led_cols["delta_qty"]["precision"] == 14
            and led_cols["delta_qty"]["scale"] == 3,
            "流水表 delta_qty 为 DECIMAL(14,3)（带符号）",
        )
        check(
            led_cols.get("channel_code", {}).get("nullable") == "YES",
            "流水表 channel_code 可空（P1 未就位/UNKNOWN 靠应用层拒绝，不在 DDL 强约束）",
        )
        insert_led = (
            f"INSERT INTO `{schema}`.`{LEDGER}` "
            "(biz_idem_key, warehouse_code, storage_bucket, location_code, pallet_id, cus_code, "
            " goods_id, goods_batch, pro_data, op_type, delta_qty, base_unit, operator_id) "
            "VALUES (%s,'WH1','ON_HAND','LOC1','P1','C1','G1','B1','2026-01-01',%s,5,'EA','system')"
        )
        cur.execute(insert_led, ("idem-1", "RESERVE"))
        check(True, "流水表可追加（RESERVE 行）")
        expect_error(
            cur, insert_led, ("idem-1", "RESERVE"), 1062, "幂等键重复必须被拒（uk_ledger_biz_idem）"
        )
        triggers = fetch_all(
            cur,
            "SELECT COUNT(*) FROM information_schema.TRIGGERS WHERE TRIGGER_SCHEMA = %s",
            (schema,),
        )[0][0]
        check(triggers == 0, "本迁移不建触发器（上线后事项，不混入切片 1）")

        # 7) 渠道映射表：唯一键与优先级列
        map_idx = index_map(cur, schema, MAPPING)
        check(
            map_idx.get("uk_channel_mapping") == ["priority", "warehouse_code", "match_key"],
            f"渠道映射唯一键列序正确：{map_idx.get('uk_channel_mapping')}",
        )
        map_cols = column_info(cur, schema, MAPPING)
        check(
            map_cols.get("is_high_gate", {}).get("data_type") == "tinyint",
            "is_high_gate 为 TINYINT(1)",
        )
        check(
            map_cols.get("priority", {}).get("charlen") == 8,
            "priority 为 VARCHAR(8)（P1~P5）",
        )
        insert_map = (
            f"INSERT INTO `{schema}`.`{MAPPING}` "
            "(warehouse_code, priority, match_key, channel_code, is_high_gate) "
            "VALUES ('',%s,%s,'JD',1)"
        )
        cur.execute(insert_map, ("P2", "C1"))
        check(True, "渠道映射可写入（P2 全局规则）")
        expect_error(
            cur, insert_map, ("P2", "C1"), 1062, "同 (priority, warehouse, match_key) 必须被拒"
        )

    finally:
        try:
            if not args.keep:
                cur.execute(f"DROP DATABASE IF EXISTS `{schema}`")
                gone = fetch_all(
                    cur,
                    "SELECT COUNT(*) FROM information_schema.SCHEMATA WHERE SCHEMA_NAME = %s",
                    (schema,),
                )[0][0]
                dropped_clean = gone == 0
                check(dropped_clean, f"临时 schema 已销毁：{schema}")
            else:
                print(f"[INFO] --keep：保留 {schema}")
        except pymysql.MySQLError as exc:
            check(False, f"销毁临时 schema 失败：{str(exc)[:160]}")

        added, removed = table_list_diff(zo_before, list_tables(cur, "zo_wms"))
        check(
            not added and not removed,
            f"冒烟前后 zo_wms 表清单一致（{len(zo_before)} → {len(zo_before) + len(added) - len(removed)} 张；"
            f"新增 {added or '无'}，消失 {removed or '无'}）",
        )
        conn.close()

    passed = sum(1 for ok, _ in results if ok)
    failed = len(results) - passed
    print(f"\n合计: {passed} PASS / {failed} FAIL / {len(results)} TOTAL")
    return 0 if failed == 0 else 1


if __name__ == "__main__":
    raise SystemExit(main())
