package com.zeroone.star.stockln.s2.uptask;

import com.zeroone.star.project.s2.uptask.UpTaskException;
import com.zeroone.star.project.s2.uptask.UpTaskStatus;
import com.zeroone.star.project.s2.uptask.WmUpTaskDraft;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code wm_up_task} 状态机与入参校验的离线用例（不碰数据库）。
 *
 * <p>
 * 跃迁表在 v2.1 文档里没有原表，是本片自己推导并声明「需业务签署」的；
 * 因此这里把整张矩阵逐边钉死——改表必须同时改这个用例，否则就是悄悄改协议。
 * </p>
 */
class UpTaskStatusTest {

    @Test
    @DisplayName("跃迁矩阵与业务签署版逐边一致")
    void transitionMatrixMatchesSpec() {
        Map<UpTaskStatus, EnumSet<UpTaskStatus>> expected = new EnumMap<>(UpTaskStatus.class);
        expected.put(UpTaskStatus.CREATED, EnumSet.of(UpTaskStatus.DATA_MISSING,
                UpTaskStatus.DIRECT_DISPATCH_READY, UpTaskStatus.RESERVED, UpTaskStatus.WAIT_CAPACITY,
                UpTaskStatus.IN_PROGRESS, UpTaskStatus.CANCELLED, UpTaskStatus.EXPIRED));
        expected.put(UpTaskStatus.DATA_MISSING, EnumSet.of(UpTaskStatus.DIRECT_DISPATCH_READY,
                UpTaskStatus.RESERVED, UpTaskStatus.CANCELLED, UpTaskStatus.EXPIRED));
        expected.put(UpTaskStatus.DIRECT_DISPATCH_READY, EnumSet.of(UpTaskStatus.IN_PROGRESS,
                UpTaskStatus.CANCELLED, UpTaskStatus.EXPIRED));
        expected.put(UpTaskStatus.RESERVED, EnumSet.of(UpTaskStatus.IN_PROGRESS, UpTaskStatus.WAIT_CAPACITY,
                UpTaskStatus.CONFLICT_PENDING, UpTaskStatus.CANCELLED, UpTaskStatus.EXPIRED));
        expected.put(UpTaskStatus.WAIT_CAPACITY, EnumSet.of(UpTaskStatus.RESERVED,
                UpTaskStatus.CANCELLED, UpTaskStatus.EXPIRED));
        expected.put(UpTaskStatus.IN_PROGRESS, EnumSet.of(UpTaskStatus.COMPLETED,
                UpTaskStatus.CONFLICT_PENDING, UpTaskStatus.CANCELLED));
        expected.put(UpTaskStatus.CONFLICT_PENDING, EnumSet.of(UpTaskStatus.IN_PROGRESS,
                UpTaskStatus.COMPLETED, UpTaskStatus.CANCELLED));
        expected.put(UpTaskStatus.COMPLETED, EnumSet.noneOf(UpTaskStatus.class));
        expected.put(UpTaskStatus.CANCELLED, EnumSet.noneOf(UpTaskStatus.class));
        expected.put(UpTaskStatus.EXPIRED, EnumSet.noneOf(UpTaskStatus.class));

        for (UpTaskStatus status : UpTaskStatus.values()) {
            // 终态的后继是空集，EnumSet.copyOf 对空集合会因推断不出元素类型而抛 IAE，
            // 所以先建空枚举集再 addAll，而不是 copyOf
            EnumSet<UpTaskStatus> actual = EnumSet.noneOf(UpTaskStatus.class);
            actual.addAll(status.successors());
            assertEquals(expected.get(status), actual,
                    "状态 " + status + " 的后继与签署表不一致");
        }
    }

    @Test
    @DisplayName("终态不再出边")
    void terminalStatesHaveNoSuccessors() {
        for (UpTaskStatus status : UpTaskStatus.values()) {
            if (status.isTerminal()) {
                assertTrue(status.successors().isEmpty(), status + " 是终态却仍有后继");
            }
        }
        assertTrue(UpTaskStatus.COMPLETED.isTerminal());
        assertTrue(UpTaskStatus.CANCELLED.isTerminal());
        assertTrue(UpTaskStatus.EXPIRED.isTerminal());
        assertFalse(UpTaskStatus.IN_PROGRESS.isTerminal());
    }

    @Test
    @DisplayName("不允许自环，也不接受 null")
    void rejectsSelfAndNull() {
        for (UpTaskStatus status : UpTaskStatus.values()) {
            assertFalse(status.canMoveTo(status), status + " 不应允许自环");
            assertFalse(status.canMoveTo(null), status + " 不应允许跃迁到 null");
        }
    }

    @Test
    @DisplayName("不能跳过作业中直接完成")
    void createdCannotCompleteDirectly() {
        assertFalse(UpTaskStatus.CREATED.canMoveTo(UpTaskStatus.COMPLETED));
        assertFalse(UpTaskStatus.RESERVED.canMoveTo(UpTaskStatus.COMPLETED));
        assertTrue(UpTaskStatus.IN_PROGRESS.canMoveTo(UpTaskStatus.COMPLETED));
    }

    @Test
    @DisplayName("字符串解析忽略大小写与空白")
    void parseNormalisesCase() {
        assertEquals(UpTaskStatus.WAIT_CAPACITY, UpTaskStatus.parse(" wait_capacity "));
        assertEquals(UpTaskStatus.IN_PROGRESS, UpTaskStatus.parse("IN_PROGRESS"));
    }

    @Test
    @DisplayName("未知/空状态按 400 拒绝")
    void parseRejectsUnknown() {
        UpTaskException blank = assertThrows(UpTaskException.class, () -> UpTaskStatus.parse("  "));
        assertEquals("UP_TASK_STATUS_UNKNOWN", blank.errorCode());
        assertEquals(400, blank.httpStatus());

        UpTaskException unknown = assertThrows(UpTaskException.class, () -> UpTaskStatus.parse("DONE"));
        assertEquals("UP_TASK_STATUS_UNKNOWN", unknown.errorCode());
    }

    @Test
    @DisplayName("必填项缺一即拒绝，且错误码指向具体字段")
    void draftRejectsMissingRequired() {
        UpTaskException noNotice = assertThrows(UpTaskException.class,
                () -> draft().withNotice(null).build().validate());
        assertEquals("UP_TASK_NOTICE_BLANK", noNotice.errorCode());

        UpTaskException noUnit = assertThrows(UpTaskException.class,
                () -> draft().withUnit(" ").build().validate());
        assertEquals("UP_TASK_UNIT_BLANK", noUnit.errorCode());
    }

    @Test
    @DisplayName("总量必须为正且不超过 3 位小数")
    void draftRejectsBadQty() {
        UpTaskException zero = assertThrows(UpTaskException.class,
                () -> draft().withTotal(new BigDecimal("0")).build().validate());
        assertEquals("UP_TASK_QTY_NOT_POSITIVE", zero.errorCode());

        UpTaskException scale = assertThrows(UpTaskException.class,
                () -> draft().withTotal(new BigDecimal("1.0001")).build().validate());
        assertEquals("UP_TASK_QTY_SCALE", scale.errorCode());
    }

    @Test
    @DisplayName("已上架数量必须在 [0, total_qty] 内")
    void draftRejectsShelvedOutOfRange() {
        UpTaskException negative = assertThrows(UpTaskException.class,
                () -> draft().withShelved(new BigDecimal("-1")).build().validate());
        assertEquals("UP_TASK_SHELVED_RANGE", negative.errorCode());

        UpTaskException over = assertThrows(UpTaskException.class,
                () -> draft().withShelved(new BigDecimal("11")).build().validate());
        assertEquals("UP_TASK_SHELVED_RANGE", over.errorCode());
    }

    @Test
    @DisplayName("默认值沿用 DDL：W01 / 普通入库 / REAL / 1 托 / 0 已上架")
    void draftAppliesDdlDefaults() {
        WmUpTaskDraft draft = draft().build();
        draft.validate();
        assertEquals("W01", draft.getWarehouseCode());
        assertEquals("01", draft.getOrderTypeCode());
        assertEquals("REAL", draft.getDataOrigin());
        assertEquals(1, draft.getPalletCount());
        assertEquals(0, draft.getShelvedQty().compareTo(BigDecimal.ZERO));
        assertNotNull(draft.getGoodsBatch());
        assertEquals("", draft.getGoodsBatch());
    }

    private static DraftBuilder draft() {
        return new DraftBuilder();
    }

    /** 小构建器：让每个用例只写自己关心的那一项。 */
    private static final class DraftBuilder {
        private String idem = "idem-1";
        private String notice = "NOTICE-1";
        private String qmi = "QMI-1";
        private String cus = "C01";
        private String goods = "G01";
        private String unit = "EA";
        private BigDecimal total = new BigDecimal("10");
        private BigDecimal shelved = BigDecimal.ZERO;

        DraftBuilder withNotice(String value) {
            this.notice = value;
            return this;
        }

        DraftBuilder withUnit(String value) {
            this.unit = value;
            return this;
        }

        DraftBuilder withTotal(BigDecimal value) {
            this.total = value;
            return this;
        }

        DraftBuilder withShelved(BigDecimal value) {
            this.shelved = value;
            return this;
        }

        WmUpTaskDraft build() {
            return WmUpTaskDraft.required(idem, notice, qmi, cus, goods, unit, total)
                    .withShelvedQty(shelved);
        }
    }
}
