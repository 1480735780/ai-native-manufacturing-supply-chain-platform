package com.zeroone.star.outgoodsmanage.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.zeroone.star.outgoodsmanage.entity.LoadCheckDO;
import com.zeroone.star.outgoodsmanage.entity.WmOmNoticeH;
import com.zeroone.star.project.dto.j7.zccheck.CheckDTO;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;

@Mapper
public interface LoadCheckMapper extends BaseMapper<LoadCheckDO> {
    int updateBatchCheck(@Param("checkDTOs") List<CheckDTO> CheckDTOList);

    /**
     * 一键复核：按通知单号加行锁批量读取变更前快照，按 {@code id ASC} 固定加锁顺序。
     * <p>S1 全局锁序第 4 级要求业务主表行按主键升序加锁。</p>
     *
     * @param omNoticeIds 出库通知单号集合，调用方必须保证非空
     * @return 变更前快照列表
     */
    List<WmOmNoticeH> selectNoticeForUpdate(@Param("omNoticeIds") List<String> omNoticeIds);
}
