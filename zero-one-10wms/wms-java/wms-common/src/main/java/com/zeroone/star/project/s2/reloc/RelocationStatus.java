package com.zeroone.star.project.s2.reloc;

import java.util.Collections;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/**
 * 移库腾位草稿的状态机（v2.2 §2.6 的 {@code wm_s2_relocation_draft.status}）。
 *
 * <p>DDL 只给了六个取值、没有给跃迁；下表按语义推导，<b>仍需业务签署</b>：</p>
 * <ul>
 *   <li>{@code PREPARED} 是唯一可取消的状态——一旦下发就不再允许单边撤销，否则会和已发出的移库指令打架；</li>
 *   <li>{@code DISPATCHED} 只能走向 {@code DONE} 或 {@code PARTIAL_FAILED}；</li>
 *   <li>{@code PARTIAL_FAILED} 允许再试一次收敛到 {@code DONE}，也允许人工裁定为 {@code FAILED_FINAL}；</li>
 *   <li>{@code DONE} / {@code CANCELLED} / {@code FAILED_FINAL} 是终态，不允许任何出边。</li>
 * </ul>
 */
public enum RelocationStatus {

    PREPARED,
    DISPATCHED,
    DONE,
    CANCELLED,
    PARTIAL_FAILED,
    FAILED_FINAL;

    private static final Map<RelocationStatus, Set<RelocationStatus>> NEXT = new HashMap<>();

    static {
        NEXT.put(PREPARED, EnumSet.of(DISPATCHED, CANCELLED));
        NEXT.put(DISPATCHED, EnumSet.of(DONE, PARTIAL_FAILED));
        NEXT.put(PARTIAL_FAILED, EnumSet.of(DONE, FAILED_FINAL));
        NEXT.put(DONE, Collections.<RelocationStatus>emptySet());
        NEXT.put(CANCELLED, Collections.<RelocationStatus>emptySet());
        NEXT.put(FAILED_FINAL, Collections.<RelocationStatus>emptySet());
    }

    public static Set<RelocationStatus> cancellable() {
        return Collections.unmodifiableSet(EnumSet.of(PREPARED));
    }

    public static Set<RelocationStatus> terminal() {
        return Collections.unmodifiableSet(EnumSet.of(DONE, CANCELLED, FAILED_FINAL));
    }

    public boolean canTransitionTo(RelocationStatus target) {
        return target != null && target != this && NEXT.get(this).contains(target);
    }

    public boolean isTerminal() {
        return terminal().contains(this);
    }

    public static RelocationStatus of(String raw) {
        if (raw == null || raw.trim().isEmpty()) {
            return null;
        }
        String normalized = raw.trim().toUpperCase();
        for (RelocationStatus status : values()) {
            if (status.name().equals(normalized)) {
                return status;
            }
        }
        return null;
    }

    /** 仅用于诊断：把每个状态的出边写成可读串。 */
    public static String describe() {
        StringBuilder sb = new StringBuilder();
        for (RelocationStatus status : values()) {
            sb.append(status.name()).append("->").append(NEXT.get(status)).append("; ");
        }
        return sb.toString();
    }
}
