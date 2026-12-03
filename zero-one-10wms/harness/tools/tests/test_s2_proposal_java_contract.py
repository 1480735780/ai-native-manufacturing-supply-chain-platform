"""s2_proposal_java_contract 的字段兼容判定单测（不连库）。

为什么值得单独测：
    这个工具的价值全在「宽度不够就报错」这条判断上。判定写松了（比如把
    ``char(32)`` 当成够装 64 位哈希），工具会永远返回 0，跨语言截断就会
    在生产上才暴露。所以这里把各种列型都喂一遍，并顺手断言「真实仓库里
    登记的表清单与 PG_SHAPES 一致」——防止加字段时只改一边。
"""

from __future__ import annotations

import importlib.util
import sys
from pathlib import Path

TOOL = Path(__file__).resolve().parents[1] / "s2_proposal_java_contract.py"
MODULE_NAME = "s2_proposal_java_contract_under_test"

_spec = importlib.util.spec_from_file_location(MODULE_NAME, TOOL)
module = importlib.util.module_from_spec(_spec)
sys.modules[MODULE_NAME] = module
_spec.loader.exec_module(module)


def _tables(**overrides):
    base = {
        "agent_exec_grant_used": {
            "proposal_id": "varchar(64)",
            "precondition_hash": "char(64)",
            "revision": "int",
        },
        "wm_s2_acceptance_record": {
            "proposal_id": "varchar(64)",
            "applied_approval_seq": "bigint",
            "config_hash": "char(64)",
        },
    }
    for table, columns in overrides.items():
        base[table] = columns
    return base


def test_all_compatible_passes():
    report = module.audit(_tables())
    assert report.passed
    assert report.failures == []
    assert report.missing_tables == []


def test_narrow_varchar_is_rejected():
    narrow = dict(_tables())
    narrow["agent_exec_grant_used"] = {
        "proposal_id": "varchar(32)",
        "precondition_hash": "char(64)",
        "revision": "int",
    }
    report = module.audit(narrow)
    assert not report.passed
    failures = {item.column for item in report.failures}
    assert "proposal_id" in failures


def test_hash_must_be_exactly_64():
    short_hash = dict(_tables())
    short_hash["wm_s2_acceptance_record"] = {
        "proposal_id": "varchar(64)",
        "applied_approval_seq": "bigint",
        "config_hash": "char(32)",
    }
    report = module.audit(short_hash)
    assert [item.column for item in report.failures] == ["config_hash"]


def test_integer_columns_reject_text_types():
    texty = dict(_tables())
    texty["wm_s2_acceptance_record"] = {
        "proposal_id": "varchar(64)",
        "applied_approval_seq": "varchar(20)",
        "config_hash": "char(64)",
    }
    report = module.audit(texty)
    assert not report.passed
    assert report.failures[0].column == "applied_approval_seq"
    assert "整数" in report.failures[0].reason


def test_missing_table_and_column_are_reported():
    report = module.audit({"agent_exec_grant_used": {"proposal_id": "varchar(64)"}})
    assert not report.passed
    assert report.missing_tables == ["wm_s2_acceptance_record"]
    missing_columns = {item.column for item in report.findings if not item.ok}
    assert {"precondition_hash", "revision"} <= missing_columns


def test_render_marks_failures_and_counts_them():
    narrow = dict(_tables())
    narrow["agent_exec_grant_used"] = {
        "proposal_id": "varchar(16)",
        "precondition_hash": "char(64)",
        "revision": "int",
    }
    text = module.render(module.audit(narrow))
    assert "[FAIL]" in text
    assert "1 处不兼容" in text
    assert "[PASS]" not in text


def test_registry_covers_every_pg_shape():
    declared = {pg_field for _table, _column, pg_field in module.MYSQL_FIELDS}
    assert declared <= set(module.PG_SHAPES)
    # 六个字段一个都不能少：少一个就等于少一道跨语言断链检查。
    assert len(module.MYSQL_FIELDS) == 6
