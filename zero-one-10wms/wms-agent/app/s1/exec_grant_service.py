"""M3 执行票据的**签发闸**：先看能力开没开，再看策略漂没漂，最后才签。

这个模块补的是一条断链：`S1ExecGrantSigner`（`app/s1/exec_grant.py`）能签，
Java 侧 `S1ExecGrantVerifier` 能验，但**没有任何生产代码签发过票据**；
`policy_guard.check_policy` 与 `repository.list_capability_modes` 同样只有单测引用。
结果是「策略漂移必须重新决策」这条设计约束在执行链路上无处生效。

约定三件事：

1. **只有 `live` 才签票**。`dry_run` 与 `disabled` 一律拒绝——dry_run 的意义是
   「照走全链路但不落库」，它不需要、也不该拿到一张能在 Java 侧换出真实写入的票据。
2. **策略哈希不一致就不签**。签票意味着「按这个决策去动真钱」，决策时看到的策略快照
   与签发时算出来的当前策略不一致，唯一正确的动作是回到决策层重新判一次（REDECIDE）。
3. **拒绝要说清是哪一关**。拒绝码只有三类：模式没开、策略变了、模式读不出来。
   把三者混成一个 `RuntimeError` 会让排障退化成翻日志。

调用方（评审会放行后才接线）应当是「决策 → 签发 → 调用 Java 写端点」这条链的中间环节，
目前刻意没有调用者：M3 live 未放行，接线等于给一条关不掉的路由开闸。
"""

from __future__ import annotations

from dataclasses import dataclass
from typing import Callable, Iterable, Mapping

from .exec_grant import IssuedExecGrant, S1ExecGrantSigner
from .policy_guard import check_policy

MODE_LIVE = "live"
MODE_DRY_RUN = "dry_run"
MODE_DISABLED = "disabled"
KNOWN_MODES = (MODE_DISABLED, MODE_DRY_RUN, MODE_LIVE)

CODE_MODE_NOT_LIVE = "MODE_NOT_LIVE"
CODE_MODE_UNAVAILABLE = "MODE_UNAVAILABLE"
CODE_POLICY_CHANGED = "POLICY_CHANGED"
CODE_INVALID_ACTION = "INVALID_ACTION"


class ExecGrantIssuanceRefused(RuntimeError):
    """签发被拒。`code` 是机器可判断的拒绝原因，`detail` 是给人看的说明。"""

    def __init__(self, code: str, detail: str, *, execution_mode: str = "") -> None:
        super().__init__(detail)
        self.code = code
        self.detail = detail
        self.execution_mode = execution_mode


@dataclass(frozen=True)
class IssuedForAction:
    """一次成功签发的产物：票据 + 签发时读到的模式。"""

    token: str
    claims: dict[str, object]
    execution_mode: str


def _normalise(value: object) -> str:
    return value.strip() if isinstance(value, str) else ""


def _lookup(modes: Mapping[str, str], action_code: str) -> object:
    """先按原样查，再按大小写不敏感查——动作码在库里可能写成 `outsource_call`。"""
    if action_code in modes:
        return modes[action_code]
    lowered = action_code.lower()
    for key, value in modes.items():
        if isinstance(key, str) and key.strip().lower() == lowered:
            return value
    return None


def _resolve_mode(raw_mode: object) -> str:
    normalised = _normalise(raw_mode).lower()
    for known in KNOWN_MODES:
        if normalised == known:
            return known
    return ""


class S1ExecGrantService:
    """把「能力模式 → 策略校验 → 签票」串成一道闸。

    `modes_provider` 返回 `{action_code: execution_mode}`（见
    `repository.list_capability_modes()`）。读不到模式时**默认拒绝**，
    而不是默认放行——读不到等于不知道开没开。
    """

    def __init__(
        self,
        *,
        signer: S1ExecGrantSigner,
        modes_provider: Callable[[], Mapping[str, str]],
        default_mode: str = MODE_DISABLED,
    ) -> None:
        if not isinstance(default_mode, str) or default_mode not in KNOWN_MODES:
            raise ValueError(f"default_mode 必须是 {KNOWN_MODES} 之一")
        self._signer = signer
        self._modes_provider = modes_provider
        self._default_mode = default_mode

    def execution_mode(self, action_code: str) -> str:
        """读 `action_code` 的当前模式。白名单外、读失败、返回值不认识，一律按默认值（disabled）。"""
        normalised = _normalise(action_code)
        if not normalised:
            return self._default_mode
        try:
            modes = self._modes_provider() or {}
        except Exception:  # noqa: BLE001 - 读不到模式不能把异常抛给调用方当"放行"
            return self._default_mode
        if not isinstance(modes, Mapping):
            return self._default_mode
        mode = _resolve_mode(_lookup(modes, normalised))
        return mode or self._default_mode

    def issue(
        self,
        *,
        execution_id: str,
        action_code: str,
        warehouse: str,
        decided_policy_hash: str,
        current_policy_hash: str,
        cus_codes: Iterable[str] | None = None,
        entity_ids: Iterable[str] | None = None,
        now: int | None = None,
        jti: str | None = None,
    ) -> IssuedForAction:
        normalised_action = _normalise(action_code)
        if not normalised_action:
            raise ExecGrantIssuanceRefused(CODE_INVALID_ACTION, "action_code 不能为空")

        try:
            modes = self._modes_provider() or {}
        except Exception as exc:  # noqa: BLE001
            raise ExecGrantIssuanceRefused(
                CODE_MODE_UNAVAILABLE, f"读不到能力开关，拒绝签发：{exc}"
            ) from exc
        if not isinstance(modes, Mapping):
            raise ExecGrantIssuanceRefused(
                CODE_MODE_UNAVAILABLE, "能力开关返回的不是映射，拒绝签发"
            )

        raw_mode = _normalise(_lookup(modes, normalised_action))
        mode = _resolve_mode(raw_mode)
        if not mode:
            raise ExecGrantIssuanceRefused(
                CODE_MODE_UNAVAILABLE,
                f"动作 {normalised_action} 没有登记执行模式（当前值 {raw_mode or '空'}），拒绝签发",
            )
        if mode != MODE_LIVE:
            raise ExecGrantIssuanceRefused(
                CODE_MODE_NOT_LIVE,
                f"动作 {normalised_action} 当前为 {mode}，只有 live 才签发执行票据",
                execution_mode=mode,
            )

        verdict = check_policy(
            decided_hash=decided_policy_hash,
            current_hash=current_policy_hash,
            execution_mode=mode,
        )
        if not verdict.allowed:
            raise ExecGrantIssuanceRefused(
                CODE_POLICY_CHANGED,
                f"策略在决策后发生变化（{verdict.code}），必须重新决策后再签发",
                execution_mode=mode,
            )

        issued: IssuedExecGrant = self._signer.issue(
            execution_id=execution_id,
            action_code=normalised_action,
            warehouse=warehouse,
            cus_codes=cus_codes,
            entity_ids=entity_ids,
            now=now,
            jti=jti,
        )
        return IssuedForAction(
            token=issued.token,
            claims=issued.claims,
            execution_mode=mode,
        )
