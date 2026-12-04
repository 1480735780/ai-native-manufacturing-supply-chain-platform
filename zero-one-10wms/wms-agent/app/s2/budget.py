"""S2 灰区 Token 预算的分级熔断（纯函数层）。

规则来源：PRD v1.1 §11（2026-12-01 冻结）——
预算口径 = **场景 × 仓 × 自然日**，另设**全局月度上限**；
Token 预算三级熔断：**80% 告警、95% 优先降级场景 C 并保场景 B、100% 全量切入规则兜底**。

本模块只做「从用量算档位、从档位算准入」的确定性算术，不碰数据库、不读时钟：
时间由调用方传入，桶键由 `period_key` 生成，跨天/跨月换桶由调用方决定。

刻意不做的事：
* 不做自动恢复。档位在一个桶内**只升不降**（`merge_state` 取劣），恢复依赖新桶或运维显式改行；
  PRD §11.2 的「连续 15 分钟回落 + 跨 2 个采集周期」是防抖窗口逻辑，属于后续采集器，不在本层。
* 不做换算。Token 计数由调用方（LLM 网关）给出，本层只做加法与阈值比较。
"""

from __future__ import annotations

import hashlib
from dataclasses import dataclass
from datetime import date, datetime, timezone
from typing import Literal

#: 三级熔断阈值（PRD §11.1，冻结口径，不得按实现方便调整）
TIER_WARN = 0.80
TIER_DEGRADE_C = 0.95
TIER_EXHAUSTED = 1.00

#: PRD §11 表格里的场景级 Token 预算初值。
#: 2026-12-04 重基（PRD v1.1 修订 r1）：实测推理模型单次调用 5,889 tokens
#: （其中 reasoning 4,351），原 4,500/日 一次就烧穿，故按约 4 倍量级重设为
#: B ≤ 20,000 / C ≤ 18,000（维持 C 约为 B 的 0.9 倍原比例）。
#: 真实上限落在 `agent_s2_budget_guard.token_limit`，可按周复盘调参；
#: 已存在的桶保留建桶时的旧上限，换桶（跨日/改行）才生效。
DEFAULT_SCENARIO_TOKEN_LIMIT = {"B": 20000, "C": 18000}

GuardState = Literal["NORMAL", "WARN", "DEGRADE_C", "DEGRADED_RULE_ONLY"]
ScopeKind = Literal["SCENARIO_DAY", "GLOBAL_MONTH"]

GUARD_STATES: tuple[GuardState, ...] = ("NORMAL", "WARN", "DEGRADE_C", "DEGRADED_RULE_ONLY")
_STATE_RANK = {state: rank for rank, state in enumerate(GUARD_STATES)}

#: 全局月桶的哨兵仓库（避免 NULL 参与唯一键）
GLOBAL_WAREHOUSE = "*"
#: 全局月桶的 scenario 空串（DDL 里 `chk_s2_budget_scenario` 要求）
GLOBAL_SCENARIO = ""


class BudgetError(ValueError):
    """预算域的入参/状态错误（HTTP 层映射 400/409）。"""


class BudgetKeyError(BudgetError):
    """桶键不合法（scope/warehouse/period 形态错误）。"""


def _ratio(tokens_used: int, token_limit: int) -> float:
    if token_limit <= 0:
        raise BudgetKeyError(f"token_limit 必须为正数，收到 {token_limit}")
    if tokens_used < 0:
        raise BudgetKeyError(f"tokens_used 不能为负，收到 {tokens_used}")
    return tokens_used / token_limit


def tier_state(tokens_used: int, token_limit: int) -> GuardState:
    """把用量映射到档位；边界按「达到即进入该档」处理。"""
    ratio = _ratio(tokens_used, token_limit)
    if ratio >= TIER_EXHAUSTED:
        return "DEGRADED_RULE_ONLY"
    if ratio >= TIER_DEGRADE_C:
        return "DEGRADE_C"
    if ratio >= TIER_WARN:
        return "WARN"
    return "NORMAL"


def merge_state(previous: str | None, current: GuardState) -> GuardState:
    """同一桶内档位只升不降；未知历史档位视为 NORMAL。"""
    if previous is None:
        return current
    if previous not in _STATE_RANK:
        return current
    return current if _STATE_RANK[current] >= _STATE_RANK[previous] else previous  # type: ignore[return-value]


def scenario_admission(state: str, scenario: str) -> str:
    """返回 `ALLOW` 或 `DEGRADE`：95% 只降 C、保 B；100% 两个场景都降。"""
    if scenario not in DEFAULT_SCENARIO_TOKEN_LIMIT:
        raise BudgetKeyError(f"未知场景 {scenario!r}（只支持 B / C）")
    if state == "DEGRADED_RULE_ONLY":
        return "DEGRADE"
    if state == "DEGRADE_C":
        return "DEGRADE" if scenario == "C" else "ALLOW"
    return "ALLOW"


def global_admission(state: str) -> dict[str, str]:
    """全局月桶档位对两个场景的准入（B6 签署时的接线备注）。

    PRD §11 只写了「95% 优先降级 C 保 B、100% 全量兜底」，落到全局桶上是：
    95% 起压 C、B 仍放行；100% 起两个场景都压。全局兜底不区分场景，
    因为它约束的是整月的总消耗，而场景桶只约束当天的单场景消耗。
    """
    if state == "DEGRADED_RULE_ONLY":
        return {"B": "DEGRADE", "C": "DEGRADE"}
    if state == "DEGRADE_C":
        return {"B": "ALLOW", "C": "DEGRADE"}
    return {"B": "ALLOW", "C": "ALLOW"}


def combined_admission(
    scenario_state: str, global_state: str | None, scenario: str
) -> str:
    """场景桶与全局桶取劣：任一为 `DEGRADE` 就拒绝。

    只按场景桶判断会让全局月预算失效；只按全局桶判断会让当天超支的场景继续跑。
    """
    result = scenario_admission(scenario_state, scenario)
    if global_state is not None:
        global_result = global_admission(global_state)[scenario]
        if global_result == "DEGRADE":
            result = "DEGRADE"
    return result


def period_key(scope_kind: str, at: datetime | date) -> str:
    """按作用域生成桶键：场景日 `YYYY-MM-DD`，全局月 `YYYY-MM`。"""
    if scope_kind == "SCENARIO_DAY":
        return at.strftime("%Y-%m-%d")
    if scope_kind == "GLOBAL_MONTH":
        return at.strftime("%Y-%m")
    raise BudgetKeyError(f"未知 scope_kind {scope_kind!r}")


def guard_id_for(scope_kind: str, warehouse: str, scenario: str, period: str) -> str:
    """确定性桶 ID（同桶重复建表即撞 `uq_s2_budget_scope`，便于幂等）。

    形如 `bg-` + 24 位十六进制，短到能一眼看出是预算桶，长到撞键概率可忽略。
    """
    if scope_kind not in ("SCENARIO_DAY", "GLOBAL_MONTH"):
        raise BudgetKeyError(f"未知 scope_kind {scope_kind!r}")
    if not warehouse or not period:
        raise BudgetKeyError("warehouse 与 period 不能为空")
    payload = f"{scope_kind}|{warehouse}|{scenario}|{period}"
    return "bg-" + hashlib.sha256(payload.encode("utf-8")).hexdigest()[:24]


def scope_identity(scope_kind: str, warehouse: str, scenario: str | None) -> tuple[str, str]:
    """归一化 (warehouse, scenario)：全局月桶固定哨兵，场景桶校验 scenario。"""
    if scope_kind == "GLOBAL_MONTH":
        return GLOBAL_WAREHOUSE, GLOBAL_SCENARIO
    if scope_kind == "SCENARIO_DAY":
        if scenario not in DEFAULT_SCENARIO_TOKEN_LIMIT:
            raise BudgetKeyError(f"场景桶必须指定 B 或 C，收到 {scenario!r}")
        if not warehouse:
            raise BudgetKeyError("场景桶必须指定 warehouse")
        return warehouse, scenario
    raise BudgetKeyError(f"未知 scope_kind {scope_kind!r}")


@dataclass(frozen=True)
class BudgetSnapshot:
    """一行的只读快照（HTTP 层直接序列化，不做二次计算）。"""

    guard_id: str
    scope_kind: str
    warehouse: str
    scenario: str
    period_key: str
    token_limit: int
    tokens_used: int
    state: str
    version: int

    @property
    def ratio(self) -> float:
        return round(_ratio(self.tokens_used, self.token_limit), 4)

    @property
    def remaining(self) -> int:
        return max(self.token_limit - self.tokens_used, 0)

    def admission(self) -> dict[str, str]:
        """只对场景桶有意义；全局月桶返回空字典。"""
        if self.scope_kind != "SCENARIO_DAY":
            return {}
        return {name: scenario_admission(self.state, name) for name in ("B", "C")}

    def as_dict(self) -> dict:
        return {
            "guard_id": self.guard_id,
            "scope_kind": self.scope_kind,
            "warehouse": self.warehouse,
            "scenario": self.scenario,
            "period_key": self.period_key,
            "token_limit": self.token_limit,
            "tokens_used": self.tokens_used,
            "remaining": self.remaining,
            "ratio": self.ratio,
            "state": self.state,
            "admission": self.admission(),
            "version": self.version,
        }


def build_snapshot(row: dict) -> BudgetSnapshot:
    snapshot = BudgetSnapshot(
        guard_id=str(row["guard_id"]),
        scope_kind=str(row["scope_kind"]),
        warehouse=str(row["warehouse"]),
        scenario=str(row.get("scenario") or ""),
        period_key=str(row["period_key"]),
        token_limit=int(row["token_limit"]),
        tokens_used=int(row["tokens_used"]),
        state=str(row["state"]),
        version=int(row["version"]),
    )
    # 落库的 state 必须与按存量重算的档位一致（否则说明有写入方绕过了本层）
    expected = merge_state(None, tier_state(snapshot.tokens_used, snapshot.token_limit))
    if _STATE_RANK.get(snapshot.state, -1) < _STATE_RANK[expected]:
        raise BudgetError(
            "预算行档位低于按用量重算的档位："
            f"state={snapshot.state}, expected_at_least={expected}, "
            f"used={snapshot.tokens_used}/{snapshot.token_limit}"
        )
    return snapshot


def utcnow() -> datetime:
    return datetime.now(timezone.utc)
