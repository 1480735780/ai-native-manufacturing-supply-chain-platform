package com.zeroone.star.stockln.s1.reconcile;

import com.zeroone.star.project.s1.ledger.S1ReconcileStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import javax.annotation.Resource;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * <p>
 * 描述：S1 小时级三方对账作业
 * </p>
 *
 * <p>
 * <b>三方</b>：账本（{@code s1_stock_lot_balance}）、业务真账（视图 {@code wv_stock}）、
 * 在途台账（{@code wm_to_down_goods} 未回单行）。
 * </p>
 *
 * <p>
 * <b>判定与动作</b>（M2 冻结清单 §6.1，数量 0 容忍）：
 * </p>
 * <ol>
 *     <li>RECON_1：账本 ON_HAND 净可用量 vs 业务真账（已扣待上架），按 (客户, 储位) 比；</li>
 *     <li>RECON_2：{@code goods_qua * chl_shl = base_goodscount} 旁路扫描，命中即出人工修复单；</li>
 *     <li>RECON_3：账本 IN_TRANSIT 桶 vs 业务在途量，按 (客户, 储位) 比；</li>
 *     <li>守恒自检：占用不得超过实物，在途桶不得出现占用。</li>
 * </ol>
 *
 * <p>
 * 任一数量漂移 → 该仓余额行 {@code reconcile_status='DRIFT_FROZEN'}，
 * 账本内核的冻结守卫随即拒绝写入（唯一例外是人工确认后的 {@code RECONCILE_FIX} 对冲流水）。
 * <b>禁止自动抹平</b>：本类绝不改写账本数量，只改对账状态并出差异清单。
 * </p>
 *
 * <p>
 * <b>解冻滞回</b>：{@code DRIFT_FROZEN →（人工确认）→ UNFREEZE_PENDING →（对账正常）→
 * UNFREEZE_VERIFYING →（再次对账正常）→ OK}，即人工确认后还要连续两次对账正常才解冻。
 * </p>
 *
 * <p>版权：&copy;01星球</p>
 *
 * @author S1
 * @version 1.0.0
 */
@Service
public class S1ReconcileService {

    private static final Logger LOG = LoggerFactory.getLogger(S1ReconcileService.class);

    private static final BigDecimal ZERO = BigDecimal.ZERO;

    /**
     * D3「数量 0 容忍」：账本数量 3 位小数，任何非零偏移都算漂移。
     */
    private static final BigDecimal TOLERANCE = new BigDecimal("0.000");

    private static final DateTimeFormatter TIME_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    @Resource
    private S1ReconcileMapper reconcileMapper;

    @Resource
    private S1ReconcileProperties reconcileProperties;

    /**
     * 执行一次三方对账。
     *
     * @param warehouseCode 对账的仓编码，空则取配置里的默认仓
     * @param confirm       是否带人工确认（只有冻结态才需要，用于启动解冻流程）
     * @return 对账报告
     */
    public S1ReconcileReport run(String warehouseCode, boolean confirm) {
        String warehouse = resolveWarehouse(warehouseCode);
        S1ReconcileReport report = new S1ReconcileReport();
        report.setWarehouseCode(warehouse);
        report.setConfirmed(confirm);
        report.setExecutedAt(LocalDateTime.now().format(TIME_FORMAT));
        try {
            compareOnHand(report, warehouse);
            compareInTransit(report, warehouse);
            collectConservationViolations(report);
            collectUnitMismatches(report);
            applyDriftControl(report, warehouse, confirm);
        } catch (RuntimeException ex) {
            // 对账本身跑不起来时不能报「正常」——状态置 FAILED，冻结态保持原样（fail-closed）。
            report.setStatus(S1ReconcileReport.STATUS_FAILED);
            report.setSummary("对账执行失败：" + ex.getMessage());
            LOG.error("[S1-对账] 执行失败，仓={}", warehouse, ex);
        }
        report.setBalanceRowCount(countRowsQuietly(warehouse));
        return report;
    }

    /**
     * 只读：全仓对账状态概况。
     *
     * <p>
     * 冻结是按仓整体生效的，运维需要一个不动 SQL 就能看到的入口：哪个仓处于
     * {@code DRIFT_FROZEN}/{@code UNFREEZE_*}、覆盖多少余额行、最后一次变动是什么时候。
     * 本方法只读不写，也不触发对账——触发对账是 {@link #run} 的职责。
     * </p>
     */
    public List<S1ReconcileWarehouseStatus> warehouseStatus() {
        List<S1ReconcileWarehouseStatus> result = new ArrayList<>();
        List<S1ReconcileWarehouseStatus> rows = reconcileMapper.selectWarehouseStatus();
        if (rows == null) {
            return result;
        }
        for (S1ReconcileWarehouseStatus row : rows) {
            if (row == null) {
                continue;
            }
            row.setFrozen(S1ReconcileStatus.isFrozen(row.getReconcileStatus()));
            result.add(row);
        }
        return result;
    }

    // ------------------------------------------------------------------
    // RECON_1：账本净可用量 vs 业务真账
    // ------------------------------------------------------------------

    private void compareOnHand(S1ReconcileReport report, String warehouse) {
        Map<String, KeyQty> ledger = new LinkedHashMap<>();
        for (S1ReconcileNetRow row : reconcileMapper.selectLedgerNetRows(warehouse)) {
            if (row == null) {
                continue;
            }
            merge(ledger, row.getCusCode(), row.getLocationCode(), row.netQty());
        }
        Map<String, KeyQty> business = new LinkedHashMap<>();
        for (S1ReconcileQtyRow row : reconcileMapper.selectBusinessNetRows()) {
            if (row == null) {
                continue;
            }
            merge(business, row.getCusCode(), row.getLocationCode(), row.getQty());
        }
        // 业务视图把待上架算进了库存，账本还没有——两边对齐后才能比。
        for (S1ReconcileQtyRow pending : reconcileMapper.selectPendingRows()) {
            if (pending == null) {
                continue;
            }
            merge(business, pending.getCusCode(), pending.getLocationCode(),
                    ZERO.subtract(nullToZero(pending.getQty())));
        }

        BigDecimal ledgerTotal = ZERO;
        BigDecimal businessTotal = ZERO;
        for (String key : unionOfKeys(ledger, business)) {
            KeyQty ledgerKey = ledger.get(key);
            KeyQty businessKey = business.get(key);
            BigDecimal ledgerQty = ledgerKey == null ? ZERO : ledgerKey.qty;
            BigDecimal businessQty = businessKey == null ? ZERO : businessKey.qty;
            ledgerTotal = ledgerTotal.add(ledgerQty);
            businessTotal = businessTotal.add(businessQty);
            BigDecimal diff = ledgerQty.subtract(businessQty);
            if (diff.abs().compareTo(TOLERANCE) <= 0) {
                continue;
            }
            S1ReconcileDiff item = new S1ReconcileDiff();
            item.setReason(S1ReconcileDiff.REASON_ON_HAND_DRIFT);
            item.setCusCode(ledgerKey != null ? ledgerKey.cusCode : businessKey.cusCode);
            item.setLocationCode(ledgerKey != null ? ledgerKey.locationCode : businessKey.locationCode);
            item.setLedgerQty(ledgerQty);
            item.setBusinessQty(businessQty);
            item.setDiffQty(diff);
            item.setDetail("账本净可用量与业务真账不一致（账本 - 业务）：" + diff.toPlainString()
                    + "，已冻结该仓余额行，禁止自动抹平，请人工处置");
            report.getDiffs().add(item);
            report.setDriftCount(report.getDriftCount() + 1);
        }
        report.setLedgerNetQty(ledgerTotal);
        report.setBusinessNetQty(businessTotal);
        report.setDiffQty(ledgerTotal.subtract(businessTotal));
    }

    // ------------------------------------------------------------------
    // RECON_3：账本在途 vs 业务在途
    // ------------------------------------------------------------------

    private void compareInTransit(S1ReconcileReport report, String warehouse) {
        Map<String, KeyQty> ledger = new LinkedHashMap<>();
        for (S1ReconcileQtyRow row : reconcileMapper.selectLedgerInTransitRows(warehouse)) {
            if (row == null) {
                continue;
            }
            merge(ledger, row.getCusCode(), row.getLocationCode(), row.getQty());
        }
        Map<String, KeyQty> business = new LinkedHashMap<>();
        for (S1ReconcileQtyRow row : reconcileMapper.selectBusinessInTransitRows()) {
            if (row == null) {
                continue;
            }
            merge(business, row.getCusCode(), row.getLocationCode(), row.getQty());
        }
        for (String key : unionOfKeys(ledger, business)) {
            KeyQty ledgerKey = ledger.get(key);
            KeyQty businessKey = business.get(key);
            BigDecimal ledgerQty = ledgerKey == null ? ZERO : ledgerKey.qty;
            BigDecimal businessQty = businessKey == null ? ZERO : businessKey.qty;
            BigDecimal diff = ledgerQty.subtract(businessQty);
            if (diff.abs().compareTo(TOLERANCE) <= 0) {
                continue;
            }
            S1ReconcileDiff item = new S1ReconcileDiff();
            item.setReason(S1ReconcileDiff.REASON_IN_TRANSIT_DRIFT);
            item.setCusCode(ledgerKey != null ? ledgerKey.cusCode : businessKey.cusCode);
            item.setLocationCode(ledgerKey != null ? ledgerKey.locationCode : businessKey.locationCode);
            item.setLedgerQty(ledgerQty);
            item.setBusinessQty(businessQty);
            item.setDiffQty(diff);
            item.setDetail("账本在途与业务在途不一致（账本 - 业务）：" + diff.toPlainString()
                    + "，请核对已下架未回单的单据");
            report.getInTransitDiffs().add(item);
            report.setInTransitDriftCount(report.getInTransitDriftCount() + 1);
        }
    }

    // ------------------------------------------------------------------
    // 守恒自检（RECON_4 的替代项）
    // ------------------------------------------------------------------

    private void collectConservationViolations(S1ReconcileReport report) {
        for (S1ReconcileConservationRow row : reconcileMapper.selectConservationViolations(report.getWarehouseCode())) {
            if (row == null) {
                continue;
            }
            boolean inTransitOccupied = "IN_TRANSIT".equals(row.getStorageBucket())
                    && nullToZero(row.getOccupiedQty()).signum() > 0;
            S1ReconcileDiff item = new S1ReconcileDiff();
            item.setReason(S1ReconcileDiff.REASON_CONSERVATION);
            item.setCusCode(row.getCusCode());
            item.setLocationCode(row.getLocationCode());
            item.setPalletId(row.getPalletId());
            item.setGoodsId(row.getGoodsId());
            item.setLedgerQty(row.getPhysicalQty());
            item.setBusinessQty(row.getOccupiedQty());
            item.setDiffQty(nullToZero(row.getOccupiedQty()).subtract(nullToZero(row.getPhysicalQty())));
            item.setDetail(inTransitOccupied
                    ? "在途桶出现占用量（在途货不是可分配库存）：占用 " + plain(row.getOccupiedQty())
                    : "占用量超过实物量：实物 " + plain(row.getPhysicalQty())
                    + " / 占用 " + plain(row.getOccupiedQty()));
            report.getDiffs().add(item);
            report.setConservationViolationCount(report.getConservationViolationCount() + 1);
        }
    }

    // ------------------------------------------------------------------
    // RECON_2：单位换算旁路扫描 → 人工修复单
    // ------------------------------------------------------------------

    private void collectUnitMismatches(S1ReconcileReport report) {
        for (S1ReconcileUnitRow row : reconcileMapper.selectUnitMismatchRows()) {
            if (row == null) {
                continue;
            }
            S1ReconcileDiff order = new S1ReconcileDiff();
            order.setReason(S1ReconcileDiff.REASON_UNIT_MISMATCH);
            order.setCusCode(row.getCusCode());
            order.setLocationCode(row.getLocationCode());
            order.setPalletId(row.getPalletId());
            order.setGoodsId(row.getGoodsId());
            order.setLedgerQty(row.getBaseGoodscount());
            order.setBusinessQty(row.getGoodsQua());
            order.setDiffQty(nullToZero(row.getBaseGoodscount()).subtract(row.expectedQty()));
            order.setDetail("单位换算不一致：应有 " + plain(row.expectedQty()) + " " + text(row.getBaseUnit())
                    + "（数量 " + plain(row.getGoodsQua()) + " × 换算 " + plain(row.getChlShl())
                    + "），实际 " + plain(row.getBaseGoodscount()) + "，请人工核对包装规格后修复");
            report.getRepairOrders().add(order);
            report.setRepairOrderCount(report.getRepairOrderCount() + 1);
        }
    }

    // ------------------------------------------------------------------
    // 冻结 / 解冻状态机
    // ------------------------------------------------------------------

    private void applyDriftControl(S1ReconcileReport report, String warehouse, boolean confirm) {
        List<String> statuses = reconcileMapper.selectReconcileStatuses(warehouse);
        boolean frozen = statuses.contains(S1ReconcileStatus.DRIFT_FROZEN);
        boolean pending = statuses.contains(S1ReconcileStatus.UNFREEZE_PENDING);
        boolean verifying = statuses.contains(S1ReconcileStatus.UNFREEZE_VERIFYING);

        boolean drift = report.getDriftCount() > 0
                || report.getInTransitDriftCount() > 0
                || report.getConservationViolationCount() > 0;
        boolean unitMismatch = report.getRepairOrderCount() > 0;

        if (drift) {
            int frozenRows = reconcileMapper.freezeWarehouse(warehouse);
            report.setStatus(S1ReconcileReport.STATUS_DRIFT_FROZEN);
            report.setSummary("对账发现 " + report.getDriftCount() + " 处数量漂移、"
                    + report.getInTransitDriftCount() + " 处在途漂移、"
                    + report.getConservationViolationCount() + " 处守恒违规、"
                    + report.getRepairOrderCount() + " 处单位换算不一致；"
                    + "该仓余额行已冻结（本次冻结 " + frozenRows + " 行），账本停止写入，"
                    + "禁止自动抹平，请按差异清单与人工修复单处置后再解冻。");
            return;
        }
        if (frozen) {
            if (!confirm) {
                report.setStatus(S1ReconcileReport.STATUS_DRIFT_FROZEN);
                report.setSummary("差异已消失，但该仓仍处于冻结态；需人工确认（confirm=true）后才进入解冻流程。"
                        + unitMismatchNote(report));
            } else {
                reconcileMapper.markUnfreezePending(warehouse);
                report.setStatus(S1ReconcileReport.STATUS_UNFREEZE_PENDING);
                report.setSummary("人工确认已受理，该仓进入待解冻；还需连续两次对账正常才会正式解冻。"
                        + unitMismatchNote(report));
            }
            return;
        }
        if (pending) {
            reconcileMapper.markUnfreezeVerifying(warehouse);
            report.setStatus(S1ReconcileReport.STATUS_UNFREEZE_VERIFYING);
            report.setSummary("解冻复核第一次通过，再连续一次对账正常即正式解冻。" + unitMismatchNote(report));
            return;
        }
        if (verifying) {
            reconcileMapper.markUnfrozen(warehouse);
            report.setStatus(S1ReconcileReport.STATUS_OK);
            report.setSummary("连续两次对账正常，该仓已解冻，账本恢复写入。" + unitMismatchNote(report));
            return;
        }
        if (unitMismatch) {
            // 会签 A9（2026-12-02）：单位换算不一致只出修复单与告警，**不冻结整仓**。
            // 旧行为把 unitMismatch 与数量漂移并列作为冻结条件，dev 上 4 条
            // `goods_qua == base_goodscount` 但 `chl_shl=50` 的记录会让该仓每小时被误冻一次，
            // 冻结期间账本停止写入，代价远大于收益；数量漂移（含在途、守恒）仍然整仓冻结。
            report.setStatus(S1ReconcileReport.STATUS_OK);
            report.setSummary("数量核平：账本与业务真账、在途、守恒自检全部一致；但有 "
                    + report.getRepairOrderCount()
                    + " 处单位换算不一致（goods_qua×chl_shl≠base_goodscount），已生成人工修复单，"
                    + "按会签 A9 不冻结整仓；待生产样本确认 chl_shl 含义后再决定是否收严。");
            return;
        }
        report.setStatus(S1ReconcileReport.STATUS_OK);
        report.setSummary("对账正常：账本与业务真账、在途、守恒自检全部一致。");
    }

    /** 冻结/解冻分支附带的单位换算提醒：不阻断解冻，但绝不能静默。 */
    private String unitMismatchNote(S1ReconcileReport report) {
        if (report.getRepairOrderCount() <= 0) {
            return "";
        }
        return "另有 " + report.getRepairOrderCount()
                + " 处单位换算不一致（按 A9 不阻断解冻，已出人工修复单）。";
    }

    // ------------------------------------------------------------------
    // 辅助
    // ------------------------------------------------------------------

    private String resolveWarehouse(String warehouseCode) {
        if (warehouseCode == null || warehouseCode.trim().isEmpty()) {
            String fallback = reconcileProperties.getWarehouse();
            return fallback == null || fallback.trim().isEmpty() ? "W01" : fallback.trim();
        }
        return warehouseCode.trim();
    }

    private int countRowsQuietly(String warehouse) {
        try {
            return reconcileMapper.countBalanceRows(warehouse);
        } catch (RuntimeException ex) {
            LOG.warn("[S1-对账] 读取余额行数失败，仓={}", warehouse, ex);
            return 0;
        }
    }

    private static void merge(Map<String, KeyQty> target, String cusCode, String locationCode, BigDecimal qty) {
        String key = key(cusCode, locationCode);
        KeyQty existing = target.get(key);
        if (existing == null) {
            target.put(key, new KeyQty(cusCode, locationCode, nullToZero(qty)));
            return;
        }
        existing.qty = existing.qty.add(nullToZero(qty));
    }

    private static Set<String> unionOfKeys(Map<String, KeyQty> left, Map<String, KeyQty> right) {
        Set<String> keys = new TreeSet<>();
        keys.addAll(left.keySet());
        keys.addAll(right.keySet());
        return keys;
    }

    private static String key(String cusCode, String locationCode) {
        return (cusCode == null ? "" : cusCode) + "|" + (locationCode == null ? "" : locationCode);
    }

    private static BigDecimal nullToZero(BigDecimal value) {
        return value == null ? ZERO : value;
    }

    private static String plain(BigDecimal value) {
        return value == null ? "0" : value.toPlainString();
    }

    private static String text(String value) {
        return value == null ? "" : value;
    }

    /**
     * 对账用的键值对。
     */
    private static final class KeyQty {

        private final String cusCode;
        private final String locationCode;
        private BigDecimal qty;

        private KeyQty(String cusCode, String locationCode, BigDecimal qty) {
            this.cusCode = cusCode;
            this.locationCode = locationCode;
            this.qty = qty;
        }
    }
}
