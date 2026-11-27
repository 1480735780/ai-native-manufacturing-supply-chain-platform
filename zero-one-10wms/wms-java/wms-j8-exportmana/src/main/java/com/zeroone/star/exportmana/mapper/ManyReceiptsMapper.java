package com.zeroone.star.exportmana.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.zeroone.star.exportmana.entity.ManyReceipts;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/**
* @author 陈尚益
* @description 针对表【wm_om_notice_h(出库通知抬头)】的数据库操作Mapper
* @createDate 2025-03-01 10:38:33
* @Entity com.zeroone.star.manyreceipts.en.ManyReceipts
*/
@Mapper
public interface ManyReceiptsMapper extends BaseMapper<ManyReceipts> {

    /**
     * 回单批量更新前，按主键升序加行锁读取变更前快照。
     * <p>
     * 加锁顺序固定为 {@code id ASC}，这是 S1 全局锁序第 4 级
     * （业务主表行按主键升序加锁）的要求，用于消除跨模块并发写
     * {@code wm_om_notice_h} 时的锁序反转死锁。
     * </p>
     * <p>
     * 读到变更前状态是埋点的前提：只有 {@code om_sta} 真的变了才算一次状态跃迁，
     * 否则重复提交同一批回单会往流水里灌假样本。
     * </p>
     *
     * @param ids 主键集合，调用方必须保证非空
     * @return 变更前快照
     */
    List<ManyReceipts> selectByIdsForUpdate(@Param("ids") List<String> ids);
}
