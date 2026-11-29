package com.zeroone.star.stockln.vo;

import java.io.Serializable;

/**
 * 底座 A 批次效期可信度（按批次聚合后的保守最低档）。
 *
 * <p>聚合口径来自设计文档 §4.2 TBD-4 第一步：先对收货行按
 * {@code (cus_code, goods_id, pro_data)} 分组求「保守最低可信度」，避免多收货行扇出重复计数。
 * 同批次只要存在一行 {@code RETURN/MANUAL/LEGACY}，整批不计高可信；仅全行 {@code SCAN/QC} 才是 HIGH。</p>
 */
public class S1LotTrustVO implements Serializable {

    private static final long serialVersionUID = 1L;

    /** 货主编码。 */
    private String cusCode;

    /** 商品编码。 */
    private String goodsId;

    /** 生产日期（与效期视图 goods_pro_data 同口径，字符串日期）。 */
    private String proData;

    /** 保守最低可信度：HIGH / MEDIUM / LOW / UNKNOWN。 */
    private String lotTrustLevel;

    /** 参与聚合的收货行数，便于核对是否发生扇出。 */
    private Long rowCount;

    /** 命中的来源标记集合（逗号分隔，便于人工抽查时回溯）。 */
    private String sources;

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

    public String getLotTrustLevel() {
        return lotTrustLevel;
    }

    public void setLotTrustLevel(String lotTrustLevel) {
        this.lotTrustLevel = lotTrustLevel;
    }

    public Long getRowCount() {
        return rowCount;
    }

    public void setRowCount(Long rowCount) {
        this.rowCount = rowCount;
    }

    public String getSources() {
        return sources;
    }

    public void setSources(String sources) {
        this.sources = sources;
    }
}
