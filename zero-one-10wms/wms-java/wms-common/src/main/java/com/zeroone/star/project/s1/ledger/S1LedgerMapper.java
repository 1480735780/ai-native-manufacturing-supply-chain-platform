package com.zeroone.star.project.s1.ledger;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/**
 * <p>
 * 描述：M2 账本两张表的 MyBatis 映射（j6 侧，与 j7 侧共用同一套表）
 * </p>
 *
 * <p>
 * 设计要点：
 * </p>
 * <ul>
 *     <li>读余额一律 {@code FOR UPDATE}：同一 8 列组合的记账必须串行，
 *     否则"先查后算再写"在并发下必然出现丢失更新。</li>
 *     <li>写余额用 {@code version} 做 CAS（{@link #updateByVersion}），
 *     返回 0 行即视为并发冲突，由 service 重读重试——不静默覆盖。</li>
 *     <li>流水只 {@code INSERT}，没有 UPDATE/DELETE 方法，从接口层就堵死改历史的路。</li>
 * </ul>
 *
 * <p>
 * 表结构见 {@code documents/02、项目需求/数据库/migrate_s1_stock_lot_balance.sql}
 * 与 {@code migrate_s1_stock_reservation_ledger.sql}（F-039 已冒烟验证）。
 * </p>
 *
 * <p>版权：&copy;01星球</p>
 *
 * @author S1
 * @version 1.0.0
 */
@Mapper
public interface S1LedgerMapper {

    /** 余额行公共列（别名转驼峰，避免依赖全局 mapUnderscoreToCamelCase）。 */
    String BALANCE_COLUMNS = "warehouse_code AS warehouseCode, storage_bucket AS storageBucket, "
            + "location_code AS locationCode, pallet_id AS palletId, cus_code AS cusCode, "
            + "goods_id AS goodsId, goods_batch AS goodsBatch, pro_data AS proData, "
            + "base_unit AS baseUnit, lot_trust_level AS lotTrustLevel, "
            + "physical_qty AS physicalQty, reserved_high_qty AS reservedHighQty, "
            + "reserved_mid_qty AS reservedMidQty, locked_temp_qty AS lockedTempQty, "
            + "allocated_outbound_qty AS allocatedOutboundQty, "
            + "promo_lock_until AS promoLockUntil, ttl_expires_at AS ttlExpiresAt, "
            + "reconcile_status AS reconcileStatus, version AS version";

    /** 8 列主键的 WHERE 片段（余额表与流水表共用列名）。 */
    String LOT_WHERE = "warehouse_code = #{k.warehouseCode} AND storage_bucket = #{k.storageBucket} "
            + "AND location_code = #{k.locationCode} AND pallet_id = #{k.palletId} "
            + "AND cus_code = #{k.cusCode} AND goods_id = #{k.goodsId} "
            + "AND goods_batch = #{k.goodsBatch} AND pro_data = #{k.proData}";

    /**
     * 同一组主键条件，但绑定的是行对象参数 {@code r}（更新语句的参数名与查询不同，
     * 混用会让 MyBatis 直接抛 {@code Parameter 'k' not found}——这是真库集成测试才暴露过的坑）。
     */
    String LOT_WHERE_ROW = "warehouse_code = #{r.warehouseCode} AND storage_bucket = #{r.storageBucket} "
            + "AND location_code = #{r.locationCode} AND pallet_id = #{r.palletId} "
            + "AND cus_code = #{r.cusCode} AND goods_id = #{r.goodsId} "
            + "AND goods_batch = #{r.goodsBatch} AND pro_data = #{r.proData}";

    /**
     * 加锁读余额行。行不存在返回 null（调用方据此决定建行）。
     */
    @Select("SELECT " + BALANCE_COLUMNS + " FROM s1_stock_lot_balance WHERE " + LOT_WHERE + " FOR UPDATE")
    S1LotBalanceRow selectForUpdate(@Param("k") S1LotKey key);

    /**
     * 建行（version 取 {@link S1LotBalanceRow#DEFAULT_VERSION}，与 DDL 默认值 1 一致）。并发建行时后到者会拿到主键冲突，service 转成重试。
     */
    @Insert("INSERT INTO s1_stock_lot_balance (warehouse_code, storage_bucket, location_code, pallet_id, "
            + "cus_code, goods_id, goods_batch, pro_data, base_unit, lot_trust_level, "
            + "physical_qty, reserved_high_qty, reserved_mid_qty, locked_temp_qty, allocated_outbound_qty, "
            + "reconcile_status, version, updated_at) VALUES (#{r.warehouseCode}, #{r.storageBucket}, "
            + "#{r.locationCode}, #{r.palletId}, #{r.cusCode}, #{r.goodsId}, #{r.goodsBatch}, #{r.proData}, "
            + "#{r.baseUnit}, #{r.lotTrustLevel}, #{r.physicalQty}, #{r.reservedHighQty}, #{r.reservedMidQty}, "
            + "#{r.lockedTempQty}, #{r.allocatedOutboundQty}, #{r.reconcileStatus}, #{r.version}, CURRENT_TIMESTAMP(3))")
    int insertBalance(@Param("r") S1LotBalanceRow row);

    /**
     * 带版本号的 CAS 更新。返回 0 表示版本已被他人推进，调用方应重读。
     */
    @Update("UPDATE s1_stock_lot_balance SET physical_qty = #{r.physicalQty}, "
            + "reserved_high_qty = #{r.reservedHighQty}, reserved_mid_qty = #{r.reservedMidQty}, "
            + "locked_temp_qty = #{r.lockedTempQty}, allocated_outbound_qty = #{r.allocatedOutboundQty}, "
            + "lot_trust_level = #{r.lotTrustLevel}, reconcile_status = #{r.reconcileStatus}, "
            + "version = #{r.version}, updated_at = CURRENT_TIMESTAMP(3) WHERE " + LOT_WHERE_ROW
            + " AND version = #{prevVersion}")
    int updateByVersion(@Param("r") S1LotBalanceRow row, @Param("prevVersion") long prevVersion);

    /**
     * 按幂等键查历史流水。命中即重放，不再记账。
     */
    @Select("SELECT ledger_id AS ledgerId, biz_idem_key AS bizIdemKey, op_type AS opType, "
            + "delta_qty AS deltaQty, base_unit AS baseUnit FROM s1_stock_reservation_ledger "
            + "WHERE biz_idem_key = #{bizIdemKey}")
    S1LedgerRecord selectLedgerByBizKey(@Param("bizIdemKey") String bizIdemKey);

    /**
     * 追加流水（唯一键冲突 = 并发重放）。
     */
    @Insert("INSERT INTO s1_stock_reservation_ledger (biz_idem_key, execution_id, order_id, "
            + "warehouse_code, storage_bucket, location_code, pallet_id, cus_code, goods_id, "
            + "goods_batch, pro_data, channel_code, op_type, delta_qty, base_unit, operator_id, created_at) "
            + "VALUES (#{bizIdemKey}, #{executionId}, #{orderId}, #{warehouseCode}, #{storageBucket}, "
            + "#{locationCode}, #{palletId}, #{cusCode}, #{goodsId}, #{goodsBatch}, #{proData}, "
            + "#{channelCode}, #{opType}, #{deltaQty}, #{baseUnit}, #{operatorId}, CURRENT_TIMESTAMP(3))")
    @Options(useGeneratedKeys = true, keyProperty = "ledgerId")
    int insertLedger(S1LedgerRecord record);
}
