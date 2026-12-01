package com.zeroone.star.stockln.s1.backfill;

import java.io.Serializable;
import java.math.BigDecimal;

/**
 * <p>
 * 描述：S1 期初回填的源数据投影行
 * </p>
 *
 * <p>
 * 口径来源：{@code wv_stock} 的上游 {@code wv_today_stock_move} 视图定义。
 * 该视图把五路来源 UNION 成「库存 / 待下架 / 待上架」三类，本投影把这三类
 * 重新拆回 {@link #srcClass}，并且**不依赖中文 kuctype 字面量**。
 * </p>
 *
 * <p>
 * 为什么不能按 kuctype 过滤：实测（192.168.89.128 / zo_wms，MySQL 8.0.20）
 * {@code wv_stock.kuctype} 在库里存的是**双重编码的乱码字节**
 * （HEX = C3A5C2BAE2809CC3A5C2ADCB9C），与服务端视图定义里的字面量对不上，
 * 于是 {@code WHERE kuctype = '库存'} 恒返回 0 行、{@code WHERE kuctype <> '库存'}
 * 返回全部行。任何依赖中文字面量的切分都会把回填做成「静默写 0 行」。
 * </p>
 *
 * <p>
 * 版权：&copy;01星球</p>
 *
 * @author S1
 * @version 1.0.0
 */
public class S1BackfillSourceRow implements Serializable {

    private static final long serialVersionUID = 1L;

    /** 实物量（对应视图的「库存」类：wm_to_up_goods + wm_to_down_goods + wm_his_stock_data）。 */
    public static final String CLASS_PHYSICAL = "PHYSICAL";

    /** 已分配待出库占用（对应视图的「待下架」类：wm_om_qm_i）。 */
    public static final String CLASS_ALLOCATED = "ALLOCATED";

    /** 待上架（对应视图的「待上架」类：wm_in_qm_i），货物还没上架，不进账本。 */
    public static final String CLASS_PENDING = "PENDING";

    /** 业务视图 wv_stock 自身的行（对账差异清单用）。 */
    public static final String CLASS_VIEW = "VIEW";

    /** 在途（wm_to_down_goods 未回单行）。 */
    public static final String CLASS_IN_TRANSIT = "IN_TRANSIT";

    private String srcClass;

    private String locationCode;

    private String palletId;

    private String cusCode;

    private String goodsId;

    private String goodsBatch;

    private String proData;

    private String baseUnit;

    private BigDecimal qty;

    public String getSrcClass() {
        return srcClass;
    }

    public void setSrcClass(String srcClass) {
        this.srcClass = srcClass;
    }

    public String getLocationCode() {
        return locationCode;
    }

    public void setLocationCode(String locationCode) {
        this.locationCode = locationCode;
    }

    public String getPalletId() {
        return palletId;
    }

    public void setPalletId(String palletId) {
        this.palletId = palletId;
    }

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

    public String getGoodsBatch() {
        return goodsBatch;
    }

    public void setGoodsBatch(String goodsBatch) {
        this.goodsBatch = goodsBatch;
    }

    public String getProData() {
        return proData;
    }

    public void setProData(String proData) {
        this.proData = proData;
    }

    public String getBaseUnit() {
        return baseUnit;
    }

    public void setBaseUnit(String baseUnit) {
        this.baseUnit = baseUnit;
    }

    public BigDecimal getQty() {
        return qty;
    }

    public void setQty(BigDecimal qty) {
        this.qty = qty;
    }
}
