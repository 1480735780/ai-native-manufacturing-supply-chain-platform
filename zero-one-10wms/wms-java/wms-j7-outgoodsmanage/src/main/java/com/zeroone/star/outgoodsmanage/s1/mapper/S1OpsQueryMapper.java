package com.zeroone.star.outgoodsmanage.s1.mapper;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * <p>
 * 描述：S1 作业水位快照查询
 * </p>
 *
 * <p>
 * 所有列名均以 {@code zowms.sql} 建表语句为准，不用 {@code SELECT *}，
 * 避免以后加列时快照口径悄然漂移。
 * </p>
 *
 * <p>
 * 数量列在库里是字符串形态的历史字段（实体侧也映射成 {@code String}），
 * 因此统一 {@code CAST(NULLIF(TRIM(col), '') AS DECIMAL(18,3))} 后再求和：
 * 空串按 NULL 处理不计入，脏值退化为 0 而不是让整条快照查询失败。
 * 求和结果返回 {@link BigDecimal}，全程不经过 {@code double}。
 * </p>
 *
 * @author S1
 * @version 1.0.0
 */
@Mapper
public interface S1OpsQueryMapper {

    /**
     * 下架段待作业队列行数：{@code wm_om_qm_i.bin_sta IN ('N','I')} 为待下架区间。
     */
    @Select("SELECT COUNT(*) FROM wm_om_qm_i WHERE bin_sta IN ('N', 'I')")
    Long countPendingDownPick();

    /**
     * 下架段待作业队列数量合计。
     */
    @Select("SELECT COALESCE(SUM(CAST(NULLIF(TRIM(base_goodscount), '') AS DECIMAL(18,3))), 0)"
            + " FROM wm_om_qm_i WHERE bin_sta IN ('N', 'I')")
    BigDecimal sumPendingDownPickQty();

    /**
     * 在途队列行数：已下架但尚未回单。
     * <p>回单判据与设计文档附录 F 的期初回填口径一致：
     * {@code wm_to_down_goods.order_id} 未出现在 {@code wm_notice_conf.wm_notice_id} 即为未回单。</p>
     */
    @Select("SELECT COUNT(*) FROM wm_to_down_goods d"
            + " WHERE d.order_id IS NOT NULL"
            + " AND NOT EXISTS (SELECT 1 FROM wm_notice_conf c WHERE c.wm_notice_id = d.order_id)")
    Long countInTransit();

    /**
     * 在途队列数量合计。
     */
    @Select("SELECT COALESCE(SUM(CAST(NULLIF(TRIM(d.base_goodscount), '') AS DECIMAL(18,3))), 0)"
            + " FROM wm_to_down_goods d"
            + " WHERE d.order_id IS NOT NULL"
            + " AND NOT EXISTS (SELECT 1 FROM wm_notice_conf c WHERE c.wm_notice_id = d.order_id)")
    BigDecimal sumInTransitQty();

    /**
     * 待装车复核队列：{@code wm_om_notice_h} 中尚未达到「复核完成」的通知单数。
     * <p>按 {@code om_notice_id} 去重计数，避免同一通知单多明细行被重复统计。</p>
     */
    @Select("SELECT COUNT(DISTINCT om_notice_id) FROM wm_om_notice_h"
            + " WHERE om_notice_id IS NOT NULL"
            + " AND (om_sta IS NULL OR om_sta <> '复核完成')")
    Long countPendingLoadRecheck();

    /**
     * 指定时刻之后的流水事件数。
     */
    @Select("SELECT COUNT(*) FROM wm_ops_state_event"
            + " WHERE warehouse_code = #{warehouseCode} AND occurred_at >= #{from}")
    Long countEventsSince(@Param("warehouseCode") String warehouseCode,
                          @Param("from") LocalDateTime from);

    /**
     * 最近一条流水事件时刻；无流水返回 null。
     */
    @Select("SELECT MAX(occurred_at) FROM wm_ops_state_event WHERE warehouse_code = #{warehouseCode}")
    LocalDateTime selectLastEventAt(@Param("warehouseCode") String warehouseCode);
}
