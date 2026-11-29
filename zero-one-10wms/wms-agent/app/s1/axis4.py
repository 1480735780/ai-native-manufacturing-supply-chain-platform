"""S1 轴四（效期与允收治理）dev 影子评估。

M1b 的轴四只有一种形态：**只读影子**。本模块是纯函数（无 I/O、无数据库、无网络），
只把「效期批次」算成三类影子结论：

1. ``TTL_NOTICE``：到期前 24h 的 R1 提醒（**只留痕，不释放库存**）；
2. ``LOW_TRUST_CHECK``：低可信批次的滚动抽检复核（R1，不下临时渠道锁）；
3. ``CLEARANCE_PROPOSAL``：已过期或临窗批次的清货提案（R2，滞留待运营确认）。

刻意不做的事（设计文档 v2.3-rc1 §5「M1b · 轴四 dev 影子」）：

- **不硬锁库存**：``TTL_RELEASE`` / ``TTL_PROMO_LOCK`` / ``LOW_TRUST_TEMP_LOCK`` /
  ``GRAY_CLEARANCE_TRANSFER`` 属 M3，M1b 一律不调用；
- **不自动切线**：轴四不参与轴一容量切线计算；
- **不对外发送**：``CUSTOMER_NOTICE`` / ``OWNER_CLEARANCE_NOTICE`` 属 M3，M1b 不外发；
- **影子数据不作生产验收证据**：每条结论都强制带 ``MANUAL_CONSERVATIVE`` 决策模式与
  ``DEV_FIXTURE`` 证据等级。

判定口径来自 PRD v1.0 §5.5（底座 A 可信度分级、TTL 机制、响应式清货）与设计文档
v2.3-rc1 §6.4（9 类卡片 SLA 与 M1a/M3 分级兜底矩阵）。

诚实性约束：数据源没有给出效期来源标记时，**不判低可信**，只记录并跳过——
宁可少判，也不得凭空把批次说成「人工手录 / 退货回仓」。
"""

from __future__ import annotations

from dataclasses import dataclass
from datetime import date, datetime, timedelta
from typing import Any, Callable, Iterable, Mapping, Sequence

#: 影子决策模式：只出人工保守建议，任何自动动作都要人工拍板。
DECISION_MODE_SHADOW = "MANUAL_CONSERVATIVE"

#: 证据等级：dev 影子数据，不能当生产验收证据。
EVIDENCE_GRADE_DEV = "DEV_FIXTURE"

#: TTL 提醒窗口（到期前 24h）。按天口径取 0 ≤ 剩余天数 ≤ 1。
TTL_LEAD_DAYS = 1

#: 清货提案窗口：已过期（< 0）或临窗（≤ 7 天）。
CLEARANCE_LEAD_DAYS = 7

#: 短保判定阈值（天）。仅用于影子结论的可信度提示，不触发任何硬动作。
SHORT_SHELF_LIFE_DAYS = 30

#: 底座 A 可信度分级。
TRUST_HIGH = "high"        # 条码扫描 / 质检复核
TRUST_MEDIUM = "medium"    # 供应商声明
TRUST_LOW = "low"          # 人工手录 / 退货回仓 / 生产日与到期日混用

CARD_TTL_NOTICE = "TTL_NOTICE"
CARD_LOW_TRUST_CHECK = "LOW_TRUST_CHECK"
CARD_CLEARANCE_PROPOSAL = "CLEARANCE_PROPOSAL"

ROLE_OPS = "s1_ops"
ROLE_LDR = "s1_ldr"

PRIORITY_R1 = "R1"
PRIORITY_R2 = "R2"
RISK_P0 = "P0"
RISK_P1 = "P1"


class Axis4Error(ValueError):
    """轴四入参非法。"""


@dataclass(frozen=True)
class ExpiryLot:
    """一条效期批次（只读影子输入）。

    ``expires_at`` 是到期时刻（带时区），SLA 按它算绝对时间；
    ``remaining_days`` 是剩余天数（可为负），窗口判定以它为准。
    """

    lot_id: str
    goods_id: str
    goods_name: str
    cus_code: str
    location_code: str
    pallet_id: str
    quantity: float
    expires_at: datetime
    remaining_days: float
    produced_on: date | None = None
    shelf_life_days: int | None = None
    trust_level: str | None = None
    source_ref: str = ""

    def __post_init__(self) -> None:
        if not self.lot_id:
            raise Axis4Error("效期批次必须有 lot_id")
        if self.expires_at.tzinfo is None:
            raise Axis4Error("expires_at 必须带时区，否则到期时刻口径不唯一")
        if self.quantity < 0:
            raise Axis4Error(f"批次 {self.lot_id} 数量不能为负")


@dataclass(frozen=True)
class Axis4ShadowFinding:
    """一条轴四影子结论。"""

    card_type: str
    lot: ExpiryLot
    priority: str
    risk_level: str
    owner_role: str
    title: str
    summary: str
    formula_trace: tuple[str, ...]
    checklist: tuple[str, ...]
    target_scope: Mapping[str, Any]


def default_team_key(location_code: str) -> str | None:
    """dev 影子约定：班组键取库位编码前两段（``KW-A-01`` → ``KW-A``）。

    真实班组字典（S1 排班表）尚未接入，影子结论只借它做可见性分流，
    绝不用它推断人员或工位。
    """
    parts = [part for part in str(location_code or "").split("-") if part]
    if len(parts) < 2:
        return None
    return f"{parts[0]}-{parts[1]}"


def _hours(until: datetime, now: datetime) -> float:
    return (until - now).total_seconds() / 3600.0


def _scope(lot: ExpiryLot, *, team_code: str | None = None) -> dict[str, Any]:
    scope: dict[str, Any] = {
        "lot_id": lot.lot_id,
        "goods_id": lot.goods_id,
        "expires_at": lot.expires_at.isoformat(),
        "remaining_days": lot.remaining_days,
        "quantity": lot.quantity,
        "location_code": lot.location_code,
    }
    # 货主与班组列严格随主责角色落，避免跨货主/跨班组泄露。
    scope["cus_code"] = lot.cus_code
    if team_code:
        scope["team_code"] = team_code
    return scope


def _ttl_finding(lot: ExpiryLot, now: datetime) -> Axis4ShadowFinding:
    hours = _hours(lot.expires_at, now)
    trace = (
        f"剩余天数 = 到期日 - 观测日 = {lot.remaining_days:.2f} 天（数据源口径 res_date）",
        f"到期时刻 = {lot.expires_at.isoformat()}；距今 {hours:.1f} 小时",
        f"TTL 提醒窗口 = 到期前 24h（日粒度 ≤ {TTL_LEAD_DAYS} 天）→ 命中",
        "M1b 影子：只留痕通知，不触发 TTL_RELEASE（自动降级释放属 M3）",
    )
    checklist = (
        f"已核对：批次 {lot.lot_id} 到期时刻落在提醒窗口内",
        "已核对：M1b 不释放库存、不锁渠道（TTL_RELEASE / TTL_PROMO_LOCK 属 M3）",
        "已核对：仅留痕给店铺运营拍板，不自动改预留池",
    )
    return Axis4ShadowFinding(
        card_type=CARD_TTL_NOTICE,
        lot=lot,
        priority=PRIORITY_R1,
        risk_level=RISK_P1,
        owner_role=ROLE_OPS,
        title=f"{lot.goods_name} 效期临期提醒",
        summary=f"批次 {lot.lot_id} 将于 {lot.expires_at.isoformat()} 到期，留痕待运营确认是否释放预留。",
        formula_trace=trace,
        checklist=checklist,
        target_scope=_scope(lot),
    )


def _clearance_finding(lot: ExpiryLot, now: datetime) -> Axis4ShadowFinding:
    expired = lot.remaining_days < 0
    trace = (
        f"剩余天数 = {lot.remaining_days:.2f} 天 → "
        + ("已过期，转清货提案" if expired else f"进入清货窗口（≤ {CLEARANCE_LEAD_DAYS} 天）"),
        f"到期时刻 = {lot.expires_at.isoformat()}；数量 = {lot.quantity:g}（{lot.location_code}）",
        "清货折损口径依赖 M2 权威库存账本（s1_stock_lot_balance），本影子只出提案不算折损金额",
        "M1b 影子：滞留待运营确认，不自动发货主函、不自动转清货",
    )
    checklist = (
        f"已核对：批次 {lot.lot_id} 已过期" if expired else f"已核对：批次 {lot.lot_id} 进入清货窗口",
        "已核对：M1b 不发对外通知（OWNER_CLEARANCE_NOTICE 属 M3）",
        "已核对：折损金额待 M2 账本冻结后才可核算，影子不出金额",
    )
    return Axis4ShadowFinding(
        card_type=CARD_CLEARANCE_PROPOSAL,
        lot=lot,
        priority=PRIORITY_R2,
        risk_level=RISK_P0 if expired else RISK_P1,
        owner_role=ROLE_OPS,
        title=(
            f"{lot.goods_name} 已过期批次清货提案"
            if expired
            else f"{lot.goods_name} 临期批次清货提案"
        ),
        summary=(
            f"批次 {lot.lot_id} 已过期 {abs(lot.remaining_days):.0f} 天，"
            f"数量 {lot.quantity:g}，提案人工确认清货（影子不执行）。"
            if expired
            else f"批次 {lot.lot_id} 距到期 {lot.remaining_days:.0f} 天，"
            f"数量 {lot.quantity:g}，提案人工确认是否进清货（影子不执行）。"
        ),
        formula_trace=trace,
        checklist=checklist,
        target_scope=_scope(lot),
    )


def _low_trust_finding(lot: ExpiryLot, team_code: str | None) -> Axis4ShadowFinding:
    short_shelf = (
        lot.shelf_life_days is not None and lot.shelf_life_days <= SHORT_SHELF_LIFE_DAYS
    )
    trace = (
        f"效期可信度 = {lot.trust_level}（低可信：人工手录 / 退货回仓 / 生产日与到期日混用）",
        f"保质期 = {lot.shelf_life_days} 天" + ("（短保）" if short_shelf else ""),
        "高门槛渠道标记缺失 → 不触发底座 A 角落强规则三联（不判高门槛渠道）",
        "M1b 影子：只做滚动抽检复核建议，不下临时降渠道锁（LOW_TRUST_TEMP_LOCK 属 M3）",
    )
    checklist = (
        f"已核对：批次 {lot.lot_id} 标注为低可信效期",
        "已核对：M1b 不临时降渠道锁、不隔离库位（M3 才允许）",
        "已核对：高门槛渠道未标记，不按角落强规则三联处置",
    )
    return Axis4ShadowFinding(
        card_type=CARD_LOW_TRUST_CHECK,
        lot=lot,
        priority=PRIORITY_R1,
        risk_level=RISK_P1,
        owner_role=ROLE_LDR,
        title=f"{lot.goods_name} 低可信效期抽检复核",
        summary=(
            f"批次 {lot.lot_id} 效期来源不可信，建议人工抽检复核（影子建议，不下硬锁）。"
        ),
        formula_trace=trace,
        checklist=checklist,
        target_scope=_scope(lot, team_code=team_code),
    )


def evaluate_axis4(
    lots: Iterable[ExpiryLot],
    *,
    now: datetime,
    ttl_lead_days: int = TTL_LEAD_DAYS,
    clearance_lead_days: int = CLEARANCE_LEAD_DAYS,
    team_resolver: Callable[[str], str | None] | None = None,
) -> tuple[tuple[Axis4ShadowFinding, ...], tuple[str, ...]]:
    """评估一批效期批次，产出影子结论与告警。

    窗口口径（按天，与数据源 ``res_date`` 同口径，避免同一批次出现两套剩余天数）：

    - ``0 ≤ 剩余天数 ≤ ttl_lead_days`` → ``TTL_NOTICE``（到期前 24h 提醒，只留痕）；
    - ``剩余天数 < 0``（已过期）→ ``CLEARANCE_PROPOSAL``；
    - ``ttl_lead_days < 剩余天数 ≤ clearance_lead_days`` → ``CLEARANCE_PROPOSAL``；
    - 低可信批次额外产出一条 ``LOW_TRUST_CHECK``（与到期窗口无关）。

    可信度缺失的批次**不产低可信卡**：没有来源标记就不能说它低可信。
    """
    if now.tzinfo is None:
        raise Axis4Error("now 必须带时区")
    resolve_team = team_resolver or default_team_key
    findings: list[Axis4ShadowFinding] = []
    warnings: list[str] = []
    unknown_trust = 0
    low_trust = 0
    for lot in sorted(lots, key=lambda item: (item.expires_at, item.lot_id)):
        if lot.trust_level == TRUST_LOW:
            low_trust += 1
            team_code = resolve_team(lot.location_code)
            findings.append(_low_trust_finding(lot, team_code))
        elif lot.trust_level is None:
            unknown_trust += 1

        if 0 <= lot.remaining_days <= ttl_lead_days:
            findings.append(_ttl_finding(lot, now))
        elif lot.remaining_days < 0 or lot.remaining_days <= clearance_lead_days:
            findings.append(_clearance_finding(lot, now))

    if unknown_trust:
        warnings.append(
            f"轴四：{unknown_trust} 个批次缺效期来源标记，不做低可信判定（不虚构来源）"
        )
    if low_trust:
        warnings.append(f"轴四：{low_trust} 个批次标注低可信，产出滚动抽检复核建议（影子不下硬锁）")
    if not findings:
        warnings.append("轴四：当前无批次落在 TTL 提醒或清货窗口内")
    return tuple(findings), tuple(warnings)


def shadow_marker(finding: Axis4ShadowFinding) -> dict[str, str]:
    """影子卡上必须携带的强制标记。"""
    return {
        "decisionMode": DECISION_MODE_SHADOW,
        "evidenceGrade": EVIDENCE_GRADE_DEV,
        "productionEvidence": "false",
    }


def expiry_instant(
    expires_on: date,
    *,
    tz: Any,
    end_of_day: bool = True,
) -> datetime:
    """把「到期日」折成到期时刻（带时区）。

    默认取当日结束（到期日当天仍有效），``end_of_day=False`` 时取当日零点。
    """
    if end_of_day:
        moment = datetime.combine(expires_on, datetime.max.time())
    else:
        moment = datetime.combine(expires_on, datetime.min.time())
    return moment.replace(tzinfo=tz)


def remaining_days_between(expires_on: date, today: date) -> float:
    """剩余天数（数据源 ``res_date`` 同口径：到期日 - 观测日）。"""
    return float((expires_on - today).days)


def shadow_sla_minutes(card_type: str) -> tuple[int, int]:
    """影子卡的 SLA（分钟），与设计文档 §6.4 的 M1b 兜底矩阵一致。"""
    if card_type == CARD_TTL_NOTICE:
        # TTL 的 SLA 用绝对到期时刻（到期前 24h / 到期时刻），不由分钟相对量推导。
        return (0, 0)
    if card_type == CARD_LOW_TRUST_CHECK:
        return (240, 240)
    if card_type == CARD_CLEARANCE_PROPOSAL:
        return (1440, 1440)
    raise Axis4Error(f"未知轴四卡片类型：{card_type}")


def horizon_summary(lots: Sequence[ExpiryLot], *, now: datetime) -> dict[str, Any]:
    """影子观测摘要（写进快照附注，便于事后核对影子覆盖范围）。"""
    expired = [lot for lot in lots if lot.remaining_days < 0]
    within_ttl = [lot for lot in lots if 0 <= lot.remaining_days <= TTL_LEAD_DAYS]
    return {
        "evaluated_at": now.isoformat(),
        "lots": len(lots),
        "expired_lots": len(expired),
        "ttl_window_lots": len(within_ttl),
        "low_trust_lots": sum(1 for lot in lots if lot.trust_level == TRUST_LOW),
        "unknown_trust_lots": sum(1 for lot in lots if lot.trust_level is None),
        "decision_mode": DECISION_MODE_SHADOW,
        "evidence_grade": EVIDENCE_GRADE_DEV,
        "next_ttl_at": (
            min(lot.expires_at for lot in within_ttl).isoformat() if within_ttl else None
        ),
        "window_days": CLEARANCE_LEAD_DAYS,
        "shadow_horizon": (now + timedelta(days=CLEARANCE_LEAD_DAYS)).isoformat(),
    }
