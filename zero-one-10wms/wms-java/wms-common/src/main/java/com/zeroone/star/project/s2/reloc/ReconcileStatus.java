package com.zeroone.star.project.s2.reloc;

import java.util.Collections;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/**
 * 移库草稿的对账状态（{@code wm_s2_relocation_draft.reconcile_status}）。
 *
 * <p>{@code PENDING} 是初始态；人工核实后可以转 {@code OK}，也可以标 {@code MANUAL_VERIFIED} 后再确认成
 * {@code OK}；一旦判定 {@code DRIFT_FROZEN} 就冻结在那一格，等人工处置完再改
 * {@code status}，不靠对账状态反向驱动。跃迁表同样 <b>待业务签署</b>。</p>
 */
public enum ReconcileStatus {

    PENDING,
    MANUAL_VERIFIED,
    OK,
    DRIFT_FROZEN;

    private static final Map<ReconcileStatus, Set<ReconcileStatus>> NEXT = new HashMap<>();

    static {
        NEXT.put(PENDING, EnumSet.of(MANUAL_VERIFIED, OK, DRIFT_FROZEN));
        NEXT.put(MANUAL_VERIFIED, EnumSet.of(OK));
        NEXT.put(OK, Collections.<ReconcileStatus>emptySet());
        NEXT.put(DRIFT_FROZEN, Collections.<ReconcileStatus>emptySet());
    }

    public boolean canTransitionTo(ReconcileStatus target) {
        return target != null && target != this && NEXT.get(this).contains(target);
    }

    public boolean isTerminal() {
        return NEXT.get(this).isEmpty();
    }

    public static ReconcileStatus of(String raw) {
        if (raw == null || raw.trim().isEmpty()) {
            return null;
        }
        String normalized = raw.trim().toUpperCase();
        for (ReconcileStatus status : values()) {
            if (status.name().equals(normalized)) {
                return status;
            }
        }
        return null;
    }
}
