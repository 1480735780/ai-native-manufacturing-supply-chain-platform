package com.zeroone.star.stockln.s1.ledger;

import java.util.Objects;

/**
 * <p>
 * 描述：账本余额行的 8 列组合主键（D1 裁定）
 * </p>
 *
 * <p>
 * 这 8 列必须和 {@code s1_stock_lot_balance} 的主键列序完全一致：
 * {@code warehouse_code, storage_bucket, location_code, pallet_id,
 * cus_code, goods_id, goods_batch, pro_data}。
 * 不做代理键，也不额外抽 lock 表——并发靠本表 {@code version} 乐观锁 + {@code FOR UPDATE}。
 * </p>
 *
 * <p>
 * {@code location_code}/{@code pallet_id} 的映射关系（写错就会把托盘量和库位量搅在一起）：
 * </p>
 * <ul>
 *     <li>{@code location_code} ← {@code wm_to_up_goods.ku_wei_bian_ma} / {@code wm_om_qm_i.bin_id} / {@code wv_stock.ku_wei_bian_ma}</li>
 *     <li>{@code pallet_id} ← {@code wm_to_up_goods.bin_id} / {@code wm_to_down_goods.bin_id_from} / {@code wm_om_qm_i.tin_id}</li>
 * </ul>
 *
 * <p>版权：&copy;01星球</p>
 *
 * @author S1
 * @version 1.0.0
 */
public final class S1LotKey {

    private final String warehouseCode;
    private final String storageBucket;
    private final String locationCode;
    private final String palletId;
    private final String cusCode;
    private final String goodsId;
    private final String goodsBatch;
    private final String proData;

    private S1LotKey(Builder builder) {
        this.warehouseCode = builder.warehouseCode;
        this.storageBucket = builder.storageBucket;
        this.locationCode = builder.locationCode;
        this.palletId = builder.palletId;
        this.cusCode = builder.cusCode;
        this.goodsId = builder.goodsId;
        this.goodsBatch = builder.goodsBatch;
        this.proData = builder.proData;
    }

    public static Builder builder() {
        return new Builder();
    }

    public String getWarehouseCode() {
        return warehouseCode;
    }

    public String getStorageBucket() {
        return storageBucket;
    }

    public String getLocationCode() {
        return locationCode;
    }

    public String getPalletId() {
        return palletId;
    }

    public String getCusCode() {
        return cusCode;
    }

    public String getGoodsId() {
        return goodsId;
    }

    public String getGoodsBatch() {
        return goodsBatch;
    }

    public String getProData() {
        return proData;
    }

    /** 8 列拼接成可读键，只用于日志与幂等键兜底，不参与 SQL 条件。 */
    public String toHumanKey() {
        return warehouseCode + '|' + storageBucket + '|' + locationCode + '|' + palletId + '|'
                + cusCode + '|' + goodsId + '|' + goodsBatch + '|' + proData;
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof S1LotKey)) {
            return false;
        }
        S1LotKey that = (S1LotKey) other;
        return eq(warehouseCode, that.warehouseCode)
                && eq(storageBucket, that.storageBucket)
                && eq(locationCode, that.locationCode)
                && eq(palletId, that.palletId)
                && eq(cusCode, that.cusCode)
                && eq(goodsId, that.goodsId)
                && eq(goodsBatch, that.goodsBatch)
                && eq(proData, that.proData);
    }

    private static boolean eq(String left, String right) {
        return Objects.equals(left, right);
    }

    @Override
    public int hashCode() {
        return Objects.hash(warehouseCode, storageBucket, locationCode, palletId,
                cusCode, goodsId, goodsBatch, proData);
    }

    @Override
    public String toString() {
        return "S1LotKey{" + toHumanKey() + '}';
    }

    /**
     * 构造器：四个必填列强制非空，避免出现 {@code null} 主键导致行永远对不上。
     */
    public static final class Builder {

        private String warehouseCode;
        private String storageBucket = S1LedgerPosting.BUCKET_ON_HAND;
        private String locationCode = "";
        private String palletId = "";
        private String cusCode;
        private String goodsId;
        private String goodsBatch = "";
        private String proData = "";

        public Builder warehouseCode(String value) {
            this.warehouseCode = value;
            return this;
        }

        public Builder storageBucket(String value) {
            this.storageBucket = value;
            return this;
        }

        public Builder locationCode(String value) {
            this.locationCode = value == null ? "" : value;
            return this;
        }

        public Builder palletId(String value) {
            this.palletId = value == null ? "" : value;
            return this;
        }

        public Builder cusCode(String value) {
            this.cusCode = value;
            return this;
        }

        public Builder goodsId(String value) {
            this.goodsId = value;
            return this;
        }

        public Builder goodsBatch(String value) {
            this.goodsBatch = value == null ? "" : value;
            return this;
        }

        public Builder proData(String value) {
            this.proData = value == null ? "" : value;
            return this;
        }

        public S1LotKey build() {
            if (warehouseCode == null || warehouseCode.isEmpty()) {
                throw new IllegalArgumentException("warehouseCode 必填");
            }
            if (cusCode == null || cusCode.isEmpty()) {
                throw new IllegalArgumentException("cusCode 必填");
            }
            if (goodsId == null || goodsId.isEmpty()) {
                throw new IllegalArgumentException("goodsId 必填");
            }
            if (storageBucket == null || storageBucket.isEmpty()) {
                throw new IllegalArgumentException("storageBucket 必填");
            }
            return new S1LotKey(this);
        }
    }
}
