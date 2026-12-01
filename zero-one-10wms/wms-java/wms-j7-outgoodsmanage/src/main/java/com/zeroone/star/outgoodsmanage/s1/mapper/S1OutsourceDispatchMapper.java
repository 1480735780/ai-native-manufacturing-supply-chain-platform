package com.zeroone.star.outgoodsmanage.s1.mapper;

import com.zeroone.star.outgoodsmanage.s1.exec.S1OutsourceDispatchRow;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/**
 * <p>
 * 描述：{@code s1_outsource_dispatch} 的读写（M3 首个真实写端点的业务主表）
 * </p>
 *
 * <p>
 * 为什么 {@code cancel} 带 {@code AND status = 'DISPATCHED'}：补偿必须是<b>状态条件更新</b>，
 * 不是「按主键把状态改成 CANCELLED」。少了这个条件，一个已经 COMPLETED 的派工会被
 * 迟到的补偿请求悄悄改成 CANCELLED，账面显示未派工而外包已经进场——
 * 这种错误在对账里表现为「金额对不上但状态看起来正常」，最难查。
 * 受影响行数 = 0 就是「当前状态不允许补偿」，由调用方按幂等成功或终态失败分别处理。
 * </p>
 *
 * <p>
 * 所有 SQL 列名逐个列出、不用 {@code SELECT *}：表结构演进时（加列）不会让映射悄悄漂移。
 * </p>
 *
 * @author S1
 * @version 1.0.0
 */
@Mapper
public interface S1OutsourceDispatchMapper {

    /** 查询列清单，与 {@link S1OutsourceDispatchRow} 的字段名逐一对齐。 */
    String COLUMNS = "dispatch_id AS dispatchId, execution_id AS executionId,"
            + " warehouse_code AS warehouseCode, wave_id AS waveId, headcount,"
            + " duration_hours AS durationHours, unit_price AS unitPrice,"
            + " estimated_cost AS estimatedCost, status, created_by AS createdBy,"
            + " created_at AS createdAt";

    @Insert("INSERT INTO `s1_outsource_dispatch`"
            + " (`dispatch_id`, `execution_id`, `warehouse_code`, `wave_id`, `headcount`,"
            + " `duration_hours`, `unit_price`, `estimated_cost`, `status`, `created_by`)"
            + " VALUES (#{dispatchId}, #{executionId}, #{warehouseCode}, #{waveId}, #{headcount},"
            + " #{durationHours}, #{unitPrice}, #{estimatedCost}, #{status}, #{createdBy})")
    int insert(S1OutsourceDispatchRow row);

    @Select("SELECT " + COLUMNS + " FROM `s1_outsource_dispatch` WHERE `dispatch_id` = #{dispatchId}")
    S1OutsourceDispatchRow selectByDispatchId(@Param("dispatchId") String dispatchId);

    @Select("SELECT " + COLUMNS + " FROM `s1_outsource_dispatch` WHERE `execution_id` = #{executionId}")
    S1OutsourceDispatchRow selectByExecutionId(@Param("executionId") String executionId);

    /**
     * 撤销一张仍在途的派工。
     *
     * @return 受影响行数；0 表示该派工不存在、或已不是 DISPATCHED（已撤销 / 已完成）
     */
    @Update("UPDATE `s1_outsource_dispatch` SET `status` = 'CANCELLED'"
            + " WHERE `dispatch_id` = #{dispatchId} AND `status` = 'DISPATCHED'")
    int cancel(@Param("dispatchId") String dispatchId);
}
