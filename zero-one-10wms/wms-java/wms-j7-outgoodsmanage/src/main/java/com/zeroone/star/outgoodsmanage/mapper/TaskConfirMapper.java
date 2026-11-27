package com.zeroone.star.outgoodsmanage.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.zeroone.star.outgoodsmanage.entity.WmOmQmI;
import com.zeroone.star.project.dto.j7.taskconfirm.BatchConfirmationDTO;
import com.zeroone.star.project.dto.j7.taskconfirm.BatchSetRecipientsDTO;
import com.zeroone.star.project.dto.j7.taskconfirm.ModifyTaskDTO;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/**
 * <p>
 * 描述：任务确认mapper接口
 * </p>
 *
 * @author LLy
 * @since 2025/3/1
 */
@Mapper
public interface TaskConfirMapper extends BaseMapper<WmOmQmI> {
    // 修改任务
    int modifyTask(ModifyTaskDTO modifyTaskDTO);
    // 批量设置接收人
    int batchSetReceiver(BatchSetRecipientsDTO batchSetRecipientsDTO);
    // 批量确认任务
    int batchConfirmTask(BatchConfirmationDTO batchConfirmationDTO);

    /**
     * 按主键加行锁读取单行（{@code SELECT ... FOR UPDATE}）。
     * <p>
     * S1 Day 0 流水埋点用：必须在 UPDATE 之前拿到「变更前」的真实状态，
     * 才能判断这一行是不是发生了真实状态跃迁。只有真实跃迁才写事件，
     * 否则重复点击、重复提交都会往流水里灌假样本。
     * </p>
     *
     * @param id 主键
     * @return 变更前快照，不存在返回 null
     */
    WmOmQmI selectByIdForUpdate(@Param("id") String id);

    /**
     * 按主键集合加行锁批量读取，并按 {@code id ASC} 固定加锁顺序。
     * <p>
     * 加锁顺序固定是 S1 全局锁序（附录 A 第 4 级：业务主表行按主键升序加锁）的要求，
     * 用于消除 j6/j7 之间由锁序反转导致的死锁。
     * </p>
     *
     * @param ids 主键集合，调用方必须保证非空
     * @return 变更前快照列表
     */
    List<WmOmQmI> selectByIdsForUpdate(@Param("ids") List<String> ids);
}
