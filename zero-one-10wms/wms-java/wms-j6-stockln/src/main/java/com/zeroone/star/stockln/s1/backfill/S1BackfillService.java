package com.zeroone.star.stockln.s1.backfill;

import com.zeroone.star.project.s1.event.S1ActorResolver;
import com.zeroone.star.project.s1.ledger.S1LedgerCommand;
import com.zeroone.star.project.s1.ledger.S1LedgerOp;
import com.zeroone.star.project.s1.ledger.S1LedgerPosting;
import com.zeroone.star.project.s1.ledger.S1LedgerProperties;
import com.zeroone.star.project.s1.ledger.S1LedgerResult;
import com.zeroone.star.project.s1.ledger.S1LedgerService;
import com.zeroone.star.project.s1.ledger.S1LotKey;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import javax.annotation.Resource;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * <p>
 * 描述：S1 期初回填作业（停窗期把业务真账搬进账本）
 * </p>
 *
 * <p>
 * 作业分两段，缺一不可：
 * </p>
 * <ol>
 *     <li><b>取数</b>：按账本 DDL 的回填口径，从 {@code wv_stock} 的上游五路来源取
 *     实物量、已分配占用、在途三段，并同时取 {@code wv_stock} 自身作为业务真账对照。</li>
 *     <li><b>记账</b>：把取到的数走 {@link S1LedgerService#post} 入账 —— 不裸写 SQL，
 *     这样才能拿到行锁、乐观锁、幂等键、流水留痕和守恒校验。</li>
 * </ol>
 *
 * <p>
 * 口径纪律（与已落地的四个写点钩子保持同一套）：
 * </p>
 * <ul>
 *     <li>数量只认 {@code base_goodscount}，绝不拿 {@code goods_qua}；</li>
 *     <li>键取储位 + 托盘 + 客户 + 商品 + 批次 + 生产日期 + 桶，桶只允许 ON_HAND / IN_TRANSIT；</li>
 *     <li>拿不准口径就不记账，把行留在差异清单里等人处置，绝不猜近似值。</li>
 * </ul>
 *
 * <p>
 * 三段回填的算子选择：
 * </p>
 * <ul>
 *     <li>实物量 → {@code PUTAWAY}（ON_HAND 桶实物量 +）</li>
 *     <li>已分配占用 → {@code ALLOCATE}（ON_HAND 桶占用量 +）</li>
 *     <li>在途 → {@code TRANSFER_IN}（IN_TRANSIT 桶实物量 +）</li>
 * </ul>
 *
 * <p>
 * 幂等键前缀 {@code BACKFILL:}，重跑同一份快照时靠 bizIdemKey 判重放，不会重复记账。
 * </p>
 *
 * <p>
 * 版权：&copy;01星球</p>
 *
 * @author S1
 * @version 1.0.0
 */
@Service
public class S1BackfillService {

    private static final Logger LOGGER = LoggerFactory.getLogger(S1BackfillService.class);

    /** 回填幂等键前缀，与业务写点（UP: / ALLOCATE: / TRANSFER_OUT: / TRANSFER_IN: / DEDUCT:）区分。 */
    public static final String BIZ_KEY_PREFIX = "BACKFILL:";

    /** 账本流水表的 biz_idem_key 列长度上限。 */
    private static final int MAX_BIZ_KEY_LENGTH = 128;

    /** 数量比较容差：账本数量是 DECIMAL(14,3)。 */
    private static final BigDecimal EPSILON = new BigDecimal("0.000");

    @Resource
    private S1BackfillMapper mapper;

    @Resource
    private S1LedgerService ledgerService;

    @Resource
    private S1LedgerProperties properties;

    @Resource
    private S1ActorResolver actorResolver;

    /**
     * 试算：不写任何余额，只出报告（行数核对 + 差异清单 + 跳过原因）。
     */
    public S1BackfillReport plan(String warehouseCode) {
        return execute(warehouseCode, false);
    }

    /**
     * 执行回填：按试算出来的清单逐行记账。
     */
    public S1BackfillReport apply(String warehouseCode) {
        return execute(warehouseCode, true);
    }

    private S1BackfillReport execute(String warehouseCode, boolean apply) {
        String warehouse = normalizeWarehouse(warehouseCode);
        S1BackfillReport report = new S1BackfillReport();
        report.setWarehouseCode(warehouse);
        report.setMode(apply ? S1BackfillReport.MODE_APPLY : S1BackfillReport.MODE_PLAN);

        if (apply && !properties.isEnabled()) {
            report.setStatus(S1BackfillReport.STATUS_BLOCKED);
            report.setBlockedReason("账本未开启（s1.ledger.enabled=false），回填不写任何余额；"
                    + "请先在配置层打开账本，再在停窗窗口执行。");
            LOGGER.warn("[S1回填] 账本未开启，回填被阻断：warehouse={}", warehouse);
            return report;
        }

        List<S1BackfillSourceRow> sources = mapper.selectSourceRows();
        List<S1BackfillSourceRow> viewRows = mapper.selectViewRows();
        List<S1BackfillSourceRow> inTransitRows = mapper.selectInTransitRows();

        countSources(report, sources, viewRows, inTransitRows);

        Map<String, S1BackfillReport.Item> physicalItems = new LinkedHashMap<>();
        Map<String, S1BackfillReport.Item> allocatedItems = new LinkedHashMap<>();
        Map<String, BigDecimal> myNet = new LinkedHashMap<>();

        for (S1BackfillSourceRow row : sources) {
            if (row == null) {
                continue;
            }
            String srcClass = row.getSrcClass();
            BigDecimal qty = row.getQty();
            if (qty == null) {
                continue;
            }
            accumulate(myNet, row, qty);

            if (S1BackfillSourceRow.CLASS_PHYSICAL.equals(srcClass)) {
                merge(physicalItems, physicalItem(row), qty);
            } else if (S1BackfillSourceRow.CLASS_ALLOCATED.equals(srcClass)) {
                // 视图里占用量取负，这里换算成占用量本身（正数）。
                merge(allocatedItems, allocatedItem(row), qty.abs());
            } else if (S1BackfillSourceRow.CLASS_PENDING.equals(srcClass)) {
                S1BackfillReport.Diff diff = diffOf(row);
                diff.setReason(S1BackfillReport.Diff.REASON_PENDING_NOT_SHELVED);
                diff.setExpectedQty(BigDecimal.ZERO);
                diff.setActualQty(qty);
                report.getDiffs().add(diff);
            }
        }

        for (S1BackfillReport.Item item : physicalItems.values()) {
            report.getItems().add(item);
        }
        for (S1BackfillReport.Item item : allocatedItems.values()) {
            report.getItems().add(item);
        }
        for (S1BackfillSourceRow row : inTransitRows) {
            if (row == null || row.getQty() == null) {
                continue;
            }
            S1BackfillReport.Item item = inTransitItem(row);
            if (item != null) {
                report.getItems().add(item);
            }
        }

        validatePhysicalItems(report, physicalItems);
        validateAllocatedItems(report, allocatedItems, physicalItems);
        compareWithBusinessView(report, myNet, viewRows);
        markNoBatch(report);
        applyFrozenGuard(report, warehouse);
        assignBizKeys(report);
        report.setPlannedItems(countPlanned(report));

        if (apply) {
            postAll(report, warehouse);
        }

        report.setStatus(resolveStatus(report));
        return report;
    }

    private void countSources(S1BackfillReport report, List<S1BackfillSourceRow> sources,
                              List<S1BackfillSourceRow> viewRows, List<S1BackfillSourceRow> inTransitRows) {
        int physical = 0;
        int allocated = 0;
        int pending = 0;
        if (sources != null) {
            for (S1BackfillSourceRow row : sources) {
                if (row == null) {
                    continue;
                }
                if (S1BackfillSourceRow.CLASS_PHYSICAL.equals(row.getSrcClass())) {
                    physical++;
                } else if (S1BackfillSourceRow.CLASS_ALLOCATED.equals(row.getSrcClass())) {
                    allocated++;
                } else if (S1BackfillSourceRow.CLASS_PENDING.equals(row.getSrcClass())) {
                    pending++;
                }
            }
        }
        report.setPhysicalRows(physical);
        report.setAllocatedRows(allocated);
        report.setPendingRows(pending);
        report.setViewRows(viewRows == null ? 0 : viewRows.size());
        report.setInTransitRows(inTransitRows == null ? 0 : inTransitRows.size());
    }

    private S1BackfillReport.Item physicalItem(S1BackfillSourceRow row) {
        S1BackfillReport.Item item = new S1BackfillReport.Item();
        item.setOp(S1LedgerOp.PUTAWAY.name());
        item.setStorageBucket(S1LedgerPosting.BUCKET_ON_HAND);
        fill(item, row);
        item.setQty(BigDecimal.ZERO);
        item.setStatus(S1BackfillReport.Item.STATUS_PLANNED);
        return item;
    }

    private S1BackfillReport.Item allocatedItem(S1BackfillSourceRow row) {
        S1BackfillReport.Item item = new S1BackfillReport.Item();
        item.setOp(S1LedgerOp.ALLOCATE.name());
        item.setStorageBucket(S1LedgerPosting.BUCKET_ON_HAND);
        fill(item, row);
        item.setQty(BigDecimal.ZERO);
        item.setStatus(S1BackfillReport.Item.STATUS_PLANNED);
        return item;
    }

    private S1BackfillReport.Item inTransitItem(S1BackfillSourceRow row) {
        S1BackfillReport.Item item = new S1BackfillReport.Item();
        item.setOp(S1LedgerOp.TRANSFER_IN.name());
        item.setStorageBucket(S1LedgerPosting.BUCKET_IN_TRANSIT);
        fill(item, row);
        item.setQty(row.getQty());
        item.setStatus(S1BackfillReport.Item.STATUS_PLANNED);
        return item;
    }

    private void fill(S1BackfillReport.Item item, S1BackfillSourceRow row) {
        item.setLocationCode(trimToEmpty(row.getLocationCode()));
        item.setPalletId(trimToEmpty(row.getPalletId()));
        item.setCusCode(trimToEmpty(row.getCusCode()));
        item.setGoodsId(trimToEmpty(row.getGoodsId()));
        item.setGoodsBatch(trimToEmpty(row.getGoodsBatch()));
        item.setProData(trimToEmpty(row.getProData()));
        item.setBaseUnit(trimToEmpty(row.getBaseUnit()));
    }

    private void merge(Map<String, S1BackfillReport.Item> bucket, S1BackfillReport.Item item, BigDecimal qty) {
        String key = lotKey(item);
        S1BackfillReport.Item exist = bucket.get(key);
        if (exist == null) {
            item.setQty(item.getQty().add(qty));
            bucket.put(key, item);
            return;
        }
        if (!exist.getBaseUnit().equals(item.getBaseUnit())) {
            exist.setStatus(S1BackfillReport.Item.STATUS_SKIPPED);
            exist.setReason("同一储位库存出现多个计量单位（" + exist.getBaseUnit() + " / " + item.getBaseUnit()
                    + "），账本一行只能记一个单位，本次不记账");
            return;
        }
        exist.setQty(exist.getQty().add(qty));
    }

    private void validatePhysicalItems(S1BackfillReport report, Map<String, S1BackfillReport.Item> physicalItems) {
        for (S1BackfillReport.Item item : physicalItems.values()) {
            if (S1BackfillReport.Item.STATUS_SKIPPED.equals(item.getStatus())) {
                continue;
            }
            String missing = missingField(item);
            if (missing != null) {
                item.setStatus(S1BackfillReport.Item.STATUS_SKIPPED);
                item.setReason("缺少必需字段：" + missing + "，源行无法定位到账本键");
                continue;
            }
            if (item.getQty() == null || item.getQty().compareTo(BigDecimal.ZERO) <= 0) {
                item.setStatus(S1BackfillReport.Item.STATUS_SKIPPED);
                item.setReason("期初实物净额非正（账本实物量必须大于 0），本次不记账");
            }
        }
    }

    private void validateAllocatedItems(S1BackfillReport report, Map<String, S1BackfillReport.Item> allocatedItems,
                                        Map<String, S1BackfillReport.Item> physicalItems) {
        for (S1BackfillReport.Item item : allocatedItems.values()) {
            if (S1BackfillReport.Item.STATUS_SKIPPED.equals(item.getStatus())) {
                continue;
            }
            String missing = missingField(item);
            if (missing != null) {
                item.setStatus(S1BackfillReport.Item.STATUS_SKIPPED);
                item.setReason("缺少必需字段：" + missing + "，源行无法定位到账本键");
                continue;
            }
            if (item.getQty() == null || item.getQty().compareTo(BigDecimal.ZERO) <= 0) {
                item.setStatus(S1BackfillReport.Item.STATUS_SKIPPED);
                item.setReason("占用量非正，源数据符号异常，本次不记账");
                continue;
            }
            S1BackfillReport.Item physical = physicalItems.get(lotKey(item));
            if (physical == null || S1BackfillReport.Item.STATUS_SKIPPED.equals(physical.getStatus())) {
                S1BackfillReport.Diff diff = diffOf(item);
                diff.setReason(S1BackfillReport.Diff.REASON_ALLOCATED_WITHOUT_PHYSICAL);
                diff.setExpectedQty(BigDecimal.ZERO);
                diff.setActualQty(item.getQty());
                report.getDiffs().add(diff);
            }
        }
    }

    /**
     * 回填口径的净额 vs 业务视图 {@code wv_stock} 的净额。
     * 这一步是回填的自检：两边对不上就说明取数口径与业务真账脱节，必须先查清再入账。
     */
    private void compareWithBusinessView(S1BackfillReport report, Map<String, BigDecimal> myNet,
                                         List<S1BackfillSourceRow> viewRows) {
        Map<String, BigDecimal> viewNet = new LinkedHashMap<>();
        if (viewRows != null) {
            for (S1BackfillSourceRow row : viewRows) {
                if (row == null || row.getQty() == null) {
                    continue;
                }
                String key = fiveKey(row.getLocationCode(), row.getPalletId(), row.getCusCode(),
                        row.getGoodsId(), row.getProData());
                viewNet.merge(key, row.getQty(), BigDecimal::add);
            }
        }
        Set<String> keys = new LinkedHashSet<>();
        keys.addAll(myNet.keySet());
        keys.addAll(viewNet.keySet());
        for (String key : keys) {
            BigDecimal mine = myNet.getOrDefault(key, BigDecimal.ZERO);
            BigDecimal theirs = viewNet.getOrDefault(key, BigDecimal.ZERO);
            if (mine.compareTo(theirs) == 0) {
                continue;
            }
            S1BackfillReport.Diff diff = new S1BackfillReport.Diff();
            String[] parts = key.split("\\|", -1);
            diff.setLocationCode(parts[0]);
            diff.setPalletId(parts[1]);
            diff.setCusCode(parts[2]);
            diff.setGoodsId(parts[3]);
            diff.setProData(parts[4]);
            diff.setExpectedQty(theirs);
            diff.setActualQty(mine);
            if (theirs.compareTo(BigDecimal.ZERO) == 0) {
                diff.setReason(S1BackfillReport.Diff.REASON_BACKFILL_ONLY);
            } else if (mine.compareTo(BigDecimal.ZERO) == 0) {
                diff.setReason(S1BackfillReport.Diff.REASON_VIEW_ONLY);
            } else {
                diff.setReason(S1BackfillReport.Diff.REASON_VIEW_MISMATCH);
            }
            report.getDiffs().add(diff);
        }
    }

    /**
     * 没有批次归属的库存行必须显式登记成差异，不能静默归到某个批次。
     */
    private void markNoBatch(S1BackfillReport report) {
        for (S1BackfillReport.Item item : report.getItems()) {
            if (item.getGoodsBatch() != null && !item.getGoodsBatch().isEmpty()) {
                continue;
            }
            S1BackfillReport.Diff diff = diffOf(item);
            diff.setReason(S1BackfillReport.Diff.REASON_NO_BATCH);
            diff.setExpectedQty(BigDecimal.ZERO);
            diff.setActualQty(item.getQty());
            report.getDiffs().add(diff);
        }
    }

    /**
     * 已冻结（DRIFT_FROZEN）的余额行不得写入。
     */
    private void applyFrozenGuard(S1BackfillReport report, String warehouse) {
        Set<String> frozenKeys;
        try {
            List<String> keys = mapper.selectFrozenKeys(warehouse);
            frozenKeys = new LinkedHashSet<>(keys == null ? new ArrayList<>() : keys);
        } catch (RuntimeException e) {
            LOGGER.warn("[S1回填] 读取冻结状态失败（账本表可能尚未建），本次不做冻结拦截：{}", e.getMessage());
            S1BackfillReport.Diff diff = new S1BackfillReport.Diff();
            diff.setReason(S1BackfillReport.Diff.REASON_FROZEN_CHECK_UNAVAILABLE);
            diff.setExpectedQty(BigDecimal.ZERO);
            diff.setActualQty(BigDecimal.ZERO);
            report.getDiffs().add(diff);
            return;
        }
        if (frozenKeys.isEmpty()) {
            return;
        }
        for (S1BackfillReport.Item item : report.getItems()) {
            if (!S1BackfillReport.Item.STATUS_PLANNED.equals(item.getStatus())) {
                continue;
            }
            if (frozenKeys.contains(frozenKey(warehouse, item))) {
                item.setStatus(S1BackfillReport.Item.STATUS_SKIPPED);
                item.setReason("该余额行已冻结（DRIFT_FROZEN），回填不得写入，需人工处置后再解冻");
            }
        }
    }

    private void postAll(S1BackfillReport report, String warehouse) {
        String operator = actorResolver.currentUserKey();
        for (S1BackfillReport.Item item : report.getItems()) {
            if (!S1BackfillReport.Item.STATUS_PLANNED.equals(item.getStatus())) {
                continue;
            }
            try {
                S1LedgerResult result = ledgerService.post(toCommand(warehouse, item, operator));
                if (result.isReplayed()) {
                    item.setStatus(S1BackfillReport.Item.STATUS_REPLAYED);
                    report.setReplayedItems(report.getReplayedItems() + 1);
                } else {
                    item.setStatus(S1BackfillReport.Item.STATUS_POSTED);
                    report.setPostedItems(report.getPostedItems() + 1);
                }
            } catch (RuntimeException e) {
                item.setStatus(S1BackfillReport.Item.STATUS_FAILED);
                item.setReason("记账失败：" + e.getMessage());
                report.setFailedItems(report.getFailedItems() + 1);
                LOGGER.warn("[S1回填] 记账失败：key={} msg={}", item.getBizIdemKey(), e.getMessage());
            }
        }
    }

    S1LedgerCommand toCommand(String warehouse, S1BackfillReport.Item item, String operator) {
        S1LotKey key = S1LotKey.builder()
                .warehouseCode(warehouse)
                .storageBucket(item.getStorageBucket())
                .locationCode(item.getLocationCode())
                .palletId(item.getPalletId())
                .cusCode(item.getCusCode())
                .goodsId(item.getGoodsId())
                .goodsBatch(item.getGoodsBatch())
                .proData(item.getProData())
                .build();
        S1LedgerCommand.Builder builder = S1LedgerCommand.builder()
                .op(S1LedgerOp.valueOf(item.getOp()))
                .key(key)
                .qty(item.getQty())
                .baseUnit(item.getBaseUnit())
                .bizIdemKey(item.getBizIdemKey());
        if (operator != null && !operator.trim().isEmpty()) {
            builder.operatorId(operator.trim());
        }
        return builder.build();
    }

    private int countPlanned(S1BackfillReport report) {
        int planned = 0;
        for (S1BackfillReport.Item item : report.getItems()) {
            if (S1BackfillReport.Item.STATUS_PLANNED.equals(item.getStatus())) {
                planned++;
            } else if (S1BackfillReport.Item.STATUS_SKIPPED.equals(item.getStatus())) {
                report.setSkippedItems(report.getSkippedItems() + 1);
            }
        }
        return planned;
    }

    private String resolveStatus(S1BackfillReport report) {
        if (report.getFailedItems() > 0) {
            return S1BackfillReport.STATUS_FAILED;
        }
        if (!report.getDiffs().isEmpty() || report.getSkippedItems() > 0) {
            return S1BackfillReport.STATUS_REVIEW_REQUIRED;
        }
        return S1BackfillReport.STATUS_OK;
    }

    private void accumulate(Map<String, BigDecimal> myNet, S1BackfillSourceRow row, BigDecimal qty) {
        String key = fiveKey(row.getLocationCode(), row.getPalletId(), row.getCusCode(),
                row.getGoodsId(), row.getProData());
        myNet.merge(key, qty, BigDecimal::add);
    }

    private S1BackfillReport.Diff diffOf(S1BackfillSourceRow row) {
        S1BackfillReport.Diff diff = new S1BackfillReport.Diff();
        diff.setLocationCode(trimToEmpty(row.getLocationCode()));
        diff.setPalletId(trimToEmpty(row.getPalletId()));
        diff.setCusCode(trimToEmpty(row.getCusCode()));
        diff.setGoodsId(trimToEmpty(row.getGoodsId()));
        diff.setGoodsBatch(trimToEmpty(row.getGoodsBatch()));
        diff.setProData(trimToEmpty(row.getProData()));
        return diff;
    }

    private S1BackfillReport.Diff diffOf(S1BackfillReport.Item item) {
        S1BackfillReport.Diff diff = new S1BackfillReport.Diff();
        diff.setLocationCode(item.getLocationCode());
        diff.setPalletId(item.getPalletId());
        diff.setCusCode(item.getCusCode());
        diff.setGoodsId(item.getGoodsId());
        diff.setGoodsBatch(item.getGoodsBatch());
        diff.setProData(item.getProData());
        return diff;
    }

    private String missingField(S1BackfillReport.Item item) {
        if (item.getLocationCode().isEmpty()) {
            return "location_code";
        }
        if (item.getCusCode().isEmpty()) {
            return "cus_code";
        }
        if (item.getGoodsId().isEmpty()) {
            return "goods_id";
        }
        if (item.getBaseUnit().isEmpty()) {
            return "base_unit";
        }
        return null;
    }

    /** 账本余额键（不含仓库与桶，用于合并与比对）。 */
    private String lotKey(S1BackfillReport.Item item) {
        return item.getLocationCode() + "|" + item.getPalletId() + "|" + item.getCusCode() + "|"
                + item.getGoodsId() + "|" + item.getGoodsBatch() + "|" + item.getProData();
    }

    /** 冻结行比对用的完整键（与 Mapper 的 CONCAT_WS 顺序一致）。 */
    private String frozenKey(String warehouse, S1BackfillReport.Item item) {
        return warehouse + "|" + item.getStorageBucket() + "|" + lotKey(item);
    }

    /** 与业务视图比对用的五元键（不含批次，因为视图没有批次）。 */
    private String fiveKey(String location, String pallet, String cus, String goods, String pro) {
        return trimToEmpty(location) + "|" + trimToEmpty(pallet) + "|" + trimToEmpty(cus) + "|"
                + trimToEmpty(goods) + "|" + trimToEmpty(pro);
    }

    private String normalizeWarehouse(String warehouseCode) {
        if (warehouseCode == null || warehouseCode.trim().isEmpty()) {
            String fallback = properties.getWarehouse();
            return fallback == null ? "" : fallback.trim();
        }
        return warehouseCode.trim();
    }

    static String trimToEmpty(String value) {
        return value == null ? "" : value.trim();
    }

    /**
     * 回填幂等键：{@code BACKFILL:<段>:<储位|托盘|客户|商品|批次|生产日期>}。
     * 超长时改用摘要，避免被列长度截断后与别的行撞键。
     */
    static String buildBizKey(String segment, S1BackfillReport.Item item) {
        String raw = BIZ_KEY_PREFIX + segment + ":" + item.getLocationCode() + "|" + item.getPalletId() + "|"
                + item.getCusCode() + "|" + item.getGoodsId() + "|" + item.getGoodsBatch() + "|" + item.getProData();
        if (raw.length() <= MAX_BIZ_KEY_LENGTH) {
            return raw;
        }
        return BIZ_KEY_PREFIX + segment + ":" + sha256(raw);
    }

    private static String sha256(String raw) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] bytes = digest.digest(raw.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : bytes) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            return Integer.toHexString(raw.hashCode());
        }
    }

    /**
     * 给每条待记账行补上幂等键。
     */
    private void assignBizKeys(S1BackfillReport report) {
        for (S1BackfillReport.Item item : report.getItems()) {
            if (item.getBizIdemKey() != null) {
                continue;
            }
            String segment;
            if (S1LedgerPosting.BUCKET_IN_TRANSIT.equals(item.getStorageBucket())) {
                segment = "IN_TRANSIT";
            } else if (S1LedgerOp.ALLOCATE.name().equals(item.getOp())) {
                segment = "ALLOCATED";
            } else {
                segment = "ON_HAND";
            }
            item.setBizIdemKey(buildBizKey(segment, item));
        }
    }

    static BigDecimal round(BigDecimal value) {
        return value == null ? null : value.setScale(3, RoundingMode.HALF_UP);
    }
}