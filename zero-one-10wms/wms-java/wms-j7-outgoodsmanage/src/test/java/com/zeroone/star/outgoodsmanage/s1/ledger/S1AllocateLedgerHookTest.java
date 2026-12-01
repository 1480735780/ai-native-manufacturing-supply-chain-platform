package com.zeroone.star.outgoodsmanage.s1.ledger;

import com.zeroone.star.outgoodsmanage.entity.WmOmQmI;
import com.zeroone.star.project.s1.ledger.S1LedgerCommand;
import com.zeroone.star.project.s1.ledger.S1LedgerDisabledException;
import com.zeroone.star.project.s1.ledger.S1LedgerOp;
import com.zeroone.star.project.s1.ledger.S1LedgerPosting;
import com.zeroone.star.project.s1.ledger.S1LedgerProperties;
import com.zeroone.star.project.s1.ledger.S1LedgerResult;
import com.zeroone.star.project.s1.ledger.S1LedgerService;
import com.zeroone.star.project.s1.ledger.S1LedgerViolationException;
import com.zeroone.star.project.s1.ledger.S1LotKey;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * ALLOCATE 写点钩子的契约测试。
 *
 * <p>
 * 不启动 Spring 上下文：这里要证明的是「映射口径」与「三条契约」本身，
 * 不是容器装配。{@code @SpringBootTest} 会把 Nacos、MySQL、Redis 全拉起来，
 * 而这些用例一条 SQL 都不需要跑。真实加锁、CAS 与守恒校验由 j6 的
 * {@code S1LedgerMySqlIT} 覆盖。
 * </p>
 *
 * <p>
 * 三条契约（与 PUTAWAY 钩子对齐）：
 * <ol>
 *   <li>开关关闭时静默跳过，不抛异常、不阻断分波次；</li>
 *   <li>口径违规上抛，让调用方的分波次事务整体回滚；</li>
 *   <li>幂等键固定为 {@code ALLOCATE:wm_om_qm_i:<id>}，重放由账本按流水表识别。</li>
 * </ol>
 * </p>
 */
class S1AllocateLedgerHookTest {

    private static final String TASK_ID = "WM-OM-QM-0001";
    private static final String WAREHOUSE = "W01";
    private static final String OPERATOR = "caiwu001";

    private S1LedgerService ledgerService;
    private S1AllocateLedgerHook hook;

    @BeforeEach
    void setUp() {
        ledgerService = mock(S1LedgerService.class);
        hook = new S1AllocateLedgerHook(ledgerService, properties(true));
    }

    private static S1LedgerProperties properties(boolean enabled) {
        S1LedgerProperties properties = new S1LedgerProperties();
        properties.setEnabled(enabled);
        properties.setWarehouse(WAREHOUSE);
        return properties;
    }

    /** 一行「已分波次、待下架」的出库任务，字段取值贴近真库。 */
    private static WmOmQmI taskRow(String id) {
        WmOmQmI row = new WmOmQmI();
        row.setId(id);
        row.setOmNoticeId("OM-2026-0001");
        row.setCusCode("CUS-001");
        row.setGoodsId("GOODS-001");
        row.setBaseUnit("个");
        row.setGoodsUnit("箱");
        row.setBaseGoodscount("12");
        row.setOmQuat("1");
        row.setBinId("K-01-02");
        row.setTinId("TIN-0007");
        row.setProData("2026-12-01");
        row.setBinSta("N");
        row.setWaveId("BC20261201120000");
        return row;
    }

    // ------------------------------------------------------------------
    // 契约一：映射口径
    // ------------------------------------------------------------------

    @Test
    @DisplayName("映射口径：库位取 bin_id、托盘取 tin_id、数量取 base_goodscount、单位取 base_unit")
    void maps_columns_by_contract() {
        S1LedgerCommand cmd = S1AllocateLedgerHook.toCommand(taskRow(TASK_ID), WAREHOUSE, OPERATOR);

        assertEquals(S1LedgerOp.ALLOCATE, cmd.getOp());
        assertEquals(0, new BigDecimal("12").compareTo(cmd.getQty()), "数量必须取 base_goodscount，不能取出货数量 om_quat");
        assertEquals("个", cmd.getBaseUnit(), "单位必须取 base_unit，账本不换算");
        assertEquals("OM-2026-0001", cmd.getOrderId());
        assertEquals(OPERATOR, cmd.getOperatorId());

        S1LotKey key = cmd.getKey();
        assertNotNull(key);
        assertEquals(WAREHOUSE, key.getWarehouseCode());
        assertEquals(S1LedgerPosting.BUCKET_ON_HAND, key.getStorageBucket(), "分波次占用记在 ON_HAND 桶");
        assertEquals("K-01-02", key.getLocationCode(), "location_code ← wm_om_qm_i.bin_id（不是 ku_wei_bian_ma，出库表没有那列）");
        assertEquals("TIN-0007", key.getPalletId(), "pallet_id ← wm_om_qm_i.tin_id");
        assertEquals("CUS-001", key.getCusCode());
        assertEquals("GOODS-001", key.getGoodsId());
        assertEquals("2026-12-01", key.getProData(), "goods_batch 用 pro_data 兜底（出库表无批次列）");
    }

    @Test
    @DisplayName("幂等键固定为 ALLOCATE:wm_om_qm_i:<id>，同一行重复分波次只会重放")
    void biz_idem_key_is_pinned() {
        S1LedgerCommand cmd = S1AllocateLedgerHook.toCommand(taskRow(TASK_ID), WAREHOUSE, OPERATOR);
        assertEquals("ALLOCATE:wm_om_qm_i:" + TASK_ID, cmd.getBizIdemKey());
    }

    @Test
    @DisplayName("bin_sta 为 Y（已确认下架）的行不再产生占用")
    void confirmed_rows_are_not_allocated_again() {
        WmOmQmI confirmed = taskRow(TASK_ID);
        confirmed.setBinSta("Y");
        assertFalse(S1AllocateLedgerHook.isAllocatable(confirmed),
                "已确认下架的行再占一次会凭空造出占用");
    }

    @Test
    @DisplayName("bin_sta 为 I 或 N 的行可以占用")
    void initial_and_waved_rows_are_allocatable() {
        WmOmQmI initial = taskRow(TASK_ID);
        initial.setBinSta("I");
        assertTrue(S1AllocateLedgerHook.isAllocatable(initial));

        WmOmQmI waved = taskRow(TASK_ID);
        waved.setBinSta("N");
        assertTrue(S1AllocateLedgerHook.isAllocatable(waved));
    }

    // ------------------------------------------------------------------
    // 契约二：开关关闭静默
    // ------------------------------------------------------------------

    @Test
    @DisplayName("账本未开启时静默跳过：不记账、不抛异常、分波次照常完成")
    void disabled_ledger_is_silent() {
        S1LedgerService disabled = mock(S1LedgerService.class);
        when(disabled.post(any(S1LedgerCommand.class)))
                .thenThrow(new S1LedgerDisabledException("账本未开启（s1.ledger.enabled=false），本次不记账：ALLOCATE"));
        S1AllocateLedgerHook silentHook = new S1AllocateLedgerHook(disabled, properties(false));

        assertFalse(silentHook.afterWaveGenerated(taskRow(TASK_ID), OPERATOR));
        verify(disabled, times(1)).post(any(S1LedgerCommand.class));
    }

    // ------------------------------------------------------------------
    // 契约三：口径违规上抛
    // ------------------------------------------------------------------

    @Test
    @DisplayName("账本口径违规必须上抛，让分波次事务整体回滚")
    void violation_is_propagated() {
        when(ledgerService.post(any(S1LedgerCommand.class)))
                .thenThrow(new S1LedgerViolationException("占用量超过实物量：physical=10 / 占用合计=12（h+m+l+a），主键 K"));

        S1LedgerViolationException thrown = assertThrows(S1LedgerViolationException.class,
                () -> hook.afterWaveGenerated(taskRow(TASK_ID), OPERATOR));
        assertTrue(thrown.getMessage().contains("占用量超过实物量"));
    }

    @Test
    @DisplayName("缺必需字段时在进账本之前就拒绝，且不带出半条命令")
    void missing_required_field_is_rejected() {
        WmOmQmI noLocation = taskRow(TASK_ID);
        noLocation.setBinId("  ");

        S1LedgerViolationException thrown = assertThrows(S1LedgerViolationException.class,
                () -> hook.afterWaveGenerated(noLocation, OPERATOR));
        assertTrue(thrown.getMessage().contains("bin_id"), thrown.getMessage());
        assertTrue(thrown.getMessage().contains(TASK_ID), "报错必须带业务主键，否则真库上无法定位");
        verify(ledgerService, never()).post(any(S1LedgerCommand.class));
    }

    @Test
    @DisplayName("base_goodscount 缺失时拒绝，绝不回退到出货数量 om_quat")
    void quantity_never_falls_back_to_om_quat() {
        WmOmQmI noBaseQty = taskRow(TASK_ID);
        noBaseQty.setBaseGoodscount(null);

        S1LedgerViolationException thrown = assertThrows(S1LedgerViolationException.class,
                () -> hook.afterWaveGenerated(noBaseQty, OPERATOR));
        assertTrue(thrown.getMessage().contains("base_goodscount"), thrown.getMessage());
        verify(ledgerService, never()).post(any(S1LedgerCommand.class));
    }

    @Test
    @DisplayName("数量不是合法数字时拒绝，不静默按 0 记账")
    void malformed_quantity_is_rejected() {
        WmOmQmI badQty = taskRow(TASK_ID);
        badQty.setBaseGoodscount("12个");

        S1LedgerViolationException thrown = assertThrows(S1LedgerViolationException.class,
                () -> hook.afterWaveGenerated(badQty, OPERATOR));
        assertTrue(thrown.getMessage().contains("不是合法数字"), thrown.getMessage());
        verify(ledgerService, never()).post(any(S1LedgerCommand.class));
    }

    // ------------------------------------------------------------------
    // 成功路径
    // ------------------------------------------------------------------

    @Test
    @DisplayName("记账成功返回 true，并把同一份命令原样交给账本")
    void success_path_posts_once() {
        when(ledgerService.post(any(S1LedgerCommand.class)))
                .thenReturn(S1LedgerResult.posted(9001L, "ALLOCATE:wm_om_qm_i:" + TASK_ID));

        assertTrue(hook.afterWaveGenerated(taskRow(TASK_ID), OPERATOR));

        ArgumentCaptor<S1LedgerCommand> captor = ArgumentCaptor.forClass(S1LedgerCommand.class);
        verify(ledgerService, times(1)).post(captor.capture());
        S1LedgerCommand posted = captor.getValue();
        assertEquals(S1LedgerOp.ALLOCATE, posted.getOp());
        assertEquals("ALLOCATE:wm_om_qm_i:" + TASK_ID, posted.getBizIdemKey());
        assertEquals(0, new BigDecimal("12").compareTo(posted.getQty()));
    }

    @Test
    @DisplayName("operator 为空时交给账本的默认操作员，不写空串")
    void blank_operator_falls_back_to_default() {
        S1LedgerCommand cmd = S1AllocateLedgerHook.toCommand(taskRow(TASK_ID), WAREHOUSE, null);
        assertEquals(null, cmd.getOperatorId(), "钩子不替账本决定默认值，留空由 S1LedgerService.resolveOperator 兜底");
    }
}
