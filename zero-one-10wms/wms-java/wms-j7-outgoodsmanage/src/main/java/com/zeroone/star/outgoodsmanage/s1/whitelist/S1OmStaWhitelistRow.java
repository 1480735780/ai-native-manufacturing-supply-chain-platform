package com.zeroone.star.outgoodsmanage.s1.whitelist;

/**
 * <p>
 * 描述：出库单终态白名单的一行（{@code md_om_sta_whitelist} 投影）。
 * </p>
 *
 * <p>
 * 只承载判定需要的四列。{@code effective_from/effective_to} 的时间窗过滤在 SQL 里做，
 * 不落到行对象上 —— 行对象一旦带时间窗，判定逻辑就要再实现一遍"当前时刻"，
 * 两处时间口径迟早会漂。这里的原则是：<b>能不能用由数据库回答，怎么用由 Java 回答</b>。
 * </p>
 *
 * <p>版权：&copy;01星球</p>
 *
 * @author 阿伟
 * @since 2026-12-01
 */
public class S1OmStaWhitelistRow {

    /** 空串=全局规则；非空=仓库专属规则。 */
    private String warehouseCode;

    /** 出库单终态字面量。 */
    private String omSta;

    /** {@code DEDUCT_ALLOW} 或 {@code DEDUCT_DENY}。 */
    private String effect;

    /** 数量口径来源；{@code DEDUCT_ALLOW} 行留空视为该行不生效。 */
    private String requireQtySrc;

    public S1OmStaWhitelistRow() {
    }

    public S1OmStaWhitelistRow(String warehouseCode, String omSta, String effect, String requireQtySrc) {
        this.warehouseCode = warehouseCode;
        this.omSta = omSta;
        this.effect = effect;
        this.requireQtySrc = requireQtySrc;
    }

    public String getWarehouseCode() {
        return warehouseCode;
    }

    public void setWarehouseCode(String warehouseCode) {
        this.warehouseCode = warehouseCode;
    }

    public String getOmSta() {
        return omSta;
    }

    public void setOmSta(String omSta) {
        this.omSta = omSta;
    }

    public String getEffect() {
        return effect;
    }

    public void setEffect(String effect) {
        this.effect = effect;
    }

    public String getRequireQtySrc() {
        return requireQtySrc;
    }

    public void setRequireQtySrc(String requireQtySrc) {
        this.requireQtySrc = requireQtySrc;
    }

    @Override
    public String toString() {
        return "S1OmStaWhitelistRow{warehouseCode='" + warehouseCode + "', omSta='" + omSta
                + "', effect='" + effect + "', requireQtySrc='" + requireQtySrc + "'}";
    }
}
