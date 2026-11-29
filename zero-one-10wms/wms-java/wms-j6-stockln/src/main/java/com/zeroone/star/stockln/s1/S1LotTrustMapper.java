package com.zeroone.star.stockln.s1;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

/**
 * 底座 A 效期来源读取（只读）。
 *
 * <p>只从收货验收表 {@code wm_in_qm_i} 取「批次键 + 来源标记」，聚合逻辑放在
 * {@link S1LotTrustAggregator} 里以纯函数实现，便于单测覆盖保守降档口径；
 * 这里不做 GROUP BY，避免 MySQL 版本差异影响口径一致性。</p>
 */
@Mapper
public interface S1LotTrustMapper {

    /**
     * 取收货行来源标记。{@code limit} 用于 dev 影子阶段防止全表扫描；
     * 生产化时应改为按入库时间窗口过滤。
     */
    @Select("<script>"
            + "SELECT cus_code AS cusCode, goods_id AS goodsId, pro_data AS proData, pro_source AS proSource "
            + "FROM wm_in_qm_i WHERE cus_code IS NOT NULL AND goods_id IS NOT NULL AND pro_data IS NOT NULL "
            + "<if test='cusCode != null and cusCode != \"\"'> AND cus_code = #{cusCode} </if>"
            + "ORDER BY cus_code, goods_id, pro_data LIMIT #{limit}"
            + "</script>")
    List<S1InboundSourceRow> selectSourceRows(@Param("cusCode") String cusCode, @Param("limit") int limit);
}
