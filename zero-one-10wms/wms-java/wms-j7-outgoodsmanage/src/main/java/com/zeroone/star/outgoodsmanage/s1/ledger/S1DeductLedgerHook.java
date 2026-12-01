package com.zeroone.star.outgoodsmanage.s1.ledger;

import cn.hutool.core.util.StrUtil;
import com.zeroone.star.outgoodsmanage.entity.WmToDownGoods;
import com.zeroone.star.outgoodsmanage.s1.whitelist.S1OmStaWhitelistResolver;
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
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;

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
 * <b>白名单（Q2 / 整改项 R6）现已落表</b>：{@code md_om_sta_whitelist}
 * （迁移件 {@code migrate_s1_md_om_sta_whitelist.sql}，草案 {@code M2-om-sta-whitelist-draft.md}）
 * 承载「默认拒绝 + 配置化」的判定，判定逻辑在 {@link S1OmStaWhitelistResolver}。
 * 本类只负责「问一句允不允许」，不再自己持有枚举 —— 改造前用的常量桶降级为
 * <b>表空/表不可读时的兜底</b>（行为与改造前逐字一致），入口是
 * {@link S1OmStaWhitelistResolver#isAllowedByFallback}。
 * </p>
 *
 * <p>
 * 硬规则不变：命中作废类一律不扣减，且禁止先扣后冲正（D3：0 容忍）。
 * 该拒绝集合在 {@link S1OmStaWhitelistResolver} 里是<b>代码常量且不可配置</b>，
 * 表里把作废类错配成 {@code DEDUCT_ALLOW} 也不会扣减实物。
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
    static final String OM_STA_REVIEWED = S1OmStaWhitelistResolver.OM_STA_REVIEWED;

    /**
     * 白名单判定（表可用时查 {@code md_om_sta_whitelist}，表空/不可读时回退常量桶）。
     *
     * <p>注入为空只可能出现在单测里（用两参构造），此时等价于改造前行为。</p>
     */
    private final S1OmStaWhitelistResolver whitelistResolver;

    private final S1LedgerService ledgerService;
    private final S1LedgerProperties properties;

    @Autowired
    public S1DeductLedgerHook(S1LedgerService ledgerService, S1LedgerProperties properties,
                              S1OmStaWhitelistResolver whitelistResolver) {
        this.ledgerService = ledgerService;
        this.properties = properties;
        this.whitelistResolver = whitelistResolver;
    }

    /** 单测用：不带白名单表，判定退化为常量桶。 */
    public S1DeductLedgerHook(S1LedgerService ledgerService, S1LedgerProperties properties) {
        this(ledgerService, properties, null);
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
        if (!whitelistAllows(omStaAfter)) {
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
     * 也不会因此扣减实物。该优先级在 {@link S1OmStaWhitelistResolver} 内实现，
     * 本方法只是"表不可用"这条路径的兜底，行为与改造前逐字一致。</p>
     */
    static boolean isAllowedOmSta(String omSta) {
        return S1OmStaWhitelistResolver.isAllowedByFallback(omSta);
    }

    /**
     * 带仓库维度的白名单判定：优先查表（{@code md_om_sta_whitelist}），
     * 未注入判定器或判定器内部异常已自行回退时，退化为常量桶。
     */
    private boolean whitelistAllows(String omSta) {
        if (whitelistResolver == null) {
            return isAllowedOmSta(omSta);
        }
        try {
            return whitelistResolver.isAllowed(properties.getWarehouse(), omSta);
        } catch (RuntimeException ex) {
            LOG.warn("白名单判定异常，回退常量桶：om_sta={}，原因：{}", omSta, ex.getMessage());
            return isAllowedOmSta(omSta);
        }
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
