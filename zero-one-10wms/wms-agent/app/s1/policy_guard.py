"""执行前瞬间复核 `policy_hash`：策略变了就必须重新决策，不能拿旧结论去执行。

设计文档 §6.5 的 `HardRuleGateway` 是双态的：决策时算一次 `policy_hash`，
执行前再用**当前**策略算一次。两次不一致时 fail-closed，返回
`9996 POLICY_CHANGED_REDECIDE`，而不是继续执行。

这里只做那一件事：比较两个 hash。它不重算策略、不读库，因此可以
被任何执行入口复用，也能在没有 PG 的环境里被单测覆盖。
"""

from __future__ import annotations

import dataclasses
import enum

CODE_POLICY_CHANGED = 9996
CODE_POLICY_MISSING = 9996 # 复用同一码：缺失同样要重新决策，理由见 message

MODE_LIVE = "live"


class GuardVerdict(str, enum.Enum):
    PASS = "pass"
    REDECIDE = "redecide"


@dataclasses.dataclass(frozen=True)
class PolicyGuardResult:
    verdict: GuardVerdict
    code: int | None
    message: str
    decided_hash: str
    current_hash: str

    @property
    def allowed(self) -> bool:
        return self.verdict is GuardVerdict.PASS


class PolicyChangedError(RuntimeError):
    """策略在决策与执行之间发生了变化，必须重新决策。"""

    def __init__(self, result: PolicyGuardResult) -> None:
        super().__init__(f"{result.code} {result.message}")
        self.code = result.code
        self.message = result.message
        self.decided_hash = result.decided_hash
        self.current_hash = result.current_hash


def _normalise(value: str | None) -> str:
    return (value or "").strip().lower()


def check_policy(
    *,
    decided_hash: str | None,
    current_hash: str | None,
    execution_mode: str = MODE_LIVE,
) -> PolicyGuardResult:
    """比较决策时与执行前的策略指纹。

    `execution_mode` 不是 live 时（dry_run / disabled）**不拦**：
    演练本来就要能拿旧结论跑一遍看会发生什么，拦住它等于让演练失去意义。
    但结果里仍然如实带出两个 hash，调用方可以自己决定要不要告警。
    """
    decided = _normalise(decided_hash)
    current = _normalise(current_hash)

    if not decided or not current:
        missing = "决策" if not decided else "当前"
        return PolicyGuardResult(
            verdict=GuardVerdict.REDECIDE,
            code=CODE_POLICY_MISSING,
            message=f"{missing}策略指纹缺失，不能证明策略未变",
            decided_hash=decided,
            current_hash=current,
        )

    if decided == current:
        return PolicyGuardResult(
            verdict=GuardVerdict.PASS,
            code=None,
            message="策略未变",
            decided_hash=decided,
            current_hash=current,
        )

    if _normalise(execution_mode) != MODE_LIVE:
        return PolicyGuardResult(
            verdict=GuardVerdict.PASS,
            code=None,
            message="策略已变，但当前不是 live 模式，不拦截演练",
            decided_hash=decided,
            current_hash=current,
        )

    return PolicyGuardResult(
        verdict=GuardVerdict.REDECIDE,
        code=CODE_POLICY_CHANGED,
        message="策略在决策后发生变化，必须重新决策",
        decided_hash=decided,
        current_hash=current,
    )


def require_policy(
    *,
    decided_hash: str | None,
    current_hash: str | None,
    execution_mode: str = MODE_LIVE,
) -> PolicyGuardResult:
    """`check_policy` 的抛错版本，给执行入口直接用。"""
    result = check_policy(
        decided_hash=decided_hash,
        current_hash=current_hash,
        execution_mode=execution_mode,
    )
    if not result.allowed:
        raise PolicyChangedError(result)
    return result
