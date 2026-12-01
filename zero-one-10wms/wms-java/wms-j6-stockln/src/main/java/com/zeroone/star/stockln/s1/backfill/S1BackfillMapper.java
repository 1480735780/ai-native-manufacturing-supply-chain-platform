package com.zeroone.star.stockln.s1.backfill;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

/**
 * <p>
 * 描述：S1 期初回填取数 Mapper
 * </p>
 *
 * <p>
 * 取数口径**逐字对齐**业务视图 {@code wv_stock} 的定义链
 * （{@code wv_stock} ← {@code wv_stock_base} ← {@code wv_today_stock_move}），
 * 差别只有一处是故意的：{@code md_bin} 用 {@code SELECT DISTINCT ku_wei_bian_ma}
 * 去重后关联，而不是像视图那样直接 join —— 视图若遇上重复的储位编码会把数量放大，
 * 回填不能放大，且放大必须在对账差异清单里暴露出来。
 * </p>
 *
 * <p>
 * 五路来源与视图的对应关系：
 * </p>
 * <ul>
 *     <li>{@code wm_to_up_goods}（当日上架）→ 实物量正数</li>
 *     <li>{@code wm_to_down_goods}（当日下架）→ 实物量负数</li>
 *     <li>{@code wm_his_stock_data}（历史存量，全量）→ 实物量正数</li>
 *     <li>{@code wm_om_qm_i}（{@code bin_sta} in N/I）→ 已分配占用（视图里取负）</li>
 *     <li>{@code wm_in_qm_i}（{@code bin_sta} in N/I 且已指定库位）→ 待上架（视图里取正）</li>
 * </ul>
 *
 * <p>
 * 版权：&copy;01星球</p>
 *
 * @author S1
 * @version 1.0.0
 */
@Mapper
public interface S1BackfillMapper {

    /**
     * 视图 {@code wv_today_stock_move} 五路来源的合并查询，外层按
     * (来源类别, 储位, 托盘, 客户, 商品, 批次, 生产日期, 单位) 聚合并剔掉净额为 0 的组。
     */
    String SOURCE_ROWS_SQL =
            "SELECT srcClass, locationCode, palletId, cusCode, goodsId, goodsBatch, proData, baseUnit, SUM(qty) AS qty "
                    + "FROM ("
                    + "  SELECT 'PHYSICAL' AS srcClass, up.ku_wei_bian_ma AS locationCode, TRIM(up.bin_id) AS palletId,"
                    + "         up.cus_code AS cusCode, up.goods_id AS goodsId, IFNULL(up.goods_batch, '') AS goodsBatch,"
                    + "         IFNULL(up.goods_pro_data, '') AS proData, IFNULL(up.base_unit, up.goods_unit) AS baseUnit,"
                    + "         up.base_goodscount AS qty"
                    + "  FROM wm_to_up_goods up"
                    + "  JOIN (SELECT DISTINCT ku_wei_bian_ma FROM md_bin) mb ON mb.ku_wei_bian_ma = up.ku_wei_bian_ma"
                    + "  WHERE TO_DAYS(up.create_date) = TO_DAYS(NOW())"
                    + "  UNION ALL"
                    + "  SELECT 'PHYSICAL' AS srcClass, dn.ku_wei_bian_ma AS locationCode, TRIM(dn.bin_id_from) AS palletId,"
                    + "         dn.cus_code AS cusCode, dn.goods_id AS goodsId, IFNULL(dn.goods_batch, '') AS goodsBatch,"
                    + "         IFNULL(dn.goods_pro_data, '') AS proData, IFNULL(dn.base_unit, dn.goods_unit) AS baseUnit,"
                    + "         0 - dn.base_goodscount AS qty"
                    + "  FROM wm_to_down_goods dn"
                    + "  JOIN (SELECT DISTINCT ku_wei_bian_ma FROM md_bin) mb ON mb.ku_wei_bian_ma = dn.ku_wei_bian_ma"
                    + "  WHERE TO_DAYS(dn.create_date) = TO_DAYS(NOW())"
                    + "  UNION ALL"
                    + "  SELECT 'PHYSICAL' AS srcClass, hs.ku_wei_bian_ma AS locationCode, TRIM(hs.bin_id) AS palletId,"
                    + "         hs.cus_code AS cusCode, hs.goods_id AS goodsId, '' AS goodsBatch,"
                    + "         IFNULL(hs.pro_data, '') AS proData, hs.base_unit AS baseUnit, hs.count AS qty"
                    + "  FROM wm_his_stock_data hs"
                    + "  JOIN (SELECT DISTINCT ku_wei_bian_ma FROM md_bin) mb ON mb.ku_wei_bian_ma = hs.ku_wei_bian_ma"
                    + "  UNION ALL"
                    + "  SELECT 'ALLOCATED' AS srcClass, om.bin_id AS locationCode, TRIM(om.tin_id) AS palletId,"
                    + "         om.cus_code AS cusCode, om.goods_id AS goodsId, IFNULL(om.goods_batch, '') AS goodsBatch,"
                    + "         IFNULL(om.pro_data, '') AS proData, IFNULL(om.base_unit, om.goods_unit) AS baseUnit,"
                    + "         0 - om.base_goodscount AS qty"
                    + "  FROM wm_om_qm_i om"
                    + "  JOIN (SELECT DISTINCT ku_wei_bian_ma FROM md_bin) mb ON mb.ku_wei_bian_ma = om.bin_id"
                    + "  WHERE om.bin_sta IN ('N', 'I')"
                    + "  UNION ALL"
                    + "  SELECT 'PENDING' AS srcClass, iq.bin_id AS locationCode, TRIM(iq.tin_id) AS palletId,"
                    + "         iq.cus_code AS cusCode, iq.goods_id AS goodsId, IFNULL(iq.goods_batch, '') AS goodsBatch,"
                    + "         IFNULL(iq.pro_data, '') AS proData, IFNULL(iq.base_unit, iq.goods_unit) AS baseUnit,"
                    + "         iq.base_goodscount AS qty"
                    + "  FROM wm_in_qm_i iq"
                    + "  JOIN (SELECT DISTINCT ku_wei_bian_ma FROM md_bin) mb ON mb.ku_wei_bian_ma = iq.bin_id"
                    + "  WHERE iq.bin_sta IN ('N', 'I') AND iq.bin_id IS NOT NULL AND iq.bin_id <> ' '"
                    + ") u "
                    + "GROUP BY srcClass, locationCode, palletId, cusCode, goodsId, goodsBatch, proData, baseUnit "
                    + "HAVING SUM(u.qty) <> 0";

    /**
     * 在途源行：已下架但未回单的 {@code wm_to_down_goods}。
     * 口径取自账本 DDL 的回填注释：{@code WHERE order_id NOT IN (SELECT wm_notice_id FROM wm_notice_conf)}。
     */
    String IN_TRANSIT_SQL =
            "SELECT 'IN_TRANSIT' AS srcClass, dn.ku_wei_bian_ma AS locationCode, TRIM(dn.bin_id_from) AS palletId,"
                    + "       dn.cus_code AS cusCode, dn.goods_id AS goodsId, IFNULL(dn.goods_batch, '') AS goodsBatch,"
                    + "       IFNULL(dn.goods_pro_data, '') AS proData, IFNULL(dn.base_unit, dn.goods_unit) AS baseUnit,"
                    + "       SUM(dn.base_goodscount) AS qty "
                    + "FROM wm_to_down_goods dn "
                    + "WHERE dn.base_goodscount IS NOT NULL "
                    + "  AND dn.order_id IS NOT NULL "
                    + "  AND dn.order_id NOT IN (SELECT cf.wm_notice_id FROM wm_notice_conf cf WHERE cf.wm_notice_id IS NOT NULL) "
                    + "GROUP BY dn.ku_wei_bian_ma, dn.bin_id_from, dn.cus_code, dn.goods_id, dn.goods_batch,"
                    + "         dn.goods_pro_data, dn.base_unit, dn.goods_unit "
                    + "HAVING SUM(dn.base_goodscount) <> 0";

    @Select(SOURCE_ROWS_SQL)
    List<S1BackfillSourceRow> selectSourceRows();

    @Select(IN_TRANSIT_SQL)
    List<S1BackfillSourceRow> selectInTransitRows();

    /**
     * 业务视图 {@code wv_stock} 自身的行，用于「回填口径 vs 业务真账」差异清单。
     */
    @Select("SELECT 'VIEW' AS srcClass, v.ku_wei_bian_ma AS locationCode, v.bin_id AS palletId, "
            + "v.cus_code AS cusCode, v.goods_id AS goodsId, '' AS goodsBatch, "
            + "IFNULL(v.goods_pro_data, '') AS proData, v.base_unit AS baseUnit, v.base_goodscount AS qty "
            + "FROM wv_stock v")
    List<S1BackfillSourceRow> selectViewRows();

    /**
     * 已冻结（DRIFT_FROZEN）的余额行键。回填不得写入冻结行。
     */
    @Select("SELECT CONCAT_WS('|', warehouse_code, storage_bucket, location_code, pallet_id, cus_code, "
            + "goods_id, goods_batch, pro_data) AS srcClass FROM s1_stock_lot_balance "
            + "WHERE reconcile_status = 'DRIFT_FROZEN' AND warehouse_code = #{warehouseCode}")
    List<String> selectFrozenKeys(@Param("warehouseCode") String warehouseCode);
}
