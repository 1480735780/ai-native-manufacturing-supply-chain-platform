package com.zeroone.star.outgoodsmanage.s1.ledger;

import cn.hutool.core.util.StrUtil;
import com.zeroone.star.outgoodsmanage.entity.WmToDownGoods;
import com.zeroone.star.project.s1.ledger.S1LedgerCommand;
import com.zeroone.star.project.s1.ledger.S1LedgerDisabledException;
import com.zeroone.star.project.s1.ledger.S1LedgerOp;
import com.zeroone.star.project.s1.ledger.S1LedgerPosting;
import com.zeroone.star.project.s1.ledger.S1LedgerProperties;
import com.zeroone.star.project.s1.ledger.S1LedgerService;
import com.zeroone.star.project.s1.ledger.S1LedgerViolationException;
import com.zeroone.star.project.s1.ledger.S1LotKey;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

/**
 * <p>
 * 描述：复核完成时的账本钩子 —— 把货从「在途」桶真正扣掉（{@code DEDUCT}）。
 * </p>
 *
 * <p>
 * 落点见 {@code harness/plans/M2-interface-contract-draft.md} §2.6 的<b>路 A（优先）</b>：
 * j7 {@code LoadCheckMapper.xml:5-16} 的 {@code updateBatchCheck} —— 同一条 SQL 同时写
 * {@code a.goods_quaok}（实际完成数量）与 {@code b.om_sta='复核完成'}（终态），
 * 原子性最好、没有「先改数量后改状态」的乱序窗口。本钩子挂在
 * {@code LoadCheckServiceImpl.updateBatchCheck} 上，与那条 SQL 同一个事务。
 * </p>
 *
 * <p>
 * <b>为什么不是 {@code oneClickReview}</b>：那个方法只改 {@code wm_om_notice_h.om_sta}，
 * 不写任何数量，货并没有离仓；在那里记账会凭空扣掉一批在途库存。
 * </p>
 *
 * <p>
 * <b>数量口径：只认 {@code wm_to_down_goods.base_goodscount}</b>，绝不拿
 * {@code goods_quaok}。{@code goods_quaok} 是 {@code goods_unit}（可能是箱）口径的完成数量，
 * 而账本所有数量必须是 {@code base_unit}；换算比例账本无从得知，也不允许反查业务表。
 * 这与 F-042（ALLOCATE 只认 {@code base_goodscount}）、F-043（TRANSFER 只认
 * {@code base_goodscount}）是同一条纪律：<b>拿不准口径就不记账，而不是猜一个近似值</b>。
 * </p>
 *
 * <p>
 * <b>为什么扣的是「整行的 base_goodscount」</b>：{@code TRANSFER_IN} 当初把这一行的
 * {@code base_goodscount} 放进了 {@code IN_TRANSIT} 桶，{@code DEDUCT} 要把它扣回 0。
 * 两侧用同一个字段、同一个单位，账本才能自洽。若上游存在「部分复核后余量仍在途」的业务，
 * 必须由上游把单据拆成两行再复核，账本不接受按比例折算。
 * </p>
 *
 * <p>
 * <b>白名单（Q2）现状</b>：草案 {@code M2-om-sta-whitelist-draft.md} 要求「默认拒绝 + 配置化」，
 * 但 {@code md_om_sta_whitelist} 表在本仓与 dev 库<b>都还没建</b>（属数据源整改项 R6）。
 * 在表落地前用常量兜底：允许集合只有本仓唯一可证据化的终态 {@code 复核完成}
 * （{@code LoadCheckServiceImpl:56}）；拒绝集合显式列出作废/取消/删除类字面量，
 * 命中即不扣减实物 —— 硬规则「命中作废类一律不扣减、且禁止先扣后冲正」（D3：0 容忍）。
 * 表落地后应改为读表，本类的 {@link #isAllowedOmSta} 是唯一改动点。
 * </p>
 *
 * <p>版权：&copy;01星球</p>
 *
 * @author 阿伟
 * @since 2026-12-01
 */
@Component
public class S1DeductLedgerHook {

    private static final Logger LOG = LoggerFactory.getLogger(S1DeductLedgerHook.class);

    /**
     * 幂等键前缀。契约 §2.6 写的是 {@code DEDUCT:<wm_notice_id>:<om_notice_item>}，
     * 但 {@code wm_to_down_goods} 实际没有 {@code om_notice_item} 列（真库 29 列实测），
     * 按行主键定位是本仓唯一能保证唯一性的口径，已在 F-044 证据里登记为偏离项。
     */
    static final String BIZ_KEY_PREFIX = "DEDUCT:wm_to_down_goods:";

    /** 本仓唯一可证据化的终态字面量，与 {@code LoadCheckServiceImpl.OM_STA_REVIEWED} 同一字面量。 */
    static final String OM_STA_REVIEWED = "复核完成";

    /** 白名单允许集合（表未建前的常量兜底）。 */
    private static final Set<String> ALLOWED_OM_STA =
            Collections.unmodifiableSet(new HashSet<>(Collections.singletonList(OM_STA_REVIEWED)));

    /** 拒绝集合：命中即不扣减实物。措辞按草案枚举，不擅自扩充。 */
    private static final Set<String> DENIED_OM_STA = Collections.unmodifiableSet(
            new HashSet<>(Arrays.asList("已删除", "作废", "已作废", "取消", "已取消", "已驳回")));

    private final S1LedgerService ledgerService;
    private final S1LedgerProperties properties;

    public S1DeductLedgerHook(S1LedgerService ledgerService, S1LedgerProperties properties) {
        this.ledgerService = ledgerService;
        this.properties = properties;
    }

    /**
     * 复核完成后扣减在途实物。
     *
     * <p>三条契约与 F-041/F-042/F-043 一致：开关关闭时静默跳过；口径违规上抛让业务事务回滚；
     * 同一 {@code bizIdemKey} 重放只生效一次。</p>
     *
     * @param row        加锁读到的下架明细（调用方负责在同一事务内先 {@code FOR UPDATE} 读出来）
     * @param omStaAfter 本次复核写入的终态
     * @param operatorId 操作人
     * @return true 表示已记账；false 表示按规则跳过（未开启 / 非允许终态 / 无数量）
     */
    public boolean afterReviewed(WmToDownGoods row, String omStaAfter, String operatorId) {
        if (row == null) {
            return false;
        }
        if (!isAllowedOmSta(omStaAfter)) {
            LOG.debug("复核终态不在白名单，不扣减在途实物：downGoodsId={}，om_sta={}",
                    row.getId(), omStaAfter);
            return false;
        }
        if (!isDeductible(row)) {
            LOG.debug("下架明细缺少可记账的基本单位数量，跳过扣减：downGoodsId={}，base_goodscount={}",
                    row.getId(), row.getBaseGoodscount());
            return false;
        }
        try {
            ledgerService.post(toCommand(row, properties.getWarehouse(), operatorId));
            return true;
        } catch (S1LedgerDisabledException disabled) {
            LOG.debug("账本未开启，跳过复核扣减记账：downGoodsId={}，原因：{}", row.getId(), disabled.getMessage());
            return false;
        }
    }

    /**
     * 白名单判定。默认拒绝：不在允许集合里的终态一律不扣减。
     *
     * <p>拒绝集合优先于允许集合 —— 即使将来有人把作废类字面量错配进允许集合，
     * 也不会因此扣减实物。</p>
     */
    static boolean isAllowedOmSta(String omSta) {
        if (StrUtil.isBlank(omSta)) {
            return false;
        }
        String value = omSta.trim();
        if (DENIED_OM_STA.contains(value)) {
            return false;
        }
        return ALLOWED_OM_STA.contains(value);
    }

    /**
     * 该行是否具备记账条件：必须带回基本单位与正的 {@code base_goodscount}。
     *
     * <p>缺失即拒绝，绝不按 0 记账、也绝不拿 {@code goods_quaok} 顶替 ——
     * 记 0 会让在途桶永久挂着一笔永不消失的库存，拿 {@code goods_quaok} 顶替则是单位口径错误。</p>
     */
    static boolean isDeductible(WmToDownGoods row) {
        if (row == null || StrUtil.isBlank(row.getId()) || StrUtil.isBlank(row.getBaseUnit())) {
            return false;
        }
        if (StrUtil.isBlank(row.getBaseGoodscount())) {
            return false;
        }
        try {
            return new BigDecimal(row.getBaseGoodscount().trim()).signum() > 0;
        } catch (NumberFormatException ex) {
            return false;
        }
    }

    /**
     * 把下架明细翻译成账本命令。包内静态，便于不启动容器就锁住映射口径。
     *
     * <p>映射沿用 {@code M2-interface-contract-draft.md} §2.4 与 F-043 的既有实现：
     * {@code location_code ← ku_wei_bian_ma}、{@code pallet_id ← bin_id_from}，
     * 两个桶只差 {@code storage_bucket}，其余 7 列相同。</p>
     */
    static S1LedgerCommand toCommand(WmToDownGoods row, String warehouse, String operatorId) {
        if (row == null) {
            throw new S1LedgerViolationException("下架明细为空，无法记 DEDUCT");
        }
        String id = row.getId();
        String qtyText = requireText(row.getBaseGoodscount(), "base_goodscount", id);
        BigDecimal qty;
        try {
            qty = new BigDecimal(qtyText);
        } catch (NumberFormatException ex) {
            throw new S1LedgerViolationException("复核数量不是合法数字：" + qtyText + "，wm_to_down_goods.id=" + id, ex);
        }
        S1LotKey key = S1LotKey.builder()
                .warehouseCode(warehouse)
                .storageBucket(S1LedgerPosting.BUCKET_IN_TRANSIT)
                .locationCode(requireText(row.getKuWeiBianMa(), "ku_wei_bian_ma", id))
                .palletId(orEmpty(row.getBinIdFrom()))
                .cusCode(requireText(row.getCusCode(), "cus_code", id))
                .goodsId(requireText(row.getGoodsId(), "goods_id", id))
                .goodsBatch(orEmpty(row.getGoodsBatch()))
                .proData(orEmpty(row.getGoodsProData()))
                .build();
        return S1LedgerCommand.builder()
                .op(S1LedgerOp.DEDUCT)
                .key(key)
                .qty(qty)
                .baseUnit(requireText(row.getBaseUnit(), "base_unit", id))
                .orderId(row.getOrderId())
                .operatorId(StrUtil.trimToNull(operatorId))
                .bizIdemKey(BIZ_KEY_PREFIX + id)
                .build();
    }

    private static String requireText(String value, String field, String downGoodsId) {
        if (StrUtil.isBlank(value)) {
            throw new S1LedgerViolationException(
                    "复核扣减记账缺少必需字段：" + field + "，wm_to_down_goods.id=" + downGoodsId);
        }
        return value.trim();
    }

    private static String orEmpty(String value) {
        return value == null ? "" : value.trim();
    }
}
