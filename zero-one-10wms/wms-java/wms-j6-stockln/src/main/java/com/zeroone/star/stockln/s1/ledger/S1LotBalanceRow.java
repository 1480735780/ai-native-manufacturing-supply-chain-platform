package com.zeroone.star.stockln.s1.ledger;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * <p>
 * 描述：{@code s1_stock_lot_balance} 一行余额的内存表示
 * </p>
 *
 * <p>
 * 刻意做成可变 POJO：MyBatis 需要 setter，记账链路只在拿到 {@code FOR UPDATE} 行之后
 * 复制一份再改，**原对象不当场改**——这样 {@link S1LedgerMapper#updateByVersion}
 * 能带着读到的旧 {@code version} 做 CAS，冲突时靠 service 重读重试。
 * </p>
 *
 * <p>
 * 数量一律 {@code BigDecimal}，小数位固定 3（对应 DDL 的 {@code DECIMAL(14,3)}）。
 * 要不要建行、要不要改版本号由 service 决定，本类只管数据。
 * </p>
 *
 * <p>版权：&copy;01星球</p>
 *
 * @author S1
 * @version 1.0.0
 */
public class S1LotBalanceRow {

    /** {@code lot_trust_level} 的建行默认值，与迁移脚本 {@code DEFAULT 'LEGACY'} 一致。 */
    public static final String DEFAULT_LOT_TRUST_LEVEL = "LEGACY";
    /** {@code reconcile_status} 的建行默认值，与迁移脚本 {@code DEFAULT 'OK'} 一致。 */
    public static final String DEFAULT_RECONCILE_STATUS = "OK";
    /** 建行版本号，与迁移脚本 {@code version INT NOT NULL DEFAULT 1} 一致（乐观锁从 1 起）。 */
    public static final long DEFAULT_VERSION = 1L;

    private String warehouseCode;
    private String storageBucket;
    private String locationCode;
    private String palletId;
    private String cusCode;
    private String goodsId;
    private String goodsBatch;
    private String proData;

    private String baseUnit;
    private String lotTrustLevel;

    private BigDecimal physicalQty;
    private BigDecimal reservedHighQty;
    private BigDecimal reservedMidQty;
    private BigDecimal lockedTempQty;
    private BigDecimal allocatedOutboundQty;

    private LocalDateTime promoLockUntil;
    private LocalDateTime ttlExpiresAt;

    private String reconcileStatus;
    private long version;

    /**
     * 由主键 8 列造一行全零余额，用于"首次上架/首次入库"时新建行。
     *
     * <p>
     * 三个非空列必须显式给值：{@code lot_trust_level} 取 DDL 默认的 {@code LEGACY}（老库存按最保守档起算，
     * 由后续可信度聚合再升降档），{@code reconcile_status} 取 {@code OK}，
     * {@code version} 取 DDL 默认值 {@code 1}（D1 的乐观锁版本从 1 起，0 留给"未落库"的内存行语义）。
     * </p>
     */
    public static S1LotBalanceRow zeroOf(S1LotKey key, String baseUnit) {
        S1LotBalanceRow row = new S1LotBalanceRow();
        row.setWarehouseCode(key.getWarehouseCode());
        row.setStorageBucket(key.getStorageBucket());
        row.setLocationCode(key.getLocationCode());
        row.setPalletId(key.getPalletId());
        row.setCusCode(key.getCusCode());
        row.setGoodsId(key.getGoodsId());
        row.setGoodsBatch(key.getGoodsBatch());
        row.setProData(key.getProData());
        row.setBaseUnit(baseUnit);
        row.setPhysicalQty(BigDecimal.ZERO);
        row.setReservedHighQty(BigDecimal.ZERO);
        row.setReservedMidQty(BigDecimal.ZERO);
        row.setLockedTempQty(BigDecimal.ZERO);
        row.setAllocatedOutboundQty(BigDecimal.ZERO);
        row.setLotTrustLevel(DEFAULT_LOT_TRUST_LEVEL);
        row.setReconcileStatus(DEFAULT_RECONCILE_STATUS);
        row.setVersion(DEFAULT_VERSION);
        return row;
    }

    /**
     * 深拷贝。记账必须在副本上改，避免 CAS 失败时把内存里的旧行也改了。
     */
    public S1LotBalanceRow copy() {
        S1LotBalanceRow copy = new S1LotBalanceRow();
        copy.warehouseCode = warehouseCode;
        copy.storageBucket = storageBucket;
        copy.locationCode = locationCode;
        copy.palletId = palletId;
        copy.cusCode = cusCode;
        copy.goodsId = goodsId;
        copy.goodsBatch = goodsBatch;
        copy.proData = proData;
        copy.baseUnit = baseUnit;
        copy.lotTrustLevel = lotTrustLevel;
        copy.physicalQty = physicalQty;
        copy.reservedHighQty = reservedHighQty;
        copy.reservedMidQty = reservedMidQty;
        copy.lockedTempQty = lockedTempQty;
        copy.allocatedOutboundQty = allocatedOutboundQty;
        copy.promoLockUntil = promoLockUntil;
        copy.ttlExpiresAt = ttlExpiresAt;
        copy.reconcileStatus = reconcileStatus;
        copy.version = version;
        return copy;
    }

    /** 由本行反算主键对象（对账定位、日志用）。 */
    public S1LotKey toKey() {
        return S1LotKey.builder()
                .warehouseCode(warehouseCode)
                .storageBucket(storageBucket)
                .locationCode(locationCode)
                .palletId(palletId)
                .cusCode(cusCode)
                .goodsId(goodsId)
                .goodsBatch(goodsBatch)
                .proData(proData)
                .build();
    }

    public String getWarehouseCode() {
        return warehouseCode;
    }

    public void setWarehouseCode(String warehouseCode) {
        this.warehouseCode = warehouseCode;
    }

    public String getStorageBucket() {
        return storageBucket;
    }

    public void setStorageBucket(String storageBucket) {
        this.storageBucket = storageBucket;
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

    public String getLotTrustLevel() {
        return lotTrustLevel;
    }

    public void setLotTrustLevel(String lotTrustLevel) {
        this.lotTrustLevel = lotTrustLevel;
    }

    public BigDecimal getPhysicalQty() {
        return physicalQty;
    }

    public void setPhysicalQty(BigDecimal physicalQty) {
        this.physicalQty = physicalQty;
    }

    public BigDecimal getReservedHighQty() {
        return reservedHighQty;
    }

    public void setReservedHighQty(BigDecimal reservedHighQty) {
        this.reservedHighQty = reservedHighQty;
    }

    public BigDecimal getReservedMidQty() {
        return reservedMidQty;
    }

    public void setReservedMidQty(BigDecimal reservedMidQty) {
        this.reservedMidQty = reservedMidQty;
    }

    public BigDecimal getLockedTempQty() {
        return lockedTempQty;
    }

    public void setLockedTempQty(BigDecimal lockedTempQty) {
        this.lockedTempQty = lockedTempQty;
    }

    public BigDecimal getAllocatedOutboundQty() {
        return allocatedOutboundQty;
    }

    public void setAllocatedOutboundQty(BigDecimal allocatedOutboundQty) {
        this.allocatedOutboundQty = allocatedOutboundQty;
    }

    public LocalDateTime getPromoLockUntil() {
        return promoLockUntil;
    }

    public void setPromoLockUntil(LocalDateTime promoLockUntil) {
        this.promoLockUntil = promoLockUntil;
    }

    public LocalDateTime getTtlExpiresAt() {
        return ttlExpiresAt;
    }

    public void setTtlExpiresAt(LocalDateTime ttlExpiresAt) {
        this.ttlExpiresAt = ttlExpiresAt;
    }

    public String getReconcileStatus() {
        return reconcileStatus;
    }

    public void setReconcileStatus(String reconcileStatus) {
        this.reconcileStatus = reconcileStatus;
    }

    public long getVersion() {
        return version;
    }

    public void setVersion(long version) {
        this.version = version;
    }
}
