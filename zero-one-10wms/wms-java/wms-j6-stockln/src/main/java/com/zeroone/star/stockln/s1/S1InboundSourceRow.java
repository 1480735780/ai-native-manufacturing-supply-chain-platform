package com.zeroone.star.stockln.s1;

/**
 * 收货行来源标记（投影，不是完整实体）。
 *
 * <p>只映射聚合需要的四个列；{@code proSource} 对应 dev 迁移
 * {@code migrate_s1_lot_trust_source.sql} 新增的 {@code wm_in_qm_i.pro_source}。</p>
 */
public class S1InboundSourceRow {

    private String cusCode;
    private String goodsId;
    private String proData;
    private String proSource;

    public String getCusCode() {
        return cusCode;
    }

    public void setCusCode(String cusCode) {
        this.cusCode = cusCode;
    }

    public String getGoodsId() {
        return goodsId;
    }

    public void setGoodsId(String goodsId) {
        this.goodsId = goodsId;
    }

    public String getProData() {
        return proData;
    }

    public void setProData(String proData) {
        this.proData = proData;
    }

    public String getProSource() {
        return proSource;
    }

    public void setProSource(String proSource) {
        this.proSource = proSource;
    }
}
