package com.zeroone.star.project.s2.uptask;

import java.util.Collections;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

/**
 * <p>
 * {@code wm_up_task.status} 的十个取值与允许跃迁。
 * </p>
 *
 * <p>
 * v2.1 §2.4 只给了状态字符串清单（{@code CREATED | DATA_MISSING |
 * DIRECT_DISPATCH_READY | RESERVED | WAIT_CAPACITY | IN_PROGRESS |
 * CONFLICT_PENDING | COMPLETED | CANCELLED | EXPIRED}），<b>没给跃迁表</b>。
 * 这里的跃迁是按文档语义推导的最小集，落库前需业务签署；改这张表必须同步
 * {@code WmUpTaskMySqlIT} 的 {@code transitionMatrixMatchesSpec}。
 * </p>
 *
 * <p>
 * 三条不变量：① 终态（{@link #isTerminal()}）不再出边；② 不自环；③ 只能沿表内边前进，
 * 因此 {@code CREATED} 不能直接跳到 {@code COMPLETED}——上架完成必须经过
 * {@code IN_PROGRESS}，这样「谁把任务做完了」才有据可查。
 * </p>
 *
 * @author S2-M0a
 */
public enum UpTaskStatus {

    /** 已建任务，尚未判决数据是否够用。 */
    CREATED,

    /** 软判据缺失（客户/批次等），等补齐后才能排储位。 */
    DATA_MISSING,

    /** 直发直取：不占储位、不建预占，可直接下发给作业。 */
    DIRECT_DISPATCH_READY,

    /** 已拿到物理储位预占。 */
    RESERVED,

    /** 预占失败或容量不足，等待释放。 */
    WAIT_CAPACITY,

    /** 作业中。 */
    IN_PROGRESS,

    /** 冲突待人工裁定（重复上架、数量不符等）。 */
    CONFLICT_PENDING,

    /** 完成。 */
    COMPLETED,

    /** 取消。 */
    CANCELLED,

    /** 过期（超时未作业，由 Stale 扫描置位）。 */
    EXPIRED;

    private static final Map<UpTaskStatus, Set<UpTaskStatus>> ALLOWED = new EnumMap<>(UpTaskStatus.class);

    static {
        ALLOWED.put(CREATED, EnumSet.of(DATA_MISSING, DIRECT_DISPATCH_READY, RESERVED,
                WAIT_CAPACITY, IN_PROGRESS, CANCELLED, EXPIRED));
        ALLOWED.put(DATA_MISSING, EnumSet.of(DIRECT_DISPATCH_READY, RESERVED, CANCELLED, EXPIRED));
        ALLOWED.put(DIRECT_DISPATCH_READY, EnumSet.of(IN_PROGRESS, CANCELLED, EXPIRED));
        ALLOWED.put(RESERVED, EnumSet.of(IN_PROGRESS, WAIT_CAPACITY, CONFLICT_PENDING, CANCELLED, EXPIRED));
        ALLOWED.put(WAIT_CAPACITY, EnumSet.of(RESERVED, CANCELLED, EXPIRED));
        ALLOWED.put(IN_PROGRESS, EnumSet.of(COMPLETED, CONFLICT_PENDING, CANCELLED));
        ALLOWED.put(CONFLICT_PENDING, EnumSet.of(IN_PROGRESS, COMPLETED, CANCELLED));
        ALLOWED.put(COMPLETED, EnumSet.noneOf(UpTaskStatus.class));
        ALLOWED.put(CANCELLED, EnumSet.noneOf(UpTaskStatus.class));
        ALLOWED.put(EXPIRED, EnumSet.noneOf(UpTaskStatus.class));
    }

    public boolean isTerminal() {
        return this == COMPLETED || this == CANCELLED || this == EXPIRED;
    }

    /** 是否允许从本状态跃迁到 {@code next}（含「不得自环」「终态不得出边」两条）。 */
    public boolean canMoveTo(UpTaskStatus next) {
        if (next == null || next == this) {
            return false;
        }
        Set<UpTaskStatus> allowed = ALLOWED.get(this);
        return allowed != null && allowed.contains(next);
    }

    /** 本状态的全部合法后继（只读，供状态机自测与文档核对使用）。 */
    public Set<UpTaskStatus> successors() {
        Set<UpTaskStatus> allowed = ALLOWED.get(this);
        return allowed == null ? Collections.<UpTaskStatus>emptySet() : Collections.unmodifiableSet(allowed);
    }

    /**
     * 严格解析数据库/调用方给的字符串。
     *
     * @throws UpTaskException 400 {@code UP_TASK_STATUS_UNKNOWN}
     */
    public static UpTaskStatus parse(String raw) {
        if (raw == null || raw.trim().isEmpty()) {
            throw new UpTaskException(400, "UP_TASK_STATUS_UNKNOWN", "任务状态为空");
        }
        String normalized = raw.trim().toUpperCase();
        for (UpTaskStatus status : values()) {
            if (status.name().equals(normalized)) {
                return status;
            }
        }
        throw new UpTaskException(400, "UP_TASK_STATUS_UNKNOWN", "未知任务状态: " + raw);
    }
}
