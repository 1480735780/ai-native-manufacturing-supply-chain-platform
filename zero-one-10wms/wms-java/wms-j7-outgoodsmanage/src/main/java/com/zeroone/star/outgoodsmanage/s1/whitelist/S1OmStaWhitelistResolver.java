package com.zeroone.star.outgoodsmanage.s1.whitelist;

import com.zeroone.star.outgoodsmanage.s1.mapper.S1OmStaWhitelistMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * <p>
 * 描述：出库单终态白名单判定器 —— DEDUCT（复核后扣减在途实物）的唯一放行依据。
 * </p>
 *
 * <p>
 * <b>默认拒绝</b>：不在允许集合里的终态一律不扣减实物。
 * </p>
 *
 * <p>
 * <b>判定顺序（自上而下，前者赢）</b>：
 * </p>
 * <ol>
 *   <li><b>硬拒绝集合</b>（代码常量 {@link #FALLBACK_DENIED}）：作废/取消/删除类字面量
 *       即使在表里被错配成 {@code DEDUCT_ALLOW} 也一律不扣减。这条不看表、不可配 ——
 *       硬规则 D3「命中作废类一律不扣减、且禁止先扣后冲正」是 0 容忍项，
 *       一旦让配置能覆盖它，一次误配就会造成实物账永久缺口。</li>
 *   <li><b>仓库专属行</b>（{@code warehouse_code} 非空且等于当前仓库）：同层级内 DENY 优先于 ALLOW。</li>
 *   <li><b>全局行</b>（{@code warehouse_code=''}）：仅在没有专属行命中时生效，同层级内同样 DENY 优先。</li>
 *   <li><b>默认拒绝</b>：表里有行但该终态没配，拒绝。</li>
 * </ol>
 *
 * <p>
 * <b>表空 / 表不可读的处理</b>：回退到代码常量桶（{@link #FALLBACK_ALLOWED} +
 * {@link #FALLBACK_DENIED}），并打 WARN。<b>不回退成"全放行"也不回退成"全拒绝"</b> ——
 * 前者会让未经审核的终态扣掉实物，后者会让 DEDUCT 在表建好但还没装载时静默停摆，
 * 两种都是不报错就错账。回退成"与改造前完全一致"是唯一能同时保住正确性和可用性的选择。
 * </p>
 *
 * <p>
 * <b>{@code require_qty_src} 校验</b>：{@code DEDUCT_ALLOW} 行必须填数量口径来源，留空则该行
 * 整行不生效（当作没配）。原因见 {@code S1DeductLedgerHook} 的类注释：账本只认
 * {@code base_goodscount}，一个没写口径来源的放行行说明维护人没确认过单位，
 * 这种行放出去迟早记账记到箱数上。
 * </p>
 *
 * <p>版权：&copy;01星球</p>
 *
 * @author 阿伟
 * @since 2026-12-01
 */
@Component
public class S1OmStaWhitelistResolver {

    private static final Logger LOG = LoggerFactory.getLogger(S1OmStaWhitelistResolver.class);

    /** 允许扣减在途实物。 */
    public static final String EFFECT_ALLOW = "DEDUCT_ALLOW";

    /** 禁止扣减。 */
    public static final String EFFECT_DENY = "DEDUCT_DENY";

    /** 本仓唯一可证据化的终态字面量（{@code LoadCheckServiceImpl:56}）。 */
    public static final String OM_STA_REVIEWED = "复核完成";

    /** 数量口径来源：账本唯一接受的基本单位数量字段。 */
    public static final String QTY_SRC_BASE_GOODSCOUNT = "base_goodscount";

    /**
     * 常量兜底允许集合。表落地前（R6）与表空时使用；
     * 单元素是刻意的：本仓再无第二个有代码或真库证据的允许终态。
     */
    public static final Set<String> FALLBACK_ALLOWED =
            Collections.unmodifiableSet(new HashSet<>(Collections.singletonList(OM_STA_REVIEWED)));

    /** 常量兜底拒绝集合，与改造前 {@code S1DeductLedgerHook.DENIED_OM_STA} 逐字一致。 */
    public static final Set<String> FALLBACK_DENIED = Collections.unmodifiableSet(
            new HashSet<>(Arrays.asList("已删除", "作废", "已作废", "取消", "已取消", "已驳回")));

    private final S1OmStaWhitelistMapper mapper;

    public S1OmStaWhitelistResolver(S1OmStaWhitelistMapper mapper) {
        this.mapper = mapper;
    }

    /**
     * 判定某终态在该仓库下是否允许扣减在途实物。
     *
     * @param warehouseCode 仓库编码，可空（空=只按全局行判定）
     * @param omSta         出库单终态字面量
     * @return true 才允许 DEDUCT
     */
    public boolean isAllowed(String warehouseCode, String omSta) {
        String value = normalize(omSta);
        if (value == null) {
            return false;
        }
        if (FALLBACK_DENIED.contains(value)) {
            return false;
        }
        String warehouse = warehouseCode == null ? "" : warehouseCode.trim();
        List<S1OmStaWhitelistRow> rows;
        try {
            rows = mapper.selectEffective(warehouse);
        } catch (RuntimeException ex) {
            LOG.warn("白名单表不可读，回退代码常量桶：warehouse={}，om_sta={}，原因：{}",
                    warehouse, value, ex.getMessage());
            return FALLBACK_ALLOWED.contains(value);
        }
        if (rows == null || rows.isEmpty()) {
            LOG.warn("白名单表无生效行（可能未装载），回退代码常量桶：warehouse={}，om_sta={}", warehouse, value);
            return FALLBACK_ALLOWED.contains(value);
        }
        return decide(rows, warehouse, value);
    }

    /**
     * 纯函数判定：三层规则 + 默认拒绝。抽成静态方法是为了能脱库单测。
     *
     * @param rows          已按时间窗过滤的行（可含其它终态与其它仓库的行）
     * @param warehouseCode 当前仓库；null/空白视为只匹配全局行
     * @param omSta         目标终态（方法内部会 trim）
     * @return 是否允许扣减
     */
    static boolean decide(List<S1OmStaWhitelistRow> rows, String warehouseCode, String omSta) {
        String value = normalize(omSta);
        if (value == null || FALLBACK_DENIED.contains(value)) {
            return false;
        }
        if (rows == null || rows.isEmpty()) {
            return FALLBACK_ALLOWED.contains(value);
        }
        String warehouse = warehouseCode == null ? "" : warehouseCode.trim();
        boolean specificDeny = false;
        boolean specificAllow = false;
        boolean globalDeny = false;
        boolean globalAllow = false;
        for (S1OmStaWhitelistRow row : rows) {
            if (row == null || !value.equals(normalize(row.getOmSta()))) {
                continue;
            }
            boolean allow = EFFECT_ALLOW.equals(normalizeEffect(row.getEffect()));
            if (allow && !hasQtySrc(row.getRequireQtySrc())) {
                // 没声明数量口径来源的放行行整行不生效，落到下一层规则
                continue;
            }
            String rowWarehouse = row.getWarehouseCode() == null ? "" : row.getWarehouseCode().trim();
            if (!rowWarehouse.isEmpty() && rowWarehouse.equals(warehouse)) {
                if (allow) {
                    specificAllow = true;
                } else {
                    specificDeny = true;
                }
            } else if (rowWarehouse.isEmpty()) {
                if (allow) {
                    globalAllow = true;
                } else {
                    globalDeny = true;
                }
            }
        }
        if (specificDeny) {
            return false;
        }
        if (specificAllow) {
            return true;
        }
        if (globalDeny) {
            return false;
        }
        return globalAllow;
    }

    /**
     * 常量兜底判定（与改造前 {@code S1DeductLedgerHook.isAllowedOmSta} 行为一致）：
     * 拒绝集合优先于允许集合，默认拒绝。
     *
     * @param omSta 出库单终态
     * @return 是否允许
     */
    public static boolean isAllowedByFallback(String omSta) {
        String value = normalize(omSta);
        if (value == null) {
            return false;
        }
        if (FALLBACK_DENIED.contains(value)) {
            return false;
        }
        return FALLBACK_ALLOWED.contains(value);
    }

    /** {@code DEDUCT_ALLOW} 行必须声明数量口径来源，否则该行不生效。 */
    static boolean hasQtySrc(String requireQtySrc) {
        return requireQtySrc != null && !requireQtySrc.trim().isEmpty();
    }

    private static String normalizeEffect(String effect) {
        return effect == null ? "" : effect.trim().toUpperCase();
    }

    private static String normalize(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
