package com.zeroone.star.project.s1.event;

/**
 * <p>
 * 描述：S1 作业状态事件字典（与 {@code wm_ops_state_event} 列取值一一对应）
 * </p>
 * <p>
 * 这里刻意用常量而不是枚举：列本身是 VARCHAR，历史数据与外部脚本可能写入
 * 尚未登记的取值，用 String 存储 + 常量比对才不会在反序列化时直接炸掉。
 * </p>
 * <p>版权：&copy;01星球</p>
 *
 * @author S1
 * @version 1.0.0
 */
public final class S1EventType {

    private S1EventType() {
    }

    /**
     * 工序阶段
     */
    public static final class Stage {
        /** 任务确认（下架任务领取/确认） */
        public static final String TASK_CONFIRM = "TASK_CONFIRM";
        /** 下架作业 */
        public static final String DOWN_PICK = "DOWN_PICK";
        /** 装车复核 */
        public static final String LOAD_RECHECK = "LOAD_RECHECK";
        /** 回单收货 */
        public static final String RETURN_RECEIPT = "RETURN_RECEIPT";

        private Stage() {
        }
    }

    /**
     * 状态动作
     */
    public static final class Action {
        public static final String CREATED = "CREATED";
        public static final String ASSIGNED = "ASSIGNED";
        public static final String STARTED = "STARTED";
        public static final String COMPLETED = "COMPLETED";
        /** 撤销：撤销后同一实体同工序重新作业必须递增 attempt_seq */
        public static final String REVERTED = "REVERTED";

        private Action() {
        }
    }

    /**
     * 实体类型（对应真实业务表）
     */
    public static final class EntityType {
        /** 出库下架任务行 wm_om_qm_i */
        public static final String WM_OM_QM_I = "WM_OM_QM_I";
        /** 下架拣货明细 wm_to_down_goods */
        public static final String WM_TO_DOWN = "WM_TO_DOWN";
        /** 装车复核 wm_om_delv_h / wm_om_delv_i */
        public static final String WM_OM_DELV = "WM_OM_DELV";
        /** 出库通知单头 wm_om_notice_h */
        public static final String WM_OM_NOTICE = "WM_OM_NOTICE";
        /** 回单确认 wm_notice_conf */
        public static final String WM_NOTICE_CONF = "WM_NOTICE_CONF";

        private EntityType() {
        }
    }

    /**
     * 作业开始时刻来源。
     * <p>只有 {@link #EXPLICIT_SCAN} 允许进入 TBD-1 的实测工时配对，
     * 其余取值一律不得进入 MAPE 分母。</p>
     */
    public static final class StartSource {
        /** 作业人显式扫码/点开始，可用于实测工时 */
        public static final String EXPLICIT_SCAN = "EXPLICIT_SCAN";
        /** 由派工/分配时刻推断，仅作参考 */
        public static final String INFERRED_ASSIGN = "INFERRED_ASSIGN";
        /** 未开始或未采到开始时刻 */
        public static final String NA = "NA";

        private StartSource() {
        }
    }

    /**
     * 班次
     */
    public static final class Shift {
        public static final String DAY = "DAY";
        public static final String NIGHT = "NIGHT";
        /** 大促加场 */
        public static final String PEAK_EXTRA = "PEAK_EXTRA";

        private Shift() {
        }
    }

    /**
     * 复杂度分桶（轴二按复杂度加权工时，防止「越干越慢」被平均掉）
     */
    public static final class Complexity {
        /** 一单一货 */
        public static final String SIMPLE = "SIMPLE";
        /** 2~5 SKU */
        public static final String NORMAL = "NORMAL";
        /** 跨区多品大件 */
        public static final String COMPLEX = "COMPLEX";

        private Complexity() {
        }
    }
}
