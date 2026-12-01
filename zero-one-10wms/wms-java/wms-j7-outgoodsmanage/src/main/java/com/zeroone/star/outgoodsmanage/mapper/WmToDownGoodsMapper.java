package com.zeroone.star.outgoodsmanage.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.zeroone.star.outgoodsmanage.entity.WmToDownGoods;
import com.zeroone.star.project.dto.j7.adpick.AdPickExportDTO;
import com.zeroone.star.project.dto.j7.adpick.AdPickModifyBaseDTO;
import com.zeroone.star.project.dto.j7.adpick.AdPickModifyDTO;
import com.zeroone.star.project.dto.j7.downgoods.DownGoodsDTO;
import com.zeroone.star.project.query.j7.adpick.AdPickQuery;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/**
 * <p>
 * 商品下架 Mapper 接口
 * </p>
 *
 * @author rocklin
 * @since 2025-02-23
 */
@Mapper
public interface WmToDownGoodsMapper extends BaseMapper<WmToDownGoods> {
    // 批量修改下架商品信息
    int batchUpdateDownGoods(@Param("downGoodsDTOList") List<DownGoodsDTO> downGoodsDTOList);
    // 下架商品
    int downGoods(@Param("ids") List<String> ids);
    // 删除下架任务
    int deleteDownGoods(String id);

    /** S1 作业开始上报：按主键加锁读取下架明细。 */
    WmToDownGoods selectByIdForUpdate(@Param("id") String id);

    /**
     * M2 复核扣减记账：按主键批量加锁读取下架明细。
     *
     * <p>为什么必须加锁读 before：{@code updateBatchCheck} 是一条 JOIN UPDATE，
     * 影响行数只能说明「写了几行」，不能说明「这一行的基本单位数量到底是多少」。
     * 账本要按 {@code base_goodscount} 扣减在途实物，必须先把它读出来，
     * 且必须在同一事务里先于那条 UPDATE 拿锁，否则并发复核会读到别人改过的值。</p>
     *
     * <p>锁序：按 {@code id ASC FOR UPDATE} 取行锁，与 {@code selectByIdForUpdate}、
     * {@code selectByGoodsAndOrderForUpdate}、{@code LoadCheckMapper.selectNoticeForUpdate}
     * 保持同一「业务主表按主键升序」口径，避免与 S1 全局锁序冲突。</p>
     *
     * @param ids 下架明细主键（{@code wm_to_down_goods.id}）
     * @return 命中的下架明细行（未命中返回空列表，不返回 null）
     */
    List<WmToDownGoods> selectByIdsForUpdate(@Param("ids") List<String> ids);

    /**
     * 更新拣货单
     * @param adPickModifyDTO 修改DTO列表
     * @return 影响的总行数
     */
    int updateByGoodsAndOrder(AdPickModifyDTO adPickModifyDTO);
    /**
     * 批量更新拣货单
     * @param list 批量修改DTO列表
     * @return 影响的总行数
     */
    int updateBatchByGoodsAndOrder(@Param("list") List<AdPickModifyBaseDTO> list);

    /**
     * S1 Day 0 流水埋点（DOWN_PICK 工序）：按 {@code (goods_name, im_cus_code)} 定位并加行锁读取下架明细。
     *
     * <p>为什么必须加锁读 before：{@code updateByGoodsAndOrder} / {@code updateBatchByGoodsAndOrder}
     * 无条件写 {@code update_date = NOW()}，单看影响行数无法区分「真的发生了作业状态跃迁」
     * 和「重复提交了同样的值」。只有把 before 读出来和提交值比对，才能保证
     * {@code wm_ops_state_event} 里只有真实跃迁，不产出假样本。</p>
     *
     * <p>锁序：本语句按 {@code id ASC FOR UPDATE} 取行锁，与
     * {@code TaskConfirMapper.selectByIdsForUpdate}、{@code LoadCheckMapper.selectNoticeForUpdate}、
     * {@code ManyReceiptsMapper.selectByIdsForUpdate} 保持同一「业务主表按主键升序」口径，
     * 不与 S1 全局锁序（幂等记录 → 授权消费 → 库存账本 → 业务主表 → 纯追加表）冲突。</p>
     *
     * @param list 定位键列表（{@code goodsName} + {@code imCusCode} 两列）
     * @return 命中的下架明细行（未命中返回空列表，不返回 null）
     */
    List<WmToDownGoods> selectByGoodsAndOrderForUpdate(@Param("list") List<AdPickModifyBaseDTO> list);
    /**
     * 获取excel数据拣货单
     * @param
     * @return 影响的总行数
     */
    List<AdPickExportDTO> selectExportData(AdPickQuery adPickQuery);
}
