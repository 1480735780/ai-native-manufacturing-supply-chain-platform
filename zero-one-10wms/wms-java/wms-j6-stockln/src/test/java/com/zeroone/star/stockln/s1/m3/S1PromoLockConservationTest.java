package com.zeroone.star.stockln.s1.m3;

import com.zeroone.star.project.s1.authorize.S1ExecGrantClaims;
import com.zeroone.star.project.s1.ledger.S1LedgerCommand;
import com.zeroone.star.project.s1.ledger.S1LedgerCounter;
import com.zeroone.star.project.s1.ledger.S1LedgerOp;
import com.zeroone.star.project.s1.ledger.S1LedgerPosting;
import com.zeroone.star.project.s1.ledger.S1LedgerResult;
import com.zeroone.star.project.s1.ledger.S1LedgerService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 促销锁的配对守恒：锁多少、还多少，净变动必须为零。
 *
 * <p>这条性质比任何单点断言都重要：单点断言只能证明「这次用的 counter 是 LOCKED_TEMP」，
 * 守恒断言能证明「锁和还走的是同一个字段、同一个单位、同一组主键列」——那才是账本能对上账的前提。</p>
 *
 * <p>这里用一个记账替身把每条命令累加到 (counter, 主键) 上，而不是只做一次调用计数：
 * 计数对得上、数量对不上的组合（锁 40 还 4）是真实会发生的错误，也是账本最难查的一类。</p>
 */
class S1PromoLockConservationTest {

    @Test
    @DisplayName("锁 40 再还 40：LOCKED_TEMP 净变动为零，且主键列完全一致")
    void lockThenRestoreIsAbandoned() {
        Ledger ledger = new Ledger();
        S1TtlPromoLockService lockService = new S1TtlPromoLockService(ledger.service(), true);
        S1TtlRestoreService restoreService = new S1TtlRestoreService(ledger.service(), true);

        lockService.lock(lockRequest(), claims(S1TtlPromoLockService.ACTION_CODE));
        restoreService.restore(restoreRequest(), claims(S1TtlRestoreService.ACTION_CODE));

        assertEquals(2, ledger.commands.size());
        assertEquals(0, ledger.total().signum(), "锁与还必须互相抵消，实际合计 " + ledger.total());
        assertEquals(0, ledger.sumByCounter(S1LedgerCounter.LOCKED_TEMP).signum());
        assertEquals(S1LedgerCounter.LOCKED_TEMP, ledger.commands.get(0).getCounter());
        assertEquals(S1LedgerCounter.LOCKED_TEMP, ledger.commands.get(1).getCounter());
        assertEquals(ledger.commands.get(0).getKey().toString(),
                ledger.commands.get(1).getKey().toString(),
                "锁与还必须落在同一组主键列上，否则数量抵消、行却不抵消");
        assertEquals(1, ledger.keys().size(), "两次操作只应产生一个余额主键");
        assertEquals(S1LedgerCounter.LOCKED_TEMP, ledger.keys().values().iterator().next());
    }

    @Test
    @DisplayName("锁 40 只还 25：净留存 15，不能装作守恒")
    void partialRestoreLeavesResidue() {
        Ledger ledger = new Ledger();
        new S1TtlPromoLockService(ledger.service(), true).lock(lockRequest(), claims(S1TtlPromoLockService.ACTION_CODE));
        S1TtlRestoreRequest partial = restoreRequest();
        partial.setQty(new BigDecimal("25"));
        new S1TtlRestoreService(ledger.service(), true).restore(partial, claims(S1TtlRestoreService.ACTION_CODE));

        assertEquals(new BigDecimal("15"), ledger.total());
    }

    @Test
    @DisplayName("两次不同库位各自守恒：跨主键抵消是假的")
    void differentLocationsDoNotCancel() {
        Ledger ledger = new Ledger();
        S1TtlPromoLockService lockService = new S1TtlPromoLockService(ledger.service(), true);
        S1TtlRestoreService restoreService = new S1TtlRestoreService(ledger.service(), true);

        lockService.lock(lockRequest(), claims(S1TtlPromoLockService.ACTION_CODE));
        S1TtlRestoreRequest other = restoreRequest();
        other.setLocationCode("B-02-02");
        restoreService.restore(other, claims(S1TtlRestoreService.ACTION_CODE));

        assertEquals(2, ledger.keys().size(), "不同库位是两个余额主键，合计为零不代表各自为零");
        assertEquals(0, ledger.total().signum());
    }

    private S1ExecGrantClaims claims(String actionCode) {
        return new S1ExecGrantClaims("exec-1", actionCode, "W01", Collections.singletonList("C001"),
                Collections.singletonList("exec-1"), "hash-1", "jti-1", 1700000000L, 1700000006L);
    }

    private S1TtlPromoLockRequest lockRequest() {
        S1TtlPromoLockRequest request = new S1TtlPromoLockRequest();
        fill(request);
        return request;
    }

    private S1TtlRestoreRequest restoreRequest() {
        S1TtlRestoreRequest request = new S1TtlRestoreRequest();
        request.setWarehouse("W01");
        request.setExecutionId("exec-1");
        request.setStepSeq(5);
        request.setLocationCode("A-01-01");
        request.setPalletId("PLT-1");
        request.setCusCode("C001");
        request.setGoodsId("G-1");
        request.setGoodsBatch("B-2026");
        request.setProData("2026-01-01");
        request.setQty(new BigDecimal("40"));
        request.setBaseUnit("EA");
        request.setReason("促销结束");
        return request;
    }

    private void fill(S1TtlPromoLockRequest request) {
        request.setWarehouse("W01");
        request.setExecutionId("exec-1");
        request.setStepSeq(4);
        request.setLocationCode("A-01-01");
        request.setPalletId("PLT-1");
        request.setCusCode("C001");
        request.setGoodsId("G-1");
        request.setGoodsBatch("B-2026");
        request.setProData("2026-01-01");
        request.setQty(new BigDecimal("40"));
        request.setBaseUnit("EA");
        request.setReason("促销开始");
    }

    /** 记账替身：把每条命令按 counter 累加，并按主键列记下 counter。 */
    private static final class Ledger {

        private final List<S1LedgerCommand> commands = new ArrayList<S1LedgerCommand>();

        private final Map<String, BigDecimal> byCounter = new LinkedHashMap<String, BigDecimal>();

        private final Map<String, S1LedgerCounter> keys = new LinkedHashMap<String, S1LedgerCounter>();

        S1LedgerService service() {
            S1LedgerService service = mock(S1LedgerService.class);
            try {
                when(service.post(any(S1LedgerCommand.class))).thenAnswer(invocation -> {
                    S1LedgerCommand command = invocation.getArgument(0);
                    commands.add(command);
                    String counter = String.valueOf(command.getCounter());
                    byCounter.merge(counter, signedQuantity(command), BigDecimal::add);
                    keys.put(command.getKey().toString(), command.getCounter());
                    return S1LedgerResult.posted(1L, command.getBizIdemKey());
                });
            } catch (Exception error) {
                throw new IllegalStateException("记账替身初始化失败", error);
            }
            return service;
        }

        BigDecimal signedQuantity(S1LedgerCommand command) {
            BigDecimal quantity = command.getQty();
            S1LedgerOp op = command.getOp();
            boolean increases = op == S1LedgerOp.TTL_LOCK || op == S1LedgerOp.LOCK || op == S1LedgerOp.RESERVE_HIGH || op == S1LedgerOp.RESERVE_MID || op == S1LedgerOp.PUTAWAY;
            return increases ? quantity : quantity.negate();
        }

        BigDecimal total() {
            BigDecimal total = BigDecimal.ZERO;
            for (BigDecimal value : byCounter.values()) {
                total = total.add(value);
            }
            return total;
        }

        BigDecimal sumByCounter(S1LedgerCounter counter) {
            return byCounter.getOrDefault(String.valueOf(counter), BigDecimal.ZERO);
        }

        Map<String, S1LedgerCounter> keys() {
            return keys;
        }
    }
}
