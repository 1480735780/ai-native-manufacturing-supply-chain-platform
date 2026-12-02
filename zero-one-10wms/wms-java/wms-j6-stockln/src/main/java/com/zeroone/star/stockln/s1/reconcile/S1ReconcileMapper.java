package com.zeroone.star.stockln.s1.reconcile;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;

/**
 * <p>
 * 描述：S1 三方对账取数与冻结状态维护 Mapper
 * </p>
 *
 * <p>
 * 三方分别是：<b>账本</b>（{@code s1_stock_lot_balance}）、<b>业务真账</b>（视图
 * {@code wv_stock}，即 HIS 快照 + 当日流水的实时视图）、<b>在途台账</b>
 * （{@code wm_to_down_goods} 里已下架但未回单的行）。
 * </p>
 *
 * <p>
 * <b>口径要点（与期初回填 F-045 严格同源）：</b>
 * </p>
 * <ul>
 *     <li>RECON_1 账本侧取 <b>净可用量</b> = {@code SUM(physical_qty) - SUM(allocated_outbound_qty)}，
 *     业务侧取 {@code wv_stock} 净量 <b>再减去待上架量</b>（{@code wm_in_qm_i}）。
 *     两者之所以要对齐待上架：账本把待上架行记成「未上架」，而业务视图把待上架行算进库存，
 *     不减待上架两边必然差一份。</li>
 *     <li>RECON_3 在途两侧都按 {@code (客户, 储位)} 聚合，托盘维度在两侧都不唯一，不参与比较。</li>
 *     <li>RECON_2 只做扫描并出人工修复单，判定式沿用设计稿
 *     {@code goods_qua * chl_shl = base_goodscount}。</li>
 * </ul>
 *
 * <p>版权：&copy;01星球</p>
 *
 * @author S1
 * @version 1.0.0
 */
@Mapper
public interface S1ReconcileMapper {

    /**
     * 账本 ON_HAND 桶按 (客户, 储位) 聚合的实物量与占用量。
     */
    @Select("SELECT cus_code AS cusCode, location_code AS locationCode, "
            + "SUM(physical_qty) AS physicalQty, SUM(allocated_outbound_qty) AS allocatedQty "
            + "FROM s1_stock_lot_balance "
            + "WHERE warehouse_code = #{warehouseCode} AND storage_bucket = 'ON_HAND' "
            + "GROUP BY cus_code, location_code")
    List<S1ReconcileNetRow> selectLedgerNetRows(@Param("warehouseCode") String warehouseCode);

    /**
     * 账本 IN_TRANSIT 桶按 (客户, 储位) 聚合的在途量。
     */
    @Select("SELECT cus_code AS cusCode, location_code AS locationCode, SUM(physical_qty) AS qty "
            + "FROM s1_stock_lot_balance "
            + "WHERE warehouse_code = #{warehouseCode} AND storage_bucket = 'IN_TRANSIT' "
            + "GROUP BY cus_code, location_code")
    List<S1ReconcileQtyRow> selectLedgerInTransitRows(@Param("warehouseCode") String warehouseCode);

    /**
     * 业务真账（视图 wv_stock）按 (客户, 储位) 聚合的净量。
     */
    @Select("SELECT v.cus_code AS cusCode, v.ku_wei_bian_ma AS locationCode, "
            + "SUM(v.base_goodscount) AS qty "
            + "FROM wv_stock v "
            + "GROUP BY v.cus_code, v.ku_wei_bian_ma")
    List<S1ReconcileQtyRow> selectBusinessNetRows();

    /**
     * 待上架量（视图里算作库存、账本里还不算），按 (客户, 储位) 聚合。
     * 储位过滤与视图一致：只保留 md_bin 里存在的储位编码，且储位编码去重，避免数量被放大。
     */
    @Select("SELECT iq.cus_code AS cusCode, iq.bin_id AS locationCode, SUM(iq.base_goodscount) AS qty "
            + "FROM wm_in_qm_i iq "
            + "JOIN (SELECT DISTINCT ku_wei_bian_ma FROM md_bin) mb ON mb.ku_wei_bian_ma = iq.bin_id "
            + "WHERE iq.bin_sta IN ('N', 'I') AND iq.bin_id IS NOT NULL AND iq.bin_id <> ' ' "
            + "GROUP BY iq.cus_code, iq.bin_id")
    List<S1ReconcileQtyRow> selectPendingRows();

    /**
     * 业务侧在途量：已下架但未回单（口径与回填 IN_TRANSIT 完全一致）。
     */
    @Select("SELECT dn.cus_code AS cusCode, dn.ku_wei_bian_ma AS locationCode, SUM(dn.base_goodscount) AS qty "
            + "FROM wm_to_down_goods dn "
            + "WHERE dn.base_goodscount IS NOT NULL "
            + "  AND dn.order_id IS NOT NULL "
            + "  AND dn.order_id NOT IN (SELECT cf.wm_notice_id FROM wm_notice_conf cf WHERE cf.wm_notice_id IS NOT NULL) "
            + "GROUP BY dn.cus_code, dn.ku_wei_bian_ma")
    List<S1ReconcileQtyRow> selectBusinessInTransitRows();

    /**
     * 守恒自检（RECON_4 替代项）：占用量超过实物量，或 IN_TRANSIT 桶出现占用。
     */
    @Select("SELECT cus_code AS cusCode, location_code AS locationCode, pallet_id AS palletId, "
            + "goods_id AS goodsId, goods_batch AS goodsBatch, pro_data AS proData, "
            + "storage_bucket AS storageBucket, physical_qty AS physicalQty, "
            + "(reserved_high_qty + reserved_mid_qty + locked_temp_qty + allocated_outbound_qty) AS occupiedQty "
            + "FROM s1_stock_lot_balance "
            + "WHERE warehouse_code = #{warehouseCode} "
            + "  AND ((reserved_high_qty + reserved_mid_qty + locked_temp_qty + allocated_outbound_qty) > physical_qty "
            + "       OR (storage_bucket = 'IN_TRANSIT' "
            + "           AND (reserved_high_qty + reserved_mid_qty + locked_temp_qty + allocated_outbound_qty) > 0))")
    List<S1ReconcileConservationRow> selectConservationViolations(@Param("warehouseCode") String warehouseCode);

    /**
     * RECON_2 单位换算旁路扫描：{@code goods_qua * chl_shl <> base_goodscount} 的行。
     * 只出人工修复单，不参与账本数量比较。
     */
    @Select("SELECT v.ku_wei_bian_ma AS locationCode, v.bin_id AS palletId, v.cus_code AS cusCode, "
            + "v.goods_id AS goodsId, v.goods_qua AS goodsQua, v.base_goodscount AS baseGoodscount, "
            + "v.base_unit AS baseUnit, IFNULL(g.chl_shl, 1) AS chlShl "
            + "FROM wv_stock v "
            + "LEFT JOIN md_goods g ON g.shp_bian_ma = v.goods_id "
            + "WHERE v.goods_qua IS NOT NULL AND v.base_goodscount IS NOT NULL "
            + "  AND v.goods_qua * IFNULL(g.chl_shl, 1) <> v.base_goodscount")
    List<S1ReconcileUnitRow> selectUnitMismatchRows();

    /**
     * 该仓当前出现过的对账状态（去重）。
     */
    @Select("SELECT DISTINCT reconcile_status AS reconcileStatus FROM s1_stock_lot_balance "
            + "WHERE warehouse_code = #{warehouseCode}")
    List<String> selectReconcileStatuses(@Param("warehouseCode") String warehouseCode);

    /**
     * 该仓余额行总数。
     */
    @Select("SELECT COUNT(*) FROM s1_stock_lot_balance WHERE warehouse_code = #{warehouseCode}")
    int countBalanceRows(@Param("warehouseCode") String warehouseCode);

    /**
     * 全仓对账状态概况：按 (仓库, 对账状态) 分组，给出覆盖行数与最后更新时间。
     * 只读，供运维判断「哪个仓被冻结了」——冻结是按仓整体生效的，看单个仓库的
     * {@link #selectReconcileStatuses} 只能知道状态名，看不出影响范围。
     */
    @Select("SELECT warehouse_code AS warehouseCode, reconcile_status AS reconcileStatus, "
            + "COUNT(*) AS balanceRows, "
            + "DATE_FORMAT(MAX(updated_at), '%Y-%m-%d %H:%i:%s') AS lastUpdatedAt "
            + "FROM s1_stock_lot_balance "
            + "GROUP BY warehouse_code, reconcile_status "
            + "ORDER BY warehouse_code, reconcile_status")
    List<S1ReconcileWarehouseStatus> selectWarehouseStatus();

    /**
     * 冻结该仓全部余额行。已经冻结的行不再重复改（版本号不白涨）。
     * 解冻中间态的行会被打回冻结态——漂移回来了就还没资格解冻。
     */
    @Update("UPDATE s1_stock_lot_balance SET reconcile_status = 'DRIFT_FROZEN', version = version + 1, "
            + "updated_at = NOW() WHERE warehouse_code = #{warehouseCode} AND reconcile_status <> 'DRIFT_FROZEN'")
    int freezeWarehouse(@Param("warehouseCode") String warehouseCode);

    /**
     * 人工确认后进入待解冻（还需连续两次对账正常）。
     */
    @Update("UPDATE s1_stock_lot_balance SET reconcile_status = 'UNFREEZE_PENDING', version = version + 1, "
            + "updated_at = NOW() WHERE warehouse_code = #{warehouseCode} AND reconcile_status = 'DRIFT_FROZEN'")
    int markUnfreezePending(@Param("warehouseCode") String warehouseCode);

    /**
     * 待解冻 → 校验中（第一次对账正常）。
     */
    @Update("UPDATE s1_stock_lot_balance SET reconcile_status = 'UNFREEZE_VERIFYING', version = version + 1, "
            + "updated_at = NOW() WHERE warehouse_code = #{warehouseCode} AND reconcile_status = 'UNFREEZE_PENDING'")
    int markUnfreezeVerifying(@Param("warehouseCode") String warehouseCode);

    /**
     * 校验中 → 正常（第二次对账正常，正式解冻）。
     */
    @Update("UPDATE s1_stock_lot_balance SET reconcile_status = 'OK', version = version + 1, "
            + "updated_at = NOW() WHERE warehouse_code = #{warehouseCode} AND reconcile_status = 'UNFREEZE_VERIFYING'")
    int markUnfrozen(@Param("warehouseCode") String warehouseCode);
}
